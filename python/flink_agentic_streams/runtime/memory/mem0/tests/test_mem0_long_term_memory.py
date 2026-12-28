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
# limitations under the License.
#################################################################################
import tempfile
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock, create_autospec

import pytest

from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole, TextBlock
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.embedding_models.embedding_model import EmbeddingResult
from flink_agentic_streams.api.memory.long_term_memory import (
    LongTermMemoryOptions,
    MemorySet,
    MemorySetItem,
)
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.vector_stores.vector_store import (
    CollectionManageableVectorStore,
    Document,
)
from flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store import (
    ChromaVectorStore,
)
from flink_agentic_streams.integrations.vector_stores.mem0.mem0_vector_store import (
    Mem0VectorStore,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.runtime.flink_runner_context import _init_long_term_memory
from flink_agentic_streams.runtime.memory.mem0.mem0_long_term_memory import (
    Mem0LongTermMemory,
)


class MockChatModelSetup:
    """Mock chat model that returns appropriate responses for Mem0.

    Mem0's ``_add_to_vector_store`` makes two LLM calls per ``add``:

    1. **Fact extraction** — has a ``system`` role message.  The user message
       contains the input text prefixed with ``Input:``.  Expected response:
       ``{"facts": ["..."]}``
    2. **Memory update** — has NO ``system`` message (single ``user``
       message containing "smart memory manager").  Expected response:
       ``{"memory": [{"text": "...", "event": "ADD"}]}``

    This mock extracts the user content from the messages and passes it
    through so that tests can verify the stored memory values.
    """

    def __init__(self) -> None:
        self._last_facts: list[str] = []

    def chat(self, messages, **kwargs: Any):
        import json

        has_system_msg = any(
            isinstance(msg, ChatMessage) and msg.role == MessageRole.SYSTEM
            for msg in messages
        )

        if has_system_msg:
            # Call 1: Fact extraction.
            # The user message content is formatted as "Input:\n<text>".
            user_msg = next(
                (
                    msg
                    for msg in messages
                    if isinstance(msg, ChatMessage) and msg.role == MessageRole.USER
                ),
                None,
            )
            user_text = user_msg.text if user_msg else ""
            if "Input:" in user_text:
                user_text = user_text.split("Input:", 1)[1].strip()
            # Mem0 formats input as "role: content" — strip the role prefix.
            if ": " in user_text:
                user_text = user_text.split(": ", 1)[1]

            self._last_facts = [user_text] if user_text else []
            return ChatResult(
                message=ChatMessage.assistant(
                    [TextBlock(text=json.dumps({"facts": self._last_facts}))]
                ),
            )

        # Call 2: Memory update — return ADD for each extracted fact.
        memory_ops = [{"text": fact, "event": "ADD"} for fact in self._last_facts]
        return ChatResult(
            message=ChatMessage.assistant(
                [TextBlock(text=json.dumps({"memory": memory_ops}))]
            ),
        )


class MockEmbeddingModelSetup:
    """Mock embedding model that returns a fixed-dimension vector."""

    def embed(self, text):
        # Return a deterministic embedding based on text hash
        import hashlib

        h = hashlib.md5(text.encode()).hexdigest()
        # Create a 384-dim vector from the hash
        vector = []
        for i in range(384):
            idx = i % len(h)
            vector.append(float(int(h[idx], 16)) / 15.0)
        return EmbeddingResult(vector)


def _build_vector_store(backend: str, tmpdir: str) -> CollectionManageableVectorStore:
    """Build the backing vector store for Mem0 LTM.

    - ``"chroma"`` — the flink-agents native :class:`ChromaVectorStore`.
    - ``"mem0"`` — the reverse adapter :class:`Mem0VectorStore` wrapping
      Mem0's native chroma provider. Exercises the double-wrap path
      (Mem0 → FlinkAgentsMem0VectorStore → Mem0VectorStore → Mem0 chroma).
    """
    if backend == "chroma":
        return ChromaVectorStore(
            embedding_model="test_embedding_model",
            persist_directory=tmpdir,
            collection="test_mem0",
        )
    if backend == "mem0":
        return Mem0VectorStore(
            provider="chroma",
            provider_config={"path": tmpdir},
            collection="test_mem0",
        )
    msg = f"Unknown backend: {backend}"
    raise ValueError(msg)


@pytest.fixture(scope="module", params=["chroma", "mem0"])
def mock_ctx(request, tmp_path_factory):
    path = tmp_path_factory.mktemp("mem0")
    return _context_for_store(_build_vector_store(request.param, str(path)))


def _context_for_store(vector_store: CollectionManageableVectorStore) -> MagicMock:
    ctx = create_autospec(RunnerContext, instance=True)
    ctx._j_runner_context = MagicMock()
    ctx.config = AgentConfiguration(
        {
            "long-term-memory.mem0.chat-model-setup": "test_chat_model",
            "long-term-memory.mem0.embedding-model-setup": "test_embedding_model",
            "long-term-memory.mem0.vector-store": "test_vector_store",
        }
    )

    chat_model = MockChatModelSetup()
    embedding_model = MockEmbeddingModelSetup()

    def get_resource(name: str, resource_type: Any, **kwargs: Any) -> Any:
        if resource_type == ResourceType.CHAT_MODEL and name == "test_chat_model":
            return chat_model
        if (
            resource_type == ResourceType.EMBEDDING_MODEL
            and name == "test_embedding_model"
        ):
            return embedding_model
        if resource_type == ResourceType.VECTOR_STORE and name == "test_vector_store":
            return vector_store
        return None

    ctx.get_resource = get_resource
    return ctx


@pytest.fixture(scope="module")
def ltm(mock_ctx):
    mem0_ltm = _init_long_term_memory(mock_ctx, "test_job_001")
    # Operations refuse an absent or empty key, so the fixture runs under the key an
    # action would have switched to.
    mem0_ltm.switch_context("test_key", observation_id="test-action")
    return mem0_ltm


@pytest.mark.parametrize("collection", [None, "agent_memory"])
def test_mem0_reset_preserves_retrieval_documents(
    tmp_path: Path, collection: str | None
) -> None:
    store = _build_vector_store("chroma", str(tmp_path))
    store.add(
        Document(
            id="doc", content="keep", metadata={"kind": "doc"}, embedding=[1.0, 0.0]
        )
    )
    ctx = _context_for_store(store)
    if collection is not None:
        ctx.config.set(LongTermMemoryOptions.Mem0.COLLECTION, collection)
    memory = _init_long_term_memory(ctx, "job")
    memory.switch_context("key", observation_id="test")
    driver = memory._mem0_instance.vector_store
    driver.insert([[1.0, 0.0]], [{"data": "forget"}], ["memory"])
    assert driver.get("memory") is not None
    assert store.get(ids="doc")

    driver.reset()

    assert [doc.id for doc in store.get()] == ["doc"]
    assert driver.get("memory") is None
    assert driver.list_cols() == [collection or "flink_agents_mem0_ltm"]


def test_telemetry_does_not_create_a_separate_collection(monkeypatch) -> None:
    from mem0.memory import main

    monkeypatch.setattr(main, "MEM0_TELEMETRY", True)
    monkeypatch.setattr(main, "capture_event", MagicMock())
    store = create_autospec(CollectionManageableVectorStore, instance=True)
    ctx = _context_for_store(store)
    ctx.config.set(LongTermMemoryOptions.Mem0.COLLECTION, "agent_memory")
    memory = _init_long_term_memory(ctx, "job")
    memory.switch_context("key", observation_id="test")

    calls = store.create_collection_if_not_exists.call_args_list
    assert {call.args[0] for call in calls} == {"agent_memory"}
    config = memory._mem0_instance.config.vector_store.config
    assert config.collection_name == "agent_memory"
    with pytest.raises(AttributeError):
        config.collection_name = "other"


def test_mem0_requires_a_nonempty_fixed_job_id() -> None:
    store = create_autospec(CollectionManageableVectorStore, instance=True)
    ctx = _context_for_store(store)
    with pytest.raises(ValueError, match="job_id"):
        _init_long_term_memory(ctx, "")
    store.create_collection_if_not_exists.assert_not_called()

    memory = _init_long_term_memory(ctx, "job")
    with pytest.raises(ValueError, match="job_id"):
        memory.job_id = "other-job"
    assert memory.job_id == "job"


def test_mem0_rejects_blank_collection() -> None:
    store = create_autospec(CollectionManageableVectorStore, instance=True)
    ctx = _context_for_store(store)
    ctx.config.set(LongTermMemoryOptions.Mem0.COLLECTION, "  ")
    memory = _init_long_term_memory(ctx, "job")

    with pytest.raises(ValueError, match="long-term-memory.mem0.collection"):
        memory.switch_context("key", observation_id="test")

    store.create_collection_if_not_exists.assert_not_called()


def test_search_threshold_uses_the_vector_query_score(ltm) -> None:
    memory = ltm.get_memory_set(name="scored_hits")
    driver = ltm._mem0_instance.vector_store
    exact = ltm._mem0_instance.embedding_model.embed("query", "search")
    far = exact.copy()
    far[:3] = [coordinate + 1 for coordinate in exact[:3]]
    scope = {
        "user_id": ltm.job_id,
        "agent_id": memory.partition_key,
        "run_id": memory.name,
    }
    driver.insert(
        [exact, far],
        [dict(scope, data="near"), dict(scope, data="far")],
        ["near", "far"],
    )

    hits = driver.search("query", exact, limit=2, filters=scope)
    assert [hit.score for hit in hits] == pytest.approx([1.0, 0.25])
    assert [hit.id for hit in memory.search("query", limit=2, threshold=0.5)] == [
        "near"
    ]


@pytest.mark.parametrize("missing", [None, float("inf"), float("nan")])
def test_mem0_threshold_on_connector_scores(ltm, monkeypatch, missing) -> None:
    memory = ltm.get_memory_set(name="signed_hits")
    adapter = ltm._mem0_instance.vector_store
    docs = [
        Document(id="zero", content="zero", score=0.0),
        Document(id="negative", content="negative", score=-0.5),
    ]
    # A custom connector can return a Document with an unvalidated score.
    docs.append(
        Document(id="unknown", content="unknown").model_copy(update={"score": missing})
    )
    monkeypatch.setattr(
        type(adapter._vs), "_query_embedding", lambda self, **kwargs: docs
    )

    assert [item.id for item in memory.search("query", limit=3)] == [
        "zero",
        "negative",
        "unknown",
    ]
    with pytest.raises((TypeError, ValueError)):
        memory.search("query", limit=3, threshold=0.0)

    docs.pop()
    assert [item.id for item in memory.search("query", limit=2, threshold=-0.5)] == [
        "zero",
        "negative",
    ]
    assert [item.id for item in memory.search("query", limit=2, threshold=0.0)] == [
        "zero"
    ]


def test_get_memory_set(ltm) -> None:
    memory_set = ltm.get_memory_set(name="test_set")
    assert memory_set.name == "test_set"

    # Getting the same name should return the same set
    memory_set2 = ltm.get_memory_set(name="test_set")
    assert memory_set2.name == memory_set.name


def test_add_and_get(ltm) -> None:
    memory_set = ltm.get_memory_set(name="add_get_set")

    ids = memory_set.add(items="The user prefers Python over Java.")
    assert len(ids) > 0

    # Get all items and verify content
    items = memory_set.get()
    assert len(items) > 0
    assert all(isinstance(item, MemorySetItem) for item in items)
    values = {item.value for item in items}
    assert "The user prefers Python over Java." in values

    # Get by id
    item = memory_set.get(ids=ids[0])
    assert len(item) == 1
    assert item[0].id == ids[0]
    assert item[0].value == "The user prefers Python over Java."


def test_add_multiple_items(ltm) -> None:
    memory_set = ltm.get_memory_set(name="multi_add_set")

    ids = memory_set.add(
        items=[
            "User likes coffee in the morning.",
            "User works from home on Fridays.",
        ],
    )
    assert len(ids) > 0

    items = memory_set.get()
    values = {item.value for item in items}
    assert "User likes coffee in the morning." in values
    assert "User works from home on Fridays." in values


def test_search(ltm) -> None:
    memory_set = ltm.get_memory_set(name="search_set")

    memory_set.add(items="The capital of France is Paris.")

    results = memory_set.search(
        query="What is the capital of France?",
        limit=5,
    )
    assert isinstance(results, list)
    assert len(results) > 0
    assert all(isinstance(item, MemorySetItem) for item in results)
    values = {item.value for item in results}
    assert "The capital of France is Paris." in values


def test_get_with_filters(ltm) -> None:
    memory_set = ltm.get_memory_set(name="get_filters_set")

    memory_set.add(
        items="Important meeting tomorrow.",
        metadatas={"category": "work"},
    )
    memory_set.add(
        items="Buy groceries after work.",
        metadatas={"category": "personal"},
    )

    # Filter by category
    work_items = memory_set.get(filters={"category": "work"})
    assert len(work_items) > 0
    assert all(
        item.additional_metadata.get("category") == "work" for item in work_items
    )

    personal_items = memory_set.get(filters={"category": "personal"})
    assert len(personal_items) > 0
    assert all(
        item.additional_metadata.get("category") == "personal"
        for item in personal_items
    )


def test_search_with_filters(ltm) -> None:
    memory_set = ltm.get_memory_set(name="search_filters_set")

    memory_set.add(
        items="Python is a great language for data science.",
        metadatas={"topic": "programming"},
    )
    memory_set.add(
        items="The weather in Paris is lovely in spring.",
        metadatas={"topic": "travel"},
    )

    # Search with filter should only return matching topic
    results = memory_set.search(
        query="programming language",
        limit=5,
        filters={"topic": "programming"},
    )
    assert len(results) > 0
    assert all(
        item.additional_metadata.get("topic") == "programming" for item in results
    )


def test_delete_by_id(ltm) -> None:
    memory_set = ltm.get_memory_set(name="delete_id_set")

    ids = memory_set.add(items="Memory to delete.")

    if ids:
        memory_set.delete(ids=ids[0])
        items = memory_set.get()
        deleted_ids = {item.id for item in items}
        assert ids[0] not in deleted_ids


def test_get_skips_missing_ids(ltm) -> None:
    memory_set = ltm.get_memory_set(name="missing_get_set")
    missing_id = "00000000-0000-0000-0000-000000000000"
    ids = memory_set.add(items="A memory that still exists.")
    assert len(ids) == 1

    assert memory_set.get(ids=missing_id) == []
    assert memory_set.get(ids=[missing_id]) == []
    assert memory_set.get(ids=[]) == []
    items = memory_set.get(ids=[missing_id, ids[0], missing_id])
    assert [item.id for item in items] == ids
    assert items[0].value == "A memory that still exists."

    memory_set.delete(ids=ids)
    assert memory_set.get(ids=ids) == []


def test_delete_missing_id_raises_not_found(ltm) -> None:
    memory_set = ltm.get_memory_set(name="missing_delete_set")
    missing_id = "00000000-0000-0000-0000-000000000000"
    with pytest.raises(ValueError, match=f"Memory with id {missing_id} not found"):
        memory_set.delete(ids=missing_id)

    ids = memory_set.add(items="A memory to delete only once.")
    assert len(ids) == 1
    memory_set.delete(ids=ids)
    with pytest.raises(ValueError, match=f"Memory with id {ids[0]} not found"):
        memory_set.delete(ids=ids)


def test_delete_batch_stops_at_missing_id_without_rollback(ltm) -> None:
    memory_set = ltm.get_memory_set(name="partial_delete_set")
    first = memory_set.add(items="The first memory is deleted.")
    last = memory_set.add(items="The last memory is retained.")
    assert len(first) == len(last) == 1
    missing_id = "00000000-0000-0000-0000-000000000000"

    with pytest.raises(ValueError, match=f"Memory with id {missing_id} not found"):
        memory_set.delete(ids=[first[0], missing_id, last[0]])

    assert [item.id for item in memory_set.get()] == last


@pytest.mark.parametrize("scope", ["job", "key", "set"])
def test_explicit_ids_address_records_outside_memory_set(mock_ctx, scope) -> None:
    def get_set(job: str, key: str, name: str) -> MemorySet:
        memory = _init_long_term_memory(mock_ctx, job)
        memory.switch_context(key, observation_id="id-scope-action")
        return memory.get_memory_set(name)

    name = f"explicit_ids_{scope}"
    owner = get_set("id-job", "id-key", name)
    caller = get_set(
        "other-job" if scope == "job" else "id-job",
        "other-key" if scope == "key" else "id-key",
        "other-set" if scope == "set" else name,
    )
    ids = owner.add(items="The owner prefers tea.")
    assert len(ids) == 1
    assert caller.get() == []
    assert [item.id for item in caller.get(ids=ids)] == ids

    caller.delete(ids=ids)
    assert owner.get() == []


def test_delete_all(ltm) -> None:
    memory_set = ltm.get_memory_set(name="delete_all_set")

    memory_set.add(items="Memory 1")
    memory_set.add(items="Memory 2")

    memory_set.delete()
    items = memory_set.get()
    assert len(items) == 0


def test_delete_memory_set(ltm) -> None:
    memory_set = ltm.get_memory_set(name="to_delete_set")
    sibling = ltm.get_memory_set("sibling")
    memory_set.add(items="Some content")
    sibling.add(items="Keep this")

    with pytest.raises(ValueError, match="Memory set name"):
        ltm.delete_memory_set("")
    assert [item.value for item in memory_set.get()] == ["Some content"]

    result = ltm.delete_memory_set(name="to_delete_set")
    assert result is True

    # After deletion, get_memory_set creates a fresh empty set
    new_set = ltm.get_memory_set(name="to_delete_set")
    assert len(new_set.get()) == 0
    assert [item.value for item in sibling.get()] == ["Keep this"]


def test_switch_context(ltm) -> None:
    ltm.switch_context("key_a", observation_id="action-a")
    memory_set = ltm.get_memory_set(name="context_set")
    memory_set.add(items="Data for key_a")

    ltm.switch_context("key_b", observation_id="action-b")
    # The set stays scoped to key_a, so it still reads key_a's item after the
    # switch rather than following the current context.
    assert len(memory_set.get()) == 1
    # A set obtained under key_b is scoped to key_b, so key_a's items in the
    # same-named set are not visible through it.
    assert len(ltm.get_memory_set(name="context_set").get()) == 0


class MockChatModelWithTokenUsage:
    """Mock chat model that returns token usage in ChatResult."""

    def __init__(self) -> None:
        self._last_facts: list[str] = []
        self._call_count = 0

    def chat(self, messages, **kwargs: Any):
        import json

        self._call_count += 1

        has_system_msg = any(
            isinstance(msg, ChatMessage) and msg.role == MessageRole.SYSTEM
            for msg in messages
        )

        usage = TokenUsage(prompt_tokens=10, completion_tokens=5)

        if has_system_msg:
            user_msg = next(
                (
                    msg
                    for msg in messages
                    if isinstance(msg, ChatMessage) and msg.role == MessageRole.USER
                ),
                None,
            )
            user_text = user_msg.text if user_msg else ""
            if "Input:" in user_text:
                user_text = user_text.split("Input:", 1)[1].strip()
            if ": " in user_text:
                user_text = user_text.split(": ", 1)[1]

            self._last_facts = [user_text] if user_text else []
            return ChatResult(
                message=ChatMessage.assistant(
                    [TextBlock(text=json.dumps({"facts": self._last_facts}))]
                ),
                model="mock-model",
                usage=usage,
            )

        memory_ops = [{"text": fact, "event": "ADD"} for fact in self._last_facts]
        return ChatResult(
            message=ChatMessage.assistant(
                [TextBlock(text=json.dumps({"memory": memory_ops}))]
            ),
            model="mock-model",
            usage=usage,
        )


class MockMetricGroup:
    """Mock Flink MetricGroup that records counter increments."""

    def __init__(self) -> None:
        self._sub_groups: dict[str, MockMetricGroup] = {}
        self._counters: dict[str, int] = {}

    def get_sub_group(self, name: str, value: str | None = None) -> "MockMetricGroup":
        key = f"{name}={value}" if value is not None else name
        if key not in self._sub_groups:
            self._sub_groups[key] = MockMetricGroup()
        return self._sub_groups[key]

    def get_counter(self, name: str) -> "MockCounter":
        return MockCounter(self, name)


class MockCounter:
    def __init__(self, group: MockMetricGroup, name: str) -> None:
        self._group = group
        self._name = name

    def inc(self, value: int) -> None:
        self._group._counters[self._name] = (
            self._group._counters.get(self._name, 0) + value
        )


def test_token_usage_reported_on_switch_context() -> None:
    """Token usage should be deferred until switch_context (mailbox thread)."""
    metric_group = MockMetricGroup()

    ctx = create_autospec(RunnerContext, instance=True)
    ctx.config = AgentConfiguration()
    ctx.agent_metric_group = metric_group

    chat_model = MockChatModelWithTokenUsage()
    embedding_model = MockEmbeddingModelSetup()
    tmpdir = tempfile.mkdtemp()
    vector_store = ChromaVectorStore(
        embedding_model="test_embedding_model",
        persist_directory=tmpdir,
        collection="test_token_mem0",
    )

    def get_resource(name: str, resource_type: Any, **kwargs: Any) -> Any:
        if resource_type == ResourceType.CHAT_MODEL and name == "test_chat_model":
            return chat_model
        if (
            resource_type == ResourceType.EMBEDDING_MODEL
            and name == "test_embedding_model"
        ):
            return embedding_model
        if resource_type == ResourceType.VECTOR_STORE and name == "test_vector_store":
            return vector_store
        return None

    ctx.get_resource = get_resource

    ltm = Mem0LongTermMemory(
        ctx=ctx,
        job_id="test_token_job",
        chat_model_name="test_chat_model",
        embedding_model_name="test_embedding_model",
        vector_store_name="test_vector_store",
        mailbox_thread_checker=lambda: None,
    )

    # First switch_context triggers lazy init; no metrics yet.
    ltm.switch_context("key_1", observation_id="action-1")

    memory_set = ltm.get_memory_set(name="token_test_set")
    memory_set.add(items="Test content for token tracking.")

    # Metrics are still in the queue — not reported until switch_context.
    ltm_group = metric_group.get_sub_group("long-term-memory")
    model_group = ltm_group.get_sub_group("model", "mock-model")
    assert model_group._counters.get("promptTokens", 0) == 0

    # switch_context drains the queue on the mailbox thread.
    ltm.switch_context("key_2", observation_id="action-2")

    # Mem0 makes 2 LLM calls per add (fact extraction + memory update).
    # Each call returns 10 prompt tokens and 5 completion tokens.
    assert model_group._counters.get("promptTokens", 0) == 20
    assert model_group._counters.get("completionTokens", 0) == 10


def test_token_usage_flushed_on_close() -> None:
    """Remaining token metrics should be flushed when close() is called."""
    metric_group = MockMetricGroup()

    ctx = create_autospec(RunnerContext, instance=True)
    ctx.config = AgentConfiguration()
    ctx.agent_metric_group = metric_group

    chat_model = MockChatModelWithTokenUsage()
    embedding_model = MockEmbeddingModelSetup()
    tmpdir = tempfile.mkdtemp()
    vector_store = ChromaVectorStore(
        embedding_model="test_embedding_model",
        persist_directory=tmpdir,
        collection="test_close_mem0",
    )

    def get_resource(name: str, resource_type: Any, **kwargs: Any) -> Any:
        if resource_type == ResourceType.CHAT_MODEL and name == "test_chat_model":
            return chat_model
        if (
            resource_type == ResourceType.EMBEDDING_MODEL
            and name == "test_embedding_model"
        ):
            return embedding_model
        if resource_type == ResourceType.VECTOR_STORE and name == "test_vector_store":
            return vector_store
        return None

    ctx.get_resource = get_resource

    ltm = Mem0LongTermMemory(
        ctx=ctx,
        job_id="test_close_job",
        chat_model_name="test_chat_model",
        embedding_model_name="test_embedding_model",
        vector_store_name="test_vector_store",
        mailbox_thread_checker=lambda: None,
    )

    ltm.switch_context("key_1", observation_id="action-1")

    memory_set = ltm.get_memory_set(name="close_test_set")
    memory_set.add(items="First item.")
    memory_set.add(items="Second item.")

    # close() flushes all remaining metrics.
    ltm.close()

    ltm_group = metric_group.get_sub_group("long-term-memory")
    model_group = ltm_group.get_sub_group("model", "mock-model")
    # 2 adds x 2 LLM calls each x 10 prompt tokens = 40
    assert model_group._counters.get("promptTokens", 0) == 40
    # 2 adds x 2 LLM calls each x 5 completion tokens = 20
    assert model_group._counters.get("completionTokens", 0) == 20
