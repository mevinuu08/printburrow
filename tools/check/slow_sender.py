"""Sends a page-by-page document slowly, like a phone that is still drawing the next page. Runs on the client computer.

  python3 - HOST:PORT PAUSE [--break]    waits PAUSE seconds in the middle of page 2; --break then hangs up instead of going on
"""
import socket, struct, sys, time
where, pause = sys.argv[1], float(sys.argv[2])
W, H, DPI = 1240, 1754, 150


def attribute(tag, name, value): return bytes([tag]) + struct.pack(">H", len(name)) + name + struct.pack(">H", len(value)) + value


def page(number):
    """Grey, white, with [number] black bars."""
    head = bytearray(1796); head[:9] = b"PwgRaster"
    for at, v in ((276, DPI), (280, DPI), (372, W), (376, H), (384, 8), (388, 8), (392, W), (400, 18), (420, 1)): struct.pack_into(">I", head, at, v)
    def row(value): return b"".join(bytes([min(128, W - x) - 1, value]) for x in range(0, W, 128))
    rows = [0 if any(200 + 200 * n <= y < 300 + 200 * n for n in range(number)) else 255 for y in range(H)]
    return bytes(head) + b"".join(b"\0" + row(v) for v in rows)


request = b"\x02\x00\x00\x02\x00\x00\x00\x01\x01" + attribute(0x47, b"attributes-charset", b"utf-8") + attribute(0x48, b"attributes-natural-language", b"en") + \
    attribute(0x45, b"printer-uri", b"ipp://localhost/ipp/print") + attribute(0x42, b"job-name", b"slow") + b"\x03"
pages = [page(n) for n in (1, 2, 3)]
body = request + b"RaS2" + b"".join(pages)
first = len(request) + 4 + len(pages[0]) + len(pages[1]) // 2
host, port = where.rsplit(":", 1)
s = socket.create_connection((host, int(port)), 10); s.settimeout(30)
s.sendall(f"POST /ipp/print HTTP/1.1\r\nHost: {where}\r\nContent-Type: application/ipp\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode() + body[:first])
time.sleep(pause)
if "--break" in sys.argv: s.close(); print("hung up"); sys.exit()
s.sendall(body[first:])
print(s.recv(4096).split(b"\r\n")[0].decode())
