#!/bin/bash
set -u
mkdir -p screenshots
adb install -r apk/app-release.apk | tee screenshots/install.txt
adb shell am start -n com.naqaa.naqaa/.MainActivity
sleep 15

dismiss_dialog() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml screenshots/ui-current.xml >/dev/null 2>&1 || true
  if grep -q "isn't responding" screenshots/ui-current.xml 2>/dev/null; then
    echo "dismissing ANR dialog"
    adb shell input tap 540 1330
    sleep 3
  fi
}
dismiss_dialog
adb exec-out screencap -p > screenshots/01-home.png

# زر العيّنة التجريبية (إحداثيات Pixel 6 ‏1080x2400)
adb shell input tap 540 1220
sleep 6
adb exec-out screencap -p > screenshots/02-processing.png

for i in $(seq 1 72); do
  if adb logcat -d -s flutter 2>/dev/null | grep -q "NAQAA_STUDIO_READY"; then
    echo "studio ready after ~$((i*10+35))s"
    break
  fi
  if adb logcat -d -s flutter 2>/dev/null | grep -q "NAQAA_SEPARATE_ERROR"; then
    echo "separation error"
    break
  fi
  if ! adb shell pidof com.naqaa.naqaa >/dev/null 2>&1; then
    echo "app process gone (crash?)"
    break
  fi
  sleep 10
  dismiss_dialog
done
sleep 3
dismiss_dialog
adb exec-out screencap -p > screenshots/03-studio.png
# صوت فقط ثم تشغيل
adb shell input tap 585 1485
sleep 1
adb shell input tap 540 1860
sleep 3
dismiss_dialog
adb exec-out screencap -p > screenshots/04-vocals-playing.png
adb shell input swipe 540 1900 540 800 400
sleep 2
dismiss_dialog
adb exec-out screencap -p > screenshots/05-studio-scroll.png
adb shell dumpsys activity activities | grep -A2 -i naqaa > screenshots/activity.txt || true
adb logcat -d > screenshots/logcat.txt 2>/dev/null || true
grep -aiE "NAQAA|fatal|AndroidRuntime" screenshots/logcat.txt | head -50 > screenshots/logcat-filtered.txt || true
ls -la screenshots/
