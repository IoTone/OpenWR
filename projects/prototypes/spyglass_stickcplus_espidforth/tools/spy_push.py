#!/usr/bin/env python3
"""Drive Spyglass over its USB console: send words, or push a frame.

  spy_push.py PORT word "stat." "img."       send lines, print each reply
  spy_push.py PORT push FRAME.hex 12         push a 1 024-byte frame as #12
  spy_push.py PORT boot                      print the boot banner

A frame file is 2 048 hex characters: 128x64, row-major, 16 bytes a row,
most significant bit first, 1 = lit (tools/glitch_frames.py writes one).
The transfer is the one the app makes over BLE: img-begin, ten img-hex!
lines of 110 bytes, img-end. Needs pyserial (PlatformIO's Python has it).

Opening the port resets the Stick (its auto-reset circuit follows DTR/RTS),
so every run first waits for the boot to finish, then works in one session.
"""
import sys
import time

import serial

CHUNK = 110  # bytes a line: 220 hex characters plus the word fit the 256-byte input line


def read_until_ok(ser, timeout):
    """Collect output until the ok> prompt comes back or the time runs out."""
    end = time.time() + timeout
    buf = b""
    while time.time() < end:
        buf += ser.read(256)
        if buf.endswith(b"ok> "):
            break
    return buf.decode("ascii", "replace")


def send(ser, line, timeout=4.0):
    ser.reset_input_buffer()
    ser.write(line.encode("ascii") + b"\r")
    return read_until_ok(ser, timeout)


def reply_lines(text, line):
    """The reply without the echoed line, the prompt and ESP-IDF log lines."""
    out = []
    for ln in text.replace("\r", "").split("\n"):
        ln = ln.replace("ok> ", "").strip()
        if ln and ln != line and "\x1b[" not in ln:
            out.append(ln)
    return out


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    port, cmd = sys.argv[1], sys.argv[2]
    ser = serial.Serial(port, 115200, timeout=0.05)
    end = time.time() + 4.0            # the open reset the Stick: let it boot and start BLE
    boot = b""
    while time.time() < end:
        boot += ser.read(1024)
    if cmd == "boot":
        text = boot.decode("ascii", "replace")
        print(text[text.find("====="):] if "=====" in text else text)
    elif cmd == "word":
        for line in sys.argv[3:]:
            print(f"{line}  ->  " + " | ".join(reply_lines(send(ser, line, 10.0), line)))
    elif cmd == "push":
        data = bytes.fromhex(open(sys.argv[3]).read().strip())
        n = int(sys.argv[4])
        if len(data) != 1024:
            sys.exit(f"frame is {len(data)} bytes, want 1024")
        t0 = time.time()
        send(ser, f"{n} cap!")
        send(ser, f"{n} img-begin")
        for i in range(0, len(data), CHUNK):
            send(ser, f's" {data[i:i + CHUNK].hex()}" img-hex!')
        t1 = time.time()
        reply = reply_lines(send(ser, "img-end", 10.0), "img-end")
        t2 = time.time()
        print(" | ".join(reply) + f"   (transfer {t1 - t0:.2f} s, draw {t2 - t1:.2f} s, total {t2 - t0:.2f} s)")
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
