#!/usr/bin/env bats

setup() {
    load '../helpers/shim'
    shim_setup
    export TMPDIR="$BATS_TEST_TMPDIR"
    script="$BATS_TEST_DIRNAME/../../start_ollama_server.sh"
    shim_bin sed # The macOS test runner has no /proc/cpuinfo.
    shim_bin sudo
    shim_bin ollama
    shim_bin systemctl
    # Leave the installer's temporary file empty. Only probe the local API.
    shim_bin_script curl '
        case "$*" in
            *install.sh*) exit 0 ;;
            */api/tags) exit "${PROBE_STATUS:-0}" ;;
            *) exit 1 ;;
        esac'
}

@test "without systemd, start ollama serve and check readiness" {
    shim_bin systemctl 1
    run "${FLINK_AGENTS_SUT_BASH:-bash}" "$script"
    [ "$status" -eq 0 ]
    # The server is started in the background.
    for i in {1..50}; do
        [ -s "$SHIM_CALLS/ollama.log" ] && break
        sleep 0.05
    done
    [ "$(shim_calls ollama)" = serve ]
    [[ "$(shim_calls curl)" == *"/api/tags" ]]
}

@test "a successful service restart still fails setup if the API is unavailable" {
    run env PROBE_STATUS=7 "${FLINK_AGENTS_SUT_BASH:-bash}" "$script"
    [ "$status" -ne 0 ]
    [[ "$(shim_calls sudo)" == *"systemctl"*"restart"*"ollama"*"journalctl"* ]]
    [[ "$output" == *"Ollama failed to become ready"* ]]
}
