# QLNet (`QLN8`) — On-Device Neural Label & Restoration Engine

**QLNet (`QLN8`)** is QL-Printer's embedded, pure-Java two-stage neural network for localizing shipping labels, RMA return slips, and mobile return QR cards—and predicting exact 4-corner perspective quads, curved-surface dewarp meshes, orientation, skew, aspect restoration, and lighting/sharpness hints—entirely on-device with **zero native `.so` libraries** and **zero cloud calls**.

![QLN8 Two-Stage Architecture](qln8-architecture.svg)

---

## 1. Footprint & On-Device Performance

| Metric | Value |
|---|---|
| Model format & asset | `res/raw/ql_label_net.bin` (magic `0x514C4E38` / `"QLN8"`) |
| Parameters | `2,413,817` total (Stage A + Stage B) |
| Binary size | `2.73 MiB` (`2,857,692` bytes, flat-NHWC Mixed INT8) |
| Native dependencies | **None** (`0` `.so` files, `0` `android.*` imports) |
| Mobile load time (Pixel 10 Pro, ART speed-compiled) | `~7 ms` |
| Mobile inference latency (`QlLabelNet.predict`) | `~135–200 ms` warm min / `~350–400 ms` avg |
| Thread pool | `WORKERS <= 4` big.LITTLE prime/mid cap, `15 s` idle thread reclamation |

---

## 2. Two-Stage Architecture

### Stage A — Coarse Proposal & Class Detector (`224×320×4` → `28×40×6`)

1. **Integer 4-Channel Feature Pass (`extractFeaturesStageA`):** Samples the source luminance buffer directly into `320×224×4` NHWC (`[autoLeveledInk, |dCol|, |dRow|, rawLum]`). For landscape pages (`w > h`), Stage A samples transposed with zero buffer copy, swapping `|dx|` and `|dy|` identically. Ultra-tall documents (`aspect > 1.95:1`) are evaluated across overlapping vertical windows and merged.
2. **Lossless `2×2` Haar Wavelet Downsampling (HWD):** Packs each `2×2` pixel quad into 4 orthogonal sub-bands (`LL, LH, HL, HH`), transforming `224×320×4` into `112×160×16` with zero multiplications and zero high-frequency barcode aliasing.
3. **Backbone & Neck:** A `1×1` stem followed by a 15-block `MobileNetV3-Large` backbone (channel-pruned in `C4/C5` to top-320 BN-importance channels, `ReLU` in strides 2–8) feeding a `96`-channel RepVGG-folded Lite-PAN (`lat5 → lat4 + pan4 → lat3 + pan3`) into a unified stride-8 `P3` feature map (`28×40×96`).
4. **Direct `6`-Channel QFL + IoU Head:** Outputs `28×40×6` FP32 logits with zero `Math.exp` in the head:
   - `2` IoU-aware Quality Focal Loss class logits (`KIND_SHIPPING = 0`, `KIND_SLIP = 1`)
   - `4` sigmoid LTRB box distances
5. **Proposal Clustering:** Suppresses overlapping grid predictions via confidence-squared weighted box averaging (`IoU >= 0.38`) into clean ROI proposals.

### Stage B — `+12%` Context Crop-Zoom Verifier & Geometry Head (`160×160×8` → `219` FP32 Logits)

Each Stage A proposal is expanded by `+12%` context padding and resampled into a high-resolution `160×160×8` feature tensor (adding directional stroke anisotropy and local Laplacian sharpness channels). A `MobileNetV3-Small` backbone + spatial-preserving `5×5×64 → 384 → 219` head predicts:

| Logit Indices | Output | Decoding & Purpose |
|---|---|---|
| `[0]` | `roiValid` | High-resolution verification score filtering false proposals |
| `[1..64]` | Tight AABB (`4×16` DFL bins) | Peak `±2` windowed Distribution Focal Loss over `[-0.06, 1.06]` |
| `[65..192]` | 4-Corner Quad (`8×16` DFL bins) | Ordered `(TL, TR, BR, BL)` perspective homography corners |
| `[193..196]` | 4-Way Orientation | Softmax over `{0°, 90°, 180°, 270°}` clockwise |
| `[197]` | Fine Skew Residual | `25 · tanh(z)` degrees for fine rotational alignment |
| `[198]` | `logAspectFix` | Continuous aspect-ratio restoration factor for stretched/squeezed labels |
| `[199]` | `illuminationNeed` | Sigmoid gate triggering Sauvola local shadow normalization |
| `[200]` | `sharpenNeed` | Sigmoid gate triggering halo-free `3×3` morphological unsharp mask |
| `[201..218]` | `3×3` Quadratic Mesh (`18` DoF) | `0.12 · tanh(z)` residual `(du, dv)` control points evaluated onto a `9×9` backward dewarp mesh via quadratic Lagrange basis |

