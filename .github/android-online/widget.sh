#!/bin/bash
# Only the home screen widget (a few minutes): started by hand with "gh workflow run". Same start as run.sh.
set -u
PKG=io.github.feignaine.graxear
mkdir -p out
failures=0
ui() { python3 .github/android-online/ui.py "$@" || { echo "FAIL: ui $*"; failures=$((failures + 1)); }; }
pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*"; failures=$((failures + 1)); }
# "PlaybackState {state=PLAYING(3), ..." (newer Android) or "PlaybackState {state=3, ..." (older).
session_state() { adb shell dumpsys media_session | grep -oE 'PlaybackState \{state=[A-Z_]*\(?[0-9]+' | head -1 | grep -oE '[0-9]+$'; }
# Back to the home page (its tabs scroll sideways); restarts the app if it was left.
is_home() { python3 .github/android-online/ui.py texts | python3 -c "import ast,sys; t=ast.literal_eval(sys.stdin.read()); sys.exit(0 if 'Graxify' in t and any(x in t for x in ('Albums','Artists','Songs','Playlists','Online','Radio')) else 1)"; }
home() {
  for _ in 1 2 3 4 5; do
    is_home && return
    python3 .github/android-online/ui.py texts | grep -q "Google app" && break
    adb shell input keyevent 4; sleep 1
  done
  is_home || { adb shell am start -W -n $PKG/.MainActivity > /dev/null; sleep 2; }
}
# The tabs are inside Library.
tab() { ui tap Library; ui tab "$1"; }
expect_playing() {
  local state=""
  for _ in $(seq 1 20); do
    state=$(session_state)
    [ "$state" = "3" ] && break
    sleep 1
  done
  if [ "$state" = "3" ]; then pass "$1 is playing"; else fail "$1 is not playing (session state '$state')"; fi
}

adb install -r android/app/build/outputs/apk/release/app-release.apk
adb shell pm grant $PKG android.permission.READ_MEDIA_AUDIO
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
# Two songs on the phone: one with timed lyrics inside, one whose lyrics are only on lrclib.net.
adb push local-music /sdcard/Music/
adb shell content call --method scan_volume --uri content://media --arg external_primary > /dev/null
# No "Pixel Launcher isn't responding" dialogs over the app on a slow emulator.
adb shell settings put global hide_error_dialogs 1
adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 6
ui shot 01-start

echo "== Music server =="
ui tap Settings
ui scrollto "Music server"
ui shot 02-settings
ui tap Connect
ui tap "Server address"
adb shell input text "http://10.0.2.2:4533"
ui tap Username
adb shell input text "graxify"
ui tap Password
adb shell input text "graxifyTest1"
adb shell input keyevent 66
sleep 1
ui shot 03-server-dialog
ui tap Connect
if python3 .github/android-online/ui.py wait "3 songs on the server" 60; then pass "server songs loaded"; else fail "server songs not loaded"; fi
ui shot 04-server-connected
# Smart autoplay stays off until the YouTube part, so the songs from the server play as they are.
ui scrollto "Smart autoplay"
ui tap "Smart autoplay"
adb shell input keyevent 4
sleep 1
tab Albums
ui tap "Server Album" 30
ui shot 05-server-album
ui tap Play
expect_playing "server song"
sleep 4
ui shot 06-server-playing
if docker logs navidrome 2>&1 | grep -q "/rest/stream"; then pass "the server streamed a song"; else fail "the server got no stream request"; fi

echo "== Widget =="
# The helper app shows the widget like a home screen does; its buttons are really tapped.
now_playing() { adb shell dumpsys media_session | grep -o 'description=Cloud Song [0-9]' | head -1; }
call() { adb shell am start -W -n io.github.feignaine.fakecall/.Main --es do "$1" > /dev/null; sleep "${2:-5}"; }
expect_state() { local s; s=$(session_state); if [ "$s" = "$1" ]; then pass "$2"; else fail "$2 (session state '$s')"; fi; }
adb install -r fakecall.apk
adb shell appwidget grantbind --package io.github.feignaine.fakecall --user 0
expect_playing "song before the widget"
call widget 4
ui wait "~Cloud Song" 15
ui shot 12-widget-playing
ui tap Pause
sleep 2
expect_state 2 "the widget pauses the music"
ui tap Play
expect_playing "music after the widget's play button"
before=$(now_playing)
ui tap "Next song"
sleep 3
if [ -n "$before" ] && [ "$(now_playing)" != "$before" ]; then pass "the widget goes to the next song"; else fail "the widget stayed on '$before'"; fi
expect_playing "next song from the widget"
# Graxify is closed from Recents: the widget starts it again with the last queue.
ui tap Pause
sleep 2
adb shell am stop-service -n $PKG/.PlaybackService > /dev/null 2>&1
adb shell am kill $PKG
sleep 2
echo "Graxify process after closing it: '$(adb shell pidof $PKG)'"
ui tap Play
expect_playing "music started by the widget alone"
sleep 5
expect_state 3 "music started by the widget keeps playing"
ui shot 13-widget-restarted
adb shell am start -W -n $PKG/.MainActivity > /dev/null
sleep 2

adb logcat -d > out/logcat.txt
if grep -E "FATAL EXCEPTION" -A 30 out/logcat.txt; then fail "the app crashed"; fi
echo "failures: $failures"
exit $failures
