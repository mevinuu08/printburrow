#!/usr/bin/env python3
"""The real app on a real Android system, with a pretend printer on its USB port and a real CUPS computer printing to it.

  python3 tools/phone_test.py ADB_SERIAL [PACKAGE] [--restart "command that restarts the phone"] [--hp | --extra | --report]

--hp: instead of the usual printer, one like small HP lasers: first a disc, then a printer that waits for its start-up file.
--extra: asking before a new device may print, and printing a file from the phone itself.
--report: the question after a test page, and the report. Reads the square code from the screen with "pip install zxing-cpp", if that is there.

Needs adb, docker (image pps-client), sudo for the USB port ("modprobe vhci-hcd" first), and GPCL6 pointing at gpcl6.
Only one Android at a time may see the printer. It must share this computer's /dev/bus/usb, as a redroid container can. The app must be installed.
"""
import json, os, re, subprocess, sys, threading, time
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE + "/check")
import paper
SERIAL = sys.argv[1]
PKG = sys.argv[2] if len(sys.argv) > 2 and not sys.argv[2].startswith("--") else "app.printburrow"
HP = "--hp" in sys.argv; EXTRA = "--extra" in sys.argv; REPORT = "--report" in sys.argv
RESTART = sys.argv[sys.argv.index("--restart") + 1] if "--restart" in sys.argv else None
TAG = re.sub(r"\W", "", SERIAL); OUT = f"{ROOT}/out/phone-{TAG}" + ("-hp" if HP else "-extra" if EXTRA else "-report" if REPORT else ""); CLIENT = "pps-phone-" + TAG
IP = SERIAL.split(":")[0]; URL = f"http://{IP}:8631"
results = []

def report(name, ok, text=""):
    results.append(bool(ok)); print(("ok    " if ok else "FAIL  ") + name + (": " + str(text) if text else ""), flush=True)
def adb(*a, t=30): return subprocess.run(["adb", "-s", SERIAL, *a], capture_output=True, text=True, errors="replace", timeout=t).stdout
def shell(c, t=30): return adb("shell", c, t=t)
def sh(c, t=60):
    r = subprocess.run(["docker", "exec", CLIENT, "sh", "-c", c], capture_output=True, text=True, errors="replace", timeout=t); return r.stdout + r.stderr
def shot(name): open(f"{OUT}/{name}.png", "wb").write(subprocess.run(["adb", "-s", SERIAL, "exec-out", "screencap", "-p"], capture_output=True).stdout)
def nodes():
    shell("uiautomator dump /sdcard/u.xml >/dev/null 2>&1"); return re.findall(r"<node [^>]*>", shell("cat /sdcard/u.xml"))
def tap(*words, wait=6, scroll=False, last=False):
    end = time.time() + wait + (10 if scroll else 0); first = True
    while time.time() < end:
        if scroll and not first:
            w, h = map(int, re.findall(r"(\d+)x(\d+)", shell("wm size"))[-1]); shell(f"input swipe {w // 2} {h * 7 // 10} {w // 2} {h * 4 // 10} 400"); time.sleep(0.4)
        first = False
        for n in reversed(nodes()) if last else nodes():
            for a in ("text", "content-desc"):
                m = re.search(rf' {a}="([^"]*)"', n)
                if m and any(m[1] == w or w.endswith("*") and m[1].startswith(w[:-1]) for w in words):
                    x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(-?\d+),(-?\d+)\]\[(\d+),(\d+)\]"', n).groups())
                    shell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}"); time.sleep(0.6); return True
        time.sleep(0.4)
    return False
def until(what, test, timeout=25):
    end = time.time() + timeout
    while time.time() < end:
        r = test()
        if r: return r
        time.sleep(0.3)
    raise AssertionError(f"no {what} in time; status is {status()}")
def status():
    try: return json.loads(sh(f"curl -s -m 5 {URL}/status"))
    except Exception: return {"ok": False, "state": "unreachable", "jobs": []}
def newest(): return (status()["jobs"] or [{"id": 0, "state": "", "open": False}])[0]

