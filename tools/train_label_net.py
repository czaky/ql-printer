#!/usr/bin/env python3
"""
GPU PyTorch Teacher + Quantization-Aware Student Distillation trainer for QlLabelNet.

Runs on NVIDIA CUDA (e.g., WSL GTX 1650 Ti) using ./tools/.venv:
  Stage 1: Trains a high-capacity FP32 Teacher CNN (~1.05M params, BatchNorm + SiLU + multi-scale
           dilated residuals) on 13,000+ real web shipping labels, waybills, cropped 1D/2D barcode
           & RMA slips, and DocLayNet/SROIE/CORD/invoice backgrounds (102,400 composite pages).
  Stage 2: Distills the Teacher's soft class/orientation/box predictions into the exact 7-layer
           41.8 KB Mixed INT8-H QlLabelNet student with Straight-Through Estimator (STE)
           per-channel INT8 Quantization-Aware Training on layers 0..5 and exact FP32 on Head 6
           (128,000 composite pages).
  Export : Writes QLN2 binary (41,784 bytes) directly to res/raw/ql_label_net.bin, bit-compatible
           with org.qlprint.QlLabelNet.load().
"""

import argparse
import concurrent.futures
import json
import math
import os
import random
import struct
import time
from typing import List, Tuple

import cv2
import numpy as np
from PIL import Image, ImageDraw
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import IterableDataset, DataLoader

MAGIC_V4 = 0x514C4E34
IN_SIZE = 96
IN_CH = 8
GRID = 24
OUT_CH = 12


# ---- Bit-exact feature extractor matching org.qlprint.QlLabelNet.extractFeatures ----

