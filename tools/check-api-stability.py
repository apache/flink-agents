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
"""Check stability markers on the Python code APIs and built-in Resource options.

In the API package, public classes, module-level functions, type aliases and
constants exported through ``__all__`` need a classification. Members can use
their enclosing class's marker. In integrations, only ResourceOption fields
on configuration classes and their enclosing markers are checked.
Every marker, including those on API fields and parameters,
carries valid lifecycle metadata, and only a stable declaration can be deprecated.
YAML declarations are checked by their own lifecycle validation. Declarations
are read from source with ``ast``: stdlib only, nothing imported, no build step.

Usage, from the repository root:
    python3 tools/check-api-stability.py              # check the Python declarations
    python3 tools/check-api-stability.py --self-test  # check the checker's rules

Exits 1 and lists the problems when a check fails.
"""

import ast
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterator, List, Set, Tuple

_REPO_ROOT = Path(__file__).resolve().parents[1]
_PACKAGE_ROOT = _REPO_ROOT / "python"
_API_ROOT = _PACKAGE_ROOT / "flink_agentic_streams" / "api"
_INTEGRATIONS_ROOT = _PACKAGE_ROOT / "flink_agentic_streams" / "integrations"
_STABILITY_MODULE = "flink_agentic_streams.api.stability"
_VERSIONS_MODULE = "flink_agentic_streams.api.api_versions"
_DECORATORS = {"stable", "experimental", "internal", "deprecated"}
_METADATA = {"Stable", "Experimental", "Internal", "Deprecated"}
_CLASSIFICATIONS = {"stable", "experimental", "internal"}
_VERSION = re.compile(r"\d+\.\d+\.\d+")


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
    # For the exported-constant check, which follows imports across modules.
    exports: Set[str] | None = None
    imports: Dict[str, Tuple[str, str]] = field(default_factory=dict)
    constants: Dict[str, bool] = field(default_factory=dict)  # name: classified


_BUILTIN_TYPES = frozenset(
    [
        "bool",
        "bytes",
        "dict",
        "float",
        "frozenset",
        "int",
        "list",
        "object",
        "set",
        "str",
        "tuple",
        "type",
    ]
)


def _load_versions() -> Dict[str, str]:
    """The release constants in api_versions.py, such as ``V1_0_0 = "1.0.0"``."""
    path = _API_ROOT / "api_versions.py"
    if not path.exists():
        return {}
    versions = {}
    for node in ast.parse(path.read_text(encoding="utf-8")).body:
        target = node.target if isinstance(node, ast.AnnAssign) else None
        if isinstance(node, ast.Assign) and len(node.targets) == 1:
            target = node.targets[0]
        value = getattr(node, "value", None)
        if (
            isinstance(target, ast.Name)
            and isinstance(value, ast.Constant)
            and isinstance(value.value, str)
        ):
            versions[target.id] = value.value
    return versions


_VERSIONS = _load_versions()


class _StabilityNames:
    """How a module refers to the stability markers and the release constants."""

    def __init__(self, tree: ast.Module, module: str, *, is_package: bool) -> None:
        self.names: Dict[str, str] = {}
        self.modules: Set[str] = set()
        self.version_names: Dict[str, str] = {}
        self.version_modules: Set[str] = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom):
                source = _import_source(node, module, is_package=is_package)
                for alias in node.names:
                    local = alias.asname or alias.name
                    if source == _STABILITY_MODULE:
                        self.names[local] = alias.name
                    elif f"{source}.{alias.name}" == _STABILITY_MODULE:
                        self.modules.add(local)
                    elif source == _VERSIONS_MODULE:
                        self.version_names[local] = alias.name
                    elif f"{source}.{alias.name}" == _VERSIONS_MODULE:
                        self.version_modules.add(local)
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    if alias.name == _STABILITY_MODULE and alias.asname:
                        self.modules.add(alias.asname)
                    elif alias.name == _VERSIONS_MODULE and alias.asname:
                        self.version_modules.add(alias.asname)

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

    def version(self, node: ast.expr) -> object:
        """A literal, or the value of a release constant from api_versions."""
        if isinstance(node, ast.Constant):
            return node.value
        constant = None
        if isinstance(node, ast.Name):
            constant = self.version_names.get(node.id)
        elif (
            isinstance(node, ast.Attribute)
            and isinstance(node.value, ast.Name)
            and node.value.id in self.version_modules
        ):
            constant = node.attr
        return _VERSIONS.get(constant) if constant else None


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
            kwargs[keyword.arg] = names.version(keyword.value)
    return _Marker(kind, kwargs.get("since"), bool(kwargs.get("in_progress", False)))


