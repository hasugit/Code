"""Token counting (tiktoken when available, character heuristic otherwise).

tiktoken does not ship Claude's tokenizer, so counts are an approximation.
TOKEN_MULTIPLIER (default 1.1) compensates for the typical undercount.
"""
from __future__ import annotations

import hashlib
import json
import logging
import math
from collections import OrderedDict
from typing import Any

log = logging.getLogger("proxy.tokens")

# Rough flat cost for non-text payloads (base64 images / documents) and per-message framing.
_BINARY_BLOCK_TOKENS = 1500
_MESSAGE_OVERHEAD = 4


class TokenCounter:
    def __init__(self, encoding_name: str = "cl100k_base", multiplier: float = 1.1) -> None:
        self._mult = multiplier
        self._enc = None
        # Small digest-keyed memo: chat history is re-counted on every turn.
        self._memo: "OrderedDict[bytes, int]" = OrderedDict()
        try:
            import tiktoken

            self._enc = tiktoken.get_encoding(encoding_name)
        except Exception as exc:  # offline, missing package, unknown encoding...
            log.warning("tiktoken unavailable (%s); falling back to ~3.5 chars/token heuristic", exc)

    @property
    def backend(self) -> str:
        return "tiktoken" if self._enc is not None else "heuristic"

    def count_text(self, text: str) -> int:
        if not text:
            return 0
        digest = hashlib.blake2b(text.encode("utf-8", "surrogatepass"), digest_size=16).digest()
        hit = self._memo.get(digest)
        if hit is not None:
            self._memo.move_to_end(digest)
            return hit
        if self._enc is not None:
            raw = len(self._enc.encode(text, disallowed_special=()))
        else:
            raw = math.ceil(len(text) / 3.5)
        n = int(math.ceil(raw * self._mult))
        self._memo[digest] = n
        if len(self._memo) > 8192:
            self._memo.popitem(last=False)
        return n

    def count_content(self, content: Any) -> int:
        """Count a message `content` / system value (str, list of blocks, or nested tool_result)."""
        if content is None:
            return 0
        if isinstance(content, str):
            return self.count_text(content)
        if isinstance(content, list):
            return sum(self.count_content(b) for b in content)
        if isinstance(content, dict):
            t = content.get("type")
            if t == "text":
                return self.count_text(content.get("text", ""))
            if t == "thinking":
                return self.count_text(content.get("thinking", ""))
            if t == "tool_use":
                return self.count_text(content.get("name", "")) + self.count_text(
                    json.dumps(content.get("input", {}), ensure_ascii=False, separators=(",", ":"))
                )
            if t == "tool_result":
                return self.count_content(content.get("content"))
            if t in {"image", "document"}:
                return _BINARY_BLOCK_TOKENS
            # Unknown block type: count its JSON form (cheap upper bound).
            return self.count_text(json.dumps(content, ensure_ascii=False, default=str))
        return 0

    def count_message(self, message: dict) -> int:
        return _MESSAGE_OVERHEAD + self.count_content(message.get("content"))

    def count_request(self, body: dict) -> int:
        """System prompt + messages (tools are never modified, so they are excluded)."""
        total = self.count_content(body.get("system"))
        for m in body.get("messages") or []:
            if isinstance(m, dict):
                total += self.count_message(m)
        return total
