"""In-flight request coalescing.

The first request for a key starts ONE upstream call (a background task). Every identical request
that arrives while it is running subscribes to the same Flight and receives the chunks live, so
streaming followers don't wait for the whole answer. The upstream task is cancelled only when the
LAST subscriber disconnects.
"""
from __future__ import annotations

import asyncio
from typing import AsyncIterator, Awaitable, Callable, Optional

from .usage import Usage

SSE_ERROR_FRAME = (
    b'event: error\ndata: {"type":"error","error":{"type":"api_error",'
    b'"message":"proxy: upstream connection failed mid-stream"}}\n\n'
)


class Flight:
    def __init__(self) -> None:
        self.status: Optional[int] = None
        self.headers: dict[str, str] = {}
        self.chunks: list[bytes] = []
        self.done = False
        self.error: Optional[str] = None
        self.usage = Usage()
        self.subscribers = 0
        self.task: Optional[asyncio.Task] = None
        self.head_ready = asyncio.Event()
        self._waiters: list[asyncio.Future] = []

    # --- producer side (all synchronous so they are safe inside `finally`) ---
    def set_head(self, status: int, headers: dict[str, str]) -> None:
        self.status, self.headers = status, headers
        self.head_ready.set()

    def push(self, chunk: bytes) -> None:
        self.chunks.append(chunk)
        self._wake()

    def finish(self, error: Optional[str] = None) -> None:
        self.done, self.error = True, error
        if self.status is None:  # failed before any response head: unblock waiters
            self.status = 502
            self.headers = {"content-type": "application/json"}
        self.head_ready.set()
        self._wake()

    def _wake(self) -> None:
        waiters, self._waiters = self._waiters, []
        for fut in waiters:
            if not fut.done():
                fut.set_result(None)

    # --- consumer side ---
    async def stream(self) -> AsyncIterator[bytes]:
        i = 0
        while True:
            while i < len(self.chunks):
                yield self.chunks[i]
                i += 1
            if self.done:
                if self.error:
                    if "text/event-stream" in self.headers.get("content-type", ""):
                        yield SSE_ERROR_FRAME
                    else:
                        raise RuntimeError(self.error)
                return
            fut = asyncio.get_running_loop().create_future()
            self._waiters.append(fut)
            await fut


class Coalescer:
    def __init__(self) -> None:
        self._inflight: dict[str, Flight] = {}

    @property
    def inflight_count(self) -> int:
        return len(self._inflight)

    def acquire(
        self, key: str, factory: Callable[[Flight], Awaitable[None]], share: bool
    ) -> tuple[Flight, bool]:
        """Join the running flight for `key` or start a new one. Returns (flight, coalesced)."""
        if share:
            existing = self._inflight.get(key)
            if existing is not None and not existing.done:
                existing.subscribers += 1
                return existing, True
        flight = Flight()
        flight.subscribers = 1
        if share:
            self._inflight[key] = flight
        flight.task = asyncio.create_task(factory(flight))
        return flight, False

    def release(self, flight: Flight) -> None:
        """A subscriber went away. If nobody is left, stop paying for the upstream call."""
        flight.subscribers -= 1
        if flight.subscribers <= 0 and not flight.done and flight.task is not None:
            flight.task.cancel()

    def discard(self, key: str, flight: Flight) -> None:
        if self._inflight.get(key) is flight:
            del self._inflight[key]