def _decorator_markers(names: _StabilityNames, node: ast.AST) -> List[_Marker]:
    markers = []
    for decorator in getattr(node, "decorator_list", []):
        marker = _marker_from_call(names, decorator)
        if marker is not None:
            markers.append(marker)
    return markers


def _annotated_markers(names: _StabilityNames, annotation: ast.expr) -> List[_Marker]:
    markers = []
    for child in ast.walk(annotation):
        if isinstance(child, ast.Call) and names.resolve(child.func) in _METADATA:
            marker = _marker_from_call(names, child)
            if marker is not None:
                markers.append(marker)
    return markers


def _name(node: ast.expr) -> str:
    """The last part of a plain or dotted name, or an empty string."""
    return getattr(node, "attr", None) or getattr(node, "id", "")


def _is_type(node: ast.expr | None) -> bool:
    """Whether an expression reads as a type: ``Annotated[...]`` or ``A | B``."""
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.BitOr):
        return all(_is_type(side) for side in (node.left, node.right))
    if isinstance(node, ast.Subscript):
        node = node.value
        name = node.attr if isinstance(node, ast.Attribute) else getattr(node, "id", "")
    elif isinstance(node, ast.Name):
        name = node.id
    else:
        return isinstance(node, ast.Constant) and node.value is None
    # CapWords or a builtin type; an upper-case name is a constant.
    return name in _BUILTIN_TYPES or (name[:1].isupper() and not name.isupper())


def _type_alias(node: ast.AST) -> Tuple[str, ast.expr] | None:
    """The name and value of ``X = <type>`` or ``X: TypeAlias = <type>``, if any."""
    if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
        if _name(node.annotation) == "TypeAlias" and node.value is not None:
            return node.target.id, node.value
    if (
        isinstance(node, ast.Assign)
        and len(node.targets) == 1
        and isinstance(node.targets[0], ast.Name)
        and isinstance(node.value, ast.Subscript | ast.BinOp)
        and _is_type(node.value)
    ):
        return node.targets[0].id, node.value
    return None


def _alias_markers(names: _StabilityNames, value: ast.expr) -> List[_Marker]:
    """Markers on the alias itself, not those of the types it is built from."""
    if not (
        isinstance(value, ast.Subscript)
        and _name(value.value) == "Annotated"
        and isinstance(value.slice, ast.Tuple)
    ):
        return []
    markers = []
    for metadata in value.slice.elts[1:]:
        if isinstance(metadata, ast.Call) and names.resolve(metadata.func) in _METADATA:
            marker = _marker_from_call(names, metadata)
            if marker is not None:
                markers.append(marker)
    return markers


def _enum_members(node: ast.AST) -> Set[str] | None:
    """The names an enum class assigns, or None when ``node`` is not an enum."""
    if not isinstance(node, ast.ClassDef) or not any(
        _name(base).endswith(("Enum", "Flag")) for base in node.bases
    ):
        return None
    members = set()
    for child in node.body:
        targets = child.targets if isinstance(child, ast.Assign) else []
        if isinstance(child, ast.AnnAssign) and child.value is not None:
            targets = [child.target]
        members.update(_name(target) for target in targets)
    return members


def _is_hidden_from_type_checkers(node: ast.AST) -> bool:
    """Whether ``node`` is an ``if not TYPE_CHECKING:`` block."""
    return (
        isinstance(node, ast.If)
        and isinstance(node.test, ast.UnaryOp)
        and isinstance(node.test.op, ast.Not)
        and _name(node.test.operand) == "TYPE_CHECKING"
    )


