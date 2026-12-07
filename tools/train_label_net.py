#!/usr/bin/env python3
"""
QLN8 (v3.2) Portrait 224x320x4 ART-SDOT INT8 + Importance-Pruned MobileNetV3-Large + 96-ch RepVGG-PAN +
Direct 6-ch QFL/IoU Head + Stage B +12% Decoupled AABB/Quad/3x3 Quadratic Mesh QAT Trainer.

Stage A (224x320x4 portrait / auto-transposed landscape -> 28x40x6):
  Fast integer 4-ch features ([ink, |dCol|, |dRow|, rawLum]) + lossless 2x2 Haar Wavelet Downsampling
  (112x160x16) -> 1x1x16 ReLU stem + 15-block pretrained ImageNet-1K V2 MobileNetV3-Large (no SE in
  early stride-8 blocks b3..b5, top-320 BN-importance-pruned C4/C5 blocks b10..b14) +
  96-ch RepVGG-folded Lite-PAN (lat5/lat4/pan4/lat3/pan3, ReLU) -> P3 28x40x96 ->
  direct 6-ch FP32 QFL+IoU head (2 IoU-aware class logits + 4 sigmoid LTRB distances).
  All quantized 1x1 pointwise layers use dynamic per-pixel symmetric INT8 activation STE QAT to match
  Java QlLabelNet's native byte[] ART ARMv8.2 SDOT path.

Stage B (160x160x8, +12% Context Padding -> 219 FP32 logits):
  Pretrained ImageNet-1K MobileNetV3-Small backbone (features[0..12]) + spatial-preserving
  5x5x64 NHWC -> 384 -> 219 FP32 head predicting:
    [0] roiValid,
    [1..64] 4x16-bin uniform DFL tight AABB (bx0, by0, bx1, by1) over [-0.06..1.06],
    [65..192] 8x16-bin uniform DFL 4-corner quad (TL, TR, BR, BL) masked on exact-geom only,
    [193..196] 4-class orientation softmax (0/90/180/270 deg CW),
    [197] fine skew residual angleDeg = 25 * tanh(z),
    [198] logAspectFix, [199] illuminationNeed, [200] sharpenNeed,
    [201..218] 3x3 quadratic residual backward mesh displacement (du, dv) = 0.12 * tanh(z) (18 DoF).

Exports self-describing QLN8 flat-NHWC Mixed INT8 binary (~2.4-2.8 MB)
to res/raw/ql_label_net.bin, bit-compatible with org.qlprint.QlLabelNet.load().
"""

import argparse
import concurrent.futures
import json
import math
import os
import random
import struct
import time

import cv2
import numpy as np
from PIL import Image
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import IterableDataset, DataLoader
import torchvision

MAGIC_V8 = 0x514C4E38
STAGE_A_W = 224
STAGE_A_H = 320
STAGE_A_CH = 4
GRID_W = 28
GRID_H = 40
STAGE_B_IN = 160
IN_CH = 8
DFL_BINS = 16
MESH_CTRL = 3
MESH_N = 9
STAGE_B_OUT = 219

ACT_NONE = 0
ACT_RELU = 1
ACT_HSWISH = 2

# Precomputed 40x28 grid centers for vectorized Stage-A target encoding
_GY, _GX = np.meshgrid(
    (np.arange(GRID_H, dtype=np.float32) + 0.5) / GRID_H,
    (np.arange(GRID_W, dtype=np.float32) + 0.5) / GRID_W,
    indexing="ij",
)

# Precomputed 9x9 normalized unit grid in [0..1] for homography base mesh
_MESH_V, _MESH_U = np.meshgrid(
    np.linspace(0.0, 1.0, MESH_N, dtype=np.float32),
    np.linspace(0.0, 1.0, MESH_N, dtype=np.float32),
    indexing="ij",
)

# Precomputed 3x3 control grid in [0..1] for quadratic residual mesh
_CTRL_V, _CTRL_U = np.meshgrid(
    np.linspace(0.0, 1.0, MESH_CTRL, dtype=np.float32),
    np.linspace(0.0, 1.0, MESH_CTRL, dtype=np.float32),
    indexing="ij",
)


def _homography_grid_9x9(quad8) -> np.ndarray:
    """Evaluates the 9x9 planar homography grid [9, 9, 2] from 4 ordered corners (TL, TR, BR, BL)."""
    dst = np.asarray(quad8, dtype=np.float32).reshape(4, 2)
    src = np.array([[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]], dtype=np.float32)
    try:
        H = cv2.getPerspectiveTransform(src, dst)
        uv1 = np.stack([_MESH_U, _MESH_V, np.ones_like(_MESH_U)], axis=-1).reshape(-1, 3)
        proj = uv1 @ H.T
        denom = np.where(np.abs(proj[:, 2:3]) < 1e-7, 1e-7, proj[:, 2:3])
        xy = (proj[:, :2] / denom).reshape(MESH_N, MESH_N, 2).astype(np.float32)
        return xy
    except Exception:
        # Fallback to bilinear interpolation of the 4 corners
        u = _MESH_U[..., None]
        v = _MESH_V[..., None]
        top = dst[0] * (1.0 - u) + dst[1] * u
        bot = dst[3] * (1.0 - u) + dst[2] * u
        return (top * (1.0 - v) + bot * v).astype(np.float32)


def _add_tape_glare(page: np.ndarray, x0: int, y0: int, x1: int, y1: int, rng: random.Random) -> np.ndarray:
    """Adds 1-2 diagonal specular packing-tape glare streaks over the label region."""
    ph, pw = page.shape
    glare = np.zeros((ph, pw), dtype=np.uint8)
    cx = (x0 + x1) * 0.5
    cy = (y0 + y1) * 0.5
    span = max(40.0, math.hypot(x1 - x0, y1 - y0))
    for _ in range(rng.randint(1, 2)):
        ang = math.radians(rng.uniform(22.0, 68.0) * rng.choice([-1.0, 1.0]))
        dx, dy = math.cos(ang) * span * 0.75, math.sin(ang) * span * 0.75
        ox = cx + rng.uniform(-0.22, 0.22) * max(20, x1 - x0)
        oy = cy + rng.uniform(-0.22, 0.22) * max(20, y1 - y0)
        p1 = (int(round(ox - dx)), int(round(oy - dy)))
        p2 = (int(round(ox + dx)), int(round(oy + dy)))
        thick = rng.randint(14, 38)
        cv2.line(glare, p1, p2, rng.randint(45, 110), thick)
    glare = cv2.GaussianBlur(glare, (0, 0), rng.uniform(7.0, 16.0))
    return np.clip(page.astype(np.int16) + glare.astype(np.int16), 0, 255).astype(np.uint8)


# ---- Quad Ordering & Geometry Helpers ----

def _order_quad_tl_tr_br_bl(pts: np.ndarray) -> np.ndarray:
    """Deterministically orders 4 (x, y) corners into (page-TL, page-TR, page-BR, page-BL)."""
    p = np.asarray(pts, dtype=np.float32).reshape(4, 2)
    order_y = np.argsort(p[:, 1], kind="mergesort")
    top2 = p[order_y[:2]]
    bot2 = p[order_y[2:]]
    tl, tr = top2[np.argsort(top2[:, 0], kind="mergesort")]
    bl, br = bot2[np.argsort(bot2[:, 0], kind="mergesort")]
    return np.stack([tl, tr, br, bl], axis=0)


def _rect_quad(x0: float, y0: float, x1: float, y1: float):
    return (x0, y0, x1, y0, x1, y1, x0, y1)


# ---- Bit-exact feature extractor matching org.qlprint.QlLabelNet.extractFeaturesWindow ----

