#!/usr/bin/env bash
# Plays P3 on a connected emulator with the screen off. Usage: screen-off-test.sh app.apk
# Spotify can't be installed on the emulator, so this covers the radio side only.
set -uo pipefail
APK=$1; PKG=io.github.kabellosan.radiodj
mkdir -p out
fail() { echo "FAIL: $1"; session | grep -E "state=|active=" | sed 's/^/STATE /'; adb shell ping -c1 -W2 live-icy.dr.dk 2>&1 | tail -2 | sed 's/^/PING /'
  adb logcat -d > out/logcat.txt; adb logcat -d -s P3DJ AndroidRuntime | tail -60; exit 1; }
shot() { adb exec-out screencap -p > "out/$1.png"; }
session() { adb shell dumpsys media_session | grep -A25 "$PKG" ; }
playing() { session | grep -qE "state=(PLAYING|3)"; }
wait_playing() { for _ in $(seq "$1"); do playing && return 0; sleep 1; done; return 1; }
said() { adb logcat -d -s P3DJ | grep -q "$1"; }
tap() {
  for _ in 1 2 3 4 5 6 7 8; do
    adb shell uiautomator dump /sdcard/ui.xml 2>&1 | grep -v "dumped to"
    xy=$(adb shell cat /sdcard/ui.xml | tr '>' '\n' | grep "text=\"$1" | head -1 | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | tr '][,' '   ' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
    [ -n "$xy" ] && { adb shell input tap $xy; return 0; }
    sleep 2
  done
  adb shell uiautomator events > out/events.txt & sleep 6; kill $!; head -c 6000 out/events.txt
  shot "no-$2"; adb shell cat /sdcard/ui.xml | grep -oE '(text|package)="[^"]+"' | sort -u | head -30
  adb shell dumpsys window | grep mCurrentFocus; fail "no '$1' button on the screen"
}

for _ in $(seq 40); do adb shell ping -c1 -W1 live-icy.dr.dk >/dev/null 2>&1 && break; sleep 2; done
adb install -r "$APK" || fail "install"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
# Start Forfra half an hour back, whatever the time is.
START=$(TZ=Europe/Copenhagen date -d '-30 minutes' +%H:%M)
[ "$(TZ=Europe/Copenhagen date -d '-30 minutes' +%F)" = "$(TZ=Europe/Copenhagen date +%F)" ] || START=00:00
adb shell "run-as $PKG sh -c 'mkdir -p shared_prefs && cat > shared_prefs/p3dj.xml'" <<X
<?xml version="1.0" encoding="utf-8"?><map><string name="ffStartAt">$START</string></map>
X
# On a slow start the emulator's own home screen hangs, and Android's box about it then covers the app.
adb shell settings put global hide_error_dialogs 1
adb logcat -c
adb shell am start -W -n $PKG/io.github.kabellosan.p3dj.MainActivity || fail "launch"
sleep 5; shot 1-start

echo "== Live P3, screen off for 2 minutes"
tap "Play P3" play
wait_playing 30 || fail "P3 didn't start"
sleep 3; shot 2-live
adb shell input keyevent KEYCODE_SLEEP
adb shell dumpsys deviceidle force-idle >/dev/null
sleep 120
playing || fail "P3 stopped with the screen off"
said "Ear: talking" || fail "the app isn't listening for the hosts"
adb logcat -d -s P3DJ | grep "Ear:" | tail -3
adb shell dumpsys activity services $PKG | grep -q "isForeground=true" || fail "not a foreground service any more"

echo "== No signal for 60 s, screen off"
adb shell svc wifi disable; adb shell svc data disable; sleep 60
adb shell svc wifi enable; adb shell svc data enable
# The player buffers at most 50 s, so after these 80 s without a signal, P3 playing means that it is getting sound again.
sleep 20
# Now and then the emulator's own wifi doesn't rejoin. That says nothing about the app, so switch it off and on again.
# Ping alone isn't enough: it can keep failing here while the app is online and playing.
online() { for _ in $(seq 30); do playing && return 0; adb shell ping -c1 -W1 live-icy.dr.dk >/dev/null 2>&1 && return 0; sleep 1; done; return 1; }
rejoin() { online && return 0; echo "The emulator is still offline, trying: $1"; adb shell "$1"; online; }
online || rejoin "cmd wifi start-scan; cmd wifi connect-network AndroidWifi open" ||
  rejoin "svc wifi disable; sleep 3; svc wifi enable" ||
  rejoin "dumpsys deviceidle unforce; cmd wifi start-scan" ||
  { adb shell cmd wifi status; adb shell dumpsys connectivity | grep -E "NetworkAgentInfo|Active default" | head -5 | cut -c1-300; fail "the emulator itself didn't get back online"; }
sleep 15; wait_playing 45 || fail "P3 didn't come back after losing the signal"
echo "== Car buttons, screen off"
adb shell cmd media_session dispatch previous; sleep 2
said "Connect Spotify first" || fail "the back button didn't reach Radio DJ"
adb logcat -c
adb shell cmd media_session dispatch next; sleep 2
said "Connect Spotify first" || fail "the next button didn't reach Radio DJ"
adb shell cmd media_session dispatch pause; sleep 3
playing && fail "pause didn't pause"
sleep 6
adb shell cmd media_session dispatch play
wait_playing 30 || fail "play didn't bring P3 back"

echo "== Forfra from $START, screen off for 1 minute"
adb shell dumpsys deviceidle unforce >/dev/null
adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 2
tap "Forfra" forfra; sleep 2; shot 3-forfra
playing || fail "looking at the Forfra tab stopped P3"
tap "Still on: P3 live" still-on; sleep 1
playing || fail "going back to the Live tab stopped P3"
tap "Forfra" forfra; sleep 1
tap "Play from" ffplay
wait_playing 40 || fail "Forfra didn't start"
sleep 3; shot 4-forfra-on
adb shell input keyevent KEYCODE_SLEEP; sleep 60
playing || fail "Forfra stopped with the screen off"
adb logcat -d -s AndroidRuntime | grep -q FATAL && fail "crashed"
adb logcat -d > out/logcat.txt; adb logcat -d -s P3DJ | tail -40
grep -q "ANR in $PKG" out/logcat.txt && fail "Radio DJ stopped responding"
echo "ALL PASSED"
