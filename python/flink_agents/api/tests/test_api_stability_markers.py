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
"""Checks the Python API declarations that ``API.md`` covers.

Every public class and module-level function under ``flink_agents.api`` resolves
a stability classification, from its own marker or the nearest enclosing
class's, and every marker carries valid lifecycle metadata. Declarations are
read from source with ``ast``, so nothing is imported. Members use their class's
classification, so a declaration can only be unmarked when its class is.

Declarations not yet classified are listed in
``tools/api-stability/unmarked-python-apis.txt``; that list may only shrink.
Regenerate it with ``REGENERATE_SNAPSHOTS=1``.
"""

import ast
import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterator, List, Set, Tuple

_REPO_ROOT = Path(__file__).resolve().parents[4]
_PACKAGE_ROOT = _REPO_ROOT / "python"
_API_ROOT = _PACKAGE_ROOT / "flink_agents" / "api"
_BASELINE = _REPO_ROOT / "tools" / "api-stability" / "unmarked-python-apis.txt"
_STABILITY_MODULE = "flink_agents.api.stability"
_DECORATORS = {"stable", "experimental", "internal", "deprecated"}
_METADATA = {"Stable", "Experimental", "Internal", "Deprecated"}
_CLASSIFICATIONS = {"stable", "experimental", "internal"}
_VERSION = re.compile(r"\d+\.\d+\.\d+")
_LICENSE_HEADER = """\
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Python API classes and functions without a stability classification (see
# API.md). Remove a declaration once it is marked; do not add new entries.
# Regenerate with, from python/:
# REGENERATE_SNAPSHOTS=1 pytest flink_agents/api/tests/test_api_stability_markers.py
"""


@dataclass(frozen=True)
class _Marker:
    """A lifecycle marker found in source: a decorator or Annotated metadata."""

    kind: str  # stable, experimental, internal or deprecated
    since: str | None = None
    in_progress: bool = False


@dataclass
class _ModuleScan:
    """Declarations and marker problems found in one module."""

    unmarked: List[str] = field(default_factory=list)
    problems: List[str] = field(default_factory=list)


class _StabilityNames:
    """How a module refers to the stability decorators and metadata classes."""

    def __init__(self, tree: ast.Module, module: str, is_package: bool) -> None:
        self.names: Dict[str, str] = {}
        self.modules: Set[str] = set()
        # A relative import starts from the package: the module itself for an
        # __init__.py, else the module's parent.
        package = module if is_package else module.rsplit(".", 1)[0]
        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom):
                source = node.module or ""
                if node.level:
                    base = package.split(".")
                    base = base[: len(base) - (node.level - 1)]
                    source = ".".join(base + ([source] if source else []))
                for alias in node.names:
                    if source == _STABILITY_MODULE:
                        self.names[alias.asname or alias.name] = alias.name
                    elif f"{source}.{alias.name}" == _STABILITY_MODULE:
                        self.modules.add(alias.asname or alias.name)
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    if alias.name == _STABILITY_MODULE and alias.asname:
                        self.modules.add(alias.asname)

    def resolve(self, node: ast.expr) -> str | None:
        """The stability module name that ``node`` refers to, if any."""
        if isinstance(node, ast.Name):
            return self.names.get(node.id)
        if (
            isinstance(node, ast.Attribute)
            and isinstance(node.value, ast.Name)
            and node.value.id in self.modules
        ):
            return node.attr
        return None


def _marker_from_call(names: _StabilityNames, node: ast.expr) -> _Marker | None:
    func = node.func if isinstance(node, ast.Call) else node
    name = names.resolve(func)
    if name is None:
        return None
    kind = name.lower()
    if kind not in _DECORATORS:
        return None
    kwargs = {}
    if isinstance(node, ast.Call):
        for keyword in node.keywords:
            if isinstance(keyword.value, ast.Constant):
                kwargs[keyword.arg] = keyword.value.value
    return _Marker(kind, kwargs.get("since"), bool(kwargs.get("in_progress", False)))


def _decorator_markers(names: _StabilityNames, node: ast.AST) -> List[_Marker]:
    markers = []
    for decorator in getattr(node, "decorator_list", []):
        marker = _marker_from_call(names, decorator)
        if marker is not None:
            markers.append(marker)
    return markers


def _annotated_markers(names: _StabilityNames, node: ast.AnnAssign) -> List[_Marker]:
    markers = []
    for child in ast.walk(node.annotation):
        if isinstance(child, ast.Call) and names.resolve(child.func) in _METADATA:
            marker = _marker_from_call(names, child)
            if marker is not None:
                markers.append(marker)
    return markers


def _problems(name: str, markers: List[_Marker]) -> List[str]:
    problems = []
    if sum(m.kind in _CLASSIFICATIONS for m in markers) > 1:
        problems.append(f"{name}: more than one of stable, experimental and internal")
    for marker in markers:
        version_ok = isinstance(marker.since, str) and _VERSION.fullmatch(marker.since)
        if marker.kind in ("stable", "deprecated") and not version_ok:
            problems.append(
                f"{name}: {marker.kind}(since) must be a release version such as 1.0.0"
            )
        if marker.kind == "experimental":
            if marker.in_progress and marker.since is not None:
                problems.append(
                    f"{name}: experimental(in_progress=True) must not set since"
                )
            if not marker.in_progress and not version_ok:
                problems.append(
                    f"{name}: experimental needs since as a release version such as"
                    " 1.0.0, or in_progress=True"
                )
    return problems


def _classification(markers: List[_Marker]) -> str | None:
    for marker in markers:
        if marker.kind in _CLASSIFICATIONS:
            return marker.kind
    return None


