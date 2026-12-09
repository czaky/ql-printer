<p align="center">
  <img src="docs/banner.png" alt="QL-Printer: print shipping labels and return QR codes from any Android app to Brother QL printers" width="100%">
</p>

<p align="center">
  <a href="https://github.com/czaky/ql-printer/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/czaky/ql-printer?label=release"></a>
  <a href="https://github.com/czaky/ql-printer/actions/workflows/tests.yml"><img alt="Tests & Build" src="https://github.com/czaky/ql-printer/actions/workflows/tests.yml/badge.svg"></a>
  <a href="https://github.com/czaky/ql-printer/actions/workflows/code-quality.yml"><img alt="Code Quality" src="https://github.com/czaky/ql-printer/actions/workflows/code-quality.yml/badge.svg"></a>
  <a href="LICENSE"><img alt="License: GPL v3" src="https://img.shields.io/badge/license-GPLv3-blue.svg"></a>
  <a href="AndroidManifest.xml"><img alt="Android 5.0+" src="https://img.shields.io/badge/Android-5.0%2B-3DDC84?logo=android&logoColor=white"></a>
  <a href="build.sh"><img alt="Dependencies: 0" src="https://img.shields.io/badge/dependencies-0-success"></a>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fczaky%2Fql-printer"><img alt="Get it on Obtainium" src="https://img.shields.io/badge/Obtainium-add%20to%20app-8A2BE2"></a>
  <a href="docs/FDROID.md"><img alt="F-Droid: submission prepared" src="https://img.shields.io/badge/F--Droid-submission%20prepared-lightgrey"></a>
</p>

# QL-Printer

**Print from any Android app to a Brother QL label printer. Locally, in one tap.**
QL-Printer is a free, open-source Android print service and *Share → Print Label* app. It finds your printer on Wi-Fi, crops the shipping label or return QR code out of whatever you share (a return-QR screenshot, a shipping-label PDF, an order page), and prints it at exactly the right size. No cloud, no account, no ads, no tracking.

