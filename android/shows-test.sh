#!/usr/bin/env bash
# Tries the Shows tab on a connected emulator. Usage: shows-test.sh app.apk app-androidTest.apk
# First with DR's real feeds, then with a made-up podcast, because DR's sound only plays in Denmark.
set -uo pipefail
cd "$(dirname "$0")/.."
APK=$1; TESTS=$2; PKG=io.github.kabellosan.radiodj
mkdir -p out
shot() { adb exec-out screencap -p > "out/$1.png"; }
log() { adb logcat -d -s P3DJ AndroidRuntime TestRunner; }
fail() { echo "FAIL: $1"; shot failed; adb logcat -d > out/logcat.txt; log | tail -60
  echo "-- who had the sound"; grep -E "MediaFocusControl|AudioFocus|HardeningEnforcer|ForegroundService.*$PKG" out/logcat.txt | tail -40; exit 1; }
# Claude can read the job's log but not its files, so the pictures go in the log too.
pictures() { for f in out/*.png; do echo "::group::picture $f"; base64 -w0 "$f"; echo; echo "::endgroup::"; done; }
trap pictures EXIT
said() { log | grep -q "$1"; }
wait_said() { for _ in $(seq "$2"); do said "$1" && return 0; sleep 1; done; return 1; }
playing() { adb shell dumpsys media_session | grep -A25 "$PKG" | grep -qE "state=(PLAYING|3)"; }
find_text() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml | tr '>' '\n' | grep "text=\"$1" | head -1; }
tap() {
  for i in $(seq 25); do
    xy=$(find_text "$1" | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | tr '][,' '   ' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
    [ -n "$xy" ] && { adb shell input tap $xy; return 0; }
    [ "$i" -gt 2 ] && adb shell input swipe 160 520 160 220 400
    sleep 1
  done
  fail "no '$1' on the screen"
}
start() { adb shell am force-stop $PKG; adb logcat -c; adb shell am start -W -n $PKG/io.github.kabellosan.p3dj.MainActivity >/dev/null || fail "launch"; }
prefs() { adb shell "run-as $PKG sh -c 'mkdir -p shared_prefs && cat > shared_prefs/p3dj.xml'" <<< "<?xml version='1.0' encoding='utf-8'?><map>$1</map>"; }

for _ in $(seq 40); do adb shell ping -c1 -W1 api.dr.dk >/dev/null 2>&1 && break; sleep 2; done
adb install -r "$APK" && adb install -r "$TESTS" || fail "install"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS

# On a slow start the emulator's own home screen hangs, and Android's box about it then covers the app.
adb shell settings put global hide_error_dialogs 1
echo "== DR's real feeds"
prefs ''
adb logcat -c; adb shell am start -W -n $PKG/io.github.kabellosan.p3dj.MainActivity >/dev/null || fail "launch"; sleep 3
tap "Shows"; sleep 2; shot 0-yay-or-nay
[ -n "$(find_text 'Yay or nay')" ] || fail "no yay-or-nay start"
tap "Yay\""; tap "Done"
for i in $(seq 30); do [ -n "$(find_text 'Suggestions for you')" ] && break; [ "$i" = 10 ] && adb shell input swipe 160 520 160 320 400; sleep 1; done
[ -n "$(find_text 'Suggestions for you')" ] || fail "no suggestions"
shot 1-suggestions
tap "Your taste profile"; sleep 2; shot 1b-taste
adb shell input keyevent BACK; sleep 1
tap "Browse all shows"; sleep 2; shot 2-browse
tap "Dårlig stemning"; sleep 2; shot 3-show
[ -n "$(find_text '← All shows')" ] || fail "didn't open the show"
adb shell input keyevent BACK; sleep 1; adb shell input keyevent BACK; sleep 1
tap "Type instead"; sleep 2
adb shell input text "fun%ssatire"; sleep 1; shot 4-ask; tap "FIND"
wait_said "You said: fun satire" 30 || fail "asking did nothing"
wait_said "Dårlig stemning: " 40 || fail "satire didn't start"
for _ in $(seq 30); do playing && break; said "only be played in Denmark" && break; sleep 1; done
sleep 8        # a refusal can take a few tries to show up
if playing; then echo "DR's sound plays from here"; elif said "only be played in Denmark"; then echo "DR's sound is refused outside Denmark, and the app says so"; else fail "neither played nor explained"; fi
sleep 1; shot 5-answer

echo "== Made-up podcast, screen off"
python3 android/test-podcasts.py & SERVER=$!; trap 'kill $SERVER; pictures' EXIT
prefs '<string name="tab">shows</string><string name="showsBase">http://10.0.2.2:8000/</string>'
adb shell "run-as $PKG sh -c 'rm -f cache/feed*'"
start; sleep 6
tap "[^\"]*: Episode"
for _ in $(seq 30); do playing && break; sleep 1; done; playing || fail "the episode didn't start"
sleep 2; shot 6-playing
tap "More like this"; wait_said "OK, more like" 5 || fail "'More like this' did nothing"
sleep 1; shot 6b-more; [ -n "$(find_text '✓ More like this')" ] || fail "'More like this' doesn't show that it's on"
tap "✓ More like this"; wait_said "Undone\." 5 || fail "'More like this' can't be undone"
adb shell input keyevent KEYCODE_SLEEP; adb shell dumpsys deviceidle force-idle >/dev/null; sleep 45
playing || fail "stopped with the screen off"
adb shell cmd media_session dispatch next
wait_said "You wanted something else" 5 || fail "next didn't reach the show"
sleep 5; playing || fail "nothing after next"
adb shell dumpsys deviceidle unforce >/dev/null; adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard

echo "== As the car sees it"
adb shell am force-stop $PKG
adb shell am instrument -w $PKG.test/androidx.test.runner.AndroidJUnitRunner | tee out/car.txt
grep -q "^OK (5 tests)" out/car.txt || fail "the car test"
echo "Refused the sound at first, then given it: $(log | grep -c "trying again\.") times"
said "FATAL EXCEPTION" && fail "crashed"

echo "== The list of skipped songs"
adb shell am force-stop $PKG
prefs '<string name="tab">live</string><string name="skipList">[&quot;/ Artist One - First Song&quot;,&quot;/ Artist Two - Second Song&quot;]</string>'
start; sleep 3
tap "Songs you've skipped: 2"; sleep 2; shot 7-skipped
tap "Artist Two"; wait_said "Forgotten: Artist Two" 5 || fail "tapping a skipped song didn't forget it"
sleep 1; shot 8-forgotten
[ -n "$(find_text 'Artist One')" ] || fail "the other skipped song is gone too"
adb shell input keyevent BACK; sleep 2; shot 9-live
[ -n "$(find_text "Songs you've skipped: 1")" ] || fail "the count didn't change"
said "FATAL EXCEPTION" && fail "crashed"
adb logcat -d > out/logcat.txt; log | tail -40
grep -q "ANR in $PKG" out/logcat.txt && fail "Radio DJ stopped responding"
echo "ALL PASSED"
