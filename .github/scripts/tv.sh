adb root; sleep 3
adb install app.apk; echo "install exit $?"
adb push test.mp4 /sdcard/Movies/test.mp4
adb shell pm grant ir.myplayer android.permission.READ_MEDIA_VIDEO
adb shell pm grant ir.myplayer android.permission.READ_EXTERNAL_STORAGE
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell content call --uri content://media/ --method scan_volume --arg external_primary
adb shell "mkdir -p /data/data/ir.myplayer/shared_prefs && echo '<map><string name=\"lang\">fa</string></map>' > /data/data/ir.myplayer/shared_prefs/p.xml && chown -R \$(stat -c %u:%g /data/data/ir.myplayer) /data/data/ir.myplayer/shared_prefs && restorecon -R /data/data/ir.myplayer"
echo "LAUNCHER $(adb shell cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER | grep myplayer)"
sleep 8
shot() { adb exec-out screencap -p > s.png; ffmpeg -loglevel error -y -i s.png -vf scale=640:-1 -q:v 7 s.jpg; echo "SHOT $1 $(base64 -w0 s.jpg)"; }
key() { adb shell input keyevent $1; sleep ${2:-1}; }
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER -n ir.myplayer/.MainActivity
sleep 5; shot tv1
key DPAD_CENTER 4; shot tv2
key DPAD_CENTER 10; shot tv3
sleep 6
key DPAD_RIGHT; key DPAD_RIGHT; key DPAD_RIGHT; key DPAD_CENTER 2; shot tv4
key DPAD_DOWN; key DPAD_RIGHT 1; shot tv5
key DPAD_RIGHT 1; shot tv6
adb logcat -d | grep -A15 "FATAL EXCEPTION" | head -20
