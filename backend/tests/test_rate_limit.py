from typing import Any

from orchestrator_api.rate_limit import RateLimiter


class Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


def test_allows_up_to_the_limit_then_gives_the_wait() -> None:
    clock = Clock()
    limiter = RateLimiter(limit=2, window_seconds=60, clock=clock)
    assert limiter.seconds_to_wait("a") == 0
    clock.now += 10
    assert limiter.seconds_to_wait("a") == 0
    assert limiter.seconds_to_wait("a") == 50


def test_attempts_free_up_as_the_window_moves() -> None:
    clock = Clock()
    limiter = RateLimiter(limit=1, window_seconds=60, clock=clock)
    assert limiter.seconds_to_wait("a") == 0
    clock.now += 59.5
    assert limiter.seconds_to_wait("a") == 1
    clock.now += 0.5
    assert limiter.seconds_to_wait("a") == 0


def test_refused_attempts_do_not_extend_the_wait() -> None:
    clock = Clock()
    limiter = RateLimiter(limit=1, window_seconds=60, clock=clock)
    limiter.seconds_to_wait("a")
    for _ in range(5):
        limiter.seconds_to_wait("a")
    clock.now += 60
    assert limiter.seconds_to_wait("a") == 0


def test_each_key_has_its_own_limit() -> None:
    limiter = RateLimiter(limit=1, window_seconds=60, clock=Clock())
    assert limiter.seconds_to_wait("a") == 0
    assert limiter.seconds_to_wait("b") == 0


def test_old_entries_are_cleaned_up(monkeypatch) -> None:
    monkeypatch.setattr("orchestrator_api.rate_limit._MAX_TRACKED_BEFORE_CLEANUP", 3)
    clock = Clock()
    limiter = RateLimiter(limit=1, window_seconds=60, clock=clock)
    for key in ("a", "b", "c"):
        limiter.seconds_to_wait(key)
    clock.now += 61
    limiter.seconds_to_wait("d")
    assert set(limiter._attempts) == {"d"}


def _request(headers: dict[str, str], header_setting: str | None) -> Any:
    from types import SimpleNamespace

    from starlette.requests import Request

    scope = {
        "type": "http",
        "headers": [(k.lower().encode(), v.encode()) for k, v in headers.items()],
        "client": ("10.0.0.1", 1234),
        "app": SimpleNamespace(state=SimpleNamespace(client_ip_header=header_setting)),
    }
    return Request(scope)


def test_client_address_is_the_connection_without_a_proxy_header() -> None:
    from orchestrator_api.rate_limit import client_address

    request = _request({"True-Client-IP": "203.0.113.9"}, None)
    assert client_address(request) == "10.0.0.1"


def test_client_address_comes_from_the_proxy_header_when_set_up() -> None:
    from orchestrator_api.rate_limit import client_address

    request = _request({"True-Client-IP": "203.0.113.9, 10.1.1.1"}, "True-Client-IP")
    assert client_address(request) == "203.0.113.9"
    assert client_address(_request({}, "True-Client-IP")) == "10.0.0.1"
