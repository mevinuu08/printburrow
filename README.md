# Printburrow

**Turn an old Android phone into a wireless print server.** Plug your old USB printer into the phone. Your iPhone, iPad,
Android phone, Windows PC, Mac or Linux computer can then print to it over your Wi-Fi, with nothing to install on them.

It is free, has no account and no ads, and works only inside your own network.

<p align="center"><img src="docs/screens.png" alt="Four screens of the app: ready to print, printing, out of paper, and settings"></p>

> **Please read this first.** The app has never been tried with a real printer or a real phone. It has been tested
> on a computer with Android systems and pretend printers, and the pages come out right there. See
> [what is not tested yet](#what-is-not-tested-yet). If you try it, please [say how it went](https://github.com/mevinuu08/printburrow/issues).
> The app writes the report for you: after a test page, or under Help, **How did it go?**

## What you need

1. **An old Android phone or tablet**, Android 5 or later, that can use USB devices ("USB OTG" or "USB host").
   Most can, some cannot. The app tells you.
2. **A USB OTG adapter** that fits the phone: Micro-USB or USB-C on one side, a normal USB socket on the other. They are cheap.
3. **A printer with a USB socket**, and its cable. See [which printers work](#which-printers-work).

**About charging:** many old phones cannot charge while a USB device is plugged in, and then the battery lasts a day or
less. Look for an "OTG adapter with power" (also sold as "OTG Y-cable" or "OTG hub with charging"). It works on some
phones and not on others, so buy one you can return. If yours will not charge, plug the printer in only when you print.

## Setting it up

1. Install the app on the old phone ([how](#installing-the-app)) and open it.
2. Connect the phone to your Wi-Fi.
3. Plug the printer into the adapter and the adapter into the phone. Switch the printer on.
4. Android asks whether the app may use the printer. Tick **Always** and allow it.
5. When the app says **Ready to print**, press **Test page**. The app then asks how it came out.
6. The app offers to stay awake. Accept, or printing may stop when the screen is off.

It keeps working with the screen off and comes back after a restart. A phone used only for printing is best without a
screen lock, because some phones hold back USB devices until they are unlocked once.

## Printing from your devices

They must be on the same Wi-Fi as the old phone.

| Device | What to do |
|---|---|
| iPhone, iPad | Share, Print, tap Printer, choose the printer |
| Android | Menu or Share, Print, choose the printer at the top (perhaps under "All printers") |
| Windows 10, 11 | Settings, Printers & scanners, Add device. Not in the list? Choose "Add manually", "Select a shared printer by name", and type the address the app shows, such as `http://192.168.1.20:8631/ipp/print` |
| Mac | System Settings, Printers & Scanners, Add Printer |
| Linux, Chromebook | It appears by itself in the print window |
| Anything with a browser | Open the address that the app shows, choose a PDF or a photo |

On the old phone itself, share a PDF or photo to **Print here**.

**Long documents:** when your device sends finished pages one by one, the first page prints while the rest is still on its way.
Your device chooses how it sends. A PDF has to arrive completely before its first page can print. If the connection is lost half way, the pages that
were already printed are good, and the app says how many there are.

**Not in the list?** Guest Wi-Fi and a router setting called "AP isolation" keep devices apart. A VPN on your device can
hide the printer too.

## Which printers work

A printer understands one or more "languages". The app asks the printer which ones, and sends nothing if it does not
know any of them, so you do not get pages of strange signs.

| Printers | Language | Colour | Expect |
|---|---|---|---|
| Most office lasers: HP LaserJet (not the smallest), Kyocera, Xerox, Ricoh, OKI, many Lexmark | PCL 5, PCL 6, PostScript | yes, with PCL 6 and PostScript | should work |
| Many Brother lasers | PCL, or Brother's own | black | should work |
| Many Epson inkjets: Stylus, WorkForce, Expression, EcoTank and others | ESC/P-R | yes | should work |
| HP LaserJet 1018, 1020, 1022, M1319, P1102, P1566, P1606, P2035, M12 | HP's ZjStream | black | should work |
| HP LaserJet P1005 to P1008, P1505, P2014, M1005, M1120, M1132, M1212 | HP's XQX | black | should work |
| Receipt printers | ESC/POS | black | should work; you choose the language and the width of the roll |
| HP DeskJet, OfficeJet, PhotoSmart | PCL 3 | black only | maybe: print the test page |
| Canon inkjets and small Canon lasers, most small Samsung lasers, older Epson inkjets, HP LaserJet 1000 and 1005, label printers | private | | **not supported**. The app says so |

Of 1,441 printers whose own description is in the public [Foomatic](https://openprinting.org/) database, the app would
print on 929, might print on 191, and refuses 304. The other 17 do not say what they understand, so you would have to
choose the language yourself. That is from their descriptions, not from trying them.

**HP LaserJet 1018, 1020, P1005, P1006, P1007, P1008 and P1505** forget their own software whenever they are switched off.
A computer normally sends it each time. The app can do that too, but the file belongs to HP, so you have to get it from
HP once: the app shows you where, and remembers it.

**HP LaserJet P1102 and relatives** first pretend to be a disc with Windows software. The app asks them to stop.

## Who can print, and your privacy

- **Anyone on your Wi-Fi can print**, as with most network printers. In a shared house or a shop, switch on
  **Ask me about new devices** in Settings: the first document of each new device then waits until you allow it.
  A device is known only by its network address, and one that has not printed for a month is asked about again. So this keeps out
  the neighbours and mistakes, not a skilled attacker on your own Wi-Fi.
- The app only answers devices on its own network, never the internet, and it never contacts anything by itself.
- **Reports about your printer** are only sent by you. The app shows every word, and you post it on GitHub yourself, on that phone or by
  scanning a code with another one. It has the kind of printer and phone in it, and no serial number, network address or document.
- Documents are deleted as soon as they are printed, cancelled or refused, and when the app starts again.
- On their way over your Wi-Fi, documents are **not encrypted**. Use a Wi-Fi you trust.
- PDFs and photos are opened in a separate, locked-in part of the app that has no access to the network or your files.
  Size, pages and memory are limited, so a broken or nasty document cannot take the phone down.

## Installing the app

For Android 5 or later. It is not in the Play Store, so Android asks before installing.

1. On the old phone, open the [download page](https://github.com/mevinuu08/printburrow/releases/latest), tap the file that ends in
   `.apk`, and open it.
2. If Android asks, allow this browser or file app to install apps. Then press Install.

**New Android rule:** since 30 September 2026, certified phones with Android 8 or later in Brazil, Indonesia, Singapore and
Thailand can ask for more steps before installing an app from a developer that has not registered with Google. Google plans the
same elsewhere from 2027. If you see that message, Android's "advanced flow" in the developer options still lets you
install it, after a restart and a day of waiting. Installing over a cable with `adb install` is not affected.
[Google's explanation](https://developer.android.com/developer-verification).

**Why Android 5?** It is the oldest version that can open PDFs safely by itself, and printers get many PDFs. That still covers
phones from about 2014.

## What is not tested yet

Tested so far, all with a pretend printer: real Android systems running on a computer (8.1, 9, 10, 11, 12, 14 and 15), and printing from Linux (CUPS) with
every format that phones and computers use. Each page was turned back into a picture and compared with the original.
Also tested: documents that arrive slowly or only in part, out of paper, cancelling, pulling the cable while printing, broken and hostile files, deep sleep and restarts.

Not tested:

- **Any real printer.** The bytes for Epson and small HP printers are the same as those of the usual Linux
  drivers, which is a good sign, but not proof.
- **Any real phone**, its adapter, its charging, or the battery savers that some phone makers add.
- **A real iPhone, Mac, Windows PC or Chromebook.** The app follows what these are documented to need.
- Android 5, 6, 7, 13 and 16.
- Two-sided printing on real paper.

## Building it

You need Java 17 and the Android SDK.

```bash
./build-apk.sh :app:assembleDebug
```

The code has three parts: [core](core) (the print server and the printer languages, plain Kotlin, no Android),
[app](app) (Android: USB, screens, background work) and [sim](sim) (the same server on a computer with a pretend printer, for
tests). How to run the checks is in [tools/README.md](tools/README.md).

## Licence and thanks

[GNU General Public License 3](LICENSE) or, at your option, any later version. No warranty.

It builds on the work of others:

- Brother: [brlaser](https://github.com/pdewacht/brlaser) by Peter De Wachter (GPL 2 or later).
- Epson: Epson's free Linux driver, epson-inkjet-printer-escpr, © Seiko Epson Corporation (GPL 2 or later).
- Small HP lasers: foo2zjs by Rick Richardson and [JBIG-KIT](https://www.cl.cam.ac.uk/~mgk25/jbigkit/) by Markus Kuhn (GPL 2 or later).
- Waking HP printers from disc mode: usb_modeswitch by Josua Dietze (GPL 2 or later).
- What other people found out about printing from iPhones: [Cprinter](https://github.com/Corax-cz/Cprinter).
- The documents used in the checks come from [CUPS](https://github.com/OpenPrinting/cups) (Apache 2.0).

Not connected with Apple, Brother, Canon, Epson, Google, HP, Microsoft or any other company named here.

<p align="center">Built with <a href="https://github.com/webbingerteam-design"><b>Webbinger Team</b></a></p>
