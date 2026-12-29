import 'package:flutter_test/flutter_test.dart';
import 'package:naqaa/update/update_manager.dart';

UpdateManifest manifest({int build = 3, String vocSha = 'aaa'}) {
  return UpdateManifest(
    version: '1.2.0',
    build: build,
    notesAr: const ['جديد'],
    apk: const ApkSpec(url: 'https://example.invalid/app.apk', size: 70000000, sha256: 'apk'),
    packs: [
      PackSpec(id: 'model-voc-ft', fileName: 'voc_ft.onnx', version: 1, size: 66762795, sha256: vocSha, url: 'u1'),
      const PackSpec(id: 'model-mdx-9703', fileName: 'mdx_9703.onnx', version: 1, size: 29704740, sha256: 'bbb', url: 'u2'),
    ],
  );
}

void main() {
  test('تحديث تطبيق فقط: النماذج الثابتة لا تُنزَّل', () {
    final plan = computePlan(
      manifest: manifest(),
      currentBuild: 2,
      localPackSha256: {'model-voc-ft': 'aaa', 'model-mdx-9703': 'bbb'},
    );
    expect(plan.apkNeeded, isTrue);
    expect(plan.packsToDownload, isEmpty);
    expect(plan.totalBytes, 70000000);
  });

  test('نموذج واحد تغيّر: يُنزَّل وحده مع الـAPK', () {
    final plan = computePlan(
      manifest: manifest(vocSha: 'ccc'),
      currentBuild: 2,
      localPackSha256: {'model-voc-ft': 'aaa', 'model-mdx-9703': 'bbb'},
    );
    expect(plan.packsToDownload.map((p) => p.id), ['model-voc-ft']);
    expect(plan.totalBytes, 70000000 + 66762795);
  });

  test('لا جديد: لا دايلوج', () {
    final plan = computePlan(
      manifest: manifest(build: 2),
      currentBuild: 2,
      localPackSha256: {'model-voc-ft': 'aaa', 'model-mdx-9703': 'bbb'},
    );
    expect(plan.hasUpdate, isFalse);
  });

  test('حزمة فقط دون APK أحدث', () {
    final plan = computePlan(
      manifest: manifest(build: 2, vocSha: 'ccc'),
      currentBuild: 2,
      localPackSha256: {'model-voc-ft': 'aaa', 'model-mdx-9703': 'bbb'},
    );
    expect(plan.apkNeeded, isFalse);
    expect(plan.totalBytes, 66762795);
  });

  test('حزمة Inst_HQ_4 الاختيارية لا تدخل خطة التحديث الإجبارية', () {
    final m = UpdateManifest(
      version: '1.2.0',
      build: 3,
      notesAr: const [],
      apk: null,
      packs: [
        ...manifest().packs,
        const PackSpec(
          id: kPackInstHq4,
          fileName: 'inst_hq4.onnx',
          version: 1,
          size: 59074342,
          sha256: 'hq4',
          url: 'u3',
          required: false,
        ),
      ],
    );
    // HQ_4 غائب محليًا لكنه اختياري: لا تحديث إجباري بسببه.
    final plan = computePlan(
      manifest: m,
      currentBuild: 3,
      localPackSha256: {'model-voc-ft': 'aaa', 'model-mdx-9703': 'bbb'},
    );
    expect(plan.hasUpdate, isFalse);
    expect(plan.packsToDownload, isEmpty);
  });

  test('حزمة Inst_HQ_4 المدمجة: اختيارية وببصمة وحجم النموذج الفعلي', () {
    final hq4 = kBundledPacks.singleWhere((p) => p.id == kPackInstHq4);
    expect(hq4.required, isFalse);
    expect(hq4.fileName, 'inst_hq4.onnx');
    expect(hq4.size, 59074342);
    expect(
      hq4.sha256,
      '3c4b5b9b05090fdf238f38ba5046813982d50e2a652e9cb3324ea79720c3c9c8',
    );
    expect(hq4.url, contains('models-v1/UVR-MDX-NET-Inst_HQ_4.onnx'));
    // اللازمان يبقيان لازمين.
    expect(
      kBundledPacks.where((p) => p.required).map((p) => p.id),
      containsAll([kPackVocFt, kPackMdx9703]),
    );
  });

  test('تنسيق الأحجام بالعربية', () {
    expect(fmtBytes(70000000), contains('ميجابايت'));
    expect(fmtBytes(512), contains('بايت'));
  });
}
