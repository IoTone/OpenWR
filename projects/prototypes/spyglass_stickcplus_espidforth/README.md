# spyglass_stickcplus_espidforth

Spyglass: an M5StickC Plus (orange, ESP32-PICO-D4) with an
[M5Stack Unit Glass](https://docs.m5stack.com/en/unit/Unit_Glass) on its Grove
port, running ESPIDFORTH. SwitchbackXR on Android XR sends it 128x64 1-bit
frames over BLE (Nordic UART); the Stick shows progress and status on its own
screen and draws each frame on the transparent Glass.

The app is the `xr` flavor of Switchback:
[`projects/apps/switchback/docs/SWITCHBACKXR-ANDROIDXR.md`](../../apps/switchback/docs/SWITCHBACKXR-ANDROIDXR.md).

Status, v0.1.0: on the bench with SwitchbackXR on the XREAL Aura. A capture
on the glasses is on the Glass about 1.5 s after the picture is taken (ten
BLE round trips, then about 0.5 s for the Glass); over USB a push takes
about 1.1 s. Button A as the shutter and button B stepping the Glass have
not been exercised yet.

## Build and flash

```
pio run                         # env stickc_plus
pio run -t upload               # the StickC shows up as /dev/cu.usbserial-*
```

## Words (USB or BLE, the same `ok>` console)

```
12 cap!                 \ a capture was taken: the Stick shows CAPTURE #12
12 img-begin            \ start frame 12
s" <220 hex chars>" img-hex!    \ ten lines of 110 bytes
img-end                 \ -> img: shown 12 342 ms | img: short K | img: no glass 12
                        \ the app folds these: `12 img-begin s" .." img-hex!` first, `s" .." img-hex! img-end` last
6 12 ble-conn!          \ ask the central for a 7.5 to 15 ms connection interval
9 img-show              \ a held frame back on the Glass -> img: shown 9 .. | img: none 9
img.                    \ -> img: 8 9 10 12      held frames, oldest first
img-clear
stat.                   \ -> stat: bat 97 glass 1 fw 3 held 2 shown 12 v0.1.0
glass-test              \ a border and two diagonals
```

A frame is 1 024 bytes: row-major, 16 bytes a row, most significant bit first,
1 = lit. `img-end` prints its result and leaves nothing on the stack.

Unprompted lines: `evt: shutter` when button A (front) is pressed, and
`evt: glass N` when button B (side) steps the Glass back to held frame N.

The last 16 frames are kept in flash (the `frames` partition, one per 4 KB
sector); the newest comes back on the Glass at power-up.

## Tools

```
tools/glitch_frames.py OUTDIR            # stand-in scenes + the glitch pipeline; writes frame12.hex (needs pillow, numpy)
tools/spy_push.py PORT push FRAME.hex 12 # push a frame over USB, with timing
tools/spy_push.py PORT word "stat." "img."
tools/spy_ble.py FRAME.hex 14            # the same push over BLE (needs bleak)
```

Opening the USB port resets the Stick, so `spy_push.py` waits for the boot
and then works in one session.

## Layout

| Path | What |
|---|---|
| `src/main.c` | consoles, the words, buttons, buzzer, the screen state machine |
| `src/glass.c` | the Unit Glass over I2C (0x3D, SDA G32, SCL G33, 100 kHz) |
| `src/frames.c` | held frames in flash |
| `src/display.c` | the Stick's portrait status screen (AXP192 power, ST7789, 5x7 font) |
| `src/ble_console.c` | the BLE console, from the maplet and AlphaFriend |
| `components/forth/` | ESPIDFORTH, vendored |

## Glass notes

- The Glass's STM32 takes the picture one byte per I2C write, in page layout
  (vertical 8-pixel strips, least significant bit on top). Writing index 0
  zeroes its buffer, so only non-zero bytes are sent.
- Its firmware reports version 3.
- Reading the Glass's own two buttons (`glass-keys`) does not work yet; the
  Stick's button B does the stepping.

## Next

- Buttons A and B, the buzzer, and the link-lost and stalled-send screens, by hand.
- `tools/spy_ble.py` from a Mac that has no stale bond for this Stick.
- Check on the bench that the caption rows (57 to 63) fall inside the Glass's visible area.
- Battery life on the Stick's 120 mAh cell.
