#!/usr/bin/env bash
# Measure the phone-to-phone link with and without the Wi-Fi low-latency lock.
#   probe/run.sh <echo-serial> <ping-serial> [echo-ip]      (serials: adb devices)
# Both phones: screen unlocked, Bluetooth, Wi-Fi and Location on, same Wi-Fi/hotspot for the udp runs.
# CONN=balanced to try Nearby's faster radios, SECS=60 for longer runs, LINKS="nearby" to skip udp.
# Range runs: WALK=60 LINKS=udp LOCK=false probe/run.sh <echo> <ping> starts one run that begins after 60 s;
# unplug, walk, then plug the ping phone back in: probe/run.sh collect <ping-serial>
# Live push-to-talk on both phones (hold the button to talk): probe/run.sh talk <serial-a> <serial-b> [udp|nearby]
# Force-stop Nerv SOS first for a quiet radio (that also stops its relay until you open it again).
set -euo pipefail
if [ "${1:-}" = collect ]; then
    adb -s "${2:?ping serial}" get-state >/dev/null || exit 1 # logcat would wait forever for a missing phone
    adb -s "$2" logcat -d -s PROBE:I | grep -oE '(RESULT|FAILED|DISCONNECTED|DONE|nearby bandwidth).*' ||
        echo "No result yet (the run may still be going; it also shows on the phone's screen)."
    exit
fi
if [ "${1:-}" = talk ]; then
    A=${2:?serial of phone A} B=${3:?serial of phone B} KIND=${4:-udp}
    cd "$(dirname "$0")/.."
    ./gradlew -q :probe:assembleDebug
    ip_of() { adb -s "$1" shell ip -4 -o addr show wlan0 2>/dev/null | awk '{split($4,a,"/"); print a[1]}' || true; }
    IP_A=$(ip_of "$A") IP_B=$(ip_of "$B")
    if [ "$KIND" = udp ] && { [ -z "$IP_A" ] || [ -z "$IP_B" ]; }; then
        echo "Both phones need a wlan0 address. Join them to one Wi-Fi, or use: talk $A $B nearby"; exit 1
    fi
    for s in "$A" "$B"; do
        adb -s "$s" install -r -g probe/build/outputs/apk/debug/probe-debug.apk >/dev/null
        adb -s "$s" shell am force-stop com.nervtech.probe
        adb -s "$s" shell input keyevent KEYCODE_WAKEUP
    done
    start_talk() { adb -s "$1" shell am start -n com.nervtech.probe/.ProbeActivity --es role talk --es link "$KIND" --es peer "${2:-none}" --ez host "$3" --ez lock ${LOCK:-false} >/dev/null; }
    start_talk "$A" "$IP_B" true
    start_talk "$B" "$IP_A" false
    echo "Hold the button on either phone. Counters show on screen and: adb -s <serial> logcat -s PROBE:I"
    exit
fi
[ $# -ge 2 ] || { sed -n '2,9p' "$0"; exit 1; }
ECHO=$1 PING=$2 IP=${3:-} BCAST=
SECS=${SECS:-30} CONN=${CONN:-nondisruptive} LINKS=${LINKS:-"udp udp-broadcast nearby"}
WALK=${WALK:-0} LOCKS=${LOCK:-"false true"}
cd "$(dirname "$0")/.."
APP=com.nervtech.probe

./gradlew -q :probe:assembleDebug
for s in "$ECHO" "$PING"; do adb -s "$s" install -r -g probe/build/outputs/apk/debug/probe-debug.apk >/dev/null; done

if [[ $LINKS == *udp* ]]; then
    read -r addr bcast <<<"$(adb -s "$ECHO" shell ip -4 -o addr show wlan0 2>/dev/null |
        awk '{split($4,a,"/"); for(i=1;i<NF;i++) if($i=="brd") b=$(i+1); print a[1], b}')" || true
    IP=${IP:-${addr:-}} BCAST=${bcast:-255.255.255.255}
    [ -n "$IP" ] || { echo "No wlan0 address on the echo phone. Pass its IP as the third argument, or LINKS=nearby."; exit 1; }
fi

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

for link in $LINKS; do
    for lock in $LOCKS; do
        [[ $link == nearby && $lock == true ]] && continue # the lock is a Wi-Fi setting
        kind=${link%-broadcast} peer=$IP
        [[ $link == *broadcast ]] && peer=$BCAST
        echo "== $link lock=$lock conn=$CONN" | tee -a "$OUT"
        adb -s "$PING" logcat -c
        start "$ECHO" --es role echo --es link "$kind" --ez lock $lock --es conn "$CONN"
        sleep 3
        start "$PING" --es role ping --es link "$kind" --ez lock $lock --es conn "$CONN" --es peer "${peer:-none}" --ei secs "$SECS" --ei delay "$WALK"
        if [ "$WALK" -gt 0 ]; then
            echo "Unplug both phones and walk. Measuring starts in $WALK s. Then: probe/run.sh collect $PING"
            exit
        fi
        sleep 15
        for s in "$ECHO" "$PING"; do # is low-latency mode really active, not just requested?
            echo "dumpsys wifi $s:"; adb -s "$s" shell dumpsys wifi | grep -iE 'low.?latency' | tail -n 12 || echo "(nothing about low latency: active state unknown)"
        done >>"$OUT"
        for _ in $(seq $((SECS * 2 + 60))); do
            timeout 10 adb -s "$PING" logcat -d -s PROBE:I | grep -E 'DONE|FAILED|DISCONNECTED' >/dev/null && break
            sleep 1
        done
        timeout 10 adb -s "$PING" logcat -d -s PROBE:I | grep -oE '(RESULT|FAILED|DISCONNECTED|nearby bandwidth).*' | tee -a "$OUT" || echo "no result (timed out)" | tee -a "$OUT"
    done
done
for s in "$ECHO" "$PING"; do adb -s "$s" shell am force-stop $APP; done
echo "Saved $OUT"
