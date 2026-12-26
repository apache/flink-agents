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

import importlib
import importlib.util
import shutil
import sys
import uuid
from importlib.resources import files
from pathlib import Path
from types import ModuleType

import pytest

from flink_agents.plan import function as plan_function
from flink_agents.runtime import _python_dependency

_HELPER_MODULE = "flink_agents.runtime._python_dependency"


@pytest.fixture(autouse=True)
def restore_import_state():
    original_sys_path = list(sys.path)
    original_importer_cache = dict(sys.path_importer_cache)
    original_generations = dict(_python_dependency._JOB_GENERATIONS)
    original_function_cache = dict(plan_function._PYTHON_FUNCTION_CACHE)
    original_helper = sys.modules.get(_HELPER_MODULE)
    imported_packages: set[str] = set()

    yield imported_packages

    sys.path[:] = original_sys_path
    sys.path_importer_cache.clear()
    sys.path_importer_cache.update(original_importer_cache)
    _python_dependency._JOB_GENERATIONS.clear()
    _python_dependency._JOB_GENERATIONS.update(original_generations)
    plan_function._PYTHON_FUNCTION_CACHE.clear()
    plan_function._PYTHON_FUNCTION_CACHE.update(original_function_cache)
    if original_helper is not None:
        sys.modules[_HELPER_MODULE] = original_helper
    for package_name in imported_packages:
        for module_name in list(sys.modules):
            if module_name == package_name or module_name.startswith(
                f"{package_name}."
            ):
                sys.modules.pop(module_name, None)
    importlib.invalidate_caches()


def test_generation_change_reloads_user_package_and_resources(
    tmp_path: Path, restore_import_state
):
    package_name = f"generation_package_{uuid.uuid4().hex}"
    restore_import_state.add(package_name)
    old_generation, old_python_path = _create_generation(
        tmp_path, "old", package_name, "old"
    )
    sys.path.insert(0, str(old_python_path))

    assert _python_dependency.ensure_python_dependency_generation(
        "job-1", str(old_generation)
    )
    old_module = importlib.import_module(f"{package_name}.action")
    assert old_module.VALUE == "old"
    plan_function._PYTHON_FUNCTION_CACHE[(f"{package_name}.action", "handler")] = (
        object()
    )
    assert files(package_name).joinpath("skills", "SKILL.md").read_text() == "old"

    shutil.rmtree(old_generation)
    new_generation, new_python_path = _create_generation(
        tmp_path, "new", package_name, "new"
    )
    sys.path.insert(0, str(new_python_path))

    assert _python_dependency.ensure_python_dependency_generation(
        "job-1", str(new_generation)
    )
    assert package_name not in sys.modules
    assert f"{package_name}.action" not in sys.modules
    assert str(old_python_path) not in sys.path
    assert str(old_python_path) not in sys.path_importer_cache
    assert sys.path[0] == str(new_python_path)
    assert plan_function.get_python_function_cache_size() == 0

    new_module = importlib.import_module(f"{package_name}.action")
    assert new_module.VALUE == "new"
    assert files(package_name).joinpath("skills", "SKILL.md").read_text() == "new"

    # Each Pemja interpreter inserts its configured paths before this guard runs.
    sys.path.insert(0, str(new_python_path))
    assert not _python_dependency.ensure_python_dependency_generation(
        "job-1", str(new_generation)
    )
    assert sys.path.count(str(new_python_path)) == 1
    assert importlib.import_module(f"{package_name}.action") is new_module


