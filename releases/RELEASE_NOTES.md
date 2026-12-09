# Release Notes — QL-Printer

Archived APKs are stored under `releases/QL-Printer_v<Version>_code<Build>.apk`.
`QL-Printer.apk` in the repository root is always a copy of the latest build.

---

## v3.8.2 (Build 71) — 2026-12-09
- **Fix Squeezed QR / MaxiCode Scope Aspect Recovery & Rotation (`QlSymbology` / `QlLayout`):**
  - Prioritized the ISO/IEC 16023 11-run 3-ring white-center MaxiCode bullseye detector ahead of the generic 5-run black-center fallback, with separate dark-ring and white-gap uniformity checks and 5-band 45° ring verification (and hardened the 5-run fallback to an 8-point octant check), preventing surrounding MaxiCode hexagonal dots on full-resolution tight QR crops from hijacking the aspect estimate
  - Updated `QlLayout.detectDistortedLabelTransform` to compute rotation from the un-distorted dimensions (`w × h·rawGeomFix`) on minimal-text / zero-text symbology crops, so tight MaxiCode crops on sideways squeezed labels rotate `90°` and recover full circular proportions (`~1.9×`) while wide-squeezed square QRs stay upright (`0°`)
  - Verified on both real Amazon UPS screenshots in both `QR code` and `Label` scopes across `62 mm` continuous roll and `103×164 mm` die-cut media, and added regression tests in `TestRotate`

## v3.8.1 (Build 70) — 2026-12-09
- **Fix Sideways + Squeezed Amazon UPS Label Screenshot Recovery (`QlSymbology` / `QlLayout`):**
  - Added an ISO/IEC 16023 3-ring white-center MaxiCode bullseye/ellipse scanner (`11` symmetric alternating runs + 45° diagonal ring verification) to `QlSymbology.estimateGeometricAspectFix` so real UPS MaxiCode bullseyes recover exact aspect ratio (`~1.74×`) and `90°` auto-rotation
  - Added `condensedSidewaysStretch` handling in `QlLayout.detectDistortedLabelTransform` for condensed-font sideways squeezed barcode labels without a MaxiCode (`p60 <= 1.05`, strong vertical text + 1D/2D barcode + `corr >= 1.35`)
  - Verified on the real Amazon mobile WebView screenshot (`1200×1512` dashed UPS label on both `62 mm` continuous rolls and `103×164 mm` die-cut labels) and added regression tests in `TestRotate`

## v3.8.0 (Build 69) — 2026-12-09
- **Unified Single-Path Extraction & Rendering Pipeline (`BrotherRaster.SourceHints` / `QlLayout` / `Rasterizer` / `SharePrintActivity`):**
  - Replaced the separate screenshot vs. camera-photo branches in `Rasterizer.detectCrop` / `detectMultiCrops` with a single-pass candidate discovery and unified arbitration pipeline guided by zero-permission ingest provenance (`SourceHints`: camera EXIF tags, share referrer package via `getReferrer()`, `OpenableColumns.DISPLAY_NAME`, MIME type, screen-size match, and PDF/WebView/Text origin)
  - Separated **outer container provenance** (`isDigitalUiFrame`: modal scrim snapping, UI card filtering, and `mayHavePhoneOsd()`-gated volume-slider exclusion) from **inner label content geometry** (`isFlatAxisAlignedContent` evaluated on the detected label crop itself), so screenshots of normal photos stay whole (checking the central viewport inside gallery/chat bars), screenshots of tilted/curled parcel photos still get full 3D rectification + Sauvola, and camera photos with EXIF never skip camera rectification or trip phone-OSD rules
  - Updated `docs/ARCHITECTURE.md` and `docs/QLNET.md` to document the unified pipeline and added `SourceHints` + screenshot-of-photo regression tests in `TestLabelNet`

## v3.7.11 (Build 68) — 2026-12-09
- **Restore Aspect Recovery & Auto-Rotation for Sideways/Squeezed Label Screenshots (`QlLayout` / `BrotherRaster` / `Rasterizer`):**
  - Added pure-Java `QlLayout.resolveCustomCropTransform` and re-enabled distortion recovery on manual crops (`renderBitmapCustomCrop` / `renderPageCustomCrop`) so cropping down to a sideways or aspect-squeezed Amazon shipping label restores both `90°` auto-rotation and aspect ratio — while still keeping orientation locked and stretch-free for ordinary photos, dark lockscreens, and near-square QR card nudges
  - Fixed `QlLayout.detectFramedLabels` clustering thick dark-mode phone UI bars (`> 16 px` tall) into fake border lines that previously shadowed `QlLabelNet` and inner dashed shipping labels
  - Relaxed the white-paper Guard 1 threshold in `detectDistortedLabelTransform` only when a real 1D/2D barcode is present (up to `65%` dark chrome / `25%` bright paper) and removed the coarse `720 px` `SCOPE_FULL_PAGE` barcode pre-gate so thin squeezed barcodes aren't aliased away
  - Added regression tests in `TestRotate` covering manual crops of sideways/squeezed and unstretched UPS labels, dark-chrome screenshots, lockscreens, photos, and near-square QR cards

## v3.7.10 (Build 67) — 2026-12-08
- **F-Droid readiness:** `build.sh` gains an `UNSIGNED=1` mode that stops after `zipalign` (`build/aligned.apk`) so external packagers can sign; two builds are byte-identical (deterministic packaging)
- **Store metadata:** added `fastlane/metadata/android/` (en-US, de-DE, es-ES, pl-PL, ru-RU titles, descriptions and changelog) and a draft `fdroid/org.qlprint.yml` with submission notes in `docs/FDROID.md`
- **CI / releases:** tagged builds now sign with the project key from GitHub secrets (refusing to publish otherwise), and the GitHub Release body is taken from this file; the Code Quality gate compiles tests/tools on the plain JDK
- **README:** Obtainium one-tap install link and manual steps

## v3.7.9 (Build 66) — 2026-12-08
- **Thread-safety (`SharePrintActivity` / `SettingsActivity`):** print and preview workers now render from an immutable UI-thread snapshot of all options, crops, rotations, checked items and cached files instead of reading live activity fields; the selected preview index is only written on the UI thread; the Settings printer-selection race (worker writing `selectedPrinterId`) is gone via a side-effect-free `peekActivePrinter()`
- **Bluetooth (`QlBluetooth`):** RFCOMM connects now have a 4 s (status) / 8 s (print) watchdog so an unreachable printer can no longer hang the worker; discovery is cancelled before connecting; the discovery receiver is registered `RECEIVER_NOT_EXPORTED`
- **Security / robustness:** shared files copied to cache are capped at 256 MB (partial file deleted on failure); `WebView.enableSlowWholeDocumentDraw()` is only called when a webpage is actually loaded; locale-safe `toLowerCase(Locale.US)` for MIME types
- **Crop drag smoothness (`LabelPreviewView`):** system-gesture exclusion rects are cached and only re-registered when the band actually moves (quantized while dragging), and per-frame temporary arrays were removed — fewer allocations and binder calls per touch frame
- **Cleanup:** removed ~300 lines of dead code (unused `Rasterizer` overloads/`getLabelNet`, `QlBluetooth` wrappers, hidden page-cycle chip, write-only slider value views, unused crop-view fields, redundant API-level checks, redundant `QlPrintService` branch), unused imports in 12 files, and 20 unused strings from all five locales
- **Accessibility / i18n:** Back button, Copies −/+ buttons and the permission-guide illustration rows are now localized and properly labelled (en/de/es/pl/ru)

## v3.7.8 (Build 65) — 2026-12-07
- **Linear, Non-Accelerating Edge-Pull Zoom-Out (`QlLayout` / `LabelPreviewView`):**
  - Added pure-Java `QlLayout.computeLinearEdgePullDelta` requiring outward pull past an `8 dp` deadzone from the grab/ratchet anchor inside the `38 dp` outer edge band, ramping linearly from `0` to `125 dp/s` (eliminating the premature bottom-handle trigger, `95 dp/s` step jump, and quadratic `d²` surge to `375 dp/s`)
  - Subtracted active outward finger velocity during edge-zone entry so direct dragging seamlessly hands off to continuous hold without a velocity surge, and damped `1 / zoom` feedback (`zoom^0.72` + `tau = 0.24 s` zoom-out) so outward expansion feels steady and predictable from high zoom down to `1.0×`

