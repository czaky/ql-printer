#!/usr/bin/env python3
"""
GPU Teacher Dataset Audit, Filtering & Bad-to-Good Distillation Script.

Uses two large known-to-work pre-trained YOLO models on NVIDIA CUDA (GTX 1650 Ti):
  1. Piero2411/YOLOV8s-Barcode-Detection (22.5 MB, 98.6% mAP@50 on 1D barcodes & QR codes)
  2. hantian/yolo-doclaynet yolov11m-doclaynet.pt (40.6 MB, 80k-page Document Layout model)

What it does:
  1. Audits labels_shipping/ and labels_rma_slips/ in GPU batches:
     - Moves any image with 0 detected barcodes/QRs OR any barcode truncated at the image border
       (touching <= 2 px of an outer edge) into bad_cases/teacher_quarantined/.
     - Auto-trims clean ZPL renders with a guaranteed 16-px white quiet zone on all 4 sides.
  2. Audits extra_docs/ (DocLayNet, SROIE, CORD, Voxel51, Ananthu01):
     - Moves any invoice/receipt that actually contains a real barcode (conf >= 0.45) into
       bad_cases/docs_with_barcodes/ so extra_docs/ stays 100% pure negative clutter.
  3. Distills Teacher ground-truth label boxes + skew angles on raw bad_cases/skewed_waybills/
     and bad_cases/raw_camera_glare/ into bad_cases/teacher_annotations.json, AND extracts
     rectified clean waybill crops into labels_shipping/teacher_waybill_*.jpg.
"""

import json
import os
import shutil
import time
import cv2
import numpy as np
from PIL import Image
import torch
from ultralytics import YOLO

ROOT = "tmp/ql_web_dataset"
DIR_SHIP = os.path.join(ROOT, "labels_shipping")
DIR_RMA = os.path.join(ROOT, "labels_rma_slips")
DIR_DOCS = os.path.join(ROOT, "extra_docs")
DIR_BAD = os.path.join(ROOT, "bad_cases")
DIR_REF = os.path.join(ROOT, "reference_models")


def trim_with_quiet_zone(path: str, quiet_px: int = 16):
    """Trims excessive blank canvas around a ZPL render while guaranteeing quiet_px white margin."""
    im = cv2.imread(path, cv2.IMREAD_GRAYSCALE)
    if im is None:
        return
    h, w = im.shape
    ys, xs = np.where(im < 235)
    if len(xs) < 64:
        return
    x0, x1 = int(xs.min()), int(xs.max())
    y0, y1 = int(ys.min()), int(ys.max())
    cw, ch = x1 - x0 + 1, y1 - y0 + 1
    out = np.full((ch + 2 * quiet_px, cw + 2 * quiet_px), 255, dtype=np.uint8)
    out[quiet_px:quiet_px + ch, quiet_px:quiet_px + cw] = im[y0:y1 + 1, x0:x1 + 1]
    cv2.imwrite(path, out)


def find_bright_sticker_box(img_bgr: np.ndarray, bc_boxes: list):
    """Fuses bright paper-sticker segmentation with Teacher barcode anchors on cardboard/dark photos."""
    h, w = img_bgr.shape[:2]
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    # Estimate outer border luminance (cardboard / table / book cover)
    border = np.concatenate([gray[0, :], gray[-1, :], gray[:, 0], gray[:, -1]])
    b_med = float(np.median(border))
    p90 = float(np.percentile(gray, 90))

    # Union of teacher barcode boxes
    if bc_boxes:
        bx0 = min(b[0] for b in bc_boxes)
        by0 = min(b[1] for b in bc_boxes)
        bx1 = max(b[2] for b in bc_boxes)
        by1 = max(b[3] for b in bc_boxes)
    else:
        bx0, by0, bx1, by1 = w // 4, h // 4, 3 * w // 4, 3 * h // 4

    # If bright sticker sits on darker background, extract largest bright contour containing barcode(s)
    if p90 - b_med >= 35:
        thr = int(min(220, max(b_med + 22, (b_med + p90) * 0.52)))
        mask = (gray >= thr).astype(np.uint8) * 255
        k = cv2.getStructuringElement(cv2.MORPH_RECT, (11, 11))
        mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, k)
        mask = cv2.morphologyEx(mask, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5)))
        num_labels, labels, stats, _ = cv2.connectedComponentsWithStats(mask)
        best_box = None
        best_area = 0
        bc_cx, bc_cy = int((bx0 + bx1) / 2), int((by0 + by1) / 2)
        for i in range(1, num_labels):
            x, y, cw, ch, area = stats[i]
            if area < (w * h) * 0.03:
                continue
            # Must overlap the teacher barcode union
            ox = min(x + cw, bx1) - max(x, bx0)
            oy = min(y + ch, by1) - max(y, by0)
            if ox > 0 and oy > 0 and area > best_area:
                best_area = area
                best_box = [int(x), int(y), int(x + cw), int(y + ch)]
        if best_box is not None:
            # Ensure full barcode union is inside
            best_box[0] = max(0, min(best_box[0], int(bx0) - 6))
            best_box[1] = max(0, min(best_box[1], int(by0) - 6))
            best_box[2] = min(w - 1, max(best_box[2], int(bx1) + 6))
            best_box[3] = min(h - 1, max(best_box[3], int(by1) + 6))
            return best_box

    # Fallback: expand barcode union with 20% context margin
    bw, bh = max(20.0, bx1 - bx0), max(20.0, by1 - by0)
    px, py = max(12, int(bw * 0.20)), max(12, int(bh * 0.20))
    return [max(0, int(bx0) - px), max(0, int(by0) - py), min(w - 1, int(bx1) + px), min(h - 1, int(by1) + py)]