def _hist_pct(hist: np.ndarray, total: int, pct: int) -> int:
    target = max(1, (total * pct + 99) // 100)
    csum = np.cumsum(hist)
    idx = int(np.searchsorted(csum, target, side="left"))
    return min(255, idx)


def extract_features_exact(lum: np.ndarray) -> np.ndarray:
    """Extracts 8x96x96 float32 structural, brightness, anisotropy & sharpness features (QLN4)."""
    h, w = lum.shape
    flat = lum.reshape(-1)
    total_px = h * w
    h_step = max(1, total_px // 8192)
    sample = flat[::h_step]
    hist = np.bincount(sample, minlength=256)
    h_count = int(sample.size)
    p02 = _hist_pct(hist, h_count, 2)
    p90 = _hist_pct(hist, h_count, 90)
    white_pt = max(160, p90 - 4)
    black_pt = min(110, p02 + 4) if (p90 - p02 >= 50) else 0
    span = max(40, white_pt - black_pt)

    lum_f = lum.astype(np.float32)
    v = np.clip(((lum.astype(np.int32) - black_pt) * 255) // span, 0, 255)
    vr = np.empty_like(v)
    vr[:, :-1] = v[:, 1:]
    vr[:, -1] = v[:, -1]
    vd = np.empty_like(v)
    vd[:-1, :] = v[1:, :]
    vd[-1, :] = v[-1, :]
    dx = v - vr
    dy = v - vd
    gx = np.abs(dx)
    gy = np.abs(dy)
    lap = np.abs(dx + dy)

    if (h % IN_SIZE == 0) and (w % IN_SIZE == 0) and (h // IN_SIZE <= 8) and (w // IN_SIZE <= 8):
        ch_h = h // IN_SIZE
        ch_w = w // IN_SIZE
        vc = v.reshape(IN_SIZE, ch_h, IN_SIZE, ch_w)
        gxc = gx.reshape(IN_SIZE, ch_h, IN_SIZE, ch_w)
        gyc = gy.reshape(IN_SIZE, ch_h, IN_SIZE, ch_w)
        lapc = lap.reshape(IN_SIZE, ch_h, IN_SIZE, ch_w)
        rc = lum_f.reshape(IN_SIZE, ch_h, IN_SIZE, ch_w)
        gx_mean = gxc.mean(axis=(1, 3))
        gy_mean = gyc.mean(axis=(1, 3))
        feat = np.empty((IN_CH, IN_SIZE, IN_SIZE), dtype=np.float32)
        feat[0] = (255.0 - vc.mean(axis=(1, 3))) / 255.0
        feat[1] = np.minimum(1.0, gx_mean * (2.5 / 255.0))
        feat[2] = np.minimum(1.0, gy_mean * (2.5 / 255.0))
        feat[3] = (255.0 - vc.min(axis=(1, 3))) / 255.0
        feat[4] = rc.mean(axis=(1, 3)) / 255.0
        feat[5] = np.minimum(1.0, rc.std(axis=(1, 3)) / 96.0)
        feat[6] = 0.5 + 0.5 * ((gx_mean - gy_mean) / (gx_mean + gy_mean + 16.0))
        feat[7] = np.minimum(1.0, lapc.mean(axis=(1, 3)) * (2.0 / 255.0))
        return feat

    feat = np.zeros((IN_CH, IN_SIZE, IN_SIZE), dtype=np.float32)
    for r in range(IN_SIZE):
        y0 = (r * h) // IN_SIZE
        y1 = min(h, max(y0 + 1, ((r + 1) * h) // IN_SIZE))
        sy = max(1, (y1 - y0) // 8)
        ys = slice(y0, y1, sy)
        for c in range(IN_SIZE):
            x0 = (c * w) // IN_SIZE
            x1 = min(w, max(x0 + 1, ((c + 1) * w) // IN_SIZE))
            sx = max(1, (x1 - x0) // 8)
            xs = slice(x0, x1, sx)
            vp = v[ys, xs]
            rp = lum_f[ys, xs]
            gxm = float(gx[ys, xs].mean())
            gym = float(gy[ys, xs].mean())
            feat[0, r, c] = (255.0 - float(vp.mean())) / 255.0
            feat[1, r, c] = min(1.0, gxm * (2.5 / 255.0))
            feat[2, r, c] = min(1.0, gym * (2.5 / 255.0))
            feat[3, r, c] = (255.0 - float(vp.min())) / 255.0
            feat[4, r, c] = float(rp.mean()) / 255.0
            feat[5, r, c] = min(1.0, float(rp.std()) / 96.0)
            feat[6, r, c] = 0.5 + 0.5 * ((gxm - gym) / (gxm + gym + 16.0))
            feat[7, r, c] = min(1.0, float(lap[ys, xs].mean()) * (2.0 / 255.0))
    return feat


# ---- Web Corpus Loader (90/10 train/val split, trimmed & paper-leveled) ----

def _load_one_gray(args) -> np.ndarray:
    path, trim_white, max_dim = args
    try:
        img = Image.open(path).convert("L")
        arr = np.array(img, dtype=np.uint8)
        h, w = arr.shape
        if w < 24 or h < 24:
            return None
        if trim_white:
            ys, xs = np.where(arr < 240)
            if len(xs) > 32:
                x0, x1 = max(0, int(xs.min()) - 4), min(w, int(xs.max()) + 5)
                y0, y1 = max(0, int(ys.min()) - 4), min(h, int(ys.max()) + 5)
                if x1 - x0 > 24 and y1 - y0 > 24:
                    arr = arr[y0:y1, x0:x1]
        h, w = arr.shape
        sc = min(1.0, max_dim / float(max(w, h)))
        if sc < 0.99:
            nw, nh = max(24, int(round(w * sc))), max(24, int(round(h * sc)))
            arr = cv2.resize(arr, (nw, nh), interpolation=cv2.INTER_AREA)
        if trim_white and arr.size > 64:
            p05, p85 = np.percentile(arr, [5, 85])
            if p85 > p05 + 35 and p85 < 248:
                arr = np.clip((arr.astype(np.float32) - p05) * (255.0 / (p85 - p05)), 0, 255).astype(np.uint8)
        return arr
    except Exception:
        return None


def load_corpus(root: str):
    t0 = time.time()
    pools = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=16) as ex:
        for key, sub, trim, mdim in [
            ("ship", "labels_shipping", True, 280),
            ("rma", "labels_rma_slips", True, 240),
            ("docs", "extra_docs", False, 300),
            ("chopped", "bad_cases/chopped_barcodes", False, 240),
        ]:
            d = os.path.join(root, sub)
            files = sorted(
                os.path.join(d, f) for f in os.listdir(d)
                if f.lower().endswith((".png", ".jpg", ".jpeg"))
            ) if os.path.isdir(d) else []
            imgs = [x for x in ex.map(_load_one_gray, [(p, trim, mdim) for p in files]) if x is not None]
            tr, va = [], []
            for idx, im in enumerate(imgs):
                (va if (idx % 10 == 0) else tr).append(im)
            pools[key] = (tr, va)

    # Load Teacher-distilled bad cases (real skewed cardboard waybills & dark/glare camera photos)
    bad_tr, bad_va = [], []
    ann_path = os.path.join(root, "bad_cases", "teacher_annotations.json")
    if os.path.exists(ann_path):
        with open(ann_path, "r", encoding="utf-8") as f:
            ann = json.load(f)
        for idx, (rel, meta) in enumerate(sorted(ann.items())):
            p = os.path.join(root, "bad_cases", rel)
            im = cv2.imread(p, cv2.IMREAD_GRAYSCALE)
            if im is None:
                continue
            h, w = im.shape
            b = meta["box"]
            norm_box = (b[0] / w, b[1] / h, b[2] / w, b[3] / h, int(meta["kind"]))
            # Resize bad-case image to 576x384 or 384x576 (divisible by 96 for exact vectorized features)
            tw, th = (576, 384) if w >= h else (384, 576)
            im_r = cv2.resize(im, (tw, th), interpolation=cv2.INTER_AREA)
            entry = (im_r, norm_box)
            (bad_va if (idx % 10 == 0) else bad_tr).append(entry)
    pools["bad_annotated"] = (bad_tr, bad_va)

    tot = sum(len(a) + len(b) for k, (a, b) in pools.items() if k != "bad_annotated") + len(bad_tr) + len(bad_va)
    print(f"Loaded Teacher-curated corpus ({tot} images in {time.time() - t0:.1f}s): "
          f"ship={len(pools['ship'][0])}/{len(pools['ship'][1])}, "
          f"rma={len(pools['rma'][0])}/{len(pools['rma'][1])}, "
          f"docs={len(pools['docs'][0])}/{len(pools['docs'][1])}, "
          f"bad_teacher={len(bad_tr)}/{len(bad_va)}, chopped={len(pools['chopped'][0])} (train/val)", flush=True)
    return pools


# ---- Fast Page Compositor (web labels/slips + DocLayNet/SROIE/CORD clutter + procedural carriers) ----

def _draw_barcode_1d(img: np.ndarray, x0: int, y0: int, bw: int, bh: int, vertical: bool, rng: random.Random):
    h, w = img.shape
    if vertical:
        cx = x0
        while cx + 4 < x0 + bw:
            bar_w = rng.randint(2, 5)
            gap_w = rng.randint(2, 5)
            x1 = min(w, min(x0 + bw, cx + bar_w))
            img[max(0, y0):min(h, y0 + bh), max(0, cx):x1] = 0
            cx += bar_w + gap_w
    else:
        cy = y0
        while cy + 4 < y0 + bh:
            bar_h = rng.randint(2, 5)
            gap_h = rng.randint(2, 5)
            y1 = min(h, min(y0 + bh, cy + bar_h))
            img[max(0, cy):y1, max(0, x0):min(w, x0 + bw)] = 0
            cy += bar_h + gap_h


def _draw_qr(img: np.ndarray, x0: int, y0: int, sz: int, rng: random.Random):
    h, w = img.shape
    mod = max(3, sz // 19)
    n = sz // mod
    for r in range(n):
        for c in range(n):
            finder = (r < 5 and c < 5) or (r < 5 and c >= n - 5) or (r >= n - 5 and c < 5)
            dark = (r in (0, 4, n - 1) or c in (0, 4, n - 1) or (1 <= r % 5 <= 3 and 1 <= c % 5 <= 3)) if finder else (rng.random() < 0.5)
            if dark:
                img[max(0, y0 + r * mod):min(h, y0 + (r + 1) * mod),
                    max(0, x0 + c * mod):min(w, x0 + (c + 1) * mod)] = 0


def _draw_border(img: np.ndarray, x0: int, y0: int, x1: int, y1: int, style: int, rng: random.Random):
    if style == 0:
        return
    h, w = img.shape
    gray = rng.randint(75, 155) if style == 3 else rng.randint(0, 45)
    dash = 9999 if style == 1 else (rng.randint(5, 10) if style == 2 else rng.randint(2, 3))
    gap = 0 if style == 1 else rng.randint(4, 9)
    per = max(1, dash + gap)
    thick = 2 if (style == 1 and rng.random() < 0.5) else 1
    xs = np.arange(max(0, x0), min(w, x1 + 1))
    m_x = ((xs - x0) % per) < dash
    for t in range(thick):
        if 0 <= y0 + t < h:
            img[y0 + t, xs[m_x]] = gray
        if 0 <= y1 - t < h:
            img[y1 - t, xs[m_x]] = gray
    ys = np.arange(max(0, y0), min(h, y1 + 1))
    m_y = ((ys - y0) % per) < dash
    for t in range(thick):
        if 0 <= x0 + t < w:
            img[ys[m_y], x0 + t] = gray
        if 0 <= x1 - t < w:
            img[ys[m_y], x1 - t] = gray


def _draw_text_lines(img: np.ndarray, x: int, y: int, max_w: int, n_lines: int, rng: random.Random):
    h, w = img.shape
    for i in range(n_lines):
        ly = y + i * rng.randint(15, 22)
        if ly >= h - 14:
            break
        line_w = min(max_w, rng.randint(max(40, max_w // 2), max(41, max_w)))
        # Simulate crisp horizontal text words
        cx = x
        while cx < x + line_w - 10:
            ww = rng.randint(10, 42)
            ex = min(w - 2, min(x + line_w, cx + ww))
            cv2.line(img, (cx, ly), (ex, ly), rng.randint(15, 65), rng.randint(1, 2))
            if rng.random() < 0.7:
                cv2.line(img, (cx, ly - 4), (ex - 2, ly - 4), rng.randint(35, 95), 1)
            cx = ex + rng.randint(4, 10)


def _draw_cut_line(img: np.ndarray, x0: int, x1: int, y: int, solid: bool):
    h, w = img.shape
    if y < 2 or y >= h - 2:
        return
    if solid:
        img[y:y + 2, max(0, x0):min(w, x1)] = 85
    else:
        xs = np.arange(max(0, x0), min(w, x1))
        img[y, xs[(xs % 9) < 3]] = 90


def _blit(page: np.ndarray, asset: np.ndarray, lx: int, ly: int, dw: int, dh: int, rot_mode: int, multiply: bool = False):
    if rot_mode == 1:
        src = np.rot90(asset, 1)  # 90 CCW
    elif rot_mode == 2:
        src = np.rot90(asset, 2)  # 180
    elif rot_mode == 3:
        src = np.rot90(asset, 3)  # 90 CW
    else:
        src = asset
    resized = cv2.resize(src, (max(2, dw), max(2, dh)), interpolation=cv2.INTER_AREA)
    ph, pw = page.shape
    x0, y0 = max(0, lx), max(0, ly)
    x1, y1 = min(pw, lx + dw), min(ph, ly + dh)
    if x1 <= x0 or y1 <= y0:
        return
    sub = resized[y0 - ly:y1 - ly, x0 - lx:x1 - lx]
    if multiply:
        page[y0:y1, x0:x1] = np.minimum(page[y0:y1, x0:x1], sub)
    else:
        page[y0:y1, x0:x1] = sub


def _make_procedural_label(lw: int, lh: int, carrier: int, border_style: int, rng: random.Random) -> np.ndarray:
    lbl = np.full((lh, lw), 255, dtype=np.uint8)
    pad = max(6, lw // 28)
    if carrier == 0:  # UPS / Amazon Ground (with MaxiCode bullseye or QR)
        _draw_text_lines(lbl, pad + 6, pad + 18, lw - 2 * pad - 12, 3, rng)
        lbl[lh * 28 // 100:lh * 28 // 100 + 3, pad:lw - pad] = 0
        if rng.random() < 0.55:
            # Concentric 3-ring UPS MaxiCode bullseye
            bsz = max(28, lw // 5)
            bcx, bcy = pad + 6 + bsz // 2, lh * 31 // 100 + bsz // 2
            cv2.circle(lbl, (bcx, bcy), max(10, bsz // 2 - 2), 0, 2)
            cv2.circle(lbl, (bcx, bcy), max(6, bsz // 3), 0, 2)
            cv2.circle(lbl, (bcx, bcy), max(3, bsz // 7), 0, -1)
        else:
            _draw_qr(lbl, pad + 6, lh * 31 // 100, max(28, lw // 5), rng)
        _draw_text_lines(lbl, pad + lw // 4, lh * 34 // 100, lw * 65 // 100, 2, rng)
        lbl[lh * 46 // 100:lh * 46 // 100 + 6, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 12, lh * 57 // 100, lw - 2 * pad - 24, lh * 15 // 100, True, rng)
        lbl[lh * 75 // 100:lh * 75 // 100 + 4, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 18, lh * 82 // 100, lw - 2 * pad - 50, lh * 12 // 100, True, rng)
    elif carrier == 1:  # FedEx
        _draw_text_lines(lbl, pad + 6, pad + 18, lw - 2 * pad - 12, 3, rng)
        for r in range(0, max(12, lh * 15 // 100), 4):
            _draw_barcode_1d(lbl, pad + 6, lh * 23 // 100 + r, lw * 64 // 100, 3, True, rng)
        cv2.rectangle(lbl, (lw - pad - lw // 5, lh * 23 // 100), (lw - pad - 4, lh * 38 // 100), 0, 2)
        lbl[lh * 43 // 100:lh * 43 // 100 + 4, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 12, lh * 56 // 100, lw - 2 * pad - 24, lh * 28 // 100, True, rng)
    elif carrier == 2:  # USPS
        sq = max(24, lw // 5)
        cv2.rectangle(lbl, (pad, pad), (pad + sq, pad + sq), 0, 2)
        lbl[pad + sq + 6:pad + sq + 10, pad:lw - pad] = 0
        _draw_text_lines(lbl, pad + 8, pad + sq + 26, lw - 2 * pad - 16, 4, rng)
        _draw_qr(lbl, lw - pad - lw // 6, lh * 43 // 100, max(24, lw // 6 - 4), rng)
        lbl[lh * 66 // 100:lh * 66 // 100 + 5, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 16, lh * 73 // 100, lw - 2 * pad - 32, lh * 17 // 100, True, rng)
        lbl[lh * 93 // 100:lh * 93 // 100 + 5, pad:lw - pad] = 0
    else:  # DHL Express
        lbl[pad:pad + max(18, lh // 10), pad:lw - pad] = 0
        _draw_qr(lbl, lw - pad - lw // 5, lh * 18 // 100, max(24, lw // 5 - 4), rng)
        _draw_text_lines(lbl, pad + 8, lh * 22 // 100, lw * 65 // 100, 3, rng)
        _draw_barcode_1d(lbl, pad + 12, lh * 42 // 100, lw - 2 * pad - 24, lh * 13 // 100, True, rng)
        _draw_barcode_1d(lbl, pad + 12, lh * 60 // 100, lw - 2 * pad - 24, lh * 13 // 100, True, rng)
        _draw_barcode_1d(lbl, pad + 12, lh * 78 // 100, lw - 2 * pad - 24, lh * 13 // 100, True, rng)
    _draw_border(lbl, 1, 1, lw - 2, lh - 2, border_style, rng)
    return lbl


def generate_page(rng: random.Random, pools, is_val: bool):
    """Generates a 384x512 or 512x384 page + ground-truth boxes [(x0,y0,x1,y1,kind,rot90,stretched)]."""
    ship_pool = pools["ship"][1 if is_val else 0]
    rma_pool = pools["rma"][1 if is_val else 0]
    doc_pool = pools["docs"][1 if is_val else 0]
    bad_pool = pools.get("bad_annotated", ([], []))[1 if is_val else 0]
    chopped_pool = pools.get("chopped", ([], []))[0]

    # 12% real Teacher-distilled bad cases (skewed cardboard waybills & dark/glare camera barcode photos)
    if bad_pool and rng.random() < 0.12:
        im_r, (bx0, by0, bx1, by1, kind) = bad_pool[rng.randrange(len(bad_pool))]
        page = im_r.copy()
        if rng.random() < 0.5:
            page = np.flip(page, axis=1).copy()
            bx0, bx1 = 1.0 - bx1, 1.0 - bx0
        if rng.random() < 0.35:
            blk = rng.randint(0, 35)
            wht = rng.randint(210, 255)
            page = (blk + (page.astype(np.int32) * (wht - blk)) // 255).astype(np.uint8)
        ph, pw = page.shape
        rot90 = ((bx1 - bx0) * pw) > ((by1 - by0) * ph * 1.15)
        # (x0, y0, x1, y1, kind, rot90, rot180, gt_ang, gt_log_asp, gt_illum, gt_sharp)
        return extract_features_exact(page), [(bx0, by0, bx1, by1, kind, rot90, False, 0.0, 0.0, 0.90, 0.25)]

    # 15% synthetic dark-cardboard / skewed (+-22 deg) / small-to-large / glare-spotted sticker cases
    if rng.random() < 0.15:
        landscape = rng.random() < 0.45
        pw, ph = (576, 384) if landscape else (384, 576)
        bg_lum = rng.randint(35, 165)
        page = np.full((ph, pw), bg_lum, dtype=np.uint8)
        grad = np.linspace(-20, 20, pw, dtype=np.int16)[None, :]
        page = np.clip(page.astype(np.int16) + grad, 10, 205).astype(np.uint8)
        if rng.random() < 0.45:
            seam_x = rng.randint(pw // 4, pw * 3 // 4)
            cv2.line(page, (seam_x, 0), (seam_x + rng.randint(-30, 30), ph - 1), max(10, bg_lum - 28), rng.randint(2, 4))
        lbl = ship_pool[rng.randrange(len(ship_pool))] if rng.random() < 0.72 else rma_pool[rng.randrange(len(rma_pool))]
        kind = 0 if lbl.shape[0] >= lbl.shape[1] * 0.9 else 1
        rot = rng.choice([0, 1, 2, 3])
        sideways = rot in (1, 3)
        upside = rot in (2, 3)
        src = np.rot90(lbl, rot)
        sh, sw = src.shape
        asp = max(0.5, min(2.1, sw / max(1.0, sh)))
        dw = max(72, min(pw - 48, int(round(pw * rng.uniform(0.20, 0.80)))))
        dh = max(68, min(ph - 48, int(round(dw / asp))))
        dw = max(72, min(pw - 48, int(round(dh * asp))))
        card = np.full((dh + 12, dw + 12), rng.randint(232, 255), dtype=np.uint8)
        card[6:6 + dh, 6:6 + dw] = cv2.resize(src, (dw, dh), interpolation=cv2.INTER_AREA)
        angle = rng.uniform(-22.0, 22.0)
        ch, cw = card.shape
        M = cv2.getRotationMatrix2D((cw / 2.0, ch / 2.0), angle, 1.0)
        cos_a, sin_a = abs(M[0, 0]), abs(M[0, 1])
        nw = int(ch * sin_a + cw * cos_a)
        nh = int(ch * cos_a + cw * sin_a)
        M[0, 2] += (nw / 2.0) - cw / 2.0
        M[1, 2] += (nh / 2.0) - ch / 2.0
        rot_card = cv2.warpAffine(card, M, (nw, nh), borderValue=bg_lum)
        rot_mask = cv2.warpAffine(np.full((ch, cw), 255, dtype=np.uint8), M, (nw, nh), borderValue=0)
        if nw < pw - 16 and nh < ph - 16:
            lx = rng.randint(8, pw - nw - 8)
            ly = rng.randint(8, ph - nh - 8)
            m = rot_mask > 128
            page[ly:ly + nh, lx:lx + nw][m] = rot_card[m]
            gt_illum = 0.85
            if rng.random() < 0.40:
                gx_c = rng.randint(lx, lx + nw)
                gy_c = rng.randint(ly, ly + nh)
                rad = rng.randint(24, 72)
                glare = np.zeros((ph, pw), dtype=np.uint8)
                cv2.circle(glare, (gx_c, gy_c), rad, rng.randint(45, 115), -1)
                glare = cv2.GaussianBlur(glare, (0, 0), rad * 0.45)
                page = np.clip(page.astype(np.int16) + glare.astype(np.int16), 0, 255).astype(np.uint8)
                gt_illum = 1.0
            gt_sharp = 0.0
            if rng.random() < 0.30:
                sig = rng.uniform(0.8, 1.8)
                page = cv2.GaussianBlur(page, (0, 0), sig)
                gt_sharp = min(1.0, sig / 1.8)
            gt_ang = max(-1.0, min(1.0, angle / 25.0))
            return extract_features_exact(page), [(lx / pw, ly / ph, (lx + nw) / pw, (ly + nh) / ph,
                                                   kind, sideways, upside, gt_ang, 0.0, gt_illum, gt_sharp)]

    use_web = (rng.random() < 0.76)
    mode = rng.randint(0, 12) if use_web else rng.randint(0, 8)
    landscape = (use_web and (mode == 5 or (mode == 0 and rng.random() < 0.2))) or ((not use_web) and mode == 5 and rng.random() < 0.5)
    pw, ph = (576, 384) if landscape else (384, 576)
    page = np.full((ph, pw), rng.randint(246, 255), dtype=np.uint8)

    # Optional browser URL header/footer
    if rng.random() < 0.65:
        _draw_text_lines(page, 12, 12, pw - 24, 1, rng)
        _draw_text_lines(page, 12, ph - 14, 90, 1, rng)

    boxes = []

    if use_web:
        # Modes 9, 10: Real DocLayNet/SROIE/CORD/invoice hard negative (ZERO labels!)
        if mode in (9, 10):
            doc = doc_pool[rng.randrange(len(doc_pool))]
            pad = rng.randint(8, 22)
            _blit(page, doc, pad, 20, pw - 2 * pad, ph - 40, 0, multiply=True)
        # Modes 11, 12: Real-font plain-text paragraph / bordered-table hard negative (ZERO labels!)
        elif mode in (11, 12):
            if mode == 12 and rng.random() < 0.55:
                cv2.rectangle(page, (20, 48), (pw - 20, ph // 2), rng.randint(40, 120), 1)
                cv2.line(page, (20, 78), (pw - 20, 78), 80, 1)
            font_sc = rng.uniform(0.38, 0.52)
            step_y = rng.randint(20, 28)
            for r in range(rng.randint(10, 18)):
                ly = 44 + r * step_y
                if ly >= ph - 20:
                    break
                txt = f"Plain document paragraph line {r + 1} without any barcode."
                cv2.putText(page, txt, (22, ly), cv2.FONT_HERSHEY_SIMPLEX, font_sc, rng.randint(0, 40), 1, cv2.LINE_AA)
        elif mode in (0, 1, 2):
            # Single real shipping label: 4 orientations, continuous aspect squeeze (32%), clutter
            lbl = ship_pool[rng.randrange(len(ship_pool))]
            rot = rng.randint(0, 3)
            sideways = rot in (1, 3)
            upside = rot in (2, 3)
            stretched = (rng.random() < 0.32)
            bh_src, bw_src = lbl.shape
            aspect_fix = 1.0
            if stretched:
                aspect_fix = rng.uniform(0.48, 0.78) if rng.random() < 0.42 else rng.uniform(1.28, 2.15)
            upright_wh = (bw_src / max(1.0, bh_src)) * aspect_fix
            asp = (1.0 / max(0.25, upright_wh)) if sideways else upright_wh
            asp = max(0.42, min(2.40, asp))
            dw = max(96, min(pw - 24, int(round(pw * rng.uniform(0.34, 0.90)))))
            dh = max(96, min(ph - 76, int(round(dw / asp))))
            dw = max(96, min(pw - 24, int(round(dh * asp))))
            # Compute actual realized aspect_fix after clamping dw, dh to page bounds
            actual_uwh = (dh / max(1.0, dw)) if sideways else (dw / max(1.0, dh))
            true_uwh = bw_src / max(1.0, bh_src)
            realized_fix = max(0.43, min(2.34, actual_uwh / max(0.25, true_uwh))) if stretched else 1.0
            gt_log_asp = max(-1.0, min(1.0, math.log(realized_fix) / 0.85))
            lx = rng.randint(10, max(10, pw - dw - 10))
            ly = rng.randint(24, max(24, ph - dh - 36))

            # Extra text, notices, cut lines & real DocLayNet/SROIE/CORD clutter in free space
            if ly >= 85:
                _draw_text_lines(page, 18, 30, pw - 36, min(4, (ly - 35) // 18), rng)
            if ph - (ly + dh) >= 60:
                if rng.random() < 0.65:
                    _draw_cut_line(page, 18, pw - 18, ly + dh + rng.randint(12, 24), rng.random() < 0.5)
                _draw_text_lines(page, 18, ly + dh + 36, pw - 36, min(4, (ph - ly - dh - 44) // 18), rng)
            if rng.random() < 0.60:
                doc = doc_pool[rng.randrange(len(doc_pool))]
                if ph - (ly + dh) >= 120:
                    _blit(page, doc, 14, ly + dh + 26, pw - 28, ph - (ly + dh) - 38, 0, multiply=True)
                elif ly >= 130:
                    _blit(page, doc, 14, 24, pw - 28, ly - 38, 0, multiply=True)
                elif pw - (lx + dw) >= 120:
                    _blit(page, doc, lx + dw + 16, 26, pw - (lx + dw) - 24, ph - 52, 0, multiply=True)
                elif lx >= 120:
                    _blit(page, doc, 12, 26, lx - 24, ph - 52, 0, multiply=True)

            _blit(page, lbl, lx, ly, dw, dh, rot, multiply=False)
            _draw_border(page, lx, ly, lx + dw - 1, ly + dh - 1, rng.randint(0, 3), rng)
            if chopped_pool and rng.random() < 0.18:
                frag = chopped_pool[rng.randrange(len(chopped_pool))]
                fh, fw = frag.shape
                strip = frag[fh * 3 // 4:, :fw // 2]
                if ly >= 72:
                    _blit(page, strip, rng.randint(0, pw // 2), 0, min(110, pw // 3), min(38, ly - 16), 0, multiply=True)
                elif ph - (ly + dh) >= 72:
                    sh_f = min(38, ph - (ly + dh) - 16)
                    _blit(page, strip, rng.randint(0, pw // 2), ph - sh_f, min(110, pw // 3), sh_f, 0, multiply=True)
            boxes.append((lx / pw, ly / ph, (lx + dw) / pw, (ly + dh) / ph,
                          0, sideways, upside, 0.0, gt_log_asp, 0.0, 0.0))
        elif mode in (3, 4):
            # Single real RMA slip / cropped 1D/2D barcode tag
            slip = rma_pool[rng.randrange(len(rma_pool))]
            rot = 0 if rng.random() < 0.78 else rng.choice([1, 3])
            sideways = rot in (1, 3)
            bh_src, bw_src = slip.shape
            asp = (bh_src / max(1.0, bw_src)) if sideways else (bw_src / max(1.0, bh_src))
            asp = max(0.65, min(3.0, asp))
            dw = max(112, min(pw - 24, int(round(pw * rng.uniform(0.45, 0.88)))))
            dh = max(78, min(int(ph * 0.52), int(round(dw / asp))))
            lx = rng.randint(12, max(12, pw - dw - 12))
            ly = rng.randint(26, max(26, ph - dh - 48))
            if ph - (ly + dh) >= 95 and rng.random() < 0.5:
                _draw_text_lines(page, 18, ly + dh + 30, pw - 36, 3, rng)
            _blit(page, slip, lx, ly, dw, dh, rot, multiply=False)
            _draw_border(page, lx, ly, lx + dw - 1, ly + dh - 1, 1 if rng.random() < 0.35 else 0, rng)
            boxes.append((lx / pw, ly / ph, (lx + dw) / pw, (ly + dh) / ph, 1, dw > dh * 1.12, False))
        elif mode == 5:
            # Landscape 2-up (2 real labels, or 1 label + 1 DocLayNet/invoice half)
            two_lbls = rng.random() < 0.60
            lw = int(round(pw * rng.uniform(0.36, 0.42)))
            lh = int(round(ph * rng.uniform(0.70, 0.84)))
            y0 = (ph - lh) // 2
            x1 = rng.randint(16, 32)
            x2 = pw - lw - rng.randint(16, 32)
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], x1, y0, lw, lh, rng.choice([0, 2]))
            _draw_border(page, x1, y0, x1 + lw - 1, y0 + lh - 1, rng.randint(0, 3), rng)
            boxes.append((x1 / pw, y0 / ph, (x1 + lw) / pw, (y0 + lh) / ph, 0, False, False))
            if two_lbls:
                _blit(page, ship_pool[rng.randrange(len(ship_pool))], x2, y0, lw, lh, rng.choice([0, 2]))
                _draw_border(page, x2, y0, x2 + lw - 1, y0 + lh - 1, rng.randint(0, 3), rng)
                boxes.append((x2 / pw, y0 / ph, (x2 + lw) / pw, (y0 + lh) / ph, 0, False, False))
            else:
                _blit(page, doc_pool[rng.randrange(len(doc_pool))], x2, y0, lw, lh, 0, multiply=True)
        elif mode in (6, 7):
            # 1-page combined return sheet: shipping label + tear line + RMA slip (2 boxes!)
            lw = int(round(pw * rng.uniform(0.72, 0.88)))
            lh = int(round(lw * rng.uniform(0.62, 0.72)))
            lx = (pw - lw) // 2
            ly = rng.randint(36, 64)
            cut_y = ly + lh + 18
            _draw_cut_line(page, 16, pw - 16, cut_y, rng.random() < 0.5)
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], lx, ly, lw, lh, rng.choice([1, 3]))
            _draw_border(page, lx, ly, lx + lw - 1, ly + lh - 1, rng.randint(1, 3), rng)
            sy = cut_y + 18
            sh = min(140, max(82, ph - sy - 26))
            sw = int(round(pw * rng.uniform(0.64, 0.86)))
            sx = (pw - sw) // 2
            _blit(page, rma_pool[rng.randrange(len(rma_pool))], sx, sy, sw, sh, 0)
            boxes.append((lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph, 0, True, False))
            boxes.append((sx / pw, sy / ph, (sx + sw) / pw, (sy + sh) / ph, 1, sw > sh * 1.12, False))
        else:
            # Mode 8: 2-up stacked portrait labels
            lw = int(round(pw * rng.uniform(0.74, 0.88)))
            lh = int(round(ph * 0.36))
            x0 = (pw - lw) // 2
            y1 = rng.randint(28, 44)
            y2 = y1 + lh + rng.randint(34, 52)
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], x0, y1, lw, lh, rng.choice([1, 3]))
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], x0, y2, lw, lh, rng.choice([1, 3]))
            _draw_border(page, x0, y1, x0 + lw - 1, y1 + lh - 1, rng.randint(0, 2), rng)
            _draw_border(page, x0, y2, x0 + lw - 1, y2 + lh - 1, rng.randint(0, 2), rng)
            boxes.append((x0 / pw, y1 / ph, (x0 + lw) / pw, (y1 + lh) / ph, 0, True, False))
            boxes.append((x0 / pw, y2 / ph, (x0 + lw) / pw, (y2 + lh) / ph, 0, True, False))
    else:
        # Procedural multi-carrier templates (Amazon, FedEx, UPS, USPS L-quadrant, DHL, QR card, plain negative)
        if mode == 8:
            _draw_text_lines(page, 24, 40, pw - 48, 18, rng)
        elif mode == 0:  # Amazon / UPS / FedEx half-sheet with instructions + tear line
            rot90 = rng.random() < 0.72
            carrier = rng.randint(0, 3)
            _draw_text_lines(page, 20, 34, pw - 40, 4, rng)
            if rot90:
                lw = int(pw * rng.uniform(0.76, 0.90))
                lh = int(lw * rng.uniform(0.64, 0.74))
                lx = (pw - lw) // 2
                ly = rng.randint(130, max(131, ph - lh - 70))
                lbl = _make_procedural_label(lh, lw, carrier, rng.randint(1, 3), rng)
                _blit(page, lbl, lx, ly, lw, lh, 1)
            else:
                lw = int(pw * rng.uniform(0.48, 0.64))
                lh = int(lw * rng.uniform(1.35, 1.55))
                lx = rng.randint(18, max(19, pw - lw - 18))
                ly = rng.randint(120, max(121, ph - lh - 30))
                lbl = _make_procedural_label(lw, lh, carrier, rng.randint(1, 3), rng)
                _blit(page, lbl, lx, ly, lw, lh, 0)
            if ly + lh + 48 < ph:
                _draw_text_lines(page, 20, ly + lh + 16, pw - 40, 2, rng)
                _draw_cut_line(page, lx, lx + lw, ly + lh + 42, False)
            boxes.append((lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph, 0, rot90, False))
        elif mode == 1:  # Amazon Page 2 RMA Slip
            sx = rng.randint(24, 52)
            sw = pw - 2 * sx
            sy = rng.randint(32, 56)
            sh = rng.randint(110, 175)
            _draw_barcode_1d(page, sx + sw // 6, sy + 14, sw * 2 // 3, sh * 42 // 100, True, rng)
            cv2.rectangle(page, (sx, sy + sh * 54 // 100), (sx + sw, sy + sh), 170, 1)
            _draw_text_lines(page, sx + 8, sy + sh * 68 // 100, sw - 16, 2, rng)
            boxes.append((sx / pw, sy / ph, (sx + sw) / pw, (sy + sh) / ph, 1, sw > sh, False))
        elif mode == 3:  # USPS / Shopify L-shaped quadrant
            lw = int(pw * rng.uniform(0.42, 0.48))
            lh = int(ph * rng.uniform(0.44, 0.50))
            lx, ly = 18, 28
            lbl = _make_procedural_label(lw, lh, rng.choice([2, 3]), rng.randint(0, 1), rng)
            _blit(page, lbl, lx, ly, lw, lh, 0)
            _draw_text_lines(page, lx + lw + 28, 40, pw - (lx + lw + 42), 7, rng)
            _draw_text_lines(page, 18, ly + lh + 38, pw - 36, 6, rng)
            boxes.append((lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph, 0, False, False))
        elif mode == 6:  # QR dropoff card (35% chance of landscape/narrow aspect squeeze!)
            cw = int(pw * rng.uniform(0.36, 0.48))
            ch = int(cw * rng.uniform(1.05, 1.25))
            qr_card = np.full((ch, cw), 255, dtype=np.uint8)
            _draw_qr(qr_card, cw // 6, 16, cw * 2 // 3, rng)
            _draw_text_lines(qr_card, 10, ch - 22, cw - 20, 1, rng)
            sq_fix = rng.uniform(1.30, 2.00) if rng.random() < 0.35 else 1.0
            dw = min(pw - 24, int(round(cw * math.sqrt(sq_fix))))
            dh = max(76, int(round(ch / math.sqrt(sq_fix))))
            realized = (dw / max(1.0, dh)) / (cw / max(1.0, ch))
            gt_log_asp = max(-1.0, min(1.0, math.log(realized) / 0.85)) if sq_fix > 1.05 else 0.0
            cx, cy = (pw - dw) // 2, rng.randint(135, max(136, ph - dh - 70))
            _draw_text_lines(page, 20, 34, pw - 40, 3, rng)
            _blit(page, qr_card, cx, cy, dw, dh, 0, multiply=False)
            _draw_text_lines(page, 20, cy + dh + 36, pw - 40, 3, rng)
            boxes.append((cx / pw, cy / ph, (cx + dw) / pw, (cy + dh) / ph, 1, False, False, 0.0, gt_log_asp, 0.0, 0.0))
        else:  # Borderless FedEx / DHL half-sheet with mid-page fold line
            lw = int(pw * rng.uniform(0.72, 0.86))
            lh = int(lw * rng.uniform(0.62, 0.72))
            lx, ly = (pw - lw) // 2, rng.randint(28, 52)
            lbl = _make_procedural_label(lh, lw, rng.choice([1, 3]), 0, rng)
            _blit(page, lbl, lx, ly, lw, lh, 1)
            _draw_cut_line(page, 16, pw - 16, ly + lh + 26, rng.random() < 0.6)
            _draw_text_lines(page, 20, ly + lh + 50, pw - 40, 5, rng)
            boxes.append((lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph, 0, True, False))

    # Realistic illumination (shadow/glare) & blur/low-res degradations with restoration ground truth!
    gt_illum = 0.0
    gt_sharp = 0.0
    if rng.random() < 0.28:
        # Directional shadow gradient / phone shadow / dim contrast
        if rng.random() < 0.65:
            shade_lo = rng.randint(95, 165)
            shade_hi = rng.randint(215, 255)
            if rng.random() < 0.5:
                ramp = np.linspace(shade_lo, shade_hi, pw, dtype=np.float32)[None, :] / 255.0
            else:
                ramp = np.linspace(shade_lo, shade_hi, ph, dtype=np.float32)[:, None] / 255.0
            page = np.clip(page.astype(np.float32) * ramp, 0, 255).astype(np.uint8)
            gt_illum = min(1.0, (255.0 - shade_lo) / 145.0)
        else:
            blk = rng.randint(25, 85)
            wht = rng.randint(180, 232)
            page = (blk + (page.astype(np.int32) * (wht - blk)) // 255).astype(np.uint8)
            gt_illum = 0.65

    if rng.random() < 0.26:
        # Optical defocus blur or downscale-upscale low-res screenshot blur
        if rng.random() < 0.55:
            sig = rng.uniform(0.9, 2.0)
            page = cv2.GaussianBlur(page, (0, 0), sig)
            gt_sharp = min(1.0, sig / 1.9)
        else:
            sc = rng.uniform(0.42, 0.66)
            small = cv2.resize(page, (max(48, int(pw * sc)), max(48, int(ph * sc))), interpolation=cv2.INTER_AREA)
            page = cv2.resize(small, (pw, ph), interpolation=cv2.INTER_LINEAR)
            gt_sharp = min(1.0, (0.78 - sc) / 0.36)

    # Normalize all box tuples to 11 elements:
    # (x0, y0, x1, y1, kind, rot90, rot180, gt_ang, gt_log_asp, gt_illum, gt_sharp)
    norm_boxes = []
    for b in boxes:
        if len(b) >= 11:
            norm_boxes.append((b[0], b[1], b[2], b[3], b[4], bool(b[5]), bool(b[6]),
                               float(b[7]), float(b[8]), max(float(b[9]), gt_illum), max(float(b[10]), gt_sharp)))
        else:
            norm_boxes.append((b[0], b[1], b[2], b[3], b[4], bool(b[5]), False,
                               0.0, 0.0, gt_illum, gt_sharp))

    feat = extract_features_exact(page)
    return feat, norm_boxes


def encode_targets(boxes):
    """Encodes GT boxes onto the 24x24 FCOS target grid for QLN4 (12 output channels)."""
    cls_t = np.zeros((2, GRID, GRID), dtype=np.float32)
    pos_m = np.zeros((GRID, GRID), dtype=np.float32)
    box_t = np.zeros((4, GRID, GRID), dtype=np.float32)
    rot90_t = np.zeros((GRID, GRID), dtype=np.float32)
    rot180_t = np.zeros((GRID, GRID), dtype=np.float32)
    ang_t = np.zeros((GRID, GRID), dtype=np.float32)
    asp_t = np.zeros((GRID, GRID), dtype=np.float32)
    illum_t = np.zeros((GRID, GRID), dtype=np.float32)
    sharp_t = np.zeros((GRID, GRID), dtype=np.float32)
    if not boxes:
        return cls_t, pos_m, box_t, rot90_t, rot180_t, ang_t, asp_t, illum_t, sharp_t

    for gy in range(GRID):
        cy = (gy + 0.5) / GRID
        for gx in range(GRID):
            cx = (gx + 0.5) / GRID
            best = None
            best_area = 1e9
            for b in boxes:
                x0, y0, x1, y1 = b[0], b[1], b[2], b[3]
                bw, bh = x1 - x0, y1 - y0
                if x0 + 0.12 * bw <= cx <= x1 - 0.12 * bw and y0 + 0.12 * bh <= cy <= y1 - 0.12 * bh:
                    area = bw * bh
                    if area < best_area:
                        best_area = area
                        best = b
            if best is not None:
                x0, y0, x1, y1, kind, rot90, rot180, gt_ang, gt_log_asp, gt_illum, gt_sharp = best
                dl, dr = max(0.01, min(0.99, cx - x0)), max(0.01, min(0.99, x1 - cx))
                dt, db = max(0.01, min(0.99, cy - y0)), max(0.01, min(0.99, y1 - cy))
                cness = math.sqrt((min(dl, dr) / max(1e-4, max(dl, dr))) * (min(dt, db) / max(1e-4, max(dt, db))))
                w = 0.25 + 0.75 * cness
                cls_t[kind, gy, gx] = w
                pos_m[gy, gx] = w
                box_t[0, gy, gx] = dl
                box_t[1, gy, gx] = dt
                box_t[2, gy, gx] = dr
                box_t[3, gy, gx] = db
                rot90_t[gy, gx] = 1.0 if rot90 else 0.0
                rot180_t[gy, gx] = 1.0 if rot180 else 0.0
                ang_t[gy, gx] = gt_ang
                asp_t[gy, gx] = gt_log_asp
                illum_t[gy, gx] = gt_illum
                sharp_t[gy, gx] = gt_sharp
    return cls_t, pos_m, box_t, rot90_t, rot180_t, ang_t, asp_t, illum_t, sharp_t


class CompositePageDataset(IterableDataset):
    def __init__(self, pools, seed: int = 1234):
        super().__init__()
        self.pools = pools
        self.seed = seed

    def __iter__(self):
        wi = torch.utils.data.get_worker_info()
        wid = wi.id if wi is not None else 0
        rng = random.Random(self.seed + wid * 100003 + int(time.time() * 1000) % 99991)
        while True:
            feat, boxes = generate_page(rng, self.pools, is_val=False)
            cls_t, pos_m, box_t, r90_t, r180_t, ang_t, asp_t, ill_t, shp_t = encode_targets(boxes)
            yield (
                torch.from_numpy(feat),
                torch.from_numpy(cls_t),
                torch.from_numpy(pos_m),
                torch.from_numpy(box_t),
                torch.from_numpy(r90_t),
                torch.from_numpy(r180_t),
                torch.from_numpy(ang_t),
                torch.from_numpy(asp_t),
                torch.from_numpy(ill_t),
                torch.from_numpy(shp_t),
            )


# ---- High-Capacity GPU Teacher v4 (~4.2M FP32 params, with Anisotropic 1x5/5x1 Strip Block) ----

class ResBlock(nn.Module):
    def __init__(self, ch: int, dilation: int = 1):
        super().__init__()
        self.conv1 = nn.Conv2d(ch, ch, 3, padding=dilation, dilation=dilation, bias=False)
        self.bn1 = nn.BatchNorm2d(ch)
        self.conv2 = nn.Conv2d(ch, ch, 3, padding=1, bias=False)
        self.bn2 = nn.BatchNorm2d(ch)

    def forward(self, x):
        h = F.silu(self.bn1(self.conv1(x)))
        h = self.bn2(self.conv2(h))
        return F.silu(x + h)


class StripResBlock(nn.Module):
    """Asymmetric 1x5 + 5x1 strip convolutions for high sensitivity to aspect-ratio squeezing."""
    def __init__(self, ch: int):
        super().__init__()
        self.ch_h = nn.Conv2d(ch, ch, (1, 5), padding=(0, 2), bias=False)
        self.bn_h = nn.BatchNorm2d(ch)
        self.ch_v = nn.Conv2d(ch, ch, (5, 1), padding=(2, 0), bias=False)
        self.bn_v = nn.BatchNorm2d(ch)
        self.fuse = nn.Conv2d(ch, ch, 1, bias=False)
        self.bn_f = nn.BatchNorm2d(ch)

    def forward(self, x):
        h = F.silu(self.bn_h(self.ch_h(x))) + F.silu(self.bn_v(self.ch_v(x)))
        return F.silu(x + self.bn_f(self.fuse(h)))


class QlTeacherNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.stem = nn.Sequential(
            nn.Conv2d(IN_CH, 96, 3, stride=2, padding=1, bias=False),
            nn.BatchNorm2d(96),
            nn.SiLU(),
            nn.Conv2d(96, 160, 3, stride=2, padding=1, bias=False),
            nn.BatchNorm2d(160),
            nn.SiLU(),
        )
        self.b1 = ResBlock(160, dilation=1)
        self.proj = nn.Sequential(
            nn.Conv2d(160, 224, 3, padding=2, dilation=2, bias=False),
            nn.BatchNorm2d(224),
            nn.SiLU(),
        )
        self.b2 = ResBlock(224, dilation=3)
        self.b3 = ResBlock(224, dilation=6)
        self.strip = StripResBlock(224)
        self.b4 = ResBlock(224, dilation=2)
        self.b5 = ResBlock(224, dilation=1)
        self.head = nn.Conv2d(224, OUT_CH, 1)
        nn.init.constant_(self.head.bias[0], -2.2)
        nn.init.constant_(self.head.bias[1], -2.2)

    def forward(self, x):
        x = self.stem(x)
        x = self.b1(x)
        x = self.proj(x)
        x = self.b2(x)
        x = self.b3(x)
        x = self.strip(x)
        x = self.b4(x)
        x = self.b5(x)
        return self.head(x)


# ---- Exact ~845 KB Student (QLN4: 12 layers, 834,324 params, INT8 L0..L10 + FP32 Head L11) ----

class FakeQuantConv2d(nn.Conv2d):
    """Per-output-channel symmetric INT8 Straight-Through Estimator (matches QLN4 export)."""
    def __init__(self, *args, quantize: bool = True, **kwargs):
        super().__init__(*args, **kwargs)
        self.quantize = quantize

    def forward(self, x):
        w = self.weight
        if self.quantize:
            max_abs = w.detach().abs().amax(dim=(1, 2, 3), keepdim=True).clamp(min=1e-8)
            scale = max_abs / 127.0
            w_q = torch.clamp(torch.round(w / scale), -127.0, 127.0) * scale
            w = w + (w_q - w).detach()
        return F.conv2d(x, w, self.bias, self.stride, self.padding, self.dilation, self.groups)


class QlLabelNetStudent(nn.Module):
    """Exact 1-to-1 match to org.qlprint.QlLabelNet (QLN4, residual added BEFORE ReLU!)."""
    def __init__(self):
        super().__init__()
        self.l0 = FakeQuantConv2d(8, 40, 3, stride=2, padding=1, quantize=True)
        self.l1 = FakeQuantConv2d(40, 80, 3, stride=2, padding=1, quantize=True)
        self.l2 = FakeQuantConv2d(80, 80, 3, stride=1, padding=1, quantize=True)
        self.l3 = FakeQuantConv2d(80, 112, 3, stride=1, dilation=2, padding=2, quantize=True)
        self.l4 = FakeQuantConv2d(112, 112, 3, stride=1, padding=1, quantize=True)
        self.l5 = FakeQuantConv2d(112, 112, 3, stride=1, dilation=3, padding=3, quantize=True)
        self.l6 = FakeQuantConv2d(112, 112, 3, stride=1, dilation=6, padding=6, quantize=True)
        self.l7 = FakeQuantConv2d(112, 128, 3, stride=1, padding=1, quantize=True)
        self.l8 = FakeQuantConv2d(128, 128, 3, stride=1, dilation=2, padding=2, quantize=True)
        self.l9 = FakeQuantConv2d(128, 160, 1, stride=1, padding=0, quantize=True)
        self.l10 = FakeQuantConv2d(160, 160, 1, stride=1, padding=0, quantize=True)
        self.l11 = FakeQuantConv2d(160, 12, 1, stride=1, padding=0, quantize=False)  # Exact FP32 head!
        for m in self.modules():
            if isinstance(m, nn.Conv2d):
                nn.init.kaiming_normal_(m.weight, nonlinearity="relu")
                nn.init.zeros_(m.bias)
        nn.init.normal_(self.l11.weight, std=0.05)
        nn.init.constant_(self.l11.bias[0], -2.2)
        nn.init.constant_(self.l11.bias[1], -2.2)

    def conv_list(self):
        return [self.l0, self.l1, self.l2, self.l3, self.l4, self.l5,
                self.l6, self.l7, self.l8, self.l9, self.l10, self.l11]

    def forward(self, x):
        x = F.relu(self.l0(x))
        x = F.relu(self.l1(x))
        x = F.relu(self.l2(x) + x)
        x = F.relu(self.l3(x))
        x = F.relu(self.l4(x) + x)
        x = F.relu(self.l5(x) + x)
        x = F.relu(self.l6(x) + x)
        x = F.relu(self.l7(x))
        x = F.relu(self.l8(x) + x)
        x = F.relu(self.l9(x))
        x = F.relu(self.l10(x) + x)
        return self.l11(x)


def save_qln4(model: QlLabelNetStudent, out_path: str):
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    convs = model.conv_list()
    with open(out_path, "wb") as f:
        f.write(struct.pack(">IB", MAGIC_V4, len(convs)))
        for li, conv in enumerate(convs):
            w = conv.weight.detach().cpu().numpy().astype(np.float32)  # [out, in, k, k]
            b = conv.bias.detach().cpu().numpy().astype(np.float32)    # [out]
            out_c, in_c, k, _ = w.shape
            f.write(struct.pack(">HHB", in_c, out_c, k))
            if li == len(convs) - 1:
                for oc in range(out_c):
                    f.write(struct.pack(">f", float(b[oc])))
                    f.write(w[oc].reshape(-1).astype(">f4").tobytes())
            else:
                for oc in range(out_c):
                    w_oc = w[oc].reshape(-1)
                    max_abs = float(np.max(np.abs(w_oc)))
                    scale = (max_abs / 127.0) if max_abs > 1e-8 else 1.0
                    inv = (127.0 / max_abs) if max_abs > 1e-8 else 0.0
                    q = np.clip(np.round(w_oc * inv), -127, 127).astype(np.int8)
                    f.write(struct.pack(">ff", scale, float(b[oc])))
                    f.write(q.tobytes())
    return os.path.getsize(out_path)


# ---- Multi-Distortion Loss + Teacher Knowledge Distillation ----

def compute_loss(logits, cls_t, pos_m, box_t, r90_t, r180_t, ang_t, asp_t, ill_t, shp_t, teacher_logits=None):
    # 1. Focal-weighted BCE on shipping/slip class channels
    p_cls = torch.sigmoid(logits[:, 0:2])
    pos_boost = torch.where(cls_t > 0, 1.6, 1.0)
    focal = torch.where(cls_t > 0, (1.0 - p_cls).pow(2) + 0.2, p_cls.pow(2) + 0.2)
    bce = F.binary_cross_entropy_with_logits(logits[:, 0:2], cls_t, reduction="none")
    loss_cls = (bce * pos_boost * focal).mean() * 4.0

    # 2. Differentiable -log(IoU) + Smooth-L1 on positive cells
    p_box = torch.sigmoid(logits[:, 2:6])
    pl, pt, pr, pb = p_box[:, 0], p_box[:, 1], p_box[:, 2], p_box[:, 3]
    tl, tt, tr, tb = box_t[:, 0], box_t[:, 1], box_t[:, 2], box_t[:, 3]
    iw = torch.minimum(pl, tl) + torch.minimum(pr, tr)
    ih = torch.minimum(pt, tt) + torch.minimum(pb, tb)
    inter = iw * ih
    union = ((pl + pr) * (pt + pb) + (tl + tr) * (tt + tb) - inter).clamp(min=1e-5)
    iou = (inter / union).clamp(min=1e-4)

    pos_sum = pos_m.sum(dim=(1, 2)).clamp(min=1.0)
    w_norm = pos_m / pos_sum[:, None, None]
    loss_iou = (-torch.log(iou) * w_norm).sum(dim=(1, 2)).mean() * 3.0
    loss_l1 = (F.smooth_l1_loss(p_box, box_t, beta=0.04, reduction="none").sum(dim=1) * w_norm).sum(dim=(1, 2)).mean() * 6.0

    # 3. 4-way orientation, continuous skew, continuous log-aspect, illumination & blur heads
    loss_r90 = (F.binary_cross_entropy_with_logits(logits[:, 6], r90_t, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 1.2
    loss_r180 = (F.binary_cross_entropy_with_logits(logits[:, 7], r180_t, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 1.0
    p_ang = torch.tanh(logits[:, 8])
    loss_ang = (F.smooth_l1_loss(p_ang, ang_t, beta=0.08, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 1.5
    p_asp = torch.tanh(logits[:, 9])
    loss_asp = (F.smooth_l1_loss(p_asp, asp_t, beta=0.08, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 2.5
    loss_ill = (F.binary_cross_entropy_with_logits(logits[:, 10], ill_t, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.8
    loss_shp = (F.binary_cross_entropy_with_logits(logits[:, 11], shp_t, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.8

    loss = loss_cls + loss_iou + loss_l1 + loss_r90 + loss_r180 + loss_ang + loss_asp + loss_ill + loss_shp

    if teacher_logits is not None:
        t_cls = torch.sigmoid(teacher_logits[:, 0:2])
        t_cls = torch.where(cls_t > 0, t_cls, torch.clamp(t_cls, max=0.015))
        kd_cls = F.binary_cross_entropy_with_logits(logits[:, 0:2], t_cls) * 1.0
        t_box = torch.sigmoid(teacher_logits[:, 2:6])
        kd_box = (F.smooth_l1_loss(p_box, t_box, beta=0.04, reduction="none").sum(dim=1) * w_norm).sum(dim=(1, 2)).mean() * 1.5
        t_r90 = torch.sigmoid(teacher_logits[:, 6])
        kd_r90 = (F.binary_cross_entropy_with_logits(logits[:, 6], t_r90, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.4
        t_r180 = torch.sigmoid(teacher_logits[:, 7])
        kd_r180 = (F.binary_cross_entropy_with_logits(logits[:, 7], t_r180, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.3
        t_ang = torch.tanh(teacher_logits[:, 8])
        kd_ang = (F.smooth_l1_loss(p_ang, t_ang, beta=0.08, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.5
        t_asp = torch.tanh(teacher_logits[:, 9])
        kd_asp = (F.smooth_l1_loss(p_asp, t_asp, beta=0.08, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.8
        t_ill = torch.sigmoid(teacher_logits[:, 10])
        kd_ill = (F.binary_cross_entropy_with_logits(logits[:, 10], t_ill, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.25
        t_shp = torch.sigmoid(teacher_logits[:, 11])
        kd_shp = (F.binary_cross_entropy_with_logits(logits[:, 11], t_shp, reduction="none") * w_norm).sum(dim=(1, 2)).mean() * 0.25
        loss = loss * 0.85 + kd_cls + kd_box + kd_r90 + kd_r180 + kd_ang + kd_asp + kd_ill + kd_shp

    return loss


# ---- WBF Decoder & Held-Out Validation (exact match to Java QlLabelNet.predict) ----

def box_iou_np(a, b):
    ix0, iy0 = max(a[0], b[0]), max(a[1], b[1])
    ix1, iy1 = min(a[2], b[2]), min(a[3], b[3])
    if ix1 <= ix0 or iy1 <= iy0:
        return 0.0
    inter = (ix1 - ix0) * (iy1 - iy0)
    ua = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / max(1e-6, ua)


def decode_wbf(logits_12hw: np.ndarray, conf_thr: float = 0.48):
    sig_cls = 1.0 / (1.0 + np.exp(-np.clip(logits_12hw[:8], -16.0, 16.0)))
    ang_deg = np.tanh(logits_12hw[8]) * 25.0
    log_asp = np.tanh(logits_12hw[9]) * 0.85
    sig_res = 1.0 / (1.0 + np.exp(-np.clip(logits_12hw[10:12], -16.0, 16.0)))
    raw = []
    for gy in range(GRID):
        cy = (gy + 0.5) / GRID
        for gx in range(GRID):
            cx = (gx + 0.5) / GRID
            ps, pr = float(sig_cls[0, gy, gx]), float(sig_cls[1, gy, gx])
            kind = 0 if ps >= pr else 1
            conf = max(ps, pr)
            if conf < conf_thr:
                continue
            x0 = max(0.0, cx - float(sig_cls[2, gy, gx]))
            y0 = max(0.0, cy - float(sig_cls[3, gy, gx]))
            x1 = min(1.0, cx + float(sig_cls[4, gy, gx]))
            y1 = min(1.0, cy + float(sig_cls[5, gy, gx]))
            if (x1 - x0) < (1.0 / 10.0) or (y1 - y0) < (1.0 / 12.0):
                continue
            raw.append((conf, x0, y0, x1, y1, kind,
                        float(sig_cls[6, gy, gx]), float(sig_cls[7, gy, gx]),
                        float(ang_deg[gy, gx]), float(log_asp[gy, gx]),
                        float(sig_res[0, gy, gx]), float(sig_res[1, gy, gx])))
    raw.sort(key=lambda t: t[0], reverse=True)
    used = [False] * len(raw)
    kept = []
    for i, seed in enumerate(raw):
        if used[i] or len(kept) >= 4:
            continue
        used[i] = True
        wsum = seed[0] * seed[0]
        sx0, sy0, sx1, sy1 = seed[1] * wsum, seed[2] * wsum, seed[3] * wsum, seed[4] * wsum
        sr90, sr180 = seed[6] * wsum, seed[7] * wsum
        sang, slasp = seed[8] * wsum, seed[9] * wsum
        sill, sshp = seed[10] * wsum, seed[11] * wsum
        sup = 1
        for j in range(i + 1, len(raw)):
            if used[j]:
                continue
            o = raw[j]
            if box_iou_np(seed[1:5], o[1:5]) >= 0.40:
                used[j] = True
                sup += 1
                wj = o[0] * o[0]
                wsum += wj
                sx0 += o[1] * wj
                sy0 += o[2] * wj
                sx1 += o[3] * wj
                sy1 += o[4] * wj
                sr90 += o[6] * wj
                sr180 += o[7] * wj
                sang += o[8] * wj
                slasp += o[9] * wj
                sill += o[10] * wj
                sshp += o[11] * wj
        if sup >= 2 or seed[0] >= 0.72:
            kept.append((sx0 / wsum, sy0 / wsum, sx1 / wsum, sy1 / wsum, seed[5], seed[0],
                         sr90 / wsum, sr180 / wsum, sang / wsum, math.exp(slasp / wsum),
                         sill / wsum, sshp / wsum))
    return kept


@torch.no_grad()
def evaluate(model: nn.Module, pools, device: torch.device, n_pages: int = 600, label: str = "Model"):
    model.eval()
    rng = random.Random(777777)
    tp = fp = fn = neg_tot = neg_fp = rot_ok = rot4_ok = rot_tot = 0
    iou_sum = asp_err_sum = 0.0
    for _ in range(n_pages):
        feat, gt_boxes = generate_page(rng, pools, is_val=True)
        logits = model(torch.from_numpy(feat)[None].to(device))[0].cpu().numpy()
        dets = decode_wbf(logits, 0.48)
        if not gt_boxes:
            neg_tot += 1
            if dets:
                neg_fp += 1
                fp += len(dets)
            continue
        matched = [False] * len(gt_boxes)
        for d in dets:
            bi, biou = -1, 0.0
            for gi, gb in enumerate(gt_boxes):
                if matched[gi]:
                    continue
                v = box_iou_np(d[:4], gb[:4])
                if v > biou:
                    biou, bi = v, gi
            if bi >= 0 and biou >= 0.50:
                matched[bi] = True
                tp += 1
                iou_sum += biou
                rot_tot += 1
                r90_ok = ((d[6] >= 0.5) == gt_boxes[bi][5])
                r180_ok = ((d[7] >= 0.5) == gt_boxes[bi][6])
                if r90_ok:
                    rot_ok += 1
                if r90_ok and r180_ok:
                    rot4_ok += 1
                gt_asp = math.exp(gt_boxes[bi][8] * 0.85)
                asp_err_sum += abs(math.log(max(0.25, d[9])) - math.log(max(0.25, gt_asp)))
            else:
                fp += 1
        fn += sum(1 for m in matched if not m)
    prec = tp / max(1, tp + fp)
    rec = tp / max(1, tp + fn)
    f1 = 2 * prec * rec / max(1e-6, prec + rec)
    miou = iou_sum / max(1, tp)
    racc = 100.0 * rot_ok / max(1, rot_tot)
    r4acc = 100.0 * rot4_ok / max(1, rot_tot)
    asp_mae = asp_err_sum / max(1, rot_tot)
    print(f"[{label}] Validation ({n_pages} held-out pages): "
          f"meanIoU={miou:.3f}  P={prec:.3f}  R={rec:.3f}  F1={f1:.3f}  "
          f"Rot90={racc:.1f}%  Orient4={r4acc:.1f}%  LogAspMAE={asp_mae:.3f}  NegFP={neg_fp}/{neg_tot}", flush=True)
    return miou, f1


def load_qln4_into_student(model: QlLabelNetStudent, path: str):
    convs = model.conv_list()
    with open(path, "rb") as f:
        magic, n_layers = struct.unpack(">IB", f.read(5))
        assert magic == MAGIC_V4 and n_layers == len(convs)
        for li, conv in enumerate(convs):
            in_c, out_c, k = struct.unpack(">HHB", f.read(5))
            per_out = in_c * k * k
            w = np.zeros((out_c, in_c, k, k), dtype=np.float32)
            b = np.zeros((out_c,), dtype=np.float32)
            if li == len(convs) - 1:
                for oc in range(out_c):
                    b[oc] = struct.unpack(">f", f.read(4))[0]
                    w[oc] = np.frombuffer(f.read(per_out * 4), dtype=">f4").reshape(in_c, k, k)
            else:
                for oc in range(out_c):
                    sc, bv = struct.unpack(">ff", f.read(8))
                    b[oc] = bv
                    q = np.frombuffer(f.read(per_out), dtype=np.int8).astype(np.float32)
                    w[oc] = (q * sc).reshape(in_c, k, k)
            with torch.no_grad():
                conv.weight.copy_(torch.from_numpy(w))
                conv.bias.copy_(torch.from_numpy(b))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default="tmp/ql_web_dataset")
    ap.add_argument("--out", default="res/raw/ql_label_net.bin")
    ap.add_argument("--teacher-steps", type=int, default=1400)
    ap.add_argument("--student-steps", type=int, default=1800)
    ap.add_argument("--batch-size", type=int, default=64)
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--reuse-teacher", action="store_true")
    ap.add_argument("--resume-student", action="store_true")
    args = ap.parse_args()

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"Device: {device} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'})", flush=True)

    pools = load_corpus(args.corpus)
    ds = CompositePageDataset(pools, seed=2026)
    loader = DataLoader(ds, batch_size=args.batch_size, num_workers=args.workers, pin_memory=True, persistent_workers=True)
    it = iter(loader)

    # ---- Stage 1: Train or Reuse High-Capacity GPU Teacher v4 ----
    teacher = QlTeacherNet().to(device)
    ref_dir = os.path.join(args.corpus, "reference_models")
    os.makedirs(ref_dir, exist_ok=True)
    teacher_pt = os.path.join(ref_dir, "ql_teacher_v4_gpu.pt")
    if args.reuse_teacher and os.path.exists(teacher_pt):
        teacher.load_state_dict(torch.load(teacher_pt, map_location=device))
        print(f"\n[Stage 1/2] Loaded cached GPU QlTeacherNet v4 from {teacher_pt}", flush=True)
    else:
        n_t_params = sum(p.numel() for p in teacher.parameters())
        print(f"\n[Stage 1/2] Training GPU QlTeacherNet v4 ({n_t_params:,} FP32 params, "
              f"{args.teacher_steps} steps x {args.batch_size} = {args.teacher_steps * args.batch_size:,} pages)...", flush=True)
        opt_t = torch.optim.AdamW(teacher.parameters(), lr=2.4e-3, weight_decay=1e-4)
        sched_t = torch.optim.lr_scheduler.CosineAnnealingLR(opt_t, T_max=args.teacher_steps, eta_min=5e-5)
        t0 = time.time()
        teacher.train()
        for step in range(1, args.teacher_steps + 1):
            feat, cls_t, pos_m, box_t, r90_t, r180_t, ang_t, asp_t, ill_t, shp_t = [
                x.to(device, non_blocking=True) for x in next(it)]
            opt_t.zero_grad(set_to_none=True)
            logits = teacher(feat)
            loss = compute_loss(logits, cls_t, pos_m, box_t, r90_t, r180_t, ang_t, asp_t, ill_t, shp_t)
            loss.backward()
            nn.utils.clip_grad_norm_(teacher.parameters(), 2.0)
            opt_t.step()
            sched_t.step()
            if step == 1 or step % 350 == 0 or step == args.teacher_steps:
                print(f"  [Teacher] step {step:4d}/{args.teacher_steps}  loss={loss.item():.4f}  "
                      f"lr={sched_t.get_last_lr()[0]:.5f}  elapsed={time.time() - t0:.1f}s", flush=True)
        torch.save(teacher.state_dict(), teacher_pt)
        evaluate(teacher, pools, device, n_pages=600, label="GPU Teacher v4 FP32")
    teacher.eval()
    for p in teacher.parameters():
        p.requires_grad_(False)

    # ---- Stage 2: Distill Teacher into QAT Mixed INT8-H QLN4 Student ----
    student = QlLabelNetStudent().to(device)
    if args.resume_student and os.path.exists(args.out):
        load_qln4_into_student(student, args.out)
        print(f"Warm-started QlLabelNetStudent QLN4 from {args.out}", flush=True)
    n_s_params = sum(p.numel() for p in student.parameters())
    base_lr = 8.0e-4 if args.resume_student else 2.8e-3
    print(f"\n[Stage 2/2] Distilling into QAT Mixed INT8-H QLN4 Student ({n_s_params:,} params, "
          f"{args.student_steps} steps x {args.batch_size} = {args.student_steps * args.batch_size:,} pages)...", flush=True)
    opt_s = torch.optim.AdamW(student.parameters(), lr=base_lr, weight_decay=1e-4)
    sched_s = torch.optim.lr_scheduler.CosineAnnealingLR(opt_s, T_max=args.student_steps, eta_min=5e-5)
    t1 = time.time()
    student.train()
    for step in range(1, args.student_steps + 1):
        feat, cls_t, pos_m, box_t, r90_t, r180_t, ang_t, asp_t, ill_t, shp_t = [
            x.to(device, non_blocking=True) for x in next(it)]
        with torch.no_grad():
            t_logits = teacher(feat)
        opt_s.zero_grad(set_to_none=True)
        s_logits = student(feat)
        loss = compute_loss(s_logits, cls_t, pos_m, box_t, r90_t, r180_t, ang_t, asp_t, ill_t, shp_t,
                            teacher_logits=t_logits)
        loss.backward()
        nn.utils.clip_grad_norm_(student.parameters(), 2.0)
        opt_s.step()
        sched_s.step()
        if step == 1 or step % 450 == 0 or step == args.student_steps:
            print(f"  [Student] step {step:4d}/{args.student_steps}  loss={loss.item():.4f}  "
                  f"lr={sched_s.get_last_lr()[0]:.5f}  elapsed={time.time() - t1:.1f}s", flush=True)

    nbytes = save_qln4(student, args.out)
    print(f"\nSaved QLN4 Mixed INT8-H model: {args.out} ({nbytes} bytes)", flush=True)
    evaluate(student, pools, device, n_pages=600, label="Distilled QAT Student QLN4")

    # Quick live Amazon screenshot sanity check
    for name, path, y_off in [
        ("Live Amazon P1", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/current_phone_screen.png", 652),
        ("Live Amazon P2", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/amazon_page2_preview.png", 678),
    ]:
        if os.path.exists(path):
            im = np.array(Image.open(path).convert("L"))[y_off:y_off + 1758, 96:96 + 1088]
            f_in = extract_features_exact(im)
            with torch.no_grad():
                out = student(torch.from_numpy(f_in)[None].to(device))[0].cpu().numpy()
            dets = decode_wbf(out, 0.40)
            h, w = im.shape
            fmt = [(int(d[0] * w), int(d[1] * h), int(d[2] * w), int(d[3] * h),
                    f"kind={d[4]}", f"conf={d[5]:.2f}", f"r90={d[6]:.2f}", f"r180={d[7]:.2f}",
                    f"ang={d[8]:+.1f}", f"asp={d[9]:.2f}", f"ill={d[10]:.2f}", f"shp={d[11]:.2f}") for d in dets]
            print(f"  {name}: {fmt}", flush=True)


if __name__ == "__main__":
    main()
