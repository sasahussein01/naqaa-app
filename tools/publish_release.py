#!/usr/bin/env python3
"""نشر تحديث نقاء بخطوة واحدة — GitHub هو خادم التحديث.

الاستخدام (من جذر مستودع التطبيق، بعد بناء الـAPK الصغير arm64):

    python3 tools/publish_release.py \
        --apk build/app/outputs/flutter-apk/app-release.apk \
        --version 1.2.0 --build 3 \
        --note "وصف عربي للجديد" --note "نقطة ثانية"

ما يفعله بالترتيب الآمن:
  1. يحسب الحجم والبصمة SHA-256 للـAPK ولحزم النماذج المحلية.
  2. يرفع حزم النماذج إلى إصدار ثابت `models-v1` إن لم تكن موجودة
     (أو تغيّرت بصمتها) — الحزم غير المتغيّرة لا تُرفع ولا تُنزَّل.
  3. ينشئ/يحدّث إصدار `v<version>` ويرفع الـAPK الصغير إليه.
  4. يكتب updates/latest.json (الـmanifest) ويدفعه إلى main أخيرًا؛
     لحظة وصوله يبدأ التطبيق عند المستخدمين في إظهار دايلوج التحديث.
     لذلك لا يُدفع الـmanifest قبل اكتمال رفع الأصول أبدًا.

خيارات: --dry-run (حساب وعرض فقط)، --no-push (كتابة manifest دون دفع)،
--models-dir (افتراضي assets/models)، --repo (افتراضي sasahussein01/naqaa-app).
يتطلب gh CLI مسجلًا دخوله بصلاحية كتابة على المستودع.
"""
import argparse
import hashlib
import json
import os
import subprocess
import sys

# تعريف الحزم: id ثابت لا يتغير أبدًا (التطبيق يعتمد عليه)،
# والملف المحلي واسم الأصل على GitHub Releases.
PACKS = [
    {
        "id": "model-voc-ft",
        "fileName": "voc_ft.onnx",
        "version": 1,
        "local": "UVR-MDX-NET-Voc_FT.onnx",
        "asset": "UVR-MDX-NET-Voc_FT.onnx",
    },
    {
        "id": "model-mdx-9703",
        "fileName": "mdx_9703.onnx",
        "version": 1,
        "local": "UVR_MDXNET_1_9703.onnx",
        "asset": "UVR_MDXNET_1_9703.onnx",
    },
    {
        # نموذج الموسيقى للطبقة الكاملة (دمج نشاط). اختياري: يُنزَّل
        # عند الحاجة قبل الفصل، وغيابه يرجع للطبقة المتوسطة دون كسر.
        # لا يوضع داخل الـAPK أبدًا؛ أصله على إصدار models-v1 كالباقين.
        "id": "model-inst-hq4",
        "fileName": "inst_hq4.onnx",
        "version": 1,
        "local": "UVR-MDX-NET-Inst_HQ_4.onnx",
        "asset": "UVR-MDX-NET-Inst_HQ_4.onnx",
        "required": False,
    },
]
MODELS_TAG = "models-v1"


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def run(cmd, dry=False, check=True):
    print("+", " ".join(cmd))
    if dry:
        return subprocess.CompletedProcess(cmd, 0, "", "")
    return subprocess.run(cmd, check=check, capture_output=True, text=True)


def release_exists(repo, tag):
    r = subprocess.run(
        ["gh", "release", "view", tag, "--repo", repo],
        capture_output=True, text=True,
    )
    return r.returncode == 0


