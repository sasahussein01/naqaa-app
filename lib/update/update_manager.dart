/// نظام التحديث الذكي لنقاء.
///
/// الخادم = مستودع GitHub العام نفسه (لا خادم منفصل):
///  * ملف manifest صغير برابط خام ثابت: [kManifestUrl]
///  * الحزم الثقيلة (النماذج) والـAPK الصغير على GitHub Releases.
///
/// عند فتح التطبيق يُجلب الـmanifest؛ إن وُجد إصدار أحدث أو حزمة تغيّرت
/// يظهر دايلوج عربي يعرض الجديد وحجم التنزيل الفعلي فقط (الدلتا)،
/// ولا يُنزَّل إلا ما تغيّر. كل ملف يُتحقق من بصمته SHA-256 قبل تفعيله،
/// والنسخة القديمة تظل تعمل عند أي فشل (رجوع آمن). بعد أول تنزيل
/// للنماذج يعمل التطبيق كاملًا دون إنترنت.
library;

import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';
// Material من sukoon_ui نفسها (لا flutter/material): دايلوجات التحديث
// تحتاج MaterialLocalizations التي يوفرها SukoonApp من المكتبة،
// واستيراد Material الأصلية كان يرمي Null check عند أول showDialog.
import 'package:sukoon_ui/sukoon_ui.dart';

/// رابط خادم التحديث الثابت (manifest على فرع main في مستودع التطبيق).
const String kManifestUrl = String.fromEnvironment(
  'NAQAA_MANIFEST_URL',
  defaultValue:
      'https://raw.githubusercontent.com/sasahussein01/naqaa-app/main/updates/latest.json',
);

const _updateChannel = MethodChannel('com.naqaa.app/update');

/// معرّفات حزم النماذج الثابتة (لا تتغير أبدًا؛ التطبيق يعتمد عليها).
const String kPackVocFt = 'model-voc-ft';
const String kPackMdx9703 = 'model-mdx-9703';

/// نموذج الموسيقى Inst_HQ_4 للطبقة الكاملة (دمج نشاط). حزمة اختيارية:
/// تُنزَّل مرة واحدة عند الحاجة قبل الفصل، وغيابها أو فشل تنزيلها لا
/// يكسر شيئًا — يعمل الفصل بالطبقة المتوسطة (Voc_FT وحده).
const String kPackInstHq4 = 'model-inst-hq4';

// ---------------------------------------------------------------------------
// نماذج البيانات
// ---------------------------------------------------------------------------

class PackSpec {
  const PackSpec({
    required this.id,
    required this.fileName,
    required this.version,
    required this.size,
    required this.sha256,
    required this.url,
    this.required = true,
  });

  final String id;
  final String fileName;
  final int version;
  final int size;
  final String sha256;
  final String url;
  final bool required;

  factory PackSpec.fromJson(Map<String, dynamic> j) => PackSpec(
        id: j['id'] as String,
        fileName: j['fileName'] as String,
        version: (j['version'] as num).toInt(),
        size: (j['size'] as num).toInt(),
        sha256: (j['sha256'] as String).toLowerCase(),
        url: j['url'] as String,
        required: j['required'] as bool? ?? true,
      );

  Map<String, dynamic> toJson() => {
        'id': id,
        'fileName': fileName,
        'version': version,
        'size': size,
        'sha256': sha256,
        'url': url,
        'required': required,
      };
}

class ApkSpec {
  const ApkSpec({required this.url, required this.size, required this.sha256});
  final String url;
  final int size;
  final String sha256;

  factory ApkSpec.fromJson(Map<String, dynamic> j) => ApkSpec(
        url: j['url'] as String,
        size: (j['size'] as num).toInt(),
        sha256: (j['sha256'] as String).toLowerCase(),
      );
}

class UpdateManifest {
  const UpdateManifest({
    required this.version,
    required this.build,
    required this.notesAr,
    required this.apk,
    required this.packs,
  });

  final String version;
  final int build;
  final List<String> notesAr;
  final ApkSpec? apk;
  final List<PackSpec> packs;