def _field_problems(
    names: _StabilityNames,
    node: ast.AnnAssign,
    qualname: str,
    members: Set[str] | None,
    *,
    hidden: bool,
    inherited: str | None,
) -> List[str]:
    """Problems of a field's markers, including where an enum member declares them."""
    markers = _annotated_markers(names, node.annotation)
    target = _name(node.target) or "<target>"
    name = f"{qualname}.{target}"
    problems = _problems(name, markers, inherited)
    if markers and members is not None:
        if hidden and target not in members:
            problems.append(f"{name}: marks an enum member that does not exist")
        if not hidden and target in members:
            problems.append(
                f"{name}: enum members must stay unannotated; declare the marker under"
                " 'if not TYPE_CHECKING:'"
            )
    return problems


def _parameter_problems(
    names: _StabilityNames,
    node: ast.FunctionDef | ast.AsyncFunctionDef,
    qualname: str,
    inherited: str | None,
) -> List[str]:
    """Problems of the markers that a function's parameters declare with Annotated."""
    args = node.args
    parameters = [*args.posonlyargs, *args.args, *args.kwonlyargs]
    parameters += [a for a in (args.vararg, args.kwarg) if a is not None]
    problems = []
    for parameter in parameters:
        if parameter.annotation is not None:
            markers = _annotated_markers(names, parameter.annotation)
            name = f"{qualname}({parameter.arg})"
            problems.extend(_problems(name, markers, inherited))
    return problems


def _problems(
    name: str, markers: List[_Marker], inherited: str | None = None
) -> List[str]:
    """Problems of one declaration's markers; ``inherited`` is its enclosing one's."""
    problems = []
    if sum(m.kind in _CLASSIFICATIONS for m in markers) > 1:
        problems.append(f"{name}: more than one of stable, experimental and internal")
    deprecated = any(m.kind == "deprecated" for m in markers)
    if deprecated and (_classification(markers) or inherited) != "stable":
        problems.append(f"{name}: only a stable declaration can be deprecated")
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


def _import_source(node: ast.ImportFrom, module: str, *, is_package: bool) -> str:
    """The absolute module that a from-import reads from."""
    source = node.module or ""
    if not node.level:
        return source
    # A relative import starts from the package: the module itself for an
    # __init__.py, else the module's parent.
    base = (module if is_package else module.rsplit(".", 1)[0]).split(".")
    base = base[: len(base) - (node.level - 1)]
    return ".".join(base + ([source] if source else []))


def _module_constants(names: _StabilityNames, tree: ast.Module) -> Dict[str, bool]:
    """Module-level constants, and whether each declares a classification."""
    constants = {}
    for node in tree.body:
        if _type_alias(node) is not None:
            continue
        if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            markers = _annotated_markers(names, node.annotation)
            constants[node.target.id] = _classification(markers) is not None
        elif (
            isinstance(node, ast.Assign)
            and len(node.targets) == 1
            and isinstance(node.targets[0], ast.Name)
        ):
            constants[node.targets[0].id] = False
    return {n: c for n, c in constants.items() if not n.startswith("__")}


def _declarations(body: List[ast.stmt], scope: str) -> Iterator[Tuple[str, ast.stmt]]:
    """Module and class declarations, keeping nested classes in their own scope."""
    for node in body:
        yield scope, node
        if isinstance(node, ast.ClassDef):
            yield from _declarations(node.body, f"{scope}.{node.name}")


def _assigned_names(node: ast.Assign | ast.AnnAssign, scope: str) -> List[str]:
    targets = node.targets if isinstance(node, ast.Assign) else [node.target]
    return [f"{scope}.{t.id}" for t in targets if isinstance(t, ast.Name)]


def _option_type(expr: ast.expr) -> ast.expr:
    """Unwrap a single option type, leaving collections at their outer type."""
    while isinstance(expr, ast.Subscript):
        if _name(expr.value) in {"ClassVar", "Final"}:
            expr = expr.slice
        elif _name(expr.value) == "Annotated" and isinstance(expr.slice, ast.Tuple):
            expr = expr.slice.elts[0]
        else:
            return expr.value
    return expr


