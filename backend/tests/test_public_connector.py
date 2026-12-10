import pytest

from orchestrator_api import agent_tools
from orchestrator_api.agent_tools import ServerAccess, ToolServerError, connect_public_mcp


@pytest.mark.anyio
async def test_public_connector_refuses_a_name_that_now_leads_to_a_private_address(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    async def private(host: str, port: int) -> list[tuple]:
        return [(None, None, None, None, ("127.0.0.1", port))]

    monkeypatch.setattr(agent_tools.anyio, "getaddrinfo", private)
    with pytest.raises(ToolServerError) as caught:
        async with connect_public_mcp(ServerAccess("https://tools.example.com/mcp")):
            pass
    assert caught.value.code == "server_not_public"
