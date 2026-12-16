################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
#  limitations under the License.
#################################################################################
"""Contract tests for the declared Ollama embedding parameters."""

import json
import socket
import threading
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, ClassVar
from unittest.mock import MagicMock, PropertyMock, patch
from urllib.parse import urlsplit

import httpx
import pytest
from ollama import EmbedResponse

from flink_agents.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agents.api.resource_context import ResourceContext
from flink_agents.integrations.embedding_models.local import ollama_embedding_model
from flink_agents.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingConnectionConfiguration,
    OllamaEmbeddingModelConnection,
    OllamaEmbeddingModelSetup,
    OllamaEmbeddingSetupConfiguration,
)
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider

HOST = "http://ollama.example:11434"


def _provide(
    clazz: str, context: ResourceContext | None = None, **arguments: Any
) -> Resource:
    """Construct a resource through the framework provider, as a plan does."""
    provider = PythonResourceProvider.get(
        "resource", ResourceDescriptor(clazz=clazz, **arguments)
    )
    return provider.provide(
        context or MagicMock(spec=ResourceContext), AgentConfiguration()
    )


def _setup_over(
    connection: OllamaEmbeddingModelConnection, **arguments: Any
) -> OllamaEmbeddingModelSetup:
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = _provide(
        ResourceName.EmbeddingModel.OLLAMA_SETUP,
        context,
        connection="conn",
        **arguments,
    )
    setup.open()
    return setup


@pytest.fixture
def client() -> Iterator[MagicMock]:
    """Patch the Ollama client and answer every embed with one vector."""
    with patch.object(
        OllamaEmbeddingModelConnection, "client", new_callable=PropertyMock
    ) as prop:
        prop.return_value.embed.return_value = EmbedResponse(embeddings=[[0.1]])
        yield prop.return_value


def test_connection_without_host_fails_at_creation() -> None:
    with pytest.raises(TypeError, match="host"):
        _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION)
    with pytest.raises(ValueError, match="host"):
        OllamaEmbeddingConnectionConfiguration.from_arguments({})


@pytest.mark.parametrize(
    ("host", "message"),
    [
        ("", "host: expected a non-empty URL"),
        (11434, "host: expected a string"),
        (True, "host: expected a string"),
        (b"http://localhost:11434", "host: expected a string"),
        (["http://localhost:11434"], "host: expected a string"),
        (None, "host"),
    ],
)
def test_connection_rejects_invalid_host(host: Any, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)
    with pytest.raises(ValueError, match=message):
        OllamaEmbeddingConnectionConfiguration.from_arguments({"host": host})


def test_connection_rejects_empty_host_with_exact_message() -> None:
    message = "^host: expected a non-empty URL$"
    with pytest.raises(ValueError, match=message):
        OllamaEmbeddingConnectionConfiguration.from_arguments({"host": ""})
    with pytest.raises(ValueError, match=message):
        OllamaEmbeddingModelConnection(host="")


# Hosts the connection accepts. Keep identical to ACCEPTED_HOSTS in
# OllamaEmbeddingModelConnectionTest.java so Java and Python accept the same hosts.
ACCEPTED_HOSTS = [
    "http://localhost:11434",
    "https://localhost:11434/",
    "http://LOCALHOST:11434",
    "http://127.0.0.1:11434",
    "http://[::1]:11434",
    "http://[::1]",
    "http://[::ffff:1.2.3.4]:11434",
    "http://[FE80::A]:11434",
    "http://ollama",
    "http://my-host.example.com:11434/",
    "http://localhost:11434/ollama",
    "https://ollama.internal:443/base/",
    "http://localhost:65535",
    "http://localhost:1",
    "http://xn--bcher-kva.example",
    "http://localhost.",
    "http://[::]",
    "http://[1:2:3:4:5:6:7::]",
    "http://[::1:2:3:4:5:6:7]",
    "http://[1:2:3:4:5:6:1.2.3.4]",
    "http://a.b.",
    "http://1.2.3.4",
    "http://0.0.0.0:1",
    "http://x/%41",
    "http://localhost:00080",
    "http://4f3c2a1b9d8e:11434",
    "http://1abc",
    "http://123abc.example",
    "http://localhost/...",
    "http://localhost/%2e%2e%2e",
    "http://1abc.",
    "http://1-2",
    "http://0xg",
]