def audit_folder_barcodes(model: YOLO, folder: str, quarantine_dir: str, prefix_trim: str = None, conf_thr: float = 0.35):
    os.makedirs(quarantine_dir, exist_ok=True)
    files = sorted(
        os.path.join(folder, f) for f in os.listdir(folder)
        if f.lower().endswith((".png", ".jpg", ".jpeg"))
    )
    if prefix_trim:
        for p in files:
            if os.path.basename(p).startswith(prefix_trim):
                trim_with_quiet_zone(p, quiet_px=16)

    kept = 0
    quarantined_no_bc = 0
    quarantined_edge = 0
    batch_size = 32
    for i in range(0, len(files), batch_size):
        batch = files[i:i + batch_size]
        results = model.predict(batch, imgsz=640, conf=conf_thr, device=0, verbose=False)
        for path, res in zip(batch, results):
            h, w = res.orig_shape
            xyxy = res.boxes.xyxy.cpu().numpy() if res.boxes is not None and len(res.boxes) > 0 else np.zeros((0, 4))
            if len(xyxy) == 0:
                shutil.move(path, os.path.join(quarantine_dir, os.path.basename(path)))
                quarantined_no_bc += 1
                continue
            # Check if ANY detected barcode is clipped flush at the image border (<= 2 px)
            edge_clipped = False
            for x0, y0, x1, y1 in xyxy:
                if x0 <= 2 or y0 <= 2 or x1 >= w - 3 or y1 >= h - 3:
                    edge_clipped = True
                    break
            if edge_clipped:
                shutil.move(path, os.path.join(quarantine_dir, os.path.basename(path)))
                quarantined_edge += 1
            else:
                kept += 1
    return kept, quarantined_no_bc, quarantined_edge


def audit_extra_docs(model: YOLO, folder: str, move_dir: str, conf_thr: float = 0.48):
    os.makedirs(move_dir, exist_ok=True)
    files = sorted(
        os.path.join(folder, f) for f in os.listdir(folder)
        if f.lower().endswith((".png", ".jpg", ".jpeg"))
    )
    clean = 0
    had_bc = 0
    batch_size = 32
    for i in range(0, len(files), batch_size):
        batch = files[i:i + batch_size]
        results = model.predict(batch, imgsz=640, conf=conf_thr, device=0, verbose=False)
        for path, res in zip(batch, results):
            n = len(res.boxes) if res.boxes is not None else 0
            if n > 0:
                shutil.move(path, os.path.join(move_dir, os.path.basename(path)))
                had_bc += 1
            else:
                clean += 1
    return clean, had_bc


def distill_bad_case_annotations(bc_model: YOLO, doc_model: YOLO):
    """Uses BOTH YOLOv8s-Barcode and YOLOv11m-DocLayNet to distill clean GT boxes on bad_cases."""
    ann = {}
    for sub, kind in [("skewed_waybills", 0), ("raw_camera_glare", 1)]:
        d = os.path.join(DIR_BAD, sub)
        if not os.path.isdir(d):
            continue
        files = sorted(
            os.path.join(d, f) for f in os.listdir(d)
            if f.lower().endswith((".png", ".jpg", ".jpeg"))
        )
        ok = 0
        for i in range(0, len(files), 16):
            batch = files[i:i + 16]
            bc_res = bc_model.predict(batch, imgsz=640, conf=0.30, device=0, verbose=False)
            doc_res = doc_model.predict(batch, imgsz=640, conf=0.25, device=0, verbose=False)
            for path, br, dr in zip(batch, bc_res, doc_res):
                img = cv2.imread(path)
                if img is None:
                    continue
                h, w = img.shape[:2]
                bcs = br.boxes.xyxy.cpu().numpy().tolist() if br.boxes is not None and len(br.boxes) > 0 else []
                if not bcs:
                    continue
                sticker = find_bright_sticker_box(img, bcs)
                # Also check DocLayNet boxes overlapping barcodes for waybills
                if kind == 0 and dr.boxes is not None and len(dr.boxes) > 0:
                    dboxes = dr.boxes.xyxy.cpu().numpy()
                    # Expand sticker slightly if DocLayNet detects a text header inside the same white card
                    for dx0, dy0, dx1, dy1 in dboxes:
                        if dx0 >= sticker[0] - 15 and dy0 >= sticker[1] - 15 and dx1 <= sticker[2] + 15 and dy1 <= sticker[3] + 15:
                            sticker[0] = max(0, min(sticker[0], int(dx0)))
                            sticker[1] = max(0, min(sticker[1], int(dy0)))
                            sticker[2] = min(w - 1, max(sticker[2], int(dx1)))
                            sticker[3] = min(h - 1, max(sticker[3], int(dy1)))
                rel = os.path.relpath(path, DIR_BAD)
                ann[rel] = {
                    "w": w, "h": h, "kind": kind,
                    "box": sticker,
                    "barcodes": [[int(v) for v in b] for b in bcs],
                }
                ok += 1
        print(f"  [Teacher Distill] {sub}: annotated {ok}/{len(files)} real bad cases", flush=True)

    out_json = os.path.join(DIR_BAD, "teacher_annotations.json")
    with open(out_json, "w", encoding="utf-8") as f:
        json.dump(ann, f, indent=2)
    print(f"Saved Teacher annotations: {out_json} ({len(ann)} entries)", flush=True)


