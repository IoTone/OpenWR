# SwitchbackXR for Android XR (the `xr` flavor)

SwitchbackXR on the XREAL Aura is this same Flutter project built a second
way. It runs on the puck itself, with no phone: you frame a target, click,
the full-colour picture joins a reel in space, and a glitched 128x64 1-bit
version goes over BLE to Spyglass (an M5StickC Plus with a Unit Glass;
firmware in `projects/prototypes/spyglass_stickcplus_espidforth`).

Status, 0.2.1: worn and working on the Aura. Pinch takes a picture, the
photo shows in the viewfinder for 4 seconds, the reel holds it, and the
glitched frame is on the Glass about 1.5 s after the capture (the camera
itself takes 0.3 to 0.9 s). Not yet tried by a wearer: pinching the reel's
thumbnails and SEND TO GLASS, and the Stick's buttons.

Design: the [brief](https://claude.ai/artifact/5ZLRKgcauCUEPiLVYC4dgM) and the
[visual UX spec](https://claude.ai/artifact/BmiWePqnUZMMRJbxsiXTL3) (private pages).

## Build and run

```
tool/xr install     # build the xr flavor, install on the puck, grant permissions, launch
tool/xr logcat      # the SwitchbackXR and flutter tags
adb shell am start -n io.iotone.switchback.xr/.XrMainActivity --es cmd capture    # a capture from the bench
adb shell am start -n io.iotone.switchback.xr/.XrMainActivity --es cmd recentre   # the reel in front of you
```

The flavor exists only when Gradle gets `-Pxr` (`tool/xr` passes it), so
`flutter build apk` for the phone is unchanged. Application id
`io.iotone.switchback.xr`, `minSdk 34`, `compileSdk 36`.

## Where things are

| Path | What |
|---|---|
| `lib/main_xr.dart` | entry point and the flat basecamp panel |
| `lib/xr/spyglass_link.dart` | the BLE console to Spyglass, on `goggle/nus_transport.dart` |
| `lib/xr/glitch.dart` | capture to 1 024-byte Glass frame, seeded by the frame number |
| `lib/xr/xr_controller.dart` | the reel, the send queue, the channel to the XR layer |
| `android/app/src/xr/` | manifest overlay and the Kotlin XR layer |
| `.../xr/XrMainActivity.kt` | Flutter and SceneCore in one activity; the `switchback/xr` channel |
| `.../xr/Scene.kt` | panels, head-locking, the world-anchored reel, pinch |
| `.../xr/Views.kt` | reticle hint, send chip, simulated goggl1, reel |
| `.../xr/Lines.kt` | line art as geometry: the reticle's strokes |
| `.../xr/Camera.kt` | Camera2 still from camera 0 with an exposure warm-up |
| `.../xr/Sound.kt` | synthesised cues |

## The scene

- **Reticle**, head-locked, 32 x 18 degrees: the crop kept for the reel. Blue
  ticks mark the 16:7 strip that goes to the Glass. Pinch (either hand), or
  press button A on the Stick, to shoot. It is line geometry (`Lines.kt`),
  not a panel: a panel's quad writes depth over its whole rectangle, which
  hid the reel and the flat panel behind it and fought the other head-locked
  panels at the same depth.
- **Reel**, world-anchored 1.0 m away, 35 degrees to the right of where you
  were looking at launch, with the system grab bar so it can be moved (the
  flat panel too). Looking at either hides the reticle, so a pinch on them
  is never also a shutter press. Pinch a thumbnail or a chevron to step;
  `SEND TO GLASS` appears for a frame that is not the one on the Glass.
- **Preview**: the capture fills the reticle box in full colour for 4 s
  (`Scene.PREVIEW_MS`), then goes; a newer capture replaces it. Under the
  photo: date and time, camera and resolution, format and size, exposure as
  the camera reported it, and the crop. The same lines are saved beside the
  picture as `cap_<stamp>.txt`.
- **Send chip**, head-locked at the right edge: SENDING with a bar and
  percentage, then ON GLASS, gone after 3 s.
- **Simulated goggl1**, head-locked low left: time and shot count.

## Found on the device (2026-12-01)

- A Flutter view and a SceneCore session share one `FlutterFragmentActivity`;
  Full Space is granted about a second after `requestFullSpace()`.
- A `PanelEntity` created without a parent cannot be posed in activity space
  ("non-AndroidXrEntity parent"): set `parent = session.scene.activitySpace`.
- Head-locked panels must each sit at their own depth; coplanar ones z-fight.
- BLE central from the puck works with `flutter_blue_plus`; asking the Stick
  for a 7.5 to 15 ms connection interval and folding `img-begin` / `img-end`
  into the first and last lines took a frame from 2.1 s to about 1.5 s.
- The puck reports GPS, an accelerometer and a gyroscope; no magnetometer.

## Not built yet

- The simulated maplet and capture pins in the world (needs GPS and a heading).
- The capture flying from the viewfinder to the reel.
- A wrist-locked home for the reel and the flat panel, if the grab bar is not enough.
- Calibration of the reticle against the camera's optical axis.
