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
"""Tests for BashTool and its AST-based command validation."""

from pathlib import Path

import pytest

from flink_agentic_streams.plan.tools.bash.bash_tool import BashTool
from flink_agentic_streams.plan.tools.bash.bash_validator import validate_command


@pytest.fixture(scope="module")
def script_dir(tmp_path_factory: pytest.TempPathFactory) -> Path:
    """An allowed-script directory containing a small runnable script."""
    root = tmp_path_factory.mktemp("allowed_scripts")
    scripts = root / "scripts"
    scripts.mkdir()
    script = scripts / "hello.py"
    script.write_text("print('ok')\n")
    return root.resolve()


def test_tool_name_matches_java() -> None:
    assert BashTool.TOOL_NAME == "bash"
    assert BashTool().metadata.name == BashTool.TOOL_NAME


class TestValidateCommand:
    """Tests for the tree-sitter-backed `validate_command` helper."""

    # -- allowlist basics --------------------------------------------------

    def test_allow_whitelisted_command(self) -> None:
        assert validate_command("gh issue list", ["gh", "git"], []) is None

    def test_reject_command_not_in_whitelist(self) -> None:
        error = validate_command("rm -rf /", ["gh", "git"], [])
        assert error is not None
        assert "not allowed" in error

    def test_empty_allowed_commands_rejects(self) -> None:
        assert validate_command("gh issue list", [], []) is not None

    def test_process_cwd_does_not_allow_bare_command(self) -> None:
        """The implicit working directory must not authorize bare commands either."""
        assert validate_command("pwd", [], [str(Path.cwd())]) is not None

    def test_reject_empty_command(self) -> None:
        assert validate_command("", ["gh"], []) is not None
        assert validate_command("   ", ["gh"], []) is not None

    # -- script dirs -------------------------------------------------------

    def test_allow_script_under_allowed_dir(self, script_dir: Path) -> None:
        script = script_dir / "scripts" / "hello.py"
        assert validate_command(f"{script} --flag", [], [str(script_dir)]) is None

    def test_reject_script_outside_allowed_dirs(self, script_dir: Path) -> None:
        assert validate_command("/tmp/unknown.py", [], [str(script_dir)]) is not None

    # -- pipes, &&, ||, ; — each sub-command validated --------------------

    def test_allow_pipe_all_whitelisted(self) -> None:
        assert validate_command("gh issue list | git log", ["gh", "git"], []) is None

    def test_reject_pipe_one_not_whitelisted(self) -> None:
        error = validate_command("gh issue list | grep bug", ["gh", "git"], [])
        assert error is not None
        assert "grep" in error

    def test_reject_and_one_not_whitelisted(self) -> None:
        error = validate_command("gh issue list && rm -rf /", ["gh", "git"], [])
        assert error is not None
        assert "rm" in error

    def test_reject_or_one_not_whitelisted(self) -> None:
        error = validate_command("gh issue list || rm -rf /", ["gh", "git"], [])
        assert error is not None
        assert "rm" in error

    def test_reject_semicolon_one_not_whitelisted(self) -> None:
        assert (
            validate_command("gh issue list; rm -rf /", ["gh", "git"], []) is not None
        )

    def test_reject_newline_one_not_whitelisted(self) -> None:
        assert (
            validate_command("gh issue list\nrm -rf /", ["gh", "git"], []) is not None
        )

    # -- quoting and escaping ---------------------------------------------

    def test_allow_operators_inside_single_quotes(self) -> None:
        assert (
            validate_command("gh issue list --label 'bug|feature'", ["gh"], []) is None
        )

    def test_allow_operators_inside_double_quotes(self) -> None:
        assert validate_command('gh issue list --label "a&&b"', ["gh"], []) is None

    def test_allow_escaped_operator(self) -> None:
        assert validate_command("gh issue list --query a\\|b", ["gh"], []) is None

    # -- env var prefix inside a command ----------------------------------

    def test_allow_env_prefix(self) -> None:
        assert validate_command("FOO=bar echo hi", ["echo"], []) is None

    @pytest.mark.parametrize(
        "name",
        [
            "PATH",
            "BASH_ENV",
            "ENV",
            "SHELLOPTS",
            "CDPATH",
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "DYLD_INSERT_LIBRARIES",
        ],
    )
    def test_reject_execution_changing_env_prefix(self, name: str) -> None:
        assert validate_command(f"{name}=unsafe echo hi", ["echo"], []) == (
            f"Environment variable assignment '{name}' is not allowed."
        )

    def test_reject_env_prefix_command_not_whitelisted(self) -> None:
        assert validate_command("FOO=bar rm -rf /", ["echo"], []) is not None

    def test_reject_standalone_variable_assignment(self) -> None:
        error = validate_command("VALUE='1 + 2'", ["echo"], [])
        assert error is not None
        assert "executable" in error

    # -- injection vectors: MUST be rejected ------------------------------

    def test_reject_dollar_paren_substitution(self) -> None:
        error = validate_command("echo $(rm /)", ["echo"], [])
        assert error is not None
        assert "command_substitution" in error

    def test_reject_backtick_substitution(self) -> None:
        error = validate_command("echo `rm /`", ["echo"], [])
        assert error is not None
        assert "command_substitution" in error

    def test_reject_substitution_in_double_quotes(self) -> None:
        error = validate_command('echo "$(rm /)"', ["echo"], [])
        assert error is not None
        assert "command_substitution" in error

    def test_reject_substitution_via_default_expansion(self) -> None:
        error = validate_command("echo ${FOO:-$(rm /)}", ["echo"], [])
        assert error is not None
        assert "command_substitution" in error

    def test_reject_process_substitution(self) -> None:
        error = validate_command("cat <(true)", ["cat"], [])
        assert error is not None
        assert "process_substitution" in error

    def test_reject_subshell(self) -> None:
        error = validate_command("(rm /)", ["rm"], [])
        assert error is not None
        assert "subshell" in error

    def test_reject_for_loop(self) -> None:
        error = validate_command("for f in *; do echo $f; done", ["echo"], [])
        assert error is not None
        assert "for_statement" in error

    def test_reject_while_loop(self) -> None:
        error = validate_command("while true; do echo x; done", ["echo"], [])
        assert error is not None

    def test_reject_if_statement(self) -> None:
        error = validate_command("if true; then echo hi; fi", ["echo"], [])
        assert error is not None

    def test_reject_function_definition(self) -> None:
        error = validate_command("f() { echo hi; }", ["echo"], [])
        assert error is not None

    def test_reject_declaration_command(self) -> None:
        error = validate_command("declare -i VALUE='1 + 2'", ["echo"], [])
        assert error is not None
        assert "declaration_command" in error

    def test_reject_arithmetic_expansion(self) -> None:
        error = validate_command("echo $((1 + 2))", ["echo"], [])
        assert error is not None
        assert "arithmetic_expansion" in error

    def test_reject_heredoc(self) -> None:
        error = validate_command("cat <<EOF\n$(rm /)\nEOF", ["cat"], [])
        assert error is not None

    # -- still allow common safe features ---------------------------------

    def test_allow_simple_expansion(self) -> None:
        assert validate_command("echo $USER", ["echo"], []) is None

    def test_allow_brace_expansion(self) -> None:
        assert validate_command("echo {a,b,c}", ["echo"], []) is None

    @pytest.mark.parametrize(
        "command",
        [
            "echo hi > /tmp/out",
            "echo hi >> /tmp/out",
            "echo hi 2> /tmp/err",
            "echo hi < /tmp/in",
            "echo hi >2",
            "echo hi >&/tmp/out",
        ],
    )
    def test_reject_file_redirect(self, command: str) -> None:
        assert validate_command(command, ["echo"], []) == (
            "File redirects are not allowed; only file-descriptor duplication "
            "and closure are permitted."
        )

    @pytest.mark.parametrize(
        "command",
        [
            "echo hi 2>&1",
            "echo hi >&2",
            "echo hi <&0",
            "echo hi 2>&-",
            "echo hi 3>&1-",
        ],
    )
    def test_allow_fd_only_redirect(self, command: str) -> None:
        assert validate_command(command, ["echo"], []) is None

    # -- line continuations and parameter-expansion operators --------------

    @pytest.mark.parametrize(
        "command",
        [
            'echo "ok $\\\n(touch /tmp/x)"',
            'echo $"$\\\n(touch /tmp/x)"',
            'x=$"$\\\n(touch /tmp/x)" echo hi',
        ],
    )
    def test_reject_line_continuation_in_double_quoted_string(
        self, command: str
    ) -> None:
        # Bash removes the backslash-newline before parsing, which hides the
        # command substitution from tree-sitter-bash. $\"...\" is a
        # double-quoted string too (tree-sitter parses it as $ + string, or as
        # translated_string containing a string).
        assert validate_command(
            command, ["echo"], []
        ) == "Line continuation inside a double-quoted string is not allowed."

    def test_allow_line_continuation_outside_double_quotes(self) -> None:
        assert validate_command("echo hi \\\n&& echo bye", ["echo"], []) is None

    def test_allow_backslash_newline_in_single_quoted_string(self) -> None:
        # In single quotes the backslash is literal in bash; nothing is hidden.
        assert validate_command("echo 'a\\\nb'", ["echo"], []) is None

    @pytest.mark.parametrize(
        "command",
        [
            'echo "${_@P}"',
            "echo ${_@P}",
            'echo "${x@A}"',
        ],
    )
    def test_reject_expansion_operator(self, command: str) -> None:
        error = validate_command(command, ["echo"], [])
        assert error is not None
        assert "@" in error