# Hosts the connection rejects. Keep identical to REJECTED_HOSTS in
# OllamaEmbeddingModelConnectionTest.java so Java and Python reject the same hosts.
# Includes hosts that a URL parser fills in with a default (localhost:11434,
# example.com, my_host), hosts with an empty server (http://:11434, http://@,
# http://user@), names Java cannot route (a..b, -a, a.1b, 1abc.2def), names of only
# digits and dots that are not IPv4 (123, 999.1.1.1),
# an IPv6 zone id, non-ASCII characters that case-fold to ASCII (U+212A, U+017F),
# and ports 0, 65536 and empty.
REJECTED_HOSTS = [
    "http://user:pass@localhost:11434",
    "http://user@localhost",
    "http://user:p%40ss@localhost:11434",
    "http://[::1]/p@q",
    "http://localhost:11434@evil.com",
    "http://u@localhost",
    "http://localhost//",
    "http://localhost//a",
    "http://localhost/a//",
    "http://localhost/./a",
    "http://localhost/a/..",
    "http://localhost/a/../b",
    "http://localhost/..",
    "http://localhost/%2e/a",
    "http://localhost/a/%2E%2E",
    "HTTP://LOCALHOST:11434",
    "hTTpS://Localhost",
    "HTTP://LOCALHOST",
    "Http://localhost:11434",
    "localhost:11434",
    "example.com",
    "my_host",
    "http://:11434",
    "http://@",
    "http://@:11434",
    "http://user@",
    "http://user:pass@:11434",
    "http://",
    "http:///path",
    "http:/localhost",
    "ftp://localhost",
    "http://my_host:11434",
    "http://bad host",
    " http://localhost:11434",
    "http://localhost:11434 ",
    "http://localhost:",
    "http://localhost:0",
    "http://localhost:65536",
    "http://localhost:99999",
    "http://localhost:abc",
    "http://localhost:+80",
    "http://localhost?x=1",
    "http://localhost#f",
    "http://[::1",
    "http://[]:11434",
    "http://[1:2:3]:11434",
    "http://[fe80::1%25en0]:11434",
    "http://a@b@localhost",
    "http://us%zz@localhost",
    "http://localhost/a|b",
    "http://localhost/a%zz",
    "http://caf\u00e9.local",
    "http://\u212aelvin",
    "http://exa%41mple",
    "http://a..b",
    "http://-a",
    "http://a-",
    "http://a.1b",
    "http://999.1.1.1",
    "http://1.2.3",
    "http://123",
    "http://01.2.3.4",
    "http://01.1.1.1",
    "http://1.2.3.4.5",
    "http://1abc.2def",
    "http://a.1b.",
    "http://0x7f000001",
    "http://0X7F000001:11434",
    "http://0x0",
    "http://[::1.2.3.04]",
    "http://[1:2:3:4:5:6:7:1.2.3.4]",
    "http://[::1.2.3]",
    "http://[:::1]",
    "http://[1::2::3]",
    "http://[::1]x",
    "http://[::1]:",
    "http://localhost..",
    " ",
    "http://\tlocalhost",
    "http://localhost\x7f",
    "http://localhost:123456",
    "http://[::1]]",
    "http://[[::1]]",
    "http://x%4",
    "http\u017f://localhost:11434",
    "http\u212a://localhost:11434",
    "http://1.2.3.4.",
    "http://[::1%en0]:11434",
    "http://x.123",
]


def _rejected_message(host: str) -> str:
    return f"host: expected a URL such as http://localhost:11434, got '{host}'"


def test_host_lists_are_disjoint() -> None:
    assert not set(ACCEPTED_HOSTS) & set(REJECTED_HOSTS)
    assert len(ACCEPTED_HOSTS) == 33
    assert len(REJECTED_HOSTS) == 89


