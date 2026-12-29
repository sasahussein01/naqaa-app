import 'dart:async';
import 'dart:io';
import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';
import 'package:sukoon_ui/sukoon_ui.dart';

import 'job_store.dart';

/// استوديو الفصل: منزلقان مستقلان، حفظ/مشاركة صوت، كاريوكي،
/// وتصدير فيديو بنفس الصورة إن كان العمل فيديو.
/// مواضع المنزلقات وموضع التشغيل تُحفظ لكل عمل وتُستعاد عند الفتح.
class StudioScreen extends StatefulWidget {
  const StudioScreen({super.key, required this.job, required this.onPersist});

  final Job job;

  /// حفظ المكتبة بعد تغيير المنزلقات/الموضع/الكاريوكي.
  final Future<void> Function() onPersist;

  @override
  State<StudioScreen> createState() => _StudioScreenState();
}

class _StudioScreenState extends State<StudioScreen> {
  late double _music;
  late double _vocals;
  bool _playing = false;
  int _positionMs = 0;
  Timer? _timer;
  Timer? _persistDebounce;
  bool _recording = false;
  bool _exporting = false;
  double _micGain = 1.0;

  // تصدير الفيديو
  StreamSubscription<dynamic>? _progressSub;
  bool _videoExporting = false;
  String _videoStage = '';
  double _videoFraction = 0;

  Job get job => widget.job;

  @override
  void initState() {
    super.initState();
    _music = job.musicGain.clamp(0.0, 1.0);
    _vocals = job.vocalGain.clamp(0.0, 1.0);
    _positionMs = job.lastPositionMs.clamp(0, job.durationMs);
    if (_positionMs >= job.durationMs - 1000) _positionMs = 0;
    _loadPlayer();
    _timer = Timer.periodic(const Duration(milliseconds: 250), (_) async {
      if (!_playing) return;
      final state = await engineChannel.invokeMapMethod<String, dynamic>(
        'playerPosition',
      );
      final pos = (state?['positionMs'] as num?)?.toInt();
      if (!mounted || pos == null) return;
      setState(() => _positionMs = pos);
      if (pos >= job.durationMs - 200) {
        setState(() => _playing = false);
        _positionMs = 0;
        _persist();
      }
    });
    _progressSub = progressEvents.listen((event) {
      if (!mounted || event is! Map || !_videoExporting) return;
      final stage = event['stage'] as String?;
      if (stage != 'videoAudio' && stage != 'videoMux') return;
      setState(() {
        _videoStage = stage == 'videoAudio'
            ? 'تجهيز الصوت المختار'
            : 'دمج الصوت مع الصورة';
        _videoFraction =
            (event['fraction'] as num?)?.toDouble() ?? _videoFraction;
      });
    });
  }

  Future<void> _loadPlayer() async {
    await engineChannel.invokeMethod('playerLoad', {
      'vocalsPath': job.vocalsPath,
      'musicPath': job.musicPath,
    });
    await _applyGains();
    if (_positionMs > 0) {
      await engineChannel.invokeMethod('playerSeek', {
        'positionMs': _positionMs,
      });
    }
  }

  Future<void> _applyGains() async {
    await engineChannel.invokeMethod('playerSetGains', {
      'vocalGain': _vocals,
      'musicGain': _music,
    });
  }

  /// حفظ المنزلقات والموضع في العمل (مؤجل قليلًا أثناء السحب).
  void _persist({bool immediate = false}) {
    job.musicGain = _music;
    job.vocalGain = _vocals;
    job.lastPositionMs = _positionMs;
    _persistDebounce?.cancel();
    if (immediate) {
      widget.onPersist();
    } else {
      _persistDebounce = Timer(
        const Duration(milliseconds: 600),
        widget.onPersist,
      );
    }
  }

  @override
  void dispose() {
    _timer?.cancel();
    _persistDebounce?.cancel();
    _progressSub?.cancel();
    job.musicGain = _music;
    job.vocalGain = _vocals;
    job.lastPositionMs = _positionMs;
    widget.onPersist();
    engineChannel.invokeMethod('playerPause');
    super.dispose();
  }