class TestBashTool:
    """Integration tests for BashTool.call."""

    @pytest.fixture
    def tool(self) -> BashTool:
        return BashTool()

    def test_execute_whitelisted_command(self, tool: BashTool) -> None:
        result = tool.call(
            command="echo hello",
            timeout=10,
            allowed_commands=["echo"],
            allowed_script_dirs=[],
        )
        assert result == "hello"

    def test_execute_piped_whitelisted_commands(self, tool: BashTool) -> None:
        result = tool.call(
            command='echo "(2 ^ 3)" | bc',
            timeout=10,
            allowed_commands=["echo", "bc"],
            allowed_script_dirs=[],
        )
        assert result == "8"

    def test_reject_non_whitelisted_command(self, tool: BashTool) -> None:
        result = tool.call(
            command="rm -rf /",
            timeout=10,
            allowed_commands=["echo"],
            allowed_script_dirs=[],
        )
        assert "Command rejected" in result

    def test_reject_piped_non_whitelisted(self, tool: BashTool) -> None:
        result = tool.call(
            command="echo hello | cat",
            timeout=10,
            allowed_commands=["echo"],
            allowed_script_dirs=[],
        )
        assert "Command rejected" in result

    def test_reject_command_substitution(self, tool: BashTool) -> None:
        """$(...) must be rejected even when outer command is allowed."""
        result = tool.call(
            command="echo $(touch /tmp/injected)",
            timeout=10,
            allowed_commands=["echo"],
            allowed_script_dirs=[],
        )
        assert "Command rejected" in result

    def test_reject_line_continuation_hiding_substitution(
        self, tool: BashTool, tmp_path: Path
    ) -> None:
        """A backslash-newline inside double quotes must not hide $(...)."""
        marker = tmp_path / "continuation-marker"
        result = tool.call(
            command=f'echo "ok $\\\n(touch {marker})"',
            timeout=10,
            allowed_commands=["echo"],
            allowed_script_dirs=[],
        )
        assert "Command rejected" in result
        assert not marker.exists()

    def test_reject_substitution_re_evaluated_by_integer_declaration(
        self, tool: BashTool, tmp_path: Path
    ) -> None:
        marker = tmp_path / "integer-declaration-marker"
        result = tool.call(
            command=f"declare -i VALUE='$(touch {marker})'",
            timeout=10,
            allowed_commands=[],
            allowed_script_dirs=[],
        )
        assert "Command rejected" in result
        assert not marker.exists()

    def test_reject_substitution_re_evaluated_by_arithmetic_expansion(
        self, tool: BashTool, tmp_path: Path
    ) -> None:
        marker = tmp_path / "arithmetic-expansion-marker"
        result = tool.call(
            command=f"VALUE='$(touch {marker})'; echo $((VALUE))",
            timeout=10,
            allowed_commands=["echo"],
            allowed_script_dirs=[],
        )
        assert "Command rejected" in result
        assert not marker.exists()

    def test_no_allowed_commands_rejects_everything(self, tool: BashTool) -> None:
        result = tool.call(command="echo hello", timeout=10)
        assert "Command rejected" in result

    # -- cwd parameter -----------------------------------------------------

    @pytest.mark.parametrize(
        "command",
        ["pwd", "echo ok | pwd", "echo ok && pwd", "run.sh", ".run.sh"],
    )
    @pytest.mark.parametrize("existing_file", [False, True])
    def test_cwd_does_not_allow_bare_command(
        self, tool: BashTool, tmp_path: Path, command: str, existing_file: bool
    ) -> None:
        """A directory grant never authorizes a PATH-based command lookup."""
        if existing_file:
            for name in ("pwd", "run.sh", ".run.sh"):
                (tmp_path / name).touch()
        result = tool.call(
            command=command,
            cwd=str(tmp_path),
            allowed_commands=["echo"],
            allowed_script_dirs=[str(tmp_path)],
        )
        assert result.startswith("Command rejected:")
        assert "is not allowed" in result

    @pytest.mark.parametrize(
        "command",
        [
            "${FLINK_BASH_TEST_UNSET:+/}pwd",
            "${FLINK_BASH_TEST_UNSET:-/bin/pwd}",
            "./$SCRIPT",
            "./*.sh",
            "./run?.sh",
            "./[r]un.sh",
            "./{run,other}.sh",
            "~/run.sh",
            "'./run.sh'",
            '\"./run.sh\"',
            './r"un".sh',
            r"./run\ script.sh",
        ],
    )
    def test_reject_nonliteral_executable(
        self, tool: BashTool, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, command: str
    ) -> None:
        """Shell syntax in an executable cannot obtain directory authorization."""
        monkeypatch.delenv("FLINK_BASH_TEST_UNSET", raising=False)
        result = tool.call(
            command=command,
            cwd=str(tmp_path),
            allowed_commands=[],
            allowed_script_dirs=[str(tmp_path)],
        )
        assert result.startswith("Command rejected:")

    @pytest.mark.parametrize("path_kind", ["relative", "nested", "absolute"])
    def test_cwd_allows_explicit_script_path(
        self, tool: BashTool, tmp_path: Path, path_kind: str
    ) -> None:
        """Explicit paths can use the directory grant without a command grant."""
        script = tmp_path / "scripts" / "run_task-2.sh"
        script.parent.mkdir()
        script.write_text('#!/bin/sh\necho "script-ok:$1"\n')
        script.chmod(0o755)
        command = {
            "relative": "./scripts/run_task-2.sh",
            "nested": "scripts/run_task-2.sh",
            "absolute": str(script),
        }[path_kind]
        assert tool.call(
            command=command + ' "${FLINK_BASH_TEST_UNSET:-argument-ok}"',
            cwd=str(tmp_path),
            allowed_commands=[],
            allowed_script_dirs=[str(tmp_path)],
        ) == "script-ok:argument-ok"

    def test_cwd_enables_relative_script_path(
        self, tool: BashTool, script_dir: Path
    ) -> None:
        """With cwd set to an allowed dir, a relative script path resolves under it."""
        result = tool.call(
            command="python3 scripts/hello.py",
            timeout=10,
            cwd=str(script_dir),
            allowed_commands=["python3"],
            allowed_script_dirs=[str(script_dir)],
        )
        assert "Command rejected" not in result
        assert "ok" in result

    def test_cwd_rejects_script_outside_allowed_dir(
        self, tool: BashTool, tmp_path: Path
    ) -> None:
        """Neither parent traversal nor a symlink grants access outside the root."""
        allowed = tmp_path / "allowed"
        allowed.mkdir()
        outside = tmp_path / "outside.sh"
        outside.write_text("#!/bin/sh\necho outside\n")
        outside.chmod(0o755)
        (allowed / "link.sh").symlink_to(outside)
        for command in ("../outside.sh", "./link.sh", str(outside)):
            result = tool.call(
                command=command,
                cwd=str(allowed),
                allowed_commands=[],
                allowed_script_dirs=[str(allowed)],
            )
            assert result.startswith("Command rejected:")

    def test_cwd_outside_allowed_dirs_rejected(
        self, tool: BashTool, script_dir: Path
    ) -> None:
        result = tool.call(
            command="echo hello",
            timeout=10,
            cwd="/tmp",
            allowed_commands=["echo"],
            allowed_script_dirs=[str(script_dir)],
        )
        assert "Command rejected" in result
        assert "cwd" in result

    def test_relative_path_without_cwd_rejected(
        self, tool: BashTool, script_dir: Path
    ) -> None:
        """Bare relative script path (no cwd) is rejected."""
        result = tool.call(
            command="python3 scripts/hello.py",
            timeout=10,
            allowed_commands=[],
            allowed_script_dirs=[str(script_dir)],
        )
        assert "Command rejected" in result
