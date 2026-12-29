#!/usr/bin/env python3
"""A pretend USB printer that Linux (and an Android container on it) takes for a real one on a real cable.

It uses the kernel's own USB/IP virtual port, so it needs root and "modprobe vhci-hcd", but no network.
What the printer is sent is written to OUT/usb-N.bin, one file for every time it is plugged in.

  sudo python3 fake_usb_printer.py OUT ["MFG:..;MDL:..;CMD:..;"]

Commands on standard input: paper off | paper on | unplug | plug | slow BYTES_PER_SECOND | stall | status | quit
"""
import os, select, socket, struct, sys, threading, time

VHCI = "/sys/devices/platform/vhci_hcd.0"
OUT = sys.argv[1]
ID = sys.argv[2] if len(sys.argv) > 2 else "MFG:Simulated;MDL:LaserPrinter 4;CMD:PJL,PCL,PCLXL,POSTSCRIPT;CLS:PRINTER;"
FIELD = dict(p.split(":", 1) for p in ID.split(";") if ":" in p)

def text(s):
    b = s.encode("utf-16-le")
    return bytes([len(b) + 2, 3]) + b
DEVICE = struct.pack("<BBHBBBBHHHBBBB", 18, 1, 0x200, 0, 0, 0, 64, 0x1209, 0x0001, 0x100, 1, 2, 3, 1)
FACE = bytes([9, 4, 0, 0, 2, 7, 1, 2, 0]) + struct.pack("<BBBBHB", 7, 5, 0x01, 2, 512, 0) + struct.pack("<BBBBHB", 7, 5, 0x82, 2, 512, 0)
CONFIG = struct.pack("<BBHBBBBB", 9, 2, 9 + len(FACE), 1, 1, 0, 0xC0, 0) + FACE
STRINGS = {0: bytes([4, 3, 9, 4]), 1: text(FIELD.get("MFG", "Maker")), 2: text(FIELD.get("MDL", "Printer")), 3: text("FAKE0001")}

class Printer:
    def __init__(self, n):
        self.paper, self.speed, self.stall, self.got, self.resets = True, 0, 0, 0, 0
        self.lock, self.waiting, self.live = threading.Lock(), [], True
        self.file = open(f"{OUT}/usb-{n}.bin", "wb")
        ours, theirs = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock, self.port = ours, None
        for line in open(VHCI + "/status").read().splitlines()[1:]:
            hub, port, state = line.split()[:3]
            if hub == "hs" and state == "004": self.port = int(port); break
        with open(VHCI + "/attach", "w") as f: f.write(f"{self.port} {theirs.fileno()} {0x10000 + n} 3")
        theirs.close()
        threading.Thread(target=self.serve, daemon=True).start()
        threading.Thread(target=self.eat, daemon=True).start()

    def need(self, n):
        b = b""
        while len(b) < n:
            p = self.sock.recv(n - len(b))
            if not p: raise EOFError
            b += p
        return b

    def answer(self, seq, data=b"", status=0, length=None):
        with self.lock:
            if self.live: self.sock.sendall(struct.pack(">IIIIIiiiii8x", 3, seq, 0, 0, 0, status, len(data) if length is None else length, 0, 0, 0) + data)

    def control(self, setup, length):
        kind, req, value, index, want = struct.unpack("<BBHHH", setup)
        if kind == 0x80 and req == 6:
            d = {1: DEVICE, 2: CONFIG, 3: STRINGS.get(value & 255)}.get(value >> 8)
            return d[:want] if d else None
        if kind == 0x80 and req == 0: return b"\1\0"
        if kind == 0x80 and req == 8: return b"\1"
        if kind == 0x81 and req == 10: return b"\0"
        if kind in (0, 1, 2) : return b""
        if kind == 0xA1 and req == 0: b = ID.encode(); return (struct.pack(">H", len(b) + 2) + b)[:want]
        if kind == 0xA1 and req == 1: return bytes([0x18 if self.paper else 0x30])
        if kind in (0x21, 0x23) and req == 2: self.resets += 1; print("RESET", flush=True); return b""
        return None

    def serve(self):
        try:
            while True:
                cmd, seq, dev, way, ep, a, b, c, d, e = struct.unpack(">IIIIIIiIII", self.need(40))
                setup = self.need(8)
                if cmd == 1:
                    data = self.need(b) if way == 0 and b else b""
                    if ep == 0:
                        r = self.control(setup, b)
                        if r is None: self.answer(seq, status=-32)
                        elif way == 1: self.answer(seq, r)
                        else: self.answer(seq, length=len(data))
                    elif way == 0: self.waiting.append((seq, data))
                elif cmd == 2:
                    with self.lock:
                        before = len(self.waiting); self.waiting[:] = [w for w in self.waiting if w[0] != a]
                        self.sock.sendall(struct.pack(">IIIIIi24x", 4, seq, 0, 0, 0, -104 if len(self.waiting) < before else 0))
        except (EOFError, OSError): self.live = False

    def eat(self):
        """The printer's own pace: takes nothing at all while it has no paper, as real ones do when their memory is full."""
        while self.live:
            if not self.waiting or not self.paper: time.sleep(0.002); continue
            with self.lock:
                if not self.waiting: continue
                seq, data = self.waiting.pop(0)
            if self.stall: self.stall -= 1; self.answer(seq, status=-32, length=0); continue
            self.file.write(data); self.file.flush(); self.got += len(data)
            if self.speed: time.sleep(len(data) / self.speed)
            self.answer(seq, length=len(data))

    def unplug(self):
        self.live = False
        with open(VHCI + "/detach", "w") as f: f.write(str(self.port))
        self.sock.close(); self.file.close()

def node_open_to_all():
    """Android's own service is a different user from root here; a real phone sets this up by itself."""
    for _ in range(100):
        for d in os.listdir("/sys/bus/usb/devices"):
            p = f"/sys/bus/usb/devices/{d}/"
            if os.path.exists(p + "idVendor") and open(p + "idVendor").read().strip() == "1209":
                n = "/dev/bus/usb/%03d/%03d" % (int(open(p + "busnum").read()), int(open(p + "devnum").read()))
                if os.path.exists(n): os.chmod(n, 0o666); return n
        time.sleep(0.05)

os.makedirs(OUT, exist_ok=True)
n = 1
p = Printer(n); print("PLUGGED", node_open_to_all(), flush=True)
for line in sys.stdin:
    w = line.split()
    if not w: continue
    if w[0] == "paper": p.paper = w[1] == "on"
    elif w[0] == "slow": p.speed = int(w[1])
    elif w[0] == "stall": p.stall = 3
    elif w[0] == "unplug": p.unplug()
    elif w[0] == "plug": n += 1; p = Printer(n); print("PLUGGED", node_open_to_all(), flush=True); continue
    elif w[0] == "status": print("STATUS", p.got, "resets", p.resets, "waiting", len(p.waiting), flush=True); continue
    elif w[0] == "quit": break
    print("OK", line.strip(), flush=True)
if p.live: p.unplug()
