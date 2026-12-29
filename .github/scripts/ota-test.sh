#!/usr/bin/env bash
# Hudson updating itself, for real, on an emulator. apks/1001.apk is installed from a computer; it must
#   1. update itself to 1002, with a person answering Android's one-time question, and
#   2. update itself to 1003 in the background, with nobody answering anything.
# Then new/hudson.apk, the build about to be published, is opened over previous/hudson.apk, the one
# phones have now. Pictures and the app's own log go to out/.
set -euo pipefail
mkdir -p out serve/latest/download
app=app.hudson
adb() { timeout 60 adb "$@"; }
# These tests remove the app, so never on a phone that happens to be plugged in.
adb wait-for-device
case "$(adb get-serialno)" in emulator-*) ;; *) echo "::error::Not an emulator: nothing was touched."; exit 1 ;; esac

version() { adb shell pm list packages --show-versioncode $app | tr -d '\r' | sed -n "s/^package:$app versionCode://p"; }
installed_at() { adb shell dumpsys package $app | grep -m1 firstInstallTime | tr -d '[:space:]'; }
crashes() { adb shell dumpsys dropbox | grep -cE "data_app_(native_)?crash" || true; }
picture() { adb exec-out screencap -p > "out/$1.png" || true; }
look() { adb shell 'rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml 2>/dev/null' > screen.xml || true; }
fail() {
  picture failed; cp screen.xml out/ 2>/dev/null || true; cat server.log || true
  adb root >/dev/null 2>&1 && sleep 3 && adb shell "cat /data/data/$app/files/log/*" | tail -60 || true
  adb shell dumpsys dropbox --print data_app_crash | tail -40 || true
  echo "::error::$1"; exit 1
}
# Taps the first thing on the last seen screen whose text is one of a|b|c. False if there is none.
tap() {
  local at
  at="$(python3 -c '
import re, sys
want = sys.argv[1].lower().split("|")
for node in re.findall(r"<node [^>]*>", open("screen.xml").read()):
    text = re.search(r" text=\"([^\"]*)\"", node)
    if text and text.group(1).lower() in want:
        x1, y1, x2, y2 = map(int, re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node).groups())
        print((x1 + x2) // 2, (y1 + y2) // 2, text.group(1)); break
' "$1")"
  [ -n "$at" ] || return 1
  echo "tap: $at"
  # shellcheck disable=SC2086
  set -- $at; adb shell input tap "$1" "$2"
}
offer() {
  mkdir -p "serve/download/v$1"; cp "apks/$1.apk" "serve/download/v$1/hudson.apk"
  jq -n --argjson code "$1" --arg sha "$(sha256sum "apks/$1.apk" | cut -d' ' -f1)" --argjson size "$(stat -c %s "apks/$1.apk")" \
    '{versionCode: $code, versionName: "test \($code)", apkUrl: "http://10.0.2.2:8099/download/v\($code)/hudson.apk", sha256: $sha, size: $size, notes: "A test"}' > serve/latest/download/update.json
}

python3 -m http.server 8099 --directory serve > server.log 2>&1 &
serving=$!
trap 'kill $serving 2>/dev/null || true' EXIT

adb install apks/1001.apk
adb shell pm grant $app android.permission.POST_NOTIFICATIONS
began="$(installed_at)"
# The emulator draws on the processor, and its own launcher then "isn't responding" in a dialog that
# covers everything. Android still writes each one down; Hudson's own are counted at the end.
adb shell settings put global hide_error_dialogs 1
adb shell am force-stop com.google.android.apps.nexuslauncher || true
# The emulator says it has started before its network has.
for _ in $(seq 1 30); do adb shell ping -c 1 -W 1 10.0.2.2 >/dev/null 2>&1 && break; sleep 2; done

echo "---- 1. Asked for by a person, who has never let Hudson install anything"
offer 1002
adb shell am start -W -n $app/.ui.MainActivity
sleep 12; picture 1-offered; look; grep -oE 'text="[^"]+"' screen.xml | head -40 || true
allowed=no; until=$((SECONDS + 200))
while [ $SECONDS -lt $until ] && [ "$(version)" != 1002 ]; do
  sleep 2; look
  if [ "$allowed" = no ] && tap "Allow from this source"; then allowed=yes; sleep 3; picture 2-allowed; adb shell input keyevent BACK
  elif tap "UPDATE|TRY AGAIN|Update|Install"; then sleep 4
  fi
done
[ "$(version)" = 1002 ] || fail "The app did not update itself from 1001 to 1002."
[ "$(installed_at)" = "$began" ] || fail "The app was reinstalled, not updated: its data would be lost."
picture 3-updated

echo "---- 2. By itself, in the background"
adb shell input keyevent HOME
offer 1003
# Android asks a person about a second update within half a minute of the last one.
sleep 40
adb shell am start -W -n $app/.ui.MainActivity
sleep 12; [ "$(version)" = 1002 ] || fail "The app replaced itself while it was on screen."
adb shell input keyevent HOME; sleep 4
for _ in $(seq 1 15); do
  [ "$(version)" = 1003 ] && break
  # The job is due in a quarter of an hour; run what the app has scheduled now.
  adb shell dumpsys jobscheduler $app | grep -oE "JOB [^ ]*/[0-9]+" | grep -oE "[0-9]+$" | sort -un | while read -r id; do
    adb shell cmd jobscheduler run -f -n androidx.work.systemjobscheduler $app "$id" </dev/null || adb shell cmd jobscheduler run -f $app "$id" </dev/null || true
  done || true
  sleep 5
done
[ "$(version)" = 1003 ] || fail "The app did not update itself from 1002 to 1003 in the background."
[ "$(installed_at)" = "$began" ] || fail "The app was reinstalled, not updated: its data would be lost."
[ "$(crashes)" = 0 ] || fail "The app crashed along the way."
adb root >/dev/null; sleep 3; adb wait-for-device
adb shell "cat /data/data/$app/files/log/*" > out/log.jsonl
for event in start open close feed update.checked update.starts update.done; do
  grep -q "\"e\":\"$event" out/log.jsonl || fail "The app's log does not mention: $event"
done

echo "---- 3. The build about to be published, over the one phones have now"
adb uninstall $app >/dev/null
if [ -s previous/hudson.apk ]; then
  adb install previous/hudson.apk
  adb shell am start -W -n $app/.ui.MainActivity; sleep 8
  adb shell am force-stop $app
fi
adb install -r new/hudson.apk || fail "The new build does not install over the last one."
adb shell am start -W -n $app/.ui.MainActivity; sleep 25
[ "$(crashes)" = 0 ] || fail "The new build crashes when it opens."
adb shell pidof $app >/dev/null || fail "The new build does not stay open."
picture 4-new-build
echo "Hudson not responding, by Android's count: $(adb shell dumpsys dropbox --print data_app_anr | grep -c "Process: $app" || true)"
echo "Updates work."
