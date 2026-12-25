import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const FavoriteDownloaderApp());
}

class FavoriteDownloaderApp extends StatelessWidget {
  const FavoriteDownloaderApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Favorite Downloader',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        brightness: Brightness.dark,
        colorSchemeSeed: Colors.tealAccent,
        scaffoldBackgroundColor: const Color(0xFF0F141A),
      ),
      home: const HomeScreen(),
    );
  }
}

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  static const MethodChannel _methodChannel =
      MethodChannel('com.favorite.downloader/methods');
  static const EventChannel _downloadProgressChannel =
      EventChannel('com.favorite.downloader/progress');
  static const EventChannel _audioProgressChannel =
      EventChannel('com.favorite.downloader/audio_progress');

  final TextEditingController _urlController = TextEditingController();
  final TextEditingController _startController =
      TextEditingController(text: '00:00');
  final TextEditingController _endController =
      TextEditingController(text: '00:30');
  final TextEditingController _cutNameController =
      TextEditingController(text: 'ringtone_cut');

  StreamSubscription? _downloadSub;
  StreamSubscription? _audioSub;

  // Engine & Download State
  bool _engineReady = false;
  bool _hasStoragePermission = true;
  bool _isDownloading = false;
  double _downloadProgress = 0.0;
  String _statusTitle = 'انجن لوڈ ہو رہا ہے (Python + yt-dlp + FFmpeg)...';
  String _statusDetail = 'براہ کرم چند سیکنڈ انتظار کریں';
  String _etaText = '';

  // Files & Cutter Timeline / Playback State
  List<Map<String, String>> _downloadedFiles = [];
  String? _selectedFilePath;
  bool _isLoadingAudio = false;
  bool _audioLoaded = false;
  bool _isPlaying = false;
  bool _isPreviewingCut = false;
  bool _isCutting = false;

  int _durationMs = 0;
  int _positionMs = 0;
  int _startMs = 0;
  int _endMs = 30000;
  String _cutStatus = '';

  @override
  void initState() {
    super.initState();
    _listenToDownloadProgress();
    _listenToAudioProgress();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _initBackend();
    });
  }

  @override
  void dispose() {
    _downloadSub?.cancel();
    _audioSub?.cancel();
    _methodChannel.invokeMethod('audioStop').catchError((_) {});
    _urlController.dispose();
    _startController.dispose();
    _endController.dispose();
    _cutNameController.dispose();
    super.dispose();
  }

  void _listenToDownloadProgress() {
    _downloadSub =
        _downloadProgressChannel.receiveBroadcastStream().listen((event) {
      if (!mounted || event is! Map) return;
      final double pct = (event['progress'] as num?)?.toDouble() ?? -1.0;
      final int eta = (event['eta'] as num?)?.toInt() ?? -1;
      final String line = (event['line'] as String?) ?? '';

      setState(() {
        if (pct >= 0) {
          _downloadProgress = (pct / 100.0).clamp(0.0, 1.0);
          final remaining = (100.0 - pct).clamp(0.0, 100.0);
          _statusTitle =
              'ڈاؤن لوڈ ہو رہا ہے: ${pct.toStringAsFixed(1)}% مکمل | ${remaining.toStringAsFixed(1)}% باقی';
        }
        if (eta >= 0) {
          _etaText = 'باقی وقت: ${_formatEta(eta)}';
        }
        if (line.isNotEmpty) {
          _statusDetail = line;
        }
      });
    }, onError: (_) {});
  }

  void _listenToAudioProgress() {
    _audioSub = _audioProgressChannel.receiveBroadcastStream().listen((event) {
      if (!mounted || event is! Map) return;
      final int pos = (event['position'] as num?)?.toInt() ?? _positionMs;
      final int dur = (event['duration'] as num?)?.toInt() ?? _durationMs;
      final bool playing = (event['isPlaying'] as bool?) ?? false;

      setState(() {
        _positionMs = pos.clamp(0, dur > 0 ? dur : pos);
        if (dur > 0) _durationMs = dur;
        _isPlaying = playing;
        if (!playing) {
          _isPreviewingCut = false;
        }
      });
    }, onError: (_) {});
  }

  String _formatEta(int seconds) {
    final m = seconds ~/ 60;
    final s = seconds % 60;
    return m > 0 ? '${m}m ${s}s' : '${s}s';
  }

  String _formatMs(int ms) {
    final totalSeconds = (ms / 1000).floor().clamp(0, 359999);
    final h = totalSeconds ~/ 3600;
    final m = (totalSeconds % 3600) ~/ 60;
    final s = totalSeconds % 60;
    final mm = m.toString().padLeft(2, '0');
    final ss = s.toString().padLeft(2, '0');
    if (h > 0) {
      return '${h.toString().padLeft(2, '0')}:$mm:$ss';
    }
    return '$mm:$ss';
  }

  int? _parseTimeToMs(String text) {
    final parts = text.trim().split(':');
    if (parts.length == 2) {
      final m = int.tryParse(parts[0]);
      final s = int.tryParse(parts[1]);
      if (m != null && s != null && m >= 0 && s >= 0 && s < 60) {
        return (m * 60 + s) * 1000;
      }
    } else if (parts.length == 3) {
      final h = int.tryParse(parts[0]);
      final m = int.tryParse(parts[1]);
      final s = int.tryParse(parts[2]);
      if (h != null &&
          m != null &&
          s != null &&
          h >= 0 &&
          m >= 0 &&
          m < 60 &&
          s >= 0 &&
          s < 60) {
        return (h * 3600 + m * 60 + s) * 1000;
      }
    }
    return null;
  }

  Future<void> _checkStoragePermission() async {
    try {
      final bool granted =
          await _methodChannel.invokeMethod('hasStoragePermission') == true;
      if (!mounted) return;
      setState(() {
        _hasStoragePermission = granted;
      });
    } catch (_) {}
  }

  Future<void> _requestStoragePermission() async {
    try {
      await _methodChannel.invokeMethod('requestPermission');
      await Future.delayed(const Duration(seconds: 1));
      await _checkStoragePermission();
      await _loadDownloadedFiles();
    } catch (_) {}
  }

  Future<void> _initBackend() async {
    await _checkStoragePermission();
    try {
      await _methodChannel.invokeMethod('initEngine');
      await _loadDownloadedFiles();
      if (!mounted) return;
      setState(() {
        _engineReady = true;
        _statusTitle = 'تیار ہے (Ready)';
        _statusDetail = 'اوپر کوئی بھی ویڈیو یا گانے کا لنک پیسٹ کریں';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _statusTitle = 'انجن لوڈ کرنے میں مسئلہ آیا';
        _statusDetail = e.toString();
      });
    }
  }

  Future<void> _loadDownloadedFiles({String? selectPath}) async {
    try {
      final List<dynamic> result =
          await _methodChannel.invokeMethod('listFiles');
      final files =
          result.map((e) => Map<String, String>.from(e as Map)).toList();
      if (!mounted) return;

      String? target = selectPath ?? _selectedFilePath;
      if (files.isEmpty) {
        target = null;
      } else if (target == null || !files.any((f) => f['path'] == target)) {
        target = files.first['path'];
      }

      setState(() {
        _downloadedFiles = files;
        _selectedFilePath = target;
      });

      if (target != null) {
        await _loadAudioForCutter(target);
      }
    } catch (_) {}
  }

  Future<void> _loadAudioForCutter(String path) async {
    setState(() {
      _isLoadingAudio = true;
      _audioLoaded = false;
      _isPlaying = false;
      _isPreviewingCut = false;
      _positionMs = 0;
    });

    try {
      final int dur =
          (await _methodChannel.invokeMethod('audioLoad', {'path': path})
                  as num?)
              ?.toInt() ??
          0;
      if (!mounted) return;

      final int defaultEnd = dur > 30000 ? 30000 : dur;
      final fileName = path.split('/').last;
      final baseName = fileName.contains('.')
          ? fileName.substring(0, fileName.lastIndexOf('.'))
          : fileName;
      final cleanBase = baseName
          .replaceAll(RegExp(r'[^a-zA-Z0-9_\-]'), '_')
          .replaceAll(RegExp(r'_+'), '_');
      final shortName =
          cleanBase.length > 25 ? cleanBase.substring(0, 25) : cleanBase;

      setState(() {
        _isLoadingAudio = false;
        _audioLoaded = dur > 0;
        _durationMs = dur;
        _positionMs = 0;
        _startMs = 0;
        _endMs = defaultEnd;
        _startController.text = _formatMs(_startMs);
        _endController.text = _formatMs(_endMs);
        _cutNameController.text =
            '${shortName.isEmpty ? "ringtone" : shortName}_cut';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _isLoadingAudio = false;
        _audioLoaded = false;
        _cutStatus = 'آڈیو لوڈ نہیں ہوسکی: $e';
      });
    }
  }

  Future<void> _togglePlayPause() async {
    if (!_audioLoaded) return;
    if (_isPlaying) {
      await _methodChannel.invokeMethod('audioPause');
      setState(() {
        _isPlaying = false;
        _isPreviewingCut = false;
      });
    } else {
      final int from =
          (_positionMs >= _durationMs - 300) ? _startMs : _positionMs;
      await _methodChannel.invokeMethod('audioPlay', {
        'fromMs': from,
        'endMs': null,
      });
      setState(() {
        _isPlaying = true;
        _isPreviewingCut = false;
      });
    }
  }

  Future<void> _previewSelectedRange() async {
    if (!_audioLoaded || _endMs <= _startMs) return;
    await _methodChannel.invokeMethod('audioPlay', {
      'fromMs': _startMs,
      'endMs': _endMs,
    });
    setState(() {
      _positionMs = _startMs;
      _isPlaying = true;
      _isPreviewingCut = true;
    });
  }

  Future<void> _stopPlayback() async {
    if (!_audioLoaded) return;
    await _methodChannel.invokeMethod('audioStop');
    setState(() {
      _isPlaying = false;
      _isPreviewingCut = false;
      _positionMs = _startMs;
    });
  }

  Future<void> _seekTo(int ms) async {
    if (!_audioLoaded || _durationMs <= 0) return;
    final clamped = ms.clamp(0, _durationMs);
    setState(() {
      _positionMs = clamped;
    });
    await _methodChannel.invokeMethod('audioSeek', {'positionMs': clamped});
  }

  void _onStartFieldChanged(String value) {
    final parsed = _parseTimeToMs(value);
    if (parsed == null || _durationMs <= 0) return;
    if (parsed < _endMs && parsed <= _durationMs) {
      setState(() {
        _startMs = parsed;
      });
    }
  }

  void _onEndFieldChanged(String value) {
    final parsed = _parseTimeToMs(value);
    if (parsed == null || _durationMs <= 0) return;
    if (parsed > _startMs && parsed <= _durationMs) {
      setState(() {
        _endMs = parsed;
      });
    }
  }

  Future<void> _pasteUrl() async {
    final data = await Clipboard.getData(Clipboard.kTextPlain);
    if (data?.text != null && data!.text!.trim().isNotEmpty) {
      setState(() {
        _urlController.text = data.text!.trim();
      });
    }
  }

  void _showFormatPicker() {
    final url = _urlController.text.trim();
    if (url.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('پہلے کوئی URL لنک پیسٹ کریں!')),
      );
      return;
    }
    if (!_engineReady) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
            content: Text('ابھی انجن لوڈ ہو رہا ہے، تھوڑا انتظار کریں')),
      );
      return;
    }

    showModalBottomSheet(
      context: context,
      backgroundColor: const Color(0xFF1A222C),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(20)),
      ),
      builder: (ctx) {
        return Padding(
          padding: const EdgeInsets.all(20),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              const Text(
                'فارمیٹ منتخب کریں (Format Selection)',
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 18, fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 6),
              const Text(
                'آپ صرف آڈیو ڈاؤن لوڈ کرنا چاہتے ہیں یا مکمل ویڈیو؟',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.white70),
              ),
              const SizedBox(height: 20),
              ElevatedButton.icon(
                style: ElevatedButton.styleFrom(
                  backgroundColor: Colors.teal,
                  foregroundColor: Colors.white,
                  padding: const EdgeInsets.symmetric(vertical: 14),
                ),
                icon: const Icon(Icons.music_note),
                label: const Text('صرف آڈیو ڈاؤن لوڈ کریں (Audio Only - MP3)'),
                onPressed: () {
                  Navigator.pop(ctx);
                  _startDownload(url, 'audio');
                },
              ),
              const SizedBox(height: 12),
              ElevatedButton.icon(
                style: ElevatedButton.styleFrom(
                  backgroundColor: Colors.indigo,
                  foregroundColor: Colors.white,
                  padding: const EdgeInsets.symmetric(vertical: 14),
                ),
                icon: const Icon(Icons.videocam),
                label:
                    const Text('مکمل ویڈیو ڈاؤن لوڈ کریں (Video + Audio MP4)'),
                onPressed: () {
                  Navigator.pop(ctx);
                  _startDownload(url, 'video');
                },
              ),
              const SizedBox(height: 8),
            ],
          ),
        );
      },
    );
  }

  Future<void> _startDownload(String url, String mode) async {
    setState(() {
      _isDownloading = true;
      _downloadProgress = 0.0;
      _etaText = '';
      _statusTitle = mode == 'audio'
          ? 'آڈیو (MP3) ڈاؤن لوڈ شروع ہو رہی ہے...'
          : 'ویڈیو (MP4) ڈاؤن لوڈ شروع ہو رہی ہے...';
      _statusDetail = 'لنک سے ڈیٹا حاصل کیا جا رہا ہے...';
    });

    try {
      final String savedPath = await _methodChannel.invokeMethod('download', {
        'url': url,
        'mode': mode,
      });

      if (!mounted) return;
      setState(() {
        _isDownloading = false;
        _downloadProgress = 1.0;
        _etaText = '';
        _statusTitle = 'ڈاؤن لوڈ مکمل ہوگئی (100%)';
        _statusDetail = 'فائل سیو ہوگئی: $savedPath';
      });

      await _loadDownloadedFiles(
        selectPath: savedPath.isNotEmpty ? savedPath : null,
      );
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _isDownloading = false;
        _statusTitle = 'ڈاؤن لوڈ ناکام ہوگئی';
        _statusDetail = e.message ?? 'نامعلوم ایرر';
      });
    }
  }

  Future<void> _cancelDownload() async {
    await _methodChannel.invokeMethod('cancelDownload');
    if (!mounted) return;
    setState(() {
      _isDownloading = false;
      _statusTitle = 'ڈاؤن لوڈ کینسل کر دی گئی';
      _etaText = '';
    });
  }

  Future<void> _cutAudio() async {
    if (_selectedFilePath == null || _selectedFilePath!.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
            content: Text('پہلے کٹ کرنے کے لیے کوئی فائل منتخب کریں')),
      );
      return;
    }

    if (_isPlaying) {
      await _methodChannel.invokeMethod('audioPause');
    }

    setState(() {
      _isCutting = true;
      _cutStatus = 'FFmpeg سے کٹنگ جاری ہے...';
    });

    try {
      final String outputPath = await _methodChannel.invokeMethod('cutAudio', {
        'inputPath': _selectedFilePath,
        'startTime': _startController.text.trim(),
        'endTime': _endController.text.trim(),
        'outputName': _cutNameController.text.trim(),
      });

      if (!mounted) return;
      setState(() {
        _isCutting = false;
        _cutStatus = 'کٹنگ مکمل! رنگ ٹون سیو ہوگئی:\n$outputPath';
      });

      await _loadDownloadedFiles(selectPath: outputPath);
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _isCutting = false;
        _cutStatus = 'کٹنگ میں ایرر: ${e.message}';
      });
    }
  }

  Future<void> _updateYtDlp() async {
    setState(() {
      _statusTitle = 'yt-dlp اپ ڈیٹ ہو رہا ہے...';
      _statusDetail = 'انٹرنیٹ سے نیا ورژن چیک کیا جا رہا ہے';
    });
    try {
      final String msg = await _methodChannel.invokeMethod('updateYtdlp');
      if (!mounted) return;
      setState(() {
        _statusTitle = 'اپ ڈیٹ سٹیٹس: $msg';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _statusTitle = 'اپ ڈیٹ ناکام ہوگیا';
        _statusDetail = e.toString();
      });
    }
  }

  Widget _buildVisualTimeline() {
    final double dur = _durationMs > 0 ? _durationMs.toDouble() : 1.0;
    final double startFrac = (_startMs / dur).clamp(0.0, 1.0);
    final double endFrac = (_endMs / dur).clamp(startFrac, 1.0);
    final double posFrac = (_positionMs / dur).clamp(0.0, 1.0);

    return LayoutBuilder(
      builder: (context, constraints) {
        final double width = constraints.maxWidth;
        return GestureDetector(
          onTapDown: (details) {
            if (!_audioLoaded || _durationMs <= 0) return;
            final frac = (details.localPosition.dx / width).clamp(0.0, 1.0);
            _seekTo((frac * _durationMs).round());
          },
          onHorizontalDragUpdate: (details) {
            if (!_audioLoaded || _durationMs <= 0) return;
            final frac = (details.localPosition.dx / width).clamp(0.0, 1.0);
            _seekTo((frac * _durationMs).round());
          },
          child: Container(
            height: 54,
            width: width,
            decoration: BoxDecoration(
              color: const Color(0xFF0C1117),
              borderRadius: BorderRadius.circular(10),
              border: Border.all(color: Colors.white12),
            ),
            child: Stack(
              children: [
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                  children: List.generate(36, (i) {
                    final h = 12.0 + ((i * 19 + 7) % 26);
                    return Center(
                      child: Container(
                        width: 2.5,
                        height: h,
                        decoration: BoxDecoration(
                          color: Colors.white12,
                          borderRadius: BorderRadius.circular(2),
                        ),
                      ),
                    );
                  }),
                ),
                Positioned(
                  left: startFrac * width,
                  width: ((endFrac - startFrac) * width).clamp(2.0, width),
                  top: 0,
                  bottom: 0,
                  child: Container(
                    decoration: BoxDecoration(
                      color: Colors.amberAccent.withAlpha(70),
                      border: const Border.symmetric(
                        vertical: BorderSide(
                          color: Colors.amberAccent,
                          width: 2.5,
                        ),
                      ),
                    ),
                  ),
                ),
                Positioned(
                  left: (posFrac * width - 1.5).clamp(0.0, width - 3.0),
                  top: 0,
                  bottom: 0,
                  child: Container(
                    width: 3,
                    color: Colors.tealAccent,
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final int selectedLenMs = (_endMs - _startMs).clamp(0, _durationMs);

    return Scaffold(
      appBar: AppBar(
        title: const Text('Favorite Downloader'),
        centerTitle: true,
        backgroundColor: const Color(0xFF161D26),
        actions: [
          IconButton(
            tooltip: 'Storage Permission',
            icon: Icon(
              _hasStoragePermission ? Icons.folder_open : Icons.folder_off,
              color: _hasStoragePermission ? Colors.tealAccent : Colors.amber,
            ),
            onPressed: _requestStoragePermission,
          ),
          IconButton(
            tooltip: 'Update yt-dlp',
            icon: const Icon(Icons.system_update_alt),
            onPressed: _isDownloading ? null : _updateYtDlp,
          ),
        ],
      ),
      body: SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              // Welcome Banner
              Container(
                padding: const EdgeInsets.all(18),
                decoration: BoxDecoration(
                  gradient: const LinearGradient(
                    colors: [Color(0xFF00695C), Color(0xFF1565C0)],
                  ),
                  borderRadius: BorderRadius.circular(16),
                ),
                child: const Column(
                  children: [
                    Icon(Icons.download_for_offline,
                        size: 42, color: Colors.white),
                    SizedBox(height: 8),
                    Text(
                      'Welcome to Favorite Downloader',
                      textAlign: TextAlign.center,
                      style: TextStyle(
                        fontSize: 20,
                        fontWeight: FontWeight.bold,
                        color: Colors.white,
                      ),
                    ),
                    SizedBox(height: 4),
                    Text(
                      'Powered by Python (yt-dlp) & FFmpeg',
                      style: TextStyle(color: Colors.white70, fontSize: 12),
                    ),
                  ],
                ),
              ),
              if (!_hasStoragePermission) ...[
                const SizedBox(height: 12),
                Container(
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: Colors.amber.withAlpha(30),
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(color: Colors.amberAccent.withAlpha(120)),
                  ),
                  child: Row(
                    children: [
                      const Expanded(
                        child: Text(
                          'فائلیں سیدھا Download/FavoriteDownloader فولڈر میں سیو کرنے کے لیے اسٹوریج پرمیشن آن کریں۔',
                          style: TextStyle(fontSize: 12, color: Colors.amberAccent),
                        ),
                      ),
                      const SizedBox(width: 8),
                      ElevatedButton(
                        style: ElevatedButton.styleFrom(
                          backgroundColor: Colors.amber.shade700,
                          foregroundColor: Colors.black,
                        ),
                        onPressed: _requestStoragePermission,
                        child: const Text('Allow'),
                      ),
                    ],
                  ),
                ),
              ],
              const SizedBox(height: 18),

              // URL Input Bar
              TextField(
                controller: _urlController,
                decoration: InputDecoration(
                  labelText: 'ویڈیو یا گانے کا لنک (URL) یہاں پیسٹ کریں',
                  hintText: 'https://...',
                  filled: true,
                  fillColor: const Color(0xFF1A222C),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(12),
                  ),
                  suffixIcon: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      IconButton(
                        tooltip: 'Paste',
                        icon: const Icon(Icons.paste),
                        onPressed: _pasteUrl,
                      ),
                      IconButton(
                        tooltip: 'Clear',
                        icon: const Icon(Icons.clear),
                        onPressed: () => _urlController.clear(),
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 12),

              // Download / Cancel Button
              Row(
                children: [
                  Expanded(
                    child: ElevatedButton.icon(
                      style: ElevatedButton.styleFrom(
                        backgroundColor: Colors.tealAccent.shade700,
                        foregroundColor: Colors.white,
                        padding: const EdgeInsets.symmetric(vertical: 15),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                      onPressed: _isDownloading ? null : _showFormatPicker,
                      icon: const Icon(Icons.download),
                      label: const Text(
                        'ڈاؤن لوڈ کریں (Download)',
                        style: TextStyle(
                            fontSize: 16, fontWeight: FontWeight.bold),
                      ),
                    ),
                  ),
                  if (_isDownloading) ...[
                    const SizedBox(width: 10),
                    ElevatedButton(
                      style: ElevatedButton.styleFrom(
                        backgroundColor: Colors.redAccent,
                        foregroundColor: Colors.white,
                        padding: const EdgeInsets.symmetric(
                            vertical: 15, horizontal: 16),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                      onPressed: _cancelDownload,
                      child: const Icon(Icons.stop),
                    ),
                  ],
                ],
              ),
              const SizedBox(height: 16),

              // Live Download Status Box
              Container(
                padding: const EdgeInsets.all(14),
                decoration: BoxDecoration(
                  color: const Color(0xFF1A222C),
                  borderRadius: BorderRadius.circular(14),
                  border: Border.all(color: Colors.white12),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        const Text(
                          'ڈاؤن لوڈ سٹیٹس (Status)',
                          style: TextStyle(
                              fontWeight: FontWeight.bold,
                              color: Colors.tealAccent),
                        ),
                        if (_etaText.isNotEmpty)
                          Text(
                            _etaText,
                            style: const TextStyle(
                                color: Colors.amberAccent, fontSize: 12),
                          ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Text(
                      _statusTitle,
                      style: const TextStyle(
                          fontSize: 14, fontWeight: FontWeight.w600),
                    ),
                    const SizedBox(height: 10),
                    ClipRRect(
                      borderRadius: BorderRadius.circular(8),
                      child: LinearProgressIndicator(
                        value: _isDownloading && _downloadProgress == 0
                            ? null
                            : _downloadProgress,
                        minHeight: 10,
                        backgroundColor: Colors.white12,
                        valueColor: const AlwaysStoppedAnimation<Color>(
                            Colors.tealAccent),
                      ),
                    ),
                    const SizedBox(height: 8),
                    SelectableText(
                      _statusDetail,
                      style:
                          const TextStyle(fontSize: 11, color: Colors.white60),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 20),

              // FFmpeg Audio / Ringtone Cutter with Timeline & Playback
              Container(
                padding: const EdgeInsets.all(16),
                decoration: BoxDecoration(
                  color: const Color(0xFF1A222C),
                  borderRadius: BorderRadius.circular(14),
                  border:
                      Border.all(color: Colors.indigoAccent.withAlpha(110)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        const Row(
                          children: [
                            Icon(Icons.content_cut, color: Colors.amberAccent),
                            SizedBox(width: 8),
                            Text(
                              'آڈیو / رنگ ٹون کٹر (FFmpeg)',
                              style: TextStyle(
                                  fontSize: 16, fontWeight: FontWeight.bold),
                            ),
                          ],
                        ),
                        IconButton(
                          tooltip: 'Refresh files',
                          icon: const Icon(Icons.refresh, size: 20),
                          onPressed: () => _loadDownloadedFiles(),
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    const Text(
                      'فائل منتخب کریں، ٹائم لائن پر سنیں اور سلائیڈر سے رنگ ٹون کا حصہ سیٹ کریں:',
                      style: TextStyle(fontSize: 12, color: Colors.white70),
                    ),
                    const SizedBox(height: 12),

                    DropdownButtonFormField<String>(
                      isExpanded: true,
                      value: _selectedFilePath,
                      decoration: InputDecoration(
                        labelText: 'ڈاؤن لوڈ کی گئی فائل منتخب کریں',
                        filled: true,
                        fillColor: const Color(0xFF10161D),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                      items: _downloadedFiles.map((file) {
                        return DropdownMenuItem<String>(
                          value: file['path'],
                          child: Text(
                            file['name'] ?? '',
                            overflow: TextOverflow.ellipsis,
                          ),
                        );
                      }).toList(),
                      onChanged: (val) {
                        setState(() => _selectedFilePath = val);
                        if (val != null) {
                          _loadAudioForCutter(val);
                        }
                      },
                    ),
                    const SizedBox(height: 14),

                    if (_isLoadingAudio)
                      const Padding(
                        padding: EdgeInsets.symmetric(vertical: 12),
                        child: Center(child: CircularProgressIndicator()),
                      ),

                    if (_audioLoaded && _durationMs > 0) ...[
                      _buildVisualTimeline(),
                      const SizedBox(height: 6),

                      Row(
                        mainAxisAlignment: MainAxisAlignment.spaceBetween,
                        children: [
                          Text(
                            'چل رہا ہے: ${_formatMs(_positionMs)}',
                            style: const TextStyle(
                                fontSize: 12, color: Colors.tealAccent),
                          ),
                          Text(
                            'کلپ لمبائی: ${_formatMs(selectedLenMs)}',
                            style: const TextStyle(
                                fontSize: 12, color: Colors.amberAccent),
                          ),
                          Text(
                            'کل: ${_formatMs(_durationMs)}',
                            style: const TextStyle(
                                fontSize: 12, color: Colors.white70),
                          ),
                        ],
                      ),

                      RangeSlider(
                        values: RangeValues(
                          _startMs.toDouble().clamp(0, _durationMs.toDouble()),
                          _endMs.toDouble().clamp(
                              _startMs.toDouble(), _durationMs.toDouble()),
                        ),
                        min: 0,
                        max: _durationMs.toDouble(),
                        activeColor: Colors.amberAccent,
                        inactiveColor: Colors.white24,
                        labels: RangeLabels(
                          _formatMs(_startMs),
                          _formatMs(_endMs),
                        ),
                        onChanged: (RangeValues values) {
                          final int s = values.start.round();
                          final int e = values.end.round();
                          if (e - s < 1000) return;
                          setState(() {
                            _startMs = s;
                            _endMs = e;
                            _startController.text = _formatMs(s);
                            _endController.text = _formatMs(e);
                          });
                        },
                      ),

                      Row(
                        children: [
                          Expanded(
                            child: ElevatedButton.icon(
                              style: ElevatedButton.styleFrom(
                                backgroundColor: _isPlaying && !_isPreviewingCut
                                    ? Colors.orange.shade800
                                    : Colors.teal.shade700,
                                foregroundColor: Colors.white,
                                padding:
                                    const EdgeInsets.symmetric(vertical: 11),
                              ),
                              onPressed: _togglePlayPause,
                              icon: Icon(_isPlaying
                                  ? Icons.pause_circle
                                  : Icons.play_circle),
                              label: Text(_isPlaying ? 'پاز' : 'پلے'),
                            ),
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            flex: 2,
                            child: ElevatedButton.icon(
                              style: ElevatedButton.styleFrom(
                                backgroundColor: Colors.indigo.shade600,
                                foregroundColor: Colors.white,
                                padding:
                                    const EdgeInsets.symmetric(vertical: 11),
                              ),
                              onPressed: _previewSelectedRange,
                              icon: const Icon(Icons.hearing),
                              label: const Text('صرف کٹ حصہ سنیں'),
                            ),
                          ),
                          const SizedBox(width: 8),
                          IconButton.filled(
                            style: IconButton.styleFrom(
                              backgroundColor: Colors.white12,
                              foregroundColor: Colors.white,
                            ),
                            tooltip: 'Stop',
                            onPressed: _stopPlayback,
                            icon: const Icon(Icons.stop),
                          ),
                        ],
                      ),
                      const SizedBox(height: 14),
                    ],

                    Row(
                      children: [
                        Expanded(
                          child: TextField(
                            controller: _startController,
                            onChanged: _onStartFieldChanged,
                            decoration: InputDecoration(
                              labelText: 'شروع (MM:SS)',
                              hintText: '00:15',
                              filled: true,
                              fillColor: const Color(0xFF10161D),
                              border: OutlineInputBorder(
                                borderRadius: BorderRadius.circular(10),
                              ),
                            ),
                          ),
                        ),
                        const SizedBox(width: 12),
                        Expanded(
                          child: TextField(
                            controller: _endController,
                            onChanged: _onEndFieldChanged,
                            decoration: InputDecoration(
                              labelText: 'اختتام (MM:SS)',
                              hintText: '00:45',
                              filled: true,
                              fillColor: const Color(0xFF10161D),
                              border: OutlineInputBorder(
                                borderRadius: BorderRadius.circular(10),
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),

                    TextField(
                      controller: _cutNameController,
                      decoration: InputDecoration(
                        labelText: 'نئی فائل کا نام (بغیر .mp3 کے)',
                        filled: true,
                        fillColor: const Color(0xFF10161D),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                    ),
                    const SizedBox(height: 14),

                    ElevatedButton.icon(
                      style: ElevatedButton.styleFrom(
                        backgroundColor: Colors.amber.shade800,
                        foregroundColor: Colors.white,
                        padding: const EdgeInsets.symmetric(vertical: 14),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                      onPressed: _isCutting ? null : _cutAudio,
                      icon: const Icon(Icons.cut),
                      label: Text(
                        _isCutting
                            ? 'کٹنگ ہو رہی ہے...'
                            : 'کٹ کریں اور MP3 سیو کریں',
                        style: const TextStyle(fontWeight: FontWeight.bold),
                      ),
                    ),
                    if (_cutStatus.isNotEmpty) ...[
                      const SizedBox(height: 10),
                      SelectableText(
                        _cutStatus,
                        style: const TextStyle(
                            fontSize: 12, color: Colors.greenAccent),
                      ),
                    ],
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