# The URL each accepted host sends embed requests to, as scheme, lowercase host,
# effective port and raw path. Keep identical to EXPECTED_EMBED_URLS in
# OllamaEmbeddingModelConnectionTest.java so Java and Python call the same URL
# for the same host.
EXPECTED_EMBED_URLS = [
    ("http://localhost:11434", "http://localhost:11434/api/embed"),
    ("https://localhost:11434/", "https://localhost:11434/api/embed"),
    ("http://LOCALHOST:11434", "http://localhost:11434/api/embed"),
    ("http://127.0.0.1:11434", "http://127.0.0.1:11434/api/embed"),
    ("http://[::1]:11434", "http://[::1]:11434/api/embed"),
    ("http://[::1]", "http://[::1]:80/api/embed"),
    ("http://[::ffff:1.2.3.4]:11434", "http://[::ffff:1.2.3.4]:11434/api/embed"),
    ("http://[FE80::A]:11434", "http://[fe80::a]:11434/api/embed"),
    ("http://ollama", "http://ollama:80/api/embed"),
    (
        "http://my-host.example.com:11434/",
        "http://my-host.example.com:11434/api/embed",
    ),
    ("http://localhost:11434/ollama", "http://localhost:11434/ollama/api/embed"),
    (
        "https://ollama.internal:443/base/",
        "https://ollama.internal:443/base/api/embed",
    ),
    ("http://localhost:65535", "http://localhost:65535/api/embed"),
    ("http://localhost:1", "http://localhost:1/api/embed"),
    ("http://xn--bcher-kva.example", "http://xn--bcher-kva.example:80/api/embed"),
    ("http://localhost.", "http://localhost.:80/api/embed"),
    ("http://[::]", "http://[::]:80/api/embed"),
    ("http://[1:2:3:4:5:6:7::]", "http://[1:2:3:4:5:6:7::]:80/api/embed"),
    ("http://[::1:2:3:4:5:6:7]", "http://[::1:2:3:4:5:6:7]:80/api/embed"),
    ("http://[1:2:3:4:5:6:1.2.3.4]", "http://[1:2:3:4:5:6:1.2.3.4]:80/api/embed"),
    ("http://a.b.", "http://a.b.:80/api/embed"),
    ("http://1.2.3.4", "http://1.2.3.4:80/api/embed"),
    ("http://0.0.0.0:1", "http://0.0.0.0:1/api/embed"),
    ("http://x/%41", "http://x:80/%41/api/embed"),
    ("http://localhost:00080", "http://localhost:80/api/embed"),
    ("http://4f3c2a1b9d8e:11434", "http://4f3c2a1b9d8e:11434/api/embed"),
    ("http://1abc", "http://1abc:80/api/embed"),
    ("http://123abc.example", "http://123abc.example:80/api/embed"),
    ("http://localhost/...", "http://localhost:80/.../api/embed"),
    ("http://localhost/%2e%2e%2e", "http://localhost:80/%2e%2e%2e/api/embed"),
    ("http://1abc.", "http://1abc.:80/api/embed"),
    ("http://1-2", "http://1-2:80/api/embed"),
    ("http://0xg", "http://0xg:80/api/embed"),
]


def _effective_url(url: httpx.URL) -> str:
    """Render a URL as scheme, lowercase host, effective port and raw path."""
    host = url.raw_host.decode("ascii").lower()
    if ":" in host:
        host = f"[{host}]"
    port = url.port or (443 if url.scheme == "https" else 80)
    return f"{url.scheme}://{host}:{port}{url.raw_path.decode('ascii')}"


def _embed_url(host: str) -> str:
    connection = OllamaEmbeddingModelConnection(host=host)
    request = connection.client._client.build_request("POST", "/api/embed")
    return _effective_url(request.url)


def test_expected_embed_urls_cover_accepted_hosts() -> None:
    assert all(len(pair) == 2 for pair in EXPECTED_EMBED_URLS)
    assert [host for host, _ in EXPECTED_EMBED_URLS] == ACCEPTED_HOSTS


@pytest.mark.parametrize(("host", "expected"), EXPECTED_EMBED_URLS)
def test_accepted_host_embed_url(host: str, expected: str) -> None:
    assert _embed_url(host) == expected


@pytest.mark.parametrize(
    ("host", "expected"),
    [
        ("http://ollama.example", "http://ollama.example:80/api/embed"),
        ("http://ollama.example/", "http://ollama.example:80/api/embed"),
        ("https://ollama.example", "https://ollama.example:443/api/embed"),
        ("https://ollama.example/", "https://ollama.example:443/api/embed"),
        ("https://ollama.example/base", "https://ollama.example:443/base/api/embed"),
    ],
)
def test_host_without_port_uses_scheme_default(host: str, expected: str) -> None:
    assert _embed_url(host) == expected


