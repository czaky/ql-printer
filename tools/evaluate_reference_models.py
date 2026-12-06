#!/usr/bin/env python3
"""
Benchmarks open-weight pre-trained models from tmp/datasets-and-models.md
(TI EdgeAI YOLOX-Nano Barcode ONNX & OpenCV WeChatQRCode SSD-MobileNet)
on live Amazon print screenshots and real carrier waybills to quantify:
  1. Model + native runtime footprint vs QlLabelNet (41.8 KB pure Java)
  2. Inner-barcode/QR localization vs full shipping-label/RMA-slip cut-box IoU
"""

import os
import time
import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image

REF_DIR = "tmp/ql_web_dataset/reference_models"
SCRATCH_P1 = "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/current_phone_screen.png"
SCRATCH_P2 = "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/amazon_page2_preview.png"


def box_iou(a, b):
    ix0, iy0 = max(a[0], b[0]), max(a[1], b[1])
    ix1, iy1 = min(a[2], b[2]), min(a[3], b[3])
    if ix1 <= ix0 or iy1 <= iy0:
        return 0.0
    inter = (ix1 - ix0) * (iy1 - iy0)
    ua = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / max(1.0, ua)


def run_ti_yolox(sess, img_rgb, conf_thr=0.25):
    inp = sess.get_inputs()[0]
    in_h, in_w = int(inp.shape[2]), int(inp.shape[3])
    ih, iw = img_rgb.shape[:2]
    scale = min(in_w / iw, in_h / ih)
    nw, nh = int(round(iw * scale)), int(round(ih * scale))
    resized = cv2.resize(img_rgb, (nw, nh), interpolation=cv2.INTER_LINEAR)
    canvas = np.full((in_h, in_w, 3), 114, dtype=np.uint8)
    canvas[:nh, :nw] = resized
    blob = canvas.transpose(2, 0, 1)[None].astype(np.uint8)  # NCHW RGB uint8
    t0 = time.perf_counter()
    outs = sess.run(None, {inp.name: blob})
    ms = (time.perf_counter() - t0) * 1000.0
    boxes = []
    # TI MMDet YOLOX exports either (1, N, 5) [x0,y0,x1,y1,score] + labels, or (1, N, 6)
    dets = outs[0][0] if outs[0].ndim == 3 else outs[0]
    dets = np.atleast_2d(dets)
    for row in dets:
        if len(row) >= 5 and row[4] >= conf_thr:
            x0, y0, x1, y1, sc = row[:5]
            boxes.append((int(x0 / scale), int(y0 / scale), int(x1 / scale), int(y1 / scale), float(sc)))
    return boxes, ms


def run_wechat_qr(net, img_bgr, conf_thr=0.35):
    ih, iw = img_bgr.shape[:2]
    blob = cv2.dnn.blobFromImage(img_bgr, 1.0 / 255.0, (400, 400), (0, 0, 0), swapRB=False, crop=False)
    net.setInput(blob)
    t0 = time.perf_counter()
    out = net.forward()
    ms = (time.perf_counter() - t0) * 1000.0
    boxes = []
    for i in range(out.shape[2]):
        conf = float(out[0, 0, i, 2])
        if conf >= conf_thr:
            x0 = int(out[0, 0, i, 3] * iw)
            y0 = int(out[0, 0, i, 4] * ih)
            x1 = int(out[0, 0, i, 5] * iw)
            y1 = int(out[0, 0, i, 6] * ih)
            boxes.append((x0, y0, x1, y1, conf))
    return boxes, ms


def main():
    ti_path = os.path.join(REF_DIR, "yolox-nano-barcode-detection.onnx")
    wc_proto = os.path.join(REF_DIR, "wechat_qrcode_detect.prototxt")
    wc_model = os.path.join(REF_DIR, "wechat_qrcode_detect.caffemodel")

    print("=== Open-Weight Reference Model Benchmark ===")
    for name, p in [
        ("TI YOLOX-Nano Barcode (ONNX, BSD-3)", ti_path),
        ("OpenCV WeChatQRCode (Caffe, Apache-2.0)", wc_model),
        ("vaivTA YOLOv8n DocLayNet (PT, Apache-2.0)", os.path.join(REF_DIR, "yolov8n_doclaynet_best.pt")),
        ("QL-Printer QlLabelNet (QLN2 Mixed INT8-H, Pure Java)", "res/raw/ql_label_net.bin"),
    ]:
        sz = os.path.getsize(p) if os.path.exists(p) else 0
        print(f"  {name:52s}: {sz/1024:8.1f} KB")

    sess = ort.InferenceSession(ti_path, providers=["CPUExecutionProvider"]) if os.path.exists(ti_path) else None
    wc_net = (cv2.dnn.readNetFromCaffe(wc_proto, wc_model)
              if (hasattr(cv2.dnn, "readNetFromCaffe") and os.path.exists(wc_proto) and os.path.exists(wc_model))
              else None)

    cases = []
    if os.path.exists(SCRATCH_P1):
        img = np.array(Image.open(SCRATCH_P1).convert("RGB"))[652:652 + 1758, 96:96 + 1088]
        cases.append(("Live Amazon Page 1 (UPS Label)", img, (63, 531, 1021, 1200)))
    if os.path.exists(SCRATCH_P2):
        img = np.array(Image.open(SCRATCH_P2).convert("RGB"))[678:678 + 1758, 96:96 + 1088]
        cases.append(("Live Amazon Page 2 (RMA Slip)", img, (86, 75, 1001, 420)))

    for label, rgb, gt_box in cases:
        print(f"\nCase: {label}  GT_full_label={gt_box}")
        if sess is not None:
            ti_boxes, ms = run_ti_yolox(sess, rgb)
            union = None
            if ti_boxes:
                union = (min(b[0] for b in ti_boxes), min(b[1] for b in ti_boxes),
                         max(b[2] for b in ti_boxes), max(b[3] for b in ti_boxes))
            iou = box_iou(union, gt_box) if union else 0.0
            print(f"  TI YOLOX-Nano : {len(ti_boxes)} barcode(s) in {ms:.1f} ms | union={union} | Full-Label IoU={iou:.3f}")
        if wc_net is not None:
            wc_boxes, ms = run_wechat_qr(wc_net, cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR))
            print(f"  WeChatQRCode  : {len(wc_boxes)} QR(s) in {ms:.1f} ms (blind to 1D shipping/RMA barcodes)")

    # Test TI YOLOX-Nano on 25 real Fnhid waybills as an offline inner-barcode check
    ship_dir = "tmp/ql_web_dataset/bad_cases/skewed_waybills"
    fnhids = sorted(f for f in os.listdir(ship_dir) if f.startswith("fnhid_waybill_"))[:25] if os.path.isdir(ship_dir) else []
    if sess is not None and fnhids:
        hits = 0
        for fn in fnhids:
            rgb = np.array(Image.open(os.path.join(ship_dir, fn)).convert("RGB"))
            b, _ = run_ti_yolox(sess, rgb, conf_thr=0.25)
            if b:
                hits += 1
        print(f"\nTI YOLOX-Nano offline barcode recall on Fnhid real waybills: {hits}/{len(fnhids)}")


if __name__ == "__main__":
    main()
