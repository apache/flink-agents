#!/usr/bin/env python3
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
################################################################################
"""
Check the consistency of resource class name constants between ResourceName.java and resource.py
"""

from __future__ import annotations

import ast
import re
import sys
from pathlib import Path


def parse_java_resource_name(java_path: Path) -> dict:
    content = java_path.read_text(encoding="utf-8")

    string_const_re = re.compile(
        r'public\s+static\s+final\s+String\s+([A-Za-z0-9_]+)\s*=\s*"([^"]+)";',
        re.DOTALL,
    )
    class_re = re.compile(r"public\s+(?:static\s+)?final\s+class\s+(\w+)\s*\{")

    class_stack = []
    brace_depth = 0
    result = {}
    pos = 0

    while True:
        next_class = class_re.search(content, pos)
        next_string = string_const_re.search(content, pos)
        next_open = content.find("{", pos)
        next_close = content.find("}", pos)

        best_pos = len(content)
        next_event = None
        if next_class and next_class.start() < best_pos:
            best_pos = next_class.start()
            next_event = ("class", next_class)
        if next_string and next_string.start() < best_pos:
            best_pos = next_string.start()
            next_event = ("string", next_string)
        if next_open >= 0 and next_open < best_pos:
            best_pos = next_open
            next_event = ("open", None)
        if next_close >= 0 and next_close < best_pos:
            best_pos = next_close
            next_event = ("close", None)

        if next_event is None:
            break

        kind, match = next_event
        pos = best_pos + 1

        if kind == "class" and match:
            name = match.group(1)
            brace_depth += 1
            if name == "ResourceName":
                class_stack = [("ResourceName", 1)]
            elif class_stack:
                class_stack.append((name, brace_depth))
            pos = match.end()
        elif kind == "string" and match and class_stack:
            const_name, value = match.group(1), match.group(2)
            if value and value != "MCP_SERVER_PLACEHOLDER":
                path = [c[0] for c in class_stack]

                if len(path) == 2:
                    key = (path[1], "Java")
                    if key not in result:
                        result[key] = {}
                    result[key][const_name] = value
                elif len(path) == 3 and path[2] == "Python":
                    key = (path[1], "Python")
                    if key not in result:
                        result[key] = {}
                    result[key][const_name] = value
            pos = match.end()
        elif kind == "open":
            brace_depth += 1
            pos = next_open + 1
        elif kind == "close":
            brace_depth -= 1
            if class_stack and brace_depth == class_stack[-1][1] - 1:
                class_stack.pop()
            pos = next_close + 1

    return result


def get_python_resource_name_map(python_path: Path) -> dict:
    root = python_path.parent.parent
    python_dir = root / "python"

    try:
        if str(python_dir) not in sys.path:
            sys.path.insert(0, str(python_dir))
        for p in python_dir.glob(".venv/lib/python*/site-packages"):
            if str(p) not in sys.path:
                sys.path.insert(0, str(p))
                break
        from flink_agents.api.resource import ResourceName

        python_map = {}
        for resource_name in [
            "ChatModel",
            "DecisionModel",
            "EmbeddingModel",
            "Tool",
            "VectorStore",
            "ModelRouter",
            "MediaModel",
            "RerankModel",
        ]:
            if not hasattr(ResourceName, resource_name):
                continue
            resource_cls = getattr(ResourceName, resource_name)
            py_impls = {
                attr: getattr(resource_cls, attr)
                for attr in dir(resource_cls)
                if not attr.startswith("_")
                and isinstance(getattr(resource_cls, attr), str)
            }
            if py_impls:
                python_map[(resource_name, "Python")] = py_impls
            if hasattr(resource_cls, "Java"):
                java_impls = {
                    attr: getattr(resource_cls.Java, attr)
                    for attr in dir(resource_cls.Java)
                    if not attr.startswith("_")
                    and isinstance(getattr(resource_cls.Java, attr), str)
                }
                if java_impls:
                    python_map[(resource_name, "Java")] = java_impls
        if hasattr(ResourceName, "MCP_SERVER"):
            python_map[("MCP", "Python")] = {"MCP_SERVER": ResourceName.MCP_SERVER}
        return python_map
    except ImportError:
        return _parse_python_resource_name(python_path)