def _option_fields(modules: List[Tuple[str, ast.Module, bool]]) -> Set[str]:
    """Find configuration fields without importing providers or running their SDKs."""
    derived: Dict[str, Set[str]] = {}
    shared: Dict[str, Set[str]] = {}
    options: Set[str] = set()
    option_type = "flink_agentic_streams.api.resource_option.ResourceOption"

    def collect(module: str, tree: ast.Module, *, is_package: bool) -> None:
        imports: Dict[str, str] = {}

        def resolve(expr: ast.expr) -> str:
            root, dot, rest = ast.unparse(expr).partition(".")
            return imports.get(root, f"{module}.{root}") + dot + rest

        for scope, node in _declarations(tree.body, module):
            if isinstance(node, ast.ImportFrom) and scope == module:
                origin = _import_source(node, module, is_package=is_package)
                for alias in node.names:
                    local = alias.asname or alias.name
                    imports[local] = f"{origin}.{alias.name}"
                    # An imported base or shared option can be re-exported.
                    for links in (derived, shared):
                        links.setdefault(imports[local], set()).add(f"{module}.{local}")
            elif isinstance(node, ast.Import) and scope == module:
                for alias in node.names:
                    root = alias.name.split(".")[0]
                    imports[alias.asname or root] = alias.name if alias.asname else root
            elif isinstance(node, ast.ClassDef):
                for base in node.bases:
                    if isinstance(base, ast.Subscript):
                        base = base.value
                    derived.setdefault(resolve(base), set()).add(f"{scope}.{node.name}")
            elif (
                isinstance(node, ast.Assign | ast.AnnAssign) and node.value is not None
            ):
                fields = _assigned_names(node, scope)
                if (
                    isinstance(node.value, ast.Call)
                    and resolve(_option_type(node.value.func)) == option_type
                ) or (
                    isinstance(node, ast.AnnAssign)
                    and resolve(_option_type(node.annotation)) == option_type
                ):
                    options.update(fields)
                elif isinstance(node.value, ast.Name | ast.Attribute):
                    shared.setdefault(resolve(node.value), set()).update(fields)

    def reachable(roots: Set[str], links: Dict[str, Set[str]]) -> Set[str]:
        found = set(roots)
        pending = list(roots)
        while pending:
            for name in links.get(pending.pop(), ()):
                if name not in found:
                    found.add(name)
                    pending.append(name)
        return found

    for module, tree, is_package in modules:
        collect(module, tree, is_package=is_package)
    configs = reachable(
        {"flink_agentic_streams.api.resource_configuration.ResourceConfiguration"},
        derived,
    )
    return {
        name
        for name in reachable(options, shared)
        if name.rpartition(".")[0] in configs
    }


def _scan_resource_options(
    tree: ast.Module, module: str, names: _StabilityNames, fields: Set[str]
) -> _ModuleScan:
    """Check options at their declarations, never inheriting a base class marker."""
    scan = _ModuleScan()

    def visit(cls: ast.ClassDef, prefix: str, inherited: str | None) -> bool:
        qualname = f"{prefix}.{cls.name}"
        markers = _decorator_markers(names, cls)
        classification = _classification(markers)
        default = classification or inherited
        has_options = False
        for child in cls.body:
            if isinstance(child, ast.ClassDef):
                has_options |= visit(child, qualname, default)
                continue
            if not isinstance(child, ast.Assign | ast.AnnAssign) or child.value is None:
                continue
            for name in _assigned_names(child, qualname):
                if name not in fields:
                    continue
                has_options = True
                own = (
                    _annotated_markers(names, child.annotation)
                    if isinstance(child, ast.AnnAssign)
                    else []
                )
                scan.problems.extend(_problems(name, own, default))
                if not (_classification(own) or default):
                    scan.unmarked.append(name)
        if has_options:
            scan.problems.extend(_problems(qualname, markers, inherited))
        # Check the enclosing class only if its marker supplies the default.
        return has_options and classification is None

    for node in tree.body:
        if isinstance(node, ast.ClassDef):
            visit(node, module, None)
    return scan


