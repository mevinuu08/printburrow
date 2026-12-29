#!/usr/bin/env python3
"""End to end: a real CUPS computer (in a container) finds the server, prints, and the paper is compared with the original.

Needs docker, ghostscript, pdftoppm, and GPCL6 pointing at a gpcl6 program. Builds nothing itself:
  ./gradlew :sim:installDist && docker build -t pps-client tools/client && docker build -t pps-server -f tools/client/Dockerfile.server tools/client
"""
import os, queue, re, subprocess, sys, threading, time
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "check"))
import paper

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "out", "e2e")
CLIENT = "pps-e2e"
SERVER = "pps-e2e-server"
HOST = None  # the server container's address
DOCS = "/documents"
results = []


def sh(cmd, timeout=60):
    r = subprocess.run(["docker", "exec", CLIENT, "sh", "-c", cmd], capture_output=True, text=True, timeout=timeout)
    return r.returncode, r.stdout + r.stderr


def report(name, ok, text=""):
    results.append(ok)
    print(("ok    " if ok else "FAIL  ") + name + (": " + text if text else ""), flush=True)


class Server:
    def __init__(self, name, port, *args):
        self.name, self.port, self.dir = name, port, os.path.join(OUT, name)
        os.makedirs(self.dir, exist_ok=True)
        self.p = subprocess.Popen(["docker", "exec", "-i", "--user", f"{os.getuid()}:{os.getgid()}", SERVER, "java", "-Xmx512m", "-cp", "/sim/lib/*", "phoneprint.sim.MainKt",
                                   "--out", "/out/" + name, "--name", name, "--port", str(port), "--nic", "eth0",
                                   "--host", "pps-" + name.lower(), "--uuid", f"0f6a2c1e-7a54-4b7e-9d3c-{port:012d}", *args],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
        self.lines = queue.Queue()
        threading.Thread(target=lambda: [self.lines.put(l.strip()) for l in self.p.stdout], daemon=True).start()
        self.expect("READY")
        self.uri = f"ipp://{HOST}:{port}/ipp/print"

    def expect(self, text, timeout=20):
        end = time.time() + timeout
        while time.time() < end:
            try: l = self.lines.get(timeout=0.5)
            except queue.Empty: continue
            if os.environ.get("VERBOSE"): print("   ", self.name, l)
            if text in l: return l
        raise SystemExit(f"{self.name}: no '{text}' in time")

    def say(self, t): self.p.stdin.write(t + "\n"); self.p.stdin.flush()

    def wait_done(self, count, timeout=50):
        end = time.time() + timeout
        while time.time() < end:
            self.say("jobs")
            time.sleep(0.4)
            seen = {}
            while not self.lines.empty():
                m = re.match(r"JOB (\d+) (\w+) pages=(\d+) (.*)", self.lines.get())
                if m: seen[int(m[1])] = (m[2], int(m[3]), m[4])
            if len(seen) >= count and all(s[0] in ("DONE", "FAILED", "CANCELLED") for s in seen.values()): return seen
        raise SystemExit(f"{self.name}: jobs did not finish")

    def take(self):
        with open(self.dir + "/printer.bin", "rb") as f: data = f.read()
        return data

    def stop(self):
        try: self.say("quit"); self.p.wait(5)
        except Exception: self.p.kill()


# name, language, extra settings, what CUPS is made to send, document, paper, colour
PRINTS = [
    ("PclPwg", "PCL5", [], "image/pwg-raster", "document-a4", "a4", False),
    ("PclUrf", "PCL5", ["--paper", "Letter", "--fine"], "image/urf", "document-letter", "letter", False),
    ("XlUrf", "PCLXL", ["--colour"], "image/urf", "document-a4", "a4", True),
    ("XlPwg", "PCLXL", ["--colour", "--paper", "Letter", "--duplex"], "image/pwg-raster", "document-letter", "letter", True),
    ("PsPdf", "POSTSCRIPT", ["--colour"], "application/pdf", "document-a4", "a4", True),
    ("PsPwg", "POSTSCRIPT", [], "image/pwg-raster", "document-letter", "letter", False),
    ("BrotherUrf", "BROTHER", [], "image/urf", "document-a4", "a4", False),
    ("HpZjsUrf", "HPZJS", [], "image/urf", "document-a4", "a4", False),
    ("HpXqxPwg", "HPXQX", ["--paper", "Letter"], "image/pwg-raster", "document-letter", "letter", False),
    ("EpsonPwg", "ESCPR", ["--colour"], "image/pwg-raster", "document-a4", "a4", True),
    ("EpsonUrf", "ESCPR", ["--paper", "Letter"], "image/urf", "document-letter", "letter", False),
]


def print_one(i, spec):
    name, language, args, fmt, doc, size, colour = spec
    if size == "letter" and "--paper" not in args: args = args + ["--paper", "Letter"]
    s = Server(name, 8640 + i, "--language", language, *args)
    try:
        # Found by itself, the way an iPhone looks for printers.
        for _ in range(8):
            code, found = sh(f"timeout 8 avahi-browse -rtp _universal._sub._ipp._tcp | grep '^=.*;IPv4;{name};'")
            if found: break
        report(f"{name}: found on the network", f";{s.port};" in found, "" if found else "not found")
        # CUPS reads the printer's description and makes its own settings from it. Then all formats but one are removed.
        # CUPS prefers PDF, so the format lines are replaced to make it draw and send the one being tested.
        rule = "application/vnd.cups-pdf application/pdf 0 -" if fmt.endswith("pdf") else f"{fmt} {fmt} 0 -"
        code, text = sh(f"""cd /etc/cups/ppd; lpadmin -p {name} -E -v '{s.uri}' -m everywhere 2>/dev/null; sed -i '/^\\*cupsFilter2/d; /^\\*APPrinterPreset/,/^\\*End/d' {name}.ppd &&
            echo '*cupsFilter2: "{rule}"' >> {name}.ppd && lpadmin -p {name} -P {name}.ppd 2>&1; echo $?""")
        if not text.strip().endswith("0"): report(f"{name}: set up in CUPS", False, text); return
        side = "-o sides=two-sided-long-edge" if "--duplex" in args else ""
        code, text = sh(f"lp -d {name} -o media={'A4' if size == 'a4' else 'Letter'} {side} -o ColorModel={'RGB' if colour else 'Gray'} {DOCS}/{doc}.pdf")
        if code: report(f"{name}: accepted", False, text); return
        jobs = s.wait_done(1)
        state, pages, _ = jobs[1]
        report(f"{name}: job finished", state == "DONE", f"{state}, {pages} pages")
        got = paper.pages(s.take(), language, 100, size, 600 if "--fine" in args else 300)
        want = paper.original(f"{ROOT}/tools/documents/{doc}.pdf", 100, not colour)
        if len(got) != len(want): report(f"{name}: page count", False, f"{len(got)} instead of {len(want)}"); return
        diffs = [paper.closest(w, g) for w, g in zip(want, got)]
        for n, g in enumerate(got): g.save(f"{s.dir}/page{n + 1}.png")
        ok = all(m < 3.0 and x < 70 for m, x in diffs)
        report(f"{name}: {fmt} to {language}, {size}, paper matches the original", ok, " ".join(f"{m:.2f}/{x}" for m, x in diffs))
    except SystemExit as e:
        report(name, False, str(e))
    finally:
        s.stop()


def conformance(test, port):
    s = Server("Test" + re.sub(r"\W", "", test.title()), port, "--language", "PCLXL", "--colour", "--duplex")
    try:
        f = "document-a4.pdf" if "print" not in test else "document-a4.pdf"
        code, text = sh(f"ipptool -tI -f {DOCS}/{f} {s.uri} {test}.test", 100)
        fails = [l.strip() for l in text.splitlines() if "[FAIL]" in l]
        passed = text.count("[PASS]")
        open(f"{OUT}/{test}.txt", "w").write(text)
        report(f"ipptool {test}", passed > 0 and not fails, f"{passed} passed, {len(fails)} failed" + "".join("\n        " + l for l in fails))
    except (SystemExit, subprocess.TimeoutExpired) as e:
        report(f"ipptool {test}", False, str(e))
    finally:
        s.stop()


def main():
    os.makedirs(OUT, exist_ok=True)
    global HOST
    subprocess.run(["docker", "rm", "-f", CLIENT, SERVER], capture_output=True)
    subprocess.run(["docker", "run", "-d", "--rm", "--name", SERVER, "-v", f"{ROOT}/sim/build/install/sim:/sim:ro", "-v", f"{OUT}:/out", "pps-server"], check=True, capture_output=True)
    HOST = subprocess.run(["docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", SERVER], capture_output=True, text=True).stdout.strip()
    subprocess.run(["docker", "run", "-d", "--rm", "--name", CLIENT, "-v", f"{ROOT}/tools/documents:{DOCS}:ro", "-v", f"{ROOT}/out/samples:/samples:ro", "pps-client"], check=True, capture_output=True)
    try:
        # The standard's own sample pages, if they were downloaded (see tools/README.md). And one test in CUPS asks for
        # "all" attributes but then expects only one, so it is corrected to ask for that one.
        sh(f"""cd /usr/share/cups/ipptool; cp {DOCS}/* .; cp -r /samples/pwg-raster-samples-300dpi* . 2>/dev/null
            sed -i "/requested-attributes='media-col-database'/,/STATUS/s/requested-attributes 'all'/requested-attributes media-col-database/" get-printer-attributes-suite.test; sed -i "s/color.jpg-4x6-/color-4x6-/; s/gray.jpg-4x6-/gray-4x6-/" ipp-everywhere.test""")
        with ThreadPoolExecutor(4) as pool:
            only = sys.argv[1:]
            work = [pool.submit(print_one, i, p) for i, p in enumerate(PRINTS) if not only or p[0] in only]
            work += [pool.submit(conformance, t, 8660 + i) for i, t in enumerate(["ipp-1.1", "ipp-2.0", "ipp-everywhere", "get-printer-attributes-suite"]) if not only or t in only]
            for w in work: w.result()
    finally:
        subprocess.run(["docker", "rm", "-f", CLIENT, SERVER], capture_output=True)
    print(f"{sum(results)} of {len(results)} checks passed")
    sys.exit(0 if results and all(results) else 1)


main()
