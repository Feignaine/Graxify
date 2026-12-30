#!/bin/bash
# Only Android Auto (a few minutes): started by hand with "gh workflow run". Same start as run.sh.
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

echo "== Android Auto =="
# The helper app opens the library like Android Auto does, while Graxify itself is closed.
expect_state() { local s; s=$(session_state); if [ "$s" = "$1" ]; then pass "$2"; else fail "$2 (session state '$s')"; fi; }
car() { adb shell "am start -W -n io.github.feignaine.fakecall/.Main --es do '$1' --es text '${2:-}'" > /dev/null; }
log() { adb logcat -d -s CAR:I; }
playing() { adb shell dumpsys media_session | grep -oE 'description=[^,]+' | head -1 | cut -d= -f2; }
expect_song() {
  for _ in $(seq 1 15); do [ "$(playing)" = "$1" ] && break; sleep 1; done
  if [ "$(playing)" = "$1" ]; then pass "$2"; else fail "$2 (playing '$(playing)')"; fi
}
has() { if log | grep -F "page=$1 " | grep -qF "$2"; then pass "$3"; else fail "$3"; fi; }
adb install -r fakecall.apk
# A song counts as heard after 30 seconds.
sleep 35; adb shell input keyevent 87; sleep 4
adb shell am force-stop $PKG
car car
sleep 6
if log | grep -q refused; then pass "an app without permission cannot read the library"; else fail "an app without permission read the library"; fi
adb shell am force-stop io.github.feignaine.fakecall
adb shell cmd notification allow_listener 'io.github.feignaine.fakecall/io.github.feignaine.fakecall.Main\$Listener'
adb shell am force-stop $PKG
sleep 1
adb logcat -c
car car
for _ in $(seq 1 60); do log | grep -q "done" && break; sleep 1; done
sleep 5
log | sed 's/^.*CAR *: /CAR: /'
has root "Home; Playlists; Library; Radio;" "the four tabs"
has playlists "Favorites; Downloads;" "favorites and downloads"
has albums "Server Album" "albums from the server"
has albums "Album Lokal" "albums from the phone"
has recent "Cloud Song 1" "songs heard lately"
if log | grep -qE "picture of albums: [1-9][0-9]+ bytes from content"; then pass "covers can be opened"; else fail "covers cannot be opened"; fi
if log | grep -qE "picture of root: [1-9][0-9]+ bytes from android.resource"; then pass "tab icons can be opened"; else fail "tab icons cannot be opened"; fi
if log | grep -q "error page"; then fail "a page gave an error"; else pass "no page gave an error"; fi
car car-play "Cloud Song 2"
expect_song "Cloud Song 2" "a tapped song plays"
expect_playing "the tapped song"
adb shell input keyevent 87
expect_song "Cloud Song 3" "the rest of the album follows"
car car-say "Lagu Lokal"
expect_song "Lagu Lokal" "a spoken song plays"
expect_playing "the spoken song"
car car-say "Server Album"
expect_song "Cloud Song 1" "a spoken album plays from its first song"
car car-say ""
sleep 6
expect_playing "music after only saying \"play music\""
adb shell am start -W -n $PKG/.MainActivity > /dev/null
sleep 4
ui shot 14-app-after-car
expect_state 3 "the app opens with the music from the car"

adb logcat -d > out/logcat.txt
if grep -E "FATAL EXCEPTION" -A 30 out/logcat.txt; then fail "the app crashed"; fi
echo "failures: $failures"
exit $failures