def _scan_module(
    tree: ast.Module, module: str, fields: Set[str], *, is_package: bool
) -> _ModuleScan:
    """Scan one module's source for unmarked declarations and invalid markers."""
    names = _StabilityNames(tree, module, is_package=is_package)
    if module == "flink_agentic_streams.integrations" or module.startswith(
        "flink_agentic_streams.integrations."
    ):
        return _scan_resource_options(tree, module, names, fields)
    scan = _ModuleScan()
    public = _public_names(tree)
    scan.exports = public
    scan.constants = _module_constants(names, tree)
    for node in tree.body:
        if isinstance(node, ast.ImportFrom):
            origin = _import_source(node, module, is_package=is_package)
            for alias in node.names:
                scan.imports[alias.asname or alias.name] = (origin, alias.name)

    def is_public(name: str, *, top_level: bool) -> bool:
        if top_level and public is not None:
            return name in public
        return not name.startswith("_")

    def visit(
        node: ast.AST, qualname: str, inherited: str | None, *, top_level: bool
    ) -> None:
        members = _enum_members(node)
        for child in ast.iter_child_nodes(node):
            alias = _type_alias(child) if top_level else None
            if alias is not None:
                name, markers = (
                    f"{qualname}.{alias[0]}",
                    _alias_markers(names, alias[1]),
                )
                scan.problems.extend(_problems(name, markers))
                if is_public(alias[0], top_level=True) and not _classification(markers):
                    scan.unmarked.append(name)
                continue
            hidden = not top_level and _is_hidden_from_type_checkers(child)
            if hidden or isinstance(child, ast.AnnAssign):
                for declaration in child.body if hidden else [child]:
                    if isinstance(declaration, ast.AnnAssign):
                        scan.problems.extend(
                            _field_problems(
                                names,
                                declaration,
                                qualname,
                                members,
                                hidden=hidden,
                                inherited=inherited,
                            )
                        )
                continue
            if not isinstance(
                child, ast.ClassDef | ast.FunctionDef | ast.AsyncFunctionDef
            ):
                continue
            name = f"{qualname}.{child.name}"
            markers = _decorator_markers(names, child)
            scan.problems.extend(_problems(name, markers, inherited))
            own = _classification(markers)
            if not isinstance(child, ast.ClassDef):
                scan.problems.extend(
                    _parameter_problems(names, child, name, own or inherited)
                )
            declared = is_public(child.name, top_level=top_level) and (
                isinstance(child, ast.ClassDef) or top_level
            )
            if declared and own is None and inherited is None:
                scan.unmarked.append(name)
            if isinstance(child, ast.ClassDef):
                visit(child, name, own or inherited, top_level=False)

    visit(tree, module, None, top_level=True)
    return scan


def _api_modules(root: Path) -> Iterator[Tuple[str, Path, bool]]:
    for path in sorted(root.rglob("*.py")):
        relative = path.relative_to(_PACKAGE_ROOT).with_suffix("")
        parts = relative.parts
        if "tests" in parts:
            continue
        if root == _API_ROOT and any(
            p.startswith("_") and p != "__init__" for p in parts
        ):
            continue
        is_package = parts[-1] == "__init__"
        module = ".".join(parts[:-1] if is_package else parts)
        # The markers themselves are internal, as Java's marker annotations are.
        if module == _STABILITY_MODULE:
            continue
        yield module, path, is_package


def _unmarked_constants(scans: Dict[str, _ModuleScan]) -> List[str]:
    """Constants that a module exports through __all__, where they lack a marker.

    An exported name is followed through from-imports to the module that assigns it.
    """
    unmarked = set()
    for module, scan in scans.items():
        for exported in scan.exports or ():
            source, name = module, exported
            for _ in range(len(scans)):
                defining = scans.get(source)
                if defining is None:
                    break
                if name in defining.constants:
                    if not defining.constants[name]:
                        unmarked.add(f"{source}.{name}")
                    break
                if name not in defining.imports:
                    break
                source, name = defining.imports[name]
    return sorted(unmarked)


def scan_source(source: str, module: str, *, is_package: bool = False) -> _ModuleScan:
    """Scan a single source module."""
    return scan_sources([(module, source, is_package)])


def scan_sources(sources: List[Tuple[str, str, bool]]) -> _ModuleScan:
    """Scan modules, given as (module, source, is_package), and their exports."""
    total = _ModuleScan()
    scans = {}
    modules = [(mod, ast.parse(source), pkg) for mod, source, pkg in sources]
    fields = _option_fields(modules)
    for module, tree, is_package in modules:
        scan = _scan_module(tree, module, fields, is_package=is_package)
        scans[module] = scan
        total.unmarked.extend(scan.unmarked)
        total.problems.extend(scan.problems)
    total.unmarked.extend(_unmarked_constants(scans))
    return total