def _public_names(tree: ast.Module) -> Set[str] | None:
    for node in tree.body:
        if (
            isinstance(node, ast.Assign)
            and any(isinstance(t, ast.Name) and t.id == "__all__" for t in node.targets)
            and isinstance(node.value, ast.List | ast.Tuple)
        ):
            return {e.value for e in node.value.elts if isinstance(e, ast.Constant)}
    return None


def scan_source(source: str, module: str, is_package: bool = False) -> _ModuleScan:
    """Scan one module's source for unmarked declarations and invalid markers."""
    tree = ast.parse(source)
    names = _StabilityNames(tree, module, is_package)
    scan = _ModuleScan()
    public = _public_names(tree)

    def is_public(name: str, top_level: bool) -> bool:
        if top_level and public is not None:
            return name in public
        return not name.startswith("_")

    def visit(
        node: ast.AST, qualname: str, inherited: str | None, top_level: bool
    ) -> None:
        for child in ast.iter_child_nodes(node):
            if isinstance(child, ast.AnnAssign):
                markers = _annotated_markers(names, child)
                target = getattr(child.target, "id", "<target>")
                scan.problems.extend(_problems(f"{qualname}.{target}", markers))
                continue
            if not isinstance(
                child, ast.ClassDef | ast.FunctionDef | ast.AsyncFunctionDef
            ):
                continue
            name = f"{qualname}.{child.name}"
            markers = _decorator_markers(names, child)
            scan.problems.extend(_problems(name, markers))
            own = _classification(markers)
            declared = is_public(child.name, top_level) and (
                isinstance(child, ast.ClassDef) or top_level
            )
            if declared and own is None and inherited is None:
                scan.unmarked.append(name)
            if isinstance(child, ast.ClassDef):
                visit(child, name, own or inherited, False)

    visit(tree, module, None, True)
    return scan


def _api_modules() -> Iterator[Tuple[str, Path, bool]]:
    for path in sorted(_API_ROOT.rglob("*.py")):
        relative = path.relative_to(_PACKAGE_ROOT).with_suffix("")
        parts = relative.parts
        if "tests" in parts or any(
            p.startswith("_") and p != "__init__" for p in parts
        ):
            continue
        is_package = parts[-1] == "__init__"
        module = ".".join(parts[:-1] if is_package else parts)
        yield module, path, is_package


def _scan_api() -> _ModuleScan:
    total = _ModuleScan()
    for module, path, is_package in _api_modules():
        scan = scan_source(path.read_text(encoding="utf-8"), module, is_package)
        total.unmarked.extend(scan.unmarked)
        total.problems.extend(scan.problems)
    return total


def _read_baseline() -> Set[str]:
    if not _BASELINE.exists():
        return set()
    return {
        line.strip()
        for line in _BASELINE.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.startswith("#")
    }


def test_every_api_declaration_resolves_a_classification() -> None:
    unmarked = set(_scan_api().unmarked)
    if os.environ.get("REGENERATE_SNAPSHOTS", "").lower() in {"1", "true", "yes"}:
        _BASELINE.parent.mkdir(parents=True, exist_ok=True)
        _BASELINE.write_text(
            _LICENSE_HEADER + "".join(f"{name}\n" for name in sorted(unmarked)),
            encoding="utf-8",
        )
        return

    baseline = _read_baseline()
    new = sorted(unmarked - baseline)
    assert not new, (
        "API declarations without a stability marker; mark them stable, "
        "experimental or internal (see contribution-guides/"
        f"api-stability-guidelines.md): {new}"
    )
    stale = sorted(baseline - unmarked)
    assert not stale, (
        f"Classified or removed declarations still listed in {_BASELINE}; "
        f"delete these lines: {stale}"
    )


def test_every_marker_carries_valid_metadata() -> None:
    problems = _scan_api().problems
    assert not problems, f"Invalid stability or deprecation metadata: {problems}"


def test_checker_rules() -> None:
    source = """
from typing import Annotated
from flink_agents.api.stability import Experimental, Stable, deprecated, stable
from flink_agents.api import stability as st
from .stability import internal as hidden


@deprecated(since="1.2.0")
@stable(since="1.0.0")
class Marked:
    class Nested:
        pass

    LIMIT: Annotated[int, Experimental(in_progress=True)] = 1


@st.experimental(in_progress=True)
def aliased():
    pass


@hidden
class Relative:
    pass


class Unmarked:
    class Inner:
        pass

    def method(self):
        pass


def unmarked_function():
    pass


def _private():
    pass


@stable(since="1.0")
@st.experimental(since="1.1.0", in_progress=True)
class Broken:
    BAD: Annotated[int, Stable(since="")] = 1
"""
    scan = scan_source(source, "flink_agents.api.sample")

    package = scan_source(
        "from .stability import stable\n\n@stable(since='1.0.0')\nclass A:\n    pass\n",
        "flink_agents.api",
        is_package=True,
    )
    assert package.unmarked == []
    assert package.problems == []

    assert scan.unmarked == [
        "flink_agents.api.sample.Unmarked",
        "flink_agents.api.sample.Unmarked.Inner",
        "flink_agents.api.sample.unmarked_function",
    ]
    assert scan.problems == [
        "flink_agents.api.sample.Broken: more than one of stable, experimental and internal",
        "flink_agents.api.sample.Broken: stable(since) must be a release version such as 1.0.0",
        "flink_agents.api.sample.Broken: experimental(in_progress=True) must not set since",
        "flink_agents.api.sample.Broken.BAD: stable(since) must be a release version such as 1.0.0",
    ]
