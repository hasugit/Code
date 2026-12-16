"""Prompt trimming / compression applied before caching and forwarding.

Pipeline (each step is individually switchable via Settings):
  1. dedup_system          - drop duplicated system blocks / paragraphs
  2. squeeze whitespace    - trailing spaces, blank-line runs (code indentation is preserved)
  3. trim_history          - drop the oldest messages once the history exceeds the token budget
"""
from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any

from .config import Settings
from .tokens import TokenCounter

_TRAILING_WS = re.compile(r"[ \t]+(?=\n)")
_BLANK_RUNS = re.compile(r"\n{3,}")
_INNER_SPACES = re.compile(r"(?<=\S)[ \t]{2,}(?=\S)")
_MIN_DEDUP_PARAGRAPH = 40  # never dedupe short lines such as headings or "---"
_SIGNED_TYPES = {"thinking", "redacted_thinking"}  # must be passed back to the API untouched


@dataclass
class OptimizeReport:
    tokens_before: int = 0
    tokens_after: int = 0
    dropped_messages: int = 0

    @property
    def saved(self) -> int:
        return max(0, self.tokens_before - self.tokens_after)


# ----------------------------------------------------------------------------- whitespace
def squeeze(text: str, collapse_inner: bool = False) -> str:
    """Normalise whitespace without touching leading indentation."""
    out = text.replace("\r\n", "\n")
    out = _TRAILING_WS.sub("", out)
    out = _BLANK_RUNS.sub("\n\n", out)
    if collapse_inner:
        out = _INNER_SPACES.sub(" ", out)
    out = out.rstrip().lstrip("\n")
    return out if out else text  # never produce an empty text block (the API rejects them)


def _squeeze_content(content: Any, collapse_inner: bool) -> Any:
    if isinstance(content, str):
        return squeeze(content, collapse_inner)
    if not isinstance(content, list):
        return content
    result = []
    for block in content:
        if isinstance(block, dict):
            btype = block.get("type")
            if btype == "text" and isinstance(block.get("text"), str):
                block = {**block, "text": squeeze(block["text"], collapse_inner)}
            elif btype == "tool_result":
                block = {**block, "content": _squeeze_content(block.get("content"), collapse_inner)}
        result.append(block)
    return result


def _has_signed_block(content: Any) -> bool:
    return isinstance(content, list) and any(
        isinstance(b, dict) and b.get("type") in _SIGNED_TYPES for b in content
    )


# ----------------------------------------------------------------------------- system dedup
def _norm(text: str) -> str:
    return " ".join(text.split())


def dedup_system(system: Any) -> Any:
    """Remove duplicated system instructions (identical blocks, or repeated paragraphs in a string)."""
    if isinstance(system, str):
        seen: set[str] = set()
        kept: list[str] = []
        for para in re.split(r"\n{2,}", system):
            key = _norm(para)
            if len(key) >= _MIN_DEDUP_PARAGRAPH:
                if key in seen:
                    continue
                seen.add(key)
            kept.append(para)
        return "\n\n".join(kept)
    if isinstance(system, list):
        seen_blocks: set[str] = set()
        out = []
        for block in system:
            if isinstance(block, dict) and block.get("type") == "text":
                key = _norm(block.get("text", ""))
                if key in seen_blocks:
                    continue
                seen_blocks.add(key)
            out.append(block)
        return out
    return system


# ----------------------------------------------------------------------------- history trimming
def _has_tool_result(msg: dict) -> bool:
    c = msg.get("content")
    return isinstance(c, list) and any(isinstance(b, dict) and b.get("type") == "tool_result" for b in c)


def _valid_start(msg: dict, keep_first: bool) -> bool:
    """Can `msg` be the first message after a cut? A tool_result without its tool_use is rejected by the API."""
    if _has_tool_result(msg):
        return False
    return keep_first or msg.get("role") == "user"


def trim_history(
    messages: list,
    max_tokens: int,
    counter: TokenCounter,
    target_ratio: float,
    keep_first: bool,
) -> tuple[list, int]:
    """Drop the oldest messages once the history exceeds `max_tokens`.

    When over budget we trim down to max_tokens * target_ratio (not just to the limit) so the
    kept prefix stays byte-identical for several turns and Anthropic's own prompt cache keeps hitting.
    The cut never separates a tool_use from its tool_result and the newest message is always kept.
    Returns (messages, dropped_count).
    """
    n = len(messages)
    if max_tokens <= 0 or n < 2 or not all(isinstance(m, dict) for m in messages):
        return messages, 0
    counts = [counter.count_message(m) for m in messages]
    running = sum(counts)
    if running <= max_tokens:
        return messages, 0

    target = int(max_tokens * target_ratio)
    head = 1 if keep_first else 0
    start = head
    while running > target and start < n - 1:
        running -= counts[start]
        start += 1

    cut = start
    while cut < n and not _valid_start(messages[cut], keep_first):  # move forward to a safe boundary
        cut += 1
    if cut >= n:  # no safe boundary ahead: keep more history instead
        cut = start - 1
        while cut >= head and not _valid_start(messages[cut], keep_first):
            cut -= 1
        if cut < head:
            return messages, 0
    if cut <= head:
        return messages, 0
    return messages[:head] + messages[cut:], cut - head


# ----------------------------------------------------------------------------- entry point
def optimize_request(body: dict, settings: Settings, counter: TokenCounter) -> tuple[dict, OptimizeReport]:
    """Return an optimised copy of `body` (the input is never mutated) plus a savings report."""
    report = OptimizeReport(tokens_before=counter.count_request(body))
    out = dict(body)

    if "system" in out:
        system = out["system"]
        if settings.dedup_system:
            system = dedup_system(system)
        if settings.compress_whitespace:
            system = _squeeze_content(system, settings.collapse_inner_spaces)
        out["system"] = system

    messages = out.get("messages")
    if isinstance(messages, list):
        new_msgs = []
        for m in messages:
            if isinstance(m, dict) and settings.compress_whitespace and not _has_signed_block(m.get("content")):
                m = {**m, "content": _squeeze_content(m.get("content"), settings.collapse_inner_spaces)}
            new_msgs.append(m)
        new_msgs, dropped = trim_history(
            new_msgs,
            settings.max_history_tokens,
            counter,
            settings.trim_target_ratio,
            settings.keep_first_message,
        )
        out["messages"] = new_msgs
        report.dropped_messages = dropped

    report.tokens_after = counter.count_request(out)
    return out, report
