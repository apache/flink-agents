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
"""Compare resource and event alias targets exposed by both YAML loaders."""

from pathlib import Path

from flink_agentic_streams.api.yaml.aliases import CLAZZ_ALIASES, EVENT_ALIASES


def main() -> None:
    """Check every registered mapping in both directions."""
    from pyflink.java_gateway import get_gateway
    from pyflink.util.java_utils import add_jars_to_context_class_loader

    root = Path(__file__).resolve().parents[5]
    jars = [
        jar
        for jar in root.glob("api/target/flink-agentic-streams-api-*.jar")
        if not jar.name.endswith(("-tests.jar", "-sources.jar", "-javadoc.jar"))
    ]
    if len(jars) != 1:
        msg = f"Expected one built flink-agentic-streams-api JAR, found {jars}"
        raise RuntimeError(msg)
    add_jars_to_context_class_loader([jars[0].as_uri()])
    jvm = get_gateway().jvm
    loader = jvm.java.lang.Thread.currentThread().getContextClassLoader()
    aliases = loader.loadClass("org.apache.flink.agenticstreams.api.yaml.Aliases")
    java_aliases = aliases.getField("CLAZZ_ALIASES").get(None)
    java_events = dict(aliases.getField("EVENT_ALIASES").get(None).items())

    # Java includes empty language buckets that Python omits.
    java = {
        (resource.getValue(), language.getValue(), name): target
        for resource, languages in java_aliases.items()
        for language, entries in languages.items()
        for name, target in entries.items()
    }
    python = {
        (resource.value, language, name): target
        for resource, languages in CLAZZ_ALIASES.items()
        for language, entries in languages.items()
        for name, target in entries.items()
    }
    differences = [
        f"{key}: Java={java.get(key, '<missing>')}, Python={python.get(key, '<missing>')}"
        for key in sorted(java.keys() | python.keys())
        if java.get(key) != python.get(key)
    ]
    differences.extend(
        f"event {name}: Java={java_events.get(name, '<missing>')}, "
        f"Python={EVENT_ALIASES.get(name, '<missing>')}"
        for name in sorted(java_events.keys() | EVENT_ALIASES.keys())
        if java_events.get(name) != EVENT_ALIASES.get(name)
    )
    if differences:
        msg = "YAML alias mismatches:\n" + "\n".join(differences)
        raise AssertionError(msg)


if __name__ == "__main__":
    main()
