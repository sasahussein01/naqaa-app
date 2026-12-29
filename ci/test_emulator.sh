#!/bin/bash
# اختبار محاكي نقاء 2.0.0: دايلوج تحديث عند الفتح (manifest اختبار)،
# تنزيل نماذج مرة واحدة، فصل عيّنة، كاش فوري عند إعادة الاختيار،
# فصل فيديو وتصدير MP4 بنفس الصورة، ثم تحديث دلتا صغير ببصمة متحقق.
set -u
mkdir -p screenshots
FAIL=0

shot() { adb exec-out screencap -p > "screenshots/$1.png"; echo "shot $1"; }
dump_ui() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml screenshots/ui-current.xml >/dev/null 2>&1 || true
}
# tap_text "نص" [occurrence] — يضغط مركز أول عنصر يحمل النص/الوصف
tap_text() {
  dump_ui
  local coords
  coords=$(python3 - "$1" "${2:-1}" <<'PY'
import re, sys
try:
    xml = open('screenshots/ui-current.xml', encoding='utf-8').read()
except Exception:
    sys.exit(1)
needle, occ = sys.argv[1], int(sys.argv[2])
hits = []
# لكل عقدة على حدة: text="" يسبق content-desc في نفس العقدة،
# والتعبير القديم كان يبتلع العقدة كلها فلا يرى الوصف أبدًا.
for node in re.finditer(r'<node [^>]*/>', xml):
    tag = node.group(0)
    label = ''
    for attr in ('content-desc', 'text'):
        m = re.search(attr + r'="([^"]*)"', tag)
        if m and m.group(1):
            label = m.group(1)
            break
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if needle in label and b:
        x = (int(b.group(1)) + int(b.group(3))) // 2
        y = (int(b.group(2)) + int(b.group(4))) // 2
        hits.append((x, y))
if len(hits) >= occ:
    print(hits[occ - 1][0], hits[occ - 1][1])
PY
)
  if [ -n "$coords" ]; then
    echo "tap '$1' at $coords"
    adb shell input tap $coords
    return 0
  fi
  echo "NOT FOUND: $1"
  return 1
}
wait_text() { # wait_text "نص" seconds
  local end=$((SECONDS + $2))
  while [ $SECONDS -lt $end ]; do
    dump_ui
    grep -q "$1" screenshots/ui-current.xml 2>/dev/null && return 0
    sleep 3
  done
  echo "TIMEOUT waiting text: $1"
  return 1
}
wait_log() { # wait_log MARKER seconds [min-count]
  local end=$((SECONDS + $2)) want=${3:-1}
  while [ $SECONDS -lt $end ]; do
    local n
    n=$(adb logcat -d -s flutter 2>/dev/null | grep -c "$1" || true)
    [ "$n" -ge "$want" ] && { echo "log ok: $1 x$n"; return 0; }
    if ! adb shell pidof com.naqaa.naqaa >/dev/null 2>&1; then
      echo "app process gone while waiting $1"; return 1
    fi
    sleep 5
  done
  echo "TIMEOUT waiting log: $1"
  return 1
}
dismiss_anr() {
  dump_ui
  if grep -q "isn't responding" screenshots/ui-current.xml 2>/dev/null; then
    echo "dismissing ANR dialog"
    adb shell input tap 540 1330
    sleep 3
  fi
}

adb install -r apk/app-release.apk | tee screenshots/install.txt
# السماح المسبق بتثبيت التحديث حتى يصل اختبار الدلتا لمثبّت أندرويد
adb shell appops set com.naqaa.naqaa REQUEST_INSTALL_PACKAGES allow || true
adb logcat -c || true
adb shell am start -n com.naqaa.naqaa/.MainActivity
sleep 12
dismiss_anr

# 1) دايلوج التحديث عند الفتح (manifest اختبار build 99) ثم تأجيل
if wait_text "تحديث جديد" 60; then
  shot 01-update-dialog
  tap_text "بعدين" || FAIL=1
  sleep 3
else
  shot 01-no-update-dialog
  FAIL=1
fi
shot 02-home

# 2) العيّنة: ورقة القصّ ثم فصل كامل (تنزيل نماذج مرة واحدة عند الحاجة)
tap_text "جرّب بعيّنة جاهزة" || adb shell input tap 540 1514
sleep 4
shot 03-trim-sheet
tap_text "افصل الأغنية كاملة" || FAIL=1
sleep 5
shot 04-models-or-processing
# تأكيد تنزيل النماذج اللازمة ثم الاختياري Inst_HQ_4 إن ظهرا
for i in $(seq 1 90); do
  if adb logcat -d -s flutter 2>/dev/null | grep -q "NAQAA_STUDIO_READY"; then break; fi
  if adb logcat -d -s flutter 2>/dev/null | grep -q "NAQAA_SEPARATE_ERROR"; then break; fi
  dump_ui
  if grep -q "بدء التنزيل" screenshots/ui-current.xml 2>/dev/null; then
    shot "04b-download-confirm-$i"
    tap_text "بدء التنزيل" || true
  fi
  dismiss_anr
  sleep 10