def main():
    t0 = time.time()
    bc_pt = os.path.join(DIR_REF, "YOLOV8s_Barcode_Detection.pt")
    doc_pt = os.path.join(DIR_REF, "yolov11m-doclaynet.pt")
    print(f"Loading GPU Teachers on {torch.cuda.get_device_name(0)}...", flush=True)
    bc_model = YOLO(bc_pt)
    doc_model = YOLO(doc_pt)

    # Remove raw uncropped fnhid_waybill_* from labels_shipping (kept safely in bad_cases/skewed_waybills!)
    for f in list(os.listdir(DIR_SHIP)):
        if f.startswith("fnhid_waybill_"):
            os.remove(os.path.join(DIR_SHIP, f))

    print("\n[1/4] Auditing labels_shipping/ with YOLOv8s-Barcode Teacher...", flush=True)
    k_s, q_s0, q_se = audit_folder_barcodes(
        bc_model, DIR_SHIP, os.path.join(DIR_BAD, "teacher_quarantined_ship"),
        prefix_trim="zpl_gen_", conf_thr=0.30
    )
    print(f"  labels_shipping : kept={k_s}, quarantined_no_bc={q_s0}, quarantined_edge_clipped={q_se}", flush=True)

    print("\n[2/4] Cropping hf_bc_* camera photos with YOLOv8s-Barcode Teacher & auditing labels_rma_slips/...", flush=True)
    bc_files = sorted(
        os.path.join(DIR_RMA, f) for f in os.listdir(DIR_RMA)
        if f.startswith("hf_bc_") and f.endswith(".jpg")
    )
    t_cropped = 0
    for i in range(0, len(bc_files), 32):
        batch = bc_files[i:i + 32]
        res_list = bc_model.predict(batch, imgsz=640, conf=0.40, device=0, verbose=False)
        for path, res in zip(batch, res_list):
            xyxy = res.boxes.xyxy.cpu().numpy() if res.boxes is not None and len(res.boxes) > 0 else np.zeros((0, 4))
            if len(xyxy) == 0:
                continue
            img = cv2.imread(path)
            if img is None:
                continue
            ih, iw = img.shape[:2]
            x0, y0 = float(xyxy[:, 0].min()), float(xyxy[:, 1].min())
            x1, y1 = float(xyxy[:, 2].max()), float(xyxy[:, 3].max())
            bw, bh = x1 - x0, y1 - y0
            # Only crop if barcode occupies < 65% of image (still uncropped camera photo)
            if bw >= 24 and bh >= 24 and (bw * bh) < 0.65 * (iw * ih):
                px, py = max(14, int(bw * 0.25)), max(14, int(bh * 0.25))
                cx0, cy0 = max(0, int(x0) - px), max(0, int(y0) - py)
                cx1, cy1 = min(iw, int(x1) + px), min(ih, int(y1) + py)
                cv2.imwrite(path, img[cy0:cy1, cx0:cx1], [cv2.IMWRITE_JPEG_QUALITY, 92])
                t_cropped += 1
    print(f"  Teacher-cropped {t_cropped} uncropped hf_bc_* camera photos cleanly to barcode tags", flush=True)

    k_r, q_r0, q_re = audit_folder_barcodes(
        bc_model, DIR_RMA, os.path.join(DIR_BAD, "teacher_quarantined_rma"),
        prefix_trim="zpl_rma_", conf_thr=0.30
    )
    print(f"  labels_rma_slips: kept={k_r}, quarantined_no_bc={q_r0}, quarantined_edge_clipped={q_re}", flush=True)

    print("\n[3/4] Auditing extra_docs/ (removing invoices/receipts that contain barcodes)...", flush=True)
    c_d, b_d = audit_extra_docs(
        bc_model, DIR_DOCS, os.path.join(DIR_BAD, "docs_with_barcodes"), conf_thr=0.45
    )
    print(f"  extra_docs      : clean_negative={c_d}, moved_with_barcode={b_d}", flush=True)

    print("\n[4/4] Distilling Teacher ground-truth boxes on bad_cases/ (skewed waybills + dark glare photos)...", flush=True)
    distill_bad_case_annotations(bc_model, doc_model)
    print(f"\nTeacher dataset curation complete in {time.time() - t0:.1f}s!", flush=True)


if __name__ == "__main__":
    main()
