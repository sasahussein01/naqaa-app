#!/bin/bash
set -u
mkdir -p screenshots
adb install -r apk/app-release.apk | tee screenshots/install.txt
adb shell am start -n com.naqaa.naqaa/.MainActivity
sleep 12
adb exec-out screencap -p > screenshots/01-home.png
adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
adb pull /sdcard/ui.xml screenshots/ui-home.xml >/dev/null 2>&1 || true

tap_text() {
  python3 - "$1" <<'PY' > /tmp/tap.txt
import re, sys
try:
    xml = open('screenshots/ui-current.xml', encoding='utf-8').read()
except Exception:
    xml = ''
target = sys.argv[1]
for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    if target in m.group(1):
        x = (int(m.group(2)) + int(m.group(4))) // 2
        y = (int(m.group(3)) + int(m.group(5))) // 2
        print(x, y)
        break
PY
  read -r X Y < /tmp/tap.txt || true
  if [ -n "${X:-}" ]; then
    echo "tap $1 at $X $Y"
    adb shell input tap "$X" "$Y"
    return 0
  fi
  echo "text not found: $1"
  return 1
}

dump_ui() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml screenshots/ui-current.xml >/dev/null 2>&1 || true
}

dump_ui
cp screenshots/ui-current.xml screenshots/ui-home.xml 2>/dev/null || true
tap_text "عيّنة" || tap_text "جرّب"
sleep 8
adb exec-out screencap -p > screenshots/02-processing.png

# انتظر الاستوديو حتى 12 دقيقة
for i in $(seq 1 72); do
  sleep 10
  dump_ui
  if grep -q "استوديو الفصل" screenshots/ui-current.xml 2>/dev/null; then
    echo "studio reached after $((i*10+8))s"
    break
  fi
  if grep -q "حصلت مشكلة" screenshots/ui-current.xml 2>/dev/null; then
    echo "error shown"
    break
  fi
done
sleep 3
adb exec-out screencap -p > screenshots/03-studio.png
cp screenshots/ui-current.xml screenshots/ui-studio.xml 2>/dev/null || true

# جرّب زر صوت فقط ثم التشغيل إن وُجدا
dump_ui
tap_text "صوت فقط" || true
sleep 2
adb exec-out screencap -p > screenshots/04-vocals-only.png

adb shell dumpsys activity activities | grep -A2 -i naqaa > screenshots/activity.txt || true
adb logcat -d > screenshots/logcat.txt 2>/dev/null || true
grep -iE "fatal|exception|naqaa" screenshots/logcat.txt | head -50 > screenshots/logcat-filtered.txt || true
ls -la screenshots/