def _scan_api() -> _ModuleScan:
    return scan_sources(
        [
            (module, path.read_text(encoding="utf-8"), is_package)
            for root in (_API_ROOT, _INTEGRATIONS_ROOT)
            for module, path, is_package in _api_modules(root)
        ]
    )


def _test_resource_options() -> None:
    module = "flink_agentic_streams.integrations.sample"
    base = """
import flink_agentic_streams.api.resource_configuration as rc
from flink_agentic_streams.api.stability import stable

@stable(since="1.0.0")
class Settings(rc.ResourceConfiguration):
    pass
"""
    source = """
from typing import Annotated, ClassVar
from flink_agentic_streams.api.sample import Settings as Config
from flink_agentic_streams.integrations.common import SHARED
from flink_agentic_streams.api.resource_option import ResourceOption as Option
from flink_agentic_streams.api.stability import Deprecated, Experimental, Stable, stable

@stable(since="1.0.0")
class _Base(Config):
    OLD: Annotated[Option[str], Deprecated(since="1.1.0")] = Option("old", str)
    NEW: Annotated[Option[str], Experimental(), Deprecated(since="1.1.0")] = Option("new", str)

class Child(_Base):
    KEY = Option("key", str)
    REUSED = SHARED
    ALIAS: ClassVar[Option[str]] = get_option()
    OWN: Annotated[Option[str], Stable(since="1.0.0")] = Option("own", str)
    OPTIONS: ClassVar[tuple[Option, ...]] = ()

@stable(since="1.0")
class Outer:
    class Nested(Config):
        LIMIT = Option("limit", int)

class Other(Outer.Nested):
    LIMIT = Option("other", int)

@stable(since="")
class Provider:
    class Nested:
        LOCAL = Option("local", int)
    PER_CALL = Option("per-call", str)
    def request(self, timeout: Annotated[int, Experimental()]):
        local = Option("local", int)
"""
    common = """
from flink_agentic_streams.api.resource_option import ResourceOption
SHARED = ResourceOption("shared", str)
"""
    scan = scan_sources(
        [
            (module, source, False),
            ("flink_agentic_streams.api.sample", base, False),
            ("flink_agentic_streams.integrations.common", common, False),
        ]
    )
    assert scan.unmarked == [
        f"{module}.Child.KEY",
        f"{module}.Child.REUSED",
        f"{module}.Child.ALIAS",
        f"{module}.Other.LIMIT",
    ]
    assert scan.problems == [
        f"{module}._Base.NEW: only a stable declaration can be deprecated",
        f"{module}._Base.NEW: experimental needs since as a release version"
        " such as 1.0.0, or in_progress=True",
        f"{module}.Outer: stable(since) must be a release version such as 1.0.0",
    ]


