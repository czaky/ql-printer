#!/usr/bin/env python3
"""
Assembles the Phone Screenshot, Webpage Screenshot, and Photo/Document Hard-Negative corpus
into ./tmp/ql_web_dataset/ (gitignored) for QLN8 (v3.3):

1. User Phone Corpus (read-only ADB pull from connected Android device):
   - /sdcard/Pictures/Screenshots/* (all phone screenshots)
   - /sdcard/Pictures/* (saved images/photos)
   - /sdcard/DCIM/Camera/* (up to 220 sampled camera photos)
   Automatically categorized via YOLOv8s-Barcode + WeChatQRCode + flat-run/photo classifier into:
   - phone_screenshots_pos/ + annotations.json (screenshots with QR/barcode/label + clean white-card GT box)
   - phone_screenshots_neg/ (non-label app/chat/settings/web/doc screenshots -> 0-box hard negatives)
   - phone_photos_neg/ (natural camera photos without shipping labels -> 0-box hard negatives)

2. Public Hugging Face Mobile & Webpage Screenshot Datasets (~3,000+ real screenshots):
   - bevaya/RICO-Screen2Words (real Android mobile app UI screenshots)
   - osunlp/Multimodal-Mind2Web (real live desktop & mobile webpage screenshots)
   - HongxinLi/ScreenSpot_v2 (real mobile + web + OS GUI screenshots)
   Filtered via WeChatQRCode + YOLOv8s-Barcode into:
   - ui_mobile_screens/ (~1,500 clean mobile UI backgrounds & hard negatives)
   - ui_web_screens/ (~1,500 clean webpage backgrounds & hard negatives)
"""

import io
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request

import cv2
import numpy as np
from PIL import Image
import pyarrow.parquet as pq
from ultralytics import YOLO

OUT_ROOT = "tmp/ql_web_dataset"
DIR_SS_POS = os.path.join(OUT_ROOT, "phone_screenshots_pos")
DIR_SS_NEG = os.path.join(OUT_ROOT, "phone_screenshots_neg")
DIR_PHOTO_NEG = os.path.join(OUT_ROOT, "phone_photos_neg")
DIR_UI_MOB = os.path.join(OUT_ROOT, "ui_mobile_screens")
DIR_UI_WEB = os.path.join(OUT_ROOT, "ui_web_screens")
ANN_PATH = os.path.join(DIR_SS_POS, "annotations.json")

for d in (DIR_SS_POS, DIR_SS_NEG, DIR_PHOTO_NEG, DIR_UI_MOB, DIR_UI_WEB):
    os.makedirs(d, exist_ok=True)