done
wait_log "NAQAA_STUDIO_READY" 60 || FAIL=1
sleep 3
dismiss_anr
shot 05-studio
tap_text "صوت فقط" || true
sleep 1
adb shell input tap 540 1860
sleep 3
shot 06-vocals-playing
adb shell input swipe 540 1900 540 800 400
sleep 2
shot 07-studio-scroll

# 3) رجوع للمكتبة ثم إعادة اختيار العيّنة: كاش فوري دون معالجة
adb shell input keyevent BACK
sleep 3
shot 08-library
tap_text "جرّب بعيّنة جاهزة" || FAIL=1
if wait_log "NAQAA_CACHE_HIT" 30; then
  sleep 3
  shot 09-cache-instant-studio
else
  shot 09-cache-miss
  FAIL=1
fi
adb shell input keyevent BACK
sleep 3

# 4) فيديو تجريبي: دفع + فتح بـ«نقاء» عبر VIEW intent، فصل، تصدير MP4
adb push ci/test-video.mp4 /sdcard/Download/naqaa-test.mp4
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE \
  -d file:///sdcard/Download/naqaa-test.mp4 >/dev/null 2>&1 || true
sleep 3
VID_ID=$(adb shell "content query --uri content://media/external/video/media --projection _id:_display_name" 2>/dev/null \
  | grep "naqaa-test" | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
echo "video media id: ${VID_ID:-none}" | tee screenshots/video-id.txt
if [ -n "${VID_ID:-}" ]; then
  adb shell am start -a android.intent.action.VIEW \
    -d "content://media/external/video/media/$VID_ID" -t video/mp4 \
    -n com.naqaa.naqaa/.MainActivity --grant-read-uri-permission
else
  # بديل: منتقي الملفات والضغط على اسم الفيديو
  tap_text "اختر فيديو فيه أغنية" || true
  sleep 5
  shot 10a-picker
  tap_text "naqaa-test" || tap_text "Downloads" || true
  sleep 3
  tap_text "naqaa-test" || true
fi
sleep 5
shot 10-video-trim-sheet
tap_text "افصل الفيديو كاملة" || FAIL=1
# الاستوديو الثاني (النماذج محفوظة الآن: لا تنزيل)
wait_log "NAQAA_STUDIO_READY" 600 2 || FAIL=1
sleep 3
dismiss_anr
shot 11-video-studio
# النزول لقسم تصدير الفيديو والضغط على أول «حفظ MP4» (موسيقى فقط)
for i in 1 2 3 4 5 6; do
  dump_ui
  grep -q "حفظ MP4" screenshots/ui-current.xml 2>/dev/null && break
  adb shell input swipe 540 1900 540 700 400
  sleep 2
done
shot 12-video-export-section
tap_text "حفظ MP4" || FAIL=1
if wait_log "NAQAA_VIDEO_EXPORTED" 180; then
  sleep 3
  shot 13-video-exported
else
  shot 13-video-export-failed
  FAIL=1
fi
adb shell ls -la /sdcard/Download/Naqaa/ > screenshots/downloads.txt 2>&1 || true
cat screenshots/downloads.txt

# 5) فحص يدوي: دايلوج من جديد رغم التأجيل، تنزيل دلتا صغير والبصمة
adb shell input keyevent BACK
sleep 3
shot 14-home-before-manual-check
tap_text "فحص التحديثات" || adb shell input tap 240 240
if wait_text "تحديث جديد" 60; then
  shot 15-manual-update-dialog
  tap_text "حدّث الآن" || FAIL=1
  if wait_log "NAQAA_UPDATE_DOWNLOADED" 120; then
    sleep 4
    shot 16-delta-downloaded-installer
    # تسليم الـAPK لمثبّت أندرويد يجب ألا يرمي خطأ FileProvider
    dump_ui
    if grep -q "ما كملش" screenshots/ui-current.xml 2>/dev/null; then
      echo "installer handoff failed (error dialog visible)"
      FAIL=1
    fi
    if adb logcat -d -s flutter 2>/dev/null | grep -q "NAQAA_UPDATE_ERROR"; then
      echo "installer handoff error in log"
      FAIL=1
    fi
  else
    shot 16-delta-failed
    FAIL=1
  fi
else
  shot 15-no-manual-dialog
  FAIL=1
fi

adb shell dumpsys activity activities | grep -A2 -i naqaa > screenshots/activity.txt || true
adb logcat -d > screenshots/logcat.txt 2>/dev/null || true
grep -aiE "NAQAA|fatal|AndroidRuntime" screenshots/logcat.txt | head -80 \
  > screenshots/logcat-filtered.txt || true
cat screenshots/logcat-filtered.txt
ls -la screenshots/
echo "EMULATOR_TEST_FAIL=$FAIL"
exit $FAIL
