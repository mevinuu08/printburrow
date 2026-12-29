#!/usr/bin/env python3
"""Turns what a printer was sent back into pictures of the paper, and compares them with the original.

Each language is read by someone else's program where there is one: GhostPCL for PCL, Ghostscript for
PostScript, libjbig for the pictures that HP lasers get. ESC/POS, Epson and Brother have small readers here, written from the format and not from our own code.
"""
import os, re, subprocess, sys, tempfile
from PIL import Image, ImageChops, ImageFilter, ImageStat

GPCL = os.environ.get("GPCL6", "gpcl6")


def pages(data, language, dpi=100, paper="a4", native=300):
    """Pictures of the printed pages, full paper size, in RGB at [dpi]. [native] is what the printer was set to."""
    if language == "ESCPOS":
        return [escpos(data)]
    if language == "BROTHER":
        return brother(data, dpi, paper)
    if language in ("HPZJS", "HPXQX", "ESCPR"):
        from hostbased import read
        return read(data, language, dpi, paper)
    with tempfile.TemporaryDirectory() as d:
        src = os.path.join(d, "in")
        open(src, "wb").write(data)
        if language == "POSTSCRIPT":
            m = re.search(rb"%!PS.*?(?=\x1b%-12345X|\x04|$)", data, re.S)
            open(src, "wb").write(m.group(0))
            cmd = ["gs", "-q", "-dSAFER"]
        else:
            cmd = [GPCL, "-q"]
        cmd += ["-dNOPAUSE", "-dBATCH", "-sDEVICE=png16m", f"-r{native}", f"-sOutputFile={d}/p%03d.png", src]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode or "rror" in r.stdout + r.stderr:
            raise SystemExit(f"{cmd[0]} could not read the output: {r.stdout[-500:]} {r.stderr[-500:]}")
        # Drawn larger and then shrunk, so that printer dots become grey instead of random black and white.
        big = [Image.open(os.path.join(d, f)).convert("RGB") for f in sorted(os.listdir(d)) if f.endswith(".png")]
        return [i.resize((round(i.width * dpi / native), round(i.height * dpi / native)), Image.BOX) for i in big]


def escpos(data):
    """Reads ESC @, GS v 0, ESC d and GS V. Anything else is an error, because a real printer would print it as text."""
    rows, at, across = [], 0, 0
    while at < len(data):
        two = data[at:at + 2]
        if two == b"\x1b@": at += 2
        elif two == b"\x1bd": rows += [None] * (data[at + 2] * 30); at += 3
        elif two == b"\x1dV": at += 4 if data[at + 2] >= 65 else 3
        elif data[at:at + 3] == b"\x1dv0":
            across = data[at + 4] + 256 * data[at + 5]; lines = data[at + 6] + 256 * data[at + 7]; at += 8
            for _ in range(lines): rows.append(data[at:at + across]); at += across
        else: raise SystemExit(f"stray bytes at {at}: {data[at:at + 8]!r}")
    raw = b"".join(bytes(255 - b for b in (r or b"\0" * across)) for r in rows)
    return Image.frombytes("1", (across * 8, len(rows)), raw).convert("RGB")


