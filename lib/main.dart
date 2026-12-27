import 'dart:async';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:video_player/video_player.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setSystemUIOverlayStyle(const SystemUiOverlayStyle(
    statusBarColor: Colors.transparent,
    statusBarIconBrightness: Brightness.light,
    systemNavigationBarColor: Color(0xFF090D16),
    systemNavigationBarIconBrightness: Brightness.light,
  ));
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
        scaffoldBackgroundColor: const Color(0xFF090D16),
        colorScheme: const ColorScheme.dark(
          primary: Color(0xFF00E5B8),
          secondary: Color(0xFF6366F1),
          surface: Color(0xFF111827),
          error: Color(0xFFFF5A79),
        ),
        snackBarTheme: const SnackBarThemeData(
          backgroundColor: Color(0xFF1F2937),
          contentTextStyle: TextStyle(color: Colors.white, fontSize: 13.5),
        ),
        fontFamily: 'Roboto',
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
      TextEditingController(text: 'trimmed_clip');

  StreamSubscription? _downloadSub;
  StreamSubscription? _audioSub;
  Timer? _videoPollTimer;
  Timer? _prefetchDebounce;

  int _currentTab = 0;
  String _lang = 'en';
  bool get _isUr => _lang == 'ur';

  bool _engineReady = false;
  bool _hasStoragePermission = true;
  bool _isUpdatingEngine = false;

  bool _isPrefetching = false;
  String? _prefetchedUrl;
  String? _prefetchedTitle;
  int _prefetchedDurationSec = 0;
  String _prefetchedEngine = '';

  bool _isDownloading = false;
  String _downloadPhase = 'idle';
  double _downloadPercent = 0.0;
  String _downloadSpeed = '--';
  String _downloadSize = '--';
  String _downloadEta = '--';
  String _downloadLogLine = '';
  String _lastSavedPath = '';
  String _errorMessage = '';

  List<Map<String, String>> _downloadedFiles = [];
  String? _selectedFilePath;
  bool _isSelectedVideo = false;
  String _cutOutputMode = 'audio';
  VideoPlayerController? _videoController;

  bool _isLoadingMedia = false;
  bool _mediaLoaded = false;
  bool _isPlaying = false;
  bool _isPreviewingCut = false;
  bool _isCutting = false;

  int _durationMs = 0;
  int _positionMs = 0;
  int _startMs = 0;
  int _endMs = 30000;
  String _cutStatus = '';
  bool _cutStatusIsError = false;

  static const List<Map<String, String>> _videoQualities = [
    {'id': '240', 'label': '240p', 'sub': 'Saver'},
    {'id': '360', 'label': '360p', 'sub': 'Low'},
    {'id': '480', 'label': '480p', 'sub': 'SD'},
    {'id': '720', 'label': '720p', 'sub': 'HD'},
    {'id': '1080', 'label': '1080p', 'sub': 'Full HD'},
    {'id': '1440', 'label': '1440p', 'sub': '2K QHD'},
    {'id': '2160', 'label': '4K', 'sub': '2160p'},
  ];

  static const List<Map<String, String>> _audioBitrates = [
    {'id': '128', 'label': '128 kbps', 'sub': 'Small'},
    {'id': '192', 'label': '192 kbps', 'sub': 'Balanced'},
    {'id': '320', 'label': '320 kbps', 'sub': 'Studio'},
  ];

  String _t(String en, String ur) => _isUr ? ur : en;

  bool _isVideoFile(String path) {
    final lower = path.toLowerCase();
    return lower.endsWith('.mp4') ||
        lower.endsWith('.mkv') ||
        lower.endsWith('.webm') ||
        lower.endsWith('.mov') ||
        lower.endsWith('.m4v') ||
        lower.endsWith('.avi');
  }

  bool _isYouTubeUrl(String url) {
    final lower = url.toLowerCase();
    return lower.contains('youtube.com/') || lower.contains('youtu.be/');
  }

  @override
  void initState() {
    super.initState();
    _listenToDownloadProgress();
    _listenToAudioProgress();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _initApp();
    });
  }

  @override
  void dispose() {
    _downloadSub?.cancel();
    _audioSub?.cancel();
    _videoPollTimer?.cancel();
    _prefetchDebounce?.cancel();
    _videoController?.dispose();
    _methodChannel.invokeMethod('audioStop').catchError((_) {});
    _urlController.dispose();
    _startController.dispose();
    _endController.dispose();
    _cutNameController.dispose();
    super.dispose();
  }

  Future<void> _initApp() async {
    try {
      final savedLang = await _methodChannel.invokeMethod('getLanguage');
      if (mounted && (savedLang == 'en' || savedLang == 'ur')) {
        setState(() => _lang = savedLang as String);
      }
    } catch (_) {}

    await _checkStoragePermission();
    try {
      await _methodChannel.invokeMethod('requestNotificationPermission');
    } catch (_) {}

    try {
      await _methodChannel.invokeMethod('initEngine');
      await _loadDownloadedFiles();
      if (!mounted) return;
      setState(() => _engineReady = true);
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _downloadPhase = 'error';
        _errorMessage = e.toString();
      });
    }
  }

  Future<void> _toggleLanguage() async {
    final next = _lang == 'en' ? 'ur' : 'en';
    setState(() => _lang = next);
    try {
      await _methodChannel.invokeMethod('setLanguage', {'lang': next});
    } catch (_) {}
  }

  void _schedulePrefetch(String rawUrl) {
    _prefetchDebounce?.cancel();
    final url = rawUrl.trim();
    if (!_isYouTubeUrl(url)) {
      if (_prefetchedTitle != null || _isPrefetching) {
        setState(() {
          _isPrefetching = false;
          _prefetchedUrl = null;
          _prefetchedTitle = null;
          _prefetchedDurationSec = 0;
          _prefetchedEngine = '';
        });
      }
      return;
    }
    if (url == _prefetchedUrl && _prefetchedTitle != null) return;

    _prefetchDebounce = Timer(const Duration(milliseconds: 350), () {
      _runPrefetch(url);
    });
  }

  Future<void> _runPrefetch(String url) async {
    if (!mounted) return;
    setState(() {
      _isPrefetching = true;
      _prefetchedUrl = url;
      _prefetchedTitle = null;
      _prefetchedDurationSec = 0;
      _prefetchedEngine = '';
    });

    try {
      final dynamic res =
          await _methodChannel.invokeMethod('prefetchUrl', {'url': url});
      if (!mounted || _urlController.text.trim() != url) return;
      if (res is Map) {
        setState(() {
          _isPrefetching = false;
          _prefetchedTitle = (res['title'] as String?) ?? '';
          _prefetchedDurationSec = (res['durationSec'] as num?)?.toInt() ?? 0;
          _prefetchedEngine = (res['engine'] as String?) ?? '';
        });
      } else {
        setState(() => _isPrefetching = false);
      }
    } catch (_) {
      if (mounted) setState(() => _isPrefetching = false);
    }
  }

  void _listenToDownloadProgress() {
    _downloadSub =
        _downloadProgressChannel.receiveBroadcastStream().listen((event) {
      if (!mounted || event is! Map) return;
      final double pct = (event['progress'] as num?)?.toDouble() ?? -1.0;
      final int etaSec = (event['eta'] as num?)?.toInt() ?? -1;
      final String etaText = (event['etaText'] as String?) ?? '';
      final String speed = (event['speed'] as String?) ?? '';
      final String size = (event['totalSize'] as String?) ?? '';
      final String phase = (event['phase'] as String?) ?? 'downloading';
      final String line = (event['line'] as String?) ?? '';

      setState(() {
        if (pct >= 0) {
          _downloadPercent = pct.clamp(0.0, 100.0);
        }
        if (speed.isNotEmpty) {
          _downloadSpeed = speed;
        }
        if (size.isNotEmpty) {
          _downloadSize = size;
        }
        if (etaText.isNotEmpty) {
          _downloadEta = etaText;
        } else if (etaSec >= 0) {
          _downloadEta = _formatEta(etaSec);
        }
        if (phase == 'processing') {
          _downloadPhase = 'processing';
        } else if (pct >= 0 || speed.isNotEmpty) {
          _downloadPhase = 'downloading';
        }
        if (line.isNotEmpty) {
          _downloadLogLine = line;
        }
      });
    }, onError: (_) {});
  }

  void _listenToAudioProgress() {
    _audioSub = _audioProgressChannel.receiveBroadcastStream().listen((event) {
      if (!mounted || _isSelectedVideo || event is! Map) return;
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
    return '${m.toString().padLeft(2, '0')}:${s.toString().padLeft(2, '0')}';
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
      setState(() => _hasStoragePermission = granted);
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
        await _loadMediaForCutter(target);
      }
    } catch (_) {}
  }

  Future<void> _disposeVideoController() async {
    _videoPollTimer?.cancel();
    _videoPollTimer = null;
    final old = _videoController;
    _videoController = null;
    if (old != null) {
      try {
        await old.pause();
        await old.dispose();
      } catch (_) {}
    }
  }

  void _startVideoPositionPolling() {
    _videoPollTimer?.cancel();
    _videoPollTimer = Timer.periodic(const Duration(milliseconds: 100), (_) {
      final vc = _videoController;
      if (!mounted || vc == null || !vc.value.isInitialized) {
        _videoPollTimer?.cancel();
        return;
      }
      final val = vc.value;
      final int pos = val.position.inMilliseconds;
      final int dur = val.duration.inMilliseconds;
      final bool playing = val.isPlaying;

      if (_isPreviewingCut && playing && pos >= _endMs) {
        vc.pause();
        vc.seekTo(Duration(milliseconds: _endMs));
        setState(() {
          _positionMs = _endMs;
          _isPlaying = false;
          _isPreviewingCut = false;
        });
        _videoPollTimer?.cancel();
        return;
      }

      setState(() {
        _positionMs = pos.clamp(0, dur > 0 ? dur : pos);
        if (dur > 0) _durationMs = dur;
        _isPlaying = playing;
      });

      if (!playing) {
        _videoPollTimer?.cancel();
      }
    });
  }

  Future<void> _loadMediaForCutter(String path) async {
    final bool isVid = _isVideoFile(path);

    await _disposeVideoController();
    try {
      await _methodChannel.invokeMethod('audioStop');
    } catch (_) {}

    if (!mounted) return;
    setState(() {
      _isSelectedVideo = isVid;
      _cutOutputMode = isVid ? 'video' : 'audio';
      _isLoadingMedia = true;
      _mediaLoaded = false;
      _isPlaying = false;
      _isPreviewingCut = false;
      _positionMs = 0;
      _cutStatus = '';
    });

    final fileName = path.split('/').last;
    final baseName = fileName.contains('.')
        ? fileName.substring(0, fileName.lastIndexOf('.'))
        : fileName;
    final cleanBase = baseName
        .replaceAll(RegExp(r'[^a-zA-Z0-9_\-]'), '_')
        .replaceAll(RegExp(r'_+'), '_');
    final shortName =
        cleanBase.length > 24 ? cleanBase.substring(0, 24) : cleanBase;

    if (isVid) {
      try {
        final controller = VideoPlayerController.file(File(path));
        await controller.initialize();
        if (!mounted || _selectedFilePath != path) {
          await controller.dispose();
          return;
        }
        final int dur = controller.value.duration.inMilliseconds;
        final int defaultEnd = dur > 30000 ? 30000 : dur;

        setState(() {
          _videoController = controller;
          _isLoadingMedia = false;
          _mediaLoaded = dur > 0;
          _durationMs = dur;
          _positionMs = 0;
          _startMs = 0;
          _endMs = defaultEnd;
          _startController.text = _formatMs(_startMs);
          _endController.text = _formatMs(_endMs);
          _cutNameController.text =
              '${shortName.isEmpty ? "video" : shortName}_cut';
        });
      } catch (e) {
        if (!mounted) return;
        setState(() {
          _isLoadingMedia = false;
          _mediaLoaded = false;
          _cutStatus = _t('Could not load video: $e', 'ویڈیو لوڈ نہیں ہوسکی: $e');
          _cutStatusIsError = true;
        });
      }
    } else {
      try {
        final int dur =
            (await _methodChannel.invokeMethod('audioLoad', {'path': path})
                    as num?)
                ?.toInt() ??
            0;
        if (!mounted || _selectedFilePath != path) return;

        final int defaultEnd = dur > 30000 ? 30000 : dur;
        setState(() {
          _isLoadingMedia = false;
          _mediaLoaded = dur > 0;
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
          _isLoadingMedia = false;
          _mediaLoaded = false;
          _cutStatus = _t('Could not load audio: $e', 'آڈیو لوڈ نہیں ہوسکی: $e');
          _cutStatusIsError = true;
        });
      }
    }
  }

  Future<void> _togglePlayPause() async {
    if (!_mediaLoaded) return;
    if (_isSelectedVideo) {
      final vc = _videoController;
      if (vc == null || !vc.value.isInitialized) return;
      if (vc.value.isPlaying) {
        await vc.pause();
        _videoPollTimer?.cancel();
        setState(() {
          _isPlaying = false;
          _isPreviewingCut = false;
        });
      } else {
        if (_positionMs >= _durationMs - 300) {
          await vc.seekTo(Duration(milliseconds: _startMs));
        }
        await vc.play();
        setState(() {
          _isPlaying = true;
          _isPreviewingCut = false;
        });
        _startVideoPositionPolling();
      }
    } else {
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
  }

  Future<void> _previewSelectedRange() async {
    if (!_mediaLoaded || _endMs <= _startMs) return;
    if (_isSelectedVideo) {
      final vc = _videoController;
      if (vc == null || !vc.value.isInitialized) return;
      await vc.seekTo(Duration(milliseconds: _startMs));
      await vc.play();
      setState(() {
        _positionMs = _startMs;
        _isPlaying = true;
        _isPreviewingCut = true;
      });
      _startVideoPositionPolling();
    } else {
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
  }

  Future<void> _stopPlayback() async {
    if (!_mediaLoaded) return;
    if (_isSelectedVideo) {
      final vc = _videoController;
      _videoPollTimer?.cancel();
      if (vc != null && vc.value.isInitialized) {
        await vc.pause();
        await vc.seekTo(Duration(milliseconds: _startMs));
      }
      setState(() {
        _isPlaying = false;
        _isPreviewingCut = false;
        _positionMs = _startMs;
      });
    } else {
      await _methodChannel.invokeMethod('audioStop');
      setState(() {
        _isPlaying = false;
        _isPreviewingCut = false;
        _positionMs = _startMs;
      });
    }
  }

  Future<void> _seekTo(int ms) async {
    if (!_mediaLoaded || _durationMs <= 0) return;
    final clamped = ms.clamp(0, _durationMs);
    setState(() => _positionMs = clamped);
    if (_isSelectedVideo) {
      final vc = _videoController;
      if (vc != null && vc.value.isInitialized) {
        await vc.seekTo(Duration(milliseconds: clamped));
      }
    } else {
      await _methodChannel.invokeMethod('audioSeek', {'positionMs': clamped});
    }
  }

  void _onStartFieldChanged(String value) {
    final parsed = _parseTimeToMs(value);
    if (parsed == null || _durationMs <= 0) return;
    if (parsed < _endMs && parsed <= _durationMs) {
      setState(() => _startMs = parsed);
      if (_isSelectedVideo && !_isPlaying) {
        _seekTo(parsed);
      }
    }
  }

  void _onEndFieldChanged(String value) {
    final parsed = _parseTimeToMs(value);
    if (parsed == null || _durationMs <= 0) return;
    if (parsed > _startMs && parsed <= _durationMs) {
      setState(() => _endMs = parsed);
      if (_isSelectedVideo && !_isPlaying) {
        _seekTo(parsed);
      }
    }
  }

  Future<void> _pasteUrl() async {
    final data = await Clipboard.getData(Clipboard.kTextPlain);
    if (data?.text != null && data!.text!.trim().isNotEmpty) {
      final text = data.text!.trim();
      setState(() => _urlController.text = text);
      _schedulePrefetch(text);
    }
  }

  void _showSnack(String msg) {
    final messenger = ScaffoldMessenger.of(context);
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(
      SnackBar(
        content: Text(
          msg,
          style: const TextStyle(
            color: Colors.white,
            fontSize: 13.5,
            fontWeight: FontWeight.w500,
          ),
        ),
        behavior: SnackBarBehavior.floating,
        backgroundColor: const Color(0xFF1F2937),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(12),
          side: const BorderSide(color: Color(0xFF00E5B8), width: 1),
        ),
      ),
    );
  }

  void _showDownloadOptionsSheet() {
    final url = _urlController.text.trim();
    if (url.isEmpty) {
      _showSnack(_t('Please paste a link first', 'پہلے کوئی لنک پیسٹ کریں'));
      return;
    }
    if (!_engineReady) {
      _showSnack(_t(
        'Starting up, please wait a second...',
        'ایپ تیار ہو رہی ہے، ایک سیکنڈ انتظار کریں...',
      ));
      return;
    }

    if (_isYouTubeUrl(url) && _prefetchedUrl != url) {
      _runPrefetch(url);
    }

    String selectedMode = 'video';
    String selectedVideoQuality = '1080';
    String selectedAudioBitrate = '192';

    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (ctx) {
        return StatefulBuilder(
          builder: (context, setModalState) {
            return Directionality(
              textDirection: _isUr ? TextDirection.rtl : TextDirection.ltr,
              child: Container(
                padding: EdgeInsets.only(
                  left: 20,
                  right: 20,
                  top: 14,
                  bottom: MediaQuery.of(context).viewInsets.bottom + 24,
                ),
                decoration: const BoxDecoration(
                  color: Color(0xFF121926),
                  borderRadius: BorderRadius.vertical(top: Radius.circular(28)),
                  border: Border(
                    top: BorderSide(color: Color(0xFF243047), width: 1),
                  ),
                ),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Center(
                      child: Container(
                        width: 42,
                        height: 4,
                        decoration: BoxDecoration(
                          color: Colors.white24,
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                    ),
                    const SizedBox(height: 16),
                    Text(
                      _t('Download Options', 'ڈاؤن لوڈ آپشنز'),
                      style: const TextStyle(
                        fontSize: 20,
                        fontWeight: FontWeight.w700,
                        letterSpacing: -0.3,
                      ),
                    ),
                    if (_prefetchedTitle != null &&
                        _prefetchedTitle!.isNotEmpty) ...[
                      const SizedBox(height: 4),
                      Text(
                        _prefetchedTitle!,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                            fontSize: 12.5, color: Color(0xFF00E5B8)),
                      ),
                    ] else ...[
                      const SizedBox(height: 4),
                      Text(
                        _t(
                          'Choose format and quality before downloading',
                          'ڈاؤن لوڈ شروع کرنے سے پہلے فارمیٹ اور کوالٹی منتخب کریں',
                        ),
                        style: const TextStyle(
                            fontSize: 13, color: Colors.white54),
                      ),
                    ],
                    const SizedBox(height: 18),

                    Row(
                      children: [
                        Expanded(
                          child: _buildModeCard(
                            icon: Icons.videocam_rounded,
                            title: _t('Video + Audio', 'مکمل ویڈیو'),
                            subtitle: 'MP4',
                            selected: selectedMode == 'video',
                            accentColor: const Color(0xFF6366F1),
                            onTap: () =>
                                setModalState(() => selectedMode = 'video'),
                          ),
                        ),
                        const SizedBox(width: 12),
                        Expanded(
                          child: _buildModeCard(
                            icon: Icons.music_note_rounded,
                            title: _t('Audio Only', 'صرف آڈیو'),
                            subtitle: 'MP3',
                            selected: selectedMode == 'audio',
                            accentColor: const Color(0xFF00E5B8),
                            onTap: () =>
                                setModalState(() => selectedMode = 'audio'),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 20),

                    Text(
                      selectedMode == 'video'
                          ? _t('Select Video Quality', 'ویڈیو کوالٹی منتخب کریں')
                          : _t('Select Audio Quality', 'آڈیو کوالٹی منتخب کریں'),
                      style: const TextStyle(
                        fontSize: 13,
                        fontWeight: FontWeight.w600,
                        color: Colors.white70,
                      ),
                    ),
                    const SizedBox(height: 12),

                    if (selectedMode == 'video')
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: _videoQualities.map((q) {
                          final isSelected = selectedVideoQuality == q['id'];
                          return InkWell(
                            borderRadius: BorderRadius.circular(14),
                            onTap: () => setModalState(
                                () => selectedVideoQuality = q['id']!),
                            child: AnimatedContainer(
                              duration: const Duration(milliseconds: 160),
                              padding: const EdgeInsets.symmetric(
                                  horizontal: 14, vertical: 10),
                              decoration: BoxDecoration(
                                color: isSelected
                                    ? const Color(0xFF6366F1).withAlpha(45)
                                    : const Color(0xFF1A2333),
                                borderRadius: BorderRadius.circular(14),
                                border: Border.all(
                                  color: isSelected
                                      ? const Color(0xFF818CF8)
                                      : Colors.white10,
                                  width: isSelected ? 1.5 : 1,
                                ),
                              ),
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Text(
                                    q['label']!,
                                    style: TextStyle(
                                      fontSize: 14,
                                      fontWeight: FontWeight.w700,
                                      color: isSelected
                                          ? Colors.white
                                          : Colors.white70,
                                    ),
                                  ),
                                  Text(
                                    q['sub']!,
                                    style: TextStyle(
                                      fontSize: 10,
                                      color: isSelected
                                          ? const Color(0xFFA5B4FC)
                                          : Colors.white38,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          );
                        }).toList(),
                      )
                    else
                      Row(
                        children: _audioBitrates.map((b) {
                          final isSelected = selectedAudioBitrate == b['id'];
                          return Expanded(
                            child: Padding(
                              padding:
                                  const EdgeInsets.symmetric(horizontal: 4),
                              child: InkWell(
                                borderRadius: BorderRadius.circular(14),
                                onTap: () => setModalState(
                                    () => selectedAudioBitrate = b['id']!),
                                child: AnimatedContainer(
                                  duration: const Duration(milliseconds: 160),
                                  padding:
                                      const EdgeInsets.symmetric(vertical: 12),
                                  decoration: BoxDecoration(
                                    color: isSelected
                                        ? const Color(0xFF00E5B8).withAlpha(35)
                                        : const Color(0xFF1A2333),
                                    borderRadius: BorderRadius.circular(14),
                                    border: Border.all(
                                      color: isSelected
                                          ? const Color(0xFF00E5B8)
                                          : Colors.white10,
                                      width: isSelected ? 1.5 : 1,
                                    ),
                                  ),
                                  child: Column(
                                    children: [
                                      Text(
                                        b['label']!,
                                        style: TextStyle(
                                          fontSize: 13,
                                          fontWeight: FontWeight.w700,
                                          color: isSelected
                                              ? Colors.white
                                              : Colors.white70,
                                        ),
                                      ),
                                      const SizedBox(height: 2),
                                      Text(
                                        b['sub']!,
                                        style: TextStyle(
                                          fontSize: 10,
                                          color: isSelected
                                              ? const Color(0xFF00E5B8)
                                              : Colors.white38,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                              ),
                            ),
                          );
                        }).toList(),
                      ),

                    const SizedBox(height: 22),

                    SizedBox(
                      height: 54,
                      child: ElevatedButton.icon(
                        style: ElevatedButton.styleFrom(
                          backgroundColor: selectedMode == 'video'
                              ? const Color(0xFF6366F1)
                              : const Color(0xFF00C89F),
                          foregroundColor: selectedMode == 'video'
                              ? Colors.white
                              : const Color(0xFF061318),
                          elevation: 0,
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(16),
                          ),
                        ),
                        onPressed: () {
                          Navigator.pop(ctx);
                          _startDownload(
                            url: url,
                            mode: selectedMode,
                            quality: selectedVideoQuality,
                            audioBitrate: selectedAudioBitrate,
                          );
                        },
                        icon: const Icon(Icons.download_rounded),
                        label: Text(
                          selectedMode == 'video'
                              ? _t(
                                  'Start Download (${selectedVideoQuality == "2160" ? "4K" : "${selectedVideoQuality}p"})',
                                  'ڈاؤن لوڈ شروع کریں (${selectedVideoQuality == "2160" ? "4K" : "${selectedVideoQuality}p"})',
                                )
                              : _t(
                                  'Start Audio Download (${selectedAudioBitrate} kbps)',
                                  'آڈیو ڈاؤن لوڈ شروع کریں (${selectedAudioBitrate} kbps)',
                                ),
                          style: const TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            );
          },
        );
      },
    );
  }

  Widget _buildModeCard({
    required IconData icon,
    required String title,
    required String subtitle,
    required bool selected,
    required Color accentColor,
    required VoidCallback onTap,
  }) {
    return InkWell(
      borderRadius: BorderRadius.circular(18),
      onTap: onTap,
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 180),
        padding: const EdgeInsets.all(14),
        decoration: BoxDecoration(
          color: selected
              ? accentColor.withAlpha(32)
              : const Color(0xFF1A2333),
          borderRadius: BorderRadius.circular(18),
          border: Border.all(
            color: selected ? accentColor : Colors.white10,
            width: selected ? 1.6 : 1,
          ),
        ),
        child: Row(
          children: [
            Container(
              padding: const EdgeInsets.all(9),
              decoration: BoxDecoration(
                color: selected
                    ? accentColor.withAlpha(55)
                    : Colors.white.withAlpha(12),
                borderRadius: BorderRadius.circular(12),
              ),
              child: Icon(
                icon,
                color: selected ? accentColor : Colors.white60,
                size: 22,
              ),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.w700,
                      color: selected ? Colors.white : Colors.white70,
                    ),
                  ),
                  Text(
                    subtitle,
                    style: TextStyle(
                      fontSize: 11,
                      color: selected ? accentColor : Colors.white38,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _startDownload({
    required String url,
    required String mode,
    required String quality,
    required String audioBitrate,
  }) async {
    setState(() {
      _isDownloading = true;
      _downloadPhase = 'fetching';
      _downloadPercent = 0.0;
      _downloadSpeed = '--';
      _downloadSize = '--';
      _downloadEta = '--';
      _downloadLogLine = '';
      _errorMessage = '';
    });

    try {
      final String savedPath = await _methodChannel.invokeMethod('download', {
        'url': url,
        'mode': mode,
        'quality': quality,
        'audioBitrate': audioBitrate,
      });

      if (!mounted) return;
      setState(() {
        _isDownloading = false;
        _downloadPhase = 'done';
        _downloadPercent = 100.0;
        _downloadEta = '00:00';
        _lastSavedPath = savedPath;
      });

      await _loadDownloadedFiles(
        selectPath: savedPath.isNotEmpty ? savedPath : null,
      );
    } on PlatformException catch (e) {
      if (!mounted) return;
      if (e.code == 'CANCELLED') {
        setState(() {
          _isDownloading = false;
          _downloadPhase = 'idle';
        });
        return;
      }
      setState(() {
        _isDownloading = false;
        _downloadPhase = 'error';
        _errorMessage = e.message ?? _t('Download failed', 'ڈاؤن لوڈ ناکام ہوگئی');
      });
    }
  }

  Future<void> _cancelDownload() async {
    await _methodChannel.invokeMethod('cancelDownload');
    if (!mounted) return;
    setState(() {
      _isDownloading = false;
      _downloadPhase = 'idle';
      _downloadSpeed = '--';
      _downloadEta = '--';
    });
    _showSnack(_t('Download cancelled', 'ڈاؤن لوڈ منسوخ کر دی گئی'));
  }

  Future<void> _cutMedia() async {
    if (_selectedFilePath == null || _selectedFilePath!.isEmpty) {
      _showSnack(_t(
        'Please select a file to cut first',
        'پہلے کٹ کرنے کے لیے کوئی فائل منتخب کریں',
      ));
      return;
    }

    if (_isPlaying) {
      await _togglePlayPause();
    }

    final String effectiveMode = _isSelectedVideo ? _cutOutputMode : 'audio';

    setState(() {
      _isCutting = true;
      _cutStatus = effectiveMode == 'video'
          ? _t('Cutting HD video (lossless)...', 'ویڈیو کٹ کی جا رہی ہے...')
          : _t('Cutting audio (MP3)...', 'آڈیو کٹ کی جا رہی ہے...');
      _cutStatusIsError = false;
    });

    try {
      final String outputPath = await _methodChannel.invokeMethod('cutMedia', {
        'inputPath': _selectedFilePath,
        'startTime': _startController.text.trim(),
        'endTime': _endController.text.trim(),
        'outputName': _cutNameController.text.trim(),
        'outputMode': effectiveMode,
      });

      if (!mounted) return;
      setState(() {
        _isCutting = false;
        _cutStatus = effectiveMode == 'video'
            ? _t(
                'Saved video clip: ${outputPath.split('/').last}',
                'ویڈیو کلپ سیو ہوگیا: ${outputPath.split('/').last}',
              )
            : _t(
                'Saved ringtone: ${outputPath.split('/').last}',
                'رنگ ٹون سیو ہوگئی: ${outputPath.split('/').last}',
              );
        _cutStatusIsError = false;
      });

      await _loadDownloadedFiles(selectPath: outputPath);
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _isCutting = false;
        _cutStatus = _t('Cut error: ${e.message}', 'کٹنگ ایرر: ${e.message}');
        _cutStatusIsError = true;
      });
    }
  }

  Future<void> _updateEngine() async {
    if (_isUpdatingEngine || _isDownloading) return;
    setState(() => _isUpdatingEngine = true);
    _showSnack(_t('Checking for updates...', 'اپ ڈیٹ چیک کی جا رہی ہے...'));
    try {
      final String msg = await _methodChannel.invokeMethod('updateYtdlp');
      if (!mounted) return;
      _showSnack(_t('Update status: $msg', 'اپ ڈیٹ سٹیٹس: $msg'));
    } catch (e) {
      if (!mounted) return;
      _showSnack(_t('Update failed: $e', 'اپ ڈیٹ ناکام: $e'));
    } finally {
      if (mounted) setState(() => _isUpdatingEngine = false);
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
            if (!_mediaLoaded || _durationMs <= 0) return;
            final frac = (details.localPosition.dx / width).clamp(0.0, 1.0);
            _seekTo((frac * _durationMs).round());
          },
          onHorizontalDragUpdate: (details) {
            if (!_mediaLoaded || _durationMs <= 0) return;
            final frac = (details.localPosition.dx / width).clamp(0.0, 1.0);
            _seekTo((frac * _durationMs).round());
          },
          child: Container(
            height: 62,
            width: width,
            decoration: BoxDecoration(
              color: const Color(0xFF0A0F1A),
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: Colors.white10),
            ),
            child: ClipRRect(
              borderRadius: BorderRadius.circular(15),
              child: Stack(
                children: [
                  Row(
                    mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                    children: List.generate(42, (i) {
                      final h = 14.0 + ((i * 23 + 11) % 34);
                      final barFrac = i / 42.0;
                      final inRange = barFrac >= startFrac && barFrac <= endFrac;
                      return Center(
                        child: Container(
                          width: 2.8,
                          height: h,
                          decoration: BoxDecoration(
                            color: inRange
                                ? const Color(0xFF00E5B8).withAlpha(200)
                                : Colors.white.withAlpha(35),
                            borderRadius: BorderRadius.circular(4),
                          ),
                        ),
                      );
                    }),
                  ),
                  Positioned(
                    left: startFrac * width,
                    width: ((endFrac - startFrac) * width).clamp(3.0, width),
                    top: 0,
                    bottom: 0,
                    child: Container(
                      decoration: BoxDecoration(
                        color: const Color(0xFF00E5B8).withAlpha(32),
                        border: const Border.symmetric(
                          vertical: BorderSide(
                            color: Color(0xFF00E5B8),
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
                      decoration: BoxDecoration(
                        color: Colors.white,
                        boxShadow: [
                          BoxShadow(
                            color: const Color(0xFF00E5B8).withAlpha(180),
                            blurRadius: 8,
                          ),
                        ],
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _buildStatChip({
    required IconData icon,
    required String label,
    required String value,
    required Color color,
  }) {
    return Expanded(
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
        decoration: BoxDecoration(
          color: const Color(0xFF0C121E),
          borderRadius: BorderRadius.circular(14),
          border: Border.all(color: Colors.white.withAlpha(14)),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(icon, size: 13, color: color),
                const SizedBox(width: 4),
                Flexible(
                  child: Text(
                    label,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 10.5, color: Colors.white54),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 4),
            Text(
              value,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(
                fontSize: 13,
                fontWeight: FontWeight.w700,
                color: Colors.white,
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildDownloadTab() {
    final double remainingPct = (100.0 - _downloadPercent).clamp(0.0, 100.0);

    String statusHeading;
    Color statusAccent;
    switch (_downloadPhase) {
      case 'fetching':
        statusHeading = _t('Starting fast stream...', 'فوری لنک کنیکٹ ہو رہا ہے...');
        statusAccent = const Color(0xFF818CF8);
        break;
      case 'downloading':
        statusHeading = _t('Downloading', 'ڈاؤن لوڈ ہو رہا ہے');
        statusAccent = const Color(0xFF00E5B8);
        break;
      case 'processing':
        statusHeading = _t('Merging & Finalizing...', 'فائل تیار کی جا رہی ہے...');
        statusAccent = const Color(0xFFF59E0B);
        break;
      case 'done':
        statusHeading = _t('Download Complete', 'ڈاؤن لوڈ مکمل ہوگئی');
        statusAccent = const Color(0xFF10B981);
        break;
      case 'error':
        statusHeading = _t('Download Failed', 'ڈاؤن لوڈ ناکام ہوگئی');
        statusAccent = const Color(0xFFFF5A79);
        break;
      default:
        statusHeading = _engineReady
            ? _t('Ready to Download', 'ڈاؤن لوڈ کے لیے تیار')
            : _t('Starting...', 'شروع ہو رہا ہے...');
        statusAccent = const Color(0xFF00E5B8);
    }

    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 6, 18, 24),
      children: [
        Container(
          padding: const EdgeInsets.all(20),
          decoration: BoxDecoration(
            gradient: const LinearGradient(
              begin: Alignment.topLeft,
              end: Alignment.bottomRight,
              colors: [Color(0xFF12263A), Color(0xFF1A1B3A)],
            ),
            borderRadius: BorderRadius.circular(24),
            border: Border.all(color: Colors.white.withAlpha(20)),
            boxShadow: [
              BoxShadow(
                color: const Color(0xFF00E5B8).withAlpha(18),
                blurRadius: 24,
                offset: const Offset(0, 10),
              ),
            ],
          ),
          child: Row(
            children: [
              Container(
                width: 52,
                height: 52,
                decoration: BoxDecoration(
                  gradient: const LinearGradient(
                    colors: [Color(0xFF00E5B8), Color(0xFF6366F1)],
                  ),
                  borderRadius: BorderRadius.circular(16),
                ),
                child: const Icon(
                  Icons.arrow_downward_rounded,
                  color: Color(0xFF07131B),
                  size: 28,
                ),
              ),
              const SizedBox(width: 14),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      _t(
                        'Welcome to Favorite Downloader',
                        'ویلکم ٹو فیورٹ ڈاؤن لوڈر',
                      ),
                      style: const TextStyle(
                        fontSize: 18,
                        fontWeight: FontWeight.w800,
                        letterSpacing: -0.3,
                        color: Colors.white,
                      ),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      _t(
                        'Paste any link to save HD video or MP3 audio',
                        'کوئی بھی لنک پیسٹ کر کے HD ویڈیو یا MP3 آڈیو سیو کریں',
                      ),
                      style: const TextStyle(
                        fontSize: 12.5,
                        color: Colors.white60,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),

        if (!_hasStoragePermission) ...[
          const SizedBox(height: 14),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            decoration: BoxDecoration(
              color: const Color(0xFFF59E0B).withAlpha(22),
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: const Color(0xFFF59E0B).withAlpha(90)),
            ),
            child: Row(
              children: [
                const Icon(Icons.folder_special_rounded,
                    color: Color(0xFFFBBF24), size: 22),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(
                    _t(
                      'Allow storage access to save directly in Downloads',
                      'فائلیں سیدھا Downloads فولڈر میں سیو کرنے کے لیے پرمیشن آن کریں',
                    ),
                    style: const TextStyle(
                        fontSize: 12, color: Color(0xFFFDE68A)),
                  ),
                ),
                const SizedBox(width: 8),
                TextButton(
                  style: TextButton.styleFrom(
                    backgroundColor: const Color(0xFFF59E0B),
                    foregroundColor: Colors.black,
                    shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(10)),
                  ),
                  onPressed: _requestStoragePermission,
                  child: Text(
                    _t('Allow', 'اجازت دیں'),
                    style: const TextStyle(fontWeight: FontWeight.w700),
                  ),
                ),
              ],
            ),
          ),
        ],

        const SizedBox(height: 18),

        Container(
          padding: const EdgeInsets.all(16),
          decoration: BoxDecoration(
            color: const Color(0xFF111827),
            borderRadius: BorderRadius.circular(22),
            border: Border.all(color: Colors.white.withAlpha(16)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              TextField(
                controller: _urlController,
                style: const TextStyle(fontSize: 14.5),
                decoration: InputDecoration(
                  hintText: _t('Paste video or song URL here...',
                      'ویڈیو یا گانے کا لنک یہاں پیسٹ کریں...'),
                  hintStyle: const TextStyle(color: Colors.white38),
                  prefixIcon: const Icon(Icons.link_rounded,
                      color: Color(0xFF00E5B8)),
                  filled: true,
                  fillColor: const Color(0xFF0A0F1A),
                  contentPadding: const EdgeInsets.symmetric(
                      horizontal: 14, vertical: 16),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(16),
                    borderSide: BorderSide.none,
                  ),
                  enabledBorder: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(16),
                    borderSide: BorderSide(color: Colors.white.withAlpha(16)),
                  ),
                  focusedBorder: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(16),
                    borderSide:
                        const BorderSide(color: Color(0xFF00E5B8), width: 1.5),
                  ),
                  suffixIcon: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      IconButton(
                        tooltip: _t('Paste', 'پیسٹ'),
                        icon: const Icon(Icons.content_paste_rounded,
                            size: 20, color: Colors.white70),
                        onPressed: _pasteUrl,
                      ),
                      if (_urlController.text.isNotEmpty)
                        IconButton(
                          tooltip: _t('Clear', 'صاف کریں'),
                          icon: const Icon(Icons.close_rounded,
                              size: 20, color: Colors.white54),
                          onPressed: () {
                            setState(() {
                              _urlController.clear();
                              _prefetchedTitle = null;
                              _prefetchedUrl = null;
                              _isPrefetching = false;
                            });
                          },
                        ),
                    ],
                  ),
                ),
                onChanged: (val) {
                  setState(() {});
                  _schedulePrefetch(val);
                },
              ),

              if (_isPrefetching ||
                  (_prefetchedTitle != null &&
                      _prefetchedTitle!.isNotEmpty)) ...[
                const SizedBox(height: 10),
                Container(
                  padding:
                      const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                  decoration: BoxDecoration(
                    color: const Color(0xFF0A0F1A),
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(
                      color: _isPrefetching
                          ? Colors.white12
                          : const Color(0xFF00E5B8).withAlpha(80),
                    ),
                  ),
                  child: Row(
                    children: [
                      if (_isPrefetching)
                        const SizedBox(
                          width: 14,
                          height: 14,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      else
                        const Icon(Icons.bolt_rounded,
                            size: 16, color: Color(0xFF00E5B8)),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          _isPrefetching
                              ? _t('Preparing fast link...',
                                  'فاسٹ لنک تیار ہو رہا ہے...')
                              : '${_t("Instant Ready", "فوری ڈاؤن لوڈ تیار")}: $_prefetchedTitle${_prefetchedDurationSec > 0 ? " (${_formatEta(_prefetchedDurationSec)})" : ""}',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 12,
                            color: _isPrefetching
                                ? Colors.white60
                                : const Color(0xFF6EE7B7),
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ],

              const SizedBox(height: 14),
              Row(
                children: [
                  Expanded(
                    child: SizedBox(
                      height: 52,
                      child: ElevatedButton.icon(
                        style: ElevatedButton.styleFrom(
                          backgroundColor: const Color(0xFF00E5B8),
                          foregroundColor: const Color(0xFF061318),
                          disabledBackgroundColor:
                              const Color(0xFF00E5B8).withAlpha(60),
                          elevation: 0,
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(16),
                          ),
                        ),
                        onPressed:
                            _isDownloading ? null : _showDownloadOptionsSheet,
                        icon: const Icon(Icons.download_rounded, size: 22),
                        label: Text(
                          _t('Download', 'ڈاؤن لوڈ کریں'),
                          style: const TextStyle(
                            fontSize: 15.5,
                            fontWeight: FontWeight.w800,
                          ),
                        ),
                      ),
                    ),
                  ),
                  if (_isDownloading) ...[
                    const SizedBox(width: 10),
                    SizedBox(
                      height: 52,
                      width: 54,
                      child: ElevatedButton(
                        style: ElevatedButton.styleFrom(
                          backgroundColor:
                              const Color(0xFFFF5A79).withAlpha(36),
                          foregroundColor: const Color(0xFFFF5A79),
                          elevation: 0,
                          padding: EdgeInsets.zero,
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(16),
                            side: const BorderSide(
                                color: Color(0xFFFF5A79), width: 1.2),
                          ),
                        ),
                        onPressed: _cancelDownload,
                        child: const Icon(Icons.stop_rounded, size: 26),
                      ),
                    ),
                  ],
                ],
              ),
            ],
          ),
        ),

        const SizedBox(height: 18),

        Container(
          padding: const EdgeInsets.all(18),
          decoration: BoxDecoration(
            color: const Color(0xFF111827),
            borderRadius: BorderRadius.circular(22),
            border: Border.all(
              color: _isDownloading
                  ? statusAccent.withAlpha(110)
                  : Colors.white.withAlpha(16),
            ),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Row(
                    children: [
                      Container(
                        width: 9,
                        height: 9,
                        decoration: BoxDecoration(
                          color: statusAccent,
                          shape: BoxShape.circle,
                          boxShadow: [
                            BoxShadow(
                              color: statusAccent.withAlpha(160),
                              blurRadius: 8,
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(width: 8),
                      Text(
                        statusHeading,
                        style: TextStyle(
                          fontSize: 14.5,
                          fontWeight: FontWeight.w700,
                          color: statusAccent,
                        ),
                      ),
                    ],
                  ),
                  Text(
                    '${_downloadPercent.toStringAsFixed(1)}%',
                    style: const TextStyle(
                      fontSize: 22,
                      fontWeight: FontWeight.w800,
                      letterSpacing: -0.5,
                      color: Colors.white,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 12),

              ClipRRect(
                borderRadius: BorderRadius.circular(10),
                child: LinearProgressIndicator(
                  value: (_isDownloading &&
                          _downloadPhase == 'fetching' &&
                          _downloadPercent == 0.0)
                      ? null
                      : (_downloadPercent / 100.0).clamp(0.0, 1.0),
                  minHeight: 10,
                  backgroundColor: Colors.white.withAlpha(18),
                  valueColor: AlwaysStoppedAnimation<Color>(statusAccent),
                ),
              ),
              const SizedBox(height: 8),

              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(
                    _t(
                      'Done: ${_downloadPercent.toStringAsFixed(1)}%',
                      'مکمل: ${_downloadPercent.toStringAsFixed(1)}%',
                    ),
                    style: const TextStyle(fontSize: 11.5, color: Colors.white60),
                  ),
                  Text(
                    _t(
                      'Remaining: ${remainingPct.toStringAsFixed(1)}%',
                      'باقی: ${remainingPct.toStringAsFixed(1)}%',
                    ),
                    style: const TextStyle(fontSize: 11.5, color: Colors.white60),
                  ),
                ],
              ),
              const SizedBox(height: 14),

              Row(
                children: [
                  _buildStatChip(
                    icon: Icons.speed_rounded,
                    label: _t('Speed', 'اسپیڈ'),
                    value: _downloadSpeed,
                    color: const Color(0xFF00E5B8),
                  ),
                  const SizedBox(width: 8),
                  _buildStatChip(
                    icon: Icons.data_usage_rounded,
                    label: _t('Size', 'سائز'),
                    value: _downloadSize,
                    color: const Color(0xFF818CF8),
                  ),
                  const SizedBox(width: 8),
                  _buildStatChip(
                    icon: Icons.timer_outlined,
                    label: _t('ETA', 'باقی وقت'),
                    value: _downloadEta,
                    color: const Color(0xFFFBBF24),
                  ),
                ],
              ),

              if (_downloadPhase == 'done' && _lastSavedPath.isNotEmpty) ...[
                const SizedBox(height: 12),
                Container(
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color: const Color(0xFF10B981).withAlpha(22),
                    borderRadius: BorderRadius.circular(12),
                  ),
                  child: Row(
                    children: [
                      const Icon(Icons.check_circle_rounded,
                          color: Color(0xFF10B981), size: 18),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          _lastSavedPath.split('/').last,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                              fontSize: 12, color: Colors.white),
                        ),
                      ),
                      TextButton(
                        onPressed: () => setState(() => _currentTab = 1),
                        child: Text(
                          _t('Cut →', 'کٹ کریں ←'),
                          style: const TextStyle(
                            color: Color(0xFF00E5B8),
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ],

              if (_downloadPhase == 'error' && _errorMessage.isNotEmpty) ...[
                const SizedBox(height: 12),
                Container(
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color: const Color(0xFFFF5A79).withAlpha(22),
                    borderRadius: BorderRadius.circular(12),
                  ),
                  child: SelectableText(
                    _errorMessage,
                    style: const TextStyle(
                        fontSize: 11.5, color: Color(0xFFFFA3B5)),
                  ),
                ),
              ],

              if (_isDownloading && _downloadLogLine.isNotEmpty) ...[
                const SizedBox(height: 10),
                Text(
                  _downloadLogLine,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontSize: 10.5, color: Colors.white38),
                ),
              ],
            ],
          ),
        ),

        if (_downloadedFiles.isNotEmpty) ...[
          const SizedBox(height: 20),
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(
                _t('Recent Downloads', 'حالیہ ڈاؤن لوڈز'),
                style: const TextStyle(
                  fontSize: 15,
                  fontWeight: FontWeight.w700,
                  color: Colors.white,
                ),
              ),
              TextButton.icon(
                onPressed: () => _loadDownloadedFiles(),
                icon: const Icon(Icons.refresh_rounded, size: 16),
                label: Text(_t('Refresh', 'ریفریش')),
              ),
            ],
          ),
          const SizedBox(height: 6),
          ..._downloadedFiles.take(5).map((file) {
            final name = file['name'] ?? '';
            final isMp3 = name.toLowerCase().endsWith('.mp3');
            return Container(
              margin: const EdgeInsets.only(bottom: 8),
              decoration: BoxDecoration(
                color: const Color(0xFF111827),
                borderRadius: BorderRadius.circular(16),
                border: Border.all(color: Colors.white.withAlpha(12)),
              ),
              child: ListTile(
                contentPadding:
                    const EdgeInsets.symmetric(horizontal: 14, vertical: 2),
                leading: Container(
                  width: 40,
                  height: 40,
                  decoration: BoxDecoration(
                    color: isMp3
                        ? const Color(0xFF00E5B8).withAlpha(28)
                        : const Color(0xFF6366F1).withAlpha(32),
                    borderRadius: BorderRadius.circular(12),
                  ),
                  child: Icon(
                    isMp3 ? Icons.music_note_rounded : Icons.movie_rounded,
                    color: isMp3
                        ? const Color(0xFF00E5B8)
                        : const Color(0xFF818CF8),
                  ),
                ),
                title: Text(
                  name,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(
                      fontSize: 13.5, fontWeight: FontWeight.w600),
                ),
                subtitle: Text(
                  file['size'] ?? '',
                  style: const TextStyle(fontSize: 11, color: Colors.white54),
                ),
                trailing: IconButton(
                  tooltip: _t('Open in Cutter', 'کٹر میں کھولیں'),
                  icon: const Icon(Icons.content_cut_rounded,
                      color: Color(0xFF00E5B8), size: 20),
                  onPressed: () {
                    final path = file['path'];
                    if (path != null) {
                      setState(() {
                        _selectedFilePath = path;
                        _currentTab = 1;
                      });
                      _loadMediaForCutter(path);
                    }
                  },
                ),
              ),
            );
          }),
        ],
      ],
    );
  }

  Widget _buildCutterTab() {
    final int selectedLenMs = (_endMs - _startMs).clamp(0, _durationMs);
    final vc = _videoController;

    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 6, 18, 24),
      children: [
        Container(
          padding: const EdgeInsets.all(18),
          decoration: BoxDecoration(
            color: const Color(0xFF111827),
            borderRadius: BorderRadius.circular(22),
            border: Border.all(color: Colors.white.withAlpha(16)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Row(
                    children: [
                      Container(
                        padding: const EdgeInsets.all(9),
                        decoration: BoxDecoration(
                          color: const Color(0xFF00E5B8).withAlpha(28),
                          borderRadius: BorderRadius.circular(12),
                        ),
                        child: const Icon(Icons.content_cut_rounded,
                            color: Color(0xFF00E5B8), size: 20),
                      ),
                      const SizedBox(width: 10),
                      Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            _t('Video & Audio Cutter', 'ویڈیو اور آڈیو کٹر'),
                            style: const TextStyle(
                              fontSize: 16,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          Text(
                            _t('Trim MP4 videos or MP3 ringtones',
                                'MP4 ویڈیو کلپس یا MP3 رنگ ٹونز کٹ کریں'),
                            style: const TextStyle(
                                fontSize: 11.5, color: Colors.white54),
                          ),
                        ],
                      ),
                    ],
                  ),
                  IconButton(
                    tooltip: _t('Refresh files', 'فائلیں ریفریش کریں'),
                    icon: const Icon(Icons.refresh_rounded,
                        color: Colors.white70),
                    onPressed: () => _loadDownloadedFiles(),
                  ),
                ],
              ),
              const SizedBox(height: 16),

              DropdownButtonFormField<String>(
                isExpanded: true,
                value: _selectedFilePath,
                dropdownColor: const Color(0xFF161F30),
                decoration: InputDecoration(
                  labelText:
                      _t('Select Downloaded File', 'ڈاؤن لوڈ فائل منتخب کریں'),
                  filled: true,
                  fillColor: const Color(0xFF0A0F1A),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(14),
                    borderSide: BorderSide.none,
                  ),
                ),
                items: _downloadedFiles.map((file) {
                  return DropdownMenuItem<String>(
                    value: file['path'],
                    child: Text(
                      file['name'] ?? '',
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 13.5),
                    ),
                  );
                }).toList(),
                onChanged: (val) {
                  setState(() => _selectedFilePath = val);
                  if (val != null) _loadMediaForCutter(val);
                },
              ),
            ],
          ),
        ),

        const SizedBox(height: 16),

        if (_downloadedFiles.isEmpty)
          Container(
            padding: const EdgeInsets.all(28),
            decoration: BoxDecoration(
              color: const Color(0xFF111827),
              borderRadius: BorderRadius.circular(22),
              border: Border.all(color: Colors.white.withAlpha(14)),
            ),
            child: Column(
              children: [
                const Icon(Icons.video_library_outlined,
                    size: 46, color: Colors.white24),
                const SizedBox(height: 12),
                Text(
                  _t('No downloaded files yet',
                      'ابھی کوئی فائل ڈاؤن لوڈ نہیں ہوئی'),
                  style: const TextStyle(
                      fontSize: 15, fontWeight: FontWeight.w600),
                ),
                const SizedBox(height: 4),
                Text(
                  _t(
                    'Download a video or song first, then preview and trim it here.',
                    'پہلے کوئی ویڈیو یا گانا ڈاؤن لوڈ کریں، پھر یہاں پریویو دیکھ کر کٹ کریں۔',
                  ),
                  textAlign: TextAlign.center,
                  style: const TextStyle(fontSize: 12.5, color: Colors.white54),
                ),
              ],
            ),
          )
        else ...[
          Container(
            padding: const EdgeInsets.all(18),
            decoration: BoxDecoration(
              color: const Color(0xFF111827),
              borderRadius: BorderRadius.circular(22),
              border: Border.all(color: Colors.white.withAlpha(16)),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                if (_isLoadingMedia)
                  const Padding(
                    padding: EdgeInsets.symmetric(vertical: 28),
                    child: Center(child: CircularProgressIndicator()),
                  )
                else if (_mediaLoaded && _durationMs > 0) ...[
                  if (_isSelectedVideo &&
                      vc != null &&
                      vc.value.isInitialized) ...[
                    ClipRRect(
                      borderRadius: BorderRadius.circular(16),
                      child: Container(
                        color: Colors.black,
                        constraints: const BoxConstraints(maxHeight: 230),
                        child: Stack(
                          alignment: Alignment.center,
                          children: [
                            Center(
                              child: AspectRatio(
                                aspectRatio: vc.value.aspectRatio > 0
                                    ? vc.value.aspectRatio
                                    : 16 / 9,
                                child: VideoPlayer(vc),
                              ),
                            ),
                            Positioned.fill(
                              child: GestureDetector(
                                behavior: HitTestBehavior.opaque,
                                onTap: _togglePlayPause,
                                child: AnimatedOpacity(
                                  opacity: _isPlaying ? 0.0 : 1.0,
                                  duration: const Duration(milliseconds: 180),
                                  child: Container(
                                    color: Colors.black38,
                                    child: Center(
                                      child: Container(
                                        padding: const EdgeInsets.all(12),
                                        decoration: const BoxDecoration(
                                          color: Color(0xCC00E5B8),
                                          shape: BoxShape.circle,
                                        ),
                                        child: const Icon(
                                          Icons.play_arrow_rounded,
                                          size: 34,
                                          color: Color(0xFF061318),
                                        ),
                                      ),
                                    ),
                                  ),
                                ),
                              ),
                            ),
                            Positioned(
                              top: 8,
                              right: 8,
                              child: Container(
                                padding: const EdgeInsets.symmetric(
                                    horizontal: 8, vertical: 4),
                                decoration: BoxDecoration(
                                  color: Colors.black.withAlpha(160),
                                  borderRadius: BorderRadius.circular(8),
                                ),
                                child: Text(
                                  '${_formatMs(_positionMs)} / ${_formatMs(_durationMs)}',
                                  style: const TextStyle(
                                    fontSize: 11,
                                    fontWeight: FontWeight.w700,
                                    color: Colors.white,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                    const SizedBox(height: 14),
                  ],

                  _buildVisualTimeline(),
                  const SizedBox(height: 10),
                  Row(
                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                    children: [
                      Text(
                        _formatMs(_positionMs),
                        style: const TextStyle(
                          fontSize: 12.5,
                          fontWeight: FontWeight.w700,
                          color: Color(0xFF00E5B8),
                        ),
                      ),
                      Container(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 10, vertical: 4),
                        decoration: BoxDecoration(
                          color: const Color(0xFF6366F1).withAlpha(38),
                          borderRadius: BorderRadius.circular(20),
                        ),
                        child: Text(
                          _t(
                            'Clip: ${_formatMs(selectedLenMs)}',
                            'کلپ: ${_formatMs(selectedLenMs)}',
                          ),
                          style: const TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w700,
                            color: Color(0xFFA5B4FC),
                          ),
                        ),
                      ),
                      Text(
                        _formatMs(_durationMs),
                        style: const TextStyle(
                            fontSize: 12.5, color: Colors.white60),
                      ),
                    ],
                  ),
                  const SizedBox(height: 6),
                  SliderTheme(
                    data: SliderTheme.of(context).copyWith(
                      activeTrackColor: const Color(0xFF00E5B8),
                      inactiveTrackColor: Colors.white12,
                      thumbColor: const Color(0xFF00E5B8),
                      overlayColor: const Color(0xFF00E5B8).withAlpha(40),
                    ),
                    child: RangeSlider(
                      values: RangeValues(
                        _startMs.toDouble().clamp(0, _durationMs.toDouble()),
                        _endMs
                            .toDouble()
                            .clamp(_startMs.toDouble(), _durationMs.toDouble()),
                      ),
                      min: 0,
                      max: _durationMs.toDouble(),
                      labels: RangeLabels(
                        _formatMs(_startMs),
                        _formatMs(_endMs),
                      ),
                      onChanged: (RangeValues values) {
                        final int s = values.start.round();
                        final int e = values.end.round();
                        if (e - s < 1000) return;
                        final bool startMoved = s != _startMs;
                        setState(() {
                          _startMs = s;
                          _endMs = e;
                          _startController.text = _formatMs(s);
                          _endController.text = _formatMs(e);
                        });
                        if (_isSelectedVideo && !_isPlaying) {
                          _seekTo(startMoved ? s : e);
                        }
                      },
                    ),
                  ),
                  const SizedBox(height: 6),
                  Row(
                    children: [
                      Expanded(
                        flex: 3,
                        child: SizedBox(
                          height: 46,
                          child: ElevatedButton.icon(
                            style: ElevatedButton.styleFrom(
                              backgroundColor: _isPlaying && !_isPreviewingCut
                                  ? const Color(0xFFF59E0B)
                                  : const Color(0xFF1F2937),
                              foregroundColor: _isPlaying && !_isPreviewingCut
                                  ? Colors.black
                                  : Colors.white,
                              elevation: 0,
                              padding:
                                  const EdgeInsets.symmetric(horizontal: 10),
                              shape: RoundedRectangleBorder(
                                borderRadius: BorderRadius.circular(14),
                              ),
                            ),
                            onPressed: _togglePlayPause,
                            icon: Icon(
                              _isPlaying
                                  ? Icons.pause_rounded
                                  : Icons.play_arrow_rounded,
                              size: 20,
                            ),
                            label: Text(
                              _isPlaying
                                  ? _t('Pause', 'پاز')
                                  : _t('Play', 'پلے'),
                              maxLines: 1,
                              softWrap: false,
                              overflow: TextOverflow.fade,
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        flex: 4,
                        child: SizedBox(
                          height: 46,
                          child: ElevatedButton.icon(
                            style: ElevatedButton.styleFrom(
                              backgroundColor: const Color(0xFF6366F1),
                              foregroundColor: Colors.white,
                              elevation: 0,
                              padding:
                                  const EdgeInsets.symmetric(horizontal: 10),
                              shape: RoundedRectangleBorder(
                                borderRadius: BorderRadius.circular(14),
                              ),
                            ),
                            onPressed: _previewSelectedRange,
                            icon: Icon(
                              _isSelectedVideo
                                  ? Icons.play_circle_outline_rounded
                                  : Icons.headphones_rounded,
                              size: 18,
                            ),
                            label: Text(
                              _t('Preview Cut', 'کٹ حصہ دیکھیں'),
                              maxLines: 1,
                              softWrap: false,
                              overflow: TextOverflow.ellipsis,
                              style:
                                  const TextStyle(fontWeight: FontWeight.w700),
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      SizedBox(
                        height: 46,
                        width: 46,
                        child: IconButton(
                          style: IconButton.styleFrom(
                            backgroundColor: const Color(0xFF1F2937),
                            foregroundColor: Colors.white70,
                            shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(14),
                            ),
                          ),
                          tooltip: _t('Stop', 'اسٹاپ'),
                          onPressed: _stopPlayback,
                          icon: const Icon(Icons.stop_rounded),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 18),
                ],

                if (_isSelectedVideo) ...[
                  Text(
                    _t('Save Cut As', 'کس فارمیٹ میں سیو کریں'),
                    style: const TextStyle(
                      fontSize: 12.5,
                      fontWeight: FontWeight.w600,
                      color: Colors.white70,
                    ),
                  ),
                  const SizedBox(height: 8),
                  Row(
                    children: [
                      Expanded(
                        child: _buildModeCard(
                          icon: Icons.movie_creation_outlined,
                          title: _t('Video Clip', 'ویڈیو کلپ'),
                          subtitle: 'MP4 • Lossless',
                          selected: _cutOutputMode == 'video',
                          accentColor: const Color(0xFF6366F1),
                          onTap: () => setState(() => _cutOutputMode = 'video'),
                        ),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: _buildModeCard(
                          icon: Icons.music_note_rounded,
                          title: _t('Ringtone', 'آڈیو رنگ ٹون'),
                          subtitle: 'MP3 Audio',
                          selected: _cutOutputMode == 'audio',
                          accentColor: const Color(0xFF00E5B8),
                          onTap: () => setState(() => _cutOutputMode = 'audio'),
                        ),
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
                          labelText: _t('Start (MM:SS)', 'شروع (MM:SS)'),
                          filled: true,
                          fillColor: const Color(0xFF0A0F1A),
                          border: OutlineInputBorder(
                            borderRadius: BorderRadius.circular(14),
                            borderSide: BorderSide.none,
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
                          labelText: _t('End (MM:SS)', 'اختتام (MM:SS)'),
                          filled: true,
                          fillColor: const Color(0xFF0A0F1A),
                          border: OutlineInputBorder(
                            borderRadius: BorderRadius.circular(14),
                            borderSide: BorderSide.none,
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
                    labelText: (_isSelectedVideo && _cutOutputMode == 'video')
                        ? _t('Output File Name (MP4)', 'نئی فائل کا نام (MP4)')
                        : _t('Output File Name (MP3)', 'نئی فائل کا نام (MP3)'),
                    prefixIcon: const Icon(Icons.drive_file_rename_outline,
                        color: Colors.white54),
                    filled: true,
                    fillColor: const Color(0xFF0A0F1A),
                    border: OutlineInputBorder(
                      borderRadius: BorderRadius.circular(14),
                      borderSide: BorderSide.none,
                    ),
                  ),
                ),
                const SizedBox(height: 16),

                SizedBox(
                  height: 52,
                  child: ElevatedButton.icon(
                    style: ElevatedButton.styleFrom(
                      backgroundColor:
                          (_isSelectedVideo && _cutOutputMode == 'video')
                              ? const Color(0xFF6366F1)
                              : const Color(0xFF00E5B8),
                      foregroundColor:
                          (_isSelectedVideo && _cutOutputMode == 'video')
                              ? Colors.white
                              : const Color(0xFF061318),
                      elevation: 0,
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(16),
                      ),
                    ),
                    onPressed: _isCutting ? null : _cutMedia,
                    icon: const Icon(Icons.content_cut_rounded),
                    label: Text(
                      _isCutting
                          ? _t('Cutting...', 'کٹنگ ہو رہی ہے...')
                          : (_isSelectedVideo && _cutOutputMode == 'video')
                              ? _t('Cut & Save MP4 Video',
                                  'ویڈیو کٹ کریں اور MP4 سیو کریں')
                              : _t('Cut & Save MP3',
                                  'کٹ کریں اور MP3 سیو کریں'),
                      style: const TextStyle(
                        fontSize: 15,
                        fontWeight: FontWeight.w800,
                      ),
                    ),
                  ),
                ),

                if (_cutStatus.isNotEmpty) ...[
                  const SizedBox(height: 12),
                  Container(
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: (_cutStatusIsError
                              ? const Color(0xFFFF5A79)
                              : const Color(0xFF10B981))
                          .withAlpha(24),
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: SelectableText(
                      _cutStatus,
                      style: TextStyle(
                        fontSize: 12,
                        color: _cutStatusIsError
                            ? const Color(0xFFFFA3B5)
                            : const Color(0xFF6EE7B7),
                      ),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ],
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    return Directionality(
      textDirection: _isUr ? TextDirection.rtl : TextDirection.ltr,
      child: Scaffold(
        body: SafeArea(
          child: Column(
            children: [
              Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 18, vertical: 12),
                child: Row(
                  children: [
                    const Expanded(
                      child: Text(
                        'Favorite Downloader',
                        style: TextStyle(
                          fontSize: 20,
                          fontWeight: FontWeight.w800,
                          letterSpacing: -0.4,
                        ),
                      ),
                    ),
                    InkWell(
                      borderRadius: BorderRadius.circular(20),
                      onTap: _toggleLanguage,
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 12, vertical: 7),
                        decoration: BoxDecoration(
                          color: const Color(0xFF151E2E),
                          borderRadius: BorderRadius.circular(20),
                          border: Border.all(
                            color: const Color(0xFF00E5B8).withAlpha(90),
                          ),
                        ),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            const Icon(Icons.translate_rounded,
                                size: 15, color: Color(0xFF00E5B8)),
                            const SizedBox(width: 6),
                            Text(
                              _isUr ? 'EN' : 'اردو',
                              style: const TextStyle(
                                fontSize: 12,
                                fontWeight: FontWeight.w700,
                                color: Colors.white,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                    const SizedBox(width: 8),
                    IconButton(
                      tooltip: _t('Update Downloader', 'ڈاؤن لوڈر اپ ڈیٹ کریں'),
                      style: IconButton.styleFrom(
                        backgroundColor: const Color(0xFF151E2E),
                      ),
                      icon: _isUpdatingEngine
                          ? const SizedBox(
                              width: 16,
                              height: 16,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.system_update_alt_rounded,
                              size: 19, color: Colors.white70),
                      onPressed: _isDownloading ? null : _updateEngine,
                    ),
                  ],
                ),
              ),

              Expanded(
                child: IndexedStack(
                  index: _currentTab,
                  children: [
                    _buildDownloadTab(),
                    _buildCutterTab(),
                  ],
                ),
              ),
            ],
          ),
        ),

        bottomNavigationBar: Container(
          decoration: BoxDecoration(
            color: const Color(0xFF0E1420),
            border: Border(
              top: BorderSide(color: Colors.white.withAlpha(14)),
            ),
          ),
          child: NavigationBar(
            height: 68,
            backgroundColor: Colors.transparent,
            indicatorColor: const Color(0xFF00E5B8).withAlpha(35),
            selectedIndex: _currentTab,
            onDestinationSelected: (idx) {
              if (idx != 1 && _isPlaying) {
                _togglePlayPause();
              }
              setState(() => _currentTab = idx);
            },
            destinations: [
              NavigationDestination(
                icon: const Icon(Icons.download_outlined),
                selectedIcon: const Icon(Icons.download_rounded,
                    color: Color(0xFF00E5B8)),
                label: _t('Downloader', 'ڈاؤن لوڈر'),
              ),
              NavigationDestination(
                icon: const Icon(Icons.content_cut_outlined),
                selectedIcon: const Icon(Icons.content_cut_rounded,
                    color: Color(0xFF00E5B8)),
                label: _t('Media Cutter', 'میڈیا کٹر'),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