  Future<void> _togglePlay() async {
    if (_playing) {
      await engineChannel.invokeMethod('playerPause');
      setState(() => _playing = false);
      _persist(immediate: true);
    } else {
      if (_positionMs >= job.durationMs - 200) {
        await engineChannel.invokeMethod('playerSeek', {'positionMs': 0});
        _positionMs = 0;
      }
      await engineChannel.invokeMethod('playerPlay');
      setState(() => _playing = true);
    }
  }

  Future<void> _seek(int ms) async {
    final target = ms.clamp(0, job.durationMs);
    await engineChannel.invokeMethod('playerSeek', {'positionMs': target});
    setState(() => _positionMs = target);
    _persist();
  }

  void _preset(double music, double vocals) {
    setState(() {
      _music = music;
      _vocals = vocals;
    });
    _applyGains();
    _persist();
  }

  String _safeName(String s) =>
      s.replaceAll(RegExp(r'[^\w\u0600-\u06FF -]+'), '').trim();

  (double, double) _gainsFor(String kind) => switch (kind) {
    'music' => (0.0, 1.0),
    'vocals' => (1.0, 0.0),
    _ => (_vocals, _music),
  };

  String _labelFor(String kind) => switch (kind) {
    'music' => 'موسيقى فقط',
    'vocals' => 'صوت فقط',
    _ => 'مزيج',
  };

  Future<String> _exportToTemp(String kind, String format) async {
    final dir = await getTemporaryDirectory();
    final (vocalGain, musicGain) = _gainsFor(kind);
    final out =
        '${dir.path}/${_safeName(job.title)} - ${_labelFor(kind)}.$format';
    final res = await engineChannel.invokeMapMethod<String, dynamic>(
      'exportMix',
      {
        'vocalsPath': job.vocalsPath,
        'musicPath': job.musicPath,
        'outPath': out,
        'vocalGain': vocalGain,
        'musicGain': musicGain,
        'format': format,
      },
    );
    return res?['path'] as String? ?? out;
  }

