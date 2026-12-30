# Checking that it works

There is no real printer in any of these checks. They print to a pretend one, turn what it was sent back into
pictures of the paper, and compare those with the original document.

| What | Command | Needs |
|---|---|---|
| Parts of the server, on a computer | `./gradlew :core:test` | Java 17 or later |
| Real CUPS printing to every page printer language, and `ipptool`, the usual test program for network printers | `python3 tools/e2e.py` | Docker, GhostPCL, Ghostscript, Poppler, `libjbig0`, Python with Pillow |
| The app on a real Android system with a pretend USB printer | `python3 tools/phone_test.py ADB_SERIAL app.printburrow.debug` | the above, root, and Android in a container |
| The same with an HP laser that starts as a disc and waits for its file | add `--hp` | the same |
| The question after a test page, and the report | add `--report` | the same, and `zxing-cpp` for Python to read the square code |
| "Ask me about new devices", and printing a file from the phone itself | add `--extra` | the same |

Only one Android at a time may see the pretend printer.

Before the first run:

```bash
docker build -t pps-client tools/client
docker build -t pps-server -f tools/client/Dockerfile.server tools/client
./gradlew :sim:installDist
export GPCL6=/path/to/gpcl6      # from https://ghostscript.com/releases/gpcldnld.html
```

## How fast it is

`Speed` in the tests of `core` is a stopwatch: it prints 600 dpi pages in every printer language, and shows the time and
a fingerprint of the bytes. After a change that should only be faster, the fingerprints must be the same.

```bash
./gradlew :core:testClasses
CP=core/build/classes/kotlin/main:core/build/classes/kotlin/test:/path/to/kotlin-stdlib.jar
pdftoppm -r 600 -l 1 tools/documents/onepage-a4.pdf /tmp/page
mkdir -p /tmp/pages && java -cp $CP phoneprint.Speed make /tmp/page-1.ppm /tmp/pages/page.pwg 600
java -cp $CP phoneprint.Speed time /tmp/pages
```

## Documents that arrive slowly

`ArrivalTest` in `core` hands over a document in pieces. On Android, `phone_test.py` does the same over the network with
[check/slow_sender.py](check/slow_sender.py), which stops for a while in the middle of page 2, or hangs up there.

## Who reads the paper

Our own code never checks itself: PCL is read by GhostPCL, PostScript by Ghostscript, and the pictures inside HP's
formats by the system's libjbig. ESC/POS, Brother and Epson output is read by small programs in
[check](check), written from the format. For Epson and HP there are also unit tests that compare every byte with the output of
Epson's own Linux driver and of foo2zjs.

## The pretend USB printer

`tools/usb/fake_usb_printer.py` uses the kernel's virtual USB port (`sudo modprobe vhci-hcd`), so Linux and an Android
container on it see a real USB device. It can run out of paper, print slowly, refuse data and be unplugged. To
Android it looks the same as a cable, but it says nothing about how a real printer behaves.
