// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
//
// SwitchbackXR for Android XR: the entry point of the xr flavor. This flat
// panel is basecamp: the link to Spyglass, the reel as a grid, and the
// actions with no spatial equivalent yet. The spatial scene (reticle, reel,
// send chip) is drawn by the Kotlin layer in android/app/src/xr.
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:provider/provider.dart';

import 'xr/glitch.dart';
import 'xr/spyglass_link.dart';
import 'xr/xr_controller.dart';

const String xrVersion = '0.2.0';

// The glass palette: light on clear glass.
const Color fog = Color(0xFFF3F4F1);
const Color moss = Color(0xFF7FC8A3);
const Color alpenglow = Color(0xFFF08A62);
const Color headlamp = Color(0xFFF2A33A);
const Color hiVis = Color(0xFFFFD23F);
const Color basalt = Color(0xFF141816);

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  final SpyglassLink link = SpyglassLink();
  final XrController xr = XrController(link: link);
  runApp(MultiProvider(
    providers: <ChangeNotifierProvider<dynamic>>[
      ChangeNotifierProvider<SpyglassLink>.value(value: link),
      ChangeNotifierProvider<XrController>.value(value: xr),
    ],
    child: const SwitchbackXrApp(),
  ));
  await xr.load();
  await <Permission>[Permission.bluetoothScan, Permission.bluetoothConnect, Permission.locationWhenInUse].request();
  link.start();
}

class SwitchbackXrApp extends StatelessWidget {
  const SwitchbackXrApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SwitchbackXR',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        scaffoldBackgroundColor: basalt,
        fontFamily: 'AtkinsonHyperlegible',
        colorScheme: const ColorScheme.dark(primary: alpenglow, secondary: moss, surface: basalt),
      ),
      home: const Basecamp(),
    );
  }
}

class Basecamp extends StatelessWidget {
  const Basecamp({super.key});

  @override
  Widget build(BuildContext context) {
    final XrController xr = context.watch<XrController>();
    final SpyglassLink link = context.watch<SpyglassLink>();
    final (String linkText, Color linkColor) = switch (link.state) {
      SpyLink.linked => ('SPYGLASS LINKED', moss),
      SpyLink.connecting => ('CONNECTING', headlamp),
      SpyLink.scanning => ('LOOKING FOR SPYGLASS', headlamp),
      SpyLink.off => ('SPYGLASS NOT LINKED', hiVis),
    };
    final ReelFrame? sel = xr.frame(xr.selected);
    return Scaffold(
      body: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: <Widget>[
            Row(
              children: <Widget>[
                const Text('SwitchbackXR', style: TextStyle(fontFamily: 'BricolageGrotesque', fontSize: 34, color: fog)),
                const SizedBox(width: 12),
                const Text('v$xrVersion', style: TextStyle(fontSize: 18, color: Color(0xFFA9B2AD))),
                const Spacer(),
                Text(linkText, style: TextStyle(fontSize: 22, fontWeight: FontWeight.w700, color: linkColor)),
              ],
            ),
            const SizedBox(height: 16),
            Wrap(
              spacing: 12,
              runSpacing: 12,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: <Widget>[
                FilledButton(onPressed: xr.capture, child: const Text('CAPTURE', style: TextStyle(fontSize: 22))),
                OutlinedButton(
                  onPressed: sel == null || sel.n == xr.onGlass ? null : () => xr.sendToGlass(sel.n),
                  child: Text(sel == null ? 'SEND TO GLASS' : 'SEND #${sel.n} TO GLASS', style: const TextStyle(fontSize: 22)),
                ),
                SegmentedButton<GlitchLevel>(
                  segments: const <ButtonSegment<GlitchLevel>>[
                    ButtonSegment<GlitchLevel>(value: GlitchLevel.clean, label: Text('Clean')),
                    ButtonSegment<GlitchLevel>(value: GlitchLevel.glitch, label: Text('Glitch')),
                    ButtonSegment<GlitchLevel>(value: GlitchLevel.wrecked, label: Text('Wrecked')),
                  ],
                  selected: <GlitchLevel>{xr.level},
                  onSelectionChanged: (Set<GlitchLevel> s) => xr.setLevel(s.first),
                ),
              ],
            ),
            const SizedBox(height: 12),
            Text(
              xr.note.isEmpty ? (xr.onGlass < 0 ? 'Nothing on the Glass yet.' : 'On the Glass: #${xr.onGlass}') : xr.note,
              style: const TextStyle(fontSize: 20, color: fog),
            ),
            const SizedBox(height: 16),
            Expanded(
              child: xr.frames.isEmpty
                  ? const Center(child: Text('NO CAPTURES YET', style: TextStyle(fontSize: 28, color: fog)))
                  : GridView.count(
                      crossAxisCount: 4,
                      childAspectRatio: 16 / 11,
                      mainAxisSpacing: 12,
                      crossAxisSpacing: 12,
                      children: xr.frames.reversed.map((ReelFrame f) {
                        final bool isSel = f.n == xr.selected, isGlass = f.n == xr.onGlass;
                        return InkWell(
                          onTap: () => xr.select(f.n),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: <Widget>[
                              Expanded(
                                child: Container(
                                  decoration: BoxDecoration(
                                    border: Border.all(color: isGlass ? moss : (isSel ? alpenglow : fog), width: isSel || isGlass ? 4 : 1),
                                  ),
                                  child: Image.file(File(f.path), fit: BoxFit.cover, width: double.infinity, cacheWidth: 400),
                                ),
                              ),
                              Text(
                                '#${f.n}  ${f.clock}  ${isGlass ? 'ON GLASS' : f.state == FrameState.notSent ? 'NOT SENT' : f.state == FrameState.sending ? 'SENDING' : ''}',
                                style: TextStyle(fontSize: 16, color: isGlass ? moss : fog),
                              ),
                            ],
                          ),
                        );
                      }).toList(),
                    ),
            ),
          ],
        ),
      ),
    );
  }
}
