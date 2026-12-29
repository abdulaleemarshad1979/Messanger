#!/usr/bin/env bash
# Measure the direct radio link between two phones (Nearby Connections, as Nerv SOS uses).
# No internet and no shared Wi-Fi: the phones find each other by radio.
#   probe/run.sh <echo-serial> <ping-serial>      link test (serials: adb devices)
#   probe/run.sh talk <serial-a> <serial-b>       live push-to-talk, hold the button
#   probe/run.sh collect <ping-serial>            result of a range run
#   probe/run.sh caps <serial>                    what the phone's radios say they can do
#   probe/run.sh ble <send-serial> <receive-serial>   Bluetooth 1M against Coded (long range); PHY=1m|coded|both
# Both phones: screen unlocked, Bluetooth, Wi-Fi and Location switched on; neither joins a network.
# CONN=balanced lets Nearby use its faster radios, SECS=60 runs longer.
# Range: WALK=60 probe/run.sh <echo> <ping> measures 60 s after connecting: unplug, walk apart, then collect.
# Force-stop Nerv SOS first for a quiet radio (that also stops its relay until you open it again).
set -euo pipefail
if [ "${1:-}" = collect ]; then
    adb -s "${2:?ping serial}" get-state >/dev/null || exit 1 # logcat would wait forever for a missing phone
    adb -s "$2" logcat -d -s PROBE:I | grep -oE '(RESULT|FAILED|DISCONNECTED|DONE|CAPS|BLE|nearby bandwidth).*' ||
        echo "No result yet (the run may still be going; it also shows on the phone's screen)."
    exit
fi
if [ "${1:-}" = caps ] || [ "${1:-}" = ble ]; then
    mode=$1
    A=${2:?phone serial}
    [ "$mode" = caps ] || B=${3:?serial of the receiving phone}
    cd "$(dirname "$0")/.."
    ./gradlew -q :probe:assembleDebug
    for s in "$A" ${B:-}; do
        adb -s "$s" install -r -g probe/build/outputs/apk/debug/probe-debug.apk >/dev/null
        adb -s "$s" shell am force-stop com.nervtech.probe
        adb -s "$s" shell input keyevent KEYCODE_WAKEUP
        adb -s "$s" logcat -c
    done
    start() { local s=$1; shift; adb -s "$s" shell am start -n com.nervtech.probe/.ProbeActivity "$@" >/dev/null; }
    if [ "$mode" = caps ]; then
        start "$A" --es role caps
        sleep 3
        adb -s "$A" logcat -d -s PROBE:I | grep -oE '(CAPS|FAILED).*'
    else
        start "$B" --es role rx
        start "$A" --es role tx --es phy "${PHY:-both}"
        sleep 7
        echo "sender:";   adb -s "$A" logcat -d -s PROBE:I | grep -oE '(BLE|FAILED).*' || echo "  nothing logged"
        echo "receiver:"; adb -s "$B" logcat -d -s PROBE:I | grep -oE '(BLE|FAILED).*' || echo "  nothing logged"
        echo "Now unplug and walk. Afterwards: probe/run.sh collect $B"
    fi
    exit
fi
if [ "${1:-}" = talk ]; then
    A=${2:?serial of phone A} B=${3:?serial of phone B}
    cd "$(dirname "$0")/.."
    ./gradlew -q :probe:assembleDebug
    host=true
    for s in "$A" "$B"; do
        adb -s "$s" install -r -g probe/build/outputs/apk/debug/probe-debug.apk >/dev/null
        adb -s "$s" shell am force-stop com.nervtech.probe
        adb -s "$s" shell input keyevent KEYCODE_WAKEUP
        adb -s "$s" shell am start -n com.nervtech.probe/.ProbeActivity --es role talk --ez host $host \
            --es conn "${CONN:-nondisruptive}" >/dev/null
        host=false
    done
    echo "Wait for the same two codes on both screens, then hold the button. Logs: adb -s <serial> logcat -s PROBE:I"
    exit
fi
[ $# -ge 2 ] || { sed -n '2,12p' "$0"; exit 1; }
ECHO=$1 PING=$2
SECS=${SECS:-30} CONN=${CONN:-nondisruptive} WALK=${WALK:-0}
cd "$(dirname "$0")/.."
APP=com.nervtech.probe

./gradlew -q :probe:assembleDebug
for s in "$ECHO" "$PING"; do adb -s "$s" install -r -g probe/build/outputs/apk/debug/probe-debug.apk >/dev/null; done

mkdir -p probe/out
OUT=probe/out/$(date +%Y%m%d-%H%M%S).log
for s in "$ECHO" "$PING"; do
    echo "phone $s: $(adb -s "$s" shell getprop ro.product.model | tr -d '\r') Android $(adb -s "$s" shell getprop ro.build.version.release | tr -d '\r')"
done | tee "$OUT"

start() { # serial, extras...
    local s=$1; shift
    adb -s "$s" shell am force-stop $APP
    adb -s "$s" shell input keyevent KEYCODE_WAKEUP
    adb -s "$s" shell am start -n $APP/.ProbeActivity "$@" >/dev/null
}

echo "== nearby conn=$CONN" | tee -a "$OUT"
adb -s "$PING" logcat -c
start "$ECHO" --es role echo --es conn "$CONN"
sleep 3
start "$PING" --es role ping --es conn "$CONN" --ei secs "$SECS" --ei delay "$WALK"
if [ "$WALK" -gt 0 ]; then
    echo "Once the ping phone says 'measuring in', unplug both and walk apart. Then: probe/run.sh collect $PING"
    exit
fi
for _ in $(seq $((SECS * 2 + 90))); do
    timeout 10 adb -s "$PING" logcat -d -s PROBE:I | grep -E 'DONE|FAILED|DISCONNECTED' >/dev/null && break
    sleep 1
done
timeout 10 adb -s "$PING" logcat -d -s PROBE:I | grep -oE '(RESULT|FAILED|DISCONNECTED|nearby bandwidth).*' | tee -a "$OUT" || echo "no result (timed out)" | tee -a "$OUT"
for s in "$ECHO" "$PING"; do adb -s "$s" shell am force-stop $APP; done
echo "Saved $OUT"
