import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

/// قنوات المحرك الأصلي (Kotlin).
const engineChannel = MethodChannel('com.naqaa.app/engine');
const progressChannel = EventChannel('com.naqaa.app/progress');

Stream<dynamic>? _progressEvents;

/// بث تقدم واحد مشترك بين الرئيسية والاستوديو (اشتراك منصة واحد).
Stream<dynamic> get progressEvents =>
    _progressEvents ??= progressChannel.receiveBroadcastStream();

/// إصدار وصفة الفصل. أي تغيير في النماذج/البوابة/المعالجة يرفع هذا
/// الرقم، فلا تُفتح نتائج قديمة من الكاش على أنها بالوصفة الجديدة.
/// v2: وصفة دقة المهرجانات (n_fft رسمي لكل نموذج + تعويضات UVR +
/// دمج نشاط Inst_HQ_4 في الطبقة الكاملة + بوابة c=0.02).
const kRecipeVersion = 'v2';

String fmtTime(int ms) {
  final s = (ms / 1000).floor();
  final m = s ~/ 60;
  final r = s % 60;
  return '$m:${r.toString().padLeft(2, '0')}';
}

String fmtEta(int seconds) {
  if (seconds < 60) return 'حوالي $seconds ثانية';
  final m = seconds ~/ 60;
  final s = seconds % 60;
  return s == 0 ? 'حوالي $m دقيقة' : 'حوالي $m دقيقة و$s ثانية';
}

String fmtBytes(int bytes) {
  if (bytes < 1024) return '$bytes بايت';
  if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(0)} ك.ب';
  if (bytes < 1024 * 1024 * 1024) {
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} م.ب';
  }
  return '${(bytes / (1024 * 1024 * 1024)).toStringAsFixed(2)} ج.ب';
}

/// عمل محفوظ في المكتبة: ناتجا الفصل + الموجات + البيانات الوصفية،
/// و(للأعمال الجديدة) الملف الأصلي وبصمته لفتح فوري دون إعادة معالجة.
class Job {
  Job({
    required this.id,
    required this.title,
    required this.vocalsPath,
    required this.musicPath,
    required this.durationMs,
    required this.peaksVocals,
    required this.peaksMusic,
    required this.modelUsed,
    required this.createdAt,
    this.karaokePath,
    this.contentHash,
    this.recipeVersion,
    this.kind = 'audio',
    this.sourcePath,
    this.thumbnailPath,
    this.trimStartMs = 0,
    this.trimEndMs = -1,
    this.sourceDurationMs = 0,
    this.musicGain = 1.0,
    this.vocalGain = 0.0,
    this.lastPositionMs = 0,
    DateTime? lastOpenedAt,
  }) : lastOpenedAt = lastOpenedAt ?? createdAt;

  final String id;
  String title;
  final String vocalsPath;
  final String musicPath;
  final int durationMs;
  final List<double> peaksVocals;
  final List<double> peaksMusic;
  final String modelUsed;
  final DateTime createdAt;
  String? karaokePath;

  /// بصمة SHA-256 لمحتوى الملف الأصلي (null للأعمال القديمة قبل الكاش).
  final String? contentHash;
  final String? recipeVersion;

  /// 'audio' أو 'video'.
  final String kind;

  /// الملف الأصلي المحفوظ داخل مجلد العمل (لازم لتصدير الفيديو/إعادة الفصل).
  final String? sourcePath;
  final String? thumbnailPath;
  final int trimStartMs;
  final int trimEndMs;
  final int sourceDurationMs;

  /// مواضع المنزلقات وموضع التشغيل محفوظة لكل عمل.
  double musicGain;
  double vocalGain;
  int lastPositionMs;
  DateTime lastOpenedAt;

  bool get isVideo => kind == 'video';
  bool get isTrimmed => trimStartMs > 0 || trimEndMs > 0;
  bool get hasSource => sourcePath != null && File(sourcePath!).existsSync();
  Directory get dir => File(musicPath).parent;

  /// حجم مجلد العمل كاملًا على القرص (المساران + الأصلي + المصغرة).
  int get sizeBytes {
    var total = 0;
    try {
      for (final e in dir.listSync(recursive: true)) {
        if (e is File) total += e.lengthSync();
      }
    } catch (_) {}
    return total;
  }