  factory UpdateManifest.fromJson(Map<String, dynamic> j) => UpdateManifest(
        version: j['version'] as String,
        build: (j['build'] as num).toInt(),
        notesAr: ((j['notesAr'] as List?) ?? const [])
            .map((e) => e.toString())
            .toList(),
        apk: j['apk'] == null
            ? null
            : ApkSpec.fromJson(j['apk'] as Map<String, dynamic>),
        packs: ((j['packs'] as List?) ?? const [])
            .map((e) => PackSpec.fromJson(e as Map<String, dynamic>))
            .toList(),
      );
}

/// ما سيُنزَّل فعليًا: APK جديد (إن وُجد) + الحزم المتغيّرة/الناقصة فقط.
class UpdatePlan {
  const UpdatePlan({
    required this.manifest,
    required this.apkNeeded,
    required this.packsToDownload,
  });

  final UpdateManifest manifest;
  final bool apkNeeded;
  final List<PackSpec> packsToDownload;

  int get packsBytes => packsToDownload.fold(0, (s, p) => s + p.size);
  int get apkBytes => apkNeeded ? (manifest.apk?.size ?? 0) : 0;
  int get totalBytes => packsBytes + apkBytes;
  bool get hasUpdate => apkNeeded || packsToDownload.isNotEmpty;
}

/// حساب الدلتا (دالة نقية قابلة للاختبار): الحزمة تُنزَّل فقط إن لم تكن
/// موجودة محليًا بنفس البصمة، والـAPK فقط إن كان البناء أحدث.
UpdatePlan computePlan({
  required UpdateManifest manifest,
  required int currentBuild,
  required Map<String, String> localPackSha256,
}) {
  final packs = manifest.packs
      .where((p) => p.required && localPackSha256[p.id] != p.sha256)
      .toList();
  return UpdatePlan(
    manifest: manifest,
    apkNeeded: manifest.build > currentBuild && manifest.apk != null,
    packsToDownload: packs,
  );
}

String fmtBytes(int bytes) {
  if (bytes < 1024) return '$bytes بايت';
  if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(0)} كيلوبايت';
  final mb = bytes / (1024 * 1024);
  return '${mb >= 100 ? mb.toStringAsFixed(0) : mb.toStringAsFixed(1)} ميجابايت';
}

/// الحزم المدمجة كاحتياط: تتيح تنزيل النماذج أول مرة حتى لو تعذّر جلب
/// الـmanifest. تُحدَّث بصماتها مع كل نموذج جديد (انظر tools/publish_release.py).
const List<PackSpec> kBundledPacks = [
  PackSpec(
    id: 'model-voc-ft',
    fileName: 'voc_ft.onnx',
    version: 1,
    size: 66762490,
    sha256:
        '534b2070fcc7df514b13ef660dc8cbb328679c2374d04354a5c42bb14ecce111',
    url:
        'https://github.com/sasahussein01/naqaa-app/releases/download/models-v1/UVR-MDX-NET-Voc_FT.onnx',
  ),
  PackSpec(
    id: 'model-mdx-9703',
    fileName: 'mdx_9703.onnx',
    version: 1,
    size: 29704436,
    sha256:
        '229ad3bb96a037e89d8ed86732d6d3675856e6a07c3e3f02896eac01ec7ee4be',
    url:
        'https://github.com/sasahussein01/naqaa-app/releases/download/models-v1/UVR_MDXNET_1_9703.onnx',
  ),
  // اختياري (required: false): لا يدخل خطة التحديث الإجبارية، ويُنزَّل
  // عند الحاجة قبل الفصل فقط. ليس داخل الـAPK أبدًا.
  PackSpec(
    id: kPackInstHq4,
    fileName: 'inst_hq4.onnx',
    version: 1,
    size: 59074342,
    sha256:
        '3c4b5b9b05090fdf238f38ba5046813982d50e2a652e9cb3324ea79720c3c9c8',
    url:
        'https://github.com/sasahussein01/naqaa-app/releases/download/models-v1/UVR-MDX-NET-Inst_HQ_4.onnx',
    required: false,
  ),
];

