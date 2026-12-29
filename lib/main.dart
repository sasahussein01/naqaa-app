import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';
import 'package:sukoon_ui/sukoon_ui.dart';

const _engine = MethodChannel('com.naqaa.app/engine');
const _progress = EventChannel('com.naqaa.app/progress');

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
// نماذج البيانات
// ---------------------------------------------------------------------------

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
  });

  final String id;
  final String title;
  final String vocalsPath;
  final String musicPath;
  final int durationMs;
  final List<double> peaksVocals;
  final List<double> peaksMusic;
  final String modelUsed;
  final DateTime createdAt;
  String? karaokePath;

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
      };

  factory Job.fromJson(Map<String, dynamic> j) => Job(
        id: j['id'] as String,
        title: j['title'] as String,
        vocalsPath: j['vocalsPath'] as String,
        musicPath: j['musicPath'] as String,
        durationMs: (j['durationMs'] as num).toInt(),
        peaksVocals: (j['peaksVocals'] as List)
            .map((e) => (e as num).toDouble())
            .toList(),
        peaksMusic: (j['peaksMusic'] as List)
            .map((e) => (e as num).toDouble())
            .toList(),
        modelUsed: j['modelUsed'] as String? ?? '',
        createdAt: DateTime.parse(j['createdAt'] as String),
        karaokePath: j['karaokePath'] as String?,
      );
}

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