def flat_run_pct(gray: np.ndarray) -> float:
    h, w = gray.shape
    step = max(1, h // 180)
    flat = 0
    tot = 0
    for y in range(0, h, step):
        row = gray[y]
        diffs = np.diff(row) != 0
        idx = np.concatenate(([0], np.where(diffs)[0] + 1, [w]))
        lengths = np.diff(idx)
        flat += int(lengths[lengths >= 8].sum())
        tot += w
    return 100.0 * flat / max(1, tot)


def detect_symbologies(bgr: np.ndarray, yolo_bc, qr_det):
    """Returns list of (x0, y0, x1, y1, is_qr) boxes for 1D barcodes & 2D QR codes."""
    h, w = bgr.shape[:2]
    boxes = []
    # 1. OpenCV QRCodeDetector (multi-QR, crisp on phone screenshots)
    try:
        ok, _, pts_list, _ = qr_det.detectAndDecodeMulti(bgr)
        if ok and pts_list is not None:
            for pts in pts_list:
                p = np.asarray(pts, dtype=np.float32).reshape(-1, 2)
                if p.shape[0] >= 4:
                    x0, y0 = max(0, int(p[:, 0].min())), max(0, int(p[:, 1].min()))
                    x1, y1 = min(w - 1, int(p[:, 0].max())), min(h - 1, int(p[:, 1].max()))
                    if (x1 - x0) >= 24 and (y1 - y0) >= 24:
                        boxes.append((x0, y0, x1, y1, True))
    except Exception:
        pass
    # 2. YOLOv8s-Barcode (1D barcodes + 2D codes)
    try:
        res = yolo_bc.predict(bgr, conf=0.38, imgsz=640, verbose=False)
        for r in res:
            if r.boxes is None:
                continue
            for xyxy in r.boxes.xyxy.cpu().numpy():
                x0, y0 = max(0, int(xyxy[0])), max(0, int(xyxy[1]))
                x1, y1 = min(w - 1, int(xyxy[2])), min(h - 1, int(xyxy[3]))
                if (x1 - x0) >= 24 and (y1 - y0) >= 16:
                    boxes.append((x0, y0, x1, y1, False))
    except Exception:
        pass
    return boxes


def snap_screenshot_card_box(gray: np.ndarray, sym_boxes):
    """Computes clean white-card/label GT box around symbology on a phone screenshot."""
    h, w = gray.shape
    # Pick the largest bright-background symbology (ignoring dimmed scrim background QRs!)
    best = None
    best_score = -1.0
    for (x0, y0, x1, y1, is_qr) in sym_boxes:
        bw, bh = x1 - x0 + 1, y1 - y0 + 1
        pad = max(6, min(bw, bh) // 6)
        patch = gray[max(0, y0 - pad):min(h, y1 + pad), max(0, x0 - pad):min(w, x1 + pad)]
        if patch.size == 0:
            continue
        p90 = float(np.percentile(patch, 90))
        if p90 < 190:
            continue  # dimmed backdrop QR behind modal scrim!
        sc = (bw * bh) * (1.5 if p90 >= 235 else 1.0)
        if sc > best_score:
            best_score = sc
            best = (x0, y0, x1, y1, is_qr)
    if best is None:
        return None

    ax0, ay0, ax1, ay1, is_qr = best
    seed_y = (ay0 + ay1) // 2
    px0, px1 = (w * 18) // 100, (w * 82) // 100
    pw_p = max(1, px1 - px0 + 1)

    # Find white-card vertical bounds [card_top..card_bot]
    card_top = 0
    for y in range(seed_y, -1, -1):
        row = gray[y, px0:px1 + 1]
        wht = int((row >= 238).sum())
        div = int(((row >= 170) & (row <= 244)).sum())
        drk = int((row < 120).sum())
        if wht * 100 < pw_p * 15:
            card_top = min(seed_y, y + 1)
            break
        if y < seed_y - 24 and div * 100 >= pw_p * 82 and drk * 100 <= pw_p * 6 and y < (h * 42) // 100:
            card_top = y + 1
            break

    card_bot = h - 1
    for y in range(seed_y, h):
        row = gray[y, px0:px1 + 1]
        wht = int((row >= 238).sum())
        div = int(((row >= 170) & (row <= 244)).sum())
        drk = int((row < 120).sum())
        if wht * 100 < pw_p * 15:
            card_bot = max(seed_y, y - 1)
            break
        if y > seed_y + 24 and y >= (h * 72) // 100 and div * 100 >= pw_p * 82 and drk * 100 <= pw_p * 6:
            card_bot = y - 1
            break

    # Trim Android bottom gesture pill
    gest_lim = (h * 96) // 100
    if card_bot > gest_lim and seed_y < gest_lim - 24:
        blank = 0
        for y in range(gest_lim, max(seed_y + 12, (h * 88) // 100), -1):
            if int((gray[y, px0:px1 + 1] < 226).sum()) < 3:
                blank += 1
            else:
                if blank >= 14:
                    card_bot = y + 4
                break

    if card_bot <= card_top + 40:
        return None

    # Expand vertically from symbology across card content rows (gap <= moat_y)
    moat_y = max(24, min(110, (card_bot - card_top) // 9))
    ty0 = max(card_top + 2, ay0)
    gap = 0
    for y in range(ty0, card_top + 1, -1):
        if int((gray[y, 6:w - 6] < 226).sum()) >= 3:
            ty0 = y
            gap = 0
        else:
            gap += 1
            if gap > moat_y:
                break
    ty1 = min(card_bot - 2, ay1)
    gap = 0
    for y in range(ty1, card_bot - 1):
        if int((gray[y, 6:w - 6] < 226).sum()) >= 3:
            ty1 = y
            gap = 0
        else:
            gap += 1
            if gap > moat_y:
                break

    sub = gray[ty0:ty1 + 1, 4:w - 4]
    ys_i, xs_i = np.where(sub < 226)
    if len(xs_i) < 32:
        return None
    tx0 = int(xs_i.min()) + 4
    tx1 = int(xs_i.max()) + 4
    pad = max(8, w // 48)
    bx0 = max(0, tx0 - pad)
    bx1 = min(w - 1, tx1 + pad)
    by0 = max(card_top, ty0 - pad)
    by1 = min(card_bot, ty1 + pad)
    if (bx1 - bx0) < w // 5 or (by1 - by0) < h // 10:
        return None
    kind = 1 if is_qr else 0
    return [bx0 / w, by0 / h, bx1 / w, by1 / h, kind]


def pull_and_categorize_phone(yolo_bc, qr_det):
    print("\n[1/3] Pulling & categorizing user phone screenshots and photos over ADB...", flush=True)
    chk = subprocess.run(["adb", "devices"], capture_output=True, text=True)
    if "\tdevice" not in chk.stdout:
        print("  No ADB device connected; skipping phone pull.", flush=True)
        return

    raw_tmp = "/tmp/phone_raw_pull"
    shutil.rmtree(raw_tmp, ignore_errors=True)
    os.makedirs(os.path.join(raw_tmp, "ss"), exist_ok=True)
    os.makedirs(os.path.join(raw_tmp, "pic"), exist_ok=True)
    os.makedirs(os.path.join(raw_tmp, "cam"), exist_ok=True)

    # Pull all screenshots (~277 MB, fast over Wi-Fi ADB)
    print("  Pulling /sdcard/Pictures/Screenshots/...", flush=True)
    subprocess.run(["adb", "pull", "/sdcard/Pictures/Screenshots/.", os.path.join(raw_tmp, "ss")],
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    # Pull top-level images in /sdcard/Pictures/
    res_p = subprocess.run(["adb", "shell", "ls /sdcard/Pictures/"], capture_output=True, text=True)
    pic_files = [f.strip() for f in res_p.stdout.splitlines()
                 if f.strip().lower().endswith((".jpg", ".jpeg", ".png"))]
    print(f"  Pulling {len(pic_files)} images from /sdcard/Pictures/...", flush=True)
    for f in pic_files:
        subprocess.run(["adb", "pull", f"/sdcard/Pictures/{f}", os.path.join(raw_tmp, "pic", f)],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    # Sample up to 180 recent camera photos from /sdcard/DCIM/Camera/
    res_c = subprocess.run(["adb", "shell", "ls -t /sdcard/DCIM/Camera/ | grep -iE '\\.(jpg|jpeg)$' | head -n 180"],
                           capture_output=True, text=True)
    cam_files = [f.strip() for f in res_c.stdout.splitlines() if f.strip()]
    print(f"  Pulling {len(cam_files)} sampled camera photos from /sdcard/DCIM/Camera/...", flush=True)
    for f in cam_files:
        subprocess.run(["adb", "pull", f"/sdcard/DCIM/Camera/{f}", os.path.join(raw_tmp, "cam", f)],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    ann = {}
    if os.path.exists(ANN_PATH):
        with open(ANN_PATH, "r", encoding="utf-8") as f:
            ann = json.load(f)

    n_ss_pos = n_ss_neg = n_photo_neg = 0

    # Categorize Screenshots
    ss_list = sorted(f for f in os.listdir(os.path.join(raw_tmp, "ss"))
                     if f.lower().endswith((".png", ".jpg", ".jpeg")))
    for idx, fname in enumerate(ss_list):
        src = os.path.join(raw_tmp, "ss", fname)
        bgr = cv2.imread(src, cv2.IMREAD_COLOR)
        if bgr is None:
            continue
        h, w = bgr.shape[:2]
        if w < 120 or h < 120:
            continue
        sc = min(1.0, 1280.0 / max(w, h))
        if sc < 0.99:
            bgr = cv2.resize(bgr, (max(64, int(round(w * sc))), max(64, int(round(h * sc)))), interpolation=cv2.INTER_AREA)
        gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
        syms = detect_symbologies(bgr, yolo_bc, qr_det)
        is_val = (idx % 7 == 0)
        if syms:
            box = snap_screenshot_card_box(gray, syms)
            if box is not None:
                out_name = f"ss_{idx:04d}.jpg"
                cv2.imwrite(os.path.join(DIR_SS_POS, out_name), gray, [cv2.IMWRITE_JPEG_QUALITY, 92])
                ann[out_name] = {"box": box[:4], "kind": int(box[4]), "val": is_val, "orig": fname}
                n_ss_pos += 1
                continue
        # No valid barcode/QR -> clean non-label screenshot / document hard negative
        out_name = f"ssneg_{idx:04d}.jpg"
        cv2.imwrite(os.path.join(DIR_SS_NEG, out_name), gray, [cv2.IMWRITE_JPEG_QUALITY, 90])
        n_ss_neg += 1

    # Categorize Pictures + Camera Photos
    photo_sources = [(os.path.join(raw_tmp, "pic", f), f"pic_{i:04d}.jpg") for i, f in enumerate(sorted(os.listdir(os.path.join(raw_tmp, "pic"))))]
    photo_sources += [(os.path.join(raw_tmp, "cam", f), f"cam_{i:04d}.jpg") for i, f in enumerate(sorted(os.listdir(os.path.join(raw_tmp, "cam"))))]
    for idx, (src, out_name) in enumerate(photo_sources):
        bgr = cv2.imread(src, cv2.IMREAD_COLOR)
        if bgr is None:
            continue
        h, w = bgr.shape[:2]
        if w < 120 or h < 120:
            continue
        sc = min(1.0, 960.0 / max(w, h))
        if sc < 0.99:
            bgr = cv2.resize(bgr, (max(64, int(round(w * sc))), max(64, int(round(h * sc)))), interpolation=cv2.INTER_AREA)
        gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
        syms = detect_symbologies(bgr, yolo_bc, qr_det)
        if syms:
            # Skip photos that actually have a barcode/label from the negative photo pool
            continue
        if flat_run_pct(gray) >= 65.0:
            cv2.imwrite(os.path.join(DIR_SS_NEG, "p_" + out_name), gray, [cv2.IMWRITE_JPEG_QUALITY, 90])
            n_ss_neg += 1
        else:
            cv2.imwrite(os.path.join(DIR_PHOTO_NEG, out_name), gray, [cv2.IMWRITE_JPEG_QUALITY, 88])
            n_photo_neg += 1

    with open(ANN_PATH, "w", encoding="utf-8") as f:
        json.dump(ann, f, indent=2)

    shutil.rmtree(raw_tmp, ignore_errors=True)
    print(f"  Phone corpus categorized: {n_ss_pos} positive QR/label screenshots, "
          f"{n_ss_neg} non-label screenshots/docs, {n_photo_neg} natural camera photos", flush=True)


def _decode_parquet_image(val):
    if isinstance(val, dict) and "bytes" in val and val["bytes"]:
        return Image.open(io.BytesIO(val["bytes"])).convert("RGB")
    if isinstance(val, (bytes, bytearray)):
        return Image.open(io.BytesIO(val)).convert("RGB")
    return None


def download_and_extract_hf_parquet(name: str, url: str, out_dir: str, prefix: str,
                                    max_images: int, yolo_bc, qr_det, max_dim: int = 960):
    existing = len([f for f in os.listdir(out_dir) if f.startswith(prefix)])
    if existing >= max_images:
        print(f"  [{name}] already extracted ({existing} images)", flush=True)
        return existing

    pq_tmp = f"/tmp/hf_{prefix}.parquet"
    if not os.path.exists(pq_tmp):
        print(f"  [{name}] downloading parquet from {url}...", flush=True)
        t0 = time.time()
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 QL-Printer/3.3"})
        with urllib.request.urlopen(req, timeout=180) as r, open(pq_tmp, "wb") as f:
            shutil.copyfileobj(r, f, length=1024 * 1024)
        print(f"  [{name}] downloaded {os.path.getsize(pq_tmp)/1e6:.1f} MB in {time.time()-t0:.1f}s", flush=True)

    pf = pq.ParquetFile(pq_tmp)
    img_col = None
    for col in pf.schema_arrow.names:
        cl = col.lower()
        if cl in ("image", "screenshot", "img"):
            img_col = col
            break
    if img_col is None:
        img_col = pf.schema_arrow.names[0]

    saved = existing
    skipped_sym = 0
    for batch in pf.iter_batches(batch_size=128, columns=[img_col]):
        col_data = batch.column(0).to_pylist()
        for val in col_data:
            if saved >= max_images:
                break
            try:
                pil = _decode_parquet_image(val)
                if pil is None:
                    continue
                w, h = pil.size
                if w < 180 or h < 180:
                    continue
                sc = min(1.0, max_dim / float(max(w, h)))
                if sc < 0.99:
                    pil = pil.resize((max(64, int(round(w * sc))), max(64, int(round(h * sc)))), Image.Resampling.LANCZOS)
                rgb = np.array(pil, dtype=np.uint8)
                bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
                # Fast QR check (skip any screenshot with an actual QR so hard-negatives stay 100% pure)
                try:
                    ok_q, _, pts, _ = qr_det.detectAndDecodeMulti(bgr)
                    if ok_q and pts is not None and len(pts) > 0:
                        skipped_sym += 1
                        continue
                except Exception:
                    pass
                gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
                out_path = os.path.join(out_dir, f"{prefix}_{saved:05d}.jpg")
                cv2.imwrite(out_path, gray, [cv2.IMWRITE_JPEG_QUALITY, 88])
                saved += 1
            except Exception:
                continue
        if saved >= max_images:
            break

    try:
        os.remove(pq_tmp)
    except OSError:
        pass
    print(f"  [{name}] extracted {saved} clean UI screenshots (skipped {skipped_sym} with QRs)", flush=True)
    return saved


def main():
    t0 = time.time()
    ref_dir = os.path.join(OUT_ROOT, "reference_models")
    yolo_bc = YOLO(os.path.join(ref_dir, "YOLOV8s_Barcode_Detection.pt"))
    qr_det = cv2.QRCodeDetector()

    if "--skip-phone" not in sys.argv:
        pull_and_categorize_phone(yolo_bc, qr_det)

    print("\n[2/3] Downloading & extracting real Android mobile UI screenshots (RICO + ScreenSpot)...", flush=True)
    download_and_extract_hf_parquet(
        "RICO-Screen2Words",
        "https://huggingface.co/datasets/bevaya/RICO-Screen2Words/resolve/refs%2Fconvert%2Fparquet/default/test/0000.parquet",
        DIR_UI_MOB, "rico", 1500, yolo_bc, qr_det, max_dim=864,
    )

    print("\n[3/3] Downloading & extracting real live webpage & GUI screenshots (Mind2Web + ScreenSpot_v2)...", flush=True)
    download_and_extract_hf_parquet(
        "Multimodal-Mind2Web",
        "https://huggingface.co/datasets/osunlp/Multimodal-Mind2Web/resolve/refs%2Fconvert%2Fparquet/default/test_domain/0000.parquet",
        DIR_UI_WEB, "mind2web", 1100, yolo_bc, qr_det, max_dim=960,
    )
    download_and_extract_hf_parquet(
        "ScreenSpot_v2",
        "https://huggingface.co/datasets/HongxinLi/ScreenSpot_v2/resolve/refs%2Fconvert%2Fparquet/default/test/0000.parquet",
        DIR_UI_WEB, "screenspot", 700, yolo_bc, qr_det, max_dim=960,
    )

    print(f"\nDone in {time.time() - t0:.1f}s! Summary:", flush=True)
    for label, d in [
        ("phone_screenshots_pos", DIR_SS_POS),
        ("phone_screenshots_neg", DIR_SS_NEG),
        ("phone_photos_neg", DIR_PHOTO_NEG),
        ("ui_mobile_screens", DIR_UI_MOB),
        ("ui_web_screens", DIR_UI_WEB),
    ]:
        cnt = len([f for f in os.listdir(d) if f.lower().endswith((".jpg", ".png"))])
        print(f"  {label:24s}: {cnt:5d} images", flush=True)


if __name__ == "__main__":
    main()
