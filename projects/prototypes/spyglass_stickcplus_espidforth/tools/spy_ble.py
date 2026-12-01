#!/usr/bin/env python3
"""Push a frame to Spyglass over BLE (Nordic UART), as the app will.

  spy_ble.py FRAME.hex 14

Finds the device advertising as Spyglass, sends cap!, img-begin, ten
img-hex! lines and img-end, each after the previous prompt comes back, and
prints the timing. Needs bleak (pip install bleak).
"""
import asyncio
import sys
import time

from bleak import BleakClient, BleakScanner

RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
CHUNK = 110


async def main():
    data = bytes.fromhex(open(sys.argv[1]).read().strip())
    n = int(sys.argv[2])
    dev = await BleakScanner.find_device_by_name("Spyglass", timeout=10.0)
    if not dev:
        sys.exit("Spyglass not found")
    buf = bytearray()
    got = asyncio.Event()

    def on_tx(_, chunk):
        buf.extend(chunk)
        if b"ok> " in buf:
            got.set()

    async with BleakClient(dev) as c:
        await c.start_notify(TX, on_tx)
        mtu = c.mtu_size

        async def send(line, timeout=10.0):
            buf.clear()
            got.clear()
            raw = line.encode("ascii") + b"\r"
            for i in range(0, len(raw), mtu - 3):
                await c.write_gatt_char(RX, raw[i:i + mtu - 3], response=False)
            await asyncio.wait_for(got.wait(), timeout)
            return buf.decode("ascii", "replace")

        t0 = time.time()
        await send(f"{n} cap!")
        await send(f"{n} img-begin")
        for i in range(0, len(data), CHUNK):
            await send(f's" {data[i:i + CHUNK].hex()}" img-hex!')
        t1 = time.time()
        reply = await send("img-end")
        t2 = time.time()
        line = next((ln.strip() for ln in reply.splitlines() if ln.startswith("img:")), reply.strip())
        print(f"{line}   (mtu {mtu}, transfer {t1 - t0:.2f} s, draw {t2 - t1:.2f} s, total {t2 - t0:.2f} s)")
        print((await send("stat.")).replace("ok> ", "").strip().splitlines()[-1])


asyncio.run(main())
