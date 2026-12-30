#!/bin/bash
# Only pictures of the glass look (a few minutes): started by hand with "gh workflow run". Same start as widget.sh.
set -u
PKG=io.github.feignaine.graxear
mkdir -p out
failures=0
ui() { python3 .github/android-online/ui.py "$@" || { echo "FAIL: ui $*"; failures=$((failures + 1)); }; }
adb install -r android/app/build/outputs/apk/release/app-release.apk
adb shell pm grant $PKG android.permission.READ_MEDIA_AUDIO
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb push local-music /sdcard/Music/
adb shell content call --method scan_volume --uri content://media --arg external_primary > /dev/null
adb shell settings put global hide_error_dialogs 1
adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 12
ui shot 01-home-aurora
ui tap Settings
sleep 1
ui shot 02-settings
ui scrollto "Music server"
ui tap Connect
ui tap "Server address"
adb shell input text "http://10.0.2.2:4533"
ui tap Username
adb shell input text "graxify"
ui tap Password
adb shell input text "graxifyTest1"
adb shell input keyevent 66
sleep 1
ui tap Connect
python3 .github/android-online/ui.py wait "3 songs on the server" 60 || failures=$((failures + 1))
adb shell input keyevent 4
sleep 1
ui tap Library
sleep 2
ui shot 03-library
ui tab Albums
ui tap "Server Album" 30
sleep 1
ui tap Play
sleep 6
ui shot 04-album-playing
# Scrolled a little, so covers and text lie behind the glass.
adb shell input swipe 540 1500 540 1150 600
sleep 1
ui shot 05-album-scrolled
adb shell input keyevent 4
ui tap Home
sleep 2
adb shell input swipe 540 1700 540 1000 600
sleep 1
ui shot 06-home-cover
ui tap Search
sleep 2
ui shot 07-search
adb shell input keyevent 4
sleep 1
ui tap Library
ui tab Playlists
ui shot 07b-playlists
ui tap "Add to Library"
sleep 1
ui shot 07c-add
adb shell input keyevent 4
sleep 1
ui tab All
ui tap Friends
sleep 1
ui shot 08-friends
ui tap Home
ui tap "~Cloud Song"
sleep 2
ui shot 09-player
adb shell input keyevent 4
sleep 1
# Every appearance in turn.
adb shell input swipe 540 900 540 1700 300
sleep 1
ui tap Settings
ui scrollto Appearance
ui tap Appearance
sleep 1
ui shot 10-appearance
ui tap Light
sleep 2
ui shot 11-light
ui tap "~Black"
sleep 2
ui shot 12-black
ui tap Dark
adb logcat -d > out/logcat.txt
if grep -E "FATAL EXCEPTION" -A 30 out/logcat.txt; then echo "FAIL: the app crashed"; failures=$((failures + 1)); fi
echo "failures: $failures"
exit $failures
