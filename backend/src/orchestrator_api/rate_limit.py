"""Simple request limits, held in memory.

Limits apply per server process and reset on restart. Hosting with several processes will need a
shared store. Behind a proxy, set ``ORCHESTRATOR_CLIENT_IP_HEADER`` so callers are told apart.
"""

import math
import time
from collections import deque
from collections.abc import Callable

from fastapi import HTTPException, Request, status

_MAX_TRACKED_BEFORE_CLEANUP = 10_000


class RateLimiter:
    def __init__(
        self, limit: int, window_seconds: int, clock: Callable[[], float] = time.monotonic
    ) -> None:
        self._limit = limit
        self._window = window_seconds
        self._clock = clock
        self._attempts: dict[str, deque[float]] = {}

    def seconds_to_wait(self, key: str) -> int:
        """Record an attempt and return 0, or return the wait if the limit has been reached."""
        now = self._clock()
        if len(self._attempts) >= _MAX_TRACKED_BEFORE_CLEANUP:
            self._remove_expired(now)

        attempts = self._attempts.setdefault(key, deque())
        while attempts and attempts[0] <= now - self._window:
            attempts.popleft()
        if len(attempts) >= self._limit:
            return max(1, math.ceil(attempts[0] + self._window - now))
        attempts.append(now)
        return 0

    def _remove_expired(self, now: float) -> None:
        self._attempts = {
            key: attempts
            for key, attempts in self._attempts.items()
            if attempts and attempts[-1] > now - self._window
        }


def enforce(limiter: RateLimiter, key: str) -> None:
    wait = limiter.seconds_to_wait(key)
    if wait:
        raise HTTPException(
            status.HTTP_429_TOO_MANY_REQUESTS,
            detail="Too many attempts. Try again shortly.",
            headers={"Retry-After": str(wait)},
        )


def client_address(request: Request) -> str:
    """The caller's address. Behind a proxy, from the header the proxy sets, if one is set up."""
    header = getattr(request.app.state, "client_ip_header", None)
    if header:
        forwarded = request.headers.get(header, "").split(",")[0].strip()
        if forwarded:
            return forwarded
    return request.client.host if request.client else "unknown"


def limit_auth_attempts(request: Request) -> None:
    enforce(request.app.state.auth_rate_limiter, client_address(request))
