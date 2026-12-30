#!/usr/bin/env bash
# Checks ci-unit-tests.sh against a stand-in for Gradle: no build, a second.
set -uo pipefail

script="$(cd "$(dirname "$0")" && pwd)/ci-unit-tests.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
died="> Process 'Gradle Test Executor 5' finished with non-zero exit value 134 (this value may indicate ...)"
failures=0

# scenario <name> <expected exit> <expected runs> <kept yes|no> <"exit|output" of each run>...
scenario() {
  local name="$1" exit_wanted="$2" runs_wanted="$3" kept_wanted="$4"; shift 4
  local dir="$work/$name"; mkdir -p "$dir/androidApp/build/test-results/binary"
  echo "the test it was in" > "$dir/androidApp/build/test-results/binary/results.bin"
  mkdir -p "$dir/androidApp/build/test-crash"; echo "its last exceptions" > "$dir/androidApp/build/test-crash/exceptions-5.log"
  printf '%s\n' "$@" > "$dir/plan"
  cat > "$dir/gradlew" <<'FAKE'
#!/usr/bin/env bash
echo "$*" >> calls
line="$(sed -n "$(wc -l < calls | tr -d ' ')p" plan)"
printf '%b\n' "${line#*|}"
exit "${line%%|*}"
FAKE
  chmod +x "$dir/gradlew"
  (cd "$dir" && "$script" :a:test :b:test > out 2>&1); local exit_got=$?
  local runs_got kept_got=no
  runs_got="$(grep -c -- '^--no-daemon :a:test :b:test$' "$dir/calls")"
  if [[ -f "$dir/androidApp/build/test-crash/died/test-results/binary/results.bin" &&
        -s "$dir/androidApp/build/test-crash/died/gradle.log" &&
        -s "$dir/androidApp/build/test-crash/died/exceptions-5.log" ]]; then kept_got=yes; fi
  if [[ "$exit_got $runs_got $kept_got" == "$exit_wanted $runs_wanted $kept_wanted" ]]; then echo "ok   $name"; else
    echo "FAIL $name: exit, runs, kept = $exit_got $runs_got $kept_got, wanted $exit_wanted $runs_wanted $kept_wanted"
    failures=$((failures + 1))
  fi
}

scenario green 0 1 no "0|BUILD SUCCESSFUL"
scenario a-failed-test-is-red-at-once 1 1 no "1|There were failing tests" "0|BUILD SUCCESSFUL"
scenario a-dead-process-gets-one-more-run 0 2 yes "1|$died" "0|BUILD SUCCESSFUL"
scenario a-failed-test-in-the-second-run-is-red 1 2 yes "1|$died" "1|There were failing tests"
scenario a-failed-test-before-the-death-is-red 1 1 yes "1|FeedTest > aTest FAILED\n    java.lang.AssertionError\n$died" "0|BUILD SUCCESSFUL"
scenario a-dead-run-is-no-failed-test 0 2 yes "1|Gradle Test Run :a:test FAILED\n$died\n> Task :a:test FAILED" "0|BUILD SUCCESSFUL"
scenario a-second-death-is-red 1 2 yes "1|$died" "1|$died" "0|BUILD SUCCESSFUL"

[[ "$failures" == 0 ]] && echo "all passed"
exit "$failures"