def _extract_str_constants(class_node: ast.ClassDef) -> dict[str, str]:
    constants: dict[str, str] = {}
    for stmt in class_node.body:
        if isinstance(stmt, ast.Assign):
            if (
                isinstance(stmt.value, ast.Constant)
                and isinstance(stmt.value.value, str)
                and stmt.value.value
            ):
                for target in stmt.targets:
                    if isinstance(target, ast.Name):
                        constants[target.id] = stmt.value.value
        elif isinstance(stmt, ast.AnnAssign):
            if (
                isinstance(stmt.target, ast.Name)
                and stmt.value is not None
                and isinstance(stmt.value, ast.Constant)
                and isinstance(stmt.value.value, str)
                and stmt.value.value
            ):
                constants[stmt.target.id] = stmt.value.value
    return constants


def _parse_python_resource_name(python_path: Path) -> dict:
    tree = ast.parse(python_path.read_text(encoding="utf-8"), filename=str(python_path))
    resource_name_node = next(
        (
            stmt
            for stmt in tree.body
            if isinstance(stmt, ast.ClassDef) and stmt.name == "ResourceName"
        ),
        None,
    )
    if resource_name_node is None:
        return {}

    python_map: dict[tuple[str, str], dict[str, str]] = {}
    top_consts = _extract_str_constants(resource_name_node)
    if "MCP_SERVER" in top_consts:
        python_map[("MCP", "Python")] = {"MCP_SERVER": top_consts["MCP_SERVER"]}

    for stmt in resource_name_node.body:
        if not isinstance(stmt, ast.ClassDef):
            continue
        rt = stmt.name
        py_consts = _extract_str_constants(stmt)
        if py_consts:
            python_map[(rt, "Python")] = py_consts
        for nested in stmt.body:
            if isinstance(nested, ast.ClassDef) and nested.name == "Java":
                java_consts = _extract_str_constants(nested)
                if java_consts:
                    python_map[(rt, "Java")] = java_consts

    return python_map


JAVA_MCP_CONSTANTS = ("MCP_SERVER", "JAVA_MCP_SERVER")
PYTHON_MCP_CONSTANTS = ("MCP_SERVER", "JAVA_MCP_SERVER_PLACEHOLDER", "JAVA_MCP_SERVER")


def _parse_java_mcp_constants(java_path: Path) -> dict[str, str]:
    """Extract the top-level MCP constants from ResourceName.java.

    These constants live directly in ResourceName (not in a nested per-type
    class), so the generic parser does not see them.
    """
    content = java_path.read_text(encoding="utf-8")
    constants = {}
    for name in JAVA_MCP_CONSTANTS:
        m = re.search(
            rf'public\s+static\s+final\s+String\s+{name}\b\s*=\s*"([^"]+)"\s*;',
            content,
        )
        if m:
            constants[name] = m.group(1)
    return constants


def _parse_python_mcp_constants(python_path: Path) -> dict[str, str]:
    """Extract the MCP constants from the Python ResourceName class."""
    tree = ast.parse(python_path.read_text(encoding="utf-8"), filename=str(python_path))
    resource_name_node = next(
        (
            stmt
            for stmt in tree.body
            if isinstance(stmt, ast.ClassDef) and stmt.name == "ResourceName"
        ),
        None,
    )
    if resource_name_node is None:
        return {}
    constants = _extract_str_constants(resource_name_node)
    return {name: constants[name] for name in PYTHON_MCP_CONSTANTS if name in constants}


def check_mcp_consistency(java_mcp: dict, python_mcp: dict) -> list[str]:
    """Check the MCP constants that the generic checks skip.

    Java keeps the YAML `mcp` alias values top-level in ResourceName; Python
    mirrors them as JAVA_MCP_SERVER_PLACEHOLDER / JAVA_MCP_SERVER. A drift
    would silently change which class the other language's plan names.
    """
    errors = [
        f"Java ResourceName is missing the MCP constant {name}"
        for name in JAVA_MCP_CONSTANTS
        if name not in java_mcp
    ]
    errors.extend(
        f"Python ResourceName is missing the MCP constant {name}"
        for name in PYTHON_MCP_CONSTANTS
        if name not in python_mcp
    )
    if errors:
        return errors

    if java_mcp["JAVA_MCP_SERVER"] != python_mcp["JAVA_MCP_SERVER"]:
        errors.append(
            f"[MCP.JAVA_MCP_SERVER] not consistent: Java={java_mcp['JAVA_MCP_SERVER']!r} "
            f"vs Python={python_mcp['JAVA_MCP_SERVER']!r}"
        )
    if java_mcp["MCP_SERVER"] != python_mcp["JAVA_MCP_SERVER_PLACEHOLDER"]:
        errors.append(
            "[MCP.MCP_SERVER_PLACEHOLDER] not consistent: "
            f"Java={java_mcp['MCP_SERVER']!r} vs "
            f"Python={python_mcp['JAVA_MCP_SERVER_PLACEHOLDER']!r}"
        )
    return errors


