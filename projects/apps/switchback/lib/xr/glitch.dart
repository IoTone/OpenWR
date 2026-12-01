// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
//
// The Spyglass glitch: a colour capture becomes a 128x64 1-bit frame for the
// Unit Glass. Rows 0..55 are the picture (the centre 16:7 strip of a 16:9
// capture), rows 57..63 a caption in the 5x7 font. The result is 1 024
// bytes, row-major, 16 bytes a row, most significant bit first, 1 = lit.
//
// The glitch is seeded by the frame number, so a frame always glitches the
// same way and a re-send matches. The steps mirror
// prototypes/spyglass_stickcplus_espidforth/tools/glitch_frames.py.
import 'dart:math';
import 'dart:typed_data';

import '../map/font5x7.dart';

const int glassW = 128;
const int glassH = 64;
const int frameBytes = 1024;
const int _picH = 56;

/// 0 clean, 1 glitch, 2 wrecked.
enum GlitchLevel { clean, glitch, wrecked }

const List<List<int>> _bayer = <List<int>>[
  <int>[0, 8, 2, 10],
  <int>[12, 4, 14, 6],
  <int>[3, 11, 1, 9],
  <int>[15, 7, 13, 5],
];

/// Mean brightness 0..255 of an RGBA image: a capture below about 12 is a
/// black frame (the camera's exposure had not settled) and is not worth sending.
double meanLuma(Uint8List rgba) {
  double sum = 0;
  final int n = rgba.length ~/ 4;
  for (int i = 0; i < n; i++) {
    sum += 0.299 * rgba[i * 4] + 0.587 * rgba[i * 4 + 1] + 0.114 * rgba[i * 4 + 2];
  }
  return n == 0 ? 0 : sum / n;
}

/// [rgba] is the capture scaled to 128 x [srcH] (72 for 16:9), 4 bytes a pixel.
Uint8List glitchFrame(Uint8List rgba, int srcH, {required int number, required GlitchLevel level, required String caption}) {
  final int lvl = level.index;
  final Random rng = Random(number);
  final int top = ((srcH - _picH) ~/ 2).clamp(0, srcH);
  final Float64List g = Float64List(glassW * _picH);
  final int off = 2 * lvl;
  double lo, hi;
  for (int y = 0; y < _picH; y++) {
    final int sy = (top + y).clamp(0, srcH - 1);
    for (int x = 0; x < glassW; x++) {
      // Red slides right and blue left before the grey: the ghost edges.
      final int xr = (x - off) % glassW, xb = (x + off) % glassW;
      final double v = (0.299 * rgba[(sy * glassW + xr) * 4] +
              0.587 * rgba[(sy * glassW + x) * 4 + 1] +
              0.114 * rgba[(sy * glassW + xb) * 4 + 2]) /
          255.0;
      g[y * glassW + x] = v;
    }
  }
  // Auto-level between the 2nd and 98th percentiles, so one dark corner or
  // one highlight does not flatten the rest of a low-contrast scene.
  final Float64List sorted = Float64List.fromList(g)..sort();
  lo = sorted[(sorted.length * 0.02).floor()];
  hi = sorted[(sorted.length * 0.98).floor()];
  final double span = (hi - lo) < 1e-6 ? 1 : hi - lo;
  for (int i = 0; i < g.length; i++) {
    g[i] = ((g[i] - lo) / span).clamp(0.0, 1.0);
  }
  if (lvl > 0) {
    for (int k = 0; k < 3 * lvl; k++) {
      // a band of rows slides sideways
      final int y0 = rng.nextInt(52), hh = 2 + rng.nextInt(5), dx = (rng.nextInt(29) - 14) * lvl;
      for (int y = y0; y < y0 + hh && y < _picH; y++) {
        final Float64List row = Float64List.fromList(g.sublist(y * glassW, (y + 1) * glassW));
        for (int x = 0; x < glassW; x++) {
          g[y * glassW + (x + dx) % glassW] = row[x];
        }
      }
    }
    for (int k = 0; k < 2 * lvl; k++) {
      // a dropped scanline
      final int y = rng.nextInt(_picH);
      for (int x = 0; x < glassW; x++) {
        g[y * glassW + x] = 0;
      }
    }
    for (int k = 0; k < 1 + lvl; k++) {
      // a block copied somewhere else
      final int y0 = rng.nextInt(44), x0 = rng.nextInt(100), bh = 6 + rng.nextInt(6), bw = 16 + rng.nextInt(12);
      final int x1 = rng.nextInt(glassW - bw);
      for (int y = y0; y < y0 + bh && y < _picH; y++) {
        final Float64List blk = Float64List.fromList(g.sublist(y * glassW + x0, y * glassW + x0 + bw));
        for (int x = 0; x < bw; x++) {
          g[y * glassW + x1 + x] = blk[x];
        }
      }
    }
  }
  final Uint8List out = Uint8List(frameBytes);
  for (int y = 0; y < _picH; y++) {
    for (int x = 0; x < glassW; x++) {
      final double v = ((g[y * glassW + x] - 0.5) * 1.4 + 0.5).clamp(0.0, 1.0);
      if (v > _bayer[y & 3][x & 3] / 16.0 + 1 / 32) out[y * 16 + (x >> 3)] |= 0x80 >> (x & 7);
    }
  }
  int cx = 1;
  for (final int ch in caption.codeUnits) {
    if (cx + 5 > glassW) break;
    final List<int> cols = font5x7[(ch < 32 || ch > 126) ? 31 : ch - 32];
    for (int c = 0; c < 5; c++) {
      for (int r = 0; r < 7; r++) {
        if (cols[c] >> r & 1 != 0) out[(57 + r) * 16 + ((cx + c) >> 3)] |= 0x80 >> ((cx + c) & 7);
      }
    }
    cx += 6;
  }
  return out;
}
