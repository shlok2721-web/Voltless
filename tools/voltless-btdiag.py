#!/usr/bin/env python3
"""Voltless Bluetooth diagnostic.  Usage:  ./voltless-btdiag.py AA:BB:CC:DD:EE:FF [--probe] [--channel N]

Shows, step by step, what the phone exposes over classic Bluetooth so we can see
exactly where the link breaks. Needs only the Python standard library + BlueZ.
Paste the whole output back.

  1. bluetoothctl info        - paired/bonded/connected state, UUIDs BlueZ knows
  2. SDP query (L2CAP PSM 1)  - which RFCOMM channel the Voltless service is on
  3. RFCOMM connect + Hello   - connects to that channel, sends a Hello, prints raw reply
  --probe     also tries channels 1..30 and prints whatever each sends (what is on each channel)
  --channel N skip SDP and use channel N
"""
import json, socket, subprocess, sys, time

UUID = "7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a01"
HELLO = json.dumps({"Hello": {"session_id": "handshake", "device_id": "00000000-0000-4000-8000-000000000001",
                             "device_name": "btdiag", "transports": ["bluetooth"]}}) + "\n"


def sh(cmd):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=30).stdout
    except Exception as e:
        return f"(could not run {cmd[0]}: {e})"


def sdp_channels(mac):
    s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_SEQPACKET, socket.BTPROTO_L2CAP)
    s.settimeout(8)
    s.connect((mac, 1))
    u = bytes.fromhex(UUID.replace("-", ""))
    data, cont = b"", b""
    for tid in range(1, 9):
        params = b"\x35\x11\x1c" + u + b"\x02\x00" + b"\x35\x03\x09\x00\x04" + bytes([len(cont)]) + cont
        s.send(b"\x06" + tid.to_bytes(2, "big") + len(params).to_bytes(2, "big") + params)
        buf = s.recv(4096)
        print(f"   SDP reply: {len(buf)} bytes, pdu=0x{buf[0]:02x}")
        if buf[0] != 0x07:
            print("   raw:", buf.hex()); break
        n = int.from_bytes(buf[5:7], "big"); end = 7 + n
        data += buf[7:end]
        cl = buf[end] if end < len(buf) else 0
        if cl == 0: break
        cont = buf[end + 1:end + 1 + cl]
    s.close()
    print("   record bytes:", data.hex() or "(none)")
    return sorted({data[i + 4] for i in range(len(data) - 4) if data[i:i + 4] == b"\x19\x00\x03\x08"})


def try_channel(mac, ch, send_hello=True, quiet=False):
    s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
    s.settimeout(4)
    try:
        s.connect((mac, ch))
    except Exception as e:
        if not quiet: print(f"   ch {ch:2}: {e}")
        s.close(); return False
    print(f"   ch {ch:2}: CONNECTED")
    s.settimeout(1.0)
    try:
        d = s.recv(512); print(f"          unsolicited bytes: {d!r}")
    except socket.timeout:
        print("          (nothing sent by the phone first - normal)")
    except Exception as e:
        print(f"          read error: {e}")
    if send_hello:
        try:
            s.sendall(HELLO.encode()); s.settimeout(3)
            t0 = time.time(); buf = b""
            while time.time() - t0 < 3:
                try:
                    d = s.recv(1024)
                except socket.timeout:
                    break
                if not d: print("          peer closed the connection"); break
                buf += d
                if b"\n" in buf: break
            print(f"          reply to Hello: {buf!r}")
        except Exception as e:
            print(f"          after sending Hello: {e}")
    s.close(); return True


def main():
    if len(sys.argv) < 2:
        print(__doc__); sys.exit(1)
    mac = sys.argv[1].upper()
    print("== 1. bluetoothctl info ==")
    print(sh(["bluetoothctl", "info", mac]) or "(no output)")
    print("== 2. SDP ==")
    chans = []
    if "--channel" in sys.argv:
        chans = [int(sys.argv[sys.argv.index("--channel") + 1])]
    else:
        try:
            chans = sdp_channels(mac)
        except Exception as e:
            print("   SDP failed:", e)
    print("   Voltless RFCOMM channel(s):", chans or "NONE  -> the phone app is not listening / not advertising")
    print("== 3. RFCOMM + Hello ==")
    for ch in chans:
        try_channel(mac, ch)
    if "--probe" in sys.argv:
        print("== 4. probe channels 1..30 (no Hello sent) ==")
        for ch in range(1, 31):
            try_channel(mac, ch, send_hello=False, quiet=True)


main()
