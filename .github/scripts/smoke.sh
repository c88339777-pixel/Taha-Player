adb root; sleep 3
adb install app.apk; echo "install exit $?"
adb push test.mkv /sdcard/Movies/test.mkv
adb shell pm grant ir.myplayer android.permission.READ_MEDIA_VIDEO
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Movies/test.mkv
adb shell content call --uri content://media/ --method scan_volume --arg external_primary
sleep 10

prefs() {
  adb shell am force-stop ir.myplayer
  adb shell "mkdir -p /data/data/ir.myplayer/shared_prefs && echo '<map><int name=\"engine\" value=\"$1\" /><boolean name=\"enAi\" value=\"true\" /><string name=\"lang\">fa</string></map>' > /data/data/ir.myplayer/shared_prefs/p.xml && chown -R \$(stat -c %u:%g /data/data/ir.myplayer) /data/data/ir.myplayer/shared_prefs && restorecon -R /data/data/ir.myplayer"
  adb logcat -c
}
shot() {
  adb exec-out screencap -p > s.png
  ffmpeg -loglevel error -y -i s.png -vf scale=960:-1 -q:v 7 s.jpg
  echo "SHOT $1 $(base64 -w0 s.jpg)"
}
crashes() {
  echo "pid: $(adb shell pidof ir.myplayer)"
  adb logcat -d | grep -E "FATAL|AndroidRuntime|UnsatisfiedLink|Fatal signal|PlaybackException|ExoPlayerImplInternal" | head -20
}
size() { adb shell wm size | grep -o '[0-9]*x[0-9]*' | head -1; }

for engine in 0 1 2; do
  echo "=== engine $engine"
  prefs $engine
  adb shell am start -W -n ir.myplayer/.PlayerActivity -d file:///sdcard/Movies/test.mkv
  sleep 12
  shot plain$engine
  s=$(size); w=${s%x*}; h=${s#*x}
  # landscape: the long side is the width. A tap brings the controls up.
  adb shell input tap $((h / 2)) $((w / 2)); sleep 1.5
  shot engine$engine
  adb shell input tap $((h / 2)) $((w / 2)); sleep 0.5
  adb shell dumpsys activity activities | grep -E "ResumedActivity" | head -3
  crashes
done

for url in film.mp4 live.m3u8; do
  for engine in 0 1 2; do
    echo "=== link $url engine $engine"
    prefs $engine
    adb shell am start -W -n ir.myplayer/.PlayerActivity -d http://10.0.2.2:8000/$url
    sleep 12
    shot link-$engine-$url
    adb shell dumpsys activity activities | grep -E "ResumedActivity" | head -3
    s=$(size); w=${s%x*}; h=${s#*x}
    adb shell input tap $((h / 2)) $((w / 2)); sleep 1.5
    shot ui-$engine-$url
    crashes
    adb logcat -d | grep -E "ir\.myplayer|am_finish|am_crash|am_anr|ANR in|$(adb shell pidof ir.myplayer | tr -d '\r') " | grep -E " [EWF] |ActivityTaskManager|ActivityManager|am_|vlc|VLC|mpv" | head -40
  done
done

echo "=== download"
adb shell pm grant ir.myplayer android.permission.POST_NOTIFICATIONS
adb shell am start -W -n ir.myplayer/.DownloadsActivity --es add http://10.0.2.2:8000/film.mp4
sleep 11
shot downloads
echo "DOWNLOAD source $(md5sum web/film.mp4 | cut -d' ' -f1) saved $(adb shell md5sum /sdcard/Movies/Xylen/film.mp4 | cut -d' ' -f1)"
adb shell rm -f /sdcard/Movies/Xylen/film.mp4
adb shell content call --uri content://media/ --method scan_volume --arg external_primary
crashes

echo "=== library"
prefs 0
adb shell am start -W -n ir.myplayer/.MainActivity
sleep 6
shot library
crashes

# the library and the player in other colors, with something to resume
echo "=== colors"
adb shell mkdir -p /sdcard/Download
adb push test.mkv /sdcard/Download/second.mkv
adb shell content call --uri content://media/ --method scan_volume --arg external_primary
sleep 8
id=$(adb shell content query --uri content://media/external/video/media --projection _id | head -1 | grep -o '_id=[0-9]*' | cut -d= -f2)
colored() {
  prefs 0
  adb shell "echo '<map><int name=\"skin\" value=\"$1\" /><boolean name=\"glass\" value=\"${GLASS:-false}\" /><string name=\"last\">content://media/external/video/media/$id</string><string name=\"lang\">fa</string></map>' > /data/data/ir.myplayer/shared_prefs/p.xml"
}
for skin in 1 2; do
  colored $skin
  adb shell am start -W -n ir.myplayer/.MainActivity
  sleep 6
  shot library$skin
  adb shell input tap 84 228; sleep 3
  shot settings$skin
  adb shell input swipe 540 1900 540 300 300; sleep 2
  shot settingsmore$skin
  adb shell input keyevent 4; sleep 2
  adb shell input tap 540 420; sleep 2
  shot folder$skin
  if [ $skin = 1 ]; then
    adb shell input swipe 810 420 810 420 1200; sleep 2
    shot menu
    adb shell input tap 540 2227; sleep 2
    shot select
    adb shell input keyevent 4; sleep 1
    adb shell input keyevent 4; sleep 2
    adb shell input tap 336 228; sleep 1
    adb shell input text mkv; sleep 3
    shot search
  fi
  adb shell am force-stop ir.myplayer
  adb shell am start -W -n ir.myplayer/.PlayerActivity -d file:///sdcard/Movies/test.mkv
  sleep 10
  s=$(size); w=${s%x*}; h=${s#*x}
  adb shell input tap $((h / 2)) $((w / 2)); sleep 1.5
  shot color$skin
  crashes
done

echo "=== liquid glass"
GLASS=true
for engine in 0 1 2; do
  colored 2
  adb shell "sed -i 's/<map>/<map><int name=\\\"engine\\\" value=\\\"$engine\\\" \\/>/' /data/data/ir.myplayer/shared_prefs/p.xml"
  adb shell am start -W -n ir.myplayer/.PlayerActivity -d file:///sdcard/Movies/test.mkv
  sleep 10
  s=$(size); w=${s%x*}; h=${s#*x}
  adb shell input tap $((h / 2)) $((w / 2)); sleep 1.5
  shot glass$engine
  crashes
done