class DownloadCancelled implements Exception {
  @override
  String toString() => 'أُلغي التنزيل';
}

class HashMismatch implements Exception {
  HashMismatch(this.fileName);
  final String fileName;
  @override
  String toString() => 'بصمة الملف $fileName غير مطابقة، رُفض ولم يُفعَّل';
}

// ---------------------------------------------------------------------------
// المدير
// ---------------------------------------------------------------------------

class UpdateManager {
  UpdateManager._();
  static final UpdateManager instance = UpdateManager._();

  bool _checking = false;
  bool _cancelRequested = false;
  HttpClient? _activeClient;

  Future<Directory> _docs() => getApplicationDocumentsDirectory();

  Future<Directory> _packsDir() async {
    final dir = Directory('${(await _docs()).path}/packs');
    await dir.create(recursive: true);
    return dir;
  }

  // --- حالة الحزم المحلية -------------------------------------------------

  Future<Map<String, dynamic>> _readState() async {
    try {
      final f = File('${(await _docs()).path}/update_state.json');
      if (await f.exists()) {
        return jsonDecode(await f.readAsString()) as Map<String, dynamic>;
      }
    } catch (_) {}
    return {};
  }

  Future<void> _writeState(Map<String, dynamic> state) async {
    final f = File('${(await _docs()).path}/update_state.json');
    await f.writeAsString(jsonEncode(state), flush: true);
  }

  Future<String> _sha256Of(File file) async {
    final digest = await sha256.bind(file.openRead()).first;
    return digest.toString();
  }

  /// بصمات الحزم الموجودة فعليًا على الجهاز. يعتمد على الحالة المحفوظة
  /// عند التفعيل (بعد تحقق كامل)، ويتحقق من الحجم؛ ويرحّل نماذج
  /// الإصدار 1.0.0 القديمة (docs/models) دون إعادة تنزيل إن طابقت البصمة.
  Future<Map<String, String>> localPackHashes(List<PackSpec> specs) async {
    final state = await _readState();
    final saved = (state['packs'] as Map?)?.cast<String, dynamic>() ?? {};
    final dir = await _packsDir();
    final result = <String, String>{};
    var stateDirty = false;

    for (final spec in specs) {
      final file = File('${dir.path}/${spec.fileName}');
      final entry = saved[spec.id] as Map<String, dynamic>?;
      if (await file.exists() && await file.length() == spec.size) {
        if (entry != null && entry['sha256'] == spec.sha256) {
          result[spec.id] = spec.sha256;
          continue;
        }
        // ملف بالحجم الصحيح بلا حالة موثوقة: تحقق كامل مرة واحدة.
        if (await _sha256Of(file) == spec.sha256) {
          result[spec.id] = spec.sha256;
          saved[spec.id] = {'version': spec.version, 'sha256': spec.sha256};
          stateDirty = true;
          continue;
        }
      }
      // ترحيل من 1.0.0: النماذج كانت تُنسخ إلى docs/models بنفس الأسماء.
      final legacy = File('${(await _docs()).path}/models/${spec.fileName}');
      if (await legacy.exists() &&
          await legacy.length() == spec.size &&
          await _sha256Of(legacy) == spec.sha256) {
        await legacy.copy(file.path);
        result[spec.id] = spec.sha256;
        saved[spec.id] = {'version': spec.version, 'sha256': spec.sha256};
        stateDirty = true;
      }
    }
    if (stateDirty) {
      state['packs'] = saved;
      await _writeState(state);
    }
    return result;
  }

  // --- جلب الـmanifest ----------------------------------------------------