def _self_test() -> None:
    _test_resource_options()
    modules = [module for module, _, _ in _api_modules(_API_ROOT)]
    assert "flink_agentic_streams.api.chat_message" in modules
    assert _STABILITY_MODULE not in modules
    source = """
from typing import Annotated
from flink_agentic_streams.api.stability import Experimental, Stable, deprecated, stable
from flink_agentic_streams.api import stability as st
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
    scan = scan_source(source, "flink_agentic_streams.api.sample")

    package = scan_source(
        "from .stability import stable\n\n@stable(since='1.0.0')\nclass A:\n    pass\n",
        "flink_agentic_streams.api",
        is_package=True,
    )
    assert package.unmarked == []
    assert package.problems == []

    # Release constants from api_versions, imported directly or through the module.
    constants = scan_source(
        "from flink_agentic_streams.api import api_versions as av\n"
        "from flink_agentic_streams.api.api_versions import V1_0_0, V9_9_9\n"
        "from flink_agentic_streams.api.stability import experimental, stable\n\n"
        "@stable(since=V1_0_0)\nclass A:\n    pass\n\n"
        "@experimental(since=av.V1_0_0)\nclass B:\n    pass\n\n"
        "@stable(since=V9_9_9)\nclass C:\n    pass\n",
        "flink_agentic_streams.api.sample",
    )
    # Type aliases: the marker must be the alias's own, and a field that uses a marked
    # alias does not need or repeat it.
    aliases = scan_source(
        "import re\n"
        "from typing import Annotated, Literal, TypeAlias\n"
        "from flink_agentic_streams.api.stability import Experimental, Stable, stable\n\n"
        "Marked = Annotated[int | str, object(), Stable(since='1.0.0')]\n"
        "Nested = Annotated[Annotated[int, Stable(since='1.0.0')] | str, object()]\n"
        "Union = int | None\n"
        "Language = Literal['python', 'java']\n"
        "Explicit: TypeAlias = 'int'\n"
        "Invalid = Annotated[int, Experimental()]\n"
        "_Private = Annotated[int, object()]\n"
        "FLAGS = re.IGNORECASE | re.ASCII\n"
        "ENTRY = FLAGS[0]\n\n"
        "@stable(since='1.0.0')\nclass A:\n    field: Marked = 1\n",
        "flink_agentic_streams.api.sample",
    )
    assert aliases.unmarked == [
        "flink_agentic_streams.api.sample.Nested",
        "flink_agentic_streams.api.sample.Union",
        "flink_agentic_streams.api.sample.Language",
        "flink_agentic_streams.api.sample.Explicit",
    ]
    assert aliases.problems == [
        "flink_agentic_streams.api.sample.Invalid: experimental needs since as a release version"
        " such as 1.0.0, or in_progress=True",
    ]
    # Enum members: type checkers need unannotated assignments, so the markers live in
    # a block they skip and must name members that the enum assigns.
    enums = scan_source(
        "import enum\n"
        "import typing\n"
        "from enum import Enum\n"
        "from typing import TYPE_CHECKING, Annotated\n"
        "from flink_agentic_streams.api.stability import Experimental, Internal, stable\n\n"
        "@stable(since='1.0.0')\nclass Good(str, Enum):\n"
        "    A = 'a'\n    B = 'b'\n"
        "    label: Annotated[str, Internal()]\n"
        "    if not TYPE_CHECKING:\n"
        "        B: Annotated[str, Experimental(in_progress=True)]\n\n"
        "@stable(since='1.0.0')\nclass Bad(enum.IntFlag):\n"
        "    A: Annotated[int, Internal()] = 1\n    B = 2\n"
        "    if not typing.TYPE_CHECKING:\n"
        "        B: Annotated[int, Experimental()]\n"
        "        C: Annotated[int, Internal()]\n\n"
        "@stable(since='1.0.0')\nclass Plain:\n"
        "    NAME: Annotated[str, Internal()] = 'n'\n",
        "flink_agentic_streams.api.sample",
    )
    assert enums.unmarked == []
    assert enums.problems == [
        "flink_agentic_streams.api.sample.Bad.A: enum members must stay unannotated; declare the"
        " marker under 'if not TYPE_CHECKING:'",
        "flink_agentic_streams.api.sample.Bad.B: experimental needs since as a release version"
        " such as 1.0.0, or in_progress=True",
        "flink_agentic_streams.api.sample.Bad.C: marks an enum member that does not exist",
    ]
    # Parameters declare markers with Annotated, on any kind of parameter, and only a
    # declaration that is stable, by its own marker or its enclosing one's, can be
    # deprecated.
    lifecycle = scan_source(
        "from typing import Annotated\n"
        "from flink_agentic_streams.api.stability import (\n"
        "    Deprecated, Experimental, Stable, deprecated, experimental, stable,\n"
        ")\n\n"
        "@stable(since='1.0.0')\n"
        "def tool(\n"
        "    a: Annotated[int, Experimental(since='1.0.0')],\n"
        "    /,\n"
        "    b: Annotated[int, Experimental()] = 0,\n"
        "    *args: Annotated[int, Stable(since='1.0')],\n"
        "    c: Annotated[int, Deprecated(since='1.1.0')] = 0,\n"
        "    **kwargs: Annotated[int, Experimental(since='1.0.0', in_progress=True)],\n"
        "):\n    pass\n\n"
        "@experimental(since='1.0.0')\nclass Young:\n"
        "    old: Annotated[int, Deprecated(since='1.1.0')] = 1\n\n"
        "    @deprecated(since='1.1.0')\n"
        "    def method(self, x: Annotated[int, Deprecated(since='1.1.0')] = 0):\n"
        "        pass\n\n"
        "    @deprecated(since='1.1.0')\n    @stable(since='1.0.0')\n"
        "    def promoted(self):\n        pass\n\n"
        "@deprecated(since='1.1.0')\n@experimental(since='1.0.0')\n"
        "def retired():\n    pass\n",
        "flink_agentic_streams.api.sample",
    )
    assert lifecycle.unmarked == []
    assert lifecycle.problems == [
        "flink_agentic_streams.api.sample.tool(b): experimental needs since as a release version"
        " such as 1.0.0, or in_progress=True",
        "flink_agentic_streams.api.sample.tool(args): stable(since) must be a release version"
        " such as 1.0.0",
        "flink_agentic_streams.api.sample.tool(kwargs): experimental(in_progress=True) must not"
        " set since",
        "flink_agentic_streams.api.sample.Young.old: only a stable declaration can be deprecated",
        "flink_agentic_streams.api.sample.Young.method: only a stable declaration can be"
        " deprecated",
        "flink_agentic_streams.api.sample.Young.method(x): only a stable declaration can be"
        " deprecated",
        "flink_agentic_streams.api.sample.retired: only a stable declaration can be deprecated",
    ]
    # A constant that a module exports through __all__ needs a marker where it is
    # assigned, also when a package re-exports it; other constants do not.
    exported = scan_sources(
        [
            (
                "flink_agentic_streams.api.pkg",
                "from .impl import LIMIT, PLAIN as RENAMED\n"
                "from flink_agentic_streams.api.pkg.impl import OTHER\n"
                "LOCAL = 1\n_PRIVATE = 2\n"
                "__all__ = ['LIMIT', 'RENAMED', 'OTHER', 'LOCAL']\n",
                True,
            ),
            (
                "flink_agentic_streams.api.pkg.impl",
                "from typing import Annotated\n"
                "from flink_agentic_streams.api.stability import Experimental\n"
                "LIMIT: Annotated[float, Experimental(since='1.0.0')] = 1.0\n"
                "PLAIN = 2\nOTHER: float = 3.0\nHIDDEN = 4\n",
                False,
            ),
        ]
    )
    assert exported.problems == []
    assert exported.unmarked == [
        "flink_agentic_streams.api.pkg.LOCAL",
        "flink_agentic_streams.api.pkg.impl.OTHER",
        "flink_agentic_streams.api.pkg.impl.PLAIN",
    ]
    assert _VERSIONS.get("V1_0_0") == "1.0.0"
    assert constants.unmarked == []
    assert constants.problems == [
        "flink_agentic_streams.api.sample.C: stable(since) must be a release version such as 1.0.0",
    ]

    assert scan.unmarked == [
        "flink_agentic_streams.api.sample.Unmarked",
        "flink_agentic_streams.api.sample.Unmarked.Inner",
        "flink_agentic_streams.api.sample.unmarked_function",
    ]
    assert scan.problems == [
        "flink_agentic_streams.api.sample.Broken: more than one of stable, experimental and internal",
        "flink_agentic_streams.api.sample.Broken: stable(since) must be a release version such as 1.0.0",
        "flink_agentic_streams.api.sample.Broken: experimental(in_progress=True) must not set since",
        "flink_agentic_streams.api.sample.Broken.BAD: stable(since) must be a release version such as 1.0.0",
    ]


def main(argv: List[str]) -> int:
    """Run the check, or the checker's own rule tests with --self-test."""
    if argv[1:] == ["--self-test"]:
        _self_test()
        print("check-api-stability self-test passed")
        return 0
    if argv[1:]:
        print(__doc__)
        return 2
    scan = _scan_api()
    for name in sorted(scan.unmarked):
        print(
            f"{name}: no stability marker; mark it stable, experimental or internal"
            " (see contribution-guides/api-stability-guidelines.md)"
        )
    for problem in scan.problems:
        print(problem)
    return 1 if scan.unmarked or scan.problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