def brother(data, dpi, paper):
    """Reads Brother blocks: each line is a list of edits to the one above."""
    out = []
    for m in re.finditer(rb"\x1b\*b1030m", data):
        at, rows, prev = m.end(), [], None
        while True:
            n = re.match(rb"(\d+)([wM])", data[at:at + 12])
            if n.group(2) == b"M": break
            size = int(n.group(1)); at += n.end(); block = data[at:at + size]; at += size
            lines, p, ref = block[1], 2, bytearray(700)
            for _ in range(lines):
                edits = block[p]; p += 1
                if edits == 255: ref = bytearray(700); rows.append(bytes(ref)); continue
                col = 0
                for _ in range(edits):
                    c = block[p]; p += 1
                    def more(v, top):
                        nonlocal p
                        if v == top:
                            while True:
                                b = block[p]; p += 1; v += b
                                if b != 255: break
                        return v
                    if c & 128:
                        off = more(c >> 5 & 3, 3); count = more(c & 31, 31) + 2
                        col += off; ref[col:col + count] = bytes([block[p]]) * count; p += 1
                    else:
                        off = more(c >> 3 & 15, 15); count = more(c & 7, 7) + 1
                        col += off; ref[col:col + count] = block[p:p + count]; p += count
                    col += count
                rows.append(bytes(ref[:700]))
            assert p == len(block), "a block has bytes left over"
        w, h = {"a4": (4960, 7016), "letter": (5100, 6600)}[paper]
        img = Image.frombytes("1", (5600, len(rows)), b"".join(bytes(255 - b for b in r) for r in rows)).convert("L")
        full = Image.new("L", (w, h), 255); full.paste(img.crop((0, 0, w - 67, len(rows))), (67, 133))
        out.append(full.resize((w * dpi // 600, h * dpi // 600), Image.BOX).convert("RGB"))
    return out


def original(pdf, dpi=100, mono=True):
    """The page as drawn by Ghostscript and by Poppler. They differ a little in how thick text is and how colours
    become grey, and a client may use either, so a print has to match one of the two."""
    out = []
    with tempfile.TemporaryDirectory() as d:
        subprocess.run(["pdftoppm", "-r", str(dpi * 3), "-aa", "no", "-aaVector", "no", "-png", pdf, d + "/p"], check=True)
        subprocess.run(["pdftoppm", "-r", str(dpi * 3), "-png", pdf, d + "/s"], check=True)  # smooth edges, like finer dots
        subprocess.run(["gs", "-q", "-dSAFER", "-dNOPAUSE", "-dBATCH", "-sDEVICE=" + ("pnggray" if mono else "png16m"), f"-r{dpi * 3}", f"-sOutputFile={d}/g%03d.png", pdf], check=True)
        for kind in "psg":
            imgs = [Image.open(os.path.join(d, f)) for f in sorted(os.listdir(d)) if f[0] == kind]
            if mono: imgs = [i.convert("L") for i in imgs]
            out.append([i.convert("RGB").resize((round(i.width / 3), round(i.height / 3)), Image.BOX) for i in imgs])
    return list(zip(*out))


def closest(wanted, got):
    return min(difference(w, got) for w in wanted)


def difference(a, b, blur=3.0, edge=0.045):
    """Mean difference, 0 to 255, after a blur that melts the printer's dots back into grey. The unprintable edge is left out."""
    if abs(a.width - b.width) > 3 or abs(a.height - b.height) > 3:
        raise SystemExit(f"the pages have different sizes: {a.size} and {b.size}")
    b = b.resize(a.size) if a.size != b.size else b
    e = int(a.width * edge)
    box = (e, e, a.width - e, a.height - e)
    a, b = a.crop(box).filter(ImageFilter.GaussianBlur(blur)), b.crop(box).filter(ImageFilter.GaussianBlur(blur))
    d = ImageChops.difference(a, b)
    return max(ImageStat.Stat(d).mean), max(x[1] for x in d.getextrema())


if __name__ == "__main__":
    data, language, pdf, paper = open(sys.argv[1], "rb").read(), sys.argv[2], sys.argv[3], (sys.argv[4] if len(sys.argv) > 4 else "a4")
    mono = "--colour" not in sys.argv
    got, want = pages(data, language, 100, paper), original(pdf, 100, mono)
    if len(got) != len(want): raise SystemExit(f"FAIL {len(got)} pages printed, {len(want)} expected")
    for i, (g, w) in enumerate(zip(got, want)):
        mean, worst = closest(w, g)
        if os.environ.get("KEEP"): g.save(f"{os.environ['KEEP']}-{i + 1}.png")
        print(f"page {i + 1}: mean difference {mean:.2f}, worst {worst}")
        if mean > 3.0 or worst > 60: raise SystemExit("FAIL the printed page does not match the original")
    print("OK")