class _RecordingHandler(BaseHTTPRequestHandler):
    """Record each raw request target and answer with one embedding."""

    targets: ClassVar[list[str]]

    def do_POST(self) -> None:
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        self.targets.append(f"{self.command} {self.path}")
        body = json.dumps({"embeddings": [[0.1]]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args: Any) -> None:
        pass


class _IPv6Server(ThreadingHTTPServer):
    address_family = socket.AF_INET6


@pytest.mark.parametrize(
    ("address", "path", "target"),
    [
        ("127.0.0.1", "", "/api/embed"),
        ("127.0.0.1", "/", "/api/embed"),
        ("127.0.0.1", "/ollama", "/ollama/api/embed"),
        ("127.0.0.1", "/ollama/", "/ollama/api/embed"),
        ("127.0.0.1", "/x/%41", "/x/%41/api/embed"),
        ("[::1]", "", "/api/embed"),
    ],
)
def test_embed_request_path_on_the_wire(
    monkeypatch: pytest.MonkeyPatch, address: str, path: str, target: str
) -> None:
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY"):
        monkeypatch.delenv(name, raising=False)
        monkeypatch.delenv(name.lower(), raising=False)
    # With no proxy variables set, urllib.request.getproxies() falls back to the
    # macOS or Windows system proxy settings. NO_PROXY=* keeps loopback traffic
    # direct either way.
    monkeypatch.setenv("NO_PROXY", "*")
    monkeypatch.setenv("no_proxy", "*")
    handler = type("Handler", (_RecordingHandler,), {"targets": []})
    server_class = _IPv6Server if address.startswith("[") else ThreadingHTTPServer
    try:
        server = server_class((address.strip("[]"), 0), handler)
    except OSError as error:
        pytest.skip(f"{address} loopback unavailable: {error}")
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        port = server.server_address[1]
        connection = OllamaEmbeddingModelConnection(
            host=f"http://{address}:{port}{path}", timeout=10
        )
        result = connection.embed("text", model="m")
        assert result.embeddings == [0.1]
        assert handler.targets == [f"POST {target}"]
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


@pytest.mark.parametrize("host", ACCEPTED_HOSTS)
def test_connection_accepts_host(host: str) -> None:
    config = OllamaEmbeddingConnectionConfiguration.from_arguments({"host": host})
    assert config.get(OllamaEmbeddingConnectionConfiguration.HOST) == host
    assert OllamaEmbeddingModelConnection(host=host).host == host
    # Mirrors the Java check that the embed URI built from the host has a host.
    base_url = host[:-1] if host.endswith("/") else host
    assert urlsplit(base_url + "/api/embed").hostname


@pytest.mark.parametrize("host", REJECTED_HOSTS)
def test_connection_rejects_invalid_host_url(host: str) -> None:
    with pytest.raises(ValueError) as error:
        OllamaEmbeddingConnectionConfiguration.from_arguments({"host": host})
    assert str(error.value) == _rejected_message(host)
    with pytest.raises(ValueError) as error:
        OllamaEmbeddingModelConnection(host=host)
    assert str(error.value) == _rejected_message(host)


@pytest.mark.parametrize(
    "host",
    [
        "http://localhost:11434",
        "https://ollama.internal:443/base/",
        "http://[::1]:11434",
    ],
)
def test_provider_accepts_host(host: str) -> None:
    provided = _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)
    assert provided.host == host


@pytest.mark.parametrize(
    "host",
    [
        "localhost:11434",
        "my_host",
        "http://:11434",
        "http://@",
        "http://user@",
        "http://user:pass@localhost:11434",
        "http://localhost/a/../b",
        "http://[fe80::1%25en0]:11434",
        "http://\u212aelvin",
        "http://localhost:0",
        " ",
    ],
)
def test_provider_rejects_invalid_host(host: str) -> None:
    with pytest.raises(ValueError) as error:
        _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)
    assert str(error.value) == _rejected_message(host)


@pytest.mark.parametrize(
    ("arguments", "timeout"),
    [({}, 60.0), ({"timeout": 7}, 7.0), ({"timeout": "2.5"}, 2.5)],
)
def test_client_uses_host_and_timeout(
    arguments: dict[str, Any], timeout: float
) -> None:
    connection = _provide(
        ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=HOST, **arguments
    )
    assert connection.timeout == timeout
    with patch.object(ollama_embedding_model, "Client") as client_class:
        client_class.return_value.embed.return_value = EmbedResponse(embeddings=[[0.1]])
        connection.embed("text", model="m")
    client_class.assert_called_once_with(host=HOST, timeout=timeout)