  Future<UpdateManifest?> fetchManifest() async {
    final client = HttpClient()..connectionTimeout = const Duration(seconds: 8);
    try {
      final req = await client.getUrl(Uri.parse(kManifestUrl));
      req.headers.set(HttpHeaders.cacheControlHeader, 'no-cache');
      req.headers.set(HttpHeaders.userAgentHeader, 'Naqaa-Updater');
      final res = await req.close().timeout(const Duration(seconds: 12));
      if (res.statusCode != 200) return null;
      final body = await res.transform(utf8.decoder).join();
      return UpdateManifest.fromJson(jsonDecode(body) as Map<String, dynamic>);
    } catch (_) {
      return null; // دون إنترنت: صمت، والتطبيق يعمل بما لديه.
    } finally {
      client.close(force: true);
    }
  }

  Future<int> currentBuild() async {
    try {
      final info =
          await _updateChannel.invokeMapMethod<String, dynamic>('appInfo');
      return (info?['versionCode'] as num?)?.toInt() ?? 0;
    } catch (_) {
      return 0;
    }
  }

  // --- التنزيل القابل للاستئناف مع التحقق --------------------------------

  /// ينزّل [url] إلى [dest] عبر ملف .part مع استئناف (Range) وإعادة
  /// محاولة، ثم يتحقق من SHA-256 قبل الاستبدال الذري. عند الفشل أو
  /// الإلغاء يبقى الملف القديم كما هو (رجوع آمن)، ويبقى .part للاستئناف.
  Future<void> downloadVerified({
    required String url,
    required File dest,
    required int expectedSize,
    required String expectedSha256,
    void Function(int received, int total)? onProgress,
  }) async {
    await dest.parent.create(recursive: true);
    final part = File('${dest.path}.part');
    Object? lastError;

    for (var attempt = 0; attempt < 3; attempt++) {
      if (_cancelRequested) throw DownloadCancelled();
      try {
        await _downloadOnce(url, part, expectedSize, onProgress);
        break;
      } on DownloadCancelled {
        rethrow;
      } catch (e) {
        lastError = e;
        if (attempt == 2) rethrow;
        await Future<void>.delayed(Duration(seconds: 2 * (attempt + 1)));
      }
    }
    if (lastError != null && !await part.exists()) throw lastError;

    if (await part.length() != expectedSize ||
        await _sha256Of(part) != expectedSha256.toLowerCase()) {
      await part.delete().catchError((_) => part);
      throw HashMismatch(dest.path.split('/').last);
    }
    await part.rename(dest.path); // تفعيل ذري بعد التحقق فقط.
  }

  Future<void> _downloadOnce(
    String url,
    File part,
    int expectedSize,
    void Function(int received, int total)? onProgress,
  ) async {
    var have = await part.exists() ? await part.length() : 0;
    if (have > expectedSize) {
      await part.delete();
      have = 0;
    }
    if (have == expectedSize) {
      onProgress?.call(have, expectedSize);
      return;
    }
    final client = HttpClient()
      ..connectionTimeout = const Duration(seconds: 15);
    _activeClient = client;
    try {
      final req = await client.getUrl(Uri.parse(url));
      req.headers.set(HttpHeaders.userAgentHeader, 'Naqaa-Updater');
      if (have > 0) req.headers.set(HttpHeaders.rangeHeader, 'bytes=$have-');
      final res = await req.close();
      if (res.statusCode == 200) {
        have = 0; // الخادم تجاهل الاستئناف: ابدأ من الصفر.
      } else if (res.statusCode != 206) {
        throw HttpException('HTTP ${res.statusCode}');
      }
      final sink = part.openWrite(
          mode: have > 0 ? FileMode.append : FileMode.write);
      var received = have;
      try {
        await for (final chunk in res) {
          if (_cancelRequested) throw DownloadCancelled();
          sink.add(chunk);
          received += chunk.length;
          onProgress?.call(received, expectedSize);
        }
      } finally {
        await sink.flush();
        await sink.close();
      }
      if (received != expectedSize) {
        throw HttpException('تنزيل ناقص: $received من $expectedSize');
      }
    } finally {
      client.close(force: true);
      if (identical(_activeClient, client)) _activeClient = null;
    }
  }