---

## 3. Unified Model + Heuristic + Provenance Fusion

`QlLabelNet` runs inside **one unified pipeline** across PDFs, camera photos, screenshots, and webpages—combining neural predictions with deterministic geometry and zero-permission ingest provenance (`BrotherRaster.SourceHints`: camera EXIF, share referrer package, display name, MIME type, screen-size match, or PDF/WebView origin):

- **Container Provenance (`isDigitalUiFrame`):** Separates the outer container from the content inside it. Confirmed screenshots/webpages (or flat UI fallbacks without camera EXIF) enable modal card scrim snapping (`refineDigitalCardCrop`), non-label UI card filtering, and—only when `mayHavePhoneOsd()` is true—floating Android volume-slider OSD exclusion. Real camera photos (`hasCameraExif`) never trigger phone-OSD or modal-scrim rules.
- **Single-Pass Arbitration & Photo Protection:** `QlLabelNet` and `detectFramedLabels` are scored together in one pass. `BrotherRaster.scoreNeuralCandidate` verifies detections using an adaptive indoor-paper ink threshold (`p85 >= 130`, `p90 - p02 >= 55`), requiring high neural confidence (`>= 0.74`) or moderate confidence (`>= 0.54`) paired with a verified 1D/2D barcode. Natural photos—including **screenshots of photos** viewed inside dark or light gallery/chat bars—remain untouched in `Smart Auto`.
- **Content-Level Rectification (`isFlatAxisAlignedContent`):** Evaluated on the **detected label crop itself** rather than blindly on the outer container. Flat UI cards and vector PDFs lock to `0.0°` with zero 3D warp or Sauvola drift, while physical labels—including **screenshots of tilted or curled parcel photos**—still run `Rasterizer.rectifyCameraStickerBitmap` (`+6.5%` dark-backdrop expansion, `3×3` homography or `9×9` scanline mesh dewarp, lossless fine deskew, connected-paper backdrop trim, and neural-gated Sauvola + unsharp).

---

## 4. Pure-Java Flat-NHWC ART `SDOT` INT8 Engine & Binary Format

`QlLabelNet.java` is engineered to vectorize cleanly under Android ART on ARMv8.2+ CPUs without JNI:

- **Flat Channels-Last (`NHWC`) Layout:** Activations are stored contiguously per pixel (`[H * W * C]`) in a 4-slot `ThreadLocal<float[][]>` ping-pong arena to eliminate heap churn.
- **Native `byte[]` INT8 Pointwise Execution:** Quantized `1×1` pointwise layers keep weights directly in `byte[] wInt8` (`[outCh * inCh]`) with per-output-channel `float[] wScale`. During inference, each worker thread dynamically quantizes the current pixel into a tiny stack-local `byte[inCh]` buffer (`[-127, 127]`) and runs:
  ```java
  int acc = 0;
  for (int ic = 0; ic < inCh; ic++) {
      acc += xq[ic] * wq[wBase + ic];
  }
  ```
  Android ART's optimizing compiler recognizes this signed `byte × byte → int` dot product and emits ARMv8.2 `SDOT` SIMD instructions (16 MACs per instruction) with `4×` smaller cache footprint than FP32.