def release_assets(repo, tag):
    r = subprocess.run(
        ["gh", "release", "view", tag, "--repo", repo,
         "--json", "assets", "--jq", ".assets[].name"],
        capture_output=True, text=True,
    )
    return set(r.stdout.split()) if r.returncode == 0 else set()


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--apk", help="مسار APK الإصدار (arm64 صغير)")
    ap.add_argument("--version", help="مثل 1.2.0")
    ap.add_argument("--build", type=int, help="رقم البناء، أكبر من السابق")
    ap.add_argument("--models-only", action="store_true",
                    help="رفع حزم النماذج فقط (مرة أولى قبل CI/الإصدار)")
    ap.add_argument("--note", action="append", default=[], help="نقطة عربية في ملاحظات الإصدار (قابلة للتكرار)")
    ap.add_argument("--models-dir", default="assets/models")
    ap.add_argument("--repo", default="sasahussein01/naqaa-app")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--no-push", action="store_true")
    args = ap.parse_args()

    if not args.models_only and not (args.apk and args.version and args.build):
        ap.error("--apk و--version و--build مطلوبة ما لم يكن --models-only")
    for p in ([args.apk] if args.apk else []) + [os.path.join(args.models_dir, p["local"]) for p in PACKS]:
        if not os.path.isfile(p):
            sys.exit(f"ملف غير موجود: {p}")

    tag = f"v{args.version}"
    apk_asset = f"naqaa-{args.version}-arm64.apk"
    base = f"https://github.com/{args.repo}/releases/download"

    packs = []
    for p in PACKS:
        local = os.path.join(args.models_dir, p["local"])
        packs.append({
            "id": p["id"],
            "fileName": p["fileName"],
            "version": p["version"],
            "size": os.path.getsize(local),
            "sha256": sha256_of(local),
            "url": f"{base}/{MODELS_TAG}/{p['asset']}",
            "required": p.get("required", True),
            "_local": local,
            "_asset": p["asset"],
        })

    def upload_packs():
        if not release_exists(args.repo, MODELS_TAG):
            run(["gh", "release", "create", MODELS_TAG, "--repo", args.repo,
                 "--title", "حزم نماذج نقاء",
                 "--notes", "نماذج فصل الصوت: تُنزَّل مرة واحدة داخل التطبيق وتُتحقق بصمتها."])
        existing = release_assets(args.repo, MODELS_TAG)
        prev_hashes = {}
        if os.path.isfile("updates/latest.json"):
            try:
                prev = json.load(open("updates/latest.json", encoding="utf-8"))
                prev_hashes = {p["id"]: p["sha256"] for p in prev.get("packs", [])}
            except Exception:
                pass
        for p in packs:
            if p["_asset"] in existing and prev_hashes.get(p["id"]) == p["sha256"]:
                print(f"حزمة ثابتة، تخطي الرفع: {p['id']}")
                continue
            run(["gh", "release", "upload", MODELS_TAG, p["_local"],
                 "--repo", args.repo, "--clobber"])

    if args.models_only:
        for p in packs:
            print(p["id"], p["size"], p["sha256"], p["url"])
        if not args.dry_run:
            upload_packs()
        return

    manifest = {
        "version": args.version,
        "build": args.build,
        "notesAr": args.note or [f"تحديث نقاء {args.version}"],
        "apk": {
            "url": f"{base}/{tag}/{apk_asset}",
            "size": os.path.getsize(args.apk),
            "sha256": sha256_of(args.apk),
        },
        "packs": [{k: v for k, v in p.items() if not k.startswith("_")} for p in packs],
    }
    print(json.dumps(manifest, ensure_ascii=False, indent=2))
    total_first = manifest["apk"]["size"] + sum(
        p["size"] for p in packs if p["required"])
    optional = sum(p["size"] for p in packs if not p["required"])
    print(f"تنزيل أول مرة (لازم): {total_first/1048576:.1f} MiB | "
          f"اختياري عند الحاجة: {optional/1048576:.1f} MiB | "
          f"تحديث تطبيق فقط (نماذج ثابتة): {manifest['apk']['size']/1048576:.1f} MiB")

    if args.dry_run:
        print("dry-run: لم يُرفع شيء ولم يُكتب manifest.")
        return

    # 1) حزم النماذج على إصدار ثابت: تُرفع الناقصة/المتغيّرة فقط.
    upload_packs()

    # 2) إصدار التطبيق والـAPK الصغير.
    if not release_exists(args.repo, tag):
        run(["gh", "release", "create", tag, "--repo", args.repo,
             "--title", f"نقاء {args.version}",
             "--notes", "\n".join(f"- {n}" for n in manifest["notesAr"])])
    # اسم الأصل ثابت في الرابط: نرفع نسخة بهذا الاسم.
    staged = os.path.join(os.path.dirname(os.path.abspath(args.apk)), apk_asset)
    if os.path.abspath(args.apk) != staged:
        import shutil
        shutil.copyfile(args.apk, staged)
    run(["gh", "release", "upload", tag, staged, "--repo", args.repo, "--clobber"])

    # 3) الـmanifest أخيرًا: دفعه هو ما يُظهر الدايلوج عند المستخدمين.
    os.makedirs("updates", exist_ok=True)
    with open("updates/latest.json", "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print("كُتب updates/latest.json")
    if not args.no_push:
        run(["git", "add", "updates/latest.json"])
        run(["git", "commit", "-m", f"نشر تحديث نقاء {args.version} (build {args.build})"])
        run(["git", "push", "origin", "HEAD:main"])
        print("دُفع الـmanifest: سيظهر دايلوج التحديث عند فتح التطبيق.")
    else:
        print("--no-push: ادفع updates/latest.json بنفسك حين تجهز الأصول.")


if __name__ == "__main__":
    main()
