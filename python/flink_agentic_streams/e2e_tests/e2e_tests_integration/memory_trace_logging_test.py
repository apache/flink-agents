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
"""E2e test: memory events and opt-in agent_run STM snapshots land in the Trace Log."""

import json
import os
import sysconfig
from pathlib import Path

from pyflink.common import Configuration
from pyflink.datastream import StreamExecutionEnvironment

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.core_options import TraceLogOptions
from flink_agentic_streams.api.decorators import action
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment
from flink_agentic_streams.api.memory.short_term_memory import ShortTermMemoryOptions
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.trace_log import TraceLogLevel, TraceLogTarget

# Include both the active environment and any source checkout already on PYTHONPATH so
# the embedded interpreter can resolve this test module.
_purelib = sysconfig.get_paths()["purelib"]
_extra_pythonpath = os.environ.get("PYTHONPATH")
os.environ["PYTHONPATH"] = (
    f"{_purelib}{os.pathsep}{_extra_pythonpath}" if _extra_pythonpath else _purelib
)


class MemoryWritingAgent(Agent):
    """Agent whose input action writes short-term memory."""

    @action(EventType.InputEvent)
    @staticmethod
    def process_input(event: Event, ctx: RunnerContext) -> None:
        """Write STM and send an output event."""
        input_data = InputEvent.from_event(event).input
        ctx.short_term_memory.set("user.tier", "gold")
        ctx.send_event(OutputEvent(output={"processed": input_data["review"]}))


def _read_ordered_records(trace_log_dir: Path) -> list[dict]:
    """Read JSON records from the single trace log, preserving line order."""
    log_files = list(trace_log_dir.glob("traces-*.log"))
    assert len(log_files) == 1, (
        f"Expected one trace log file in {trace_log_dir}, found {len(log_files)}"
    )
    with log_files[0].open(encoding="utf-8") as handle:
        return [json.loads(line) for line in handle if line.strip()]


def test_memory_trace_logging(tmp_path: Path) -> None:
    """Memory events and opt-in agent_run STM snapshots land in the Trace Log."""
    trace_log_dir = tmp_path / "trace_log"

    # All inputs share one key so run-start STM snapshots accumulate deterministically.
    inputs = [{"id": 7, "review": f"input-{i}"} for i in range(3)]

    config = Configuration()
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_parallelism(1)

    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    agents_env.get_config().set_str("trace-log.base-dir", str(trace_log_dir))
    # Memory operation events stay at defaults; run-start snapshots are opt-in.
    agents_env.get_config().set(ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START, True)
    # VERBOSE keeps the full event and run-start snapshot attributes.
    agents_env.get_config().set(
        TraceLogOptions.TARGETS,
        [
            TraceLogTarget.events(TraceLogLevel.VERBOSE),
            TraceLogTarget.agent_runs(TraceLogLevel.VERBOSE),
        ],
    )

    input_datastream = env.from_collection(inputs)
    output_datastream = (
        agents_env.from_datastream(
            input=input_datastream, key_selector=lambda value: value["id"]
        )
        .apply(MemoryWritingAgent())
        .to_datastream()
    )
    list(output_datastream.execute_and_collect())

    all_records = _read_ordered_records(trace_log_dir)
    event_records = [r for r in all_records if r["entityType"] == "event"]
    run_starts = [
        r
        for r in all_records
        if r["entityType"] == "agent_run" and r["status"] == "started"
    ]

    types = [r["entityName"] for r in event_records]
    assert EventType.ShortTermWriteEvent in types

    write = next(
        r for r in event_records if r["entityName"] == EventType.ShortTermWriteEvent
    )
    assert write["attributes"]["value"]["user.tier"] == "gold"
    assert write["attributes"]["key"] == "7"

    assert len(run_starts) == len(inputs)
    assert {r["businessKey"] for r in run_starts} == {"7"}
    # First run start: empty STM; a later one contains the previous run's write.
    assert run_starts[0]["attributes"]["shortTermMemory"] == {}
    assert run_starts[-1]["attributes"]["shortTermMemory"].get("user.tier") == "gold"

    input_events = {
        record["entityMetadata"]["eventId"]: record
        for record in event_records
        if record["entityName"] == EventType.InputEvent
    }
    assert {r["entityMetadata"]["rootEventId"] for r in run_starts} == set(input_events)
    for run_start in run_starts:
        input_event = input_events[run_start["entityMetadata"]["rootEventId"]]
        assert run_start["inputRunId"] == input_event["inputRunId"]