def test_generation_change_reloads_bridge_tool_and_hooks(
    tmp_path: Path, restore_import_state, request
):
    from flink_agents.runtime import python_java_utils as bridge

    request.addfinalizer(bridge.clear_compiled_function_caches)

    package = f"generation_package_{uuid.uuid4().hex}"
    restore_import_state.add(package)
    module = f"{package}.action"
    for version in ("old", "new"):
        directory, path = _create_generation(tmp_path, version, package, version)
        (path / package / "action.py").write_text(
            "from flink_agents.api.hooks import ChatHookContext, ToolHookContext\n"
            f"def lookup() -> str:\n    return {version!r}\n"
            "def audit(ctx: ToolHookContext) -> ToolHookContext:\n"
            f"    return ctx.reject_tool_call({version!r})\n"
            "def review(ctx: ChatHookContext) -> ChatHookContext:\n"
            f"    return ctx.reject_chat_call({version!r})\n"
        )
        _python_dependency.ensure_python_dependency_generation(
            "job-bridge", str(directory), str(path)
        )
        tool = bridge.invoke_python_tool(module, "lookup", {})
        hook = bridge.invoke_python_tool_hook(
            module, "audit", {"name": "lookup", "kwargs": {}}
        )
        chat_hook = bridge.invoke_python_chat_hook(
            module, "review", {"name": "model", "messages": []}
        )
        assert tool["blocks"][0]["text"] == version
        assert hook["rejection"] == chat_hook["rejection"] == version


def test_generation_change_preserves_other_active_job(
    tmp_path: Path, restore_import_state
):
    first_package = f"first_package_{uuid.uuid4().hex}"
    second_package = f"second_package_{uuid.uuid4().hex}"
    restore_import_state.update({first_package, second_package})

    first_old_generation, first_old_python_path = _create_generation(
        tmp_path, "first-old", first_package, "first-old"
    )
    second_generation, second_python_path = _create_generation(
        tmp_path, "second", second_package, "second"
    )
    sys.path.insert(0, str(first_old_python_path))

    _python_dependency.ensure_python_dependency_generation(
        "job-1", str(first_old_generation)
    )
    first_old_module = importlib.import_module(f"{first_package}.action")

    sys.path.insert(0, str(second_python_path))
    _python_dependency.ensure_python_dependency_generation(
        "job-2", str(second_generation)
    )
    second_module = importlib.import_module(f"{second_package}.action")

    shutil.rmtree(first_old_generation)
    first_new_generation, first_new_python_path = _create_generation(
        tmp_path, "first-new", first_package, "first-new"
    )
    sys.path.insert(0, str(first_new_python_path))
    _python_dependency.ensure_python_dependency_generation(
        "job-1", str(first_new_generation)
    )

    assert first_old_module.VALUE == "first-old"
    assert first_package not in sys.modules
    assert importlib.import_module(f"{first_package}.action").VALUE == "first-new"
    assert importlib.import_module(f"{second_package}.action") is second_module
    assert str(second_python_path) in sys.path


def test_failed_refresh_is_retried(tmp_path: Path, restore_import_state, monkeypatch):
    package_name = f"retry_package_{uuid.uuid4().hex}"
    restore_import_state.add(package_name)
    old_generation, old_python_path = _create_generation(
        tmp_path, "retry-old", package_name, "old"
    )
    sys.path.insert(0, str(old_python_path))
    _python_dependency.ensure_python_dependency_generation(
        "job-retry", str(old_generation)
    )
    importlib.import_module(f"{package_name}.action")

    shutil.rmtree(old_generation)
    new_generation, new_python_path = _create_generation(
        tmp_path, "retry-new", package_name, "new"
    )
    sys.path.insert(0, str(new_python_path))
    original_invalidate_caches = importlib.invalidate_caches

    def fail_invalidate_caches() -> None:
        msg = "injected cache invalidation failure"
        raise RuntimeError(msg)

    monkeypatch.setattr(
        _python_dependency.importlib,
        "invalidate_caches",
        fail_invalidate_caches,
    )
    with pytest.raises(RuntimeError, match="injected cache invalidation failure"):
        _python_dependency.ensure_python_dependency_generation(
            "job-retry", str(new_generation)
        )

    assert _python_dependency._JOB_GENERATIONS["job-retry"] == str(old_generation)

    monkeypatch.setattr(
        _python_dependency.importlib,
        "invalidate_caches",
        original_invalidate_caches,
    )
    assert _python_dependency.ensure_python_dependency_generation(
        "job-retry", str(new_generation)
    )
    assert importlib.import_module(f"{package_name}.action").VALUE == "new"


