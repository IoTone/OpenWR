// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
//
// SwitchbackXR's core: the reel of captures, the glitch, and the send to
// Spyglass. The Kotlin XR layer owns the camera and draws the spatial scene;
// it tells this controller what happened (captured, select, send, step) and
// is told what to show (state) over one platform channel.
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

import 'glitch.dart';
import 'spyglass_link.dart';

enum FrameState { kept, sending, sent, notSent }

class ReelFrame {
  ReelFrame({required this.n, required this.path, required this.at, this.state = FrameState.kept});
  final int n;
  final String path; // the reticle crop, a JPEG
  final DateTime at;
  FrameState state;
  Uint8List? bits; // the 1 024-byte Glass frame

  String get clock => '${at.hour.toString().padLeft(2, '0')}:${at.minute.toString().padLeft(2, '0')}';

  Map<String, Object?> toJson() => <String, Object?>{'n': n, 'path': path, 'at': at.millisecondsSinceEpoch, 'state': state.name};

  static ReelFrame fromJson(Map<String, Object?> j) => ReelFrame(
        n: j['n']! as int,
        path: j['path']! as String,
        at: DateTime.fromMillisecondsSinceEpoch(j['at']! as int),
        state: FrameState.values.firstWhere((FrameState s) => s.name == j['state'], orElse: () => FrameState.kept),
      );
}

class XrController extends ChangeNotifier {
  XrController({required this.link}) {
    _ch.setMethodCallHandler(_onNative);
    link.addListener(_push);
    link.events.listen(_onEvent);
  }

  static const MethodChannel _ch = MethodChannel('switchback/xr');
  static const int reelCap = 200;

  final SpyglassLink link;
  final List<ReelFrame> frames = <ReelFrame>[]; // oldest first
  int selected = -1;
  int onGlass = -1;
  GlitchLevel level = GlitchLevel.glitch;
  String chipTitle = '';
  String chipSub = '';
  int chipPct = -1;
  String note = ''; // the last thing worth telling, for the flat panel
  Timer? _chipTimer;
  File? _index;
  int? _queued; // newest frame waiting for the link to be free
  bool _sending = false;

  ReelFrame? frame(int n) {
    for (final ReelFrame f in frames) {
      if (f.n == n) return f;
    }
    return null;
  }

  Future<void> load() async {
    final Directory dir = await getApplicationDocumentsDirectory();
    _index = File('${dir.path}/reel.json');
    try {
      if (_index!.existsSync()) {
        final Map<String, Object?> j = jsonDecode(await _index!.readAsString()) as Map<String, Object?>;
        for (final Object? e in j['frames']! as List<Object?>) {
          final ReelFrame f = ReelFrame.fromJson((e! as Map<Object?, Object?>).cast<String, Object?>());
          if (!File(f.path).existsSync()) continue;
          if (f.state == FrameState.sending) f.state = FrameState.notSent; // the process died mid-send
          final File b = File('${f.path}.bits');
          if (b.existsSync()) f.bits = await b.readAsBytes();
          frames.add(f);
        }
        if (frames.isNotEmpty) selected = frames.last.n;
      }
    } catch (e) {
      debugPrint('[xr] reel load failed: $e');
    }
    debugPrint('[xr] reel: ${frames.length} frames');
    _push();
  }

  Future<void> _save() async {
    final File? f = _index;
    if (f == null) return;
    await f.writeAsString(jsonEncode(<String, Object?>{'frames': frames.map((ReelFrame e) => e.toJson()).toList()}));
  }

  // ---- from the XR layer -------------------------------------------------

  Future<Object?> _onNative(MethodCall call) async {
    final Map<Object?, Object?> a = (call.arguments as Map<Object?, Object?>?) ?? <Object?, Object?>{};
    switch (call.method) {
      case 'ready':
        _push();
      case 'captured':
        unawaited(_onCaptured(a['path']! as String));
      case 'captureFailed':
        note = 'Capture failed: ${a['why']}';
        _chip('NO PICTURE', '${a['why']}', hold: true);
      case 'select':
        select(a['n']! as int);
      case 'step':
        step(a['d']! as int);
      case 'send':
        unawaited(sendToGlass(a['n']! as int));
    }
    return null;
  }

  /// Ask the XR layer to take a picture (the flat panel's button, the Stick's button A).
  Future<void> capture() async {
    try {
      await _ch.invokeMethod<void>('capture');
    } catch (e) {
      note = 'Capture: $e';
      notifyListeners();
    }
  }

  void _onEvent(String evt) {
    debugPrint('[spy] $evt');
    if (evt == 'evt: shutter') {
      unawaited(capture());
    } else if (evt.startsWith('evt: glass ')) {
      onGlass = int.tryParse(evt.substring(11).trim()) ?? onGlass;
      _push();
    }
  }

  void select(int n) {
    if (frame(n) == null) return;
    selected = n;
    _push();
  }

  /// One frame older (-1) or newer (+1); stops at the ends.
  void step(int d) {
    final int i = frames.indexWhere((ReelFrame f) => f.n == selected);
    if (i < 0) return;
    final int j = (i + d).clamp(0, frames.length - 1);
    if (j != i) select(frames[j].n);
  }

