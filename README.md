# QL-Printer

**Seamless Android Print Service & 1-tap Share-to-Print for Brother QL thermal label printers — every label length, live media detection, smart text/photo halftoning, and zero cloud.**

[![Tests & Build](https://github.com/czaky/ql-printer/actions/workflows/tests.yml/badge.svg)](https://github.com/czaky/ql-printer/actions/workflows/tests.yml)
[![Code Quality](https://github.com/czaky/ql-printer/actions/workflows/code-quality.yml/badge.svg)](https://github.com/czaky/ql-printer/actions/workflows/code-quality.yml)
[![Protocol: brother_ql byte-verified](https://img.shields.io/badge/protocol-brother__ql%20byte--verified-brightgreen)](tools/run_tests.sh)
[![Dependencies: 0](https://img.shields.io/badge/dependencies-0-success)](build.sh)
[![i18n: 5 languages](https://img.shields.io/badge/i18n-EN%20%7C%20DE%20%7C%20ES%20%7C%20PL%20%7C%20RU-informational)](res/xml/locales_config.xml)
[![Android 5.0+](https://img.shields.io/badge/Android-5.0%2B-3DDC84?logo=android&logoColor=white)](AndroidManifest.xml)
[![Release v2.6](https://img.shields.io/badge/release-v2.6-blue)](releases/)
[![License: GPL v3](https://img.shields.io/badge/license-GPLv3-blue.svg)](LICENSE)

[Releases / APKs](releases/) · [Changelog](releases/RELEASE_NOTES.md) · [Contributing](CONTRIBUTING.md)

---

## The problem

Brother's QL label printers are *roll* printers — made for labels of any length.
Android's official **Brother Print Service Plugin** still offers only a rigid list
of paper sizes (62 × 29, 62 × 100, 62 × 1 m …), omits older networked QL models,
shrinks untrimmed A4 shipping PDFs into unreadable miniatures, and provides no direct
Share-to-Print preview with live roll dimensions.

## The solution

**QL-Printer** (`org.qlprint`) is a lightweight, zero-dependency **Android Print Service + Share-to-Print app** (~165 kB APK, zero trackers, zero cloud — talks directly to your printer over Wi-Fi/LAN):

![Architecture](docs/architecture.svg)

## Why QL-Printer?

| | Brother Print Service Plugin | **QL-Printer (`org.qlprint`)** |
|---|---|---|
| Label length on rolls | Fixed list (62 × 29, 62 × 100, 62 × 1 m …) | **Any length**: 29–250 mm selectable (incl. 111/136/168/195 mm), up to 3 m with opt-in |
| Length from document | No — the fixed size dictates | **Yes** — auto-length fits each page to its exact content |
| Share-to-Print & Preview | Separate bloated app | **Built-in `Print Label`**: translucent modal sheet for PDFs, photos, screenshots, webpages, URLs, or selected text with true-aspect preview, physical size rulers, and pinned Print bar |
| Live media detection | Manual / limited | **Automatic** via IPP, HTTP, and raw TCP-9100 status probes (roll width, die-cut format, 2-color Black/Red roll, cover/jam/empty alerts) |
| Untrimmed A4 shipping PDFs | Shrunk to tiny unreadable text | **Auto-crop & multi-label split**: isolates each label block with 2 mm margin and prints 2-up sheets as separate labels |
| Smart graphics & photos | All-or-nothing threshold or fuzzy text | **Symmetric 3-way auto-detection** (`Photo Dither`, `Sharp B/W`, or `16×16` mixed `Auto`) + HDR serpentine Floyd-Steinberg photo dithering with thermal dot-gain compensation |
| Fixed die-cut scaling | Fixed fit only | **`Scaling` (`Fit`, `Fill width`, `Fill height`, `Stretch`)** shown automatically for fixed-size die-cut labels |
| 2-color Black/Red (DK-22251) | Limited | **Automatic** on QL-800 / QL-810W / QL-820NWB |
| Units & Languages | Fixed / limited | **Metric (`mm`) & Imperial (`in`)** auto-detected from system settings; **English, Deutsch, Español, Polski, Русский** |
| Themes & Accessibility | Fixed | **Light & Dark (`DayNight`)** themes, high-contrast preview rulers (dark green in light mode, bright red in dark mode), large-font responsive layout |
| Transparency & size | ~44 MB, closed source | ~165 kB, GPLv3, zero external dependencies, protocol core **byte-verified** against `brother_ql` in CI |

## Key Features

- **Two print paths**: Use the standard **Android System Print Dialog** from any app (Chrome, Gmail, PDF viewers) *or* tap **Share → Print Label** for images, PDFs, webpages, URLs, and selected text (`PROCESS_TEXT`), plus a built-in **Text Label** creator.
- **Zero-setup Auto-Discovery**: Parallel mDNS + `/24` LAN scan finds Brother QL printers automatically and self-heals DHCP IP changes by UUID/hostname.
- **Realistic True-Aspect Preview**: Renders the label paper centered at its exact physical aspect ratio with top width and vertically stacked left length rulers (dark green in light mode, bright red in dark mode) showing fixed die-cut sizes or computed continuous cut lengths, with a pinned **Copies + Print** bar visible without scrolling.
- **Symmetric 3-Way Graphics Engine**: Automatically switches between full **Photo Dither** (percentile auto-contrast + thermal dot-gain gamma + 100%-conserving serpentine Floyd-Steinberg), full **Sharp B/W** (with dim-paper auto-leveling), and region-adaptive **Auto (Text + Photo)** for mixed labels.
- **Fixed-Media Scaling**: When die-cut labels are loaded, choose **Fit** (default), **Fill width**, **Fill height**, or **Stretch** with centered zero-copy clipping inside printable margins.
- **1-Tap Reprint Last**: Re-sends the last printed job straight from the home screen with pre-flight sensor check.
- **Runaway Protection**: Default 250 mm cap per label (extendable up to 3 m via explicit switch) and encoder-level failsafe.
- **Metric / Imperial & 5 Languages**: Automatically follows Android's system measurement unit (`mm` or clean inches like `2.4"` / `3"`) and system language (`en`, `de`, `es`, `pl`, `ru`).

## Install

1. Download the latest APK from [releases/](releases/) (e.g. `QL-Printer_v2.6_code27.apk`) or track updates directly from GitHub Releases with **Obtainium**.
2. Install it on your Android device (Android 5.0+).
3. Open **QL-Printer** — it automatically scans your Wi-Fi for Brother QL printers (or tap **Auto-Scan** / **+ By IP**) and lets you run a **Test** print.
4. Tap **Print Settings** (or Android Settings → Connected devices → Connection preferences → Printing) and enable **QL-Printer**.
5. Print from any app's **Print** menu or use **Share → Print Label**.

Requirements: Brother QL printer reachable over Wi-Fi/LAN (TCP port 9100), Android 5.0+.

## Supported printers

**Tested on real hardware:** Brother QL-1110NWB (continuous rolls & die-cut labels).

**Networked QL models** (per Brother specifications): QL-580N, QL-710W, QL-720NW, QL-810W, QL-820NWB, QL-1060N, QL-1110NWB, QL-1115NWB — continuous rolls 12–62 mm (102/103 mm on wide-format models), 16 DK die-cut sizes, and DK-22251 2-color Black/Red rolls on QL-800/810W/820NWB.

The raster encoder is **byte-for-byte identical** to [`brother_ql`](https://github.com/pklaus/brother_ql), verified on every push by GitHub Actions ([tests.yml](.github/workflows/tests.yml) and [code-quality.yml](.github/workflows/code-quality.yml)).

## Roadmap

- [x] Multi-language UI (English, German, Spanish, Polish, Russian) + Metric/Imperial auto-units
- [x] Direct Share-to-Print (`Print Label`) with true-aspect preview, dimension rulers & pinned Print bar
- [x] Symmetric 3-way halftone detection, HDR thermal photo dithering, fixed-media scaling & DK-22251 2-color support
- [ ] Bluetooth support (SPP/BLE) for non-Wi-Fi QL models
- [ ] Saved templates for recurring labels
- [ ] Community hardware verification on additional QL models

## Building & testing

```bash
# Reference & unit tests (JDK 11+ and Python 3 required):
bash tools/run_tests.sh

# Full APK build (JDK 11+, Android build-tools, android.jar):
BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for the `src/org/qlprint/` code layout and CI details.

## Security note

Keep `keystore.jks` private: anyone holding the signing key can sign updates accepted by Android for your installed app. It is excluded via `.gitignore`; `build.sh` generates a local key if none exists.

## Acknowledgements

- [`networxnet/Brother-QL-Printservice-for-Android`](https://github.com/networxnet/Brother-QL-Printservice-for-Android) (GPLv3) by **networxnet** — the original zero-dependency Android Print Service (`v1.0–v1.9`) upon which `QL-Printer` (`v2.0+`) is built.
- [`pklaus/brother_ql`](https://github.com/pklaus/brother_ql) (GPLv3) by **Philipp Klaus and contributors** — the Python Brother QL raster protocol implementation from which the encoder was derived and against which it is byte-for-byte verified.
- [snake-label](https://snake-label.de) by MaxWinterstein — the shipping-label workflow that originally inspired the project (not affiliated).

## License

Copyright (c) 2026 czaky.  
Based on [Brother-QL-Printservice-for-Android](https://github.com/networxnet/Brother-QL-Printservice-for-Android) — Copyright (c) 2026 networxnet (GPLv3), and derived from [brother_ql](https://github.com/pklaus/brother_ql) — Copyright (c) Philipp Klaus and contributors (GPLv3).

Licensed under the [GNU General Public License v3.0](LICENSE).