def test_activate_uses_configured_python_path(tmp_path: Path, restore_import_state):
    package_name = f"configured_path_{uuid.uuid4().hex}"
    restore_import_state.add(package_name)
    generation, python_path = _create_generation(
        tmp_path, "configured", package_name, "configured"
    )
    normalized = _python_dependency._normalize_path(python_path)
    assert normalized not in sys.path

    assert _python_dependency.ensure_python_dependency_generation(
        "job-configured", str(generation), str(python_path)
    )
    assert sys.path[0] == normalized
    assert importlib.import_module(f"{package_name}.action").VALUE == "configured"

    sys.path.remove(normalized)
    assert not _python_dependency.ensure_python_dependency_generation(
        "job-configured", str(generation), str(python_path)
    )
    assert sys.path[0] == normalized


def test_generation_state_survives_helper_reload_from_job_requirements(
    tmp_path: Path, restore_import_state
):
    package_name = f"helper_reload_{uuid.uuid4().hex}"
    restore_import_state.add(package_name)

    gen_a, path_a = _create_generation(tmp_path, "helper-a", package_name, "a")
    gen_b, path_b = _create_generation(tmp_path, "helper-b", package_name, "b")
    gen_c, path_c = _create_generation(tmp_path, "helper-c", package_name, "c")
    helper_a = _copy_helper_into_generation(path_a)
    helper_b = _copy_helper_into_generation(path_b)
    helper_c = _copy_helper_into_generation(path_c)

    loaded_a = _load_helper_from(helper_a)
    assert loaded_a.ensure_python_dependency_generation(
        "job-fa", str(gen_a), str(path_a)
    )
    assert importlib.import_module(f"{package_name}.action").VALUE == "a"

    shutil.rmtree(gen_a)
    assert loaded_a.ensure_python_dependency_generation(
        "job-fa", str(gen_b), str(path_b)
    )
    assert sys.modules.get(_HELPER_MODULE) is not loaded_a

    loaded_b = _load_helper_from(helper_b)
    state = sys.modules[_python_dependency._STATE_MODULE_NAME]
    assert loaded_b._JOB_GENERATIONS is state.job_generations
    assert loaded_a._JOB_GENERATIONS is state.job_generations
    assert loaded_b._JOB_GENERATIONS["job-fa"] == loaded_b._normalize_path(gen_b)
    assert importlib.import_module(f"{package_name}.action").VALUE == "b"

    shutil.rmtree(gen_b)
    assert loaded_b.ensure_python_dependency_generation(
        "job-fa", str(gen_c), str(path_c)
    )
    loaded_c = _load_helper_from(helper_c)
    assert loaded_c._JOB_GENERATIONS["job-fa"] == loaded_c._normalize_path(gen_c)
    assert importlib.import_module(f"{package_name}.action").VALUE == "c"


def _create_generation(
    tmp_path: Path, generation_name: str, package_name: str, value: str
) -> tuple[Path, Path]:
    generation = tmp_path / f"python-dist-{generation_name}"
    python_path = generation / "python-files" / "user-code"
    package_path = python_path / package_name
    skills_path = package_path / "skills"
    skills_path.mkdir(parents=True)
    (package_path / "__init__.py").write_text("")
    (package_path / "action.py").write_text(f"VALUE = {value!r}\n")
    (skills_path / "SKILL.md").write_text(value)
    return generation, python_path


def _copy_helper_into_generation(python_path: Path) -> Path:
    dest = python_path / "flink_agents" / "runtime" / "_python_dependency.py"
    dest.parent.mkdir(parents=True, exist_ok=True)
    (python_path / "flink_agents" / "__init__.py").write_text("")
    (dest.parent / "__init__.py").write_text("")
    shutil.copy(Path(_python_dependency.__file__), dest)
    return dest


def _load_helper_from(helper_file: Path) -> ModuleType:
    spec = importlib.util.spec_from_file_location(_HELPER_MODULE, helper_file)
    assert spec is not None
    assert spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules[_HELPER_MODULE] = module
    spec.loader.exec_module(module)
    return module
