import 'dart:async';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';
import 'package:sukoon_ui/sukoon_ui.dart';

import 'job_store.dart';
import 'studio_screen.dart';
import 'update/update_manager.dart' hide fmtBytes;

void main() => runApp(const NaqaaApp());

class NaqaaApp extends StatelessWidget {
  const NaqaaApp({super.key});

  @override
  Widget build(BuildContext context) {
    return const SukoonApp(
      title: 'نقاء',
      preset: SukoonPreset.onyxOlive,
      themeMode: ThemeMode.dark,
      locale: Locale('ar'),
      island: true,
      home: HomeScreen(),
    );
  }
}

// ---------------------------------------------------------------------------
// الشاشة الرئيسية: اختيار أغنية/فيديو، كاش فوري، مكتبة الأعمال المحفوظة
// ---------------------------------------------------------------------------

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> with WidgetsBindingObserver {
  final _store = JobStore();
  final _searchController = TextEditingController();
  List<Job> _jobs = [];
  String _query = '';
  bool _busy = false;
  String _stage = '';
  double _fraction = 0;
  int _eta = 0;
  StreamSubscription<dynamic>? _sub;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _loadJobs(cleanupIncomplete: true);
    // عند الفتح: ملف شاركه المستخدم إلى نقاء أولًا، وإلا فحص تحديث
    // تلقائي صامت (دون إنترنت لا شيء يظهر والتطبيق يعمل بما لديه).
    WidgetsBinding.instance.addPostFrameCallback((_) async {
      final shared = await _takeSharedMedia();
      if (!shared && mounted) {
        await Future<void>.delayed(const Duration(milliseconds: 1200));
        if (mounted) {
          await UpdateManager.instance.maybeShowUpdateDialog(context);
        }
      }
    });
    _sub = progressEvents.listen((event) {
      if (!mounted || event is! Map) return;
      final stage = event['stage'] as String?;
      // أحداث تصدير الفيديو تخص الاستوديو
      if (stage == 'videoAudio' || stage == 'videoMux') return;
      setState(() {
        _stage = switch (stage) {
          'hash' => 'فحص الملف والبحث عنه في أعمالك المحفوظة',
          'decode' => 'قراءة صوت الملف',
          'separate' => 'فصل الصوت عن الموسيقى بالذكاء الاصطناعي',
          'fallback' => 'ضبط تلقائي لسرعة جهازك',
          'finalize' => 'تنظيف التسريب وتجهيز المسارين',
          'done' => 'خلصنا',
          _ => _stage,
        };
        _fraction = (event['fraction'] as num?)?.toDouble() ?? _fraction;
        _eta = (event['etaSeconds'] as num?)?.toInt() ?? _eta;
      });
    });
  }

  @override
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // مشاركة ملف إلى نقاء والتطبيق مفتوح (singleTop)
    if (state == AppLifecycleState.resumed) _takeSharedMedia();
  }

  Future<bool> _takeSharedMedia() async {
    try {
      final shared = await engineChannel.invokeMapMethod<String, dynamic>(
        'takeSharedMedia',
      );
      if (shared == null || !mounted || _busy) return false;
      await _handlePicked(
        shared['path'] as String,
        shared['name'] as String? ?? 'ملف مشارك',
        moveSource: true,
      );
      return true;
    } catch (_) {
      return false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _sub?.cancel();
    _searchController.dispose();
    super.dispose();
  }

  Future<void> _loadJobs({bool cleanupIncomplete = false}) async {
    final jobs = await _store.load(cleanupIncomplete: cleanupIncomplete);
    if (mounted) setState(() => _jobs = jobs);
  }

  Future<void> _saveJobs() => _store.save(_jobs);

  // ---------------------------------------------------------------------
  // الاختيار والكاش
  // ---------------------------------------------------------------------

  Future<void> _pick(String kind) async {
    final picked = await engineChannel.invokeMapMethod<String, dynamic>(
      'pickMedia',
      {'kind': kind},
    );
    if (picked == null || !mounted) return;
    await _handlePicked(
      picked['path'] as String,
      picked['name'] as String? ?? 'أغنية',
      moveSource: true,
    );
  }

  Future<void> _sample() async {
    final dir = await getApplicationDocumentsDirectory();
    final file = File('${dir.path}/sample_mix.wav');
    if (!await file.exists()) {
      final data = await rootBundle.load('assets/sample/sample_mix.wav');
      await file.writeAsBytes(data.buffer.asUint8List(), flush: true);
    }
    await _handlePicked(file.path, 'عيّنة تجريبية', moveSource: false);
  }

  /// بصمة المحتوى أولًا: إن كان نفس الملف مفصولًا من قبل بنفس الوصفة
  /// يُفتح الاستوديو فورًا دون أي معالجة، حتى بعد الخروج والدخول.
  Future<void> _handlePicked(
    String inputPath,
    String title, {
    required bool moveSource,
  }) async {
    setState(() {
      _busy = true;
      _stage = 'فحص الملف والبحث عنه في أعمالك المحفوظة';
      _fraction = 0;
      _eta = 0;
    });
    try {
      final hashed = await engineChannel.invokeMapMethod<String, dynamic>(
        'hashFile',
        {'path': inputPath},
      );
      final hash = hashed?['hash'] as String?;
      if (hash == null) throw StateError('تعذر حساب بصمة الملف');
      final probe = await engineChannel.invokeMapMethod<String, dynamic>(
        'probeMedia',
        {'path': inputPath},
      );
      if (!mounted) return;
      if (probe?['hasAudio'] != true) {
        setState(() => _busy = false);
        _cleanupPicked(inputPath, moveSource);
        _toast(
          probe?['hasVideo'] == true
              ? 'الفيديو ده ما فيهوش مسار صوتي، فلا يوجد ما يُفصل.'
              : 'الملف ده ما فيهوش صوت يمكن فصله.',
        );
        return;
      }
      final kind = probe?['hasVideo'] == true ? 'video' : 'audio';
      final durationMs = (probe?['durationMs'] as num?)?.toInt() ?? 0;

      final cached = _store.findCached(_jobs, hash);
      if (cached != null) {
        _cleanupPicked(inputPath, moveSource);
        setState(() => _busy = false);
        debugPrint('NAQAA_CACHE_HIT id=${cached.id}');
        _toast('ده مفصول من قبل — اتفتح فورًا من أعمالك المحفوظة.');
        await _openStudio(cached);
        return;
      }

      setState(() => _busy = false);
      final choice = await _showTrimSheet(
        title: title,
        kind: kind,
        durationMs: durationMs,
        sizeBytes: (hashed?['sizeBytes'] as num?)?.toInt() ?? 0,
      );
      if (choice == null || !mounted) {
        _cleanupPicked(inputPath, moveSource);
        return;
      }
      await _separate(
        inputPath: inputPath,
        title: title,
        hash: hash,
        kind: kind,
        sourceDurationMs: durationMs,
        trimStartMs: choice.$1,
        trimEndMs: choice.$2,
        moveSource: moveSource,
      );
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() => _busy = false);
      _cleanupPicked(inputPath, moveSource);
      _toast('حصلت مشكلة: ${e.message ?? e.code}');
    } catch (e) {
      if (!mounted) return;
      setState(() => _busy = false);
      _cleanupPicked(inputPath, moveSource);
      _toast('حصلت مشكلة: $e');
    }
  }

  void _cleanupPicked(String path, bool moveSource) {
    if (!moveSource) return;
    try {
      File(path).deleteSync();
    } catch (_) {}
  }

  /// ورقة اختيار: فصل كامل (الافتراضي) أو قصّ مقطع قبل الفصل.
  /// ترجع (trimStartMs, trimEndMs) أو null عند الإلغاء.
  Future<(int, int)?> _showTrimSheet({
    required String title,
    required String kind,
    required int durationMs,
    required int sizeBytes,
  }) {
    return showModalBottomSheet<(int, int)>(
      context: context,
      isScrollControlled: true,
      builder: (context) => _TrimSheet(
        title: title,
        kind: kind,
        durationMs: durationMs,
        sizeBytes: sizeBytes,
      ),
    );
  }

  Future<void> _separate({
    required String inputPath,
    required String title,
    required String hash,
    required String kind,
    required int sourceDurationMs,
    required int trimStartMs,
    required int trimEndMs,
    required bool moveSource,
  }) async {
    // قصّ سبق فصله لنفس الملف؟ يُفتح فورًا أيضًا
    final cachedTrim = _store.findCached(
      _jobs,
      hash,
      trimStartMs: trimStartMs,
      trimEndMs: trimEndMs,
    );
    if (cachedTrim != null) {
      _cleanupPicked(inputPath, moveSource);
      _toast('المقطع ده مفصول من قبل — اتفتح فورًا.');
      await _openStudio(cachedTrim);
      return;
    }

    setState(() {
      _busy = true;
      _stage = 'تجهيز النموذج';
      _fraction = 0;
      _eta = 0;
    });
    Directory? workDir;
    try {
      // النماذج حزم تُنزَّل مرة واحدة (ليست داخل الـAPK). نموذج
      // الموسيقى Inst_HQ_4 اختياري: غيابه = طبقة متوسطة دون كسر.
      final models = await UpdateManager.instance.ensureModelsWithUi(context);
      if (models == null || !mounted) {
        setState(() => _busy = false);
        _cleanupPicked(inputPath, moveSource);
        if (models == null) {
          _toast('لازم تنزيل نماذج الفصل مرة واحدة الأول.');
        }
        return;
      }
      final modelVoc = models[kPackVocFt]!;
      final modelFast = models[kPackMdx9703]!;
      final modelInstHq4 = models[kPackInstHq4];
      final root = await _store.worksRoot();
      workDir = Directory(
        '${root.path}/${cacheDirName(hash, trimStartMs, trimEndMs)}',
      );
      // مجلد ناقص من محاولة سابقة ملغاة/منقطعة: نبدأ نظيفًا
      if (await workDir.exists()) {
        await workDir.delete(recursive: true);
      }
      await workDir.create(recursive: true);

      // حفظ الملف الأصلي داخل مجلد العمل (لتصدير الفيديو وإعادة الفصل)
      final ext = _extensionOf(title).isNotEmpty
          ? _extensionOf(title)
          : _extensionOf(inputPath);
      final sourceFile = File('${workDir.path}/source$ext');
      if (moveSource) {
        try {
          await File(inputPath).rename(sourceFile.path);
        } catch (_) {
          await File(inputPath).copy(sourceFile.path);
          _cleanupPicked(inputPath, true);
        }
      } else {
        await File(inputPath).copy(sourceFile.path);
      }

      final res = await engineChannel.invokeMapMethod<String, dynamic>(
        'separate',
        {
          'inputPath': sourceFile.path,
          'outDir': workDir.path,
          'modelVocFt': modelVoc,
          'modelFast': modelFast,
          'modelInstHq4': modelInstHq4,
          'trimStartMs': trimStartMs,
          'trimEndMs': trimEndMs,
        },
      );
      if (res == null || !mounted) return;

      String? thumbnailPath;
      if (kind == 'video') {
        try {
          final thumb = await engineChannel.invokeMapMethod<String, dynamic>(
            'extractThumbnail',
            {
              'videoPath': sourceFile.path,
              'outPath': '${workDir.path}/thumb.jpg',
              'atMs': trimStartMs + 1000,
            },
          );
          thumbnailPath = thumb?['path'] as String?;
        } catch (_) {
          thumbnailPath = null;
        }
      }

      final now = DateTime.now();
      final job = Job(
        id: cacheDirName(hash, trimStartMs, trimEndMs),
        title: _cleanTitle(title, trimStartMs, trimEndMs),
        vocalsPath: res['vocalsPath'] as String,
        musicPath: res['musicPath'] as String,
        durationMs: (res['durationMs'] as num).toInt(),
        peaksVocals: (res['peaksVocals'] as List)
            .map((e) => (e as num).toDouble())
            .toList(),
        peaksMusic: (res['peaksMusic'] as List)
            .map((e) => (e as num).toDouble())
            .toList(),
        modelUsed: res['modelUsed'] as String? ?? '',
        createdAt: now,
        contentHash: hash,
        recipeVersion: kRecipeVersion,
        kind: kind,
        sourcePath: sourceFile.path,
        thumbnailPath: thumbnailPath,
        trimStartMs: trimStartMs,
        trimEndMs: trimEndMs,
        sourceDurationMs: sourceDurationMs,
        lastOpenedAt: now,
      );
      setState(() {
        _jobs = [job, ..._jobs.where((j) => j.id != job.id)];
        _busy = false;
      });
      await _saveJobs();
      debugPrint('NAQAA_STUDIO_READY model=${job.modelUsed} kind=$kind');
      if (!mounted) return;
      await _openStudio(job);
    } on PlatformException catch (e) {
      // إلغاء/فشل آمن: لا عمل نصف مكتوب في المكتبة
      if (workDir != null) {
        try {
          await workDir.delete(recursive: true);
        } catch (_) {}
      }
      if (!mounted) return;
      setState(() => _busy = false);
      debugPrint('NAQAA_SEPARATE_ERROR ${e.code} ${e.message}');
      if (e.code.toLowerCase() == 'cancelled') {
        _toast('أُلغي الفصل، ولم يُحفظ شيء ناقص.');
      } else {
        _toast('حصلت مشكلة: ${e.message ?? e.code}');
      }
    } catch (e) {
      if (workDir != null) {
        try {
          await workDir.delete(recursive: true);
        } catch (_) {}
      }
      if (!mounted) return;
      setState(() => _busy = false);
      _toast('حصلت مشكلة: $e');
    }
  }

  String _extensionOf(String name) {
    final dot = name.lastIndexOf('.');
    if (dot < 0 || dot == name.length - 1) return '';
    final ext = name.substring(dot).toLowerCase();
    return RegExp(r'^\.[a-z0-9]{2,5}$').hasMatch(ext) ? ext : '';
  }

  String _cleanTitle(String title, int trimStartMs, int trimEndMs) {
    final base = title
        .replaceAll(
          RegExp(
            r'\.(mp3|wav|m4a|ogg|flac|aac|mp4|mov|mkv|webm|3gp|m4v)$',
            caseSensitive: false,
          ),
          '',
        )
        .trim();
    if (trimStartMs > 0 || trimEndMs > 0) {
      return '$base (${fmtTime(trimStartMs)}–${trimEndMs > 0 ? fmtTime(trimEndMs) : 'النهاية'})';
    }
    return base.isEmpty ? 'عمل محفوظ' : base;
  }

  Future<void> _openStudio(Job job) async {
    job.lastOpenedAt = DateTime.now();
    await _saveJobs();
    if (!mounted) return;
    await Navigator.of(context).push(
      MaterialPageRoute(
        builder: (_) => StudioScreen(job: job, onPersist: _saveJobs),
      ),
    );
    _loadJobs();
  }

  void _toast(String msg) {
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
  }

  // ---------------------------------------------------------------------
  // المكتبة: بحث، تسمية، قصّ جديد، إعادة فصل، حذف
  // ---------------------------------------------------------------------

  Future<void> _renameJob(Job job) async {
    final controller = TextEditingController(text: job.title);
    final name = await showDialog<String>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('إعادة تسمية'),
        content: TextField(
          controller: controller,
          autofocus: true,
          decoration: const InputDecoration(labelText: 'اسم العمل'),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('إلغاء'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(context).pop(controller.text.trim()),
            child: const Text('حفظ'),
          ),
        ],
      ),
    );
    if (name == null || name.isEmpty || !mounted) return;
    setState(() => job.title = name);
    await _saveJobs();
  }

  /// قصّ مقطع آخر من نفس الملف الأصلي المحفوظ وفصله (كاش مستقل لكل مقطع).
  Future<void> _trimAgain(Job job) async {
    if (!job.hasSource || job.contentHash == null) {
      _toast('الملف الأصلي غير محفوظ لهذا العمل القديم.');
      return;
    }
    final durationMs = job.sourceDurationMs > 0
        ? job.sourceDurationMs
        : job.durationMs + job.trimStartMs;
    final choice = await _showTrimSheet(
      title: job.title,
      kind: job.kind,
      durationMs: durationMs,
      sizeBytes: job.sizeBytes,
    );
    if (choice == null || !mounted) return;
    await _separate(
      inputPath: job.sourcePath!,
      title: job.title,
      hash: job.contentHash!,
      kind: job.kind,
      sourceDurationMs: durationMs,
      trimStartMs: choice.$1,
      trimEndMs: choice.$2,
      moveSource: false,
    );
  }

  /// إعادة فصل من الصفر متجاوزة الكاش (نفس الملف والقصّ).
  Future<void> _forceReseparate(Job job) async {
    if (!job.hasSource || job.contentHash == null) {
      _toast('الملف الأصلي غير محفوظ لهذا العمل القديم.');
      return;
    }
    final tempDir = await getTemporaryDirectory();
    final ext = _extensionOf(job.sourcePath!);
    final copy = File(
      '${tempDir.path}/naqaa_resep_${DateTime.now().millisecondsSinceEpoch}$ext',
    );
    await File(job.sourcePath!).copy(copy.path);
    final title = job.title;
    final hash = job.contentHash!;
    final kind = job.kind;
    final sourceDurationMs = job.sourceDurationMs;
    final trimStartMs = job.trimStartMs;
    final trimEndMs = job.trimEndMs;
    await _store.deleteJob(job);
    setState(() => _jobs = _jobs.where((j) => j.id != job.id).toList());
    await _saveJobs();
    await _separate(
      inputPath: copy.path,
      title: title,
      hash: hash,
      kind: kind,
      sourceDurationMs: sourceDurationMs,
      trimStartMs: trimStartMs,
      trimEndMs: trimEndMs,
      moveSource: true,
    );
  }

  Future<bool> _confirm(String title, String body) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(title),
        content: Text(body, style: const TextStyle(height: 1.6)),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('إلغاء'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('حذف'),
          ),
        ],
      ),
    );
    return ok ?? false;
  }

  Future<void> _deleteJob(Job job) async {
    final ok = await _confirm(
      'حذف «${job.title}»؟',
      'هيتحذف العمل المحفوظ (${fmtBytes(job.sizeBytes)}) نهائيًا، '
          'ولو اخترت نفس الملف تاني هيتفصل من جديد.',
    );
    if (!ok || !mounted) return;
    await _store.deleteJob(job);
    setState(() => _jobs = _jobs.where((j) => j.id != job.id).toList());
    await _saveJobs();
  }

  Future<void> _deleteAll() async {
    if (_jobs.isEmpty) return;
    final total = _jobs.fold<int>(0, (sum, j) => sum + j.sizeBytes);
    final ok = await _confirm(
      'حذف كل الأعمال المحفوظة؟',
      'هيتحذف ${_jobs.length} عمل (${fmtBytes(total)}) نهائيًا من جهازك.',
    );
    if (!ok || !mounted) return;
    await _store.deleteAll(_jobs);
    setState(() => _jobs = []);
    await _saveJobs();
  }

  List<Job> get _visibleJobs {
    if (_query.trim().isEmpty) return _jobs;
    final q = _query.trim().toLowerCase();
    return _jobs.where((j) => j.title.toLowerCase().contains(q)).toList();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final totalSize = _jobs.fold<int>(0, (sum, j) => sum + j.sizeBytes);
    return Scaffold(
      body: SafeArea(
        child: _busy
            ? _ProcessingView(
                stage: _stage,
                fraction: _fraction,
                eta: _eta,
                onCancel: () => engineChannel.invokeMethod('cancelSeparate'),
              )
            : ListView(
                padding: const EdgeInsets.fromLTRB(20, 16, 20, 32),
                children: [
                  Row(
                    children: [
                      const SukoonSeedDot(),
                      const SizedBox(width: 10),
                      Text('نقاء', style: theme.textTheme.headlineMedium),
                      const Spacer(),
                      IconButton(
                        icon: const Icon(Icons.system_update_rounded),
                        tooltip: 'فحص التحديثات',
                        onPressed: () => UpdateManager.instance
                            .maybeShowUpdateDialog(context, manual: true),
                      ),
                      IconButton(
                        icon: const Icon(Icons.info_outline_rounded),
                        tooltip: 'عن نقاء',
                        onPressed: () => _showAbout(context),
                      ),
                    ],
                  ),
                  const SizedBox(height: 6),
                  Text(
                    'افصل صوت المغني عن الموسيقى، على جهازك نفسه.',
                    style: theme.textTheme.bodyLarge?.copyWith(
                      color: theme.colorScheme.onSurfaceVariant,
                    ),
                  ),
                  const SizedBox(height: 22),
                  SukoonBloomIn(
                    child: SukoonGradientMesh(
                      child: Container(
                        padding: const EdgeInsets.all(24),
                        decoration: ShapeDecoration(
                          shape: SukoonPetalBorder(
                            radius: 32,
                            seedRadius: 14,
                            side: BorderSide(
                              color: theme.colorScheme.outlineVariant,
                            ),
                          ),
                        ),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            const Icon(Icons.graphic_eq_rounded, size: 40),
                            const SizedBox(height: 14),
                            Text(
                              'اختر أغنية أو فيديو وابدأ الفصل',
                              style: theme.textTheme.titleLarge,
                            ),
                            const SizedBox(height: 6),
                            Text(
                              'موسيقى فقط للكاريوكي، أو صوت فقط، أو تحكّم في كل مسار بمنزلق. '
                              'من الفيديو تقدر تصدّر فيديو جديدًا بنفس الصورة والصوت المختار. '
                              'الفصل تلقائي بأقوى نموذج يناسب جهازك، دون إنترنت، '
                              'وكل عمل يُحفظ على جهازك: اختيار نفس الملف تاني يفتحه فورًا دون إعادة معالجة.',
                              style: theme.textTheme.bodyMedium?.copyWith(
                                color: theme.colorScheme.onSurfaceVariant,
                                height: 1.6,
                              ),
                            ),
                            const SizedBox(height: 20),
                            SizedBox(
                              width: double.infinity,
                              child: FilledButton.icon(
                                onPressed: () => _pick('audio'),
                                icon: const Icon(Icons.library_music_rounded),
                                label: const Text('اختر أغنية من جهازك'),
                              ),
                            ),
                            const SizedBox(height: 10),
                            SizedBox(
                              width: double.infinity,
                              child: FilledButton.tonalIcon(
                                onPressed: () => _pick('video'),
                                icon: const Icon(Icons.movie_rounded),
                                label: const Text('اختر فيديو فيه أغنية'),
                              ),
                            ),
                            const SizedBox(height: 10),
                            SizedBox(
                              width: double.infinity,
                              child: OutlinedButton.icon(
                                onPressed: _sample,
                                icon: const Icon(
                                  Icons.play_circle_outline_rounded,
                                ),
                                label: const Text('جرّب بعيّنة جاهزة'),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                  const SizedBox(height: 18),
                  Row(
                    children: const [
                      Expanded(
                        child: _FeatureChip(
                          icon: Icons.bolt_rounded,
                          label: 'فتح فوري للمحفوظ',
                        ),
                      ),
                      SizedBox(width: 10),
                      Expanded(
                        child: _FeatureChip(
                          icon: Icons.movie_rounded,
                          label: 'تصدير فيديو بالصورة',
                        ),
                      ),
                      SizedBox(width: 10),
                      Expanded(
                        child: _FeatureChip(
                          icon: Icons.offline_bolt_rounded,
                          label: 'دون إنترنت',
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 28),
                  Row(
                    children: [
                      Text(
                        'أعمالك المحفوظة',
                        style: theme.textTheme.titleLarge,
                      ),
                      const Spacer(),
                      if (_jobs.isNotEmpty) ...[
                        Text(
                          '${_jobs.length} عمل • ${fmtBytes(totalSize)}',
                          style: theme.textTheme.labelLarge?.copyWith(
                            color: theme.colorScheme.onSurfaceVariant,
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.delete_sweep_rounded),
                          tooltip: 'حذف الكل',
                          onPressed: _deleteAll,
                        ),
                      ],
                    ],
                  ),
                  const SizedBox(height: 12),
                  if (_jobs.length > 2) ...[
                    TextField(
                      controller: _searchController,
                      onChanged: (v) => setState(() => _query = v),
                      decoration: InputDecoration(
                        hintText: 'ابحث في أعمالك المحفوظة',
                        prefixIcon: const Icon(Icons.search_rounded),
                        suffixIcon: _query.isEmpty
                            ? null
                            : IconButton(
                                icon: const Icon(Icons.close_rounded),
                                onPressed: () {
                                  _searchController.clear();
                                  setState(() => _query = '');
                                },
                              ),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(18),
                        ),
                      ),
                    ),
                    const SizedBox(height: 12),
                  ],
                  if (_jobs.isEmpty)
                    Card(
                      child: Padding(
                        padding: const EdgeInsets.all(22),
                        child: Column(
                          children: [
                            const SukoonLoadingAnimation(size: 72),
                            const SizedBox(height: 10),
                            Text(
                              'لسه ما فصلتش أغاني.\nأول عمل تفصله هيتحفظ هنا على جهازك، '
                              'وترجع له فورًا في أي وقت دون إعادة معالجة.',
                              textAlign: TextAlign.center,
                              style: theme.textTheme.bodyMedium?.copyWith(
                                color: theme.colorScheme.onSurfaceVariant,
                                height: 1.6,
                              ),
                            ),
                          ],
                        ),
                      ),
                    )
                  else if (_visibleJobs.isEmpty)
                    Card(
                      child: Padding(
                        padding: const EdgeInsets.all(22),
                        child: Text(
                          'لا عمل يطابق «$_query».',
                          textAlign: TextAlign.center,
                          style: theme.textTheme.bodyMedium?.copyWith(
                            color: theme.colorScheme.onSurfaceVariant,
                          ),
                        ),
                      ),
                    )
                  else
                    for (final job in _visibleJobs)
                      Card(
                        child: ListTile(
                          leading:
                              job.isVideo &&
                                  job.thumbnailPath != null &&
                                  File(job.thumbnailPath!).existsSync()
                              ? ClipRRect(
                                  borderRadius: BorderRadius.circular(12),
                                  child: Image.file(
                                    File(job.thumbnailPath!),
                                    width: 52,
                                    height: 52,
                                    fit: BoxFit.cover,
                                  ),
                                )
                              : CircleAvatar(
                                  child: Icon(
                                    job.isVideo
                                        ? Icons.movie_rounded
                                        : Icons.music_note_rounded,
                                  ),
                                ),
                          title: Text(
                            job.title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                          subtitle: Text(
                            '${job.isVideo ? 'فيديو • ' : ''}'
                            '${fmtTime(job.durationMs)} • ${fmtBytes(job.sizeBytes)} • '
                            '${job.createdAt.day}/${job.createdAt.month}/${job.createdAt.year}'
                            '${job.isTrimmed ? ' • مقطع مقصوص' : ''}',
                          ),
                          trailing: PopupMenuButton<String>(
                            tooltip: 'خيارات العمل',
                            onSelected: (action) {
                              switch (action) {
                                case 'rename':
                                  _renameJob(job);
                                case 'trim':
                                  _trimAgain(job);
                                case 'reseparate':
                                  _forceReseparate(job);
                                case 'delete':
                                  _deleteJob(job);
                              }
                            },
                            itemBuilder: (context) => [
                              const PopupMenuItem(
                                value: 'rename',
                                child: ListTile(
                                  leading: Icon(Icons.edit_rounded),
                                  title: Text('إعادة تسمية'),
                                ),
                              ),
                              if (job.hasSource)
                                const PopupMenuItem(
                                  value: 'trim',
                                  child: ListTile(
                                    leading: Icon(Icons.content_cut_rounded),
                                    title: Text('قصّ مقطع وفصله'),
                                  ),
                                ),
                              if (job.hasSource)
                                const PopupMenuItem(
                                  value: 'reseparate',
                                  child: ListTile(
                                    leading: Icon(Icons.refresh_rounded),
                                    title: Text('إعادة الفصل من جديد'),
                                  ),
                                ),
                              const PopupMenuItem(
                                value: 'delete',
                                child: ListTile(
                                  leading: Icon(Icons.delete_outline_rounded),
                                  title: Text('حذف'),
                                ),
                              ),
                            ],
                          ),
                          onTap: () => _openStudio(job),
                        ),
                      ),
                ],
              ),
      ),
    );
  }

  void _showAbout(BuildContext context) {
    showDialog<void>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('عن نقاء'),
        content: const Text(
          'نقاء يفصل صوت المغني عن الموسيقى بنموذج MDX-Net مفتوح '
          '(Ultimate Vocal Remover / KUIELab، ترخيص MIT) يعمل على جهازك '
          'نفسه دون أي خادم أو API. الوضع تلقائي: يبدأ بأقوى نموذج، '
          'ويرجع تلقائيًا لنموذج أخف إن كان جهازك أبطأ، مع بوابة طيفية '
          'تقلّل تسريب الصوت في الموسيقى والموسيقى في الصوت.\n\n'
          'كل عمل يُحفظ على جهازك ببصمة ملفه: اختيار نفس الأغنية أو '
          'الفيديو مرة أخرى يفتح الاستوديو فورًا دون إعادة معالجة. '
          'ومن الفيديو يمكنك تصدير فيديو جديد بنفس الصورة وبالموسيقى '
          'فقط أو الصوت فقط أو المزيج الحالي.\n\n'
          'إصدار 2.0.0: دقة أعلى خصوصًا على المهرجانات، فتح فوري للأعمال '
          'المحفوظة، فصل من الفيديو وتصدير فيديو بنفس الصورة، وتحديث '
          'ذكي داخل التطبيق ينزّل فقط ما تغيّر.\n\n'
          'جودة الفصل تتأثر بالصدى والكورال والتأثيرات الثقيلة، '
          'وقد تبقى بقايا خفيفة في بعض الأغاني.',
          style: TextStyle(height: 1.7),
        ),
        actions: [
          FilledButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('تمام'),
          ),
        ],
      ),
    );
  }
}

/// ورقة قصّ مقطع قبل الفصل: فصل كامل افتراضيًا، أو نطاق محدد.
class _TrimSheet extends StatefulWidget {
  const _TrimSheet({
    required this.title,
    required this.kind,
    required this.durationMs,
    required this.sizeBytes,
  });

  final String title;
  final String kind;
  final int durationMs;
  final int sizeBytes;

  @override
  State<_TrimSheet> createState() => _TrimSheetState();
}

class _TrimSheetState extends State<_TrimSheet> {
  late RangeValues _range;

  double get _durationSec => widget.durationMs / 1000.0;
  bool get _canTrim => _durationSec >= 10;
  bool get _isFull => _range.start <= 0.5 && _range.end >= _durationSec - 0.5;
  double get _selectedSec => _range.end - _range.start;

  @override
  void initState() {
    super.initState();
    _range = RangeValues(0, _durationSec > 0 ? _durationSec : 1);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return SafeArea(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(24, 20, 24, 28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  widget.kind == 'video'
                      ? Icons.movie_rounded
                      : Icons.music_note_rounded,
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(
                    widget.title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.titleMedium,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Text(
              '${widget.kind == 'video' ? 'فيديو' : 'أغنية'} • '
              '${fmtTime(widget.durationMs)}'
              '${widget.sizeBytes > 0 ? ' • ${fmtBytes(widget.sizeBytes)}' : ''} • '
              'سيُحفظ العمل على جهازك للفتح الفوري لاحقًا',
              style: theme.textTheme.bodyMedium?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
                height: 1.6,
              ),
            ),
            if (_canTrim) ...[
              const SizedBox(height: 20),
              Row(
                children: [
                  const Icon(Icons.content_cut_rounded, size: 20),
                  const SizedBox(width: 8),
                  Text(
                    'قصّ مقطع قبل الفصل (اختياري)',
                    style: theme.textTheme.titleSmall,
                  ),
                  const Spacer(),
                  Text(
                    _isFull
                        ? 'الملف كاملًا'
                        : '${fmtTime((_range.start * 1000).round())} – '
                              '${fmtTime((_range.end * 1000).round())} '
                              '(${fmtTime((_selectedSec * 1000).round())})',
                    style: theme.textTheme.labelLarge,
                  ),
                ],
              ),
              RangeSlider(
                values: _range,
                min: 0,
                max: _durationSec,
                onChanged: (v) {
                  // مقطع لا يقل عن ٥ ثوانٍ
                  if (v.end - v.start < 5) return;
                  setState(() => _range = v);
                },
              ),
              Text(
                'القصّ يسرّع الفصل ويوفّر المساحة، ولكل مقطع حفظه المستقل.',
                style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
            ],
            const SizedBox(height: 22),
            SizedBox(
              width: double.infinity,
              child: FilledButton.icon(
                onPressed: () {
                  if (_isFull || !_canTrim) {
                    Navigator.of(context).pop((0, -1));
                  } else {
                    Navigator.of(context).pop((
                      (_range.start * 1000).round(),
                      (_range.end * 1000).round(),
                    ));
                  }
                },
                icon: const Icon(Icons.graphic_eq_rounded),
                label: Text(
                  _isFull || !_canTrim
                      ? 'افصل ${widget.kind == 'video' ? 'الفيديو' : 'الأغنية'} كاملة'
                      : 'افصل المقطع المحدد',
                ),
              ),
            ),
            const SizedBox(height: 10),
            SizedBox(
              width: double.infinity,
              child: OutlinedButton(
                onPressed: () => Navigator.of(context).pop(),
                child: const Text('إلغاء'),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _FeatureChip extends StatelessWidget {
  const _FeatureChip({required this.icon, required this.label});
  final IconData icon;
  final String label;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 14),
      decoration: ShapeDecoration(
        color: theme.colorScheme.surfaceContainerLow,
        shape: SukoonPetalBorder(
          radius: 20,
          seedRadius: 9,
          side: BorderSide(color: theme.colorScheme.outlineVariant),
        ),
      ),
      child: Column(
        children: [
          Icon(icon, color: theme.colorScheme.primary),
          const SizedBox(height: 8),
          Text(
            label,
            textAlign: TextAlign.center,
            style: theme.textTheme.labelMedium,
          ),
        ],
      ),
    );
  }
}

class _ProcessingView extends StatelessWidget {
  const _ProcessingView({
    required this.stage,
    required this.fraction,
    required this.eta,
    required this.onCancel,
  });

  final String stage;
  final double fraction;
  final int eta;
  final VoidCallback onCancel;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final pct = (fraction.clamp(0, 1) * 100).round();
    return Padding(
      padding: const EdgeInsets.all(28),
      child: Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          const SukoonLoadingAnimation(size: 150),
          const SizedBox(height: 26),
          Text(
            'جاري فصل الصوت عن الموسيقى',
            style: theme.textTheme.titleLarge,
            textAlign: TextAlign.center,
          ),
          const SizedBox(height: 10),
          Text(
            stage.isEmpty ? 'تجهيز…' : stage,
            style: theme.textTheme.bodyLarge?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 26),
          ClipRRect(
            borderRadius: BorderRadius.circular(99),
            child: LinearProgressIndicator(
              value: fraction > 0 ? fraction.clamp(0, 1) : null,
              minHeight: 10,
            ),
          ),
          const SizedBox(height: 14),
          Text(
            eta > 0 ? '$pct٪ • باقي ${fmtEta(eta)}' : '$pct٪',
            style: theme.textTheme.titleMedium,
          ),
          const SizedBox(height: 8),
          Text(
            'الفصل بيتم على جهازك، تقدر تسيب التطبيق شغال.\n'
            'النتيجة هتتحفظ، واختيار نفس الملف تاني هيفتحه فورًا.',
            textAlign: TextAlign.center,
            style: theme.textTheme.bodyMedium?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
              height: 1.6,
            ),
          ),
          const SizedBox(height: 30),
          OutlinedButton.icon(
            onPressed: onCancel,
            icon: const Icon(Icons.close_rounded),
            label: const Text('إلغاء الفصل'),
          ),
        ],
      ),
    );
  }
}
