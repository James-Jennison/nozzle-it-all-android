#!/bin/bash
# Runs every on-phone test of the companion, and the stop-the-app scenario, on the Razr against a local U1 simulator.
#
# The tests run in a separate copy of the app (ID com.nozzleitall.app.companion.devtest, its own data), built with
#   ./gradlew -PcompanionIdSuffix=.companion.devtest "-PcompanionAppLabel=NIA tests" :companion:assembleDebug :companion:assembleDebugAndroidTest
# so the phone's real debug app (com.nozzleitall.app.companion.debug) and the job records it holds are never touched.
#
# Usage: devrun.sh <folder holding companion-debug.apk and companion-debug-androidTest.apk> [work folder]
# Needs adb and python3 here; the simulator is bridge/sim/u1sim.py of the NIA-wxWidget tree (U1SIM, overridable).
set -u
APKS=${1:?apk folder}; W=${2:-$(mktemp -d)}; mkdir -p "$W/simfiles"; cd "$W" || exit 9
D=${RAZR:-ZP22235MHM}; P=com.nozzleitall.app.companion.devtest; REAL=com.nozzleitall.app.companion.debug
U1SIM=${U1SIM:-/mnt/faststorage/NIA-wxWidget/bridge/sim/u1sim.py}
[ "$(adb -s $D shell getprop ro.product.model | tr -d '\r')" = "motorola razr 2026" ] || { echo "not the Razr"; exit 9; }
# The test APK must be for the separate copy: refuse anything aimed at the real debug app.
A=${AAPT2:-$(command -v aapt2 || ls -d ${ANDROID_HOME:-/opt/android-sdk}/build-tools/*/aapt2 $HOME/Android/Sdk/build-tools/*/aapt2 2>/dev/null | tail -1)}
T=$("$A" dump packagename "$APKS/companion-debug.apk" 2>/dev/null)
[ "$T" = "$P" ] || { echo "the APK is '$T', not the test copy $P; not installed"; exit 7; }
sha256sum "$APKS/companion-debug.apk" "$APKS/companion-debug-androidTest.apk" | cut -c1-64
# U1SIM_WEB_ROOT makes the simulator report its configuration (heater limits, macros) as a real printer does.
mkdir -p "$W/webroot"; U1SIM_WEB_ROOT="$W/webroot" python3 "$U1SIM" --port 7341 --files "$W/simfiles" --print-seconds 900 > sim.log 2>&1 &
SIM=$!; trap 'kill $SIM 2>/dev/null; adb -s $D reverse --remove tcp:7341 >/dev/null 2>&1' EXIT
sleep 2; adb -s $D reverse tcp:7341 tcp:7341 >/dev/null
adb -s $D install -r "$APKS/companion-debug.apk" 2>&1 | tail -1; adb -s $D install -r "$APKS/companion-debug-androidTest.apk" 2>&1 | tail -1
R="$P.test/androidx.test.runner.AndroidJUnitRunner"; C=com.nozzleitall.companion.SendServiceOnDeviceTest
st(){ curl -s -m 2 http://127.0.0.1:7341/sim/state | python3 -I -c 'import sys,json; d=json.load(sys.stdin); print("startRequests",d["startRequests"],"startsExecuted",d["startsExecuted"])'; }
real_records(){ adb -s $D shell "run-as $REAL sh -c 'ls files/jobs 2>/dev/null | wc -l'" 2>/dev/null | tr -d '\r'; }
echo "real debug app's records before: $(real_records)"
# The test copy's own job folder is emptied: records left there (pictures, an aborted run) would make the send tests stand aside.
adb -s $D shell "run-as $P sh -c 'rm -rf files/jobs files/send-service-test-owns-the-job-folder'"
echo "== all on-phone tests, no phase"; timeout 600 adb -s $D shell am instrument -w -r -e sim http://127.0.0.1:7341 $R > all.out 2>&1
awk '/STATUS: test=/{t=$2} /STATUS_CODE: /{if($2!=1)c[$2]++; if($2!=1 && $2!=0 && $2!=-4)print "NOT PASSED", t, $2} END{for(k in c)print "status", k, ":", c[k]}' all.out; grep -E '^OK|FAILURES|Tests run' all.out
echo "== kill 1"; (timeout 200 adb -s $D shell am instrument -w -r -e sim http://127.0.0.1:7341 -e phase kill1 -e class $C#killOneTheAppIsStoppedWhileAStartIsUnanswered $R > kill1.out 2>&1 &)
for i in $(seq 1 60); do n=$(curl -s -m 2 http://127.0.0.1:7341/sim/state | python3 -I -c 'import sys,json; print(json.load(sys.stdin)["startsExecuted"])' 2>/dev/null); [ "$n" = "1" ] && break; sleep 1; done; echo "start ran on the simulator after ${i}s"; sleep 2
adb -s $D shell dumpsys activity services $P | grep -oE 'isForeground=[a-z]+|types=0x[0-9a-f]+' | tr '\n' ' '; echo
adb -s $D shell am force-stop $P; echo force-stopped; sleep 3; st
adb -s $D shell "run-as $P sh -c 'cat files/jobs/*.json'" 2>&1 | python3 -I -c 'import sys,json; d=json.loads(sys.stdin.read()); print("record left:", d.get("state"))'
echo "== kill 2"; timeout 300 adb -s $D shell am instrument -w -r -e sim http://127.0.0.1:7341 -e phase kill2 -e class $C#killTwoAfterTheStopNothingIsSentAgainAndTheRecordIsSettled $R > kill2.out 2>&1; grep -E 'STATUS_CODE: (0|-[0-9])|^OK|FAILURES|stack=' kill2.out | head -6
st
echo "real debug app's records after: $(real_records)"
echo "work folder: $W"