## v3.7.7 (Build 64) — 2026-12-07
- **Preview-Preserving Isotropic 4-Way Crop Drag (`QlLayout` / `LabelPreviewView`):**
  - Added `QlLayout.computePreviewPreservingCropZoom` (`1.0×–32.0×`) so clicking any crop handle makes a small QR code or detail only slightly smaller (~82% of its resting preview size) with a comfortable 4-side page-context halo, rather than dramatically shrinking it
  - Replaced directional clamping with symmetric `24 dp` outer margins, adaptive `48 dp` 4-side comfort framing, and `52%` 4-way overscroll so corner and edge QR codes center cleanly and feel identical in all 4 directions (Left, Right, Up, Down)
  - Added 60-fps isotropic 4-edge continuous auto-expand (`46 dp` edge zone, `95–375 dp/s` physical speed) and damped exponential camera catch-up (`tau = 0.20 s` zooming out; `tau = 1.15 s` during fast inward sweeps, `0.34 s` when slowing) so outward drags smoothly zoom the page out behind your finger without repeated lift-and-drag clutching
  - Added a `150 ms` zero-jump cubic ease-out enter glide starting from `handleRect` and an automatic unobstructed opposite-corner zoomed detail callout (`138 dp`) when sweeping onto tiny crops or thin strips

## v3.7.6 (Build 63) — 2026-12-07
- **Adaptive "Halfway" Crop Zoom, Outward L-Brackets & Whole-Box Pan (`QlLayout` / `LabelPreviewView`):**
  - Added `QlLayout.computeAdaptiveCropZoom` (geometric-mean context zoom `1.0×–3.4×`) and finger-anchored framing in `LabelPreviewView` so dragging a handle on a small QR code inside a large page keeps the QR ~40–50% of the preview card with 2.5×–3.4× finer drag precision, and smoothly auto-zooms out / edge-pans as you expand outward toward the full page
  - Offset corner L-brackets `2 dp` outward from the cut line, added full-card dashed alignment hairlines along active dragged edges (zero finger occlusion), and added interior whole-box panning (`CROP_HANDLE_MOVE`)