[Install](#install) · [What it does](#what-it-does) · [Supported printers](#supported-printers) · [FAQ](#faq) · [Build it](#build--test) · [Changelog](releases/RELEASE_NOTES.md)

---

## Why it exists

Brother's QL printers are great: a roll of paper, any label length, no ink. But printing a return label from your phone is a chore: the official app fights you over paper sizes, a full A4 shipping PDF gets shrunk into an unreadable thumbnail, and a QR code screenshot comes out with the status bar and the dimmed background attached.

QL-Printer fixes that. Share the thing, check the preview, press **Print**.

## What it does

| | |
|---|---|
| **Crops the label for you** | A small on-device neural detector plus QR/barcode and layout checks find the shipping label, RMA slip or return QR card inside a page or screenshot (it can even straighten a photo of a label), and crop it cleanly. Ordinary photos and documents stay whole. One-tap chips (*Label · QR code · Full page*) override it. |
| **Fits any roll** | Continuous rolls from 12 mm to 103 mm and 16 Brother die-cut sizes. Labels are 29–250 mm long (auto-fitted to the content, or up to 3 m if you opt in). |
| **Works from everywhere** | The normal Android **Print** dialog (with an optional instant preview) or **Share → Print Label** for PDFs, photos, screenshots, web pages, URLs and selected text. Quick Text makes a label from a few words. |
| **Finds your printer** | Wi-Fi discovery (mDNS plus a LAN sweep), Bluetooth printing, and automatic recovery when your router hands out a new IP address. |
| **Knows the printer's state** | Reads the live roll size, label type and status, and warns about open cover, no paper or jams *before* you print. Re-print the last label in one tap. |
| **Sharp output** | Text stays crisp, photos and QR codes get adaptive halftoning, and 2-colour black/red rolls (DK-22251) are supported. |
| **Private by design** | Everything runs on your phone. About 3 MB, no third-party libraries, no native code, GPLv3. English, German, Spanish, Polish and Russian. Light and dark themes. |

## See it work

Real output of the on-device engine on synthetic demo inputs (random, non-routable barcodes):

![Smart extraction: untrimmed PDF, return-QR screenshot and even a tilted photo become clean labels](docs/smart-extraction-demo.png)

And the app itself on a Pixel 10 Pro (addresses and barcodes replaced with placeholders):

![QL-Printer screenshots: live printer status, share-to-print preview of a parcel photo and of a return QR code](docs/phone-screenshots.png)

## Install

1. **Get the APK.** Download it from [GitHub Releases](https://github.com/czaky/ql-printer/releases/latest) (SHA-256 attached), or track releases with [Obtainium](https://github.com/ImranR98/Obtainium) for automatic updates: [**add QL-Printer to Obtainium**](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fczaky%2Fql-printer), or paste `https://github.com/czaky/ql-printer` into *Add App*. An official F-Droid listing is in preparation (see [docs/FDROID.md](docs/FDROID.md)). Releases use a fixed signing key, so updates install over earlier sideloaded builds.
2. **Open QL-Printer.** It scans your Wi-Fi for Brother QL printers (or tap **Auto-Scan** / **+ By IP**). Run a **Test Print**.
3. **Turn on the print service.** Tap **Print Settings**, or go to Android *Settings → Connected devices → Connection preferences → Printing*, and enable **QL-Printer**.
4. **Print.** Use any app's **Print** menu, or **Share → Print Label**.

**You need:** a Brother QL printer reachable over Wi-Fi/LAN (TCP port 9100) or paired over Bluetooth, and Android 5.0 or newer.

## Supported printers

- **Hardware-tested:** Brother **QL-1110NWB** (continuous rolls and die-cut labels).
- **Supported by the protocol (18 models):** QL-500, QL-550, QL-560, QL-570, QL-580N, QL-600, QL-650TD, QL-700, QL-710W, QL-720NW, QL-800, QL-810W, QL-820NWB, QL-1050, QL-1060N, QL-1100, QL-1110NWB, QL-1115NWB. The encoder is verified byte-for-byte against [`brother_ql`](https://github.com/pklaus/brother_ql).
- **Media:** continuous rolls 12–62 mm (102/103 mm on wide-format models), 16 DK die-cut sizes including square and round, and DK-22251 black/red rolls on QL-800 / 810W / 820NWB.

> **Own a different QL model?** Testers are very welcome. Open a [compatibility report](https://github.com/czaky/ql-printer/issues/new?template=printer_report.md) with your model, what worked and a photo of the result.

## How it compares

| | Brother's stock print plugin | **QL-Printer** |
|---|---|---|
| Roll length | Preset sizes | **Any length**, auto-fitted to the content |
| Untrimmed shipping PDF | Whole page, shrunk | **Label cropped out**, rotated to fill the roll |
| Return-QR screenshot | Includes status bar and dimmed scrim | **Card-only crop** |
| Share-to-Print | Separate companion app | **Built in**, with a live preview in mm or inches |
| Printer status | Limited | **Live roll, cover, jam and empty alerts** |
| Source and size | Closed source | **GPLv3**, about 3 MB, no third-party libraries |
| Photo of a label (bonus) | Printed as-is | **Detected, straightened, backdrop removed** |

For a server-based alternative, see [`brother_ql`](https://github.com/pklaus/brother_ql) and its web UIs. QL-Printer is the phone-native counterpart: no Raspberry Pi in between.

## FAQ

**Does anything leave my phone?** Only traffic to your own printer on your local network. There is no cloud service, account, ad SDK or analytics.

**Do I need a Brother app installed?** No. QL-Printer talks to the printer directly.

**Does it work over Bluetooth?** Yes, for Bluetooth-capable models. Wi-Fi is preferred when both are available.

**What does the neural model do, and is it open?** It only finds label regions. It is a small pure-Java network that runs on the phone; training code, datasets and the format are documented in [docs/QLNET.md](docs/QLNET.md).

**Why GitHub or Obtainium and not Google Play?** It is a hobby project that needs overlay and local-network access; sideloading with signed, checksummed releases keeps it simple. F-Droid is next.

## Under the hood

QL-Printer is deliberately small and dependency-free: the protocol, rasteriser, mDNS, halftoning and the neural runtime are plain Java with a strict boundary between pure logic and Android code, all covered by JVM tests.

- **[Architecture](docs/ARCHITECTURE.md):** module map, the two print pipelines, smart scope detection, halftoning, telemetry fusion.
- **[QLNet neural engine](docs/QLNET.md):** model architecture, INT8 runtime, binary format, datasets and training.
- **[F-Droid notes](docs/FDROID.md):** unsigned reproducible build mode and the fdroiddata recipe.
- **[Contributing](CONTRIBUTING.md):** code layout, CI gates, pull requests.

## Build & test

```bash
# Protocol byte-parity and unit tests (JDK 11+ and Python 3)
bash tools/run_tests.sh

# Full zero-dependency APK build (JDK 11+, Android build-tools 34.0.0, android-35 android.jar)
BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
```

`build.sh` creates a local `keystore.jks` if none exists. Keep your key private: it is excluded by `.gitignore`, and anyone holding it can sign updates that Android will accept for your installed app.

## Credits & license

- [`networxnet/Brother-QL-Printservice-for-Android`](https://github.com/networxnet/Brother-QL-Printservice-for-Android) (GPLv3): the zero-dependency Android Print Service foundation this project grew from.
- [`pklaus/brother_ql`](https://github.com/pklaus/brother_ql) (GPLv3) by Philipp Klaus and contributors: the reference raster-protocol implementation the encoder is tested against.
- [snake-label](https://snake-label.de) by MaxWinterstein: shipping-label workflow inspiration (not affiliated).

Not affiliated with or endorsed by Brother Industries. Copyright (c) 2026 czaky. Licensed under the [GNU General Public License v3.0](LICENSE).