def _find_python_name_for_value(impls: dict, value: str, java_name: str) -> str | None:
    return java_name if impls.get(java_name) == value else None


def check_consistency(java_map: dict, python_map: dict) -> tuple[list[str], list[str]]:
    errors = []
    warnings = []

    all_resource_types = set()
    for rt, _ in java_map:
        all_resource_types.add(rt)
    for rt, _ in python_map:
        all_resource_types.add(rt)

    for resource_type in sorted(all_resource_types):
        if resource_type == "MCP":
            continue

        java_impls = java_map.get((resource_type, "Java"), {})
        python_java_impls = python_map.get((resource_type, "Java"), {})
        java_python_impls = java_map.get((resource_type, "Python"), {})
        python_impls = python_map.get((resource_type, "Python"), {})

        if resource_type == "Tool":
            # Built-in tool placeholders are shared by both languages.
            if java_impls != python_impls:
                errors.append(
                    f"Tool placeholders differ: Java={java_impls!r}, Python={python_impls!r}"
                )
            continue

        for name, value in java_impls.items():
            if name in python_java_impls:
                if python_java_impls[name] != value:
                    errors.append(
                        f"[{resource_type}.Java.{name}] not consistent: "
                        f"Java={value!r} vs Python={python_java_impls[name]!r}"
                    )
            else:
                errors.append(
                    f"Java have {resource_type}.{name}，but Python ResourceName.{resource_type}.Java missing corresponding constant"
                )

        for name, value in java_python_impls.items():
            py_name = _find_python_name_for_value(python_impls, value, name)
            if py_name is not None:
                if python_impls[py_name] != value:
                    errors.append(
                        f"[{resource_type}.Python.{name}] not consistent: "
                        f"Java.Python={value!r} vs Python.{py_name}={python_impls[py_name]!r}"
                    )
            else:
                errors.append(
                    f"Java have {resource_type}.Python.{name}, but Python ResourceName.{resource_type} missing corresponding constant（{value!r}）"
                )

        for name in python_java_impls:
            if name not in java_impls:
                errors.append(
                    f"Python have {resource_type}.Java.{name}, but Java ResourceName.{resource_type} missing corresponding constant"
                )

        for name, value in python_impls.items():
            if not _find_python_name_for_value(java_python_impls, value, name):
                if value.startswith("flink_agents."):
                    warnings.append(
                        f"Python have {resource_type}.{name}（Python), but Java ResourceName.{resource_type}.Python missing corresponding constant"
                    )

    return errors, warnings


def main() -> int:
    root = Path(__file__).resolve().parent.parent.parent
    java_path = (
        root
        / "api/src/main/java/org/apache/flink/agents/api/resource/ResourceName.java"
    )
    python_path = root / "python/flink_agents/api/resource.py"

    if not java_path.exists():
        print(f"error: can`t find {java_path}", file=sys.stderr)
        return 1
    if not python_path.exists():
        print(f"error: can`t find {python_path}", file=sys.stderr)
        return 1

    java_map = parse_java_resource_name(java_path)
    python_map = get_python_resource_name_map(python_path)

    debug = __import__("os").environ.get("RESOURCE_DEBUG")
    if debug:
        import json

        print(
            "Java map:",
            json.dumps(
                {str(k): v for k, v in java_map.items()}, indent=2, ensure_ascii=False
            ),
        )
        print(
            "Python map:",
            json.dumps(
                {str(k): v for k, v in python_map.items()}, indent=2, ensure_ascii=False
            ),
        )

    errors, warnings = check_consistency(java_map, python_map)
    errors.extend(
        check_mcp_consistency(
            _parse_java_mcp_constants(java_path),
            _parse_python_mcp_constants(python_path),
        )
    )

    if errors:
        print("ResourceName Cross-language consistency check failed:", file=sys.stderr)
        for e in errors:
            print(f"  error: {e}", file=sys.stderr)
        return 1

    if warnings:
        print("ResourceName Cross-language consistency check warn:", file=sys.stderr)
        for w in warnings:
            print(f"  warnings: {w}", file=sys.stderr)
    else:
        print("ResourceName Cross-language consistency check successful")

    return 0


if __name__ == "__main__":
    sys.exit(main())
