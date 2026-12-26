import socket, time, sys

IP = sys.argv[1] if len(sys.argv) > 1 else sys.exit("uso: python tlib.py <ip-camera>")
PORT = 5552

def field(name, value):
    n = name.encode(); v = str(value).encode()
    return b"%02X%06X" % (len(n), len(v)) + n + v

def pack(cmd, fields, ver="0100"):
    # nessuna lunghezza dopo il corpo: sfaserebbe il comando successivo (RST)
    body = b"".join(field(n, v) for n, v in fields)
    return (ver + cmd + "%06X" % len(body)).encode() + body

def unpack(data):
    s = data.decode("latin1")
    ver = s[0:4]; cmd = s[4:8]; ln = int(s[8:14], 16)
    body = s[14:14+ln]
    fields = []; i = 0
    while i < len(body):
        nl = int(body[i:i+2], 16); vl = int(body[i+2:i+8], 16); i += 8
        name = body[i:i+nl]; i += nl
        val = body[i:i+vl]; i += vl
        fields.append((name, val))
    return ver, cmd, ln, fields, s[14+ln:]

def recv_all(sock, first_timeout=3.0, more=0.8):
    sock.settimeout(first_timeout)
    buf = b""
    try:
        while True:
            c = sock.recv(65536)
            if not c: break
            buf += c
            sock.settimeout(more)
    except socket.timeout:
        pass
    return buf

def query(packet, label, port=PORT):
    print(f"\n=== {label}: sending {packet[:80]!r} ({len(packet)} bytes) to {IP}:{port}")
    try:
        s = socket.create_connection((IP, port), timeout=4)
    except Exception as e:
        print("  connect failed:", e); return None
    s.sendall(packet)
    data = recv_all(s, 3.0, 0.8)
    s.close()
    print("  raw reply:", data[:1200])
    # try decode; replies may be concatenated frames
    out = []
    rest = data
    while len(rest) >= 14:
        try:
            ver, cmd, ln, fields, tail = unpack(rest)
        except Exception as e:
            break
        out.append((ver, cmd, ln, fields[:12], tail[:6]))
        frame_len = 14 + ln
        if frame_len <= 0: break
        rest = rest[frame_len:]
    for o in out: print("  decoded:", o)
    return data

if __name__ == "__main__":
    # 1) query rtsp switch status (command 0010, Command_Param 4008 = cmdGetRtspAudioSwitch, Wait 1)
    for ver in ["0000", "0001"]:
        p = pack("0010", [("Command_Param", "4008"), ("Wait", "1")], ver)
        r = query(p, f"QueryRtspSwitchStatus ver={ver}")
        if r: break