- **Pixel 10 / Android Gesture-Nav Edge Protection (`LabelPreviewView`):**
  - Added API 29+ `setSystemGestureExclusionRects` (`188 dp` vertical band strictly under Android's `200 dp` WindowManager quota) on both `LabelPreviewView` and the window root view (covering the outer card margin to the physical screen edge) plus `26 dp` inner drag margins so dragging left/right crop handles never triggers Android System Back / app switching
- **Core Module Public Visibility (`QlLayout` / `QlHalftone` / `QlProtocol` / `QlTelemetry` / `QlSymbology`):**
  - Promoted the 5 pure-Java domain modules to `public final class` (matching `QlLabelNet` and `QlBarcodeGen`) so new APIs are called directly on their module rather than adding forwarding wrappers to `BrotherRaster.java`

## v3.7.5 (Build 62) — 2026-12-07
- **Dead-Zone-Calibrated Thermal Preview & Photo Print Curve (`QlHalftone` / `BrotherRaster`):**
  - Updated `QlHalftone.thermalPreviewTone` with the empirically measured `f0 = 0.27` 300-dpi pinhole-fusion dead-zone (`fw <= 0.27 -> 0`, `p = 1.70, k = 0.60`, `1.5%` RMSE across all 3 physical QL-1110NWB prints) so extreme dark settings like `0.55` gamma accurately crush to solid black in the preview instead of showing false OLED gray detail
  - Updated `HalftoneTuning` with the closed-form dead-zone-aware inverse so default `1.55` gamma keeps dark shadows safely above the `27%` pinhole-fusion cliff (`42%` breathable white pores) for clear, lifelike printed photos
- **Auto-Detect Buffered Print Commencement After Clearing a Printer Fault (`QlProtocol` / `QlTransport` / `SharePrintActivity` / `QlPrintService`):**
  - Added pure-Java `QlProtocol.evaluateBufferedPrintRecovery` (exposed on `BrotherRaster`) and passive `QlTransport.probePassiveLive` (SNMP/IPP/HTTP only, never writing `ESC @` to `:9100` while a job is buffered in printer RAM)
  - When a print job is already buffered in the printer and pauses on a recoverable fault (e.g. `Feed error`, `Cover open`, `End of media`), `SharePrintActivity` now polls live status every `500 ms`; as soon as you clear the fault on the printer and the buffered print commences cleanly (`PRINTING` for `>= 2.0 s` or `PRINTING -> clean IDLE`), it marks the pending `PrintService` job complete and automatically closes the Share Print dialog
  - Upgraded direct `QlPrintService` background jobs to use Android's native `PrintJob.block(reason)` during recoverable printer faults and automatically unblock + `job.complete()` once the fault clears and printing commences

## v3.7.4 (Build 61) — 2026-12-07
- **Empirically Calibrated Thermal Photo Engine & WYSIWYG Preview (`BrotherRaster` / `QlHalftone` / `LabelPreviewView`):**
  - Calibrated the forward physical direct-thermal S-curve `T(fw) = fw^2 / (fw^2 + (1.10 * (1 - fw))^2)` from real QL-1110NWB DK-paper prints at `0.55` and `2.60` gamma (`2.8%` RMSE across all 14 measured tone percentiles) and applied it in `QlHalftone.downsamplePreviewArgb` across all label sizes (preserving exact `0xFFD32F2F` on 2-color DK-22251 red regions) so the preview matches real printed paper tone
  - Replaced the single power-law photo curve in `HalftoneTuning` with the closed-form inverse thermal S-curve blended with the `Photo gamma` slider (`0.55–2.60`), lifting deep shadows above the dot-fusion cliff while keeping facial highlights out of the isolated-dot under-heating dead zone
  - Added Pappas–Neuhoff causal-neighbor dot-gain & cold-dot compensation in `QlHalftone.ditherPhotoSerpentine` so dark shadows form breathable `2×1`/`2×2` white micro-pores instead of clogging solid black while subtle highlights retain smooth dot gradation
- **Post-Send `"Printing…"` Verification & Immediate Status Refresh (`QlTransport` / `QlBluetooth` / `SettingsActivity` / `SharePrintActivity`):**
  - After sending a job over Wi-Fi, `QlTransport` now passively polls SNMP (`:161`) / IPP (`:631`) / HTTP (`:80`) (never touching `:9100`) to confirm the printer entered `Printing` and runs cleanly for `~2.4 s` (or finishes cleanly with a post-cut jam check) before closing the dialog, surfacing `Feed error`, `Cutter jam`, `End of media`, or `Cover open` directly inside `SharePrintActivity` without closing or failing over to Bluetooth on a physical paper fault
  - Added unsolicited 32-byte RFCOMM status monitoring in `QlBluetooth.send` with the same acceptance/fault guarantees
  - Triggered immediate `0 ms` live printer status refresh in `SettingsActivity.onResume` and `SharePrintActivity.onResume` so opening the app never displays stale cached `"READY"` for 5 seconds

## v3.7.3 (Build 60) — 2026-12-07
- **Moiré-Free Dithered Preview Downsampling (`QlHalftone` / `BrotherRaster` / `LabelPreviewView`):**
  - Added pure-Java `QlHalftone.downsamplePreviewArgb` (separable `[1, 2, 1] / 4` binomial pre-filter with exact Nyquist checkerboard null `H(π) = 0` followed by continuous box-area resampling) to eliminate GPU fractional-scale Moiré crosshatching on 1-bit Floyd-Steinberg dithered previews while keeping 1D barcodes and 2-color Red+Black previews crisp
  - Wired an integer pixel-aligned display bitmap cache into `LabelPreviewView` so `onDraw` renders `1:1` with zero GPU resampling
- **Remove Shrink Warning Banner & Favor QR Code in Smart Auto (`QlLayout` / `Rasterizer` / `SharePrintActivity`):**
  - Removed the `"Scaled to XX% on … — small barcodes may be hard to scan"` warning banner (`warningPill`) from `SharePrintActivity`
  - Added `QlLayout.isQrDominantPrint`, `QlLayout.wouldHeavilyShrinkLabel`, and 6-argument `QlLayout.recommendSmartScope` so shrink/small-medium and QR dominance solely guide the default Smart Auto selection among `Label`, `QR code`, and `Page` (favoring `QR code` on QR-dominant prints or wide labels containing a QR code on narrow media)

## v3.7.2 (Build 59) — 2026-12-07
- **Stop Raw TCP `:9100` Probes on Non-Brother Printers (`QlNet` / `LanDiscovery`):**
  - Added read-only `QlNet.detectMediaPassive` (SNMP `:161`, IPP `:631`, HTTP `:80` only — zero bytes ever written to TCP `:9100`) for `LanDiscovery.scanSubnet` and manual IP discovery, and guarded `detectMedia`'s raw `:9100` fallback so non-Brother JetDirect printers (e.g. HP LaserJet P2055dn) on the same LAN can never print blank pages during scanning
- **Android UI & Dialog Navigation Conventions (`UiHelper` / `SettingsActivity` / `AddPrinterActivity` / `PrintOptionsActivity`):**
  - Converted `Permissions` into a full-screen Android Settings sub-screen with an edge-to-edge top-left `←` Back arrow (`UiHelper.subScreenHeaderBar`, no bottom `"Done"` button) and always-visible `1. Android Print Service` entry (`1..4` across all 5 locales) linking directly to Android Print Service settings
  - Added top-left `←` Back arrows to `AddPrinterActivity` and `PrintOptionsActivity`, and fixed `Configure Printer` dialog to use standard `Save` / `Cancel` buttons (moving `Set Default` and `Remove` out of `NegativeButton`)
- **Native In-App System Permission Pop-Ups & Full Classic/BLE Bluetooth Discovery (`UiHelper` / `QlBluetooth` / `LanDiscovery`):**
  - Trigger Android's native `Activity.requestPermissions` pop-ups directly for **Nearby Devices** and **Notifications** (plus `BluetoothAdapter.ACTION_REQUEST_ENABLE` when Bluetooth is off), auto-syncing `BLUETOOTH_SCAN` when `BLUETOOTH_CONNECT` is already granted under Android's *Nearby devices* group
  - Added `BluetoothDevice.ACTION_NAME_CHANGED` (Classic Remote Name Request), `SCAN_MODE_LOW_LATENCY` BLE scanning, `5.5–6.5 s` full inquiry window, and automatic background Bluetooth discovery for `*NWB*` printers missing a Bluetooth endpoint

## v3.7.1 (Build 58) — 2026-12-07
- **Continuous Sliders (`SeekBar`) & Full-Range Live Preview for Darkness, Photo Gamma, and Photo Crispness (`QlHalftone` / `Rasterizer` / `UiHelper` / `SharePrintActivity` / `SettingsActivity` / `PrintOptionsActivity`):**
  - Replaced the `[-16, +16]` clamped darkness offset in `QlHalftone.enhancePhotoTone` with a full-range continuous highlight-safe exposure LUT across `10%–95%` (eliminating the `10%–45%` dead zone while staying bit-identical at default `70%`), widened `Photo gamma` to `0.55–2.60` (centered at `1.55`), and applied custom gamma curves to intermediate gray tones in `HALFTONE_AUTO` sharp mode
  - Enabled GPU trilinear mipmaps (`setHasMipMap(true)`) on `Rasterizer.previewBitmap` so 1-bit dithered dot density changes render cleanly and accurately on screen without Moiré aliasing
  - Converted `Darkness`, `Photo gamma`, and `Photo crispness` from stepper buttons to smooth continuous `SeekBar` sliders (`UiHelper.sliderRow`) with debounced live preview updates while dragging in `SharePrintActivity`, verified by new monotonicity unit tests in `TestAdaptiveAndRed`
- **Bluetooth (`Nearby Devices`) Permission, Active Classic + BLE Discovery & Connection Display (`AndroidManifest` / `QlBluetooth` / `LanDiscovery` / `PrinterStore` / `UiHelper` / `SettingsActivity`):**
  - Added `BLUETOOTH_SCAN` (`neverForLocation`) + `BLUETOOTH_ADMIN` (`maxSdkVersion=30`) and active concurrent Classic BR/EDR (`startDiscovery`) + BLE (`BluetoothLeScanner`) discovery so unpaired nearby `QL-820NWB` / `QL-1110NWB` printers are automatically discovered and displayed next to the printer's current IP (`192.168.x.x • BT: QL-1110NWB...`)
  - Added `3. Bluetooth (Nearby Devices)` to the `Permissions` dialog across all 5 locales with 1-tap `Allow Bluetooth` / `Bluetooth Settings`
- **Inactive-Only Print Service Controls & Consistent Button Styling (`UiHelper` / `SettingsActivity`):**
  - Restored `Android Print Service` with the `Print Settings` enable button inside `Permissions`, dynamically hidden whenever the service is active and shown only when inactive; hid the `Service: ✔ Active` status row and firmware uptime on the main Status Card unless the service is inactive
  - Unified `Text Label` (`btnQuickText`) and `Permissions` dialog buttons to consistent `chipButton` styling matching all other non-submit buttons

## v3.7.0 (Build 57) — 2026-12-07
- **Android 15+ (`targetSdkVersion 35`) Edge-to-Edge `WindowInsets` (`UiHelper` / All 4 Activities):**
  - Added `UiHelper.applyEdgeToEdge(act, contentRoot, includeIme)` with transparent system bars, `WindowInsetsController` Day/Night bar legibility, `ScrollView.setClipToPadding(false)`, and idempotent `WindowInsets.Type.systemBars() | displayCutout() | ime()` padding across API 21–35+
  - Wired edge-to-edge inset handling into `SettingsActivity`, `SharePrintActivity` (with IME insets for Quick Text / QR), `AddPrinterActivity` (with IME insets), and `PrintOptionsActivity`
  - Upgraded `--target-sdk-version` to `35` in `build.sh` and `.github/workflows/code-quality.yml`

## v3.6.0 (Build 56) — 2026-12-07
- **Wi-Fi + Classic Bluetooth with Single-Printer Deduplication & Live Verified Transport (`QlBluetooth` / `QlTransport` / `QlProtocol` / `PrinterStore` / `LanDiscovery`):**
  - Added Classic Bluetooth RFCOMM SPP (`00001101-0000-1000-8000-00805F9B34FB`) discovery, 32-byte `ESC i S` live status querying, and raw ESC/P printing for `QL-820NWB` / `QL-1110NWB` printers (with API 31+ `BLUETOOTH_CONNECT` permission guarding)
  - Added pure-Java single-printer deduplication (`QlProtocol.isSamePhysicalPrinter` / `normalizeSerialToken`) so a printer reachable over both Wi-Fi and Bluetooth merges into a single `PrinterEntry` (`ip • BT`) instead of appearing twice
  - Added `QlTransport.probeBestLive` & `sendWithFailover` selecting the fastest verified live transport (`Wi-Fi > Bluetooth`) with automatic failover to Bluetooth when Wi-Fi is unreachable, plus unit tests in `TestStatus`

## v3.5.1 (Build 55) — 2026-12-07
- **Fix Default Photo/Screenshot Stretching & Crop-Handle Rotation/Aspect Jumps (`QlLayout` / `Rasterizer` / `SharePrintActivity`):**
  - Hardened `QlLayout.detectDistortedLabelTransform` with white-paper document preconditions, continuous-tone photo rejection, and shipping-label evidence gating so dark-mode phone screenshots and natural photos never trigger false anisotropic `autoStretch` under `Scaling: Fit both`
  - Disabled distortion unstretching, quad/mesh re-warping, and auto-orientation flipping during manual crop-handle edits (`renderBitmapCustomCrop` / `renderPageCustomCrop`) while locking the active preview orientation (`scopeLockedRot` / `itemLockedRot`, cleared on `↺ Reset` or `↻ Rotate`) so dragging crop handles behaves smoothly and predictably
  - Added regression tests in `TestRotate` for dark-mode phone lockscreen screenshots and continuous-tone portrait/landscape photos

## v3.5.0 (Build 54) — 2026-12-07
- **Pure-Java ISO QR & Code-128 Generator from Clipboard / Text (`QlBarcodeGen` / `Rasterizer` / `SharePrintActivity` / `SettingsActivity`):**
  - Implemented zero-dependency pure-Java `QlBarcodeGen.java` supporting ISO/IEC 18004 QR Codes (Versions `1..16`, ECC Level `M`, UTF-8 Byte mode, optimal 8-mask penalty selection) and Code-128 Subset B 1D barcodes, verified by `TestBarcodeGen`
  - Added `[Text] [QR] [QR+Text] [Barcode]` generator chips in Quick Text / shared text mode, 1-tap `Clipboard → QR` quick action on the main screen (with Android 10+ focus-aware clipboard auto-paste), and Android home-screen launcher shortcuts (`res/xml/shortcuts.xml`)

## v3.4.0 (Build 53) — 2026-12-07
- **Interactive Per-Label / Per-Page Check Handle & Multi-Item Tabulation Bar (`LabelPreviewView` / `SharePrintActivity`):**
  - Added an interactive top-right `✔` corner check handle (`48dp` touch target) directly on the label preview with a dimmed `SKIPPED` state when unchecked
  - Added a horizontal scrollable tabulation bar (`◀`, `[✔ #1] [✔ #2] …`, `All / None`, `▶`) supporting split multi-labels, multi-page PDFs, and multi-image `ACTION_SEND_MULTIPLE` shares, with per-item custom crop memory, live `Print (K/N)` count, and filtered batch printing
- **Consistent Scaling Labels:** Updated `Scaling` options to `Fit both` / `Fit width` / `Fit height` / `Stretch` across all 5 locales

## v3.3.8 (Build 52) — 2026-12-07
- **Modularized Pure-Java Core (`BrotherRaster` Split into 5 Focused Modules):**
  - Extracted `QlProtocol.java` (hardware specs, media geometry, formatting, `ESC/P` raster framing), `QlTelemetry.java` (32-byte status, SNMP/ASN.1, IPP, HTTP EWS, LED/issue classification), `QlSymbology.java` (1D/2D barcode/QR/PDF417/MaxiCode detection & aspect estimation), `QlHalftone.java` (Sauvola shadow recovery, adaptive tile halftoning, Atkinson dithering, 2-color packing), and `QlLayout.java` (orientation, multi-label splitting, smart scope, crop-handle math, perspective/mesh rectification) behind `BrotherRaster.java` as a 100% backward-compatible pure-Java facade (`0` `android.*` / `0` `java.awt.*` imports)
- **Scaling Terminology Polish:** Kept `Scaling` and `Stretch` and updated `FIT_BOTH` to the standard single-word `Contain` across all 5 locales

## v3.3.7 (Build 51) — 2026-12-07
- **Streamlined Overlay Permission Prompt & Sorted Options (`UiHelper` / `SettingsActivity` / `SharePrintActivity` / `PrintOptionsActivity`):**
  - Removed the redundant `"Permissions"` button next to `"Instant pop-up preview active"`; when overlay permission is active the extra row hides cleanly, and when inactive a single clickable orange `"Needs overlay permission"` link appears below `"Preview before printing"` and opens the Permissions dialog directly
  - Reorganized **Defaults** to 4 everyday settings (`Preview before printing`, `What to print`, `Cutter`, `Graphics`) and moved technical detection/roll/thermal overrides (`Auto-crop`, `Split multi-labels`, `Label detection`, `Auto-length`, `High quality`, `Darkness`, photo tuning, network) into 4 sorted blocks inside collapsible **Advanced ▾**
  - Sorted per-job options flat below the fold in `SharePrintActivity` (hiding the duplicate `What to print` dropdown when scope chips are active), renamed `Scaling: Fit` → `Label fit: Fit inside`, and removed duplicated units, ranges, and defaults from Advanced labels across all 5 locales

## v3.3.6 (Build 50) — 2026-12-07
- **Default-Visible Per-Scope Crop Handles (`LabelPreviewView` / `SharePrintActivity` / `Rasterizer` / `BrotherRaster`):**
  - Corner L-brackets and mid-edge handles are now visible by default on the WYSIWYG label preview; dragging any corner or edge switches smoothly at 60 fps into a rotated source-context view with dimmed exterior scrim and rule-of-thirds guides
  - Independent crop overrides are preserved separately per scope (`Label`, `QR code`, `Full page`) across scope switches and configuration changes, with a 1-tap `↺ Reset` chip for the active scope
- **Authentic 2-Step Permissions Visual Guide & Deduplicated UI (`PermissionGuideView` / `SettingsActivity` / `UiHelper`):**
  - Removed the redundant Android Print Service entry from the Permissions dialog and onboarding card
  - Added a 2-step Android 17 / GrapheneOS visual walkthrough: Step 1 (**first**, with direct button) illustrates **App permissions** with the top-right **"All permissions"** menu highlighted in **RED**; Step 2 illustrates the real Material 3 **"Display over other apps"** screen with its direct button below

## v3.3.5 (Build 49) — 2026-12-07
- **Prefer `QR code` First on Small Tape & Compact Print Media (`BrotherRaster` / `Rasterizer` / `SharePrintActivity`):**
  - Added pure-Java `BrotherRaster.isSmallPrintMedium` and `BrotherRaster.recommendSmartScope` classifying narrow rolls (`<= 54 mm` / `~2.1"`), compact square/round/short die-cuts (including `~2"×2"` `58×58 mm`, `23×23`, `24×24`, `29×42`, `39×48`, `52×29`, `62×29`, `29×90`, `38×90`, `17×54`, `17×87`, `102×51`), and short fixed-length continuous cuts (`<= ~2.6"`) vs full-label media (`62 mm` / `102–103 mm` auto-length rolls, `60×86`, `62×100`, `102×152`, `103×164 mm`)
  - When a 2D QR/matrix code is present on small media (and the input is not a natural non-label photo), `SharePrintActivity` places the `QR code` chip first (`[QR code] [Label] [Full page]`) and pre-selects `QR code` automatically, and `Rasterizer` `SCOPE_SMART_AUTO` (both bitmap & vector PDF paths) extracts the crisp `HALFTONE_SHARP` QR code instead of shrinking a large label onto a `~2"×2"` sticker
- **Mid-Dialog Auto-Detect Media-Change Safety Cooldown (`SharePrintActivity` / `bg_btn_primary.xml`):**
  - Added a Day/Night-aware disabled gray state to `bg_btn_primary.xml` (`@color/stroke_card`) and `setPrintButtonEnabled`
  - When live printer auto-detect (`refreshSensorAsync` / `autoDiscoverPrintersAsync`) arrives with a different print-media geometry mid-dialog, the `Print` button immediately grays out and disables **before** updating the scope (`Label` ↔ `QR code`) and preview (`550 ms` visual beat), and remains grayed out for `~1.8 s` total (and at least `1.1 s` after the updated preview renders) to prevent accidental mis-clicks on a changing layout

## v3.3.4 (Build 48) — 2026-12-07
- **Fix False `90°` Auto-Rotation on Upright Portrait QR/Return Screenshots & Camera Stickers (`BrotherRaster` / `Rasterizer`):**
  - Tightened `detectDistortedLabelTransform` `24×24` cell and `48×48` window ink-density caps (`dark <= 275`, `totalDark <= 820`) and added per-window normalized directional energy consensus (`normRows` vs `normCols`) so dense 2D QR codes and dashed-border edge steps no longer dilute horizontal text-line orientation variance
  - Guarded `neuralRot90Prob` in low-text / ambiguous-text fallbacks so an unstretched, already-axis-aligned non-square crop (`w < h * 0.85` on portrait media or horizontal-leaning text) stays at `stdRot` (`0°` upright) instead of rotating `90°` sideways, while keeping genuine sideways `90°` landscape shipping labels and stretched Amazon labels rotating/unstretching cleanly
  - Enforced media best-fill axis alignment in `Rasterizer.renderBitmapWithCrop` camera sticker rectification (`orientQuadrant` constrained to `{0°, 180°}` vs `{90°, 270°}` for non-square quads plus post-trim `shouldRotateToFill` check) so tilted portrait parcel stickers never rotate sideways onto portrait rolls/die-cut labels

## v3.3.3 (Build 47) — 2026-12-07
- **Interactive Setup & Permissions Checklist with Pure-Canvas Visual Guide (`PermissionGuideView` / `SettingsActivity` / `UiHelper`):** Added a live-refreshing 3-item Setup & Permissions dialog covering Android Print Service, **Display Over Other Apps (`SYSTEM_ALERT_WINDOW`)**, and **Preview Notifications (`POST_NOTIFICATIONS`)** with an embedded Day/Night-aware miniature Android Settings walkthrough illustrating the Android 13+ sideloaded APK unlock (`App info → ⋮ → Allow restricted settings → Display over other apps`), 3-state notification rationale flow, live `onResume()` checkmark updates, and 5-language localization (`en`, `de`, `es`, `pl`, `ru`)
- **Android UI Style, Accessibility & Platform Best-Practice Polish:** Added native API 21+ `<ripple>` touch feedback (`bg_btn_primary`, `bg_chip`), pure-vector `<adaptive-icon>` with Android 13+ `<monochrome>` themed-icon support (`mipmap-anydpi-v26/ic_launcher.xml`), Light Mode navigation bar (`values-v27/styles.xml`), `48dp` accessible touch targets & whole-row `switchRow` tap-to-toggle, TalkBack `contentDescription` on steppers, `windowSoftInputMode="adjustResize"`, Predictive Back (`enableOnBackInvokedCallback`), `onSaveInstanceState` rotation/foldable state survival (`SettingsActivity` & `SharePrintActivity`), off-main-thread Quick Text rendering, and `WebView` `http`/`https` scheme restriction

## v3.3.2 (Build 46) — 2026-12-07
- **Model + Heuristic Fusion for Camera Parcel Photos (Test 5 Fix, `BrotherRaster` / `Rasterizer` / `SharePrintActivity`):** Prioritized `QlLabelNet` (`QLN8`) first on camera photos (`!isAxisAlignedDigitalScreen`) and fused its confidence (`>= 0.74` or `>= 0.54` with verified symbology) with an adaptive indoor-paper luminance floor (`p85 >= 130`, `p90 - p02 >= 55`, adaptive ink threshold) into `scoreNeuralCandidate` and `shouldKeepFullPhotoInSmartAuto` so tilted/curled parcel labels on wooden desks or dark surfaces are automatically extracted, perspective/mesh-rectified, fine-deskewed, and backdrop-cleaned (`rectifyCameraStickerBitmap` + `cleanExteriorBackdropOnArgb`) while keeping `28/28` natural non-label photos untouched
- **EXIF-Aware & OOM-Safe Single/Multi Photo Decoding (`SharePrintActivity`):** Unified single- and multi-image shared photo loading onto `decodeBitmapExifAware` with two-pass `inJustDecodeBounds` + `inSampleSize` (~3600 px cap) and full EXIF `TRANSPOSE`/`TRANSVERSE` orientation support, plus `AtomicInteger previewSeq` stale-preview cancellation, `isFinishing()` cleanup guards on configuration change, and `WebView` file/content access hardening
- **Full Codebase JDK / Android SDK Modernization & Bug Fixes:**
  - Replaced full-frame `long[]` integral images in `normalizeShadowSauvola` and `computePhotoGlyphPins` with bit-exact streaming ring buffers (`< 3 MB` / `< 64 KB`), fixed `encodeCore` 16-bit `feedMargin` & row-count loop, precompiled 10 IPP/EWS/HTML `Pattern`s, and modernized ASN.1/IPP/mDNS byte handling (`ByteBuffer`, `DataOutputStream`, `InetAddress.getByAddress`, non-deprecated `joinGroup(SocketAddress, NetworkInterface)`, VPN/cellular mDNS filter)
  - Upgraded `QlLabelNet` to an idle-reclaiming `ThreadPoolExecutor` (`15s` core timeout), bulk `ByteBuffer.asFloatBuffer()` weight loading, per-worker `byte[inCh]` INT8 quantization buffers, and full Stage A+B `warmup()`
  - Adopted Android SDK `AtomicFile`, `StaticLayout` + `SpannableStringBuilder`, `Patterns.WEB_URL`, `MimeTypeMap`, `TypedValue.applyDimension`, `DateFormat.getTimeFormat`, and `Bitmap.createBitmap`/`createScaledBitmap` across `PrinterStore`, `Rasterizer`, `SharePrintActivity`, `SettingsActivity`, and `UiHelper`
  - Fixed `LanDiscovery` user-preference preservation on non-mDNS re-discovery, `healPrinter` cross-printer redirect guard, `SettingsActivity` test-print healed-IP usage, `QlPrintService` `onRequestCancelPrintJob` cleanup & monotonic notification IDs, `CrashLog` idempotent `install()` + 256 KB rotation, and `LabelPreviewView` zero-allocation `onDraw`

## v3.3.1 (Build 45) — 2026-12-07
- **Fix `Auto (Text + Photo)` Blocky `16×16` Black/White Squares on Dark-Mode & Colored-Bubble Chat/UI Screenshots (`BrotherRaster`):** Updated `classifyAdaptiveTiles` so text-bearing tiles over non-white/non-black shaded UI fills (`13..224`, such as dark-mode headers, gray chat bubbles, and light-mode colored bubbles) stay unified in `TILE_PHOTO` instead of splitting into `16×16` binary `TILE_SHARP` blocks, guarded `enhancePhotoTone` against over-stretching partial UI regions when the full image already spans black-to-white, and added `O(1)` `7×7` integral-image local-mean glyph pinning (`computePhotoGlyphPins`) in `ditherPhotoSerpentine` so white-on-dark and black-on-pastel chat text remains 100% crisp and readable with zero dither bleed

## v3.3 (Build 44) — 2026-12-07
- **Pixel-Exact Digital Modal/Webpage Screenshot Snapping & `0°` Skew Lock (`BrotherRaster` / `Rasterizer`):** Added `isAxisAlignedDigitalScreen` (locking flat phone & webpage screenshots to `0.0°` skew while suppressing false 3D homography, curved-mesh warp, and Sauvola background drift), `detectFloatingEdgeOverlayPill` (excluding right/left Android volume-slider OSD pills), and `refineDigitalCardCrop` (sustained multi-row scrim stop keeping crops strictly inside white modal cards without tripping on interior 1-px table borders, full-width logo/heading conservation, running URL header/footer masking, and symmetric horizontal centering)
- **`QLN8 v3.3` Retraining (`13,985` Images + ~78% Universal UI Overlays & Distortions) & Photo/Doc Extraction Guard (`QlLabelNet` / `BrotherRaster` / `Rasterizer` / `train_label_net.py`):** Expanded the training corpus with real phone QR/return screenshots, natural camera photos, non-label phone screenshots/documents, and `2,506` RICO / Mind2Web / ScreenSpot mobile & webpage UI screens augmented across ~78% of samples with Android volume sliders, status/nav bars, notifications, toasts, cookie bars, and JPEG/zoom/shadow/blur/grain distortions, paired with natural-photo & non-label UI rejection in `Smart Auto` (`scoreNeuralCandidate`, `filterFramedForSmartAuto`, and disabling generic paragraph block fallback) — achieving **`948 / 1,045 (90.7%)`** overall on `Bad-to-Good` (**`95 / 100` `hard_negatives`**, **`90 / 100` `3D_box`**, **`92 / 100` `shadow_blur_skew`**, **`93 / 100` `curved_polymailer`**, **`291 / 299` `dark_glare_cam`**, **`2 / 2` `Live Amazon`**), **`4 / 4` real modal/volume-OSD screenshots**, **`23 / 24 (95.8%)` phone QR/label screenshots (`6 / 6` val)**, and **`28 / 28 (100%)` zero false extractions on natural camera photos**
- **Keep `Graphics: Auto (Text + Photo)` Across Scope Chips (`SharePrintActivity`):** Fixed toggling `Label → QR code → Label` locking the `Graphics` dropdown onto `Sharp B/W` instead of keeping `Auto (Text + Photo)`

## v3.2 (Build 43) — 2026-12-07
- **`QLN8` Portrait `224×320×4` + Native `byte[]` ART ARMv8.2 `SDOT` INT8 Engine (`QlLabelNet`, `2,413,817` params / `2.73 MiB`, APK `5.6 → 3.0 MB`, Real Pixel 10 Pro **`483.4 ms` warm / `670.8 ms` cold / `26.3 ms` load** — **`4.6×` faster** than `QLN7`'s `2,217 ms` warm / `2,954 ms` cold):** Kept quantized `1×1` weights directly in `byte[]` + per-pixel dynamic symmetric INT8 activation quantization (`int acc += xq[i] * wq[j]`) to unlock Android ART's ARMv8.2 `SDOT` SIMD vectorizer and cut weight RAM `4×`, replaced square `288×288×8` Stage A with portrait `224×320×4` (`2×2` HWD → `112×160×16`) + zero-copy landscape auto-transpose, top-`320` BN-scale importance-pruned `C4/C5` blocks (`b10..b14`), streamlined `96`-ch RepVGG-folded Lite-PAN (`ReLU`), direct `6`-ch QFL+IoU head (zero `GFLv2` / zero `Math.exp`), and `WORKERS ≤ 4` dynamic `AtomicInteger` work-stealing gated on `outPlane ≥ 512` to eliminate ARM big.LITTLE A520 straggler barriers
- **Regularized `3×3` Quadratic Lagrange Curved-Surface Mesh & `1,045`-Case Verification (`QlLabelNet` / `train_label_net.py`):** Replaced Stage B's 162-DoF `9×9` raw mesh head with an 18-DoF `3×3` quadratic control grid smoothly evaluated onto `9×9` `meshXY` via quadratic Lagrange basis (`4×` planar collinearity penalty + boosted `aspectFix` supervision) — achieving **`94 / 100 (94.0%)` (`best ever`) on unseen hard-negative invoices**, **`100 / 100` on `chopped_vs_good`**, **`93 / 100` on unseen curved poly-mailers & tape glare**, **`289 / 299 (96.7%)` on `dark_glare_cam`** (`20/20 = 100%` legacy20), **`2 / 2` on Live Amazon (`conf=0.98/0.95`)**, and **`943 / 1,045 (90.2%)`** overall

## v3.1 (Build 42) — 2026-12-06
- **`QLN7` `288×288` Haar-Wavelet + `[OC/4][IC][4]` SIMD Engine + `9×9` `UVDoc` Curved-Surface Mesh (`QlLabelNet`, `4,859,399` params / `5.35 MiB`, **`185.4 ms` avg**):** Restored the full 15-block pretrained `MobileNetV3-Large` semantic backbone at `288×288` (`36×36` grid) with a zero-multiply `2×2` Haar Wavelet Downsampling (`HWD`) stem, `RepVGG` reparameterized PAN training branches folded to single kernels at export, `num_pos`-normalized QFL/GFLv2, `[OC/4][IC][4]` cache-line-tiled `1×1` pointwise weights with scalar register accumulators & ping-pong scratch arena (faster than `QLN5` despite `+27%` more input pixels!), and Stage B `+12%` decoupled tight AABB + `has_exact_geom`-masked 4-corner homography & `9×9` residual curved-surface mesh
- **Pure-Java `16.16` Fixed-Point Scanline Backward Mesh Dewarper (`BrotherRaster` / `Rasterizer`):** Added `warpMeshLuminance` & `warpMeshArgb` (zero `android.*` imports, curvature early-exit gate `>= 2.0%` so flat PDFs stay untouched, zero affine-triangle barcode kinks) — scoring **`94 / 100 (94.0%)` on unseen curved poly-mailers & specular tape glare**, **`89 / 100` on 3D trapezoid parcel boxes**, **`93 / 100` (`best ever`) on unseen hard-negative invoices**, **`30 / 30 (100%)` on unseen camera glare**, **`100 / 100` on `chopped_vs_good`**, **`80 / 100` on `squeezed_aspect`**, and **`954 / 1,045 (91.3%)`** overall

## v3.0 (Build 41) — 2026-12-06
- **`QLN6` Flat-`NHWC` Engine + 3D Perspective Homography (`QlLabelNet`, `3,343,884` params / `4.06 MiB`, **`159.8 ms` avg**):** Rewrote the pure-Java neural engine into flat channels-last `NHWC` with tap-major depthwise convs, background ART JIT `warmup()`, `C5`-pruned Stage A (`QFL`/`GFLv2` + power-spaced `γ=1.5` 16-bin DFL), and Stage B predicting 4-corner `(TL, TR, BR, BL)` homography quads via `peak ± 2` windowed DFL + 4-class orientation softmax — cutting `.bin` size `-15.5%` (`4.80 → 4.06 MiB`) and warm Java latency `-19%` (`197.1 → 159.8 ms`, **`5.0×` faster than `QLN4`**)
- **Pure-Java `3×3` Homography Rectification (`BrotherRaster` / `Rasterizer`):** Added `solveHomography3x3`, `isPerspectiveQuadNeeded` (true 3D trapezoid foreshortening gate), and `warpPerspectiveLuminance` + Android `Matrix.setPolyToPoly` rectification for angled parcel box photos (`945`-image `Bad-to-Good`: **`88 / 100` on new unseen 3D trapezoid parcel photos**, `100 / 100` `chopped_vs_good`, **`294 / 299 (98.3%)` `dark_glare_cam`** (`20/20 = 100%` legacy20), `89 / 100` `shadow_blur_skew`, `79 / 100` `squeezed_aspect`, `2 / 2` Live Amazon `conf=0.99`)

## v2.9 (Build 40) — 2026-12-06
- **Two-Stage Pretrained `QLN5` Neural Label & Restoration Engine (`QlLabelNet`, `4,742,498` params / `4.80 MiB`, `256×256×8` + `160×160×8` Crop-Zoom):** Replaced the 12-layer scratch CNN (`QLN4`) with a two-stage pure-Java multi-core `4×` register-blocked engine — Stage A (`MobileNetV3-Large` ImageNet-1K V2 + `Lite-PAN` + 16-bin DFL) + Stage B (`MobileNetV3-Small` high-res `160×160` crop-zoom verifier, DFL box snap, 4-way orientation, skew, aspect squeeze, and shadow/blur restoration) trained with BN-folded INT8 STE QAT (`meanIoU` `0.923 → 0.965`, `F1 = 0.976`, `Orient4 = 93.4%`, `NegFP = 0/116`, **`197.1 ms` avg** across 887 warmed images — **`4.0×` faster than `QLN4`** with zero native `.so` libraries)
- **Runtime & Restoration Hardening (`QlLabelNet` / `BrotherRaster`):** Added bimodal crisp-vector-PDF gate in `restoreLabelLuminance` (leaving clean digital PDFs untouched while enabling Sauvola shadow recovery on rotated half-shadowed labels), ultra-tall (`> 1.95:1`) overlapping vertical page tiling, conditional `~27 ms` 2nd Stage B crop-zoom pass on clipped/skewed proposals, and fixed dark-cardboard snapping on half-shadowed documents (`Bad-to-Good`: `100/100` `chopped_vs_good`, `293/300` `97.7%` `dark_glare_cam`, `89/100` `shadow_blur_skew`, `131/144` `91.0%` barcode-bearing `skewed_waybills`, `786/845 = 93.0%` overall verifiable)

## v2.8.5 (Build 39) — 2026-12-06
- **`QLN4` 12-Layer Multi-Distortion & Restoration Detector (`QlLabelNet`, `834,324` params / `828.9 KB`, `96×96×8 → 24×24×12`):** Expanded the pure-Java Mixed `INT8-H` model (`res/raw/ql_label_net.bin`) to 12 layers with 8 input channels (adding directional stroke anisotropy + local Laplacian sharpness) and 12 output channels — adding **4-quadrant orientation (`0°/90°/180°/270°`, `89.5%` `Orient4`)**, **continuous aspect-ratio recovery (`aspectFix ∈ [0.43×..2.34×]`, `~2.5%` MAE)**, and **shadow/glare + blur restoration hints** distilled on CUDA from a `5.10M`-param FP32 Teacher with asymmetric `1×5`/`5×1` strip convolutions (`F1 = 0.969`, `Recall = 0.981`)
- **Exact Geometric `1:1` QR-Finder & MaxiCode-Bullseye Aspect Restoration + Neural-Guided Deblur (`BrotherRaster` / `Rasterizer`):** Added `estimateGeometricAspectFix` (scale-invariant `1:1:3:1:1` QR finder scanner + concentric 3-ring bullseye ellipse scanner, `0.6%` error on `1.75×` squeezed QR & `1.65×` bullseye) fused with continuous glyph aspect & `QLN4` predictions (`detectDistortedLabelTransform`) so landscape-squeezed Amazon/carrier labels and squeezed QR cards restore true intrinsic proportions on any roll or die-cut sticker, plus `restoreLabelLuminance` (neural-guided Sauvola shadow recovery + halo-free morphological-clamped unsharp mask)

## v2.8.4 (Build 38) — 2026-12-06
- **10× Scaled `QLN3` On-Device Neural Label & Skew Detector (`QlLabelNet`, `391,785` params / `391.5 KB`, `96×96×6 → 24×24×9`):** Scaled the embedded pure-Java Mixed `INT8-H` detector (`res/raw/ql_label_net.bin`) ~10× from 7 layers (`40.8 KB`) to 10 layers (`391.5 KB`), adding 6-channel paper-leveled + raw parcel brightness/contrast features, higher-resolution `24×24` FCOS grid, and a 9th continuous fine-skew angle head (`angleDeg ∈ [-25°..+25°]`) distilled on CUDA from a `3.41M`-param FP32 Teacher (`meanIoU` `0.895 → 0.927`, `Precision` `0.940 → 0.967`, `Recall` `0.971 → 0.977`, `F1` `0.956 → 0.972`, `RotAcc` `95.7% → 96.8%`, `NegFP` `4.3% → 2.3%`, zero native `.so` libraries)
- **Hardened Neural Box Snapping on Multi-Box Waybills & Dark Cardboard (`BrotherRaster.refinePredictedLabelBox`):** Tightened 4-wall frame snapping (`IoU ≥ 0.68`, `area ≥ 70%`) to stop inner address sub-tables from truncating full-label detections, and upgraded dark-background white-sticker snapping (`p92`, `1/12` bright-row coverage, mandatory `enforceBarcodeQuietZoneUnion`) to isolate small skewed stickers off brown cardboard boxes cleanly

## v2.8.3 (Build 37) — 2026-12-06
- **Use Non-Restricted 1-Tap Notification Permission for Preview (`UiHelper` / `SettingsActivity` / `PrintOptionsActivity`):** Fixed `openPreviewPermissionSetup` colliding `POST_NOTIFICATIONS` with Android 15–17's ECM-restricted *"Display over other apps"* screen (`EnhancedConfirmationDialogActivity` → *"App was denied access"* on sideloaded APKs / during calls). Tapping **`Allow preview notifications`** now opens the standard 1-tap system notification prompt (never blocked by ECM) and hides the setup banner as soon as Notifications are granted

## v2.8.2 (Build 36) — 2026-12-06
- **Fix Android 14–17 Silent `BAL_BLOCK` on `Print` (`QlPrintService` 3-Tier Delivery + 650 ms Watchdog):** Added official `SYSTEM_ALERT_WINDOW` + `POST_NOTIFICATIONS` support with a 3-tier delivery pipeline: (1) instant zero-tap `Print Label` pop-up when *"Display over other apps"* is granted (guarded by a 650 ms `markPreviewOpened` handshake watchdog), (2) high-priority Heads-Up Notification (`Preview` / `Print`) when Notifications are enabled, and (3) guaranteed direct-print fallback when neither permission is granted — so hitting **Print** can never silently hang or drop a job; plus automatic cleanup of orphaned `STATE_STARTED` jobs on service reconnect and a 1-tap `Allow pop-up preview` setup banner in `Settings` & `Print Options`
- **Fix Android `Paper size` Default Tie-Breaker (`Smart Auto` Always Default):** Preserved the canonical `MediaSize` ID and exact height on the default preset (`defScope`) with unique `−1..−3 mil` heights on the 3 alternate scope presets so Android `PrintSpooler`'s closest-size matcher always selects `Smart Auto` instead of tie-breaking to `Barcode / QR Only`

## v2.8.1 (Build 35) — 2026-12-06
- **Interactive Cropped WYSIWYG Preview from Android Print (`Preview before printing`):** Tapping **Print** in Android's system Print dialog (Chrome / Firefox / Amazon *"Print Label"*) now opens `QL-Printer`'s own dark `Print Label` modal sheet showing the actual cropped & rotated thermal labels with a **`1/2 ▸`** multi-label flipper (e.g. UPS Label ↔ RMA Slip) and one-tap **`[Label] · [QR code] · [Full page]`** chips before feeding tape (toggleable in `Settings → Defaults` for 1-tap silent printing, with automatic direct-print fallback if blocked)
- **Main-Screen `Paper size` Scope Presets (Zero `"More options"` Needed):** Android's top-level `Paper size` dropdown now exposes `Smart Auto`, `Labels Only`, `Full Page / Photo`, and `Barcode / QR Only` presets at the exact loaded label dimensions (`4.1"×6.5"`, etc.), kept in sync with `Print Options`
- **Clean Android Print Header & Custom Printer Icon:** Replaced the generic system keyhole icon with `QL-Printer`'s vector printer icon (`ic_printer`) and shortened the header to a non-truncating title (`QL-1110NWB • 4.1"×6.5"`) + informative subtitle (`Smart Auto • Preview – 192.168.1.198`)

## v2.8 (Build 34) — 2026-12-06
- **Smart Print Scope (`What to print`) & Interactive Photo / Label / QR Choice Chips (5 Languages):** Added `Smart Auto` [default], `Labels Only`, `Barcode / QR Only`, and `Full Page / Photo` across `Settings`, Android Print `Print Options` (top of *"More options"*), and one-tap **`[Photo] / [Full page] · [Label] · [QR code] / [Barcode]`** preview chips in `Print Label` (`en`, `de`, `es`, `pl`, `ru`). `Smart Auto` prints only the isolated shipping/RMA label(s) on Amazon/carrier pages and close-up waybills, while preserving the full photo when printing a picture that accidentally contains a small QR or barcode — with instant 1-tap switching if you want just the label or QR code instead
- **GPU Teacher-Distilled Embedded Mixed `INT8-H` Neural Label Detector (`QlLabelNet`, `QLN2`, `40.8 KB`, Zero Setup):** Added a pure-Java 7-layer convolutional anchor-free detector + orientation classifier (`res/raw/ql_label_net.bin`, INT8 backbone + exact FP32 detection head) trained on CUDA via Knowledge Distillation + QAT across `10,775+` Teacher-curated shipping labels, RMA/barcode/QR slips, DocLayNet/SROIE/CORD/invoice clutter, and skewed/glare/dark-background camera shots — running 100% offline in `< 40 ms` with zero API keys, zero native `.so` bloat, and full GrapheneOS / Android 5–17 compatibility
- **Two-Pass Direct Vector PDF Cropping, Barcode Conservation & Sauvola Shadow Recovery (`Rasterizer` / `BrotherRaster`):** Added `150-DPI` layout/AI discovery followed by direct vector `PdfRenderer` rendering onto exact 300-DPI printer dot pitch with affine scan deskew (`±18°`, locked to exact `90°` multiples on clean PDFs), Skip-ML fast path for native `4×6` thermal PDFs (`isNativeLabelPage`), `PDF417` stacked 2D + multi-scale `12/24 px` `QR/MaxiCode/DataMatrix/Aztec` anchors, mandatory barcode quiet-zone conservation (`enforceBarcodeQuietZoneUnion`), outward borderless ink-moat expansion + inward cut-line exclusion, asymmetric containment suppression, confidence-tiered hybrid routing, dark-background white-sticker snapping, and O(1) integral-image Sauvola shadow normalization (`normalizeShadowSauvola`) for unevenly-lit camera scans
- **Zero-Setup `Label detection` Mode Selector (5 Languages):** Added `Auto (AI + Barcode)` [default], `On-Device AI Model`, and `Fast Rules (No AI)` across `Settings`, Android Print `Print Options`, and `Print Label` (`en`, `de`, `es`, `pl`, `ru`)

## v2.7.5 (Build 33) — 2026-12-06
- **Fix Framed-Label Tear-Line Overhang (`BrotherRaster.detectFramedLabels` / `findVerticalBorderWall`):** Enforced top/bottom corner reach (`<= max(16, bh/28)`), strict interior gap bounds on both solid and dashed/dotted walls, uniform 6-slice coverage across all 4 walls, and an intermediate horizontal-line overhang density guard so a dotted scissors tear line below a shipping label (e.g. below `"Return Authorization Slip"`) can never extend the cropped box past the label's true bottom border
- **Diagnostic Printed Label Preview:** `QlPrintService` now writes the unpacked WYSIWYG PNG of Label 1 to the app's external cache (`last_printed_label.png`) for exact raster verification

## v2.7.4 (Build 32) — 2026-12-06
- **Return Authorization Slip & Pre-Block Browser Header/Footer Stripping:** Added `BrotherRaster.clearRunningHeadersFooters(...)` before coarse block merging so thin browser URL headers (`~55–110 px` above Page 2 slips) and `"2 of 2"` footers are cleanly stripped before cropping, isolating the RMA Return Authorization Slip and auto-rotating it `+90°` CW into standard QL portrait orientation
- **1-Page Combined Return Sheet RMA Slip Detection:** Added `BrotherRaster.hasBarcode1D(...)` and `findTrailingBarcodeSlip(...)` so single-page A4/Letter return PDFs containing both a framed shipping label and a trailing RMA barcode slip automatically split into Label 1 + Label 2 (while ignoring plain-text instructions or orphaned headings without barcodes)
- **Cross-Website & Orientation-Change Robustness:** Hardened `detectFramedLabels(...)` for CSS gray/dotted/anti-aliased borders, portrait `4×6` labels (`30%+` page width), and landscape `11"×8.5"` side-by-side 2-up sheets (reading Left→Right); added `findIsolatedHorizontalCutLines(...)` + `splitBlocksAtCuts(...)` for borderless tear-line half-sheets, `detectSideBySideColumns(...)` for borderless landscape 2-column sheets, and near-square orientation disambiguation in `detectRotatedStretchedLabel(...)`

## v2.7.3 (Build 31) — 2026-12-06
- **Smart Framed & Dashed Shipping-Label Extraction (Amazon / UPS / USPS / FedEx Full-Page Fix):** Added pure-Java `BrotherRaster.detectFramedLabels(...)` so full-page A4/Letter return & instruction sheets (like Amazon's *"Print Label & instructions"* page where a 90°-left rotated dashed-border UPS label sits only ~20–40 px from surrounding instructions) automatically isolate **only** the shipping label rectangle, rotate it `+90°` CW right-side up, and fill the thermal label edge-to-edge
- **Browser Running Header/Footer Stripping:** Added `BrotherRaster.stripRunningHeadersFooters(...)` to automatically trim thin top/bottom browser URL and page-number lines (`1 of 2`, timestamps) on web printouts

## v2.7.2 (Build 30) — 2026-12-06
- **App Version Display:** Added subtle borderless app version label (`v2.7.2`) to the top header of all QL-Printer dialogs (`Settings`, `Print Options`, `Print Label`, `Add Printer`) plus a centered version/build footer (`QL-Printer v2.7.2 (30)`) in `Settings`

## v2.7.1 (Build 29) — 2026-12-06
- **Zero Mid-Print Red Status Flashes (Verified Live on QL-1110NWB):** Fixed the transient red pill flash during active TCP `:9100` printing caused by Brother's IPP daemon temporarily reporting `printer-state = 5` (`stopped`) with `printer-state-reasons = none` while Raw `:9100` owns the print engine. SNMP 32-byte hardware registers now stay authoritative over generic/transient IPP states, phase-change/busy packets classify as Green slow-blinking `PRINTING`, and `SharePrintActivity` / `SettingsActivity` transition cleanly `READY` → `PRINTING` → `READY` without polling races
- **Auto-Unrotate & Aspect-Restore for Rotated-Stretched Labels (Amazon Fix):** Added pure-Java content-aware typography orientation & glyph-aspect distortion detection (`BrotherRaster.detectRotatedStretchedLabel`) so labels rotated 90° left and stretched into a portrait frame automatically rotate `+90°` CW and apply `Stretch` scaling to restore crisp upright proportions — while leaving normal upright labels, valid native sideways 4×6 carrier labels, and photos untouched
- **Cross-Model & Cross-Media Hardening:** Added `QL-600`, `12×12 mm` (`DK-11219`) round die-cut labels, `QL-550/560/570/700` expanded mode, per-model max-length caps, media-width guards, and IPP `printer-input-tray` fallback

## v2.7 (Build 28) — 2026-12-06
- **Multi-Protocol Brother QL Status & LED Engine:** Added zero-dependency UDP SNMPv1 (`:161`, OID `1.3.6.1.4.1.2435.3.3.9.1.6.1.0`) 32-byte hardware status reader fused with IPP (`:631`) and language-independent HTTP (`moniError`) + TCP-9100 fallback, with a specificity arbiter (`mergeDetectedMedia`) so specific hardware issues (Cover Open, Feed Error, Size Mismatch, Cutter Jam, Cooling, Empty) always win over generic `other-error` / `moniError` states
- **Hardware-Matched LED Status Pills & Blinking Dot:** Replaced generic `ALERT` badges with concise localized status pills (`READY`, `COVER`, `COOLING`, `SIZE`, `NO ROLL`, `EMPTY`, `FEED`, `CUTTER`, `JAM`, `DATA ERR`, `ERROR`, `SYSTEM`, `OFFLINE`, `PRINTING`) featuring an animated 8dp vector LED dot matching the printer's physical color (Green, Orange, Red) and cadence (steady, 1s slow pulse, 0.3s rapid blink) — kept borderless to visually distinguish read-only status info from outlined clickable chips
- **Live Troubleshooting & Recovery Polling:** Added localized `Issue — How to fix` troubleshooting banners directly below the printer selector in `Print Label` & `Print Options`, plus automatic 3.5s recovery polling so fixing the cover/roll flips the pill back to steady green hands-free
- **Configurable Dithering & Advanced Parameters:** Exposed per-job **Photo gamma** (`0.80–2.40`, default `1.55`) and **Darkness %** (`10–95%`, default `70%`) steppers in `Print Label` & `Print Options` with instant WYSIWYG preview updates, and moved **Photo gamma**, **Photo crispness %**, **Auto-contrast**, **Crop margin (mm)**, **Status refresh (s)**, **Network timeout (ms)**, and **Reset defaults** into `Settings → Advanced`
- **Codebase Cleanup:** Replaced English-string re-parsing with typed `issueCode` end-to-end, centralized `TargetGeometry`, and removed dead legacy overloads in `QlNet`, `Rasterizer`, `PrinterStore`, and `QlPrintService`

## v2.6 (Build 27) — 2026-12-05
- Added fixed-size/die-cut **Scaling** option (`Fit` [default], `Fill width`, `Fill height`, `Stretch`) in the `Print Label` Options card and `PrintOptionsActivity` (automatically hidden on continuous rolls)
- Upgraded `Rasterizer.placeOnCanvas` to zero-copy centered `Matrix` + `clipRect` rendering so `Fill width` / `Fill height` center-crop cleanly inside the printable area without spilling into margins or allocating huge intermediate bitmaps

## v2.5.6 (Build 26) — 2026-12-05
- Unified symmetric 3-way halftone auto-detection (`BrotherRaster.detectOptimalHalftone`): automatically selects **Photo Dither** on full photos, **Sharp B/W** on predominantly B/W text/barcode/document labels (~93%+ sharp with no photo cluster), and **Auto (Text + Photo)** on genuinely mixed labels — synced directly to the `Graphics` dropdown in `Print Label`
- `HALFTONE_SHARP` now also runs `autoLevelPaper` so dim camera photos of text/barcode labels print on spotless white paper

## v2.5.5 (Build 25) — 2026-12-05
- Robust full-photo detection (`BrotherRaster.isPredominantlyPhoto`): detects predominantly photographic images (including smooth shadows, bright sky highlights, and natural sharp edges) and automatically switches `Graphics` in `Print Label` to **Photo Dither** (and delegates directly to full-frame dithering inside `packAdaptive`) to eliminate binary tile-boundary artifacts on photos
- Enlarged `LabelPreviewView` height on tall screens (up to `440dp` / `screenH - 350dp` on Pixel 10 Pro) while keeping the Printer selector, full Preview, and pinned Print bar visible on the first page

## v2.5.4 (Build 24) — 2026-12-05
- Fixed 2nd-share `"An unknown error occurred"` in `org.fossify.gallery`'s editor: `SharePrintActivity` now runs as a translucent modal sheet (`ShareDialogTheme`, `taskAffinity=""`, `excludeFromRecents="true"`) so the calling editor never enters `onStop()`, and immediately caches/closes shared URIs & clears `Intent` grants
- Upgraded thermal photo dithering (`BrotherRaster.packPhotoDither` & `packAdaptive`): percentile auto-contrast stretch (`p01..p99`), subtle 4-neighbor sharpening, thermal dot-gain gamma (`1.55`), neutral `128` dither midpoint (fixing the `+51` dark threshold bias), and 100% error-conserving serpentine Floyd-Steinberg halftoning

## v2.5.3 (Build 23) — 2026-12-05
- Pinned bottom Print bar (copies `− 1× +` stepper + primary `Print` button) in `Print Label` so the Printer selector, full true-aspect Preview, and Print button are all immediately visible on the first screen without scrolling
- Screen-adaptive `LabelPreviewView` height and compact inline printer/media header

## v2.5.2 (Build 22) — 2026-12-05
- Horizontally center the thermal label paper canvas itself in `LabelPreviewView` (keeping the left vertical ruler auxiliary with symmetric side gutters)

## v2.5.1 (Build 21) — 2026-12-05
- Omit trailing `.0` on whole-number imperial measurements (`3.0"` → `3"`, `4.0"×6.0"` → `4"×6"`)
- Vertical preview axis shows only the number (`106` / `4.2` / `3`) since the unit (`mm` / `"`) is already shown on the horizontal axis

## v2.5 (Build 20) — 2026-12-05
**Clean `org.qlprint` Package, Spanish (`es`), & High-Contrast Preview Rulers**
- Migrated package and source directory from `src/de/diyql/printservice` to `src/org/qlprint` (`org.qlprint`), and localized build/test scripts and documentation to English
- Added concise **Spanish (`es`)** localization alongside English, German, Polish, and Russian (all 5 verified in `TestTranslationsAndFit`)
- High-contrast theme-aware preview dimension rulers: **dark green (`#166534`)** in bright/light theme and **bright red (`#FF4D4D`)** in dark theme, plus `windowLightStatusBar` support on API 23+
- Verified Brother DK imperial rounding (`0.47"`, `1.1"`, `1.5"`, `2.1"`, `2.4"`, `4.0"`, `4.1"`) across all UI views and ruler axes

## v2.4 (Build 19) — 2026-12-05
**True-Aspect Preview Canvas, Metric/Imperial Auto-Units & Concise Labels**
- Added custom `LabelPreviewView`: renders white thermal label paper at exact physical `width : length` aspect ratio with printable margins, top width axis, and vertically stacked left length axis (fixed die-cut or computed continuous cut length)
- Automatic **Metric (`mm`) / Imperial (`in`)** switching based on Android system locale & Regional Preferences (showing metric in parentheses where space permits)
- Concise, abbreviated UI labels across all languages (`Preview`, `↻ Reprint`, `Auto-Scan`, etc.) and removed `(IPP)` source noise next to media size

## v2.3 (Build 18) — 2026-12-05
**4-Language Localization, Accessibility & Reprint Last Panel**
- Added English base UI plus German (`de`), Polish (`pl`), and Russian (`ru`) system-locale translations (`locales_config.xml`) with automated fit-budget tests
- Dedicated **Last Print** panel with 1-tap reprint, pre-flight sensor check, and DHCP IP self-healing
- Large-font accessibility improvements (responsive button rows, wrapping key-value rows, multi-line option spinners, WCAG AAA secondary text contrast)

## v2.2 (Build 16–17) — 2026-12-05
**Region-Adaptive Halftoning, 2-Color Black/Red, & Zero-Setup Discovery**
- `16×16` spatial patch classifier + masked Atkinson dithering (`BrotherRaster.packAdaptive`): barcodes and text stay 100% binary sharp while photos/gradients on the same label are smoothly dithered
- Camera-photo shadow leveling (`autoLevelPaper`) and 2-up multi-label PDF splitting
- DK-22251 2-color Black/Red printing support on QL-800 / QL-810W / QL-820NWB
- Parallel mDNS + `/24` LAN cold auto-discovery and service boot pre-warm
- Fixed Android 7+/13+ Print Service enabled detection via `PrintManager.isPrintServiceEnabled` (API 33+) and `disabled_print_services` (API 24–32)

## v2.0–v2.1 (Build 11–15)
**Share-to-Print (`Print Label`), IPP/HTTP Telemetry & DayNight UI**
- Added `SharePrintActivity` for direct Share/Open printing of images, PDFs, webpages, URLs, `PROCESS_TEXT`, and quick text labels
- Added live IPP / HTTP / TCP-9100 media & printer telemetry probes and automatic DHCP IP healing
- Modernized DayNight light/dark UI cards, status pills, and cutter/halftone/orientation options