  Future<void> _export(String kind, String format) async {
    setState(() => _exporting = true);
    try {
      final path = await _exportToTemp(kind, format);
      final saved = await engineChannel.invokeMapMethod<String, dynamic>(
        'saveToDownloads',
        {'path': path},
      );
      if (!mounted) return;
      _toast(
        'اتحفظ في ${saved?['folder'] ?? 'التنزيلات/Naqaa'}: ${saved?['name'] ?? path.split('/').last}',
      );
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة في الحفظ: ${e.message ?? e.code}');
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  Future<void> _share(String kind) async {
    try {
      final path = await _exportToTemp(kind, 'mp3');
      await engineChannel.invokeMethod('shareFile', {'path': path});
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة في المشاركة: ${e.message ?? e.code}');
    }
  }

  // ---------------------------------------------------------------------
  // تصدير الفيديو: نفس الصورة + الصوت المختار
  // ---------------------------------------------------------------------

  Future<String?> _exportVideoToTemp(String kind) async {
    if (!job.hasSource) {
      _toast('الملف الأصلي للفيديو غير موجود، فلا يمكن تصدير فيديو.');
      return null;
    }
    await engineChannel.invokeMethod('playerPause');
    if (mounted) setState(() => _playing = false);
    final dir = await getTemporaryDirectory();
    final (vocalGain, musicGain) = _gainsFor(kind);
    final out = '${dir.path}/${_safeName(job.title)} - ${_labelFor(kind)}.mp4';
    setState(() {
      _videoExporting = true;
      _videoStage = 'تجهيز الصوت المختار';
      _videoFraction = 0;
    });
    try {
      final res = await engineChannel.invokeMapMethod<String, dynamic>(
        'exportVideo',
        {
          'sourceVideoPath': job.sourcePath,
          'vocalsPath': job.vocalsPath,
          'musicPath': job.musicPath,
          'outPath': out,
          'vocalGain': vocalGain,
          'musicGain': musicGain,
          'trimStartMs': job.trimStartMs,
          'trimEndMs': job.trimEndMs,
        },
      );
      debugPrint(
        'NAQAA_VIDEO_EXPORTED transcoded=${res?['transcoded']} ${res?['width']}x${res?['height']}',
      );
      return res?['path'] as String? ?? out;
    } on PlatformException catch (e) {
      if (mounted && e.code.toLowerCase() != 'cancelled') {
        _toast('مشكلة في تصدير الفيديو: ${e.message ?? e.code}');
      } else if (mounted) {
        _toast('أُلغي تصدير الفيديو، ولم يُحفظ شيء ناقص.');
      }
      return null;
    } finally {
      if (mounted) setState(() => _videoExporting = false);
    }
  }

  Future<void> _exportVideo(String kind) async {
    final path = await _exportVideoToTemp(kind);
    if (path == null || !mounted) return;
    try {
      final saved = await engineChannel.invokeMapMethod<String, dynamic>(
        'saveToDownloads',
        {'path': path},
      );
      if (!mounted) return;
      _toast(
        'اتحفظ الفيديو في ${saved?['folder'] ?? 'الأفلام/Naqaa'}: ${saved?['name'] ?? path.split('/').last}',
      );
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة في الحفظ: ${e.message ?? e.code}');
    }
  }

  Future<void> _shareVideo(String kind) async {
    final path = await _exportVideoToTemp(kind);
    if (path == null) return;
    try {
      await engineChannel.invokeMethod('shareFile', {'path': path});
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة في المشاركة: ${e.message ?? e.code}');
    }
  }

  // ---------------------------------------------------------------------
  // الكاريوكي
  // ---------------------------------------------------------------------

  Future<void> _toggleRecord() async {
    if (_recording) {
      final res = await engineChannel.invokeMapMethod<String, dynamic>(
        'recordStop',
      );
      await engineChannel.invokeMethod('playerPause');
      if (!mounted) return;
      setState(() {
        _recording = false;
        _playing = false;
      });
      final path = res?['path'] as String?;
      if (path != null) {
        job.karaokePath = path;
        _persist(immediate: true);
        _toast('اتسجل صوتك. احفظ الكاريوكي كاملًا من الزر تحت.');
      }
    } else {
      try {
        await engineChannel.invokeMapMethod<String, dynamic>('recordStart', {
          'outPath': '${job.dir.path}/karaoke_mic.wav',
        });
      } on PlatformException catch (e) {
        if (mounted) {
          _toast(
            e.code == 'PERMISSION_DENIED'
                ? 'وافق على إذن الميكروفون واضغط تسجيل تاني.'
                : 'مشكلة في التسجيل: ${e.message ?? e.code}',
          );
        }
        return;
      }
      _preset(1.0, 0.0);
      await engineChannel.invokeMethod('playerSeek', {'positionMs': 0});
      await engineChannel.invokeMethod('playerPlay');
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
      final res = await engineChannel.invokeMapMethod<String, dynamic>(
        'mixKaraoke',
        {
          'recordPath': job.karaokePath,
          'musicPath': job.musicPath,
          'outPath': out,
          'musicGain': _music == 0 ? 1.0 : _music,
          'micGain': _micGain,
          'format': 'mp3',
        },
      );
      final path = res?['path'] as String? ?? out;
      final saved = await engineChannel.invokeMapMethod<String, dynamic>(
        'saveToDownloads',
        {'path': path},
      );
      if (!mounted) return;
      _toast(
        'اتحفظ الكاريوكي في ${saved?['folder'] ?? 'التنزيلات/Naqaa'}: ${saved?['name'] ?? ''}',
      );
    } on PlatformException catch (e) {
      if (mounted) _toast('مشكلة: ${e.message ?? e.code}');
    } finally {
      if (mounted) setState(() => _exporting = false);
    }
  }

  void _toast(String msg) {
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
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
                Text(
                  fmtTime(job.durationMs),
                  style: theme.textTheme.labelLarge?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
            if (job.isVideo &&
                job.thumbnailPath != null &&
                File(job.thumbnailPath!).existsSync()) ...[
              const SizedBox(height: 16),
              ClipRRect(
                borderRadius: BorderRadius.circular(24),
                child: Image.file(
                  File(job.thumbnailPath!),
                  height: 190,
                  width: double.infinity,
                  fit: BoxFit.cover,
                ),
              ),
            ],
            if (job.isTrimmed) ...[
              const SizedBox(height: 10),
              Text(
                'مقطع مقصوص من ${fmtTime(job.trimStartMs)}'
                '${job.trimEndMs > 0 ? ' إلى ${fmtTime(job.trimEndMs)}' : ''} من الملف الأصلي',
                style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
            ],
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
                _persist();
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
                _persist();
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
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
            ),
            if (job.isVideo) ...[
              const SizedBox(height: 26),
              Text(
                'تصدير فيديو بنفس الصورة',
                style: theme.textTheme.titleMedium,
              ),
              const SizedBox(height: 6),
              Text(
                'فيديو جديد MP4 بنفس الصورة والصوت الذي تختاره، '
                'يُحفظ في الأفلام/Naqaa.',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                  height: 1.6,
                ),
              ),
              const SizedBox(height: 14),
              if (_videoExporting) ...[
                ClipRRect(
                  borderRadius: BorderRadius.circular(99),
                  child: LinearProgressIndicator(
                    value: _videoFraction > 0
                        ? _videoFraction.clamp(0.0, 1.0)
                        : null,
                    minHeight: 10,
                  ),
                ),
                const SizedBox(height: 10),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        '$_videoStage… ${(_videoFraction.clamp(0.0, 1.0) * 100).round()}٪',
                        style: theme.textTheme.titleSmall,
                      ),
                    ),
                    OutlinedButton.icon(
                      onPressed: () =>
                          engineChannel.invokeMethod('cancelVideoExport'),
                      icon: const Icon(Icons.close_rounded),
                      label: const Text('إلغاء'),
                    ),
                  ],
                ),
                const SizedBox(height: 12),
              ],
              _VideoExportRow(
                label: 'فيديو بالموسيقى فقط',
                enabled: !_videoExporting,
                onExport: () => _exportVideo('music'),
                onShare: () => _shareVideo('music'),
              ),
              _VideoExportRow(
                label: 'فيديو بالصوت فقط',
                enabled: !_videoExporting,
                onExport: () => _exportVideo('vocals'),
                onShare: () => _shareVideo('vocals'),
              ),
              _VideoExportRow(
                label: 'فيديو بالمزيج الحالي كما تسمعه',
                enabled: !_videoExporting,
                onExport: () => _exportVideo('mix'),
                onShare: () => _shareVideo('mix'),
              ),
            ],
            const SizedBox(height: 24),
            Text('حفظ ومشاركة الصوت', style: theme.textTheme.titleMedium),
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
                        Icon(
                          Icons.mic_rounded,
                          color: theme.colorScheme.primary,
                        ),
                        const SizedBox(width: 10),
                        Text(
                          'غنّي فوق الموسيقى',
                          style: theme.textTheme.titleMedium,
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'سجّل صوتك بالميكروفون والموسيقى شغالة، وبعدين احفظ '
                      'الكاريوكي كاملًا بصوتك.',
                      style: theme.textTheme.bodyMedium?.copyWith(
                        color: theme.colorScheme.onSurfaceVariant,
                        height: 1.6,
                      ),
                    ),
                    const SizedBox(height: 16),
                    SizedBox(
                      width: double.infinity,
                      child: FilledButton.icon(
                        onPressed: _toggleRecord,
                        icon: Icon(
                          _recording
                              ? Icons.stop_rounded
                              : Icons.fiber_manual_record_rounded,
                        ),
                        label: Text(
                          _recording
                              ? 'إيقاف التسجيل'
                              : 'ابدأ التسجيل مع الموسيقى',
                        ),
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

class _VideoExportRow extends StatelessWidget {
  const _VideoExportRow({
    required this.label,
    required this.enabled,
    required this.onExport,
    required this.onShare,
  });

  final String label;
  final bool enabled;
  final VoidCallback onExport;
  final VoidCallback onShare;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: Row(
        children: [
          const Icon(Icons.movie_rounded),
          const SizedBox(width: 10),
          Expanded(child: Text(label)),
          FilledButton.tonal(
            onPressed: enabled ? onExport : null,
            child: const Text('حفظ MP4'),
          ),
          IconButton(
            icon: const Icon(Icons.share_rounded),
            tooltip: 'مشاركة الفيديو',
            onPressed: enabled ? onShare : null,
          ),
        ],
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
                Text(
                  '${(gain * 100).round()}٪',
                  style: theme.textTheme.labelLarge,
                ),
              ],
            ),
            const SizedBox(height: 12),
            LayoutBuilder(
              builder: (context, constraints) {
                return GestureDetector(
                  onTapDown: (d) => onSeek(
                    (d.localPosition.dx / constraints.maxWidth).clamp(0.0, 1.0),
                  ),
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
            Slider(value: gain, min: 0, max: 1, onChanged: onGain),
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