  void cancelDownload() {
    _cancelRequested = true;
    _activeClient?.close(force: true);
  }

  // --- تنفيذ خطة تحديث ----------------------------------------------------

  /// ينزّل حزم الخطة ويفعّلها، ثم الـAPK إن لزم ويطلب تثبيته.
  /// يرمي عند الفشل دون المساس بالنسخة العاملة.
  Future<void> applyPlan(
    UpdatePlan plan, {
    void Function(String label, int received, int total)? onProgress,
  }) async {
    _cancelRequested = false;
    final dir = await _packsDir();
    final state = await _readState();
    final saved = (state['packs'] as Map?)?.cast<String, dynamic>() ?? {};
    var doneBytes = 0;

    for (final pack in plan.packsToDownload) {
      await downloadVerified(
        url: pack.url,
        dest: File('${dir.path}/${pack.fileName}'),
        expectedSize: pack.size,
        expectedSha256: pack.sha256,
        onProgress: (r, t) =>
            onProgress?.call('تنزيل ${pack.fileName}', doneBytes + r, plan.totalBytes),
      );
      saved[pack.id] = {'version': pack.version, 'sha256': pack.sha256};
      state['packs'] = saved;
      await _writeState(state);
      doneBytes += pack.size;
    }

    if (plan.apkNeeded) {
      final apk = plan.manifest.apk!;
      final dest = File(
          '${(await _docs()).path}/updates/naqaa-${plan.manifest.build}.apk');
      await downloadVerified(
        url: apk.url,
        dest: dest,
        expectedSize: apk.size,
        expectedSha256: apk.sha256,
        onProgress: (r, t) =>
            onProgress?.call('تنزيل التطبيق', doneBytes + r, plan.totalBytes),
      );
      debugPrint(
          'NAQAA_UPDATE_DOWNLOADED bytes=${apk.size} sha256=${apk.sha256}');
      final ok = await _updateChannel
          .invokeMethod<bool>('installApk', {'path': dest.path});
      if (ok != true) {
        throw StateError(
            'وافق على تثبيت التطبيقات من نقاء في الإعدادات، ثم اضغط تحديث مرة أخرى. الملف منزّل وجاهز ولن يُعاد تنزيله.');
      }
    }
  }

  // --- ضمان النماذج قبل الفصل (أول مرة / دون إنترنت) ----------------------