def _hist_pct(hist: np.ndarray, total: int, pct: int) -> int:
    target = max(1, (total * pct + 99) // 100)
    csum = np.cumsum(hist)
    idx = int(np.searchsorted(csum, target, side="left"))
    return min(255, idx)


def extract_features_stage_a(lum: np.ndarray) -> np.ndarray:
    """Extracts 4 x 320 x 224 float32 NCHW features matching Java QlLabelNet.extractFeaturesStageA."""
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

    v = np.clip(((lum.astype(np.int32) - black_pt) * 255) // span, 0, 255)
    vr = np.empty_like(v)
    vr[:, :-1] = v[:, 1:]
    vr[:, -1] = v[:, -1]
    vd = np.empty_like(v)
    vd[:-1, :] = v[1:, :]
    vd[-1, :] = v[-1, :]
    gx = np.abs(v - vr)
    gy = np.abs(v - vd)
    ink = 255 - v

    # Fast exact vectorized integral-image path when sy == 1 and sx == 1 for every cell (h < 2560, w < 1792)
    y0s = (np.arange(STAGE_A_H, dtype=np.int32) * h) // STAGE_A_H
    y1s = np.minimum(h, np.maximum(y0s + 1, ((np.arange(STAGE_A_H, dtype=np.int32) + 1) * h) // STAGE_A_H))
    x0s = (np.arange(STAGE_A_W, dtype=np.int32) * w) // STAGE_A_W
    x1s = np.minimum(w, np.maximum(x0s + 1, ((np.arange(STAGE_A_W, dtype=np.int32) + 1) * w) // STAGE_A_W))
    if int((y1s - y0s).max()) < 8 and int((x1s - x0s).max()) < 8:
        def _box_mean(arr_i32):
            cs = np.zeros((h + 1, w + 1), dtype=np.int64)
            cs[1:, 1:] = np.cumsum(np.cumsum(arr_i32, axis=0), axis=1)
            s = cs[y1s[:, None], x1s[None, :]] - cs[y0s[:, None], x1s[None, :]] \
                - cs[y1s[:, None], x0s[None, :]] + cs[y0s[:, None], x0s[None, :]]
            cnt = (y1s - y0s)[:, None] * (x1s - x0s)[None, :]
            return s.astype(np.float32) / np.maximum(1, cnt).astype(np.float32)

        feat = np.empty((STAGE_A_CH, STAGE_A_H, STAGE_A_W), dtype=np.float32)
        feat[0] = _box_mean(ink) * (1.0 / 255.0)
        feat[1] = np.minimum(1.0, _box_mean(gx) * (2.5 / 255.0))
        feat[2] = np.minimum(1.0, _box_mean(gy) * (2.5 / 255.0))
        feat[3] = _box_mean(lum.astype(np.int32)) * (1.0 / 255.0)
        return feat

    feat = np.zeros((STAGE_A_CH, STAGE_A_H, STAGE_A_W), dtype=np.float32)
    raw_i32 = lum.astype(np.int32)
    for r in range(STAGE_A_H):
        y0, y1 = int(y0s[r]), int(y1s[r])
        sy = max(1, (y1 - y0) // 4)
        ys = slice(y0, y1, sy)
        for c in range(STAGE_A_W):
            x0, x1 = int(x0s[c]), int(x1s[c])
            sx = max(1, (x1 - x0) // 4)
            xs = slice(x0, x1, sx)
            feat[0, r, c] = float(ink[ys, xs].mean()) * (1.0 / 255.0)
            feat[1, r, c] = min(1.0, float(gx[ys, xs].mean()) * (2.5 / 255.0))
            feat[2, r, c] = min(1.0, float(gy[ys, xs].mean()) * (2.5 / 255.0))
            feat[3, r, c] = float(raw_i32[ys, xs].mean()) * (1.0 / 255.0)
    return feat


def extract_features_exact(lum: np.ndarray, out_size: int = STAGE_B_IN) -> np.ndarray:
    """Extracts 8 x out_size x out_size float32 NCHW features matching Java QlLabelNet."""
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

    if (h % out_size == 0) and (w % out_size == 0) and (h // out_size <= 8) and (w // out_size <= 8):
        ch_h = h // out_size
        ch_w = w // out_size
        vc = v.reshape(out_size, ch_h, out_size, ch_w)
        gxc = gx.reshape(out_size, ch_h, out_size, ch_w)
        gyc = gy.reshape(out_size, ch_h, out_size, ch_w)
        lapc = lap.reshape(out_size, ch_h, out_size, ch_w)
        rc = lum_f.reshape(out_size, ch_h, out_size, ch_w)
        gx_mean = gxc.mean(axis=(1, 3))
        gy_mean = gyc.mean(axis=(1, 3))
        feat = np.empty((IN_CH, out_size, out_size), dtype=np.float32)
        feat[0] = (255.0 - vc.mean(axis=(1, 3))) / 255.0
        feat[1] = np.minimum(1.0, gx_mean * (2.5 / 255.0))
        feat[2] = np.minimum(1.0, gy_mean * (2.5 / 255.0))
        feat[3] = (255.0 - vc.min(axis=(1, 3))) / 255.0
        feat[4] = rc.mean(axis=(1, 3)) / 255.0
        feat[5] = np.minimum(1.0, rc.std(axis=(1, 3)) / 96.0)
        feat[6] = 0.5 + 0.5 * ((gx_mean - gy_mean) / (gx_mean + gy_mean + 16.0))
        feat[7] = np.minimum(1.0, lapc.mean(axis=(1, 3)) * (2.0 / 255.0))
        return feat

    feat = np.zeros((IN_CH, out_size, out_size), dtype=np.float32)
    for r in range(out_size):
        y0 = (r * h) // out_size
        y1 = min(h, max(y0 + 1, ((r + 1) * h) // out_size))
        sy = max(1, (y1 - y0) // 8)
        ys = slice(y0, y1, sy)
        for c in range(out_size):
            x0 = (c * w) // out_size
            x1 = min(w, max(x0 + 1, ((c + 1) * w) // out_size))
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


# ---- Web Corpus Loader (90/10 train/val split) ----

def _load_one_gray(args):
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
            ("ship", "labels_shipping", True, 360),
            ("rma", "labels_rma_slips", True, 320),
            ("docs", "extra_docs", False, 380),
            ("chopped", "bad_cases/chopped_barcodes", False, 300),
            ("ss_neg", "phone_screenshots_neg", False, 576),
            ("photo_neg", "phone_photos_neg", False, 480),
            ("ui_mob", "ui_mobile_screens", False, 576),
            ("ui_web", "ui_web_screens", False, 640),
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

    ss_pos_tr, ss_pos_va = [], []
    ss_ann_path = os.path.join(root, "phone_screenshots_pos", "annotations.json")
    if os.path.exists(ss_ann_path):
        with open(ss_ann_path, "r", encoding="utf-8") as f:
            ss_ann = json.load(f)
        for fname, meta in sorted(ss_ann.items()):
            p = os.path.join(root, "phone_screenshots_pos", fname)
            im = cv2.imread(p, cv2.IMREAD_GRAYSCALE)
            if im is None:
                continue
            h, w = im.shape
            tw, th = (864, 576) if w >= h else (576, 1152 if h > w * 1.65 else 864)
            im_r = cv2.resize(im, (tw, th), interpolation=cv2.INTER_AREA)
            b = meta["box"]
            norm_box = (float(b[0]), float(b[1]), float(b[2]), float(b[3]), int(meta.get("kind", 1)))
            entry = (im_r, norm_box)
            (ss_pos_va if meta.get("val", False) else ss_pos_tr).append(entry)
    pools["ss_pos"] = (ss_pos_tr, ss_pos_va)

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
            tw, th = (864, 576) if w >= h else (576, 864)
            im_r = cv2.resize(im, (tw, th), interpolation=cv2.INTER_AREA)
            entry = (im_r, norm_box)
            (bad_va if (idx % 10 == 0) else bad_tr).append(entry)
    pools["bad_annotated"] = (bad_tr, bad_va)

    tot = sum(len(a) + len(b) for k, (a, b) in pools.items() if k not in ("bad_annotated", "ss_pos")) + len(bad_tr) + len(bad_va) + len(ss_pos_tr) + len(ss_pos_va)
    print(f"Loaded Teacher-curated + UI/Phone corpus ({tot} images in {time.time() - t0:.1f}s): "
          f"ship={len(pools['ship'][0])}/{len(pools['ship'][1])}, "
          f"rma={len(pools['rma'][0])}/{len(pools['rma'][1])}, "
          f"docs={len(pools['docs'][0])}/{len(pools['docs'][1])}, "
          f"ss_pos={len(ss_pos_tr)}/{len(ss_pos_va)}, "
          f"ss_neg={len(pools['ss_neg'][0])}/{len(pools['ss_neg'][1])}, "
          f"photo_neg={len(pools['photo_neg'][0])}/{len(pools['photo_neg'][1])}, "
          f"ui_mob={len(pools['ui_mob'][0])}, ui_web={len(pools['ui_web'][0])}, "
          f"bad_teacher={len(bad_tr)}/{len(bad_va)}", flush=True)
    return pools


# ---- Page Compositor (512x768 / 768x512, exact multiples of 256) ----

def _draw_barcode_1d(img: np.ndarray, x0: int, y0: int, bw: int, bh: int, vertical: bool, rng: random.Random):
    h, w = img.shape
    if vertical:
        cx = x0
        while cx + 4 < x0 + bw:
            bar_w = rng.randint(2, 6)
            gap_w = rng.randint(2, 6)
            x1 = min(w, min(x0 + bw, cx + bar_w))
            img[max(0, y0):min(h, y0 + bh), max(0, cx):x1] = 0
            cx += bar_w + gap_w
    else:
        cy = y0
        while cy + 4 < y0 + bh:
            bar_h = rng.randint(2, 6)
            gap_h = rng.randint(2, 6)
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
    dash = 9999 if style == 1 else (rng.randint(6, 12) if style == 2 else rng.randint(2, 4))
    gap = 0 if style == 1 else rng.randint(4, 10)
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
        ly = y + i * rng.randint(18, 26)
        if ly >= h - 16:
            break
        line_w = min(max_w, rng.randint(max(50, max_w // 2), max(51, max_w)))
        cx = x
        while cx < x + line_w - 12:
            ww = rng.randint(12, 54)
            ex = min(w - 2, min(x + line_w, cx + ww))
            cv2.line(img, (cx, ly), (ex, ly), rng.randint(15, 65), rng.randint(1, 2))
            if rng.random() < 0.7:
                cv2.line(img, (cx, ly - 5), (ex - 2, ly - 5), rng.randint(35, 95), 1)
            cx = ex + rng.randint(5, 12)


def _draw_cut_line(img: np.ndarray, x0: int, x1: int, y: int, solid: bool):
    h, w = img.shape
    if y < 2 or y >= h - 2:
        return
    if solid:
        img[y:y + 2, max(0, x0):min(w, x1)] = 85
    else:
        xs = np.arange(max(0, x0), min(w, x1))
        img[y, xs[(xs % 10) < 4]] = 90


def _blit(page: np.ndarray, asset: np.ndarray, lx: int, ly: int, dw: int, dh: int, rot_mode: int, multiply: bool = False):
    if rot_mode == 1:
        src = np.rot90(asset, 1)
    elif rot_mode == 2:
        src = np.rot90(asset, 2)
    elif rot_mode == 3:
        src = np.rot90(asset, 3)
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
    pad = max(8, lw // 28)
    if carrier == 0:
        _draw_text_lines(lbl, pad + 6, pad + 22, lw - 2 * pad - 12, 3, rng)
        lbl[lh * 28 // 100:lh * 28 // 100 + 4, pad:lw - pad] = 0
        if rng.random() < 0.55:
            bsz = max(36, lw // 5)
            bcx, bcy = pad + 8 + bsz // 2, lh * 31 // 100 + bsz // 2
            cv2.circle(lbl, (bcx, bcy), max(12, bsz // 2 - 2), 0, 2)
            cv2.circle(lbl, (bcx, bcy), max(7, bsz // 3), 0, 2)
            cv2.circle(lbl, (bcx, bcy), max(3, bsz // 7), 0, -1)
        else:
            _draw_qr(lbl, pad + 8, lh * 31 // 100, max(36, lw // 5), rng)
        _draw_text_lines(lbl, pad + lw // 4, lh * 34 // 100, lw * 65 // 100, 2, rng)
        lbl[lh * 46 // 100:lh * 46 // 100 + 7, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 14, lh * 57 // 100, lw - 2 * pad - 28, lh * 15 // 100, True, rng)
        lbl[lh * 75 // 100:lh * 75 // 100 + 5, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 22, lh * 82 // 100, lw - 2 * pad - 60, lh * 12 // 100, True, rng)
    elif carrier == 1:
        _draw_text_lines(lbl, pad + 6, pad + 22, lw - 2 * pad - 12, 3, rng)
        for r in range(0, max(16, lh * 15 // 100), 5):
            _draw_barcode_1d(lbl, pad + 6, lh * 23 // 100 + r, lw * 64 // 100, 3, True, rng)
        cv2.rectangle(lbl, (lw - pad - lw // 5, lh * 23 // 100), (lw - pad - 4, lh * 38 // 100), 0, 2)
        lbl[lh * 43 // 100:lh * 43 // 100 + 5, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 14, lh * 56 // 100, lw - 2 * pad - 28, lh * 28 // 100, True, rng)
    elif carrier == 2:
        sq = max(30, lw // 5)
        cv2.rectangle(lbl, (pad, pad), (pad + sq, pad + sq), 0, 2)
        lbl[pad + sq + 8:pad + sq + 13, pad:lw - pad] = 0
        _draw_text_lines(lbl, pad + 10, pad + sq + 30, lw - 2 * pad - 20, 4, rng)
        _draw_qr(lbl, lw - pad - lw // 6, lh * 43 // 100, max(30, lw // 6 - 4), rng)
        lbl[lh * 66 // 100:lh * 66 // 100 + 6, pad:lw - pad] = 0
        _draw_barcode_1d(lbl, pad + 20, lh * 73 // 100, lw - 2 * pad - 40, lh * 17 // 100, True, rng)
        lbl[lh * 93 // 100:lh * 93 // 100 + 6, pad:lw - pad] = 0
    else:
        lbl[pad:pad + max(22, lh // 10), pad:lw - pad] = 0
        _draw_qr(lbl, lw - pad - lw // 5, lh * 18 // 100, max(30, lw // 5 - 4), rng)
        _draw_text_lines(lbl, pad + 10, lh * 22 // 100, lw * 65 // 100, 3, rng)
        _draw_barcode_1d(lbl, pad + 14, lh * 42 // 100, lw - 2 * pad - 28, lh * 13 // 100, True, rng)
        _draw_barcode_1d(lbl, pad + 14, lh * 60 // 100, lw - 2 * pad - 28, lh * 13 // 100, True, rng)
        _draw_barcode_1d(lbl, pad + 14, lh * 78 // 100, lw - 2 * pad - 28, lh * 13 // 100, True, rng)
    _draw_border(lbl, 1, 1, lw - 2, lh - 2, border_style, rng)
    return lbl


def _draw_android_volume_slider(page: np.ndarray, rng: random.Random):
    """Draws an authentic Android 14-17 vertical Volume Slider OSD pill on the right (or left) edge."""
    ph, pw = page.shape
    on_right = (rng.random() < 0.85)
    pill_w = max(36, int(pw * rng.uniform(0.09, 0.14)))
    pill_h = max(160, int(ph * rng.uniform(0.28, 0.44)))
    y0 = rng.randint(int(ph * 0.24), max(int(ph * 0.25), int(ph * 0.68) - pill_h))
    y1 = min(ph - 16, y0 + pill_h)
    margin = rng.randint(4, max(5, pw // 45))
    x0 = (pw - pill_w - margin) if on_right else margin
    x1 = x0 + pill_w
    rad = pill_w // 2
    dark_bg = rng.randint(14, 48)
    track_fg = rng.randint(175, 222)
    # Dark rounded outer capsule
    cv2.rectangle(page, (x0, y0 + rad), (x1, y1 - rad), dark_bg, -1)
    cv2.circle(page, ((x0 + x1) // 2, y0 + rad), rad, dark_bg, -1)
    cv2.circle(page, ((x0 + x1) // 2, y1 - rad), rad, dark_bg, -1)
    # Top bell circle icon
    cv2.circle(page, ((x0 + x1) // 2, y0 + rad), max(8, rad - 7), track_fg, -1)
    # Inner vertical slider bar
    bar_x0 = x0 + max(5, pill_w // 6)
    bar_x1 = x1 - max(5, pill_w // 6)
    bar_y0 = y0 + rad * 2 + 6
    bar_y1 = y1 - rad * 2 - 4
    if bar_y1 > bar_y0 + 24:
        fill_y = rng.randint(bar_y0, bar_y1 - 12)
        cv2.rectangle(page, (bar_x0, bar_y0), (bar_x1, bar_y1), min(255, dark_bg + 35), -1)
        cv2.rectangle(page, (bar_x0, fill_y), (bar_x1, bar_y1), track_fg, -1)
    # Bottom settings equalizer glyph
    for k in range(-1, 2):
        ey = y1 - rad + k * 6
        cv2.line(page, (bar_x0 + 2, ey), (bar_x1 - 2, ey), track_fg, 2)


def _draw_mobile_status_and_navbar(page: np.ndarray, rng: random.Random, draw_bottom_nav: bool = True):
    """Draws authentic Android/iOS top status bar + optional search/URL bar + bottom tab/gesture bar."""
    ph, pw = page.shape
    # Top status bar (dark or green/tinted or white)
    sb_h = max(28, int(ph * rng.uniform(0.032, 0.048)))
    sb_bg = rng.choice([rng.randint(18, 65), rng.randint(70, 130), rng.randint(240, 255)])
    sb_fg = 245 if sb_bg < 150 else 30
    page[:sb_h, :] = sb_bg
    cv2.putText(page, f"{rng.randint(1,12)}:{rng.randint(10,59)}", (18, sb_h - 8),
                cv2.FONT_HERSHEY_SIMPLEX, 0.55, sb_fg, 1, cv2.LINE_AA)
    cv2.rectangle(page, (pw - 64, sb_h // 3), (pw - 18, sb_h - 8), sb_fg, -1)

    if draw_bottom_nav:
        nav_h = max(54, int(ph * rng.uniform(0.070, 0.095)))
        ny0 = ph - nav_h
        page[ny0:, :] = rng.randint(246, 255)
        # Thin full-width horizontal nav divider rule
        page[ny0:ny0 + 2, :] = rng.randint(195, 228)
        n_tabs = rng.choice([4, 5])
        for t in range(n_tabs):
            tx = int((t + 0.5) * pw / n_tabs)
            cv2.rectangle(page, (tx - 12, ny0 + 10), (tx + 12, ny0 + 30), rng.randint(30, 85), 2)
            cv2.line(page, (tx - 14, ny0 + 40), (tx + 14, ny0 + 40), rng.randint(50, 110), 2)
        # Bottom gesture handle pill
        gw = pw // 3
        cv2.rectangle(page, ((pw - gw) // 2, ph - 10), ((pw + gw) // 2, ph - 6), rng.randint(70, 120), -1)
        return sb_h, ny0
    else:
        gw = pw // 3
        cv2.rectangle(page, ((pw - gw) // 2, ph - 10), ((pw + gw) // 2, ph - 6), rng.randint(70, 120), -1)
        return sb_h, ph - 18


def _draw_floating_ui_distractors(page: np.ndarray, rng: random.Random, card_top: int = 0):
    """Draws realistic UI distractors (modal [X] close button, toast pill, scrollbar thumb)."""
    ph, pw = page.shape
    if card_top > 48 and rng.random() < 0.70:
        # Modal [X] button perched on top-right scrim edge
        bx = pw - rng.randint(44, 66)
        by = card_top - rng.randint(18, 34)
        cv2.rectangle(page, (bx - 22, by - 22), (bx + 22, by + 22), rng.randint(35, 75), -1)
        cv2.rectangle(page, (bx - 22, by - 22), (bx + 22, by + 22), 245, 2)
        cv2.line(page, (bx - 8, by - 8), (bx + 8, by + 8), 250, 2)
        cv2.line(page, (bx - 8, by + 8), (bx + 8, by - 8), 250, 2)
    if rng.random() < 0.25:
        # Thin vertical scrollbar thumb on right edge
        sy0 = rng.randint(ph // 6, ph // 2)
        cv2.rectangle(page, (pw - 6, sy0), (pw - 2, min(ph - 20, sy0 + rng.randint(60, 160))), 165, -1)


def _generate_screenshot_page(rng: random.Random, pools, is_val: bool):
    """
    Generates an authentic Mobile App Screenshot or Webpage Screenshot (primary QL-Printer use case!):
      - Sub-mode A (40%): Mobile Modal Bottom-Sheet QR / Return Card (Amazon/Staples/UPS/Airline style)
        with dimmed top backdrop (often containing a dimmed background QR!), [X] button, brand circle,
        bold header, centered QR/RMA barcode, optional product thumbnail, bottom nav bar & 30% Volume Slider!
      - Sub-mode B (30%): Mobile App / Browser Viewport containing shipping label or return slip + chrome + 25% Volume Slider.
      - Sub-mode C (30%): Desktop / Mobile Webpage Screenshot (Mind2Web/ScreenSpot bg) with embedded label/QR card.
    """
    ship_pool = pools["ship"][1 if is_val else 0]
    rma_pool = pools["rma"][1 if is_val else 0]
    ui_mob = pools.get("ui_mob", ([], []))[1 if is_val else 0]
    ui_web = pools.get("ui_web", ([], []))[1 if is_val else 0]

    sub = rng.random()
    if sub < 0.40:
        # Sub-mode A: Mobile Modal Bottom-Sheet QR / Return Card (portrait 576x1152)
        pw, ph = 576, 1152
        if ui_mob:
            bg = cv2.resize(ui_mob[rng.randrange(len(ui_mob))], (pw, ph), interpolation=cv2.INTER_AREA)
        else:
            bg = np.full((ph, pw), rng.randint(220, 250), dtype=np.uint8)
            _draw_text_lines(bg, 32, 120, pw - 64, 12, rng)
        sheet_y = rng.randint(int(ph * 0.36), int(ph * 0.56))
        # Optionally draw a background QR code behind the dimmed scrim (model MUST ignore it!)
        if rng.random() < 0.35:
            _draw_qr(bg, rng.randint(pw // 2, pw - 140), max(80, sheet_y - 90), rng.randint(90, 130), rng)
        dim_factor = rng.uniform(0.32, 0.58)
        page = bg.copy()
        page[:sheet_y, :] = np.clip(page[:sheet_y, :].astype(np.float32) * dim_factor, 15, 175).astype(np.uint8)
        sb_h, nav_y = _draw_mobile_status_and_navbar(page, rng, draw_bottom_nav=(rng.random() < 0.80))
        # White modal bottom sheet
        page[sheet_y:nav_y, :] = 255
        _draw_floating_ui_distractors(page, rng, card_top=sheet_y)

        # Card content inside [sheet_y .. nav_y]
        avail_h = max(240, nav_y - sheet_y - 24)
        cur_y = sheet_y + rng.randint(18, 34)
        left_x = rng.randint(20, 44)
        # Optional brand circle logo on left (like Staples / UPS / Whole Foods circle)
        has_logo = (rng.random() < 0.72)
        text_x = left_x
        if has_logo:
            rad = rng.randint(22, 32)
            cv2.circle(page, (left_x + rad, cur_y + rad), rad, rng.randint(150, 210), 2)
            cv2.rectangle(page, (left_x + rad - 10, cur_y + rad - 8), (left_x + rad + 10, cur_y + rad + 8), rng.randint(50, 120), 2)
            text_x = left_x + rad * 2 + 18
        cv2.putText(page, rng.choice(["Drop off at Staples", "Return QR Code", "UPS Store Drop-Off", "Mobile Return Slip"]),
                    (text_x, cur_y + 26), cv2.FONT_HERSHEY_SIMPLEX, 0.72, rng.randint(0, 35), 2, cv2.LINE_AA)
        cv2.putText(page, rng.choice(["Return by Feb 1", "Show code at counter", "No box or label needed"]),
                    (text_x, cur_y + 58), cv2.FONT_HERSHEY_SIMPLEX, 0.58, rng.randint(20, 75), 1, cv2.LINE_AA)
        sym_y0 = cur_y + rng.randint(78, 108)
        use_qr = (rng.random() < 0.75)
        if use_qr:
            qsz = min(avail_h // 2, rng.randint(156, 224))
            qx0 = (pw - qsz) // 2
            _draw_qr(page, qx0, sym_y0, qsz, rng)
            sym_y1 = sym_y0 + qsz
        else:
            bw = int(pw * rng.uniform(0.62, 0.80))
            bh = min(avail_h // 3, rng.randint(84, 130))
            bx = (pw - bw) // 2
            _draw_barcode_1d(page, bx, sym_y0, bw, bh, True, rng)
            sym_y1 = sym_y0 + bh
        cv2.putText(page, f"RMA #DJ{rng.randint(10,99)}CKH0RRMA",
                    (pw // 2 - 115, min(nav_y - 18, sym_y1 + 32)),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.55, rng.randint(60, 120), 1, cv2.LINE_AA)
        content_y1 = min(nav_y - 12, sym_y1 + 42)
        if content_y1 + 110 < nav_y and rng.random() < 0.70:
            # Dark product thumbnail card + item title (just like Amazon Obsidian case thumbnail!)
            th_y0 = content_y1 + 18
            th_x0 = rng.randint(70, 115)
            cv2.rectangle(page, (th_x0, th_y0), (th_x0 + 96, th_y0 + 96), rng.randint(238, 248), -1)
            cv2.rectangle(page, (th_x0 + 22, th_y0 + 12), (th_x0 + 74, th_y0 + 84), rng.randint(25, 65), -1)
            _draw_text_lines(page, th_x0 + 114, th_y0 + 24, pw - th_x0 - 150, 3, rng)
            content_y1 = min(nav_y - 12, th_y0 + 102)

        # Clean GT box around the white modal card content (NEVER includes dimmed scrim or volume slider!)
        bx0 = max(0.01, (left_x - 10) / pw)
        bx1 = min(0.99, (pw - left_x + 10) / pw)
        by0 = max(0.01, sheet_y / ph)
        by1 = min(0.99, (content_y1 + 10) / ph)

        # 30% chance: draw Android Volume Slider on right/left edge!
        if rng.random() < 0.30:
            _draw_android_volume_slider(page, rng)

        qn = _rect_quad(bx0, by0, bx1, by1)
        return page, [(bx0, by0, bx1, by1, 1, 0, 0.0, 0.0, 0.0, qn, 1.0, 0.0, _homography_grid_9x9(qn))]

    elif sub < 0.70:
        # Sub-mode B: Mobile Browser / Carrier App Screenshot (portrait 576x1152)
        pw, ph = 576, 1152
        page = np.full((ph, pw), rng.randint(245, 255), dtype=np.uint8)
        sb_h, nav_y = _draw_mobile_status_and_navbar(page, rng, draw_bottom_nav=(rng.random() < 0.75))
        # Browser / app URL header bar
        hdr_h = rng.randint(46, 68)
        hdr_y1 = sb_h + hdr_h
        page[sb_h:hdr_y1, :] = rng.randint(232, 246)
        cv2.rectangle(page, (22, sb_h + 10), (pw - 22, hdr_y1 - 10), 255, -1)
        cv2.rectangle(page, (22, sb_h + 10), (pw - 22, hdr_y1 - 10), 195, 1)
        cv2.putText(page, rng.choice(["amazon.com/returns/label", "usps.com/shipping", "ups.com/label-print"]),
                    (36, hdr_y1 - 20), cv2.FONT_HERSHEY_SIMPLEX, 0.48, 85, 1, cv2.LINE_AA)
        page[hdr_y1:hdr_y1 + 2, :] = 205

        use_ship = (rng.random() < 0.65)
        lbl = ship_pool[rng.randrange(len(ship_pool))] if use_ship else rma_pool[rng.randrange(len(rma_pool))]
        kind = 0 if use_ship else 1
        rot = rng.choice([0, 1, 3]) if use_ship else 0
        sideways = rot in (1, 3)
        bh_s, bw_s = lbl.shape
        asp = (bh_s / max(1.0, bw_s)) if sideways else (bw_s / max(1.0, bh_s))
        asp = max(0.50, min(2.2, asp))
        dw = max(180, min(pw - 36, int(pw * rng.uniform(0.68, 0.92))))
        dh = max(160, min(nav_y - hdr_y1 - 64, int(round(dw / asp))))
        dw = max(180, min(pw - 36, int(round(dh * asp))))
        lx = (pw - dw) // 2
        ly = rng.randint(hdr_y1 + 24, max(hdr_y1 + 25, nav_y - dh - 24))
        _blit(page, lbl, lx, ly, dw, dh, rot, multiply=False)
        _draw_border(page, lx, ly, lx + dw - 1, ly + dh - 1, rng.randint(0, 2), rng)
        if ly - hdr_y1 >= 90:
            _draw_text_lines(page, 26, hdr_y1 + 22, pw - 52, min(3, (ly - hdr_y1 - 36) // 24), rng)
        if nav_y - (ly + dh) >= 90:
            _draw_text_lines(page, 26, ly + dh + 26, pw - 52, min(3, (nav_y - ly - dh - 36) // 24), rng)
        if rng.random() < 0.25:
            _draw_android_volume_slider(page, rng)
        bx0, by0, bx1, by1 = lx / pw, ly / ph, (lx + dw) / pw, (ly + dh) / ph
        qn = _rect_quad(bx0, by0, bx1, by1)
        return page, [(bx0, by0, bx1, by1, kind, rot, 0.0, 0.0, 0.0, qn, 1.0, 0.0, _homography_grid_9x9(qn))]

    else:
        # Sub-mode C: Desktop / Mobile Webpage Screenshot (Mind2Web / ScreenSpot bg + embedded label/QR card)
        landscape = (rng.random() < 0.60)
        pw, ph = (864, 576) if landscape else (576, 864)
        if ui_web:
            page = cv2.resize(ui_web[rng.randrange(len(ui_web))], (pw, ph), interpolation=cv2.INTER_AREA)
        else:
            page = np.full((ph, pw), rng.randint(238, 252), dtype=np.uint8)
            _draw_text_lines(page, 24, 90, pw - 48, 16, rng)
        # Browser tab & URL bar chrome at top
        chr_h = rng.randint(44, 62)
        page[:chr_h, :] = rng.randint(215, 242)
        cv2.rectangle(page, (56, 12), (pw - 56, chr_h - 10), 255, -1)
        page[chr_h:chr_h + 2, :] = 185

        use_ship = (rng.random() < 0.60)
        lbl = ship_pool[rng.randrange(len(ship_pool))] if use_ship else rma_pool[rng.randrange(len(rma_pool))]
        kind = 0 if use_ship else 1
        rot = rng.choice([0, 1]) if use_ship else 0
        sideways = rot in (1, 3)
        bh_s, bw_s = lbl.shape
        asp = (bh_s / max(1.0, bw_s)) if sideways else (bw_s / max(1.0, bh_s))
        asp = max(0.55, min(2.2, asp))
        dw = max(180, min(int(pw * 0.72), int(pw * rng.uniform(0.38, 0.68))))
        dh = max(150, min(ph - chr_h - 48, int(round(dw / asp))))
        dw = max(180, min(pw - 48, int(round(dh * asp))))
        lx = rng.randint(24, max(25, pw - dw - 24))
        ly = rng.randint(chr_h + 20, max(chr_h + 21, ph - dh - 20))
        # White card backing with crisp border/shadow
        cv2.rectangle(page, (max(0, lx - 10), max(chr_h + 2, ly - 10)),
                      (min(pw - 1, lx + dw + 10), min(ph - 1, ly + dh + 10)), 255, -1)
        _blit(page, lbl, lx, ly, dw, dh, rot, multiply=False)
        _draw_border(page, lx, ly, lx + dw - 1, ly + dh - 1, rng.randint(1, 2), rng)
        bx0, by0, bx1, by1 = lx / pw, ly / ph, (lx + dw) / pw, (ly + dh) / ph
        qn = _rect_quad(bx0, by0, bx1, by1)
        return page, [(bx0, by0, bx1, by1, kind, rot, 0.0, 0.0, 0.0, qn, 1.0, 0.0, _homography_grid_9x9(qn))]


def _overlaps_boxes_core(ox0: int, oy0: int, ox1: int, oy1: int, pw: int, ph: int, boxes) -> bool:
    """Returns True if overlay rect overlaps > 12% of any GT box's inner 75% core."""
    for b in boxes:
        bx0, by0, bx1, by1 = b[0] * pw, b[1] * ph, b[2] * pw, b[3] * ph
        bw, bh = max(1.0, bx1 - bx0), max(1.0, by1 - by0)
        cx0, cy0 = bx0 + 0.125 * bw, by0 + 0.125 * bh
        cx1, cy1 = bx1 - 0.125 * bw, by1 - 0.125 * bh
        ix0, iy0 = max(ox0, cx0), max(oy0, cy0)
        ix1, iy1 = min(ox1, cx1), min(oy1, cy1)
        if ix1 > ix0 and iy1 > iy0:
            inter = (ix1 - ix0) * (iy1 - iy0)
            core_a = max(1.0, (cx1 - cx0) * (cy1 - cy0))
            if inter > 0.12 * core_a:
                return True
    return False


def _apply_universal_overlays_and_distortions(page: np.ndarray, boxes, is_digital: bool, rng: random.Random):
    """
    Universal post-pass applied to ~78% of ALL generated pages (both positives AND hard negatives):
      - Digital screens/webpages: random OS/browser UI overlays (Android volume slider, heads-up
        notification banner, toast/cookie bar, Android bottom-left screenshot preview thumbnail,
        floating FAB/chat bubble, scrollbar) + messaging-app JPEG artifacts + pinch-zoom DPI
        resampling + Night-Light/dim-screen contrast shifts (keeping 0.0 deg / planar GT).
      - Physical/camera/PDF pages: directional half-page shadows, packing-tape glare, 1D motion
        or Gaussian defocus blur, CMOS sensor noise, JPEG artifacts, and margin clutter.
      Applied symmetrically to 0-box negatives so overlays/distortions never act as class shortcuts.
    """
    if rng.random() > 0.78:
        return page, boxes
    ph, pw = page.shape
    add_illum = 0.0
    add_sharp = 0.0

    if is_digital:
        # 1. Random OS / Browser UI Overlays (~68% of digital pages)
        if rng.random() < 0.68:
            # 1a. Android vertical Volume Slider pill (right or left edge)
            if rng.random() < 0.42:
                _draw_android_volume_slider(page, rng)
            # 1b. Top Heads-Up Notification Banner (floating rounded card near top)
            if rng.random() < 0.35:
                nh = rng.randint(52, 82)
                ny0 = rng.randint(14, max(15, int(ph * 0.08)))
                ny1 = min(ph - 12, ny0 + nh)
                nx0, nx1 = rng.randint(14, 28), pw - rng.randint(14, 28)
                if not _overlaps_boxes_core(nx0, ny0, nx1, ny1, pw, ph, boxes):
                    bg = rng.choice([rng.randint(24, 58), rng.randint(238, 254)])
                    fg = 235 if bg < 128 else 30
                    cv2.rectangle(page, (nx0, ny0), (nx1, ny1), bg, -1)
                    cv2.rectangle(page, (nx0, ny0), (nx1, ny1), 160 if bg >= 128 else 85, 1)
                    cv2.circle(page, (nx0 + 26, (ny0 + ny1) // 2), 14, fg, -1)
                    cv2.putText(page, rng.choice(["Messages • now", "Gmail • New order", "System • Screenshot"]),
                                (nx0 + 50, ny0 + 24), cv2.FONT_HERSHEY_SIMPLEX, 0.46, fg, 1, cv2.LINE_AA)
                    cv2.line(page, (nx0 + 50, ny0 + 42), (min(nx1 - 24, nx0 + 240), ny0 + 42), fg, 2)
            # 1c. Bottom Toast / Snackbar / Cookie Consent Bar
            if rng.random() < 0.35:
                th = rng.randint(40, 68)
                ty1 = ph - rng.randint(18, max(19, int(ph * 0.07)))
                ty0 = max(12, ty1 - th)
                tx0, tx1 = rng.randint(24, 80), pw - rng.randint(24, 80)
                if not _overlaps_boxes_core(tx0, ty0, tx1, ty1, pw, ph, boxes):
                    bg = rng.choice([rng.randint(28, 62), rng.randint(232, 248)])
                    fg = 240 if bg < 128 else 35
                    cv2.rectangle(page, (tx0, ty0), (tx1, ty1), bg, -1)
                    cv2.putText(page, rng.choice(["Screenshot saved", "Accept all cookies", "Copied to clipboard"]),
                                (tx0 + 18, (ty0 + ty1) // 2 + 5), cv2.FONT_HERSHEY_SIMPLEX, 0.48, fg, 1, cv2.LINE_AA)
            # 1d. Bottom-Left Android Screenshot-Preview Floating Thumbnail
            if rng.random() < 0.28:
                tw, th = rng.randint(76, 118), rng.randint(110, 165)
                tx0, ty1 = rng.randint(12, 24), ph - rng.randint(24, 52)
                tx1, ty0 = min(pw - 12, tx0 + tw), max(12, ty1 - th)
                if not _overlaps_boxes_core(tx0, ty0, tx1, ty1, pw, ph, boxes):
                    cv2.rectangle(page, (tx0, ty0), (tx1, ty1), rng.randint(230, 250), -1)
                    cv2.rectangle(page, (tx0, ty0), (tx1, ty1), rng.randint(40, 90), 2)
                    _draw_text_lines(page, tx0 + 8, ty0 + 18, max(24, tw - 16), 3, rng)
            # 1e. Floating FAB / Chat Bubble in lower-right or lower-left corner
            if rng.random() < 0.30:
                rad = rng.randint(20, 32)
                fx = (pw - rad - rng.randint(12, 24)) if rng.random() < 0.75 else (rad + rng.randint(12, 24))
                fy = ph - rad - rng.randint(68, 128)
                if not _overlaps_boxes_core(fx - rad, fy - rad, fx + rad, fy + rad, pw, ph, boxes):
                    bg = rng.randint(25, 115)
                    cv2.circle(page, (fx, fy), rad, bg, -1)
                    cv2.circle(page, (fx, fy), rad - 9, 245, 2)

        # 2. Digital Distortions (~65% of digital pages: JPEG, fractional zoom resampling, screen tint)
        if rng.random() < 0.45:
            q = rng.randint(32, 82)
            ok_j, enc = cv2.imencode(".jpg", page, [int(cv2.IMWRITE_JPEG_QUALITY), q])
            if ok_j:
                dec = cv2.imdecode(enc, cv2.IMREAD_GRAYSCALE)
                if dec is not None and dec.shape == page.shape:
                    page = dec
        if rng.random() < 0.35:
            sc = rng.uniform(0.58, 0.88)
            sm = cv2.resize(page, (max(64, int(pw * sc)), max(64, int(ph * sc))), interpolation=cv2.INTER_AREA)
            page = cv2.resize(sm, (pw, ph), interpolation=cv2.INTER_LINEAR)
            add_sharp = max(add_sharp, min(1.0, (0.90 - sc) / 0.40))
        if rng.random() < 0.40:
            alpha = rng.uniform(0.84, 1.04)
            beta = rng.uniform(-18.0, 12.0)
            page = np.clip(page.astype(np.float32) * alpha + beta, 0, 255).astype(np.uint8)
    else:
        # Physical / Camera / PDF / Waybill Distortions & Clutter
        if rng.random() < 0.42:
            if rng.random() < 0.65:
                lo = rng.randint(105, 175)
                hi = rng.randint(220, 255)
                ramp = (np.linspace(lo, hi, pw, dtype=np.float32)[None, :] / 255.0) if rng.random() < 0.5 \
                    else (np.linspace(lo, hi, ph, dtype=np.float32)[:, None] / 255.0)
                page = np.clip(page.astype(np.float32) * ramp, 0, 255).astype(np.uint8)
                add_illum = max(add_illum, min(1.0, (255.0 - lo) / 145.0))
            elif boxes:
                b0 = boxes[0]
                page = _add_tape_glare(page, int(b0[0] * pw), int(b0[1] * ph), int(b0[2] * pw), int(b0[3] * ph), rng)
                add_illum = max(add_illum, 0.85)
        if rng.random() < 0.42:
            if rng.random() < 0.45:
                # 1D directional motion-blur kernel (3 or 5 px)
                ks = rng.choice([3, 5])
                ker = np.zeros((ks, ks), dtype=np.float32)
                if rng.random() < 0.5:
                    ker[ks // 2, :] = 1.0 / ks
                else:
                    ker[:, ks // 2] = 1.0 / ks
                page = cv2.filter2D(page, -1, ker)
                add_sharp = max(add_sharp, 0.55 if ks == 3 else 0.80)
            else:
                sig = rng.uniform(0.75, 1.85)
                page = cv2.GaussianBlur(page, (0, 0), sig)
                add_sharp = max(add_sharp, min(1.0, sig / 2.0))
        if rng.random() < 0.45:
            # CMOS sensor noise and/or JPEG compression
            if rng.random() < 0.60:
                sigma = rng.uniform(2.5, 9.5)
                noise = np.random.normal(0.0, sigma, page.shape).astype(np.float32)
                page = np.clip(page.astype(np.float32) + noise, 0, 255).astype(np.uint8)
            if rng.random() < 0.65:
                q = rng.randint(35, 82)
                ok_j, enc = cv2.imencode(".jpg", page, [int(cv2.IMWRITE_JPEG_QUALITY), q])
                if ok_j:
                    dec = cv2.imdecode(enc, cv2.IMREAD_GRAYSCALE)
                    if dec is not None and dec.shape == page.shape:
                        page = dec
        if rng.random() < 0.35:
            # Margin physical clutter (cardboard crease line or stamp circle outside GT core)
            if rng.random() < 0.60:
                sx = rng.randint(12, pw - 12)
                cv2.line(page, (sx, 0), (max(0, min(pw - 1, sx + rng.randint(-30, 30))), ph - 1),
                         rng.randint(135, 205), rng.randint(1, 3))
            else:
                cx, cy, rad = rng.randint(36, pw - 36), rng.randint(36, ph - 36), rng.randint(18, 34)
                if not _overlaps_boxes_core(cx - rad, cy - rad, cx + rad, cy + rad, pw, ph, boxes):
                    cv2.circle(page, (cx, cy), rad, rng.randint(110, 175), 2)

    if boxes and (add_illum > 0.0 or add_sharp > 0.0):
        boxes = [(b[0], b[1], b[2], b[3], b[4], b[5], b[6],
                  max(float(b[7]), add_illum), max(float(b[8]), add_sharp),
                  b[9], b[10], b[11], b[12]) for b in boxes]
    return page, boxes


def generate_page_raw(rng: random.Random, pools, is_val: bool):
    page, boxes, is_digital = _generate_page_raw_core(rng, pools, is_val)
    if not is_val:
        page, boxes = _apply_universal_overlays_and_distortions(page, boxes, is_digital, rng)
    return page, boxes


def _generate_page_raw_core(rng: random.Random, pools, is_val: bool):
    """
    Generates a uint8 page + normalized GT boxes (13-tuples):
      (x0, y0, x1, y1, kind, orient_cls, gt_log_asp, gt_illum, gt_sharp,
       quad8_norm, has_exact_geom, gt_angle_deg, mesh9x9_norm)
    Primary distribution:
      ~10% real user phone positive QR/label screenshots (with 25% synthetic Android volume slider!)
      ~24% synthetic mobile app & webpage screenshots (modal sheets, browser chrome, volume slider)
      ~18% hard-negative natural photos, plain documents & non-label UI/webpage screenshots (0 boxes!)
      ~11% Teacher-curated bad_pool + ~12% 3D/curved camera parcels + ~25% digital carrier PDFs
    """
    ship_pool = pools["ship"][1 if is_val else 0]
    rma_pool = pools["rma"][1 if is_val else 0]
    doc_pool = pools["docs"][1 if is_val else 0]
    bad_pool = pools.get("bad_annotated", ([], []))[1 if is_val else 0]
    chopped_pool = pools.get("chopped", ([], []))[0]
    ss_pos_pool = pools.get("ss_pos", ([], []))[1 if is_val else 0]
    ss_neg_pool = pools.get("ss_neg", ([], []))[1 if is_val else 0]
    photo_neg_pool = pools.get("photo_neg", ([], []))[1 if is_val else 0]
    ui_mob_pool = pools.get("ui_mob", ([], []))[1 if is_val else 0]
    ui_web_pool = pools.get("ui_web", ([], []))[1 if is_val else 0]

    r_branch = rng.random()

    # 10% Real user phone positive screenshots (with optional flip & Android volume slider!)
    if ss_pos_pool and r_branch < 0.10:
        im_r, (bx0, by0, bx1, by1, kind) = ss_pos_pool[rng.randrange(len(ss_pos_pool))]
        page = im_r.copy()
        if rng.random() < 0.45:
            page = np.flip(page, axis=1).copy()
            bx0, bx1 = 1.0 - bx1, 1.0 - bx0
        if rng.random() < 0.28:
            _draw_android_volume_slider(page, rng)
        ph, pw = page.shape
        orient_cls = 1 if ((bx1 - bx0) * pw) > ((by1 - by0) * ph * 1.20) else 0
        qn = _rect_quad(bx0, by0, bx1, by1)
        return page, [(bx0, by0, bx1, by1, kind, orient_cls, 0.0, 0.0, 0.0,
                       qn, 1.0, 0.0, _homography_grid_9x9(qn))], True

    # 24% Synthetic Mobile App & Webpage Screenshots (modal sheets, browser chrome, Android volume slider)
    if r_branch < 0.34:
        pg, bxs = _generate_screenshot_page(rng, pools, is_val)
        return pg, bxs, True

    # 18% Hard-Negative Natural Photos, Non-Label Phone Screenshots, UI/Webpage Screens & Plain Docs (0 boxes!)
    if r_branch < 0.52:
        neg_r = rng.random()
        if neg_r < 0.30 and photo_neg_pool:
            im = photo_neg_pool[rng.randrange(len(photo_neg_pool))]
            ph, pw = (576, 864) if im.shape[1] >= im.shape[0] else (864, 576)
            page = cv2.resize(im, (pw, ph), interpolation=cv2.INTER_AREA)
            if rng.random() < 0.5:
                page = np.flip(page, axis=1).copy()
            return page, [], False
        elif neg_r < 0.55 and ss_neg_pool:
            im = ss_neg_pool[rng.randrange(len(ss_neg_pool))]
            ph, pw = (576, 864) if im.shape[1] >= im.shape[0] else (1152 if im.shape[0] > im.shape[1] * 1.65 else 864, 576)
            page = cv2.resize(im, (pw, ph), interpolation=cv2.INTER_AREA)
            return page, [], True
        elif neg_r < 0.78 and ui_mob_pool:
            im = ui_mob_pool[rng.randrange(len(ui_mob_pool))]
            page = cv2.resize(im, (576, 1024), interpolation=cv2.INTER_AREA)
            return page, [], True
        elif neg_r < 0.92 and ui_web_pool:
            im = ui_web_pool[rng.randrange(len(ui_web_pool))]
            ph, pw = (576, 864) if im.shape[1] >= im.shape[0] else (864, 576)
            page = cv2.resize(im, (pw, ph), interpolation=cv2.INTER_AREA)
            return page, [], True
        elif doc_pool:
            im = doc_pool[rng.randrange(len(doc_pool))]
            page = cv2.resize(im, (576, 864), interpolation=cv2.INTER_AREA)
            return page, [], False

    # 11% real Teacher-distilled bad cases (axis-aligned AABB only -> has_exact_geom = 0.0)
    if bad_pool and r_branch < 0.63:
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
        orient_cls = 1 if ((bx1 - bx0) * pw) > ((by1 - by0) * ph * 1.15) else 0
        return page, [(bx0, by0, bx1, by1, kind, orient_cls, 0.0, 0.90, 0.25,
                       _rect_quad(bx0, by0, bx1, by1), 0.0, 0.0, None)], False

    # ~12% synthetic dark-cardboard / poly-mailer / camera pages:
    #   ~28% curved cylindrical poly-mailer + specular tape glare (exact 9x9 backward mesh)
    #   ~58% 3D keystone perspective + ~14% affine skew
    if r_branch < 0.75:
        landscape = rng.random() < 0.45
        pw, ph = (864, 576) if landscape else (576, 864)
        bg_lum = rng.randint(35, 165)
        page = np.full((ph, pw), bg_lum, dtype=np.uint8)
        grad = np.linspace(-20, 20, pw, dtype=np.int16)[None, :]
        page = np.clip(page.astype(np.int16) + grad, 10, 205).astype(np.uint8)
        if rng.random() < 0.45:
            seam_x = rng.randint(pw // 4, pw * 3 // 4)
            cv2.line(page, (seam_x, 0), (seam_x + rng.randint(-40, 40), ph - 1), max(10, bg_lum - 28), rng.randint(2, 5))
        lbl = ship_pool[rng.randrange(len(ship_pool))] if rng.random() < 0.72 else rma_pool[rng.randrange(len(rma_pool))]
        kind = 0 if lbl.shape[0] >= lbl.shape[1] * 0.9 else 1
        rot = rng.choice([0, 1, 2, 3])
        src = np.rot90(lbl, rot)
        sh, sw = src.shape
        asp = max(0.5, min(2.1, sw / max(1.0, sh)))
        dw = max(108, min(pw - 108, int(round(pw * rng.uniform(0.24, 0.72)))))
        dh = max(96, min(ph - 108, int(round(dw / asp))))
        dw = max(108, min(pw - 108, int(round(dh * asp))))
        card = np.full((dh + 16, dw + 16), rng.randint(232, 255), dtype=np.uint8)
        card[8:8 + dh, 8:8 + dw] = cv2.resize(src, (dw, dh), interpolation=cv2.INTER_AREA)
        ch, cw = card.shape

        geom_r = rng.random()
        ordered = None
        mesh_norm = None
        gt_ang_deg = 0.0
        if geom_r < 0.28:
            # Curved poly-mailer / cylindrical arc surface warp with exact 9x9 backward (u, v) mesh
            cx = rng.uniform(cw * 0.56 + 24, pw - cw * 0.56 - 24)
            cy = rng.uniform(ch * 0.56 + 24, ph - ch * 0.56 - 24)
            ang_deg = rng.uniform(-12.0, 12.0)
            gt_ang_deg = -ang_deg
            rad_a = math.radians(ang_deg)
            ca, sa = math.cos(rad_a), math.sin(rad_a)
            horiz_curve = (rng.random() < 0.55)
            arc_sign = rng.choice([-1.0, 1.0])
            arc_frac = rng.uniform(0.055, 0.125)

            # Build exact inverse map for cv2.remap over full page
            yy_g, xx_g = np.mgrid[0:ph, 0:pw].astype(np.float32)
            dx_g = xx_g - cx
            dy_g = yy_g - cy
            # Un-rotate by -ang_deg
            lx_g = dx_g * ca + dy_g * sa
            ly_g = -dx_g * sa + dy_g * ca
            if horiz_curve:
                arc_amp = arc_frac * ch * arc_sign
                u_c = lx_g / max(1.0, float(cw))
                ly_flat = ly_g - arc_amp * (1.0 - 4.0 * u_c * u_c)
                v_c = ly_flat / max(1.0, float(ch))
            else:
                arc_amp = arc_frac * cw * arc_sign
                v_c = ly_g / max(1.0, float(ch))
                lx_flat = lx_g - arc_amp * (1.0 - 4.0 * v_c * v_c)
                u_c = lx_flat / max(1.0, float(cw))
            map_x = (u_c + 0.5) * (cw - 1.0)
            map_y = (v_c + 0.5) * (ch - 1.0)
            valid_m = (u_c >= -0.5) & (u_c <= 0.5) & (v_c >= -0.5) & (v_c <= 0.5)
            warped = cv2.remap(card, map_x, map_y, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=int(bg_lum))
            # Add subtle cylindrical shading along curve
            if horiz_curve:
                shade = 1.0 - 0.14 * np.clip(4.0 * u_c * u_c, 0.0, 1.0)
            else:
                shade = 1.0 - 0.14 * np.clip(4.0 * v_c * v_c, 0.0, 1.0)
            warped = np.clip(warped.astype(np.float32) * shade, 0, 255).astype(np.uint8)
            page[valid_m] = warped[valid_m]

            # Exact 9x9 ground-truth backward surface coordinates F(u, v) -> (px, py)
            u_m = _MESH_U - 0.5
            v_m = _MESH_V - 0.5
            if horiz_curve:
                lx_m = u_m * cw
                ly_m = v_m * ch + arc_amp * (1.0 - 4.0 * u_m * u_m)
            else:
                lx_m = u_m * cw + arc_amp * (1.0 - 4.0 * v_m * v_m)
                ly_m = v_m * ch
            px_m = np.clip(cx + lx_m * ca - ly_m * sa, 2.0, pw - 3.0)
            py_m = np.clip(cy + lx_m * sa + ly_m * ca, 2.0, ph - 3.0)
            mesh_px = np.stack([px_m, py_m], axis=-1).astype(np.float32)
            # 4 corners of the 9x9 mesh: TL=(0,0), TR=(0,8), BR=(8,8), BL=(8,0)
            ordered = np.array([
                mesh_px[0, 0], mesh_px[0, MESH_N - 1],
                mesh_px[MESH_N - 1, MESH_N - 1], mesh_px[MESH_N - 1, 0],
            ], dtype=np.float32)
            mesh_norm = np.stack([px_m / pw, py_m / ph], axis=-1).astype(np.float32)
            # Diagonal specular packing-tape glare streaks on curved poly-mailers
            min_x, max_x = int(px_m.min()), int(px_m.max())
            min_y, max_y = int(py_m.min()), int(py_m.max())
            if rng.random() < 0.70:
                page = _add_tape_glare(page, min_x, min_y, max_x, max_y, rng)
        elif geom_r < 0.86:
            # 3D keystone perspective warp (+-12% foreshortening + +-16 deg skew) directly onto page
            cx = rng.uniform(cw * 0.55 + 16, pw - cw * 0.55 - 16)
            cy = rng.uniform(ch * 0.55 + 16, ph - ch * 0.55 - 16)
            ang_deg = rng.uniform(-16.0, 16.0)
            gt_ang_deg = -ang_deg
            angle = math.radians(ang_deg)
            ca, sa = math.cos(angle), math.sin(angle)
            base_pts = np.array([
                [-cw / 2.0, -ch / 2.0],
                [cw / 2.0, -ch / 2.0],
                [cw / 2.0, ch / 2.0],
                [-cw / 2.0, ch / 2.0],
            ], dtype=np.float32)
            if rng.random() < 0.5:
                top_sc = rng.uniform(0.88, 1.12)
                bot_sc = 2.0 - top_sc
                base_pts[0, 0] *= top_sc
                base_pts[1, 0] *= top_sc
                base_pts[2, 0] *= bot_sc
                base_pts[3, 0] *= bot_sc
            else:
                left_sc = rng.uniform(0.88, 1.12)
                right_sc = 2.0 - left_sc
                base_pts[0, 1] *= left_sc
                base_pts[3, 1] *= left_sc
                base_pts[1, 1] *= right_sc
                base_pts[2, 1] *= right_sc
            jitter = np.array([
                [rng.uniform(-0.04, 0.04) * cw, rng.uniform(-0.04, 0.04) * ch]
                for _ in range(4)
            ], dtype=np.float32)
            base_pts = base_pts + jitter
            rot_mat = np.array([[ca, -sa], [sa, ca]], dtype=np.float32)
            dst_pts = (base_pts @ rot_mat.T) + np.array([[cx, cy]], dtype=np.float32)
            dst_pts[:, 0] = np.clip(dst_pts[:, 0], 6.0, pw - 7.0)
            dst_pts[:, 1] = np.clip(dst_pts[:, 1], 6.0, ph - 7.0)

            src_pts = np.array([[0, 0], [cw - 1, 0], [cw - 1, ch - 1], [0, ch - 1]], dtype=np.float32)
            H = cv2.getPerspectiveTransform(src_pts, dst_pts)
            warped = cv2.warpPerspective(card, H, (pw, ph), borderValue=bg_lum)
            wmask = cv2.warpPerspective(np.full((ch, cw), 255, dtype=np.uint8), H, (pw, ph), borderValue=0)
            m = wmask > 128
            page[m] = warped[m]
            ordered = _order_quad_tl_tr_br_bl(dst_pts)
        else:
            angle = rng.uniform(-22.0, 22.0)
            gt_ang_deg = angle  # cv2.getRotationMatrix2D rotates CCW by +angle, so deskew is +angle CW
            M = cv2.getRotationMatrix2D((cw / 2.0, ch / 2.0), angle, 1.0)
            cos_a, sin_a = abs(M[0, 0]), abs(M[0, 1])
            nw = int(ch * sin_a + cw * cos_a)
            nh = int(ch * cos_a + cw * sin_a)
            M[0, 2] += (nw / 2.0) - cw / 2.0
            M[1, 2] += (nh / 2.0) - ch / 2.0
            rot_card = cv2.warpAffine(card, M, (nw, nh), borderValue=bg_lum)
            rot_mask = cv2.warpAffine(np.full((ch, cw), 255, dtype=np.uint8), M, (nw, nh), borderValue=0)
            if nw < pw - 20 and nh < ph - 20:
                lx = rng.randint(10, pw - nw - 10)
                ly = rng.randint(10, ph - nh - 10)
                m = rot_mask > 128
                page[ly:ly + nh, lx:lx + nw][m] = rot_card[m]
                c_pts = np.array([[0, 0, 1], [cw - 1, 0, 1], [cw - 1, ch - 1, 1], [0, ch - 1, 1]], dtype=np.float32)
                t_pts = (c_pts @ M.T) + np.array([[lx, ly]], dtype=np.float32)
                ordered = _order_quad_tl_tr_br_bl(t_pts)

        if ordered is not None:
            gt_illum = 0.85
            if rng.random() < 0.40:
                min_x, max_x = int(ordered[:, 0].min()), int(ordered[:, 0].max())
                min_y, max_y = int(ordered[:, 1].min()), int(ordered[:, 1].max())
                if rng.random() < 0.50:
                    page = _add_tape_glare(page, min_x, min_y, max_x, max_y, rng)
                else:
                    gx_c = rng.randint(max(0, min_x), min(pw - 1, max_x))
                    gy_c = rng.randint(max(0, min_y), min(ph - 1, max_y))
                    rad = rng.randint(32, 96)
                    glare = np.zeros((ph, pw), dtype=np.uint8)
                    cv2.circle(glare, (gx_c, gy_c), rad, rng.randint(45, 115), -1)
                    glare = cv2.GaussianBlur(glare, (0, 0), rad * 0.45)
                    page = np.clip(page.astype(np.int16) + glare.astype(np.int16), 0, 255).astype(np.uint8)
                gt_illum = 1.0
            gt_sharp = 0.0
            if rng.random() < 0.30:
                sig = rng.uniform(0.9, 2.0)
                page = cv2.GaussianBlur(page, (0, 0), sig)
                gt_sharp = min(1.0, sig / 2.0)
            qn = (
                float(ordered[0, 0] / pw), float(ordered[0, 1] / ph),
                float(ordered[1, 0] / pw), float(ordered[1, 1] / ph),
                float(ordered[2, 0] / pw), float(ordered[2, 1] / ph),
                float(ordered[3, 0] / pw), float(ordered[3, 1] / ph),
            )
            if mesh_norm is not None:
                bx0 = float(mesh_norm[:, :, 0].min())
                by0 = float(mesh_norm[:, :, 1].min())
                bx1 = float(mesh_norm[:, :, 0].max())
                by1 = float(mesh_norm[:, :, 1].max())
            else:
                bx0 = float(ordered[:, 0].min() / pw)
                by0 = float(ordered[:, 1].min() / ph)
                bx1 = float(ordered[:, 0].max() / pw)
                by1 = float(ordered[:, 1].max() / ph)
                mesh_norm = _homography_grid_9x9(qn)
            return page, [(bx0, by0, bx1, by1, kind, rot, 0.0, gt_illum, gt_sharp, qn, 1.0, gt_ang_deg, mesh_norm)], False

    use_web = (rng.random() < 0.76)
    mode = rng.randint(0, 12) if use_web else rng.randint(0, 8)
    landscape = (use_web and (mode == 5 or (mode == 0 and rng.random() < 0.2))) or ((not use_web) and mode == 5 and rng.random() < 0.5)
    pw, ph = (864, 576) if landscape else (576, 864)
    page = np.full((ph, pw), rng.randint(246, 255), dtype=np.uint8)

    if rng.random() < 0.65:
        _draw_text_lines(page, 16, 16, pw - 32, 1, rng)
        _draw_text_lines(page, 16, ph - 18, 120, 1, rng)

    boxes = []
    if use_web:
        if mode in (9, 10):
            doc = doc_pool[rng.randrange(len(doc_pool))]
            pad = rng.randint(10, 28)
            _blit(page, doc, pad, 26, pw - 2 * pad, ph - 52, 0, multiply=True)
        elif mode in (11, 12):
            if mode == 12 and rng.random() < 0.55:
                cv2.rectangle(page, (26, 64), (pw - 26, ph // 2), rng.randint(40, 120), 1)
                cv2.line(page, (26, 104), (pw - 26, 104), 80, 1)
            font_sc = rng.uniform(0.48, 0.68)
            step_y = rng.randint(26, 36)
            for r in range(rng.randint(10, 18)):
                ly = 56 + r * step_y
                if ly >= ph - 26:
                    break
                txt = f"Plain document paragraph line {r + 1} without any barcode."
                cv2.putText(page, txt, (28, ly), cv2.FONT_HERSHEY_SIMPLEX, font_sc, rng.randint(0, 40), 1, cv2.LINE_AA)
        elif mode in (0, 1, 2):
            lbl = ship_pool[rng.randrange(len(ship_pool))]
            rot = rng.randint(0, 3)
            sideways = rot in (1, 3)
            stretched = (rng.random() < 0.34)
            bh_src, bw_src = lbl.shape
            aspect_fix = 1.0
            if stretched:
                aspect_fix = rng.uniform(0.48, 0.78) if rng.random() < 0.42 else rng.uniform(1.28, 2.15)
            upright_wh = (bw_src / max(1.0, bh_src)) * aspect_fix
            asp = (1.0 / max(0.25, upright_wh)) if sideways else upright_wh
            asp = max(0.42, min(2.40, asp))
            dw = max(128, min(pw - 32, int(round(pw * rng.uniform(0.32, 0.90)))))
            dh = max(128, min(ph - 96, int(round(dw / asp))))
            dw = max(128, min(pw - 32, int(round(dh * asp))))
            actual_uwh = (dh / max(1.0, dw)) if sideways else (dw / max(1.0, dh))
            true_uwh = bw_src / max(1.0, bh_src)
            realized_fix = max(0.43, min(2.34, actual_uwh / max(0.25, true_uwh))) if stretched else 1.0
            gt_log_asp = max(-1.0, min(1.0, math.log(realized_fix) / 0.85))
            lx = rng.randint(14, max(14, pw - dw - 14))
            ly = rng.randint(32, max(32, ph - dh - 48))

            if ly >= 110:
                _draw_text_lines(page, 24, 40, pw - 48, min(4, (ly - 46) // 24), rng)
            if ph - (ly + dh) >= 80:
                if rng.random() < 0.65:
                    _draw_cut_line(page, 24, pw - 24, ly + dh + rng.randint(16, 32), rng.random() < 0.5)
                _draw_text_lines(page, 24, ly + dh + 48, pw - 48, min(4, (ph - ly - dh - 56) // 24), rng)
            if rng.random() < 0.60:
                doc = doc_pool[rng.randrange(len(doc_pool))]
                if ph - (ly + dh) >= 160:
                    _blit(page, doc, 18, ly + dh + 34, pw - 36, ph - (ly + dh) - 50, 0, multiply=True)
                elif ly >= 170:
                    _blit(page, doc, 18, 32, pw - 36, ly - 50, 0, multiply=True)
                elif pw - (lx + dw) >= 160:
                    _blit(page, doc, lx + dw + 20, 34, pw - (lx + dw) - 32, ph - 68, 0, multiply=True)
                elif lx >= 160:
                    _blit(page, doc, 16, 34, lx - 32, ph - 68, 0, multiply=True)

            _blit(page, lbl, lx, ly, dw, dh, rot, multiply=False)
            _draw_border(page, lx, ly, lx + dw - 1, ly + dh - 1, rng.randint(0, 3), rng)
            if chopped_pool and rng.random() < 0.18:
                frag = chopped_pool[rng.randrange(len(chopped_pool))]
                fh, fw = frag.shape
                strip = frag[fh * 3 // 4:, :fw // 2]
                if ly >= 96:
                    _blit(page, strip, rng.randint(0, pw // 2), 0, min(145, pw // 3), min(50, ly - 20), 0, multiply=True)
                elif ph - (ly + dh) >= 96:
                    sh_f = min(50, ph - (ly + dh) - 20)
                    _blit(page, strip, rng.randint(0, pw // 2), ph - sh_f, min(145, pw // 3), sh_f, 0, multiply=True)
            bx0, by0, bx1, by1 = lx / pw, ly / ph, (lx + dw) / pw, (ly + dh) / ph
            boxes.append((bx0, by0, bx1, by1, 0, rot, gt_log_asp, 0.0, 0.0, _rect_quad(bx0, by0, bx1, by1)))
        elif mode in (3, 4):
            slip = rma_pool[rng.randrange(len(rma_pool))]
            rot = 0 if rng.random() < 0.78 else rng.choice([1, 3])
            sideways = rot in (1, 3)
            bh_src, bw_src = slip.shape
            asp = (bh_src / max(1.0, bw_src)) if sideways else (bw_src / max(1.0, bh_src))
            asp = max(0.65, min(3.0, asp))
            dw = max(148, min(pw - 32, int(round(pw * rng.uniform(0.45, 0.88)))))
            dh = max(104, min(int(ph * 0.52), int(round(dw / asp))))
            lx = rng.randint(16, max(16, pw - dw - 16))
            ly = rng.randint(34, max(34, ph - dh - 64))
            if ph - (ly + dh) >= 120 and rng.random() < 0.5:
                _draw_text_lines(page, 24, ly + dh + 40, pw - 48, 3, rng)
            _blit(page, slip, lx, ly, dw, dh, rot, multiply=False)
            _draw_border(page, lx, ly, lx + dw - 1, ly + dh - 1, 1 if rng.random() < 0.35 else 0, rng)
            ocls = rot if sideways else (1 if dw > dh * 1.12 else 0)
            bx0, by0, bx1, by1 = lx / pw, ly / ph, (lx + dw) / pw, (ly + dh) / ph
            boxes.append((bx0, by0, bx1, by1, 1, ocls, 0.0, 0.0, 0.0, _rect_quad(bx0, by0, bx1, by1)))
        elif mode == 5:
            two_lbls = rng.random() < 0.60
            lw = int(round(pw * rng.uniform(0.36, 0.42)))
            lh = int(round(ph * rng.uniform(0.70, 0.84)))
            y0 = (ph - lh) // 2
            x1 = rng.randint(20, 42)
            x2 = pw - lw - rng.randint(20, 42)
            r1 = rng.choice([0, 2])
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], x1, y0, lw, lh, r1)
            _draw_border(page, x1, y0, x1 + lw - 1, y0 + lh - 1, rng.randint(0, 3), rng)
            b1 = (x1 / pw, y0 / ph, (x1 + lw) / pw, (y0 + lh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 0, r1, 0.0, 0.0, 0.0, _rect_quad(*b1)))
            if two_lbls:
                r2 = rng.choice([0, 2])
                _blit(page, ship_pool[rng.randrange(len(ship_pool))], x2, y0, lw, lh, r2)
                _draw_border(page, x2, y0, x2 + lw - 1, y0 + lh - 1, rng.randint(0, 3), rng)
                b2 = (x2 / pw, y0 / ph, (x2 + lw) / pw, (y0 + lh) / ph)
                boxes.append((b2[0], b2[1], b2[2], b2[3], 0, r2, 0.0, 0.0, 0.0, _rect_quad(*b2)))
            else:
                _blit(page, doc_pool[rng.randrange(len(doc_pool))], x2, y0, lw, lh, 0, multiply=True)
        elif mode in (6, 7):
            lw = int(round(pw * rng.uniform(0.72, 0.88)))
            lh = int(round(lw * rng.uniform(0.62, 0.72)))
            lx = (pw - lw) // 2
            ly = rng.randint(48, 84)
            cut_y = ly + lh + 24
            _draw_cut_line(page, 22, pw - 22, cut_y, rng.random() < 0.5)
            r1 = rng.choice([1, 3])
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], lx, ly, lw, lh, r1)
            _draw_border(page, lx, ly, lx + lw - 1, ly + lh - 1, rng.randint(1, 3), rng)
            sy = cut_y + 24
            sh = min(int(ph * 0.27), max(108, ph - sy - 34))
            sw = int(round(pw * rng.uniform(0.64, 0.86)))
            sx = (pw - sw) // 2
            _blit(page, rma_pool[rng.randrange(len(rma_pool))], sx, sy, sw, sh, 0)
            b1 = (lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph)
            b2 = (sx / pw, sy / ph, (sx + sw) / pw, (sy + sh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 0, r1, 0.0, 0.0, 0.0, _rect_quad(*b1)))
            boxes.append((b2[0], b2[1], b2[2], b2[3], 1, 1 if sw > sh * 1.12 else 0, 0.0, 0.0, 0.0, _rect_quad(*b2)))
        else:
            lw = int(round(pw * rng.uniform(0.74, 0.88)))
            lh = int(round(ph * 0.36))
            x0 = (pw - lw) // 2
            y1 = rng.randint(36, 58)
            y2 = y1 + lh + rng.randint(44, 68)
            r1, r2 = rng.choice([1, 3]), rng.choice([1, 3])
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], x0, y1, lw, lh, r1)
            _blit(page, ship_pool[rng.randrange(len(ship_pool))], x0, y2, lw, lh, r2)
            _draw_border(page, x0, y1, x0 + lw - 1, y1 + lh - 1, rng.randint(0, 2), rng)
            _draw_border(page, x0, y2, x0 + lw - 1, y2 + lh - 1, rng.randint(0, 2), rng)
            b1 = (x0 / pw, y1 / ph, (x0 + lw) / pw, (y1 + lh) / ph)
            b2 = (x0 / pw, y2 / ph, (x0 + lw) / pw, (y2 + lh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 0, r1, 0.0, 0.0, 0.0, _rect_quad(*b1)))
            boxes.append((b2[0], b2[1], b2[2], b2[3], 0, r2, 0.0, 0.0, 0.0, _rect_quad(*b2)))
    else:
        if mode == 8:
            _draw_text_lines(page, 32, 52, pw - 64, 18, rng)
        elif mode == 0:
            rot90 = rng.random() < 0.72
            carrier = rng.randint(0, 3)
            _draw_text_lines(page, 26, 44, pw - 52, 4, rng)
            if rot90:
                lw = int(pw * rng.uniform(0.76, 0.90))
                lh = int(lw * rng.uniform(0.64, 0.74))
                lx = (pw - lw) // 2
                ly = rng.randint(172, max(173, ph - lh - 92))
                lbl = _make_procedural_label(lh, lw, carrier, rng.randint(1, 3), rng)
                _blit(page, lbl, lx, ly, lw, lh, 1)
            else:
                lw = int(pw * rng.uniform(0.48, 0.64))
                lh = int(lw * rng.uniform(1.35, 1.55))
                lx = rng.randint(24, max(25, pw - lw - 24))
                ly = rng.randint(160, max(161, ph - lh - 40))
                lbl = _make_procedural_label(lw, lh, carrier, rng.randint(1, 3), rng)
                _blit(page, lbl, lx, ly, lw, lh, 0)
            if ly + lh + 64 < ph:
                _draw_text_lines(page, 26, ly + lh + 20, pw - 52, 2, rng)
                _draw_cut_line(page, lx, lx + lw, ly + lh + 54, False)
            b1 = (lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 0, 1 if rot90 else 0, 0.0, 0.0, 0.0, _rect_quad(*b1)))
        elif mode == 1:
            sx = rng.randint(32, 68)
            sw = pw - 2 * sx
            sy = rng.randint(42, 74)
            sh = rng.randint(146, 230)
            _draw_barcode_1d(page, sx + sw // 6, sy + 18, sw * 2 // 3, sh * 42 // 100, True, rng)
            cv2.rectangle(page, (sx, sy + sh * 54 // 100), (sx + sw, sy + sh), 170, 1)
            _draw_text_lines(page, sx + 10, sy + sh * 68 // 100, sw - 20, 2, rng)
            b1 = (sx / pw, sy / ph, (sx + sw) / pw, (sy + sh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 1, 1 if sw > sh else 0, 0.0, 0.0, 0.0, _rect_quad(*b1)))
        elif mode == 3:
            lw = int(pw * rng.uniform(0.42, 0.48))
            lh = int(ph * rng.uniform(0.44, 0.50))
            lx, ly = 24, 36
            lbl = _make_procedural_label(lw, lh, rng.choice([2, 3]), rng.randint(0, 1), rng)
            _blit(page, lbl, lx, ly, lw, lh, 0)
            _draw_text_lines(page, lx + lw + 36, 52, pw - (lx + lw + 56), 7, rng)
            _draw_text_lines(page, 24, ly + lh + 50, pw - 48, 6, rng)
            b1 = (lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 0, 0, 0.0, 0.0, 0.0, _rect_quad(*b1)))
        elif mode == 6:
            cw = int(pw * rng.uniform(0.36, 0.48))
            ch = int(cw * rng.uniform(1.05, 1.25))
            qr_card = np.full((ch, cw), 255, dtype=np.uint8)
            _draw_qr(qr_card, cw // 6, 20, cw * 2 // 3, rng)
            _draw_text_lines(qr_card, 14, ch - 28, cw - 28, 1, rng)
            sq_fix = rng.uniform(1.30, 2.00) if rng.random() < 0.35 else 1.0
            dw = min(pw - 32, int(round(cw * math.sqrt(sq_fix))))
            dh = max(100, int(round(ch / math.sqrt(sq_fix))))
            realized = (dw / max(1.0, dh)) / (cw / max(1.0, ch))
            gt_log_asp = max(-1.0, min(1.0, math.log(realized) / 0.85)) if sq_fix > 1.05 else 0.0
            cx, cy = (pw - dw) // 2, rng.randint(176, max(177, ph - dh - 90))
            _draw_text_lines(page, 26, 44, pw - 52, 3, rng)
            _blit(page, qr_card, cx, cy, dw, dh, 0, multiply=False)
            _draw_text_lines(page, 26, cy + dh + 46, pw - 52, 3, rng)
            b1 = (cx / pw, cy / ph, (cx + dw) / pw, (cy + dh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 1, 0, gt_log_asp, 0.0, 0.0, _rect_quad(*b1)))
        else:
            lw = int(pw * rng.uniform(0.72, 0.86))
            lh = int(lw * rng.uniform(0.62, 0.72))
            lx, ly = (pw - lw) // 2, rng.randint(36, 68)
            lbl = _make_procedural_label(lh, lw, rng.choice([1, 3]), 0, rng)
            _blit(page, lbl, lx, ly, lw, lh, 1)
            _draw_cut_line(page, 22, pw - 22, ly + lh + 34, rng.random() < 0.6)
            _draw_text_lines(page, 26, ly + lh + 66, pw - 52, 5, rng)
            b1 = (lx / pw, ly / ph, (lx + lw) / pw, (ly + lh) / ph)
            boxes.append((b1[0], b1[1], b1[2], b1[3], 0, 1, 0.0, 0.0, 0.0, _rect_quad(*b1)))

    gt_illum = 0.0
    gt_sharp = 0.0
    if rng.random() < 0.28:
        if rng.random() < 0.65:
            shade_lo = rng.randint(95, 165)
            shade_hi = rng.randint(215, 255)
            ramp = (np.linspace(shade_lo, shade_hi, pw, dtype=np.float32)[None, :] / 255.0) if rng.random() < 0.5 \
                else (np.linspace(shade_lo, shade_hi, ph, dtype=np.float32)[:, None] / 255.0)
            page = np.clip(page.astype(np.float32) * ramp, 0, 255).astype(np.uint8)
            gt_illum = min(1.0, (255.0 - shade_lo) / 145.0)
        else:
            blk = rng.randint(25, 85)
            wht = rng.randint(180, 232)
            page = (blk + (page.astype(np.int32) * (wht - blk)) // 255).astype(np.uint8)
            gt_illum = 0.65

    if rng.random() < 0.26:
        if rng.random() < 0.55:
            sig = rng.uniform(0.9, 2.2)
            page = cv2.GaussianBlur(page, (0, 0), sig)
            gt_sharp = min(1.0, sig / 2.0)
        else:
            sc = rng.uniform(0.42, 0.66)
            small = cv2.resize(page, (max(64, int(pw * sc)), max(64, int(ph * sc))), interpolation=cv2.INTER_AREA)
            page = cv2.resize(small, (pw, ph), interpolation=cv2.INTER_LINEAR)
            gt_sharp = min(1.0, (0.78 - sc) / 0.36)

    norm_boxes = [(b[0], b[1], b[2], b[3], int(b[4]), int(b[5]),
                   float(b[6]), max(float(b[7]), gt_illum), max(float(b[8]), gt_sharp), b[9],
                   1.0, 0.0, _homography_grid_9x9(b[9]))
                  for b in boxes]
    return page, norm_boxes, False


# ---- Vectorized Stage-A Target Encoder (40x28 portrait, QFL binary class mask + LTRB) ----

def encode_targets_stage_a(boxes):
    cls_bin = np.zeros((2, GRID_H, GRID_W), dtype=np.float32)
    pos_m = np.zeros((GRID_H, GRID_W), dtype=np.float32)
    box_t = np.zeros((4, GRID_H, GRID_W), dtype=np.float32)
    if not boxes:
        return cls_bin, pos_m, box_t

    best_area = np.full((GRID_H, GRID_W), 1e9, dtype=np.float32)
    for b in boxes:
        x0, y0, x1, y1, kind = b[0], b[1], b[2], b[3], int(b[4])
        bw = max(1e-4, x1 - x0)
        bh = max(1e-4, y1 - y0)
        area = bw * bh
        inside = (
            (_GX >= x0 + 0.10 * bw) & (_GX <= x1 - 0.10 * bw) &
            (_GY >= y0 + 0.10 * bh) & (_GY <= y1 - 0.10 * bh) &
            (area < best_area)
        )
        if not np.any(inside):
            continue
        best_area[inside] = area
        dl = np.clip(_GX[inside] - x0, 0.005, 0.995)
        dr = np.clip(x1 - _GX[inside], 0.005, 0.995)
        dt = np.clip(_GY[inside] - y0, 0.005, 0.995)
        db = np.clip(y1 - _GY[inside], 0.005, 0.995)
        cness = np.sqrt((np.minimum(dl, dr) / np.maximum(1e-4, np.maximum(dl, dr))) *
                        (np.minimum(dt, db) / np.maximum(1e-4, np.maximum(dt, db))))
        w = 0.25 + 0.75 * cness
        cls_bin[0, inside] = 0.0
        cls_bin[1, inside] = 0.0
        cls_bin[kind, inside] = 1.0
        pos_m[inside] = w
        box_t[0, inside] = dl
        box_t[1, inside] = dt
        box_t[2, inside] = dr
        box_t[3, inside] = db
    return cls_bin, pos_m, box_t


class StageADataset(IterableDataset):
    def __init__(self, pools, seed: int = 2026):
        super().__init__()
        self.pools = pools
        self.seed = seed

    def __iter__(self):
        wi = torch.utils.data.get_worker_info()
        wid = wi.id if wi is not None else 0
        rng = random.Random(self.seed + wid * 100003 + int(time.time() * 1000) % 99991)
        while True:
            page, boxes = generate_page_raw(rng, self.pools, is_val=False)
            # Portrait-canonical auto-transpose for landscape pages (matches Java QlLabelNet)
            if page.shape[1] > page.shape[0]:
                page = page.T.copy()
                boxes = [(b[1], b[0], b[3], b[2], b[4]) for b in boxes]
            feat = extract_features_stage_a(page)
            cls_bin, pos_m, box_t = encode_targets_stage_a(boxes)
            yield (
                torch.from_numpy(feat),
                torch.from_numpy(cls_bin),
                torch.from_numpy(pos_m),
                torch.from_numpy(box_t),
            )


class StageBCropDataset(IterableDataset):
    """Generates 160x160x8 +12%-padded crop-zoom ROIs (78% jittered positives with AABB + masked quad/3x3 quadratic mesh, 22% hard negatives)."""
    def __init__(self, pools, seed: int = 9091):
        super().__init__()
        self.pools = pools
        self.seed = seed

    def __iter__(self):
        wi = torch.utils.data.get_worker_info()
        wid = wi.id if wi is not None else 0
        rng = random.Random(self.seed + wid * 100003 + int(time.time() * 1000) % 99991)
        doc_pool = self.pools["docs"][0]
        chop_pool = self.pools.get("chopped", ([], []))[0]
        photo_neg = self.pools.get("photo_neg", ([], []))[0]
        ss_neg = self.pools.get("ss_neg", ([], []))[0]
        ui_mob = self.pools.get("ui_mob", ([], []))[0]
        ui_web = self.pools.get("ui_web", ([], []))[0]
        while True:
            page, boxes = generate_page_raw(rng, self.pools, is_val=False)
            ph, pw = page.shape
            if boxes and rng.random() < 0.74:
                b = boxes[rng.randrange(len(boxes))]
                x0, y0, x1, y1 = b[0] * pw, b[1] * ph, b[2] * pw, b[3] * ph
                bw, bh = max(16.0, x1 - x0), max(16.0, y1 - y0)
                # Simulate Stage-A jitter (+-7%) + +12% Stage-B context padding
                jx0 = x0 + rng.uniform(-0.07, 0.07) * bw
                jy0 = y0 + rng.uniform(-0.07, 0.07) * bh
                jx1 = x1 + rng.uniform(-0.07, 0.07) * bw
                jy1 = y1 + rng.uniform(-0.07, 0.07) * bh
                pad_x = max(8.0, (jx1 - jx0) * 0.12)
                pad_y = max(8.0, (jy1 - jy0) * 0.12)
                zx0 = max(0, int(round(jx0 - pad_x)))
                zy0 = max(0, int(round(jy0 - pad_y)))
                zx1 = min(pw - 1, int(round(jx1 + pad_x)))
                zy1 = min(ph - 1, int(round(jy1 + pad_y)))
                if zx1 <= zx0 + 16 or zy1 <= zy0 + 16:
                    continue
                zw, zh = float(zx1 - zx0 + 1), float(zy1 - zy0 + 1)
                crop = cv2.resize(page[zy0:zy1 + 1, zx0:zx1 + 1], (320, 320), interpolation=cv2.INTER_AREA)
                feat = extract_features_exact(crop, STAGE_B_IN)

                aabb_rel = [
                    max(-0.06, min(1.06, (x0 - zx0) / zw)),
                    max(-0.06, min(1.06, (y0 - zy0) / zh)),
                    max(-0.06, min(1.06, (x1 - zx0) / zw)),
                    max(-0.06, min(1.06, (y1 - zy0) / zh)),
                ]
                q = b[9]
                q_rel = []
                for ci in range(4):
                    rx = max(-0.06, min(1.06, (q[ci * 2] * pw - zx0) / zw))
                    ry = max(-0.06, min(1.06, (q[ci * 2 + 1] * ph - zy0) / zh))
                    q_rel.extend([rx, ry])
                has_exact = float(b[10])
                gt_ang_norm = max(-1.0, min(1.0, float(b[11]) / 25.0))
                mesh_norm = b[12]
                if has_exact > 0.5 and mesh_norm is not None:
                    mesh_rel = np.empty((MESH_N, MESH_N, 2), dtype=np.float32)
                    mesh_rel[:, :, 0] = (mesh_norm[:, :, 0] * pw - zx0) / zw
                    mesh_rel[:, :, 1] = (mesh_norm[:, :, 1] * ph - zy0) / zh
                    base_grid = _homography_grid_9x9(q_rel)
                    mesh_res_9 = np.clip(mesh_rel - base_grid, -0.12, 0.12)
                    # Exact 3x3 control points at u, v in {0.0, 0.5, 1.0} (indices 0, 4, 8)
                    mesh_res = mesh_res_9[0::4, 0::4, :].reshape(-1).astype(np.float32)
                else:
                    mesh_res = np.zeros((MESH_CTRL * MESH_CTRL * 2,), dtype=np.float32)
                # tgt (37 floats):
                # [0] valid, [1..4] aabb_rel, [5..12] quad_rel, [13] orient_cls,
                # [14] gt_ang_norm, [15] log_asp, [16] illum, [17] sharp, [18] has_exact, [19..36] mesh_res_3x3
                tgt = np.concatenate([
                    np.array([1.0, *aabb_rel, *q_rel, float(b[5]), gt_ang_norm,
                              float(b[6]), float(b[7]), float(b[8]), has_exact], dtype=np.float32),
                    mesh_res,
                ])
            else:
                r = rng.random()
                neg_src = None
                if r < 0.22 and photo_neg:
                    neg_src = photo_neg[rng.randrange(len(photo_neg))]
                elif r < 0.42 and ss_neg:
                    neg_src = ss_neg[rng.randrange(len(ss_neg))]
                elif r < 0.60 and ui_mob:
                    neg_src = ui_mob[rng.randrange(len(ui_mob))]
                elif r < 0.74 and ui_web:
                    neg_src = ui_web[rng.randrange(len(ui_web))]
                elif r < 0.86 and doc_pool:
                    neg_src = doc_pool[rng.randrange(len(doc_pool))]

                if neg_src is not None:
                    dh, dw = neg_src.shape
                    cw = max(64, int(dw * rng.uniform(0.35, 0.95)))
                    ch = max(64, int(dh * rng.uniform(0.35, 0.95)))
                    cx = rng.randint(0, max(0, dw - cw))
                    cy = rng.randint(0, max(0, dh - ch))
                    crop = cv2.resize(neg_src[cy:cy + ch, cx:cx + cw], (320, 320), interpolation=cv2.INTER_AREA)
                elif r < 0.94 and chop_pool:
                    fr = chop_pool[rng.randrange(len(chop_pool))]
                    fh, fw = fr.shape
                    strip = fr[fh * 2 // 3:, :fw // 2]
                    crop = np.full((320, 320), 255, dtype=np.uint8)
                    _blit(crop, strip, rng.randint(0, 140), rng.randint(0, 220), 160, 70, 0)
                else:
                    crop = np.full((320, 320), rng.randint(235, 255), dtype=np.uint8)
                    if rng.random() < 0.5:
                        cv2.rectangle(crop, (24, 24), (296, 296), rng.randint(30, 120), 1)
                    _draw_text_lines(crop, 28, 42, 260, rng.randint(6, 11), rng)
                if rng.random() < 0.55:
                    crop, _ = _apply_universal_overlays_and_distortions(crop, [], rng.random() < 0.55, rng)
                feat = extract_features_exact(crop, STAGE_B_IN)
                tgt = np.zeros((19 + MESH_CTRL * MESH_CTRL * 2,), dtype=np.float32)
            yield torch.from_numpy(feat), torch.from_numpy(tgt)


# ---- BatchNorm-Folded QAT Building Blocks (1-to-1 with QlLabelNet.java QLN7) ----

def _apply_act(x: torch.Tensor, act: int) -> torch.Tensor:
    if act == ACT_RELU:
        return F.relu(x)
    if act == ACT_HSWISH:
        return F.hardswish(x)
    return x


class FoldedConvNormAct(nn.Module):
    """Conv2d + optional BatchNorm2d (and optional training-time RepVGG 1x1 + identity BN branches) with INT8 STE QAT."""
    def __init__(self, in_ch: int, out_ch: int, k: int, stride: int = 1,
                 groups: int = 1, pad: int = 0, act: int = ACT_NONE,
                 use_bn: bool = True, quantize: bool = True, use_repvgg: bool = False):
        super().__init__()
        self.in_ch = in_ch
        self.out_ch = out_ch
        self.k = k
        self.stride = stride
        self.groups = groups
        self.pad = pad
        self.act = act
        self.use_bn = use_bn
        self.quantize = quantize
        self.use_repvgg = bool(
            use_repvgg and use_bn and groups == in_ch == out_ch and k > 1 and stride == 1 and pad == k // 2
        )
        self.qat_frozen = False
        self.conv = nn.Conv2d(in_ch, out_ch, k, stride=stride, padding=pad, groups=groups, bias=not use_bn)
        self.bn = nn.BatchNorm2d(out_ch) if use_bn else None
        if self.use_repvgg:
            self.rep_conv1 = nn.Conv2d(in_ch, out_ch, 1, stride=1, padding=0, groups=groups, bias=False)
            self.rep_bn1 = nn.BatchNorm2d(out_ch)
            self.rep_bn_id = nn.BatchNorm2d(out_ch)
        else:
            self.rep_conv1 = None
            self.rep_bn1 = None
            self.rep_bn_id = None

    def get_folded_wb(self):
        w = self.conv.weight
        if self.use_bn:
            inv_std = torch.rsqrt(self.bn.running_var + self.bn.eps)
            scale = self.bn.weight * inv_std
            w_f = w * scale.reshape(-1, 1, 1, 1)
            b_f = self.bn.bias - self.bn.running_mean * scale
            if self.use_repvgg:
                s1 = self.rep_bn1.weight * torch.rsqrt(self.rep_bn1.running_var + self.rep_bn1.eps)
                w1 = self.rep_conv1.weight * s1.reshape(-1, 1, 1, 1)
                b1 = self.rep_bn1.bias - self.rep_bn1.running_mean * s1
                sid = self.rep_bn_id.weight * torch.rsqrt(self.rep_bn_id.running_var + self.rep_bn_id.eps)
                bid = self.rep_bn_id.bias - self.rep_bn_id.running_mean * sid
                c_idx = self.k // 2
                w_center = w1 + sid.reshape(-1, 1, 1, 1)
                w_f = w_f + F.pad(w_center, (c_idx, c_idx, c_idx, c_idx))
                b_f = b_f + b1 + bid
            return w_f, b_f
        return w, self.conv.bias

    def forward(self, x):
        if self.qat_frozen or (not self.training):
            w_f, b_f = self.get_folded_wb()
            if self.quantize:
                max_abs = w_f.detach().abs().amax(dim=(1, 2, 3), keepdim=True).clamp(min=1e-8)
                scale = max_abs / 127.0
                w_q = torch.clamp(torch.round(w_f / scale), -127.0, 127.0) * scale
                w_f = w_f + (w_q - w_f).detach()
                # Dynamic per-pixel symmetric INT8 activation STE matching Java byte[] ART-SDOT 1x1 path
                if self.k == 1 and self.stride == 1 and self.pad == 0 and self.groups == 1:
                    x_max = x.detach().abs().amax(dim=1, keepdim=True)
                    x_sc = x_max.clamp(min=1e-8) / 127.0
                    x_q = torch.where(
                        x_max > 1e-8,
                        torch.clamp(torch.round(x / x_sc), -127.0, 127.0) * x_sc,
                        torch.zeros_like(x),
                    )
                    x = x + (x_q - x).detach()
            y = F.conv2d(x, w_f, b_f, self.stride, self.pad, 1, self.groups)
            return _apply_act(y, self.act)
        y = self.conv(x)
        if self.use_bn:
            y = self.bn(y)
            if self.use_repvgg:
                y = y + self.rep_bn1(self.rep_conv1(x)) + self.rep_bn_id(x)
        return _apply_act(y, self.act)

    def copy_from_torchvision_cna(self, cna):
        with torch.no_grad():
            self.conv.weight.copy_(cna[0].weight)
            self.bn.weight.copy_(cna[1].weight)
            self.bn.bias.copy_(cna[1].bias)
            self.bn.running_mean.copy_(cna[1].running_mean)
            self.bn.running_var.copy_(cna[1].running_var)


class FoldedMV3Block(nn.Module):
    """Exact 1-to-1 match to torchvision MobileNetV3 InvertedResidual + Java QlLabelNet.MV3Block."""
    def __init__(self, in_ch: int, mid_ch: int, out_ch: int, k: int, stride: int,
                 act: int, se_ch: int = 0, residual: bool = False, repvgg_dw: bool = False):
        super().__init__()
        self.has_expand = (mid_ch != in_ch)
        self.has_se = (se_ch > 0)
        self.residual = residual
        self.pw_expand = FoldedConvNormAct(in_ch, mid_ch, 1, 1, 1, 0, act, use_bn=True, quantize=True) if self.has_expand else None
        self.dw_conv = FoldedConvNormAct(mid_ch, mid_ch, k, stride, mid_ch, k // 2, act,
                                         use_bn=True, quantize=True, use_repvgg=repvgg_dw)
        # QLN7: FP32 SE gates for small blocks; QAT INT8 for mid_ch >= 240 (~5.0-5.5 MB total)
        quant_se = (mid_ch >= 240)
        self.se_fc1 = FoldedConvNormAct(mid_ch, se_ch, 1, 1, 1, 0, ACT_RELU, use_bn=False, quantize=quant_se) if self.has_se else None
        self.se_fc2 = FoldedConvNormAct(se_ch, mid_ch, 1, 1, 1, 0, ACT_NONE, use_bn=False, quantize=quant_se) if self.has_se else None
        self.pw_project = FoldedConvNormAct(mid_ch, out_ch, 1, 1, 1, 0, ACT_NONE, use_bn=True, quantize=True)

    def forward(self, x):
        h = self.pw_expand(x) if self.has_expand else x
        h = self.dw_conv(h)
        if self.has_se:
            gap = h.mean(dim=(2, 3), keepdim=True)
            gate = F.hardsigmoid(self.se_fc2(self.se_fc1(gap)))
            h = h * gate
        out = self.pw_project(h)
        if self.residual:
            out = out + x
        return out

    @classmethod
    def from_torchvision(cls, tv_blk, drop_se: bool = False, act_override: int = None):
        subs = list(tv_blk.block)
        idx = 0
        first = subs[0]
        if first[0].kernel_size == (1, 1):
            in_ch, mid_ch = first[0].in_channels, first[0].out_channels
            idx = 1
        else:
            in_ch = mid_ch = first[0].in_channels
        dw = subs[idx]
        k = dw[0].kernel_size[0]
        stride = dw[0].stride[0]
        act = act_override if act_override is not None else (ACT_HSWISH if isinstance(dw[-1], nn.Hardswish) else ACT_RELU)
        idx += 1
        se_mod = None
        se_ch = 0
        if idx < len(subs) and type(subs[idx]).__name__ == "SqueezeExcitation":
            se_mod = subs[idx]
            se_ch = 0 if drop_se else se_mod.fc1.out_channels
            idx += 1
        proj = subs[idx]
        out_ch = proj[0].out_channels
        blk = cls(in_ch, mid_ch, out_ch, k, stride, act, se_ch=se_ch, residual=tv_blk.use_res_connect)
        with torch.no_grad():
            if blk.has_expand:
                blk.pw_expand.copy_from_torchvision_cna(subs[0])
            blk.dw_conv.copy_from_torchvision_cna(dw)
            if blk.has_se and se_mod is not None:
                blk.se_fc1.conv.weight.copy_(se_mod.fc1.weight)
                blk.se_fc1.conv.bias.copy_(se_mod.fc1.bias)
                blk.se_fc2.conv.weight.copy_(se_mod.fc2.weight)
                blk.se_fc2.conv.bias.copy_(se_mod.fc2.bias)
            blk.pw_project.copy_from_torchvision_cna(proj)
        return blk

    @classmethod
    def from_torchvision_pruned(cls, tv_blk, in_idx, mid_ch: int, out_ch: int, se_ch: int,
                                residual: bool = False, out_idx_override=None):
        """Creates a compact FoldedMV3Block initialized via Top-K BN-scale importance pruning."""
        subs = list(tv_blk.block)
        exp, dw, se_mod, proj = subs[0], subs[1], subs[2], subs[3]
        in_ch = len(in_idx) if in_idx is not None else exp[0].in_channels
        if in_idx is None:
            in_idx = torch.arange(in_ch, dtype=torch.long)
        k = dw[0].kernel_size[0]
        stride = dw[0].stride[0]
        act = ACT_HSWISH if isinstance(dw[-1], nn.Hardswish) else ACT_RELU

        # Rank mid channels by |bn.weight| / sqrt(bn.running_var + eps) of depthwise BN
        dw_imp = dw[1].weight.detach().abs() * torch.rsqrt(dw[1].running_var.detach() + dw[1].eps)
        mid_idx = torch.sort(torch.topk(dw_imp, mid_ch, largest=True).indices).values

        # Rank output channels by project BN importance (or reuse in_idx on residual blocks)
        if out_idx_override is not None:
            out_idx = out_idx_override
        else:
            pr_imp = proj[1].weight.detach().abs() * torch.rsqrt(proj[1].running_var.detach() + proj[1].eps)
            out_idx = torch.sort(torch.topk(pr_imp, out_ch, largest=True).indices).values

        # Rank SE squeeze channels by L1 norm on selected mid channels
        se_imp = se_mod.fc1.weight.detach()[:, mid_idx].abs().sum(dim=(1, 2, 3))
        se_idx = torch.sort(torch.topk(se_imp, se_ch, largest=True).indices).values if se_ch > 0 else None

        blk = cls(in_ch, mid_ch, out_ch, k, stride, act, se_ch=se_ch, residual=residual)
        with torch.no_grad():
            blk.pw_expand.conv.weight.copy_(exp[0].weight[mid_idx][:, in_idx])
            blk.pw_expand.bn.weight.copy_(exp[1].weight[mid_idx])
            blk.pw_expand.bn.bias.copy_(exp[1].bias[mid_idx])
            blk.pw_expand.bn.running_mean.copy_(exp[1].running_mean[mid_idx])
            blk.pw_expand.bn.running_var.copy_(exp[1].running_var[mid_idx])

            blk.dw_conv.conv.weight.copy_(dw[0].weight[mid_idx])
            blk.dw_conv.bn.weight.copy_(dw[1].weight[mid_idx])
            blk.dw_conv.bn.bias.copy_(dw[1].bias[mid_idx])
            blk.dw_conv.bn.running_mean.copy_(dw[1].running_mean[mid_idx])
            blk.dw_conv.bn.running_var.copy_(dw[1].running_var[mid_idx])

            if blk.has_se and se_idx is not None:
                blk.se_fc1.conv.weight.copy_(se_mod.fc1.weight[se_idx][:, mid_idx])
                blk.se_fc1.conv.bias.copy_(se_mod.fc1.bias[se_idx])
                blk.se_fc2.conv.weight.copy_(se_mod.fc2.weight[mid_idx][:, se_idx])
                blk.se_fc2.conv.bias.copy_(se_mod.fc2.bias[mid_idx])

            blk.pw_project.conv.weight.copy_(proj[0].weight[out_idx][:, mid_idx])
            blk.pw_project.bn.weight.copy_(proj[1].weight[out_idx])
            blk.pw_project.bn.bias.copy_(proj[1].bias[out_idx])
            blk.pw_project.bn.running_mean.copy_(proj[1].running_mean[out_idx])
            blk.pw_project.bn.running_var.copy_(proj[1].running_var[out_idx])
        return blk, out_idx


def _adapt_stem_hwd_4ch(tv_stem_cna) -> FoldedConvNormAct:
    """Analytically initializes 1x1 (16->16 ReLU) HWD stem from pretrained ImageNet 3x3 RGB stem."""
    stem = FoldedConvNormAct(16, 16, 1, stride=1, groups=1, pad=0, act=ACT_RELU, use_bn=True, quantize=True)
    with torch.no_grad():
        w_rgb = tv_stem_cna[0].weight  # [16, 3, 3, 3]
        nn.init.normal_(stem.conv.weight, std=0.02)
        w_gray = w_rgb[:, 0] / 0.229 + w_rgb[:, 1] / 0.224 + w_rgb[:, 2] / 0.225  # [16, 3, 3]
        # ch3 (rawLum) occupies HWD channels 12 (LL), 13 (LH), 14 (HL), 15 (HH)
        stem.conv.weight[:, 12, 0, 0].copy_(w_gray.sum(dim=(1, 2)))
        stem.conv.weight[:, 13, 0, 0].copy_(w_gray[:, 0, :].sum(dim=1) - w_gray[:, 2, :].sum(dim=1))
        stem.conv.weight[:, 14, 0, 0].copy_(w_gray[:, :, 0].sum(dim=1) - w_gray[:, :, 2].sum(dim=1))
        shift = (w_rgb[:, 0] * (0.485 / 0.229) + w_rgb[:, 1] * (0.456 / 0.224) + w_rgb[:, 2] * (0.406 / 0.225)).sum(dim=(1, 2))
        stem.bn.weight.copy_(tv_stem_cna[1].weight)
        stem.bn.bias.copy_(tv_stem_cna[1].bias)
        stem.bn.running_mean.copy_(tv_stem_cna[1].running_mean + shift)
        stem.bn.running_var.copy_(tv_stem_cna[1].running_var)
    return stem


def _adapt_stem_8ch(tv_stem_cna) -> FoldedConvNormAct:
    """Analytically transfers pretrained ImageNet RGB 3-ch stem onto ch4 (raw brightness) of 8-ch input."""
    stem = FoldedConvNormAct(IN_CH, 16, 3, stride=2, groups=1, pad=1, act=ACT_HSWISH, use_bn=True, quantize=True)
    with torch.no_grad():
        w_rgb = tv_stem_cna[0].weight
        nn.init.normal_(stem.conv.weight, std=0.01)
        w_gray = w_rgb[:, 0] / 0.229 + w_rgb[:, 1] / 0.224 + w_rgb[:, 2] / 0.225
        stem.conv.weight[:, 4].copy_(w_gray)
        shift = (w_rgb[:, 0] * (0.485 / 0.229) + w_rgb[:, 1] * (0.456 / 0.224) + w_rgb[:, 2] * (0.406 / 0.225)).sum(dim=(1, 2))
        stem.bn.weight.copy_(tv_stem_cna[1].weight)
        stem.bn.bias.copy_(tv_stem_cna[1].bias)
        stem.bn.running_mean.copy_(tv_stem_cna[1].running_mean + shift)
        stem.bn.running_var.copy_(tv_stem_cna[1].running_var)
    return stem


def _haar_wavelet_2x2_4ch(x: torch.Tensor) -> torch.Tensor:
    """Lossless 2x2 Haar Wavelet Downsampling across all 4 channels: [B, 4, 320, 224] -> [B, 16, 160, 112]."""
    out = []
    for c in range(STAGE_A_CH):
        ch = x[:, c:c + 1]
        a = ch[:, :, 0::2, 0::2]
        b = ch[:, :, 0::2, 1::2]
        cc = ch[:, :, 1::2, 0::2]
        d = ch[:, :, 1::2, 1::2]
        out.extend([
            0.25 * (a + b + cc + d),
            0.25 * (a + b - cc - d),
            0.25 * (a - b + cc - d),
            0.25 * (a - b - cc + d),
        ])
    return torch.cat(out, dim=1)


class StageANet(nn.Module):
    """QLN8 Portrait 224x320x4 HWD + Importance-Pruned 15-Block MV3-Large + 96-ch RepVGG-PAN + Direct 6-ch QFL Head."""
    def __init__(self, pretrained: bool = True):
        super().__init__()
        tv = torchvision.models.mobilenet_v3_large(weights="DEFAULT" if pretrained else None)
        self.stem = _adapt_stem_hwd_4ch(tv.features[0])
        blks = []
        # b0..b2: stride 2-4 (ReLU, no SE)
        for i in range(1, 4):
            blks.append(FoldedMV3Block.from_torchvision(tv.features[i], drop_se=True, act_override=ACT_RELU))
        # b3..b5: stride 8 (ReLU, drop early SE for ARM speed)
        for i in range(4, 7):
            blks.append(FoldedMV3Block.from_torchvision(tv.features[i], drop_se=True, act_override=ACT_RELU))
        # b6..b9: stride 16 (keep pretrained HSwish, no SE)
        for i in range(7, 11):
            blks.append(FoldedMV3Block.from_torchvision(tv.features[i]))
        # b10..b14: Top-320 BN-scale importance-pruned C4 (96ch) & C5 (128ch) with se=32
        b10, idx10 = FoldedMV3Block.from_torchvision_pruned(tv.features[11], None, 320, 96, 32, residual=False)
        b11, idx11 = FoldedMV3Block.from_torchvision_pruned(tv.features[12], idx10, 320, 96, 32, residual=True, out_idx_override=idx10)
        b12, idx12 = FoldedMV3Block.from_torchvision_pruned(tv.features[13], idx11, 320, 128, 32, residual=False)
        b13, idx13 = FoldedMV3Block.from_torchvision_pruned(tv.features[14], idx12, 320, 128, 32, residual=True, out_idx_override=idx12)
        b14, _ = FoldedMV3Block.from_torchvision_pruned(tv.features[15], idx13, 320, 128, 32, residual=True, out_idx_override=idx13)
        blks.extend([b10, b11, b12, b13, b14])
        self.blocks = nn.ModuleList(blks)

        # Streamlined 96-ch RepVGG-folded Lite-PAN (C5->C4->C3, ReLU, no SE)
        self.lat5 = FoldedConvNormAct(128, 96, 1, 1, 1, 0, ACT_RELU, use_bn=True, quantize=True)
        self.lat4 = FoldedConvNormAct(96, 96, 1, 1, 1, 0, ACT_RELU, use_bn=True, quantize=True)
        self.pan4 = FoldedMV3Block(96, 128, 96, 3, 1, ACT_RELU, se_ch=0, residual=True, repvgg_dw=True)
        self.lat3 = FoldedConvNormAct(40, 96, 1, 1, 1, 0, ACT_RELU, use_bn=True, quantize=True)
        self.pan3 = FoldedMV3Block(96, 128, 96, 5, 1, ACT_RELU, se_ch=0, residual=True, repvgg_dw=True)
        self.head = FoldedConvNormAct(96, 6, 1, 1, 1, 0, ACT_NONE, use_bn=False, quantize=False)
        nn.init.normal_(self.head.conv.weight, std=0.02)
        nn.init.zeros_(self.head.conv.bias)
        nn.init.constant_(self.head.conv.bias[0], -2.2)
        nn.init.constant_(self.head.conv.bias[1], -2.2)

    def forward(self, x):
        hwd = _haar_wavelet_2x2_4ch(x)   # [B, 16, 160, 112]
        x = self.stem(hwd)               # [B, 16, 160, 112]
        c3 = c4 = c5 = None
        for i, b in enumerate(self.blocks):
            x = b(x)
            if i == 5:
                c3 = x   # [B, 40, 40, 28]
            elif i == 11:
                c4 = x   # [B, 96, 20, 14]
            elif i == 14:
                c5 = x   # [B, 128, 10, 7]
        l5 = self.lat5(c5)
        l4 = self.lat4(c4)
        p4 = self.pan4(F.interpolate(l5, scale_factor=2, mode="nearest") + l4)
        l3 = self.lat3(c3)
        p3 = self.pan3(F.interpolate(p4, scale_factor=2, mode="nearest") + l3)
        return self.head(p3)             # [B, 6, 40, 28]


class StageBNet(nn.Module):
    """Pretrained MobileNetV3-Small +12% Crop-Zoom Decoupled AABB + 4-Corner Quad + 3x3 Quadratic Mesh (160x160x8 -> 219)."""
    def __init__(self, pretrained: bool = True):
        super().__init__()
        tv = torchvision.models.mobilenet_v3_small(weights="DEFAULT" if pretrained else None)
        self.stem = _adapt_stem_8ch(tv.features[0])
        self.blocks = nn.ModuleList([FoldedMV3Block.from_torchvision(tv.features[i]) for i in range(1, 12)])
        self.last_conv = FoldedConvNormAct(96, 576, 1, 1, 1, 0, ACT_HSWISH, use_bn=True, quantize=True)
        self.last_conv.copy_from_torchvision_cna(tv.features[12])
        self.proj = FoldedConvNormAct(576, 64, 1, 1, 1, 0, ACT_HSWISH, use_bn=True, quantize=True)
        self.fc1 = FoldedConvNormAct(1600, 384, 1, 1, 1, 0, ACT_HSWISH, use_bn=False, quantize=True)
        self.head = FoldedConvNormAct(384, STAGE_B_OUT, 1, 1, 1, 0, ACT_NONE, use_bn=False, quantize=False)
        nn.init.normal_(self.head.conv.weight, std=0.02)
        nn.init.zeros_(self.head.conv.bias)

    def forward(self, x):
        x = self.stem(x)
        for b in self.blocks:
            x = b(x)
        x = self.last_conv(x)
        x = self.proj(x)                                          # [B, 64, 5, 5] NCHW
        x = x.permute(0, 2, 3, 1).contiguous().reshape(x.shape[0], 1600, 1, 1)  # exact NHWC flatten!
        x = self.fc1(x)
        return self.head(x).squeeze(-1).squeeze(-1)               # [B, 363]


def set_qat_frozen(model: nn.Module, frozen: bool):
    for m in model.modules():
        if isinstance(m, FoldedConvNormAct):
            m.qat_frozen = frozen
            for bn_mod in (m.bn, m.rep_bn1, m.rep_bn_id):
                if bn_mod is not None:
                    if frozen:
                        bn_mod.eval()
                    else:
                        bn_mod.train()


# ---- QLN6 Flat-NHWC Binary Serializer (1-to-1 with QlLabelNet.load) ----

def _write_conv_op(f, cna: FoldedConvNormAct):
    w_t, b_t = cna.get_folded_wb()
    w = w_t.detach().cpu().numpy().astype(np.float32)  # [out, in/g, k, k]
    b = b_t.detach().cpu().numpy().astype(np.float32)  # [out]
    is_fp32 = 0 if cna.quantize else 1
    f.write(struct.pack(">HHBBHBBB", cna.in_ch, cna.out_ch, cna.k, cna.stride,
                        cna.groups, cna.pad, cna.act, is_fp32))

    # Depthwise k x k: transpose to [k * k, ch] tap-major NHWC layout while preserving per-channel QAT scales
    if cna.groups == cna.in_ch == cna.out_ch and cna.in_ch > 1:
        ch = cna.out_ch
        k2 = cna.k * cna.k
        w_ch = w.reshape(ch, k2)
        if is_fp32:
            f.write(b.astype(">f4").tobytes())
            f.write(w_ch.T.astype(">f4").tobytes())
        else:
            max_abs = np.maximum(np.max(np.abs(w_ch), axis=1), 1e-8).astype(np.float32)
            scales = (max_abs / np.float32(127.0)).astype(np.float32)
            q_ch = np.clip(np.round(w_ch / scales[:, None]), -127, 127).astype(np.int8)
            q_tap = np.ascontiguousarray(q_ch.T)  # [k * k, ch]
            f.write(scales.astype(">f4").tobytes())
            f.write(b.astype(">f4").tobytes())
            f.write(q_tap.tobytes())
        return

    # Standard k x k (groups == 1, k > 1): transpose [outCh, inCh, k, k] -> [outCh, k, k, inCh]
    if cna.k > 1 and cna.groups == 1:
        w = np.ascontiguousarray(w.transpose(0, 2, 3, 1))

    # Pointwise 1x1 ([outCh, inCh]) or standard k x k ([outCh, k * k * inCh])
    if is_fp32:
        for oc in range(cna.out_ch):
            f.write(struct.pack(">f", float(b[oc])))
            f.write(w[oc].reshape(-1).astype(">f4").tobytes())
    else:
        for oc in range(cna.out_ch):
            w_oc = w[oc].reshape(-1)
            max_abs = np.float32(max(float(np.max(np.abs(w_oc))), 1e-8))
            scale = np.float32(max_abs / np.float32(127.0))
            q = np.clip(np.round(w_oc / scale), -127, 127).astype(np.int8)
            f.write(struct.pack(">ff", float(scale), float(b[oc])))
            f.write(q.tobytes())


def _write_mv3_block(f, blk: FoldedMV3Block):
    flags = (1 if blk.has_expand else 0) | (2 if blk.has_se else 0) | (4 if blk.residual else 0)
    f.write(struct.pack(">B", flags))
    if blk.has_expand:
        _write_conv_op(f, blk.pw_expand)
    _write_conv_op(f, blk.dw_conv)
    if blk.has_se:
        _write_conv_op(f, blk.se_fc1)
        _write_conv_op(f, blk.se_fc2)
    _write_conv_op(f, blk.pw_project)


def export_qln8(stage_a: StageANet, stage_b: StageBNet, out_path: str) -> int:
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(struct.pack(">I", MAGIC_V8))
        _write_conv_op(f, stage_a.stem)
        for blk in stage_a.blocks:
            _write_mv3_block(f, blk)
        _write_conv_op(f, stage_a.lat5)
        _write_conv_op(f, stage_a.lat4)
        _write_mv3_block(f, stage_a.pan4)
        _write_conv_op(f, stage_a.lat3)
        _write_mv3_block(f, stage_a.pan3)
        _write_conv_op(f, stage_a.head)

        _write_conv_op(f, stage_b.stem)
        for blk in stage_b.blocks:
            _write_mv3_block(f, blk)
        _write_conv_op(f, stage_b.last_conv)
        _write_conv_op(f, stage_b.proj)
        _write_conv_op(f, stage_b.fc1)
        _write_conv_op(f, stage_b.head)
    return os.path.getsize(out_path)


# ---- Uniform 16-bin DFL (Stage B) + Direct QFL/IoU (Stage A) Losses ----

def _dfl_uniform_loss_and_decode(logits_16: torch.Tensor, target_01: torch.Tensor):
    bins = torch.linspace(0.0, 1.0, DFL_BINS, device=logits_16.device, dtype=logits_16.dtype)
    probs = F.softmax(logits_16, dim=-1)
    decoded = (probs * bins).sum(dim=-1)
    t = target_01.clamp(0.0, 1.0 - 1e-4) * (DFL_BINS - 1)
    tl = t.long()
    tr = (tl + 1).clamp(max=DFL_BINS - 1)
    wr = t - tl.float()
    wl = 1.0 - wr
    log_p = F.log_softmax(logits_16, dim=-1)
    ce_l = -log_p.gather(-1, tl.unsqueeze(-1)).squeeze(-1)
    ce_r = -log_p.gather(-1, tr.unsqueeze(-1)).squeeze(-1)
    return wl * ce_l + wr * ce_r, decoded


def compute_stage_a_loss(logits, cls_bin, pos_m, box_t):
    pos_sum = pos_m.sum(dim=(1, 2)).clamp(min=1.0)
    w_norm = pos_m / pos_sum[:, None, None]

    # 1. Direct Sigmoid LTRB + Differentiable -log(IoU) + Smooth-L1
    p_box = torch.sigmoid(logits[:, 2:6])
    pl, pt, pr, pb = p_box[:, 0], p_box[:, 1], p_box[:, 2], p_box[:, 3]
    tl, tt, tr, tb = box_t[:, 0], box_t[:, 1], box_t[:, 2], box_t[:, 3]
    inter = (torch.minimum(pl, tl) + torch.minimum(pr, tr)) * (torch.minimum(pt, tt) + torch.minimum(pb, tb))
    union = ((pl + pr) * (pt + pb) + (tl + tr) * (tt + tb) - inter).clamp(min=1e-5)
    iou = (inter / union).clamp(min=1e-4, max=1.0)
    loss_iou = (-torch.log(iou) * w_norm).sum(dim=(1, 2)).mean() * 4.0
    loss_l1 = (F.smooth_l1_loss(p_box, box_t, beta=0.03, reduction="none").sum(dim=1) * w_norm).sum(dim=(1, 2)).mean() * 6.0

    # 2. Normalized Quality Focal Loss (QFL): sum over (C, H, W) / num_pos.clamp(min=4.0), 1.35x hard-bg weight
    q_target = cls_bin * iou.detach().unsqueeze(1)
    p_cls = torch.sigmoid(logits[:, 0:2])
    qfl_w = (q_target - p_cls).abs().pow(2.0)
    hard_bg = torch.where((q_target == 0) & (p_cls > 0.35), 1.35, 1.0)
    bce = F.binary_cross_entropy_with_logits(logits[:, 0:2], q_target, reduction="none")
    num_pos = (q_target > 0).float().sum(dim=(1, 2, 3)).clamp(min=4.0)
    loss_qfl = ((bce * qfl_w * hard_bg).sum(dim=(1, 2, 3)) / num_pos).mean() * 1.5

    return loss_qfl + loss_iou + loss_l1


def compute_stage_b_loss(logits, tgt):
    # tgt: [B, 181] = [valid, aabb(4), quad(8), orient_cls, ang_norm, log_asp, illum, sharp, has_exact, mesh_res(162)]
    valid = tgt[:, 0]
    loss_val = F.binary_cross_entropy_with_logits(logits[:, 0], valid) * 2.5

    pos = valid > 0.5
    if not torch.any(pos):
        return loss_val

    lp = logits[pos]
    tp = tgt[pos]

    # 1. Dedicated 4-sided tight AABB (100% of positive crops, including real bad_pool waybills!)
    aabb_dfl_logits = lp[:, 1:65].reshape(-1, 4, DFL_BINS)
    gt_aabb = tp[:, 1:5]
    gt_aabb_u = ((gt_aabb + 0.06) / 1.12).clamp(0.0, 1.0 - 1e-4)
    aabb_ce, pred_aabb_u = _dfl_uniform_loss_and_decode(aabb_dfl_logits, gt_aabb_u)
    pred_aabb = -0.06 + 1.12 * pred_aabb_u
    loss_aabb_dfl = aabb_ce.sum(dim=1).mean() * 1.0
    loss_aabb_l1 = F.smooth_l1_loss(pred_aabb, gt_aabb, beta=0.02) * 10.0

    px0, py0, px1, py1 = pred_aabb[:, 0], pred_aabb[:, 1], pred_aabb[:, 2], pred_aabb[:, 3]
    tx0, ty0, tx1, ty1 = gt_aabb[:, 0], gt_aabb[:, 1], gt_aabb[:, 2], gt_aabb[:, 3]
    inter = (torch.minimum(px1, tx1) - torch.maximum(px0, tx0)).clamp(min=0.0) * \
            (torch.minimum(py1, ty1) - torch.maximum(py0, ty0)).clamp(min=0.0)
    pa = (px1 - px0).clamp(min=1e-4) * (py1 - py0).clamp(min=1e-4)
    ta = (tx1 - tx0).clamp(min=1e-4) * (ty1 - ty0).clamp(min=1e-4)
    iou = (inter / (pa + ta - inter).clamp(min=1e-5)).clamp(min=1e-4)
    loss_aabb_iou = (-torch.log(iou)).mean() * 3.0

    # 2. Masked 4-corner quad, fine skew residual & 9x9 UVDoc residual mesh (ONLY when has_exact_geom > 0.5)
    exact_mask = tp[:, 18] > 0.5
    loss_quad = logits.new_tensor(0.0)
    loss_ang = logits.new_tensor(0.0)
    loss_mesh = logits.new_tensor(0.0)
    if torch.any(exact_mask):
        le = lp[exact_mask]
        te = tp[exact_mask]

        quad_dfl_logits = le[:, 65:193].reshape(-1, 8, DFL_BINS)
        gt_quad = te[:, 5:13]
        gt_quad_u = ((gt_quad + 0.06) / 1.12).clamp(0.0, 1.0 - 1e-4)
        q_ce, pred_q_u = _dfl_uniform_loss_and_decode(quad_dfl_logits, gt_quad_u)
        pred_quad = -0.06 + 1.12 * pred_q_u
        loss_quad = q_ce.sum(dim=1).mean() * 0.7 + F.smooth_l1_loss(pred_quad, gt_quad, beta=0.02) * 8.0

        loss_ang = F.smooth_l1_loss(torch.tanh(le[:, 197]), te[:, 14], beta=0.05) * 2.5

        pred_res = 0.12 * torch.tanh(le[:, 201:219]).reshape(-1, MESH_CTRL, MESH_CTRL, 2)
        gt_res = te[:, 19:37].reshape(-1, MESH_CTRL, MESH_CTRL, 2)
        loss_mesh_l1 = F.l1_loss(pred_res, gt_res) * 14.0
        # Collinearity / straightness penalty on 3x3 control grid (4x weight on planar targets!)
        col_x = (pred_res[:, :, 0, :] + pred_res[:, :, 2, :] - 2.0 * pred_res[:, :, 1, :]).abs().mean(dim=(1, 2))
        col_y = (pred_res[:, 0, :, :] + pred_res[:, 2, :, :] - 2.0 * pred_res[:, 1, :, :]).abs().mean(dim=(1, 2))
        is_planar = (gt_res.abs().amax(dim=(1, 2, 3)) < 1e-4)
        col_w = torch.where(is_planar, 4.0, 1.0)
        loss_mesh_col = ((col_x + col_y) * col_w).mean() * 6.0
        loss_mesh = loss_mesh_l1 + loss_mesh_col

    # 3. 4-Class Orientation Cross-Entropy (0/90/180/270 deg CW) + Boosted Aspect + Restoration
    orient_t = tp[:, 13].long().clamp(0, 3)
    loss_ori = F.cross_entropy(lp[:, 193:197], orient_t) * 1.8
    loss_asp = F.smooth_l1_loss(torch.tanh(lp[:, 198]), tp[:, 15], beta=0.06) * 5.0
    loss_ill = F.binary_cross_entropy_with_logits(lp[:, 199], tp[:, 16]) * 0.9
    loss_shp = F.binary_cross_entropy_with_logits(lp[:, 200], tp[:, 17]) * 0.9
    return (loss_val + loss_aabb_dfl + loss_aabb_l1 + loss_aabb_iou
            + loss_quad + loss_ang + loss_mesh + loss_ori + loss_asp + loss_ill + loss_shp)


# ---- End-to-End Two-Stage Held-Out Validation (exact match to Java QlLabelNet.predict) ----

def _box_iou_np(a, b):
    ix0, iy0 = max(a[0], b[0]), max(a[1], b[1])
    ix1, iy1 = min(a[2], b[2]), min(a[3], b[3])
    if ix1 <= ix0 or iy1 <= iy0:
        return 0.0
    inter = (ix1 - ix0) * (iy1 - iy0)
    ua = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / max(1e-6, ua)


def _decode_dfl_np(arr_16: np.ndarray) -> np.ndarray:
    m = arr_16.max(axis=0, keepdims=True)
    e = np.exp(arr_16 - m)
    p = e / np.maximum(1e-7, e.sum(axis=0, keepdims=True))
    bins = np.linspace(0.0, 1.0, DFL_BINS, dtype=np.float32).reshape(
        (DFL_BINS,) + (1,) * (arr_16.ndim - 1)
    )
    return (p * bins).sum(axis=0)


@torch.no_grad()
def predict_two_stage(stage_a: StageANet, stage_b: StageBNet, page: np.ndarray, device, conf_thr: float = 0.45):
    ph, pw = page.shape
    transpose = (pw > ph)
    feat_a = extract_features_stage_a(page.T.copy() if transpose else page)
    la = stage_a(torch.from_numpy(feat_a)[None].to(device))[0].cpu().numpy()  # [6, 40, 28]
    sig = 1.0 / (1.0 + np.exp(-np.clip(la, -16.0, 16.0)))
    score_map = np.maximum(sig[0], sig[1])
    pre_thr = conf_thr * 0.65
    ys, xs = np.where(score_map >= pre_thr)
    if len(ys) == 0:
        return []
    dl, dt, dr, db = sig[2], sig[3], sig[4], sig[5]
    raw = []
    for gy, gx in zip(ys, xs):
        cx, cy = (gx + 0.5) / GRID_W, (gy + 0.5) / GRID_H
        nx0 = max(0.0, cx - float(dl[gy, gx]))
        ny0 = max(0.0, cy - float(dt[gy, gx]))
        nx1 = min(1.0, cx + float(dr[gy, gx]))
        ny1 = min(1.0, cy + float(db[gy, gx]))
        if transpose:
            x0, y0, x1, y1 = ny0, nx0, ny1, nx1
        else:
            x0, y0, x1, y1 = nx0, ny0, nx1, ny1
        if (x1 - x0) < (1.0 / 12.0) or (y1 - y0) < (1.0 / 14.0):
            continue
        kind = 0 if sig[0, gy, gx] >= sig[1, gy, gx] else 1
        raw.append((float(score_map[gy, gx]), x0, y0, x1, y1, kind))
    raw.sort(key=lambda t: t[0], reverse=True)
    used = [False] * len(raw)
    props = []
    for i, seed in enumerate(raw):
        if used[i] or len(props) >= 4:
            continue
        used[i] = True
        ws = seed[0] * seed[0]
        sx0, sy0, sx1, sy1 = seed[1] * ws, seed[2] * ws, seed[3] * ws, seed[4] * ws
        sup = 1
        for j in range(i + 1, len(raw)):
            if not used[j] and _box_iou_np(seed[1:5], raw[j][1:5]) >= 0.38:
                used[j] = True
                sup += 1
                wj = raw[j][0] * raw[j][0]
                ws += wj
                sx0 += raw[j][1] * wj
                sy0 += raw[j][2] * wj
                sx1 += raw[j][3] * wj
                sy1 += raw[j][4] * wj
        if sup >= 2 or seed[0] >= 0.65:
            props.append((sx0 / ws, sy0 / ws, sx1 / ws, sy1 / ws, seed[5], seed[0]))

    kept = []
    for (ax0, ay0, ax1, ay1, kind, ascore) in props:
        px0, py0, px1, py1 = int(round(ax0 * pw)), int(round(ay0 * ph)), int(round(ax1 * pw)), int(round(ay1 * ph))
        pad_x = max(8, int(round((px1 - px0 + 1) * 0.12)))
        pad_y = max(8, int(round((py1 - py0 + 1) * 0.12)))
        zx0, zy0 = max(0, px0 - pad_x), max(0, py0 - pad_y)
        zx1, zy1 = min(pw - 1, px1 + pad_x), min(ph - 1, py1 + pad_y)
        zw, zh = max(1, zx1 - zx0 + 1), max(1, zy1 - zy0 + 1)
        crop = page[zy0:zy1 + 1, zx0:zx1 + 1]
        feat_b = extract_features_exact(crop, STAGE_B_IN)
        lb = stage_b(torch.from_numpy(feat_b)[None].to(device))[0].cpu().numpy()
        roi_val = float(1.0 / (1.0 + math.exp(-max(-16.0, min(16.0, lb[0])))))
        fconf = 0.42 * ascore + 0.58 * roi_val
        if roi_val < 0.32 or fconf < conf_thr:
            continue
        # Dedicated tight AABB [1..64]
        bx0 = max(0.0, min(1.0, (zx0 + (-0.06 + 1.12 * float(_decode_dfl_np(lb[1:17]))) * zw) / pw))
        by0 = max(0.0, min(1.0, (zy0 + (-0.06 + 1.12 * float(_decode_dfl_np(lb[17:33]))) * zh) / ph))
        bx1 = max(0.0, min(1.0, (zx0 + (-0.06 + 1.12 * float(_decode_dfl_np(lb[33:49]))) * zw) / pw))
        by1 = max(0.0, min(1.0, (zy0 + (-0.06 + 1.12 * float(_decode_dfl_np(lb[49:65]))) * zh) / ph))
        fx0 = max(0.0, min(0.99, 0.20 * ax0 + 0.80 * bx0))
        fy0 = max(0.0, min(0.99, 0.20 * ay0 + 0.80 * by0))
        fx1 = max(fx0 + 0.01, min(1.0, 0.20 * ax1 + 0.80 * bx1))
        fy1 = max(fy0 + 0.01, min(1.0, 0.20 * ay1 + 0.80 * by1))
        o_logits = lb[193:197] - lb[193:197].max()
        o_exp = np.exp(o_logits)
        o_probs = o_exp / np.maximum(1e-7, o_exp.sum())
        orient_q = int(np.argmax(o_probs))
        r90 = float(o_probs[1] + o_probs[3])
        r180 = float(o_probs[2] + o_probs[3])
        ang = float(25.0 * math.tanh(lb[197]))
        asp = float(math.exp(math.tanh(lb[198]) * 0.85))
        kept.append((fx0, fy0, fx1, fy1, kind, fconf, r90, r180, ang, asp, orient_q))
    return kept


@torch.no_grad()
def evaluate_two_stage(stage_a: StageANet, stage_b: StageBNet, pools, device, n_pages: int = 600, label: str = "QLN8"):
    stage_a.eval()
    stage_b.eval()
    rng = random.Random(777777)
    tp = fp = fn = neg_tot = neg_fp = rot_ok = rot4_ok = rot_tot = 0
    iou_sum = asp_err_sum = 0.0
    for _ in range(n_pages):
        page, gt_boxes = generate_page_raw(rng, pools, is_val=True)
        dets = predict_two_stage(stage_a, stage_b, page, device, conf_thr=0.45)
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
                if not matched[gi]:
                    v = _box_iou_np(d[:4], gb[:4])
                    if v > biou:
                        biou, bi = v, gi
            if bi >= 0 and biou >= 0.50:
                matched[bi] = True
                tp += 1
                iou_sum += biou
                rot_tot += 1
                gt_ori = int(gt_boxes[bi][5])
                gt_r90 = gt_ori in (1, 3)
                if (d[6] >= 0.5) == gt_r90:
                    rot_ok += 1
                if d[10] == gt_ori:
                    rot4_ok += 1
                gt_asp = math.exp(gt_boxes[bi][6] * 0.85)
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default="tmp/ql_web_dataset")
    ap.add_argument("--out", default="res/raw/ql_label_net.bin")
    ap.add_argument("--device", default="auto", choices=["auto", "cpu", "cuda"])
    ap.add_argument("--stage-a-steps", type=int, default=2200)
    ap.add_argument("--stage-b-steps", type=int, default=2000)
    ap.add_argument("--batch-a", type=int, default=32)
    ap.add_argument("--batch-b", type=int, default=64)
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--eval-pages", type=int, default=0, help="Optional Python held-out eval pages after save (0 skips).")
    ap.add_argument("--smoke-test", action="store_true")
    ap.add_argument("--parity-dir", default="", help="Optional directory to dump binary golden tensors for Java parity.")
    args = ap.parse_args()

    if args.device == "cpu":
        device = torch.device("cpu")
    elif args.device == "cuda":
        device = torch.device("cuda")
    else:
        device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"Device: {device} ({torch.cuda.get_device_name(0) if device.type == 'cuda' else 'CPU'})", flush=True)

    stage_a = StageANet(pretrained=True).to(device)
    stage_b = StageBNet(pretrained=True).to(device)
    n_a = sum(p.numel() for p in stage_a.parameters())
    n_b = sum(p.numel() for p in stage_b.parameters())
    print(f"QLN8 Architecture: Stage A (224x320x4 HWD + Pruned 15-Blk MV3-Large + 96ch RepVGG-PAN + 6ch QFL)={n_a:,} params, "
          f"Stage B (MV3-Small +12% Decoupled AABB/Quad/3x3 Mesh)={n_b:,} params, Total={n_a + n_b:,} params", flush=True)

    if args.smoke_test:
        set_qat_frozen(stage_a, True)
        set_qat_frozen(stage_b, True)
        stage_a.eval()
        stage_b.eval()
        nbytes = export_qln8(stage_a, stage_b, args.out)
        print(f"Smoke-test exported QLN8: {args.out} ({nbytes} bytes / {nbytes / (1024*1024):.2f} MB)", flush=True)
        with torch.no_grad():
            xa = torch.linspace(0.0, 1.0, STAGE_A_CH * STAGE_A_H * STAGE_A_W, dtype=torch.float32).reshape(1, STAGE_A_CH, STAGE_A_H, STAGE_A_W).to(device)
            xb = torch.linspace(0.0, 1.0, IN_CH * STAGE_B_IN * STAGE_B_IN, dtype=torch.float32).reshape(1, IN_CH, STAGE_B_IN, STAGE_B_IN).to(device)
            ya_nchw = stage_a(xa)[0].cpu().numpy()  # [6, 40, 28]
            ya_nhwc = np.ascontiguousarray(ya_nchw.transpose(1, 2, 0)).reshape(-1)  # [40*28*6]
            yb = stage_b(xb)[0].cpu().numpy().reshape(-1)  # [219]
            print("PARITY_A_NHWC:", " ".join(f"{v:.6f}" for v in ya_nhwc[:8]))
            print("PARITY_B:", " ".join(f"{v:.6f}" for v in yb[:8]))
            if args.parity_dir:
                os.makedirs(args.parity_dir, exist_ok=True)
                np.ascontiguousarray(xa[0].cpu().numpy().transpose(1, 2, 0)).astype(">f4").tofile(os.path.join(args.parity_dir, "xa_nhwc.bin"))
                np.ascontiguousarray(xb[0].cpu().numpy().transpose(1, 2, 0)).astype(">f4").tofile(os.path.join(args.parity_dir, "xb_nhwc.bin"))
                ya_nhwc.astype(">f4").tofile(os.path.join(args.parity_dir, "ya_nhwc.bin"))
                yb.astype(">f4").tofile(os.path.join(args.parity_dir, "yb.bin"))
        return

    pools = load_corpus(args.corpus)

    # ---- Stage A: Portrait 224x320x4 HWD + Pruned 15-Block MV3-Large + 96-ch RepVGG-PAN + Direct 6-ch QFL ----
    mp_ctx = "fork" if (args.workers > 0 and os.name == "posix") else None
    ds_a = StageADataset(pools, seed=2026)
    loader_a = DataLoader(ds_a, batch_size=args.batch_a, num_workers=args.workers, pin_memory=(device.type == "cuda"), persistent_workers=(args.workers > 0), multiprocessing_context=mp_ctx)
    it_a = iter(loader_a)
    bb_a_params = list(stage_a.blocks.parameters())
    bb_a_ids = {id(p) for p in bb_a_params}
    head_a_params = [p for p in stage_a.parameters() if id(p) not in bb_a_ids]
    opt_a = torch.optim.AdamW([
        {"params": bb_a_params, "lr": 7.0e-4},
        {"params": head_a_params, "lr": 2.2e-3},
    ], weight_decay=1e-4)
    sched_a = torch.optim.lr_scheduler.CosineAnnealingLR(opt_a, T_max=args.stage_a_steps, eta_min=3e-5)
    qat_step_a = int(args.stage_a_steps * 0.70)
    print(f"\n[Stage A/2] Training QLN8 224x320x4 ART-SDOT MV3-Large+96ch RepVGG-PAN ({args.stage_a_steps} steps x {args.batch_a}, QAT freeze @{qat_step_a})...", flush=True)
    t0 = time.time()
    stage_a.train()
    for step in range(1, args.stage_a_steps + 1):
        if step == qat_step_a:
            set_qat_frozen(stage_a, True)
            print(f"  [Stage A] step {step}: Switched to RepVGG+BN-folded Dynamic INT8 STE QAT!", flush=True)
        feat, cls_bin, pos_m, box_t = [x.to(device, non_blocking=True) for x in next(it_a)]
        opt_a.zero_grad(set_to_none=True)
        logits = stage_a(feat)
        loss = compute_stage_a_loss(logits, cls_bin, pos_m, box_t)
        loss.backward()
        nn.utils.clip_grad_norm_(stage_a.parameters(), 2.0)
        opt_a.step()
        sched_a.step()
        if step == 1 or step % 400 == 0 or step == args.stage_a_steps:
            print(f"  [Stage A] step {step:4d}/{args.stage_a_steps}  loss={loss.item():.4f}  "
                  f"lr={sched_a.get_last_lr()[1]:.5f}  elapsed={time.time() - t0:.1f}s", flush=True)
    del loader_a, it_a

    # ---- Stage B: MobileNetV3-Small +12% Crop-Zoom Decoupled AABB + 4-Corner Quad + 3x3 Quadratic Mesh ----
    ds_b = StageBCropDataset(pools, seed=9091)
    loader_b = DataLoader(ds_b, batch_size=args.batch_b, num_workers=args.workers, pin_memory=(device.type == "cuda"), persistent_workers=(args.workers > 0), multiprocessing_context=mp_ctx)
    it_b = iter(loader_b)
    bb_b_params = list(stage_b.blocks.parameters()) + list(stage_b.last_conv.parameters())
    bb_b_ids = {id(p) for p in bb_b_params}
    head_b_params = [p for p in stage_b.parameters() if id(p) not in bb_b_ids]
    opt_b = torch.optim.AdamW([
        {"params": bb_b_params, "lr": 7.0e-4},
        {"params": head_b_params, "lr": 2.2e-3},
    ], weight_decay=1e-4)
    sched_b = torch.optim.lr_scheduler.CosineAnnealingLR(opt_b, T_max=args.stage_b_steps, eta_min=3e-5)
    qat_step_b = int(args.stage_b_steps * 0.70)
    print(f"\n[Stage B/2] Training QLN8 MV3-Small +12% Decoupled AABB/Quad/3x3 Mesh ({args.stage_b_steps} steps x {args.batch_b}, QAT freeze @{qat_step_b})...", flush=True)
    t1 = time.time()
    stage_b.train()
    for step in range(1, args.stage_b_steps + 1):
        if step == qat_step_b:
            set_qat_frozen(stage_b, True)
            print(f"  [Stage B] step {step}: Switched to BN-folded Dynamic INT8 STE QAT!", flush=True)
        feat, tgt = [x.to(device, non_blocking=True) for x in next(it_b)]
        opt_b.zero_grad(set_to_none=True)
        logits = stage_b(feat)
        loss = compute_stage_b_loss(logits, tgt)
        loss.backward()
        nn.utils.clip_grad_norm_(stage_b.parameters(), 2.0)
        opt_b.step()
        sched_b.step()
        if step == 1 or step % 400 == 0 or step == args.stage_b_steps:
            print(f"  [Stage B] step {step:4d}/{args.stage_b_steps}  loss={loss.item():.4f}  "
                  f"lr={sched_b.get_last_lr()[1]:.5f}  elapsed={time.time() - t1:.1f}s", flush=True)
    del loader_b, it_b

    set_qat_frozen(stage_a, True)
    set_qat_frozen(stage_b, True)
    nbytes = export_qln8(stage_a, stage_b, args.out)
    print(f"\nSaved QLN8 Flat-NHWC ART-SDOT INT8 model: {args.out} ({nbytes} bytes / {nbytes / (1024*1024):.2f} MB)", flush=True)
    if args.eval_pages > 0:
        evaluate_two_stage(stage_a, stage_b, pools, device, n_pages=args.eval_pages, label="QLN8 Two-Stage QAT")

    for name, path, y_off in [
        ("Live Amazon P1", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/current_phone_screen.png", 652),
        ("Live Amazon P2", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/amazon_page2_preview.png", 678),
    ]:
        if os.path.exists(path):
            im = np.array(Image.open(path).convert("L"))[y_off:y_off + 1758, 96:96 + 1088]
            dets = predict_two_stage(stage_a, stage_b, im, device, conf_thr=0.40)
            h, w = im.shape
            fmt = [(int(d[0] * w), int(d[1] * h), int(d[2] * w), int(d[3] * h),
                    f"kind={d[4]}", f"conf={d[5]:.2f}", f"ori={d[10]}", f"r90={d[6]:.2f}",
                    f"ang={d[8]:+.1f}", f"asp={d[9]:.2f}") for d in dets]
            print(f"  {name}: {fmt}", flush=True)


if __name__ == "__main__":
    main()
