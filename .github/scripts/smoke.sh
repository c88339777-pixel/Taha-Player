mkdir -p shots
adb root; sleep 3
echo "=== install"
adb install app.apk; echo "install exit $?"
adb push test.mkv /sdcard/Movies/test.mkv
adb shell pm grant ir.myplayer android.permission.READ_MEDIA_VIDEO
for engine in 0 1 2; do
  echo "=== engine $engine"
  adb shell am force-stop ir.myplayer
  adb shell "mkdir -p /data/data/ir.myplayer/shared_prefs && echo '<map><int name=\"engine\" value=\"$engine\" /><boolean name=\"enAi\" value=\"true\" /><boolean name=\"stats\" value=\"true\" /></map>' > /data/data/ir.myplayer/shared_prefs/p.xml && chown -R \$(stat -c %u:%g /data/data/ir.myplayer) /data/data/ir.myplayer/shared_prefs && restorecon -R /data/data/ir.myplayer"
  adb logcat -c
  adb shell am start -W -n ir.myplayer/.PlayerActivity -d file:///sdcard/Movies/test.mkv
  sleep 15
  adb exec-out screencap -p > shots/engine$engine.png
  echo "pid: $(adb shell pidof ir.myplayer)"
  adb logcat -d | grep -E "FATAL|AndroidRuntime|UnsatisfiedLink|Fatal signal|ir\.myplayer.*(Exception|Error)" | head -30
  adb shell dumpsys activity activities | grep -m2 -i "ResumedActivity"
done