  /// يعيد مسارات النماذج جاهزة، أو null إن أُلغي/فشل تنزيل نموذج لازم.
  /// إن كانت النماذج موجودة لا يلمس الشبكة أصلًا (عمل كامل دون إنترنت).
  ///
  /// النموذجان اللازمان (Voc_FT و9703) شرط للفصل. نموذج الموسيقى
  /// Inst_HQ_4 اختياري للطبقة الكاملة: يُعرض تنزيله مرة واحدة عند
  /// الحاجة، وإن رفضه المستخدم أو فشل تنزيله غاب من الخريطة المعادة
  /// وعمل الفصل بالطبقة المتوسطة — دون أن يُسأل مجددًا لأسبوع.
  Future<Map<String, String>?> ensureModelsWithUi(BuildContext context) async {
    var specs = kBundledPacks;
    var hashes = await localPackHashes(specs);
    bool requiredReady() => specs
        .where((s) => s.required)
        .every((s) => hashes[s.id] == s.sha256);
    if (!requiredReady()) {
      // ناقص لازم: جرّب أحدث manifest، وإلا فالحزم المدمجة.
      final manifest = await fetchManifest();
      if (manifest != null &&
          manifest.packs.any((p) => p.id == kPackVocFt) &&
          manifest.packs.any((p) => p.id == kPackMdx9703)) {
        // حزم الـmanifest + أي حزمة مدمجة غير مذكورة فيه (مثل HQ_4
        // قبل أول نشر يذكره) حتى لا تضيع الطبقة الكاملة.
        final known = manifest.packs.map((p) => p.id).toSet();
        specs = [
          ...manifest.packs,
          ...kBundledPacks.where((p) => !known.contains(p.id)),
        ];
        hashes = await localPackHashes(specs);
      }
      final missing = specs
          .where((s) => s.required && hashes[s.id] != s.sha256)
          .toList();
      if (missing.isNotEmpty) {
        if (!context.mounted) return null;
        final total = missing.fold(0, (s, p) => s + p.size);
        final plan = UpdatePlan(
          manifest: manifest ??
              UpdateManifest(
                  version: '',
                  build: 0,
                  notesAr: const [],
                  apk: null,
                  packs: specs),
          apkNeeded: false,
          packsToDownload: missing,
        );
        final ok = await _showDownloadDialog(
          context,
          title: 'تنزيل نماذج الفصل (مرة واحدة)',
          intro:
              'نماذج الذكاء الاصطناعي لا تُحزم داخل التطبيق حتى يبقى صغيرًا. '
              'ستُنزَّل مرة واحدة (${fmtBytes(total)}) وتُحفظ على جهازك، '
              'وبعدها يعمل الفصل دون إنترنت تمامًا.',
          plan: plan,
          confirmFirst: true,
        );
        if (!ok) return null;
        hashes = await localPackHashes(specs);
        if (!requiredReady()) return null;
      }
    }

    // نموذج الموسيقى الاختياري: تنزيل عند الحاجة، وفشله لا يكسر الفصل.
    final hq4 = specs.where((s) => s.id == kPackInstHq4).firstOrNull;
    if (hq4 != null && hashes[hq4.id] != hq4.sha256 && context.mounted) {
      final state = await _readState();
      final declinedAt = state['instHq4DeclinedAt'] as int?;
      final recentlyDeclined = declinedAt != null &&
          DateTime.now().millisecondsSinceEpoch - declinedAt <
              const Duration(days: 7).inMilliseconds;
      if (!recentlyDeclined && context.mounted) {
        final plan = UpdatePlan(
          manifest: UpdateManifest(
              version: '', build: 0, notesAr: const [], apk: null, packs: specs),
          apkNeeded: false,
          packsToDownload: [hq4],
        );
        final ok = await _showDownloadDialog(
          context,
          title: 'نموذج دقة إضافي (اختياري، مرة واحدة)',
          intro:
              'نموذج موسيقى إضافي (${fmtBytes(hq4.size)}) يرفع دقة الفصل '
              'خصوصًا على المهرجانات، ويُنزَّل مرة واحدة ويُحفظ على جهازك. '
              'إن ألغيت أو فشل التنزيل سيعمل الفصل بدقة عالية أيضًا بدونه.',
          plan: plan,
          confirmFirst: true,
        );
        if (ok) {
          hashes = await localPackHashes(specs);
        } else {
          state['instHq4DeclinedAt'] =
              DateTime.now().millisecondsSinceEpoch;
          await _writeState(state);
        }
      }
    }

    final dir = await _packsDir();
    return {
      for (final s in specs)
        if (hashes[s.id] == s.sha256) s.id: '${dir.path}/${s.fileName}'
    };
  }

  // --- فحص التحديث عند الفتح + الدايلوج ----------------------------------