- **Big.LITTLE Work-Stealing:** Parallelism is capped to `WORKERS <= 4` threads (staying on prime/mid cores and avoiding slow efficiency-core barriers), using dynamic `AtomicInteger` 64-pixel chunk stealing gated on `outPlane >= 512`.
- **Binary File Specification (`QLN8`):** Big-endian `DataInputStream` loaded via bulk `ByteBuffer.asFloatBuffer()` reads:
  1. `int32` magic `0x514C4E38` (`"QLN8"`)
  2. Stage A ops: `stem`, `15 × MV3Block`, `lat5`, `lat4`, `pan4`, `lat3`, `pan3`, `headA`
  3. Stage B ops: `stem`, `11 × MV3Block`, `lastConv`, `proj`, `fc1`, `headB`
  4. Each `ConvOp` begins with an 8-byte header (`inCh`, `outCh`, `kSize`, `stride`, `groups`, `pad`, `act`, `isFp32`) followed by either FP32 weights, per-channel INT8 depthwise weights (`[k*k, ch]` tap-major), or native `byte[]` `1×1` INT8 weights (`[wScale, bias, int8[inCh]] × outCh`).

---

## 5. Permissibly Licensed Public Datasets & Synthetic Generation

No third-party dataset images are redistributed in this repository (`tmp/` is `.gitignore`d). The training corpus combines **locally generated synthetic ZPL II labels** (with randomized bogus names, addresses, and barcodes) with **permissibly licensed public datasets**:

| Source | License | Role in Training |
|---|---|---|
| [`swiftpush/zebrash`](https://github.com/swiftpush/zebrash) | **MIT** | Go ZPL II thermal rasterizer & carrier templates used locally to synthesize thousands of shipping labels & RMA slips with randomized non-PII fields |
| [`Labelixa/zpl-examples`](https://github.com/Labelixa/zpl-examples) | **MIT** | Authentic ZPL II shipping & logistics label templates |
| [`BinaryKits/BinaryKits.Zpl`](https://github.com/BinaryKits/BinaryKits.Zpl) | **MIT** | Additional ZPL II label templates and sample renders |
| `torchvision` MobileNetV3-Large V2 & Small V1 | **BSD-3-Clause** | ImageNet-1K pretrained backbone weight initialization |
| [`docling-project/DocLayNet-v1.2`](https://huggingface.co/datasets/docling-project/DocLayNet-v1.2) | **CDLA-Permissive-1.0** | Multi-column digital PDFs, tables, and forms used as page backgrounds and hard-negative document clutter |
| [`lessthanoptimal/BoofCV`](https://github.com/lessthanoptimal/BoofCV) QR Benchmark | **Apache-2.0** | Real photographed and distorted QR fiducials |
| [`bevaya/RICO-Screen2Words`](https://huggingface.co/datasets/bevaya/RICO-Screen2Words) | **CC-BY-4.0** | Android mobile UI screenshots for UI-overlay compositing and non-label screenshot hard negatives |
| [`osunlp/Multimodal-Mind2Web`](https://huggingface.co/datasets/osunlp/Multimodal-Mind2Web) | **CC-BY-4.0 / OpenRAIL** | Desktop and mobile webpage screenshots for browser-clutter and hard-negative training |
| [`Voxel51/high-quality-invoice-images-for-ocr`](https://huggingface.co/datasets/Voxel51/high-quality-invoice-images-for-ocr) | **ODbL-1.0** | Commercial invoice pages used as tabular hard negatives |

### Offline Curation Helpers (Training-Time Only)
During offline dataset curation (`tools/curate_with_teacher.py` and `tools/fetch_screenshots_dataset.py`), optional open-weight detectors verify quiet zones and filter accidental barcodes out of negative document pools:
- OpenCV [`WeChatQRCode`](https://github.com/WeChatCV/opencv_3rdparty) (**Apache-2.0**)
- [`Piero2411/YOLOV8s-Barcode-Detection`](https://huggingface.co/Piero2411/YOLOV8s-Barcode-Detection) (**AGPL-3.0**) & `hantian/yolo-doclaynet` (**AGPL-3.0**)

None of these curation models or their weights are linked into or distributed with the Android app.

> **License & Privacy Hygiene:** If you are building a corpus under a strict permissive-only policy, populate `--corpus` using only the MIT ZPL generator + CDLA-Permissive-1.0 / Apache-2.0 / CC-BY-4.0 / ODbL-1.0 sources above (omitting any third-party datasets with non-commercial or unspecified licenses) and avoid placing personal photos or PII-bearing labels in shared corpora.

---

## 6. How to Train, Export & Verify `QLNet`

### 1. Set Up the Python Training Environment
Requires Python 3.10+ and an NVIDIA CUDA GPU (tested on a 4 GB GTX 1650 Ti; CPU fallback is also supported):

```bash
bash tools/setup_venv.sh
```

### 2. Assemble the Training Corpus
`tools/train_label_net.py` reads a directory tree passed via `--corpus` (default `tmp/ql_web_dataset/`):

```text
tmp/ql_web_dataset/
├── labels_shipping/      # Clean carrier shipping labels (synthetic ZPL + curated)
├── labels_rma_slips/     # RMA return slips, 1D barcode tags, & QR cards
├── extra_docs/           # Non-label invoices, multi-column PDFs, & forms (hard negatives)
├── ui_mobile_screens/    # Mobile app UI screens (backgrounds & hard negatives)
└── ui_web_screens/       # Webpage screenshots (backgrounds & hard negatives)
```

You can populate this tree using the included scripts or your own curated directories:

```bash
# Synthesize ZPL II labels + download public document/QR pools
tools/.venv/bin/python tools/fetch_web_dataset.py

# Optional: download mobile/web UI pools for screenshot hard negatives
tools/.venv/bin/python tools/fetch_screenshots_dataset.py

# Optional: filter truncated barcodes & remove stray barcodes from extra_docs/
tools/.venv/bin/python tools/curate_with_teacher.py
```

During training, `StageADataset` and `StageBCropDataset` dynamically composite labels onto cluttered documents, wooden/cardboard desks, and mobile/web UI screens with 3D perspective warps, cylindrical/quadratic surface curl, diagonal specular packing-tape glare, shadows, blur/JPEG artifacts, and synthetic Android status bars, navigation bars, toast notifications, cookie banners, and volume-slider OSD pills.

### 3. Run Two-Stage Quantization-Aware Training (QAT) & Export
Training runs Stage A and Stage B sequentially with `AdamW` + `CosineAnnealingLR`. At 70% of each stage's steps, batch normalization and RepVGG branches are folded and dynamic per-pixel INT8 Straight-Through Estimator (STE) QAT is enabled to match `QlLabelNet.java` bit-for-bit:

```bash
tools/.venv/bin/python tools/train_label_net.py \
    --corpus tmp/ql_web_dataset \
    --out res/raw/ql_label_net.bin \
    --stage-a-steps 2200 \
    --stage-b-steps 2000 \
    --batch-a 32 \
    --batch-b 64 \
    --workers 6 \
    --eval-pages 200
```

| Flag | Default | Description |
|---|---|---|
| `--corpus` | `tmp/ql_web_dataset` | Root directory containing the training pools |
| `--out` | `res/raw/ql_label_net.bin` | Output path for the exported `QLN8` binary |
| `--device` | `auto` | `auto`, `cuda`, or `cpu` |
| `--stage-a-steps` | `2200` | Training steps for Stage A (QAT freeze at 70%) |
| `--stage-b-steps` | `2000` | Training steps for Stage B (QAT freeze at 70%) |
| `--batch-a` / `--batch-b` | `32` / `64` | Batch sizes for Stage A and Stage B |
| `--workers` | `6` | `DataLoader` worker processes |
| `--eval-pages` | `0` | Optional held-out Python validation pages after export |
| `--smoke-test` | `false` | Fast export + golden tensor dump for Python ↔ Java parity |

### 4. Verify Python ↔ Java Parity & Accuracy

```bash
# 1. Fast export & golden tensor parity check
tools/.venv/bin/python tools/train_label_net.py --smoke-test --out /tmp/qln8_smoke.bin --parity-dir /tmp/qln8_parity

# 2. Run the standalone JVM QlLabelNet verification suite
mkdir -p /tmp/ql_verify
javac -source 8 -target 8 -d /tmp/ql_verify \
    src/org/qlprint/BrotherRaster.java \
    src/org/qlprint/QlLabelNet.java \
    tests/TestLabelNet.java
java -cp /tmp/ql_verify TestLabelNet
rm -rf /tmp/ql_verify

# 3. Optional: run the 1,045-case synthetic & real-world stress benchmark
tools/.venv/bin/python tools/test_bad_to_good.py
```