  void setLevel(GlitchLevel l) {
    level = l;
    notifyListeners();
  }

  Future<void> _onCaptured(String path) async {
    final int n = frames.isEmpty ? 1 : frames.last.n + 1;
    final ReelFrame f = ReelFrame(n: n, path: path, at: DateTime.now());
    frames.add(f);
    while (frames.length > reelCap) {
      frames.removeAt(0);
    }
    selected = n;
    note = 'Captured #$n';
    _push();
    if (link.linked) unawaited(link.send('$n cap!').catchError((Object _) => ''));
    try {
      final Uint8List jpg = await File(path).readAsBytes();
      final ui.Codec codec = await ui.instantiateImageCodec(jpg, targetWidth: glassW, targetHeight: 72);
      final ui.Image img = (await codec.getNextFrame()).image;
      final ByteData? raw = await img.toByteData(format: ui.ImageByteFormat.rawRgba);
      img.dispose();
      final Uint8List rgba = raw!.buffer.asUint8List();
      final double luma = meanLuma(rgba);
      debugPrint('[xr] capture #$n mean luma ${luma.toStringAsFixed(1)}');
      f.bits = glitchFrame(rgba, 72, number: n, level: level, caption: '#$n ${f.clock}');
      await File('$path.bits').writeAsBytes(f.bits!);
      if (luma < 6) note = 'Capture #$n is nearly black';
    } catch (e) {
      debugPrint('[xr] glitch failed: $e');
      note = 'Glitch failed: $e';
    }
    await _save();
    _push();
    await sendToGlass(n);
  }

  /// Send frame [n] to the Glass. While another send runs, only the newest request waits.
  Future<void> sendToGlass(int n) async {
    final ReelFrame? f = frame(n);
    if (f == null || f.bits == null) return;
    if (_sending) {
      _queued = n;
      return;
    }
    if (!link.linked) {
      f.state = FrameState.notSent;
      note = '#$n not sent: Spyglass is not linked';
      _chip('NOT SENT', 'NO LINK', hold: true);
      await _save();
      return;
    }
    _sending = true;
    f.state = FrameState.sending;
    _chip('SENDING', '0/10', pct: 0, keep: true);
    final Stopwatch sw = Stopwatch()..start();
    try {
      final String r = await link.pushFrame(n, f.bits!, onProgress: (int sent, int total) {
        _chip('SENDING', '${(sent + SpyglassLink.chunk - 1) ~/ SpyglassLink.chunk}/${(total + SpyglassLink.chunk - 1) ~/ SpyglassLink.chunk}',
            pct: sent * 100 ~/ total, keep: true);
      });
      debugPrint('[xr] #$n -> "$r" in ${sw.elapsedMilliseconds} ms (rtt ${link.lastRttMs} ms)');
      if (r.startsWith('img: shown')) {
        f.state = FrameState.sent;
        onGlass = n;
        note = '#$n on the Glass in ${(sw.elapsedMilliseconds / 1000).toStringAsFixed(1)} s';
        _cue('ok');
        _chip('ON GLASS', '#$n');
      } else {
        f.state = FrameState.notSent;
        note = '#$n: ${r.isEmpty ? 'no answer' : r}';
        _cue('fail');
        _chip('NOT SENT', r.contains('no glass') ? 'NO GLASS' : 'BAD FRAME', hold: true);
      }
    } catch (e) {
      f.state = FrameState.notSent;
      note = '#$n not sent: $e';
      _cue('fail');
      _chip('NOT SENT', 'LINK', hold: true);
    }
    _sending = false;
    await _save();
    _push();
    final int? next = _queued;
    _queued = null;
    if (next != null && next != n) await sendToGlass(next);
  }

  // ---- to the XR layer ---------------------------------------------------

  void _cue(String name) => unawaited(_ch.invokeMethod<void>('cue', <String, Object?>{'name': name}).catchError((Object _) {}));

  /// The head-locked chip: a step, and a percentage while one is known.
  /// It leaves 3 s after a final state; [hold] keeps a failure up for 6 s.
  void _chip(String title, String sub, {int pct = -1, bool keep = false, bool hold = false}) {
    chipTitle = title;
    chipSub = sub;
    chipPct = pct;
    _chipTimer?.cancel();
    if (!keep) {
      _chipTimer = Timer(Duration(seconds: hold ? 6 : 3), () {
        chipTitle = '';
        _push();
      });
    }
    _push();
  }

  void _push() {
    notifyListeners();
    final ReelFrame? sel = frame(selected);
    unawaited(_ch.invokeMethod<void>('state', <String, Object?>{
      'frames': frames
          .map((ReelFrame f) => <String, Object?>{'n': f.n, 'path': f.path, 'clock': f.clock, 'state': f.state.name})
          .toList(),
      'selected': selected,
      'onGlass': onGlass,
      'linked': link.linked,
      'link': link.state.name,
      'chipTitle': chipTitle,
      'chipSub': chipSub,
      'chipPct': chipPct,
      'bits': sel?.bits,
    }).catchError((Object _) {}));
  }
}
