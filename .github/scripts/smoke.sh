adb root; sleep 3
adb install app.apk; echo "install exit $?"
adb push test.mkv /sdcard/Movies/test.mkv
adb shell pm grant ir.myplayer android.permission.READ_MEDIA_VIDEO
adb shell settings put secure immersive_mode_confirmations confirmed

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
  s=$(size); w=${s%x*}; h=${s#*x}
  # landscape: the long side is the width. A tap brings the controls up.
  adb shell input tap $((h / 2)) $((w / 2)); sleep 1.5
  shot engine$engine
  crashes
done

for url in film.mp4 live.m3u8; do
  for engine in 0 1 2; do
    echo "=== link $url engine $engine"
    prefs $engine
    adb shell am start -W -n ir.myplayer/.PlayerActivity -d http://10.0.2.2:8000/$url
    sleep 12
    shot link-$engine-$url
    crashes
  done
done

echo "=== library"
prefs 0
adb shell am start -W -n ir.myplayer/.MainActivity
sleep 6
shot library
crashes