  Future<void> maybeShowUpdateDialog(BuildContext context,
      {bool manual = false}) async {
    if (_checking) return;
    _checking = true;
    try {
      final manifest = await fetchManifest();
      if (manifest == null) {
        if (manual && context.mounted) {
          _snack(context, 'تعذّر الوصول لخادم التحديث. تأكد من الإنترنت وحاول تاني.');
        }
        return;
      }
      final build = await currentBuild();
      final hashes = await localPackHashes(manifest.packs);
      final plan = computePlan(
          manifest: manifest, currentBuild: build, localPackSha256: hashes);
      // حزم ناقصة لأول مرة ليست "تحديثًا": تُنزَّل عند أول فصل.
      final isFirstInstall = hashes.isEmpty && !plan.apkNeeded;
      if (!plan.hasUpdate || isFirstInstall) {
        if (manual && context.mounted) {
          _snack(context, 'أنت على أحدث إصدار (${manifest.version}).');
        }
        return;
      }
      if (!manual) {
        final state = await _readState();
        final snoozedBuild = state['snoozedBuild'] as int?;
        final snoozedAt = state['snoozedAt'] as int?;
        final recentlySnoozed = snoozedBuild == manifest.build &&
            snoozedAt != null &&
            DateTime.now().millisecondsSinceEpoch - snoozedAt <
                const Duration(hours: 12).inMilliseconds;
        if (recentlySnoozed) return;
      }
      if (!context.mounted) return;
      debugPrint(
          'NAQAA_UPDATE_DIALOG version=${manifest.version} build=${manifest.build} delta=${plan.totalBytes}');
      final accepted = await showDialog<bool>(
        context: context,
        builder: (context) => _UpdateDialog(plan: plan),
      );
      if (accepted != true) {
        final state = await _readState();
        state['snoozedBuild'] = manifest.build;
        state['snoozedAt'] = DateTime.now().millisecondsSinceEpoch;
        await _writeState(state);
        return;
      }
      if (!context.mounted) return;
      await _showDownloadDialog(
        context,
        title: 'جاري التحديث إلى ${manifest.version}',
        intro: 'يُنزَّل فقط ما تغيّر، ويُتحقق من بصمته قبل التفعيل.',
        plan: plan,
      );
    } finally {
      _checking = false;
    }
  }

  void _snack(BuildContext context, String msg) {
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
  }

  /// دايلوج تقدم التنزيل مع إلغاء وإعادة محاولة. يعيد true عند النجاح.
  Future<bool> _showDownloadDialog(
    BuildContext context, {
    required String title,
    required String intro,
    required UpdatePlan plan,
    bool confirmFirst = false,
  }) async {
    final result = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (context) => _DownloadDialog(
          title: title, intro: intro, plan: plan, confirmFirst: confirmFirst),
    );
    return result ?? false;
  }
}

// ---------------------------------------------------------------------------
// واجهة الدايلوج (عربي، بهوية sukoon_ui)
// ---------------------------------------------------------------------------

class _UpdateDialog extends StatelessWidget {
  const _UpdateDialog({required this.plan});
  final UpdatePlan plan;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final m = plan.manifest;
    return AlertDialog(
      title: Row(
        children: [
          const SukoonSeedDot(),
          const SizedBox(width: 10),
          Expanded(child: Text('تحديث جديد: ${m.version}')),
        ],
      ),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (m.notesAr.isNotEmpty) ...[
              Text('الجديد في هذا الإصدار:', style: theme.textTheme.titleSmall),
              const SizedBox(height: 8),
              for (final note in m.notesAr)
                Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      const Text('•  '),
                      Expanded(child: Text(note, style: const TextStyle(height: 1.6))),
                    ],
                  ),
                ),
              const SizedBox(height: 12),
            ],
            Container(
              padding: const EdgeInsets.all(14),
              decoration: BoxDecoration(
                color: theme.colorScheme.surfaceContainerLow,
                borderRadius: BorderRadius.circular(16),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('حجم التنزيل الفعلي: ${fmtBytes(plan.totalBytes)} فقط',
                      style: theme.textTheme.titleSmall),
                  const SizedBox(height: 6),
                  Text(
                    [
                      if (plan.apkNeeded)
                        'التطبيق ${fmtBytes(plan.apkBytes)}',
                      if (plan.packsToDownload.isNotEmpty)
                        'حزم جديدة ${fmtBytes(plan.packsBytes)}',
                      'ما لم يتغيّر لن يُنزَّل من جديد.',
                    ].join(' • '),
                    style: theme.textTheme.bodyMedium?.copyWith(
                        color: theme.colorScheme.onSurfaceVariant, height: 1.6),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(false),
          child: const Text('بعدين'),
        ),
        FilledButton.icon(
          onPressed: () => Navigator.of(context).pop(true),
          icon: const Icon(Icons.system_update_rounded),
          label: const Text('حدّث الآن'),
        ),
      ],
    );
  }
}

