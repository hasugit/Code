"""Configuration loaded from environment variables (see .env.example)."""
from __future__ import annotations

import os
from dataclasses import dataclass


def _env_str(name: str, default: str = "") -> str:
    return os.getenv(name, default).strip()


def _env_int(name: str, default: int) -> int:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    try:
        return int(raw)
    except ValueError as exc:
        raise ValueError(f"{name} must be an integer, got {raw!r}") from exc


def _env_float(name: str, default: float) -> float:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    try:
        return float(raw)
    except ValueError as exc:
        raise ValueError(f"{name} must be a number, got {raw!r}") from exc


def _env_bool(name: str, default: bool) -> bool:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def normalize_base_url(raw: str) -> str:
    """Strip trailing slashes and a trailing /v1 (same rule the Android app uses)."""
    url = raw.strip().rstrip("/")
    if url.endswith("/v1"):
        url = url[: -len("/v1")]
    return url


@dataclass(frozen=True)
class Settings:
    # --- upstream ---
    api_key: str                  # API_KEY: if set, replaces the client's credentials
    base_url: str                 # BASE_URL: upstream host, e.g. https://api.anthropic.com
    upstream_auth: str            # UPSTREAM_AUTH: "x-api-key" or "bearer" (how API_KEY is sent)
    upstream_timeout: float       # UPSTREAM_TIMEOUT: read timeout (s) between upstream chunks
    # --- inbound protection ---
    proxy_auth_token: str         # PROXY_AUTH_TOKEN: optional shared secret clients must present
    # --- cache / coalescing ---
    cache_ttl: int                # CACHE_TTL: seconds; 0 disables the response cache
    cache_max_entries: int        # CACHE_MAX_ENTRIES
    cache_max_bytes: int          # CACHE_MAX_BYTES
    cache_only_deterministic: bool  # CACHE_ONLY_DETERMINISTIC: cache/coalesce only temperature == 0
    # --- prompt optimisation ---
    max_history_tokens: int       # MAX_HISTORY_TOKENS: 0 disables history trimming
    trim_target_ratio: float      # TRIM_TARGET_RATIO: trim down to ratio * budget (hysteresis)
    keep_first_message: bool      # KEEP_FIRST_MESSAGE: never drop the first user message
    compress_whitespace: bool     # COMPRESS_WHITESPACE
    collapse_inner_spaces: bool   # COLLAPSE_INNER_SPACES: also squeeze runs of spaces inside lines
    dedup_system: bool            # DEDUP_SYSTEM
    tiktoken_encoding: str        # TIKTOKEN_ENCODING
    token_multiplier: float       # TOKEN_MULTIPLIER: safety factor (tiktoken undercounts Claude)
    # --- misc ---
    log_level: str                # LOG_LEVEL

    @classmethod
    def from_env(cls) -> "Settings":
        s = cls(
            api_key=_env_str("API_KEY"),
            base_url=normalize_base_url(_env_str("BASE_URL", "https://api.anthropic.com")),
            upstream_auth=_env_str("UPSTREAM_AUTH", "x-api-key").lower(),
            upstream_timeout=_env_float("UPSTREAM_TIMEOUT", 600.0),
            proxy_auth_token=_env_str("PROXY_AUTH_TOKEN"),
            cache_ttl=_env_int("CACHE_TTL", 3600),
            cache_max_entries=_env_int("CACHE_MAX_ENTRIES", 1000),
            cache_max_bytes=_env_int("CACHE_MAX_BYTES", 256 * 1024 * 1024),
            cache_only_deterministic=_env_bool("CACHE_ONLY_DETERMINISTIC", False),
            max_history_tokens=_env_int("MAX_HISTORY_TOKENS", 60000),
            trim_target_ratio=_env_float("TRIM_TARGET_RATIO", 0.7),
            keep_first_message=_env_bool("KEEP_FIRST_MESSAGE", True),
            compress_whitespace=_env_bool("COMPRESS_WHITESPACE", True),
            collapse_inner_spaces=_env_bool("COLLAPSE_INNER_SPACES", False),
            dedup_system=_env_bool("DEDUP_SYSTEM", True),
            tiktoken_encoding=_env_str("TIKTOKEN_ENCODING", "cl100k_base"),
            token_multiplier=_env_float("TOKEN_MULTIPLIER", 1.1),
            log_level=_env_str("LOG_LEVEL", "INFO").upper(),
        )
        s.validate()
        return s

    def validate(self) -> None:
        if self.upstream_auth not in {"x-api-key", "bearer"}:
            raise ValueError("UPSTREAM_AUTH must be 'x-api-key' or 'bearer'")
        if self.proxy_auth_token and not self.api_key:
            raise ValueError("PROXY_AUTH_TOKEN requires API_KEY (clients' own keys are not forwarded)")
        if not (0.1 <= self.trim_target_ratio <= 1.0):
            raise ValueError("TRIM_TARGET_RATIO must be between 0.1 and 1.0")