class Usb:
    def __init__(self, *more, language="PCL5"):
        self.language = language; self.n = 1; self.lines = []
        self.p = subprocess.Popen(["sudo", sys.executable, HERE + "/usb/fake_usb_printer.py", OUT, *more], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace", bufsize=1)
        threading.Thread(target=lambda: [self.lines.append(l.strip()) for l in self.p.stdout], daemon=True).start()
        until("USB printer", lambda: any("PLUGGED" in l for l in self.lines), 10)
    def say(self, s):
        k = len(self.lines); self.p.stdin.write(s + "\n"); self.p.stdin.flush()
        until("answer to " + s, lambda: len(self.lines) > k, 10)
        if s == "plug": self.n += 1
        return self.lines[-1]
    def data(self): return open(f"{OUT}/usb-{self.n}.bin", "rb").read()
    def printed_nothing(self): return len(self.data()) == self.at
    def mark(self): self.at = len(self.data())
    def printed(self): return paper.pages(self.data()[self.at:], self.language, 100, "a4", 300)

def queue(name, fmt):
    rule = "application/vnd.cups-pdf application/pdf 0 -" if fmt.endswith("pdf") else f"{fmt} {fmt} 0 -"
    return sh(f"""cd /etc/cups/ppd; lpadmin -p {name} -E -v ipp://{IP}:8631/ipp/print -m everywhere 2>/dev/null; sed -i '/^\\*cupsFilter2/d; /^\\*APPrinterPreset/,/^\\*End/d' {name}.ppd &&
        echo '*cupsFilter2: "{rule}"' >> {name}.ppd && lpadmin -p {name} -P {name}.ppd 2>&1; echo $?""").strip().endswith("0")
def cups(name, doc="document-a4", more=""):
    before = newest()["id"]
    sh(f"lp -d {name} -o media=A4 {more} /documents/{doc}.pdf")
    return until("job", lambda: (lambda j: j if j["id"] > before else None)(newest()))["id"]
def job(i): return next((j for j in status()["jobs"] if j["id"] == i), {"state": "", "open": False})
def done(i, timeout=60): return until("finished job", lambda: (lambda j: j if not j["open"] and j["state"] else None)(job(i)), timeout)["state"]
def upload(path, name="x", more=""):
    before = newest()["id"]
    r = sh(f"""T=$(curl -s {URL}/ | grep -o '[0-9a-f]\\{{32\\}}' | head -1); curl -s -m 60 -H "X-Print-Token: $T" -H 'Content-Type: application/octet-stream' --data-binary @{path} '{URL}/print?name={name}{more}'""")
    return r, newest()["id"] if newest()["id"] > before else None
def compare(name, usb, doc, count=None):
    got = usb.printed(); want = paper.original(f"{HERE}/documents/{doc}.pdf", 100, True)
    for i, g in enumerate(got): g.save(f"{OUT}/{re.sub(chr(92) + 'W+', '-', name)}-{i + 1}.png")
    if len(got) != len(want): return report(name, False, f"{len(got)} pages instead of {len(want)}")
    d = [paper.closest(w, g) for w, g in zip(want, got)]
    report(name, all(m < 3.2 and x < 75 for m, x in d), " ".join(f"{m:.2f}/{x}" for m, x in d))

def main():
    os.makedirs(OUT, exist_ok=True)
    subprocess.run(["docker", "rm", "-f", CLIENT], capture_output=True)
    subprocess.run(["docker", "run", "-d", "--rm", "--name", CLIENT, "-v", f"{HERE}/documents:/documents:ro", "pps-client"], check=True, capture_output=True)
    shell(f"am force-stop {PKG}; pm clear {PKG}; pm grant {PKG} android.permission.POST_NOTIFICATIONS 2>/dev/null; dumpsys deviceidle whitelist +{PKG}; input keyevent WAKEUP; logcat -c")
    shell(f"am start -n {PKG}/app.printburrow.MainActivity")
    until("server", lambda: status()["state"].startswith("The printer is not plugged in"), 30)
    report("before the cable: waits for a printer", True); shot("1-no-printer")
    usb = Usb("MFG:Hewlett-Packard;MDL:HP LaserJet 1020;CMD:ACL;CLS:PRINTER;", "--disc", "--asleep", language="HPZJS") if HP else Usb()
    try: (run_hp if HP else run_extra if EXTRA else run_report if REPORT else run)(usb)
    finally:
        try: usb.p.stdin.write("quit\n"); usb.p.stdin.flush(); usb.p.wait(5)
        except Exception: pass
        subprocess.run(["docker", "rm", "-f", CLIENT], capture_output=True)
        log = adb("logcat", "-d"); open(OUT + "/logcat.txt", "w").write(log)
        crash = [l for l in log.splitlines() if "FATAL EXCEPTION" in l or f"Process: {PKG}" in l or "ANR in " + PKG in l]
        report("no crash in the phone's log", not crash, crash[:3])

def allow(name):
    # Android's own window: always use this app for this printer.
    return tap(f"Always open Printburrow when {name} is connected", "Use by default for this USB device", "Always open*", "Use by default*") and tap("OK", "Ok")

def run_hp(usb):
    # Android may remember its "always" from an earlier run.
    until("a printer", lambda: any("as a printer" in l for l in usb.lines) or allow("HP LaserJet 1020") and False, 30); usb.n = 2
    report("told the disc to be a printer", True)
    # On some Androids "always" for the disc also counts for the printer.
    until("the question about the file", lambda: "needs a file" in status()["state"] or allow("HP LaserJet 1020") and False, 30)
    report("says that a file is missing", True); time.sleep(1); shot("1-file")
    body = b"\x7fELF" + bytes((i * 7) & 255 for i in range(120000)); open(OUT + "/sihp1020.img", "wb").write(body); open(OUT + "/sihp1018.img", "wb").write(body)
    for f in ("sihp1018.img", "sihp1020.img"): adb("push", f"{OUT}/{f}", "/sdcard/Download/" + f)
    for f in ("sihp1018.img", "sihp1020.img"): shell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/" + f)
    for f in ("sihp1018.img", "sihp1020.img"):
        tap("Choose the file", scroll=True); time.sleep(1.5)
        picked = tap(f, wait=4) or tap("Show roots") and tap("Downloads", "Download") and tap(f)
        if not picked: report("choosing " + f, False)
        time.sleep(1)
        if f == "sihp1018.img": shot("2-wrong-file"); report("the file for another model is refused", picked and "needs a file" in status()["state"] and not any("AWAKE" in l for l in usb.lines))
    until("ready", lambda: status()["state"] == "Ready", 30); got = open(f"{OUT}/usb-2-start.bin", "rb").read()
    report("the printer got its file, unchanged", got[29:-4] == body and len(got) == len(body) + 33, len(got) - len(body)); shot("3-ready")
    report("paper set to A4", tap("Settings", scroll=True) and tap("A4", scroll=True)); shell("input keyevent BACK"); time.sleep(0.5)
    ok = queue("hp", "image/urf"); usb.mark(); s = done(cups("hp")); report("printing", ok and s == "Printed, 4 pages", s); compare("on paper", usb, "document-a4")
    usb.say("unplug"); until("unplugged", lambda: "not plugged" in status()["state"]); usb.say("plug")
    until("ready", lambda: status()["state"] == "Ready", 40); report("switched on again: gets its file by itself", True)
    usb.mark(); s = done(cups("hp")); compare("on paper again", usb, "document-a4")

def run_extra(usb):
    until("ready", lambda: status()["state"] == "Ready" or allow("LaserPrinter 4") and False, 30)
    report("paper set to A4", tap("Settings", scroll=True) and tap("A4", scroll=True)); shell("input keyevent BACK"); time.sleep(0.5)
    ok = queue("pwg", "image/pwg-raster")
    report("switched on: ask me first", tap("Ask me first", scroll=True)); time.sleep(1)
    shell("input keyevent HOME"); usb.mark(); i = cups("pwg"); time.sleep(3)
    s = job(i); report("a new device has to wait", s["open"] and usb.printed_nothing(), s["state"]); shell("cmd statusbar expand-notifications"); time.sleep(1); shot("1-notification")
    report("allowed from the notification", tap("Allow", "ALLOW")); shell("cmd statusbar collapse")
    s = done(i); report("then it prints", ok and s == "Printed, 4 pages", f"{ok} {s}"); compare("on paper", usb, "document-a4")
    s = done(cups("pwg")); report("the next one prints without asking", s == "Printed, 4 pages", s)
    shell(f"am start -n {PKG}/app.printburrow.MainActivity"); time.sleep(1)
    adb("push", HERE + "/documents/document-a4.pdf", "/sdcard/Download/letter-to-print.pdf"); shell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/letter-to-print.pdf")
    tap("Print a file", scroll=True); time.sleep(1.5); picked = tap("letter-to-print.pdf", wait=4) or tap("Show roots") and tap("Downloads", "Download") and tap("letter-to-print.pdf")
    time.sleep(1); shot("2-print-here"); usb.mark(); report("a file chosen on the phone", picked and tap("Print", last=True))  # The heading says "Print" too.
    # Other devices do not get to see this document, so wait until the printer has been quiet for a while.
    until("something for the printer", lambda: not usb.printed_nothing(), 30); size = -1
    while size != len(usb.data()): size = len(usb.data()); time.sleep(4)
    compare("the phone's own file on paper", usb, "document-a4")

def words(): return [m for n in nodes() for m in re.findall(r' text="([^"]*)"', n) if m]
def swipe(up=True):
    w, h = map(int, re.findall(r"(\d+)x(\d+)", shell("wm size"))[-1]); a, b = (7, 3) if up else (3, 7)
    shell(f"input swipe {w // 2} {h * a // 10} {w // 2} {h * b // 10} 300"); time.sleep(0.5)
def find(test, what, tries=7):
    """Looks further down until something on the screen fits."""
    for _ in range(tries):
        r = next((w for w in words() if test(w)), None)
        if r: return r
        swipe()
    raise AssertionError("not on the screen: " + what)
def scan(name):
    """What another phone's camera would read from this screen."""
    try: import zxingcpp
    except ImportError: return None
    from PIL import Image
    import io, urllib.parse
    for _ in range(6):
        shot(name); r = zxingcpp.read_barcodes(Image.open(f"{OUT}/{name}.png"))
        if r: u = urllib.parse.urlparse(r[0].text); return u, {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
        swipe()
    raise AssertionError("no square code that can be read")

def run_report(usb):
    until("ready", lambda: status()["state"] == "Ready" or allow("LaserPrinter 4") and False, 30); usb.mark()
    report("nothing is asked before a test page", not any("test page come out" in w for w in words()))
    report("test page", tap("Test page", scroll=True))
    for _ in range(2): swipe(False)
    # Other devices do not get to see the phone's own documents, so this looks at the screen and the paper.
    until("the question", lambda: any(w == "How did the test page come out?" for w in words()), 30); shot("1-question")
    report("after it is on paper", len(usb.printed()) == 1)
    report("asks how it came out", tap("Not right")); time.sleep(0.5); shot("2-choices")
    report("no report before something is chosen", "The whole report" not in words())
    report("strange signs: says what to do", tap("Strange signs") and any("another printer language" in w for w in words())); shot("3-signs")
    text = find(lambda w: w.startswith("Result: "), "the report").replace("&#10;", "\n"); shot("4-report")
    report("names the printer and the phone", "Printer: Simulated LaserPrinter 4\n" in text and "Printburrow: " in text and "USB number: 1209:" in text and "Test page: Printed, 1 page." in text, text.replace("\n", " | "))
    report("but no serial number or address", "FAKE0001" not in text and IP not in text)
    typed = tap("Anything to add to the report", "For example*", scroll=True); shell("input text left%sside%stoo%slight"); time.sleep(1); shell("input keyevent BACK"); time.sleep(0.7)
    if status()["ok"] is False or not any("report" in w for w in words()): report("still in the report after typing", False, words()[:5])
    code = scan("5-code")
    if code:
        u, q = code; report("another phone can scan it", u.netloc + u.path == "github.com/mevinuu08/printburrow/issues/new" and q["body"] == text + "\nNote: left side too light" and q["title"].startswith("Strange signs: Simulated LaserPrinter 4 on "), q["title"])
    else: print("      (the square code was not read: zxing-cpp is not here)")
    shell("settings put system accelerometer_rotation 0; settings put system user_rotation 1"); time.sleep(2); shot("6-turned"); shell("settings put system user_rotation 0"); time.sleep(2)
    report("still there after turning the phone", any(w in ("The whole report", "Anything to add?", "Post it", "With another phone: scan this.", "Share the text") for w in words()))
    # Sharing opens Android's own window. GitHub itself is not opened here: that would send it a made-up report.
    report("shares the text", tap("Share the text", scroll=True)); time.sleep(1.5); shot("7-share")
    front = shell("dumpsys activity activities | grep -iE 'ResumedActivity' | head -3"); report("in Android's own window", front.strip() != "" and PKG not in front, front.strip().splitlines()[0][:120] if front.strip() else "")  # A bare Android has only Bluetooth to share with, and goes there at once.; 
    for _ in range(4):
        if "Ready to print" in words(): break
        shell("input keyevent BACK"); time.sleep(1)
    report("not asked twice about the same page", "Ready to print" in words() and not any("test page come out" in w for w in words()))
    # Further down than the list of documents, which has a "Test page" as well.
    swipe(); swipe(); tap("Test page", scroll=True, last=True)
    for _ in range(2): swipe(False)
    until("the question again", lambda: any(w == "How did the test page come out?" for w in words()), 30)
    report("good news", tap("It's good", scroll=True)); text = find(lambda w: w.startswith("Result: "), "the report"); report("the good report", "It came out right" in text)
    shell("input keyevent BACK"); time.sleep(0.5)
    usb.say("unplug"); until("unplugged", lambda: "not plugged" in status()["state"])
    for _ in range(3): swipe(False)
    report("Help leads to it as well", tap("Help", scroll=True) and tap("How did it go?", scroll=True)); time.sleep(0.6); shot("8-from-help")

def run(usb):
    allow("LaserPrinter 4")
    until("ready", lambda: status()["state"] == "Ready", 15)
    report("printer plugged in and allowed", True); time.sleep(1); shot("2-ready")
    report("paper set to A4", tap("Settings", scroll=True) and tap("A4", scroll=True)); shot("3-settings"); shell("input keyevent BACK"); time.sleep(0.5)
    found = ""
    for _ in range(5):
        found = sh("timeout 8 avahi-browse -rtp _universal._sub._ipp._tcp | grep '^=.*IPv4.*;8631;'")
        if IP in found: break
    report("found on the network by itself", IP in found)

    for name, fmt in (("pwg", "image/pwg-raster"), ("pdf", "application/pdf")):
        ok = queue(name, fmt); usb.mark(); i = cups(name); s = done(i)
        report(f"{fmt} from CUPS", ok and s == "Printed, 4 pages", s); compare(f"{name} on paper", usb, "document-a4")
    usb.mark(); r, i = upload("/documents/color.jpg", "photo.jpg", "&fill=1"); s = done(i)
    got = usb.printed(); got[0].save(OUT + "/photo.png")
    dark = sum(got[0].convert("L").resize((40, 56)).getdata()) / 2240
    report("photo from the web page", s == "Printed, 1 page" and 40 < dark < 235, f"{s}, average grey {dark:.0f}")

    # A document that comes page after page, with a long pause in the middle of page 2.
    def slowly(*how):
        before = newest()["id"]
        t = threading.Thread(target=lambda: subprocess.run(["docker", "exec", "-i", CLIENT, "python3", "-", f"{IP}:8631", *how], stdin=open(HERE + "/check/slow_sender.py"), capture_output=True)); t.start()
        return until("job", lambda: (lambda j: j if j["id"] > before else None)(newest()))["id"]
    usb.mark(); i = slowly("9"); s = until("the wait for page 2", lambda: "page 2 to arrive" in job(i)["state"] and job(i)["state"], 8)
    n = len(usb.printed()); shot("4-page-by-page"); report("page 1 is out while page 2 is still arriving", n == 1, f"{n} page, {s}")
    s = done(i); n = len(usb.printed()); report("and then the rest", s == "Printed, 3 pages" and n == 3, f"{n} pages, {s}")
    usb.mark(); i = slowly("3", "--break"); s = done(i); n = len(usb.printed())
    report("the sender disappears in page 2", n == 1 and "Only the first page was printed" in s, f"{n} page, {s}")

    usb.say("paper off"); i = cups("pwg"); s = until("paper message", lambda: "paper" in job(i)["state"] and job(i)["state"])
    time.sleep(0.6); shot("4-no-paper"); report("says it is out of paper", True, s)
    # In capitals or not, the words must be on the screen itself.
    seen = until("words on the screen", lambda: next((m for n in nodes() for m in re.findall(r' text="([^"]*)"', n) if "out of paper" in m.lower()), None), 8); report("the screen says so too", True, seen)
    usb.mark(); usb.say("paper on"); s = done(i); report("goes on when paper is back", s == "Printed, 4 pages", s)

    usb.say("slow 60000"); i = cups("pwg"); until("printing", lambda: job(i)["state"].startswith("Printing")); time.sleep(1); shot("5-printing")
    sh(f"cancel -a pwg"); s = done(i); usb.say("slow 0"); report("cancelled from the computer", "ancel" in s, s)
    time.sleep(0.5); usb.mark(); s = done(cups("pdf")); compare("the next document is whole", usb, "document-a4")
    # So slow that the page cannot be ended properly: the app gives up after a few seconds and resets the printer.
    usb.say("slow 6000"); i = cups("pwg"); until("printing", lambda: job(i)["state"].startswith("Printing")); time.sleep(1)
    sh(f"cancel -a pwg"); s = done(i); usb.say("slow 0"); report("cancelled while the printer hardly takes anything", "ancel" in s and status()["state"] == "Ready", s)
    time.sleep(0.5); usb.mark(); s = done(cups("pdf")); compare("the document after that is whole", usb, "document-a4")

    usb.say("slow 60000"); i = cups("pwg"); until("printing", lambda: job(i)["state"].startswith("Printing")); time.sleep(1)
    usb.say("unplug"); s = done(i); report("cable pulled while printing", "unplugged" in s, s)
    shot("6-unplugged"); usb.say("plug"); usb.mark()
    until("ready again without a question", lambda: status()["state"] == "Ready", 20); report("plugged in again: allowed without asking", True)

    for name, make in {
        "not a pdf at all": "printf '%%PDF-1.4 nonsense' > /tmp/d", "half a pdf": "head -c 9000 /documents/document-a4.pdf > /tmp/d", "half a photo": "head -c 3000 /documents/color.jpg > /tmp/d",
        "random bytes": "head -c 100000 /dev/urandom > /tmp/d", "empty": ": > /tmp/d",
        "a photo of a billion pixels": "python3 -c \"import zlib,struct;c=lambda t,d:struct.pack('>I',len(d))+t+d+struct.pack('>I',zlib.crc32(t+d));z=zlib.compressobj(9);r=b''.join(z.compress(b'\\0'*(1<<20)) for _ in range(960))+z.flush();open('/tmp/d','wb').write(b'\\x89PNG\\r\\n\\x1a\\n'+c(b'IHDR',struct.pack('>IIBBBBB',32000,31000,8,0,0,0,0))+c(b'IDAT',r)+c(b'IEND',b''))\"",
    }.items():
        sh(make); usb.mark(); r, i = upload("/tmp/d", "bad"); s = done(i, 130) if i else r
        report("bad document, " + name, bool(s) and "unreachable" not in status()["state"], s)
    until("ready", lambda: status()["state"] == "Ready", 20)
    who = shell("ps -A -o USER,NAME 2>/dev/null || ps -A"); report("nothing is left of the drawing process", PKG + ":drawing" not in who)

    shell("input keyevent SLEEP; dumpsys battery unplug; dumpsys deviceidle force-idle"); time.sleep(3)
    usb.mark(); s = done(cups("pdf")); report("prints with the screen off and Android in deep sleep", s == "Printed, 4 pages", s); compare("printed in deep sleep", usb, "document-a4")
    shell("dumpsys deviceidle unforce; dumpsys battery reset; input keyevent WAKEUP")

    if RESTART:
        subprocess.run(RESTART, shell=True, capture_output=True)
        for _ in range(40):
            time.sleep(1); subprocess.run(["adb", "connect", SERIAL], capture_output=True)
            if shell("getprop sys.boot_completed").strip() == "1": break
        begin = time.time()
        until("ready after a restart, untouched", lambda: status()["state"] == "Ready", 60)
        report("comes back by itself after a restart", True, f"{time.time() - begin:.0f} s after Android was up"); usb.mark(); s = done(cups("pdf")); compare("printed after the restart", usb, "document-a4")

try: main()
except (AssertionError, SystemExit) as e: report("run", False, e); shot("failure")
print(f"{sum(results)} of {len(results)} checks passed"); sys.exit(0 if all(results) else 1)