  Map<String, dynamic> toJson() => {
    'id': id,
    'title': title,
    'vocalsPath': vocalsPath,
    'musicPath': musicPath,
    'durationMs': durationMs,
    'peaksVocals': peaksVocals,
    'peaksMusic': peaksMusic,
    'modelUsed': modelUsed,
    'createdAt': createdAt.toIso8601String(),
    'karaokePath': karaokePath,
    'contentHash': contentHash,
    'recipeVersion': recipeVersion,
    'kind': kind,
    'sourcePath': sourcePath,
    'thumbnailPath': thumbnailPath,
    'trimStartMs': trimStartMs,
    'trimEndMs': trimEndMs,
    'sourceDurationMs': sourceDurationMs,
    'musicGain': musicGain,
    'vocalGain': vocalGain,
    'lastPositionMs': lastPositionMs,
    'lastOpenedAt': lastOpenedAt.toIso8601String(),
  };

  factory Job.fromJson(Map<String, dynamic> j) => Job(
    id: j['id'] as String,
    title: j['title'] as String? ?? 'عمل محفوظ',
    vocalsPath: j['vocalsPath'] as String,
    musicPath: j['musicPath'] as String,
    durationMs: (j['durationMs'] as num?)?.toInt() ?? 0,
    peaksVocals: ((j['peaksVocals'] as List?) ?? const [])
        .map((e) => (e as num).toDouble())
        .toList(),
    peaksMusic: ((j['peaksMusic'] as List?) ?? const [])
        .map((e) => (e as num).toDouble())
        .toList(),
    modelUsed: j['modelUsed'] as String? ?? '',
    createdAt:
        DateTime.tryParse(j['createdAt'] as String? ?? '') ?? DateTime.now(),
    karaokePath: j['karaokePath'] as String?,
    contentHash: j['contentHash'] as String?,
    recipeVersion: j['recipeVersion'] as String?,
    kind: j['kind'] as String? ?? 'audio',
    sourcePath: j['sourcePath'] as String?,
    thumbnailPath: j['thumbnailPath'] as String?,
    trimStartMs: (j['trimStartMs'] as num?)?.toInt() ?? 0,
    trimEndMs: (j['trimEndMs'] as num?)?.toInt() ?? -1,
    sourceDurationMs: (j['sourceDurationMs'] as num?)?.toInt() ?? 0,
    musicGain: (j['musicGain'] as num?)?.toDouble() ?? 1.0,
    vocalGain: (j['vocalGain'] as num?)?.toDouble() ?? 0.0,
    lastPositionMs: (j['lastPositionMs'] as num?)?.toInt() ?? 0,
    lastOpenedAt: DateTime.tryParse(j['lastOpenedAt'] as String? ?? ''),
  );

  /// إعادة بناء المسارات من مجلد العمل الفعلي (لو تغيّر مسار التخزين).
  Job repairedIn(Directory workDir) {
    String fix(String? path, String fallbackName) {
      if (path != null && File(path).existsSync()) return path;
      final candidate =
          '${workDir.path}/${path?.split('/').last ?? fallbackName}';
      return candidate;
    }

    return Job(
      id: id,
      title: title,
      vocalsPath: fix(vocalsPath, 'vocals.wav'),
      musicPath: fix(musicPath, 'music.wav'),
      durationMs: durationMs,
      peaksVocals: peaksVocals,
      peaksMusic: peaksMusic,
      modelUsed: modelUsed,
      createdAt: createdAt,
      karaokePath: karaokePath,
      contentHash: contentHash,
      recipeVersion: recipeVersion,
      kind: kind,
      sourcePath: sourcePath == null ? null : fix(sourcePath, 'source'),
      thumbnailPath: thumbnailPath == null
          ? null
          : fix(thumbnailPath, 'thumb.jpg'),
      trimStartMs: trimStartMs,
      trimEndMs: trimEndMs,
      sourceDurationMs: sourceDurationMs,
      musicGain: musicGain,
      vocalGain: vocalGain,
      lastPositionMs: lastPositionMs,
      lastOpenedAt: lastOpenedAt,
    );
  }
}

/// مفتاح مجلد الكاش: إصدار الوصفة + بصمة المحتوى + نطاق القصّ.
/// نفس الملف الكامل دائمًا ينتج نفس المجلد، فيُفتح فورًا دون معالجة.
String cacheDirName(String hash, int trimStartMs, int trimEndMs) =>
    '${kRecipeVersion}_${hash}_${trimStartMs}_$trimEndMs';

