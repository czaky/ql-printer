# Software Design & Architecture

**QL-Printer** (`org.qlprint`) is a self-contained, zero-dependency Android Print Service and Share-to-Print application for Brother QL thermal label printers. It compiles directly with `aapt2`, `javac`, `d8`, `zipalign`, and `apksigner`—without Gradle, third-party JARs, or native `.so` libraries—and runs 100% locally over Wi-Fi/LAN.

![Layered Architecture](architecture-layers.svg)

---

## 1. Architectural Principles

1. **Strict Pure-Java Core Boundary:** All Brother ESC/P raster encoding, 2-color Black+Red packing, adaptive halftoning, perspective/mesh dewarping, neural inference, mDNS DNS-SD packet parsing, and multi-protocol status fusion live in pure Java 8 (`BrotherRaster`, `QlLabelNet`, `QlMdns`) with **zero `android.*` and zero `java.awt.*` imports** (enforced in CI). This allows the entire imaging, neural, and protocol core to execute and be unit-tested directly on a standard desktop JVM in milliseconds.
2. **Zero External Dependencies & Zero Native `.so`:** Everything ships in a single `~3.0 MB` universal APK (`minSdkVersion 21`, `targetSdkVersion 35`)—~260 KB of DEX/resources plus the `2.73 MiB` embedded `QLN8` neural model (`res/raw/ql_label_net.bin`).
3. **Offline LAN-Only Privacy:** No cloud relays, no analytics, no accounts, and no external API keys. Print jobs, camera photos, and shipping labels never leave the local network.
4. **Protocol Byte Parity:** The Brother QL ESC/P raster encoder is verified byte-for-byte against [`brother_ql`](https://github.com/pklaus/brother_ql) across continuous rolls, die-cut labels, and cut modes.
5. **Bounded Streaming Memory:** Full-page integral filters (`normalizeShadowSauvola` and `computePhotoGlyphPins`) use `O(W)` circular row ring buffers (`< 3 MB` and `< 64 KB` respectively) instead of full-frame `long[]` tables, and shared photos are decoded with two-pass `inSampleSize` downsampling (`<= 3600 px`).

---

## 2. Module Map (`org.qlprint`)

### Layer 3 — Pure-Java Core (Zero Android / Zero AWT)

| Class | Responsibility |
|---|---|
| `BrotherRaster` | Public pure-Java facade & value types (`DieCutSpec`, `DetectedMedia`, `IssueInfo`, `TargetGeometry`, `AutoLayoutTransform`, `HalftoneTuning`, `SourceHints`) delegating to the 5 focused pure-Java modules below. |
| `QlProtocol` | 18-model hardware table, 16 DK die-cut specs, media geometry/scaling math, metric/imperial formatting, and Brother ESC/P + `DK-22251` 2-color raster framing (`encode`, `encodeDieCut`, `encodeTwoColor`). |
| `QlTelemetry` | 32-byte Brother status packet decoder, ASN.1 SNMPv1 / IPP / HTTP EWS parsers, specificity-ranked telemetry fusion (`mergeDetectedMedia`), and 22-state hardware LED/issue classifier. |
| `QlSymbology` | 1D barcode and 2D QR/PDF417/MaxiCode symbology detectors, quiet-zone healing, and geometric aspect-ratio estimation. |
| `QlHalftone` | Ring-buffer Sauvola shadow recovery, halo-free morphological unsharp mask, `16×16` adaptive tile halftoning, `7×7` ring-buffer glyph pinning, serpentine Floyd-Steinberg & Atkinson dithering, and 2-color packing. |
| `QlLayout` | Best-fill orientation, multi-label splitting, `SourceHints`-guided container/content classification (`isDigitalUiFrame` vs `isFlatAxisAlignedContent`), Smart Scope selection, per-scope normalized crop-handle math, and `3×3` homography / `9×9` curved mesh rectification. |
| `QlLabelNet` | Pure-Java flat-NHWC two-stage neural label & restoration engine (`QLN8`), native `byte[]` INT8 `1×1` pointwise weights with per-worker dynamic activation quantization for Android ART ARMv8.2 `SDOT` SIMD, and an idle-reclaiming `<= 4`-thread worker pool. See [QLNET.md](QLNET.md). |
| `QlMdns` | Zero-dependency RFC 6762 / 6763 mDNS / DNS-SD query builder and compressed PTR/SRV/TXT/A response parser targeting `_ipp._tcp.local` and `_pdl-datastream._tcp.local` on UDP `:5353`, filtering out VPN and cellular interfaces. |

### Layer 2 — Android Adaptation, Transport & Persistence

| Class | Responsibility |
|---|---|
| `Rasterizer` | Bridges Android `Bitmap`, `PdfRenderer.Page`, and `StaticLayout` text rendering into `BrotherRaster` and `QlLabelNet`. Orchestrates `Smart Auto` scope inspection, camera sticker rectification (`rectifyCameraStickerBitmap`), 2-up/cut-line multi-label splitting, best-fill auto-orientation, physical printable-zone placement, and WYSIWYG preview unpacking. |
| `LanDiscovery` | Concurrent Wi-Fi + bonded Classic Bluetooth discovery combining multicast/unicast `QlMdns`, a bounded `invokeAll` `/24` TCP `:9100` subnet sweep, `QlBluetooth` bonded device merging, and pre-flight DHCP self-healing + transport failover (`preflightAndHeal`). |
| `QlTransport` | Unified multi-transport coordinator (`Wi-Fi > Bluetooth`) probing configured endpoints on each deduplicated printer (`probeBestLive`) and performing automatic Wi-Fi-to-Bluetooth print failover (`sendWithFailover`). |
| `QlBluetooth` | Classic Bluetooth RFCOMM SPP (`00001101-0000-1000-8000-00805F9B34FB`) transport for `QL-820NWB` / `QL-1110NWB` printers with API 31+ `BLUETOOTH_CONNECT` permission guarding, 32-byte `ESC i S` status queries, and raw ESC/P streaming. |
| `QlNet` | Socket transport for Raw TCP `:9100` (`send`, `queryStatus`, `probe`), IPP `:631` (`HttpURLConnection` POST `application/ipp`), connected UDP SNMPv1 `:161` (`querySnmpStatus`), HTTP EWS `:80` (`queryHttpStatus`), and 4-port health diagnostics. |
| `PrinterStore` | Persistent multi-printer registry (`SharedPreferences` + `org.json`) and crash-safe `android.util.AtomicFile` storage for the 1-tap `Reprint Last` print stream (`<= 8 MB`). |
| `CrashLog` | Thread-safe on-device diagnostic and uncaught-exception logger with UTF-8 I/O, idempotent handler installation, and automatic `256 KB` `.old` file rotation. |

### Layer 1 — Android OS Integration & UI

| Class | Responsibility |
|---|---|
| `QlPrintService` | Android `PrintService` implementation. Publishes live `PrinterCapabilitiesInfo` synced from loaded media, enforces Android's main-thread `PrintJob` contract, spools PDFs, and implements the 3-tier preview handoff (overlay → notification → direct print). |
| `PrintActionReceiver` | Non-exported `BroadcastReceiver` handling `Print Now` and `Dismiss` actions on pending `QlPrintService` preview notifications. |
| `SharePrintActivity` | Universal translucent modal sheet (`Print Label`) supporting `ACTION_SEND`, `ACTION_SEND_MULTIPLE`, `ACTION_VIEW`, `ACTION_PROCESS_TEXT`, Quick Text composition, offscreen `WebView` webpage capture, Smart Scope chips, and live preview updates. |
| `SettingsActivity` | Launcher & management screen with live printer telemetry card, 22-state LED status pill, port health matrix, `Reprint Last Label` panel, Auto-Scan / Add-by-IP / Test Print controls, and global print defaults. |
| `AddPrinterActivity` | Android Print Service configuration activity (`START_PRINT_SERVICE_CONFIG_ACTIVITY`) for adding printers directly from the system print dialog. |
| `PrintOptionsActivity` | Per-job advanced options activity launched from the system print dialog (scope, crop, graphics mode, darkness, gamma, cut mode, fit mode, rotation). |
| `LabelPreviewView` | Custom `View` rendering the physical thermal paper at its true millimeter aspect ratio, dashed continuous-roll cut indicators, and zero-allocation horizontal/vertically-stacked dimension rulers (dark green in light mode, bright red in dark mode). |
| `UiHelper` | Responsive `DayNight` UI builders, `TypedValue.applyDimension` dp scaling, large-font adaptive stacking, ICU `LocaleData` Metric/Imperial auto-detection, and localized error/LED formatting. |

---

## 3. Dual Print Execution Pipelines

### A. Android System Print Service (`QlPrintService`)
Android requires all `PrintJob`, `PrintDocument`, and `PrinterDiscoverySession` calls to execute on the **main thread**, while PDF rasterization and network I/O run on dedicated single-thread executors (`executor` and `discoveryExecutor`):

1. **Live Media Capabilities:** `PrinterDiscoverySession` queries `LanDiscovery` and builds `PrinterCapabilitiesInfo` dynamically from the printer's loaded roll or die-cut cassette (offering continuous lengths from `29 mm` to `250 mm`, or up to `3 m` when runaway protection is explicitly relaxed, formatted in system metric or imperial units).
2. **Spool & 3-Tier Preview Handoff:** When `Preview before printing` is enabled, `QlPrintService` copies the incoming `ParcelFileDescriptor` to a temporary PDF and hands a token to `SharePrintActivity`:
   - **Tier 1 (Zero-tap Popup):** If `SYSTEM_ALERT_WINDOW` is granted (or API `< 29`), launches `SharePrintActivity` immediately with a `650 ms` handshake watchdog.
   - **Tier 2 (High-Priority Notification):** If the OS blocks background activity launch (or overlay permission is off), posts a high-priority notification with `Preview` and `Print Now` actions routed via `PrintActionReceiver` using monotonic notification IDs.
   - **Tier 3 (Direct Print Fallback):** If both overlay and notifications are unavailable, renders and prints directly on `executor`.
3. **Cancellation & Cleanup:** `onRequestCancelPrintJob` removes matching entries from `PENDING_JOBS`, dismisses active notifications, and deletes spooled PDFs.

### B. 1-Tap Share-to-Print (`SharePrintActivity`)
1. **Input Classification:** Inspects intent action, `ContentResolver.getType()`, and `MimeTypeMap` to route PDFs, single/multiple images, URLs (`Patterns.WEB_URL`), selected text (`PROCESS_TEXT`), or Quick Text.
2. **EXIF, Provenance & Bounds-Safe Decoding:** All shared images are cached locally, inspected for zero-permission provenance (`SourceHints`: camera EXIF tags, share referrer package via `getReferrer()`, `OpenableColumns.DISPLAY_NAME`, MIME type, and display-size match), and decoded via `decodeBitmapExifAware` (two-pass `inJustDecodeBounds` + power-of-2 `inSampleSize` capping max dimension to `<= 3600 px`, plus full EXIF rotation/flip/transpose/transverse handling).
3. **Hardened Webpage Capture:** Shared URLs render in an offscreen `WebView` with `setAllowFileAccess(false)` and `setAllowContentAccess(false)` (or switch to Title/URL text mode with one tap).
4. **Race-Free Preview Updates:** `rebuildPreviewAsync()` stamps every render task with a monotonic `AtomicInteger previewSeq`. Stale background renders abort and recycle their bitmaps before touching the UI thread. `onDestroy()` guards temp-file cleanup and job cancellation with `isFinishing()` so configuration changes never drop an active job.

---

## 4. Unified Smart Scope & Extraction Pipeline

`Rasterizer.inspectScopes`, `detectCrop`, `detectMultiCrops`, and `renderBitmapWithCrop` run **one unified pipeline** for all inputs (PDFs, camera photos, screenshots, and webpages). Instead of splitting into separate screenshot vs. photo code paths, provenance metadata (`BrotherRaster.SourceHints`: camera EXIF, share referrer package, filename, MIME, screen-size match, or PDF/WebView origin) acts as an advisory prior alongside pixel checks—separating **outer container provenance** (`isDigitalUiFrame`) from **inner label content geometry** (`isFlatAxisAlignedContent`) so screenshots of normal photos stay whole and screenshots of tilted/curled parcel photos still receive full 3D rectification:

```
Input (PDF / Photo / Screenshot / Webpage) + SourceHints
  1. Single-Pass Candidate Discovery
       ├── Detect framed borders (detectFramedLabels, rejecting thick dark UI slabs)
       ├── Run QlLabelNet (QLN8) once in CROP_HYBRID, refine & score with SourceHints
       ├── Arbitrate uniformly: prefer neural box when camera origin or non-flat
       │     geometry (3D quad/mesh, skew >= 3.5°, non-flat crop pixels); otherwise
       │     prefer exact framed border (attaching overlapping neural hints)
       └── Fall back to symbology anchors (detectAnchoredLabels) / cut-line blocks
  2. Container-Aware Refinement & Smart Scope
       ├── isDigitalUiFrame (screenshot/webpage hint or flat UI fallback; false if camera EXIF):
       │     • Snap inside white modal/viewport cards (refineDigitalCardCrop)
       │     • Strip floating Android volume-slider OSD only when mayHavePhoneOsd()
       │     • Reject non-label UI cards lacking barcodes & neural overlap
       ├── Dark-backdrop sticker snap when perimeter is dark paper/cardboard
       └── shouldKeepFullPhotoInSmartAuto (checks full frame + center viewport for
             screenshots of photos inside gallery/chat bars) → keep non-label photos whole
  3. Content-Level Geometry & Tone (evaluated on the detected label crop itself)
       ├── isFlatAxisAlignedContent == true (flat UI card / vector PDF, no camera EXIF):
       │     • Lock skew strictly to 0.0° (no 3D homography, mesh warp, or Sauvola drift)
       └── isFlatAxisAlignedContent == false (camera EXIF, tilted scan, or screenshot of a
             tilted/curled parcel photo):
             • 3D homography (solveHomography3x3) or 9×9 scanline mesh dewarp
             • Lossless residual fine deskew & connected-paper exterior backdrop trim
             • Neural-gated Sauvola shadow recovery + halo-free 3×3 unsharp
  4. Orientation, Aspect Recovery & Packing
       └── detectDistortedLabelTransform / resolveCustomCropTransform (recovers sideways &
             squeezed Amazon labels both before and after manual crop edits) → halftone → ESC/P
```

On multi-label sheets (2-up landscape half-sheets, combined shipping label + RMA return slip, or dashed scissors cut lines), `detectMultiCrops` isolates each label, heals clipped barcode quiet zones (`enforceBarcodeQuietZoneUnion`), suppresses nested inner boxes (`suppressContainedBoxes`) while keeping neural hints in lockstep, and prints each label sequentially.

---

## 5. Symmetric 3-Way Graphics & `DK-22251` Two-Color Engine

Every rasterized page passes through one of three graphics modes:

- **`Sharp B/W` (`HALFTONE_SHARP`):** Auto-levels dim camera paper (`autoLevelPaper`) to pure `255` white and thresholds cleanly for razor-sharp 1D/2D barcodes and small text.
- **`Photo Dither` (`HALFTONE_DITHER`):** Percentile contrast stretch (`enhancePhotoTone`), thermal dot-gain gamma LUT (`HalftoneTuning`), and 100% error-conserving serpentine Floyd-Steinberg diffusion (`ditherPhotoSerpentine`).
- **`Auto (Text + Photo)` (`HALFTONE_AUTO`):**
  1. `classifyAdaptiveTiles` partitions the canvas into `16×16` tiles (`TILE_SHARP` vs `TILE_PHOTO`). Pure black-on-white barcodes and text stay binary sharp; continuous-tone photos and shaded UI fills (such as dark-mode headers or colored chat bubbles) stay unified in `TILE_PHOTO` to avoid blocky `16×16` seams.
  2. `computePhotoGlyphPins` scans a `7×7` local mean over a streaming 9-row ring buffer (`< 64 KB` RAM) to pin high-contrast white-on-dark and black-on-pastel glyphs inside `TILE_PHOTO` regions so error diffusion never blurs embedded text or bleeds onto adjacent white paper.
- **`DK-22251` Two-Color Black + Red (`packTwoColor`):** On QL-800 / QL-810W / QL-820NWB with a detected `DK-22251` roll, separates saturated red pixels in HSV space into a dedicated red raster plane (`0x77 0x02`) interleaved with the black plane (`0x77 0x01`) and sets bit 0 of the `ESC i K` expanded-mode command.

---

## 6. Multi-Protocol Discovery, Fused Telemetry & Self-Healing

### Zero-Configuration Discovery (`LanDiscovery` + `QlMdns`)
- **Cold Start / Force Scan:** Runs multicast/unicast `QlMdns` (`224.0.0.251:5353`, filtering out `tun*`/`rmnet*`/`ccmni*`/`pdp*` interfaces) **in parallel** with an 85-thread `invokeAll` `/24` TCP `:9100` sweep across active Wi-Fi/LAN subnets, verifying open hosts via unicast mDNS and IPP/HTTP sensors.
- **DHCP Self-Healing:** Printers are keyed by stable hardware UUID. Before printing, `preflightAndHeal` probes the saved IP; if unreachable, it sweeps the LAN, updates the IP for the matching UUID without redirecting to a different printer, and preserves user nicknames and manual media overrides.

### Specificity-Ranked Telemetry Fusion (`BrotherRaster.mergeDetectedMedia`)
Brother QL printers expose telemetry across four protocols with different strengths:

| Protocol | Port | Role |
|---|---|---|
| **IPP 1.1** (`Get-Printer-Attributes`) | TCP `:631` | Rich metadata: firmware version, uptime, queued jobs, UUID, model, media name. |
| **SNMPv1** (OID `1.3.6.1.4.1.2435.3.3.9.1.6.1.0`) | UDP `:161` | Authoritative 32-byte hardware status registers in `~3 ms` even while TCP `:9100` is busy or errored. |
| **HTTP EWS** (Embedded Web Server) | TCP `:80` | Multilingual fallback for model, media dimensions, and `moniError` status. |
| **Raw TCP (`ESC i S`)** | TCP `:9100` | Direct 32-byte hardware status frame fallback when IPP/SNMP are unavailable. |

`mergeDetectedMedia` fuses IPP metadata with authoritative 32-byte hardware registers using an issue specificity rank (`specific hardware fault > generic error > printing > ready`), mapping the result to a canonical **22-state LED & issue classifier** (Ready, Printing, Cover Open, No Media, Cutter Jam, Feed Error, Cooling Down, Wrong Media, Offline, etc.).

---

## 7. Build Pipeline & CI Verification

The build script ([`build.sh`](../build.sh)) compiles the APK directly with Android SDK tools:

```
res/ ──► aapt2 compile ──► aapt2 link (base.apk + R.java)
src/ + R.java ──► javac (-source 8 -target 8) ──► d8 (classes.dex)
base.apk + classes.dex ──► zipalign ──► apksigner ──► QL-Printer.apk
```

Continuous integration enforces:
- **Zero-Android / Zero-AWT Guard** on `BrotherRaster.java`, `QlLabelNet.java`, and `QlMdns.java`.
- **Strict Compiler Gate:** `javac -Xlint:all,-deprecation,-options -Werror` with zero warnings across `src/`, `tests/`, and `tools/`.
- **XML & SVG Well-Formedness + 5-Language Parity:** `TestTranslationsAndFit` verifies 100% key parity, format-specifier matching, and concise button character budgets across `en`, `de`, `es`, `pl`, and `ru`.
- **Byte-for-Byte Protocol & Unit Suites:** `TestEncode` (against Python `brother_ql`), `TestRotate`, `TestBlocks`, `TestStatus`, `TestMdns`, `TestDitherAndCut`, `TestAdaptiveAndRed`, and `TestLabelNet`.
