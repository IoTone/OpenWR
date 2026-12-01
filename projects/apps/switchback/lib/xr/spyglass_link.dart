// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
//
// The link to Spyglass (M5StickC Plus + Unit Glass): the same Nordic UART
// console as goggl1 and the maplet. A line goes out, the reply is whatever
// comes back before the `ok> ` prompt. Lines the Stick sends on its own
// (`evt: shutter`, `evt: glass N`) come out of [events].
import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter_blue_plus/flutter_blue_plus.dart';

import '../goggle/nus_transport.dart';

enum SpyLink { off, scanning, connecting, linked }

class SpyglassLink extends ChangeNotifier {
  SpyglassLink({ConsoleTransport? transport}) : _t = transport ?? NusTransport() {
    _t.incoming.listen(_onIncoming);
    _t.connected.listen((bool up) {
      if (!up && _state == SpyLink.linked) {
        _set(SpyLink.off);
        _failPending('link lost');
      }
    });
  }

  static const String deviceName = 'Spyglass';
  static const int chunk = 110; // bytes a line: 220 hex characters plus the word fit the Stick's input line

  final ConsoleTransport _t;
  final StreamController<String> _events = StreamController<String>.broadcast();
  final StringBuffer _buf = StringBuffer();
  Completer<String>? _reply;
  Timer? _retry;
  SpyLink _state = SpyLink.off;
  bool _wanted = false;
  String lastError = '';
  int lastRttMs = 0;

  SpyLink get state => _state;
  bool get linked => _state == SpyLink.linked;
  Stream<String> get events => _events.stream;

  void _set(SpyLink s) {
    if (_state == s) return;
    _state = s;
    debugPrint('[spy] link $s');
    notifyListeners();
  }

  /// Keep trying to find and hold a Spyglass until [stop].
  void start() {
    _wanted = true;
    _retry ??= Timer.periodic(const Duration(seconds: 6), (_) => _tryConnect());
    unawaited(_tryConnect());
  }

  void stop() {
    _wanted = false;
    _retry?.cancel();
    _retry = null;
    unawaited(_t.disconnect());
    _set(SpyLink.off);
  }

  Future<void> _tryConnect() async {
    if (!_wanted || _state != SpyLink.off) return;
    _set(SpyLink.scanning);
    try {
      String? id;
      final StreamSubscription<List<ScanResult>> sub = FlutterBluePlus.onScanResults.listen((List<ScanResult> rs) {
        for (final ScanResult r in rs) {
          if (r.advertisementData.advName == deviceName || r.device.platformName == deviceName) id = r.device.remoteId.str;
        }
      });
      await FlutterBluePlus.startScan(withNames: <String>[deviceName], timeout: const Duration(seconds: 5));
      for (int i = 0; i < 50 && id == null; i++) {
        await Future<void>.delayed(const Duration(milliseconds: 100));
      }
      await FlutterBluePlus.stopScan();
      await sub.cancel();
      if (id == null) {
        lastError = 'Spyglass not found';
        _set(SpyLink.off);
        return;
      }
      _set(SpyLink.connecting);
      await _t.connect(id!);
      _set(SpyLink.linked);
      lastError = '';
      // 7.5 to 15 ms connection interval: a frame is ten round trips.
      await send('6 12 ble-conn!');
      debugPrint('[spy] ${tagLine(await send('stat.'), 'stat:')}');
    } catch (e) {
      lastError = e.toString();
      debugPrint('[spy] connect failed: $e');
      _set(SpyLink.off);
    }
  }

  void _onIncoming(String text) {
    _buf.write(text);
    String s = _buf.toString();
    // Events are whole lines; take them out wherever they land.
    for (final RegExpMatch m in RegExp(r'evt: [^\r\n]*\r?\n').allMatches(s).toList()) {
      _events.add(m.group(0)!.trim());
    }
    s = s.replaceAll(RegExp(r'evt: [^\r\n]*\r?\n'), '');
    final int at = s.indexOf('ok> ');
    if (at >= 0) {
      final String reply = s.substring(0, at);
      _buf
        ..clear()
        ..write(s.substring(at + 4));
      final Completer<String>? c = _reply;
      _reply = null;
      if (c != null && !c.isCompleted) c.complete(reply);
    } else {
      _buf
        ..clear()
        ..write(s);
    }
  }

  void _failPending(String why) {
    final Completer<String>? c = _reply;
    _reply = null;
    if (c != null && !c.isCompleted) c.completeError(StateError(why));
  }

  Future<void> _queue = Future<void>.value();

  /// Send one line; the reply without the prompt. One command at a time.
  Future<String> send(String line, {Duration timeout = const Duration(seconds: 6)}) {
    final Completer<String> done = Completer<String>();
    _queue = _queue.then((_) async {
      try {
        if (!linked) throw StateError('not linked');
        final Stopwatch sw = Stopwatch()..start();
        final Completer<String> c = Completer<String>();
        _reply = c;
        await _t.writeLine(line);
        final String r = await c.future.timeout(timeout, onTimeout: () {
          _reply = null;
          throw TimeoutException('no reply to "${line.length > 24 ? line.substring(0, 24) : line}"');
        });
        lastRttMs = sw.elapsedMilliseconds;
        done.complete(r);
      } catch (e) {
        done.completeError(e);
      }
    });
    return done.future;
  }

  /// The `img:` (or other `tag:`) line of a reply.
  static String tagLine(String reply, String tag) =>
      reply.split('\n').map((String l) => l.trim()).firstWhere((String l) => l.startsWith(tag), orElse: () => '');

  /// Push a frame as number [n]. Returns the Stick's `img:` line, for example
  /// `img: shown 12 342 ms`. [onProgress] gets bytes sent out of 1 024.
  Future<String> pushFrame(int n, Uint8List frame, {void Function(int sent, int total)? onProgress}) async {
    // img-begin rides on the first line and img-end on the last: ten round
    // trips instead of twelve.
    String reply = '';
    for (int i = 0; i < frame.length; i += chunk) {
      final int end = (i + chunk < frame.length) ? i + chunk : frame.length;
      final String hex = frame.sublist(i, end).map((int b) => b.toRadixString(16).padLeft(2, '0')).join();
      final bool last = end == frame.length;
      reply = await send('${i == 0 ? '$n img-begin ' : ''}s" $hex" img-hex!${last ? ' img-end' : ''}',
          timeout: Duration(seconds: last ? 10 : 6));
      onProgress?.call(end, frame.length);
    }
    return tagLine(reply, 'img:');
  }
}
