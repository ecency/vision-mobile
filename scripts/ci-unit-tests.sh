#!/usr/bin/env bash
# Runs the Gradle tasks given and, when the Android test process itself died, runs them once more.
#
#   scripts/ci-unit-tests.sh :shared:testAndroidHostTest :androidApp:testDebugUnitTest
#
# Robolectric's native library can end the test JVM (exit 134, #3769): no test failed then, and nothing about the change
# is known. What the dead process left is kept in androidApp/build/test-crash/died/ (CI uploads that folder): its output
# and the results up to that moment, which name the test it was in. A failed test, a build error or a second death ends
# the run red as before.
set -uo pipefail

gradlew="${GRADLEW:-./gradlew}"
results="androidApp/build/test-results"
kept="androidApp/build/test-crash/died"
log="$(mktemp)"
trap 'rm -f "$log"' EXIT

"$gradlew" --no-daemon "$@" 2>&1 | tee "$log"
code="${PIPESTATUS[0]}"
if [[ "$code" == 0 ]] || ! grep -q "finished with non-zero exit value 134" "$log"; then exit "$code"; fi

mkdir -p "$kept"
cp "$log" "$kept/gradle.log"
if [[ -d "$results" ]]; then cp -R "$results" "$kept/"; fi
echo "::warning::The Android test process died (exit 134, #3769). Its results are kept; the tests run once more."
"$gradlew" --no-daemon "$@"
