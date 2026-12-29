"""Reads what small HP lasers (ZjStream, XQX) and Epson inkjets (ESC/P-R) are sent, back into pictures of the paper.

The pictures inside HP's formats are unpacked by the system's own libjbig (package libjbig0), not by our code.
"""
import ctypes, ctypes.util, struct
from PIL import Image

SHEET = {"a4": (4960, 7016), "letter": (5100, 6600)}
PAPER = {9: "a4", 1: "letter"}


def unpack(header, data):
    lib = ctypes.CDLL(ctypes.util.find_library("jbig") or "libjbig.so.0")
    lib.jbg_dec_getimage.restype = ctypes.POINTER(ctypes.c_ubyte)
    lib.jbg_dec_getwidth.restype = lib.jbg_dec_getheight.restype = ctypes.c_ulong
    state = ctypes.create_string_buffer(65536)  # Far more than its real size, which is private to the library.
    lib.jbg_dec_init(state)
    whole = header + data; used = ctypes.c_size_t()
    r = lib.jbg_dec_in(state, whole, ctypes.c_size_t(len(whole)), ctypes.byref(used))
    assert r == 0, f"the picture is not complete (libjbig says {r})"
    assert not any(whole[used.value:]), "something other than zeros after the picture"
    w, h = lib.jbg_dec_getwidth(state), lib.jbg_dec_getheight(state)
    bits = ctypes.string_at(lib.jbg_dec_getimage(state, 0), w // 8 * h)
    lib.jbg_dec_free(state)
    return Image.frombytes("1", (w, h), bytes(b ^ 255 for b in bits)).convert("L")


def sheet(header, data, info, dpi, paper):
    width, height, code = info
    assert PAPER[code] == paper, f"told the printer the wrong paper: {code}"
    w, h = SHEET[paper]
    img = unpack(header, data)
    assert img.height == height and img.width >= width and img.width % 128 == 0
    full = Image.new("L", (w, h), 255)
    full.paste(img.crop((0, 0, width, height)), ((w - width) // 2, (h - height) // 2))
    return full.resize((w * dpi // 600, h * dpi // 600), Image.BOX).convert("RGB")


def zjs(d, dpi, paper):
    at = d.index(b"JZJZ") + 4; out = []; kinds = []
    while True:
        size, kind, items, extra, mark = struct.unpack(">IIIHH", d[at:at + 16]); assert mark == 0x5A5A
        body = d[at + 16:at + size]; at += size; kinds.append(kind)
        if kind == 2:
            v = {}
            for i in range(items): n, item, t, _, value = struct.unpack(">IHBBI", body[i * 12:i * 12 + 12]); v[item] = value
            info = (v[12], v[13], v[3]); header = data = b""
        elif kind == 4: header = body
        elif kind == 5: data += body
        elif kind == 3: out.append(sheet(header, data, info, dpi, paper))
        elif kind == 1: break
    assert kinds[0] == 0 and d[at:] == b"\x1b%-12345X@PJL EOJ\n\x1b%-12345X"
    return out


def xqx(d, dpi, paper):
    at = d.index(b",XQX") + 4; out = []
    while True:
        kind, items = struct.unpack(">II", d[at:at + 8]); at += 8
        if kind == 7: data += d[at:at + items]; at += items; continue
        v = {}
        for _ in range(items):
            item, n = struct.unpack(">II", d[at:at + 8]); v[item] = d[at + 8:at + 8 + n]; at += 8 + n
        num = lambda k: struct.unpack(">I", v[k])[0]
        if kind == 3: info = (num(0x2000000F), num(0x20000010), num(0x20000001)); header = data = b""
        elif kind == 5: header = v.get(0x40000002, header)
        elif kind == 4: out.append(sheet(header, data, info, dpi, paper))
        elif kind == 2: break
    assert d[at:] == b"\x1b%-12345X@PJL EOJ\n\x1b%-12345X"
    return out


def escpr(d, dpi, paper):
    at = d.index(b"\x1b(R\x06\0\0ESCPR") + 11; out = []; more = []
    while True:
        assert d[at] == 0x1B
        if d[at + 1:at + 2] == b"@": break
        size = struct.unpack("<I", d[at + 2:at + 6])[0]; name = d[at + 6:at + 10]; body = d[at + 10:at + 10 + size]; at += 10 + size
        if name == b"setj":
            w, h, top, left, iw, ih = struct.unpack(">IIHHII", body[:20])
            assert (w, h) == {"a4": (2976, 4209), "letter": (3060, 3960)}[paper]
        elif name == b"sttp": page = bytearray(b"\xff" * (iw * 3 * ih))
        elif name == b"setn": more.append(body[0])
        elif name == b"dsnd":
            x, y, packed, n = struct.unpack(">HHBH", body[:7]); b = body[7:]; assert len(b) == n
            if packed:
                line = bytearray(); i = 0
                while i < n:
                    c = b[i]
                    if c < 128: line += b[i + 1:i + 1 + 3 * (c + 1)]; i += 1 + 3 * (c + 1)
                    else: line += b[i + 1:i + 4] * (257 - c); i += 4
            else: line = b
            assert x == 0 and len(line) == iw * 3
            page[y * iw * 3:(y + 1) * iw * 3] = line
        elif name == b"endp":
            full = Image.new("RGB", (w, h), "white"); full.paste(Image.frombytes("RGB", (iw, ih), bytes(page)), (left, top))
            out.append(full.resize((round(w * dpi / 360), round(h * dpi / 360)), Image.BOX))
        elif name == b"endj": pass
    assert more == [min(2, len(out) - 1 - i) for i in range(len(out))], f"told the printer the wrong number of pages: {more}"
    return out


def read(data, language, dpi, paper):
    return {"HPZJS": zjs, "HPXQX": xqx, "ESCPR": escpr}[language](data, dpi, paper)