class _DownloadDialog extends StatefulWidget {
  const _DownloadDialog(
      {required this.title,
      required this.intro,
      required this.plan,
      this.confirmFirst = false});
  final String title;
  final String intro;
  final UpdatePlan plan;

  /// عند true لا يبدأ التنزيل إلا بضغطة «بدء التنزيل» (تنزيلات النماذج
  /// الأولى)؛ تحديث التطبيق نفسه سبق تأكيده في دايلوج التحديث.
  final bool confirmFirst;

  @override
  State<_DownloadDialog> createState() => _DownloadDialogState();
}

class _DownloadDialogState extends State<_DownloadDialog> {
  String _label = 'بدء التنزيل…';
  int _received = 0;
  String? _error;
  bool _done = false;
  bool _started = false;

  @override
  void initState() {
    super.initState();
    if (!widget.confirmFirst) _start();
  }

  Future<void> _start() async {
    setState(() {
      _error = null;
      _received = 0;
      _started = true;
    });
    try {
      await UpdateManager.instance.applyPlan(
        widget.plan,
        onProgress: (label, received, total) {
          if (!mounted) return;
          setState(() {
            _label = label;
            _received = received;
          });
        },
      );
      if (!mounted) return;
      setState(() => _done = true);
      await Future<void>.delayed(const Duration(milliseconds: 600));
      if (mounted) Navigator.of(context).pop(true);
    } on DownloadCancelled {
      if (mounted) Navigator.of(context).pop(false);
    } catch (e) {
      if (!mounted) return;
      // رسالة قصيرة للمستخدم؛ التفاصيل التقنية في السجل فقط
      debugPrint('NAQAA_UPDATE_ERROR $e');
      setState(() => _error =
          'ما كملش التنزيل. نسختك الحالية شغالة زي ما هي، وتقدر تعيد المحاولة وهيكمل من حيث وقف.');
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final total = widget.plan.totalBytes;
    final fraction = total == 0 ? 1.0 : (_received / total).clamp(0.0, 1.0);
    return AlertDialog(
      title: Row(
        children: [
          const SukoonSeedDot(),
          const SizedBox(width: 10),
          Expanded(child: Text(widget.title)),
        ],
      ),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(widget.intro,
              style: theme.textTheme.bodyMedium?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant, height: 1.6)),
          const SizedBox(height: 18),
          if (!_started)
            Text('حجم التنزيل: ${fmtBytes(total)}',
                style: theme.textTheme.titleSmall)
          else if (_error == null) ...[
            Center(child: SukoonLoadingAnimation(size: _done ? 56 : 84)),
            const SizedBox(height: 16),
            ClipRRect(
              borderRadius: BorderRadius.circular(99),
              child: LinearProgressIndicator(
                value: _done ? 1 : (fraction > 0 ? fraction : null),
                minHeight: 10,
              ),
            ),
            const SizedBox(height: 12),
            Text(
              _done
                  ? 'تم، وتم التحقق من البصمة.'
                  : '$_label • ${fmtBytes(_received)} من ${fmtBytes(total)} (${(fraction * 100).round()}٪)',
              style: theme.textTheme.bodyMedium,
            ),
          ] else
            Text(_error!, style: const TextStyle(height: 1.7)),
        ],
      ),
      actions: [
        if (!_started) ...[
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('إلغاء'),
          ),
          FilledButton.icon(
            onPressed: _start,
            icon: const Icon(Icons.download_rounded),
            label: const Text('بدء التنزيل'),
          ),
        ] else if (_error != null) ...[
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('إغلاق'),
          ),
          FilledButton.icon(
            onPressed: _start,
            icon: const Icon(Icons.refresh_rounded),
            label: const Text('إعادة المحاولة'),
          ),
        ] else if (!_done)
          TextButton(
            onPressed: () => UpdateManager.instance.cancelDownload(),
            child: const Text('إلغاء'),
          ),
      ],
    );
  }
}
