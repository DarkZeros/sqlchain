#!/usr/bin/env bash
# End-to-end tests (docs/ANDROID.md §2): a throwaway network of three nodes with a faucet and a
# miner (tests/live_network.py), the core library's live tests against it, then the app's tests
# on one device or emulator, which reaches the nodes through `adb reverse`. The app's tests run
# twice: on the debug build, and on a minified one, built as staging and release are (R8).
#
#     android/e2e.sh                  everything
#     android/e2e.sh --app-only       the network and the app's tests
#     android/e2e.sh --node URL       only the app's tests, against a node with a faucet and a miner
#
# The app's tests run in their own app, org.sqlchain.messenger.e2e, installed for the run and
# removed after it: a messenger installed on the device is not touched. With several devices
# connected, choose one with ANDROID_SERIAL.
#
# Needs: the Android SDK and JDK of the build (§2), the PostgreSQL build the Python tests use
# (SQLCHAIN_PG_BIN), and a Python with the project's requirements ($PYTHON, default python3).
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(dirname "$here")
python=${PYTHON:-python3}
adb_bin=${ADB:-$(command -v adb || echo "${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb")}

app_only=
node=
while [ $# -gt 0 ]; do
    case $1 in
        --app-only) app_only=1 ;;
        --node) node=${2:?--node needs a URL}; shift ;;
        *) echo "usage: $0 [--app-only] [--node URL]" >&2; exit 2 ;;
    esac
    shift
done

serial=${ANDROID_SERIAL:-}
if [ -z "$serial" ]; then
    devices=$("$adb_bin" devices | awk 'NR > 1 && $2 == "device" { print $1 }')
    if [ "$(printf '%s' "$devices" | grep -c .)" != 1 ]; then
        echo "e2e.sh: connect one device or start one emulator, or choose one with ANDROID_SERIAL:" >&2
        "$adb_bin" devices -l >&2
        exit 1
    fi
    serial=$devices
fi
adb() { "$adb_bin" -s "$serial" "$@"; }
adb get-state >/dev/null

app=org.sqlchain.messenger.e2e
work=$(mktemp -d)
ports=()
net=
cleanup() {
    adb uninstall "$app.test" >/dev/null 2>&1 || true
    adb uninstall "$app" >/dev/null 2>&1 || true
    for p in "${ports[@]}"; do adb reverse --remove "tcp:$p" >/dev/null 2>&1 || true; done
    if [ -n "$net" ]; then kill "$net" 2>/dev/null || true; wait "$net" 2>/dev/null || true; fi
    rm -rf "$work"
}
trap cleanup EXIT

if [ -z "$node" ]; then
    "$python" "$root/tests/live_network.py" --ready-file "$work/ready" >"$work/network.log" 2>&1 &
    net=$!
    for _ in $(seq 180); do
        [ -s "$work/ready" ] && break
        if ! kill -0 "$net" 2>/dev/null; then
            echo "e2e.sh: the network did not start:" >&2
            cat "$work/network.log" >&2
            exit 1
        fi
        sleep 1
    done
    [ -s "$work/ready" ] || { echo "e2e.sh: the network took too long to start" >&2; exit 1; }
    read -r -a ports <"$work/ready"
    # The device's 127.0.0.1:port is this machine's, for every node: the app finds them all.
    for p in "${ports[@]}"; do adb reverse "tcp:$p" "tcp:$p" >/dev/null; done
    node="http://127.0.0.1:${ports[0]}"
    echo "network: ${ports[*]} (faucet on $node)"
    if [ -z "$app_only" ]; then
        (cd "$here" && SQLCHAIN_API="$node" ./gradlew :core:cleanTest :core:test)
    fi
fi

# The app's tests, on a build: $1 is the Gradle option that makes it, $2 what it is.
app_tests() {
    (cd "$here" && ./gradlew $1 :app:assembleE2e :app:assembleE2eAndroidTest)
    adb install -r -t "$here/app/build/outputs/apk/e2e/app-e2e.apk" >/dev/null
    adb install -r -t "$here/app/build/outputs/apk/androidTest/e2e/app-e2e-androidTest.apk" >/dev/null
    echo "app tests on $serial against $node: $2"
    out=$(adb shell am instrument -w -e node "$node" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r')
    printf '%s\n' "$out"
    grep -q '^OK (' <<<"$out"
}
app_tests "" "debug build"
# Then as staging and release are built: R8 (shrunk, optimized, renamed) and not debuggable.
app_tests "-Psqlchain.e2e.minified=true" "minified build"