def test_timeout_accepts_upper_bound() -> None:
    connection = _provide(
        ResourceName.EmbeddingModel.OLLAMA_CONNECTION,
        host=HOST,
        timeout=86_400,
    )
    assert connection.timeout == 86_400.0


def test_base_url_is_rejected() -> None:
    with pytest.raises(ValueError, match="base_url"):
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=HOST, base_url=HOST
        )


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("timeout", 0),
        ("timeout", -1),
        ("timeout", "abc"),
        ("timeout", True),
        ("timeout", None),
        ("timeout", 86_400.5),
        ("request_timeout", 10),
        ("think", True),
        ("name", "x"),
        ("base_url", HOST),
    ],
)
def test_connection_rejects_invalid_or_unknown_parameters(key: str, value: Any) -> None:
    with pytest.raises(ValueError, match=key):
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=HOST, **{key: value}
        )


@pytest.mark.parametrize(
    "arguments",
    [
        {},
        {"model": None},
        {"additional_kwargs": {"model": None}},
        {"model": "x", "additional_kwargs": {"model": None}},
    ],
)
def test_setup_model_defaults(arguments: dict[str, Any]) -> None:
    setup = _provide(
        ResourceName.EmbeddingModel.OLLAMA_SETUP, connection="conn", **arguments
    )
    assert setup.model == "nomic-embed-text"


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        ({"connection": 3}, "connection: expected a string"),
        ({"connection": "  "}, "Embedding model setup connection must not be blank."),
        ({"connection": "conn", "model": 3}, "model: expected a string"),
        (
            {"connection": "conn", "model": " "},
            "Embedding model setup model must not be blank.",
        ),
    ],
)
def test_setup_rejects_invalid_connection_or_model(
    arguments: dict[str, Any], message: str
) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(ResourceName.EmbeddingModel.OLLAMA_SETUP, **arguments)


@pytest.mark.parametrize(
    ("key", "value", "message"),
    [
        ("truncate", "yes", "truncate"),
        ("truncate", 1, "truncate"),
        ("truncate", None, "truncate"),
        (
            "keep_alive",
            True,
            "keep_alive: expected a duration string or number of seconds",
        ),
        (
            "keep_alive",
            float("nan"),
            "keep_alive: expected a duration string or number of seconds",
        ),
        (
            "keep_alive",
            ["5m"],
            "keep_alive: expected a duration string or number of seconds",
        ),
        *(
            (
                "keep_alive",
                value,
                "keep_alive: expected a duration string or number of seconds",
            )
            for value in (
                float("inf"),
                float("-inf"),
                10**400,
                -(10**400),
                2**1024 - 2**970,
            )
        ),
        ("keep_alive", "", "keep_alive: expected a non-blank duration"),
        ("keep_alive", "   ", "keep_alive: expected a non-blank duration"),
        ("additional_kwargs", [1], "additional_kwargs"),
        ("additional_kwargs", None, "additional_kwargs"),
        ("additional_kwargs", {1: 2}, "additional_kwargs: expected string keys"),
        ("additional_kwargs", {"model": 3}, "model: expected a string"),
        (
            "additional_kwargs",
            {"model": " "},
            "Embedding model setup model must not be blank.",
        ),
        ("additional_kwargs", {"truncate": "yes"}, "truncate"),
        (
            "additional_kwargs",
            {"keep_alive": " "},
            "keep_alive: expected a non-blank duration",
        ),
        ("think", True, "think"),
        ("name", "x", "name"),
        ("base_url", HOST, "base_url"),
    ],
)
def test_setup_rejects_invalid_or_unknown_parameters(
    key: str, value: Any, message: str
) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_SETUP,
            connection="conn",
            **{key: value},
        )


def test_setup_defaults_reach_request(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection)
    assert setup.model_kwargs == {"model": "nomic-embed-text", "truncate": True}
    setup.embed("text")
    client.embed.assert_called_once_with(
        model="nomic-embed-text",
        input="text",
        truncate=True,
        keep_alive=None,
        options={},
    )


