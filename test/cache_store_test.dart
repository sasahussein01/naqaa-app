import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:naqaa/job_store.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  late Directory docs;
  late JobStore store;

  Job makeJob(Directory workDir, {String hash = 'abc123'}) {
    File('${workDir.path}/vocals.wav').writeAsBytesSync(List.filled(100, 1));
    File('${workDir.path}/music.wav').writeAsBytesSync(List.filled(200, 2));
    File('${workDir.path}/source.mp4').writeAsBytesSync(List.filled(300, 3));
    return Job(
      id: cacheDirName(hash, 0, -1),
      title: 'أغنية اختبار',
      vocalsPath: '${workDir.path}/vocals.wav',
      musicPath: '${workDir.path}/music.wav',
      durationMs: 60000,
      peaksVocals: const [0.1, 0.5],
      peaksMusic: const [0.2, 0.9],
      modelUsed: 'voc_ft',
      createdAt: DateTime(2026, 1, 1),
      contentHash: hash,
      recipeVersion: kRecipeVersion,
      kind: 'video',
      sourcePath: '${workDir.path}/source.mp4',
      musicGain: 0.8,
      vocalGain: 0.25,
      lastPositionMs: 12345,
    );
  }

  setUp(() async {
    docs = await Directory.systemTemp.createTemp('naqaa_test_');
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
          const MethodChannel('plugins.flutter.io/path_provider'),
          (call) async => docs.path,
        );
    store = JobStore();
  });

  tearDown(() async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
          const MethodChannel('plugins.flutter.io/path_provider'),
          null,
        );
    await docs.delete(recursive: true);
  });

  test('حفظ ثم تحميل: العمل والمنزلقات والموضع يبقون', () async {
    final root = await store.worksRoot();
    final workDir = Directory('${root.path}/${cacheDirName('abc123', 0, -1)}')
      ..createSync(recursive: true);
    final job = makeJob(workDir);
    await store.save([job]);

    final loaded = await store.load();
    expect(loaded, hasLength(1));
    expect(loaded.single.title, 'أغنية اختبار');
    expect(loaded.single.musicGain, 0.8);
    expect(loaded.single.vocalGain, 0.25);
    expect(loaded.single.lastPositionMs, 12345);
    expect(loaded.single.sizeBytes, greaterThanOrEqualTo(600));
  });

  test('بحث الكاش بالبصمة والوصفة والقصّ', () async {
    final root = await store.worksRoot();
    final workDir = Directory('${root.path}/${cacheDirName('abc123', 0, -1)}')
      ..createSync(recursive: true);
    final job = makeJob(workDir);
    expect(store.findCached([job], 'abc123')?.id, job.id);
    expect(store.findCached([job], 'other'), isNull);
    expect(
      store.findCached([job], 'abc123', trimStartMs: 5000, trimEndMs: 20000),
      isNull,
    );
  });

  test('استعادة المكتبة من meta.json لو فُقد jobs.json', () async {
    final root = await store.worksRoot();
    final workDir = Directory('${root.path}/${cacheDirName('abc123', 0, -1)}')
      ..createSync(recursive: true);
    await store.save([makeJob(workDir)]);
    await File('${docs.path}/jobs.json').delete();

    final loaded = await store.load();
    expect(loaded, hasLength(1));
    expect(loaded.single.contentHash, 'abc123');
  });

  test('تنظيف مجلد فصل ناقص دون لمس الأعمال المكتملة', () async {
    final root = await store.worksRoot();
    final workDir = Directory('${root.path}/${cacheDirName('abc123', 0, -1)}')
      ..createSync(recursive: true);
    await store.save([makeJob(workDir)]);
    final incomplete = Directory('${root.path}/v1_deadbeef_0_-1')
      ..createSync(recursive: true);
    File('${incomplete.path}/vocals.wav').writeAsBytesSync([1, 2, 3]);

    final loaded = await store.load(cleanupIncomplete: true);
    expect(loaded, hasLength(1));
    expect(incomplete.existsSync(), isFalse);
    expect(workDir.existsSync(), isTrue);
  });

  test('صيغة jobs.json القديمة (قائمة) تُقرأ', () async {
    final legacyDir = Directory('${docs.path}/jobs/123')
      ..createSync(recursive: true);
    File('${legacyDir.path}/vocals.wav').writeAsBytesSync([0]);
    File('${legacyDir.path}/music.wav').writeAsBytesSync([0]);
    await File('${docs.path}/jobs.json').writeAsString(
      jsonEncode([
        {
          'id': '123',
          'title': 'عمل قديم',
          'vocalsPath': '${legacyDir.path}/vocals.wav',
          'musicPath': '${legacyDir.path}/music.wav',
          'durationMs': 30000,
          'peaksVocals': [0.5],
          'peaksMusic': [0.5],
          'modelUsed': '9703',
          'createdAt': '2026-01-01T00:00:00.000',
          'karaokePath': null,
        },
      ]),
    );

    final loaded = await store.load();
    expect(loaded, hasLength(1));
    expect(loaded.single.title, 'عمل قديم');
    expect(loaded.single.contentHash, isNull);
  });
}