// ---------------------------------------------------------------------------
// الشاشة الرئيسية
// ---------------------------------------------------------------------------

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  List<Job> _jobs = [];
  bool _busy = false;
  String _stage = '';
  double _fraction = 0;
  int _eta = 0;
  StreamSubscription<dynamic>? _sub;

  @override
  void initState() {
    super.initState();
    _loadJobs();
    _sub = _progress.receiveBroadcastStream().listen((event) {
      if (!mounted || event is! Map) return;
      setState(() {
        _stage = switch (event['stage'] as String?) {
          'decode' => 'قراءة ملف الأغنية',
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
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  Future<File> _jobsFile() async {
    final dir = await getApplicationDocumentsDirectory();
    return File('${dir.path}/jobs.json');
  }

  Future<void> _loadJobs() async {
    try {
      final f = await _jobsFile();
      if (!await f.exists()) return;
      final list = jsonDecode(await f.readAsString()) as List;
      final jobs = list
          .map((e) => Job.fromJson(e as Map<String, dynamic>))
          .where((j) => File(j.musicPath).existsSync())
          .toList();
      if (mounted) setState(() => _jobs = jobs);
    } catch (_) {}
  }

  Future<void> _saveJobs() async {
    final f = await _jobsFile();
    await f.writeAsString(jsonEncode(_jobs.map((j) => j.toJson()).toList()));
  }

  Future<String> _ensureModel(String asset, String name) async {
    final dir = await getApplicationDocumentsDirectory();
    final file = File('${dir.path}/models/$name');
    if (await file.exists() && await file.length() > 1000000) return file.path;
    await file.parent.create(recursive: true);
    final data = await rootBundle.load(asset);
    await file.writeAsBytes(data.buffer.asUint8List(), flush: true);
    return file.path;
  }

  Future<void> _pickAndSeparate() async {
    final picked = await _engine.invokeMapMethod<String, dynamic>('pickAudio');
    if (picked == null || !mounted) return;
    await _separate(picked['path'] as String, picked['name'] as String? ?? 'أغنية');
  }

  Future<void> _sample() async {
    final dir = await getApplicationDocumentsDirectory();
    final file = File('${dir.path}/sample_mix.wav');
    if (!await file.exists()) {
      final data = await rootBundle.load('assets/sample/sample_mix.wav');
      await file.writeAsBytes(data.buffer.asUint8List(), flush: true);
    }
    await _separate(file.path, 'عيّنة تجريبية');
  }

  Future<void> _separate(String inputPath, String title) async {
    setState(() {
      _busy = true;
      _stage = 'تجهيز النموذج';
      _fraction = 0;
      _eta = 0;
    });
    try {
      final modelVoc = await _ensureModel(
          'assets/models/UVR-MDX-NET-Voc_FT.onnx', 'voc_ft.onnx');
      final modelFast = await _ensureModel(
          'assets/models/UVR_MDXNET_1_9703.onnx', 'mdx_9703.onnx');
      final docs = await getApplicationDocumentsDirectory();
      final id = DateTime.now().millisecondsSinceEpoch.toString();
      final outDir = Directory('${docs.path}/jobs/$id');
      await outDir.create(recursive: true);
      final res = await _engine.invokeMapMethod<String, dynamic>('separate', {
        'inputPath': inputPath,
        'outDir': outDir.path,
        'modelVocFt': modelVoc,
        'modelFast': modelFast,
      });
      if (res == null || !mounted) return;
      final job = Job(
        id: id,
        title: title.replaceAll(RegExp(r'\.(mp3|wav|m4a|ogg|flac|aac)$'), ''),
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
        createdAt: DateTime.now(),
      );
      setState(() {
        _jobs = [job, ..._jobs];
        _busy = false;
      });
      await _saveJobs();
      debugPrint('NAQAA_STUDIO_READY model=${job.modelUsed}');
      if (!mounted) return;
      await Navigator.of(context).push(
        MaterialPageRoute(builder: (_) => StudioScreen(job: job)),
      );
      _loadJobs();
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() => _busy = false);
      debugPrint('NAQAA_SEPARATE_ERROR ${e.code} ${e.message}');
      if (e.code != 'cancelled') _toast('حصلت مشكلة: ${e.message ?? e.code}');
    } catch (e) {
      if (!mounted) return;
      setState(() => _busy = false);
      _toast('حصلت مشكلة: $e');
    }
  }

  void _toast(String msg) {
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(msg)));
  }

  Future<void> _deleteJob(Job job) async {
    try {
      await Directory(File(job.musicPath).parent.path).delete(recursive: true);
    } catch (_) {}
    setState(() => _jobs = _jobs.where((j) => j.id != job.id).toList());
    await _saveJobs();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Scaffold(
      body: SafeArea(
        child: _busy
            ? _ProcessingView(
                stage: _stage,
                fraction: _fraction,
                eta: _eta,
                onCancel: () => _engine.invokeMethod('cancelSeparate'),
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
                                color: theme.colorScheme.outlineVariant),
                          ),
                        ),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            const Icon(Icons.graphic_eq_rounded, size: 40),
                            const SizedBox(height: 14),
                            Text('اختر أغنية وابدأ الفصل',
                                style: theme.textTheme.titleLarge),
                            const SizedBox(height: 6),
                            Text(
                              'موسيقى فقط للكاريوكي، أو صوت فقط، أو تحكّم في كل مسار بمنزلق. '
                              'الفصل تلقائي بأقوى نموذج يناسب جهازك، دون إنترنت ودون رفع ملفك لأي خادم.',
                              style: theme.textTheme.bodyMedium?.copyWith(
                                color: theme.colorScheme.onSurfaceVariant,
                                height: 1.6,
                              ),
                            ),
                            const SizedBox(height: 20),
                            SizedBox(
                              width: double.infinity,
                              child: FilledButton.icon(
                                onPressed: _pickAndSeparate,
                                icon: const Icon(Icons.library_music_rounded),
                                label: const Text('اختر أغنية من جهازك'),
                              ),
                            ),
                            const SizedBox(height: 10),
                            SizedBox(
                              width: double.infinity,
                              child: OutlinedButton.icon(
                                onPressed: _sample,
                                icon: const Icon(Icons.play_circle_outline_rounded),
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
                      Expanded(child: _FeatureChip(icon: Icons.mic_rounded, label: 'كاريوكي بالميكروفون')),
                      SizedBox(width: 10),
                      Expanded(child: _FeatureChip(icon: Icons.tune_rounded, label: 'منزلقان مستقلان')),
                      SizedBox(width: 10),
                      Expanded(child: _FeatureChip(icon: Icons.offline_bolt_rounded, label: 'دون إنترنت')),
                    ],
                  ),
                  const SizedBox(height: 28),
                  Text('مكتبتك', style: theme.textTheme.titleLarge),
                  const SizedBox(height: 12),
                  if (_jobs.isEmpty)
                    Card(
                      child: Padding(
                        padding: const EdgeInsets.all(22),
                        child: Column(
                          children: [
                            const SukoonLoadingAnimation(size: 72),
                            const SizedBox(height: 10),
                            Text(
                              'لسه ما فصلتش أغاني.\nأول أغنية تفصلها هتظهر هنا وتقدر ترجع لها في أي وقت.',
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
                  else
                    for (final job in _jobs)
                      Card(
                        child: ListTile(
                          leading: const CircleAvatar(
                            child: Icon(Icons.music_note_rounded),
                          ),
                          title: Text(job.title,
                              maxLines: 1, overflow: TextOverflow.ellipsis),
                          subtitle: Text(
                              '${fmtTime(job.durationMs)} • ${job.createdAt.day}/${job.createdAt.month}/${job.createdAt.year}'),
                          trailing: IconButton(
                            icon: const Icon(Icons.delete_outline_rounded),
                            tooltip: 'حذف',
                            onPressed: () => _deleteJob(job),
                          ),
                          onTap: () async {
                            await Navigator.of(context).push(MaterialPageRoute(
                                builder: (_) => StudioScreen(job: job)));
                            _loadJobs();
                          },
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
          Text(label,
              textAlign: TextAlign.center, style: theme.textTheme.labelMedium),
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
          Text('جاري فصل الصوت عن الموسيقى',
              style: theme.textTheme.titleLarge, textAlign: TextAlign.center),
          const SizedBox(height: 10),
          Text(stage.isEmpty ? 'تجهيز…' : stage,
              style: theme.textTheme.bodyLarge?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant)),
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
            'الفصل بيتم على جهازك، تقدر تسيب التطبيق شغال.\nالأغاني الطويلة بتاخد وقت أطول.',
            textAlign: TextAlign.center,
            style: theme.textTheme.bodyMedium?.copyWith(
                color: theme.colorScheme.onSurfaceVariant, height: 1.6),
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

// ---------------------------------------------------------------------------
// الاستوديو
// ---------------------------------------------------------------------------

class StudioScreen extends StatefulWidget {
  const StudioScreen({super.key, required this.job});
  final Job job;

  @override
  State<StudioScreen> createState() => _StudioScreenState();
}

class _StudioScreenState extends State<StudioScreen> {
  double _music = 1.0;
  double _vocals = 0.0;
  bool _playing = false;
  int _positionMs = 0;
  Timer? _timer;
  bool _recording = false;
  bool _exporting = false;
  double _micGain = 1.0;

  Job get job => widget.job;

  @override
  void initState() {
    super.initState();
    _loadPlayer();
    _timer = Timer.periodic(const Duration(milliseconds: 250), (_) async {
      if (!_playing) return;
      final state = await _engine.invokeMapMethod<String, dynamic>('playerPosition');
      final pos = (state?['positionMs'] as num?)?.toInt();
      if (!mounted || pos == null) return;
      setState(() => _positionMs = pos);
      if (pos >= job.durationMs - 200) {
        setState(() => _playing = false);
      }
    });
  }

  Future<void> _loadPlayer() async {
    await _engine.invokeMethod('playerLoad', {
      'vocalsPath': job.vocalsPath,
      'musicPath': job.musicPath,
    });
    await _applyGains();
  }

  Future<void> _applyGains() async {
    await _engine.invokeMethod('playerSetGains', {
      'vocalGain': _vocals,
      'musicGain': _music,
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    _engine.invokeMethod('playerPause');
    super.dispose();
  }

  Future<void> _togglePlay() async {
    if (_playing) {
      await _engine.invokeMethod('playerPause');
      setState(() => _playing = false);
    } else {
      if (_positionMs >= job.durationMs - 200) {
        await _engine.invokeMethod('playerSeek', {'positionMs': 0});
        _positionMs = 0;
      }
      await _engine.invokeMethod('playerPlay');
      setState(() => _playing = true);
    }
  }

  Future<void> _seek(int ms) async {
    final target = ms.clamp(0, job.durationMs);
    await _engine.invokeMethod('playerSeek', {'positionMs': target});
    setState(() => _positionMs = target);
  }

  void _preset(double music, double vocals) {
    setState(() {
      _music = music;
      _vocals = vocals;
    });
    _applyGains();
  }

  String _safeName(String s) =>
      s.replaceAll(RegExp(r'[^\w\u0600-\u06FF -]+'), '').trim();

  Future<String> _exportToTemp(String kind, String format) async {
    final dir = await getTemporaryDirectory();
    final label = kind == 'music'
        ? 'موسيقى'
        : kind == 'vocals'
            ? 'صوت'
            : 'مزيج';
    final out = '${dir.path}/${_safeName(job.title)} - $label.$format';
    final res = await _engine.invokeMapMethod<String, dynamic>('exportMix', {
      'vocalsPath': job.vocalsPath,
      'musicPath': job.musicPath,
      'outPath': out,
      'vocalGain': kind == 'vocals' ? 1.0 : (kind == 'music' ? 0.0 : _vocals),
      'musicGain': kind == 'music' ? 1.0 : (kind == 'vocals' ? 0.0 : _music),
      'format': format,
    });
    return res?['path'] as String? ?? out;
  }

  Future<void> _export(String kind, String format) async {
    setState(() => _exporting = true);
    try {
      final path = await _exportToTemp(kind, format);
      final saved = await _engine
          .invokeMapMethod<String, dynamic>('saveToDownloads', {'path': path});
      if (!mounted) return;
      _toast('اتحفظ في التنزيلات/Naqaa: ${saved?['name'] ?? path.split('/').last}');
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة في الحفظ: ${e.message ?? e.code}');
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  Future<void> _share(String kind) async {
    try {
      final path = await _exportToTemp(kind, 'mp3');
      await _engine.invokeMethod('shareFile', {'path': path});
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة في المشاركة: ${e.message ?? e.code}');
    }
  }

  Future<void> _toggleRecord() async {
    if (_recording) {
      final res = await _engine.invokeMapMethod<String, dynamic>('recordStop');
      await _engine.invokeMethod('playerPause');
      if (!mounted) return;
      setState(() {
        _recording = false;
        _playing = false;
      });
      final path = res?['path'] as String?;
      if (path != null) {
        job.karaokePath = path;
        _toast('اتسجل صوتك. احفظ الكاريوكي كاملًا من الزر تحت.');
      }
    } else {
      try {
        await _engine.invokeMapMethod<String, dynamic>('recordStart', {
          'outPath': '${File(job.musicPath).parent.path}/karaoke_mic.wav',
        });
      } on PlatformException catch (e) {
        if (mounted) {
          _toast(e.code == 'PERMISSION_DENIED'
              ? 'وافق على إذن الميكروفون واضغط تسجيل تاني.'
              : 'مشكلة في التسجيل: ${e.message ?? e.code}');
        }
        return;
      }
      _preset(1.0, 0.0);
      await _engine.invokeMethod('playerSeek', {'positionMs': 0});
      await _engine.invokeMethod('playerPlay');
      if (!mounted) return;
      setState(() {
        _recording = true;
        _playing = true;
        _positionMs = 0;
      });
    }
  }

  Future<void> _saveKaraoke() async {
    if (job.karaokePath == null) return;
    setState(() => _exporting = true);
    try {
      final dir = await getTemporaryDirectory();
      final out = '${dir.path}/${_safeName(job.title)} - كاريوكي بصوتي.mp3';
      final res = await _engine.invokeMapMethod<String, dynamic>('mixKaraoke', {
        'recordPath': job.karaokePath,
        'musicPath': job.musicPath,
        'outPath': out,
        'musicGain': _music == 0 ? 1.0 : _music,
        'micGain': _micGain,
        'format': 'mp3',
      });
      final path = res?['path'] as String? ?? out;
      final saved = await _engine
          .invokeMapMethod<String, dynamic>('saveToDownloads', {'path': path});
      if (!mounted) return;
      _toast('اتحفظ الكاريوكي في التنزيلات/Naqaa: ${saved?['name'] ?? ''}');
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة: ${e.message ?? e.code}');
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  void _toast(String msg) {
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(msg)));
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final progress = job.durationMs == 0
        ? 0.0
        : (_positionMs / job.durationMs).clamp(0.0, 1.0);
    return Scaffold(
      appBar: AppBar(
        title: Text(job.title, maxLines: 1, overflow: TextOverflow.ellipsis),
      ),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.fromLTRB(20, 8, 20, 36),
          children: [
            Row(
              children: [
                const SukoonSeedDot(),
                const SizedBox(width: 8),
                Text('استوديو الفصل', style: theme.textTheme.titleLarge),
                const Spacer(),
                Text(fmtTime(job.durationMs),
                    style: theme.textTheme.labelLarge?.copyWith(
                        color: theme.colorScheme.onSurfaceVariant)),
              ],
            ),
            const SizedBox(height: 16),
            _TrackCard(
              title: 'الموسيقى',
              icon: Icons.piano_rounded,
              peaks: job.peaksMusic,
              progress: progress,
              gain: _music,
              color: theme.colorScheme.primary,
              onSeek: (f) => _seek((f * job.durationMs).round()),
              onGain: (v) {
                setState(() => _music = v);
                _applyGains();
              },
            ),
            const SizedBox(height: 14),
            _TrackCard(
              title: 'الصوت',
              icon: Icons.mic_rounded,
              peaks: job.peaksVocals,
              progress: progress,
              gain: _vocals,
              color: theme.colorScheme.tertiary,
              onSeek: (f) => _seek((f * job.durationMs).round()),
              onGain: (v) {
                setState(() => _vocals = v);
                _applyGains();
              },
            ),
            const SizedBox(height: 16),
            Wrap(
              spacing: 10,
              runSpacing: 10,
              children: [
                ChoiceChip(
                  label: const Text('موسيقى فقط'),
                  selected: _music == 1 && _vocals == 0,
                  onSelected: (_) => _preset(1, 0),
                ),
                ChoiceChip(
                  label: const Text('صوت فقط'),
                  selected: _music == 0 && _vocals == 1,
                  onSelected: (_) => _preset(0, 1),
                ),
                ChoiceChip(
                  label: const Text('الأغنية كاملة'),
                  selected: _music == 1 && _vocals == 1,
                  onSelected: (_) => _preset(1, 1),
                ),
                ChoiceChip(
                  label: const Text('كاريوكي خفيف'),
                  selected: _music == 1 && _vocals == 0.25,
                  onSelected: (_) => _preset(1, 0.25),
                ),
              ],
            ),
            const SizedBox(height: 20),
            Row(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                IconButton.filledTonal(
                  icon: const Icon(Icons.replay_10_rounded),
                  tooltip: 'رجوع ١٠ ثوانٍ',
                  onPressed: () => _seek(_positionMs - 10000),
                ),
                const SizedBox(width: 18),
                FilledButton(
                  onPressed: _togglePlay,
                  style: FilledButton.styleFrom(
                    shape: const CircleBorder(),
                    padding: const EdgeInsets.all(20),
                  ),
                  child: Icon(
                    _playing ? Icons.pause_rounded : Icons.play_arrow_rounded,
                    size: 34,
                  ),
                ),
                const SizedBox(width: 18),
                IconButton.filledTonal(
                  icon: const Icon(Icons.forward_10_rounded),
                  tooltip: 'تقديم ١٠ ثوانٍ',
                  onPressed: () => _seek(_positionMs + 10000),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Center(
              child: Text(
                '${fmtTime(_positionMs)} / ${fmtTime(job.durationMs)}',
                style: theme.textTheme.labelLarge?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant),
              ),
            ),
            const SizedBox(height: 24),
            Text('حفظ ومشاركة', style: theme.textTheme.titleMedium),
            const SizedBox(height: 12),
            if (_exporting) const LinearProgressIndicator(),
            _SaveRow(
              label: 'موسيقى فقط',
              onMp3: () => _export('music', 'mp3'),
              onWav: () => _export('music', 'wav'),
              onShare: () => _share('music'),
            ),
            _SaveRow(
              label: 'صوت فقط',
              onMp3: () => _export('vocals', 'mp3'),
              onWav: () => _export('vocals', 'wav'),
              onShare: () => _share('vocals'),
            ),
            _SaveRow(
              label: 'المزيج الحالي كما تسمعه',
              onMp3: () => _export('mix', 'mp3'),
              onWav: () => _export('mix', 'wav'),
              onShare: () => _share('mix'),
            ),
            const SizedBox(height: 26),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(20),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Icon(Icons.mic_rounded,
                            color: theme.colorScheme.primary),
                        const SizedBox(width: 10),
                        Text('غنّي فوق الموسيقى',
                            style: theme.textTheme.titleMedium),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'سجّل صوتك بالميكروفون والموسيقى شغالة، وبعدين احفظ '
                      'الكاريوكي كاملًا بصوتك.',
                      style: theme.textTheme.bodyMedium?.copyWith(
                          color: theme.colorScheme.onSurfaceVariant,
                          height: 1.6),
                    ),
                    const SizedBox(height: 16),
                    SizedBox(
                      width: double.infinity,
                      child: FilledButton.icon(
                        onPressed: _toggleRecord,
                        icon: Icon(_recording
                            ? Icons.stop_rounded
                            : Icons.fiber_manual_record_rounded),
                        label: Text(_recording
                            ? 'إيقاف التسجيل'
                            : 'ابدأ التسجيل مع الموسيقى'),
                      ),
                    ),
                    if (job.karaokePath != null) ...[
                      const SizedBox(height: 16),
                      Row(
                        children: [
                          const Text('مستوى صوتك'),
                          Expanded(
                            child: Slider(
                              value: _micGain,
                              min: 0,
                              max: 2,
                              onChanged: (v) => setState(() => _micGain = v),
                            ),
                          ),
                          Text('${(_micGain * 100).round()}٪'),
                        ],
                      ),
                      SizedBox(
                        width: double.infinity,
                        child: OutlinedButton.icon(
                          onPressed: _exporting ? null : _saveKaraoke,
                          icon: const Icon(Icons.save_rounded),
                          label: const Text('حفظ الكاريوكي بصوتك'),
                        ),
                      ),
                    ],
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _SaveRow extends StatelessWidget {
  const _SaveRow({
    required this.label,
    required this.onMp3,
    required this.onWav,
    required this.onShare,
  });

  final String label;
  final VoidCallback onMp3;
  final VoidCallback onWav;
  final VoidCallback onShare;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: Row(
        children: [
          Expanded(child: Text(label)),
          OutlinedButton(onPressed: onMp3, child: const Text('MP3')),
          const SizedBox(width: 8),
          OutlinedButton(onPressed: onWav, child: const Text('WAV')),
          IconButton(
            icon: const Icon(Icons.share_rounded),
            tooltip: 'مشاركة',
            onPressed: onShare,
          ),
        ],
      ),
    );
  }
}

class _TrackCard extends StatelessWidget {
  const _TrackCard({
    required this.title,
    required this.icon,
    required this.peaks,
    required this.progress,
    required this.gain,
    required this.color,
    required this.onSeek,
    required this.onGain,
  });

  final String title;
  final IconData icon;
  final List<double> peaks;
  final double progress;
  final double gain;
  final Color color;
  final ValueChanged<double> onSeek;
  final ValueChanged<double> onGain;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Card(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(18, 16, 18, 10),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(icon, color: color),
                const SizedBox(width: 10),
                Text(title, style: theme.textTheme.titleMedium),
                const Spacer(),
                Text('${(gain * 100).round()}٪',
                    style: theme.textTheme.labelLarge),
              ],
            ),
            const SizedBox(height: 12),
            LayoutBuilder(
              builder: (context, constraints) {
                return GestureDetector(
                  onTapDown: (d) => onSeek(
                      (d.localPosition.dx / constraints.maxWidth)
                          .clamp(0.0, 1.0)),
                  child: CustomPaint(
                    size: Size(constraints.maxWidth, 64),
                    painter: _WavePainter(
                      peaks: peaks,
                      progress: progress,
                      color: color,
                      dim: theme.colorScheme.surfaceContainerHighest,
                    ),
                  ),
                );
              },
            ),
            Slider(
              value: gain,
              min: 0,
              max: 1,
              onChanged: onGain,
            ),
          ],
        ),
      ),
    );
  }
}

class _WavePainter extends CustomPainter {
  _WavePainter({
    required this.peaks,
    required this.progress,
    required this.color,
    required this.dim,
  });

  final List<double> peaks;
  final double progress;
  final Color color;
  final Color dim;

  @override
  void paint(Canvas canvas, Size size) {
    if (peaks.isEmpty) return;
    final barW = size.width / peaks.length;
    final paint = Paint()..strokeCap = StrokeCap.round;
    for (var i = 0; i < peaks.length; i++) {
      final x = (i + 0.5) * barW;
      final h = math.max(3.0, peaks[i].clamp(0.0, 1.0) * size.height);
      paint.color = (i / peaks.length) <= progress ? color : dim;
      paint.strokeWidth = math.max(1.5, barW * 0.55);
      canvas.drawLine(
        Offset(x, (size.height - h) / 2),
        Offset(x, (size.height + h) / 2),
        paint,
      );
    }
  }

  @override
  bool shouldRepaint(_WavePainter old) =>
      old.progress != progress || old.peaks != peaks || old.color != color;
}