def test_setup_values_reach_request(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        model="all-minilm",
        truncate=False,
        keep_alive="5m",
        additional_kwargs={"num_ctx": 512, "seed": 3},
    )
    assert setup.model_kwargs == {
        "model": "all-minilm",
        "truncate": False,
        "keep_alive": "5m",
        "num_ctx": 512,
        "seed": 3,
    }
    setup.embed("text")
    client.embed.assert_called_once_with(
        model="all-minilm",
        input="text",
        truncate=False,
        keep_alive="5m",
        options={"num_ctx": 512, "seed": 3},
    )


def test_per_call_parameters_override_setup(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        truncate=True,
        keep_alive="5m",
        additional_kwargs={"num_ctx": 512, "seed": 3},
    )
    setup.embed(
        "text",
        model="override",
        truncate=False,
        keep_alive="-1m",
        num_ctx=1024,
        temperature=0.5,
    )
    client.embed.assert_called_once_with(
        model="override",
        input="text",
        truncate=False,
        keep_alive="-1m",
        options={"num_ctx": 1024, "seed": 3, "temperature": 0.5},
    )


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("truncate", "yes"),
        ("truncate", 1),
        ("keep_alive", True),
        ("keep_alive", ["5m"]),
        ("keep_alive", float("nan")),
        ("keep_alive", float("inf")),
        ("keep_alive", float("-inf")),
        # Integers that do not fit in a double, matching the Java BigInteger cases.
        ("keep_alive", 10**400),
        ("keep_alive", -(10**400)),
        ("keep_alive", 2**1024 - 2**970),
        ("keep_alive", ""),
        ("keep_alive", "  "),
    ],
)
def test_wrong_typed_call_parameters_fail_before_client(
    client: MagicMock, key: str, value: Any
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection)
    with pytest.raises(ValueError, match=f"^{key}:"):
        setup.embed("text", **{key: value})
    with pytest.raises(ValueError, match=f"^{key}:"):
        connection.embed("text", model="m", **{key: value})
    client.embed.assert_not_called()


@pytest.mark.parametrize(
    "keep_alive",
    # 2**1024 - 2**970 - 1 is the largest integer that rounds to a finite double.
    [300, 1.5, -1, 0, 2**1024 - 2**970 - 1, "10m", "5m"],
)
def test_keep_alive_reaches_client_unchanged(
    client: MagicMock, keep_alive: float | str
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection, keep_alive=keep_alive)
    assert setup.model_kwargs["keep_alive"] == keep_alive
    setup.embed("text")
    connection.embed("text", model="m", keep_alive=keep_alive)
    assert client.embed.call_count == 2
    for call in client.embed.call_args_list:
        assert call.kwargs["keep_alive"] == keep_alive
        assert type(call.kwargs["keep_alive"]) is type(keep_alive)


def test_additional_kwargs_override_named_parameters(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        model="named",
        truncate=True,
        keep_alive="5m",
        additional_kwargs={
            "model": "extra",
            "truncate": False,
            "keep_alive": 120,
            "num_ctx": 512,
        },
    )
    assert setup.model == "extra"
    assert setup.additional_kwargs == {"num_ctx": 512}
    assert setup.model_kwargs == {
        "model": "extra",
        "truncate": False,
        "keep_alive": 120,
        "num_ctx": 512,
    }
    setup.embed("text")
    client.embed.assert_called_once_with(
        model="extra",
        input="text",
        truncate=False,
        keep_alive=120,
        options={"num_ctx": 512},
    )


def test_additional_kwargs_none_override_clears_keep_alive() -> None:
    setup = _provide(
        ResourceName.EmbeddingModel.OLLAMA_SETUP,
        connection="conn",
        keep_alive="5m",
        additional_kwargs={"keep_alive": None},
    )
    assert "keep_alive" not in setup.model_kwargs


def test_setup_configuration_resource_names() -> None:
    assert (
        OllamaEmbeddingConnectionConfiguration.RESOURCE_NAME
        == ResourceName.EmbeddingModel.OLLAMA_CONNECTION
    )
    assert (
        OllamaEmbeddingSetupConfiguration.RESOURCE_NAME
        == ResourceName.EmbeddingModel.OLLAMA_SETUP
    )
    assert OllamaEmbeddingModelSetup.resource_type() == ResourceType.EMBEDDING_MODEL