/// مخزن المكتبة الدائم.
///
/// الحفظ مزدوج: `jobs.json` (ذري: ملف مؤقت ثم إعادة تسمية) و`meta.json`
/// داخل مجلد كل عمل. عند التحميل تُدمج القائمتان، فلو فُقد jobs.json
/// تُستعاد المكتبة من مجلدات الأعمال نفسها. الخروج/الدخول لا يفقد شيئًا
/// لأن كل شيء في مجلد مستندات التطبيق الدائم، لا في الكاش المؤقت.
class JobStore {
  Future<Directory> worksRoot() async {
    final docs = await getApplicationDocumentsDirectory();
    final dir = Directory('${docs.path}/works');
    await dir.create(recursive: true);
    return dir;
  }

  Future<File> _jobsFile() async {
    final docs = await getApplicationDocumentsDirectory();
    return File('${docs.path}/jobs.json');
  }

  /// تحميل المكتبة. [cleanupIncomplete] يحذف مجلدات فصل لم يكتمل
  /// (أُلغي أو أُغلق التطبيق أثناءه) حتى لا تظهر أعمال نصف مكتوبة.
  Future<List<Job>> load({bool cleanupIncomplete = false}) async {
    final byId = <String, Job>{};

    // 1) jobs.json (يدعم صيغة القائمة القديمة وصيغة {version, jobs})
    try {
      final f = await _jobsFile();
      if (await f.exists()) {
        final decoded = jsonDecode(await f.readAsString());
        final list = decoded is List
            ? decoded
            : (decoded as Map<String, dynamic>)['jobs'] as List? ?? const [];
        for (final e in list) {
          try {
            final job = Job.fromJson(e as Map<String, dynamic>);
            byId[job.id] = job;
          } catch (_) {}
        }
      }
    } catch (_) {}

    // 2) مسح مجلدات الأعمال: استعادة ما ليس في jobs.json + إصلاح المسارات
    try {
      final root = await worksRoot();
      for (final entity in root.listSync()) {
        if (entity is! Directory) continue;
        final meta = File('${entity.path}/meta.json');
        if (!meta.existsSync()) {
          if (cleanupIncomplete) {
            try {
              await entity.delete(recursive: true);
            } catch (_) {}
          }
          continue;
        }
        try {
          final job = Job.fromJson(
            jsonDecode(await meta.readAsString()) as Map<String, dynamic>,
          ).repairedIn(entity);
          byId.putIfAbsent(job.id, () => job);
        } catch (_) {}
      }
    } catch (_) {}

    final jobs =
        byId.values
            .where(
              (j) =>
                  File(j.musicPath).existsSync() &&
                  File(j.vocalsPath).existsSync(),
            )
            .toList()
          ..sort((a, b) => b.lastOpenedAt.compareTo(a.lastOpenedAt));
    return jobs;
  }

  /// حفظ ذري للمكتبة + meta.json داخل مجلد كل عمل له بصمة.
  Future<void> save(List<Job> jobs) async {
    final f = await _jobsFile();
    final tmp = File('${f.path}.tmp');
    await tmp.writeAsString(
      jsonEncode({'version': 2, 'jobs': jobs.map((j) => j.toJson()).toList()}),
      flush: true,
    );
    await tmp.rename(f.path);
    for (final job in jobs) {
      if (job.contentHash == null) continue;
      try {
        final meta = File('${job.dir.path}/meta.json');
        final metaTmp = File('${meta.path}.tmp');
        await metaTmp.writeAsString(jsonEncode(job.toJson()), flush: true);
        await metaTmp.rename(meta.path);
      } catch (_) {}
    }
  }

  /// بحث الكاش: عمل بنفس البصمة والوصفة ونطاق القصّ وملفاته موجودة.
  Job? findCached(
    List<Job> jobs,
    String hash, {
    int trimStartMs = 0,
    int trimEndMs = -1,
  }) {
    for (final job in jobs) {
      if (job.contentHash == hash &&
          job.recipeVersion == kRecipeVersion &&
          job.trimStartMs == trimStartMs &&
          job.trimEndMs == trimEndMs &&
          File(job.musicPath).existsSync() &&
          File(job.vocalsPath).existsSync()) {
        return job;
      }
    }
    return null;
  }

  Future<void> deleteJob(Job job) async {
    try {
      await job.dir.delete(recursive: true);
    } catch (_) {}
  }

  Future<void> deleteAll(List<Job> jobs) async {
    for (final job in jobs) {
      await deleteJob(job);
    }
    // مجلدات يتيمة/ناقصة أيضًا
    try {
      final root = await worksRoot();
      for (final entity in root.listSync()) {
        try {
          await entity.delete(recursive: true);
        } catch (_) {}
      }
    } catch (_) {}
  }
}
