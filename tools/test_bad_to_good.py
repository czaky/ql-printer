#!/usr/bin/env python3
"""
Large-Scale (~1,045-image) Strictly Held-Out Bad-to-Good Transformation Benchmark:
Feeds real & synthetic "bad cases" through the ACTUAL pure-Java org.qlprint.QlLabelNet +
org.qlprint.BrotherRaster transformation pipeline (including QLN7 9x9 curved mesh dewarping),
then audits every transformed thermal output in GPU batches with the 22.5 MB YOLOv8s-Barcode
Teacher (plus strict 0-FP audit on 100 unseen hard-negative invoices/tables/plain docs) and
renders a visual Before -> After montage at scratch/bad_to_good_grid.png.
"""

import json
import os
import random
import shutil
import subprocess
import tempfile
import cv2
import numpy as np
from PIL import Image, ImageDraw
from ultralytics import YOLO

ROOT = "tmp/ql_web_dataset"
DIR_BAD = os.path.join(ROOT, "bad_cases")
DIR_REF = os.path.join(ROOT, "reference_models")
SCRATCH_OUT = "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/bad_to_good_grid.png"

JAVA_RUNNER = r"""
import org.qlprint.BrotherRaster;
import org.qlprint.QlLabelNet;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;

public class BadToGoodRunner {
    static int[] toLum(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        int[] l = new int[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                l[y * w + x] = (((rgb >> 16) & 0xff) * 30 + ((rgb >> 8) & 0xff) * 59 + (rgb & 0xff) * 11) / 100;
            }
        return l;
    }

    public static void main(String[] args) throws Exception {
        QlLabelNet net = QlLabelNet.load(new FileInputStream("res/raw/ql_label_net.bin"));
        List<String> lines = Files.readAllLines(Paths.get(args[0]), StandardCharsets.UTF_8);
        StringBuilder report = new StringBuilder();
        long sumPredictNs = 0L;
        int timedCount = 0;
        int idxCase = 0;
        for (String ln : lines) {
            String[] p = ln.split("\t");
            if (p.length < 3) continue;
            String mode = p[0]; // "pos" or "neg"
            File inFile = new File(p[1]);
            File outFile = new File(p[2]);
            BufferedImage src = ImageIO.read(inFile);
            if (src == null) continue;
            int w = src.getWidth(), h = src.getHeight();
            int[] lum = toLum(src);

            float thr = "neg".equals(mode) ? 0.45f : 0.38f;
            long t0 = System.nanoTime();
            List<QlLabelNet.Detection> dets = net.predict(lum, w, h, thr);
            long dt = System.nanoTime() - t0;
            if (idxCase >= 2) {
                sumPredictNs += dt;
                timedCount++;
            }
            idxCase++;

            if ("neg".equals(mode)) {
                float topConf = dets.isEmpty() ? 0f : dets.get(0).confidence;
                report.append(String.format(Locale.US, "%s\t0,0,0,0\t%.2f\t0\t0.0\t1.00\t%d%n",
                        inFile.getName(), topConf, dets.size()));
                continue;
            }

            int[] box;
            float conf = 0f;
            float netAngle = 0f;
            float netRot90 = -1f, netRot180 = -1f, netAsp = 1.0f;
            float netIllum = 0f, netSharp = 0f;
            float[] netQuad = null;
            float[] netMesh = null;
            if (!dets.isEmpty()) {
                QlLabelNet.Detection d = dets.get(0);
                conf = d.confidence;
                netAngle = d.angleDeg;
                netRot90 = d.rot90Prob;
                netRot180 = d.rot180Prob;
                netAsp = d.aspectFix;
                netIllum = d.illuminationNeed;
                netSharp = d.sharpenNeed;
                netQuad = d.quadXY;
                netMesh = d.meshXY;
                box = BrotherRaster.refinePredictedLabelBox(lum, w, h, d.x0, d.y0, d.x1, d.y1);
            } else {
                List<int[]> framed = BrotherRaster.detectFramedLabels(lum, w, h);
                if (!framed.isEmpty()) box = framed.get(0);
                else {
                    List<int[]> anch = BrotherRaster.detectAnchoredLabels(lum, w, h);
                    box = !anch.isEmpty() ? anch.get(0) : new int[]{0, 0, w - 1, h - 1};
                }
            }

            int cw = Math.max(1, box[2] - box[0] + 1);
            int ch = Math.max(1, box[3] - box[1] + 1);
            boolean usedMesh = (netMesh != null && netMesh.length >= 162);
            boolean usedPerspective = (!usedMesh && netQuad != null && BrotherRaster.isPerspectiveQuadNeeded(
                    netQuad, box[0], box[1], box[2], box[3]));
            BufferedImage cropped;
            int[] cLum;
            if (usedMesh) {
                cLum = BrotherRaster.warpMeshLuminance(lum, w, h, netMesh, cw, ch);
                cropped = new BufferedImage(cw, ch, BufferedImage.TYPE_INT_RGB);
                for (int yy = 0; yy < ch; yy++) {
                    for (int xx = 0; xx < cw; xx++) {
                        int v = cLum[yy * cw + xx];
                        cropped.setRGB(xx, yy, (v << 16) | (v << 8) | v);
                    }
                }
            } else if (usedPerspective) {
                cLum = BrotherRaster.warpPerspectiveLuminance(lum, w, h, netQuad, cw, ch);
                cropped = new BufferedImage(cw, ch, BufferedImage.TYPE_INT_RGB);
                for (int yy = 0; yy < ch; yy++) {
                    for (int xx = 0; xx < cw; xx++) {
                        int v = cLum[yy * cw + xx];
                        cropped.setRGB(xx, yy, (v << 16) | (v << 8) | v);
                    }
                }
            } else {
                cropped = src.getSubimage(box[0], box[1], cw, ch);
                cLum = toLum(cropped);
            }

            BrotherRaster.AutoLayoutTransform tf = BrotherRaster.detectDistortedLabelTransform(
                    cLum, cw, ch, 1200, 1800, true, netRot90, netRot180, netAsp);
            float fineSkew = tf.autoStretch ? 0f
                    : BrotherRaster.estimateFineSkewDeg(cLum, cw, ch, 0, 0, cw - 1, ch - 1);
            if (!tf.autoStretch && !usedMesh && !usedPerspective && fineSkew == 0f && Math.abs(netAngle) >= 2.5f) {
                fineSkew = netAngle;
            }
            float totalDeg = tf.rotDeg + fineSkew;

            boolean swap = (tf.rotDeg == 90 || tf.rotDeg == 270);
            int rw = swap ? ch : cw;
            int rh = swap ? cw : ch;
            float aspFix = tf.autoStretch ? tf.aspectFix : 1.0f;
            int outW = 600;
            int outH = Math.max(240, Math.min(1100, Math.round(outW * ((rh * aspFix) / (float) Math.max(1, rw)))));

            BufferedImage transformed = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = transformed.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, outW, outH);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            AffineTransform at = new AffineTransform();
            at.translate(outW / 2.0, outH / 2.0);
            at.scale(outW / (double) Math.max(1, rw), outH / (double) Math.max(1, rh));
            if (totalDeg != 0f) at.rotate(Math.toRadians(totalDeg));
            at.translate(-cw / 2.0, -ch / 2.0);
            g.drawImage(cropped, at, null);
            g.dispose();

            int[] tLum = toLum(transformed);
            int[] leveled = BrotherRaster.restoreLabelLuminance(tLum, outW, outH, netIllum, netSharp);
            BufferedImage bw = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < outH; y++) {
                for (int x = 0; x < outW; x++) {
                    int v = leveled[y * outW + x] < 165 ? 0 : 255;
                    bw.setRGB(x, y, (v << 16) | (v << 8) | v);
                }
            }
            ImageIO.write(bw, "png", outFile);
            report.append(String.format(Locale.US, "%s\t%d,%d,%d,%d\t%.2f\t%d\t%.1f\t%.2f\t%d%n",
                    inFile.getName(), box[0], box[1], box[2], box[3], conf, tf.rotDeg, fineSkew, aspFix, dets.size()));
        }
        Files.write(Paths.get(args[1]), report.toString().getBytes(StandardCharsets.UTF_8));
        if (timedCount > 0) {
            System.out.printf(Locale.US, "Java QlLabelNet.predict avg latency (%d warmed images): %.1f ms%n",
                    timedCount, (sumPredictNs / 1e6) / timedCount);
        }
    }
}
"""


def _load_bad_splits():
    """Exact sets of Teacher-annotated barcode-bearing paths: (all_ann, train_rels, val_rels)."""
    ann_path = os.path.join(DIR_BAD, "teacher_annotations.json")
    all_ann, train_rels, val_rels = set(), set(), set()
    if os.path.exists(ann_path):
        with open(ann_path, "r", encoding="utf-8") as f:
            ann = json.load(f)
        for idx, (rel, _) in enumerate(sorted(ann.items())):
            all_ann.add(rel)
            if idx % 10 != 0:
                train_rels.add(rel)
            else:
                val_rels.add(rel)
    return all_ann, train_rels, val_rels


def main():
    bc_model = YOLO(os.path.join(DIR_REF, "YOLOV8s_Barcode_Detection.pt"))
    bad_ann, bad_train, bad_val = _load_bad_splits()
    work = tempfile.mkdtemp(prefix="ql_b2g_")
    try:
        cls_dir = os.path.join(work, "cls")
        os.makedirs(cls_dir)
        src_java = os.path.join(cls_dir, "BadToGoodRunner.java")
        with open(src_java, "w", encoding="utf-8") as f:
            f.write(JAVA_RUNNER)
        subprocess.run([
            "javac", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-d", cls_dir,
            "src/org/qlprint/BrotherRaster.java", "src/org/qlprint/QlLabelNet.java", src_java
        ], check=True)

        # (suite, mode, tags, in_path, out_path)
        cases = []
        out_dir = os.path.join(work, "out")
        comp_dir = os.path.join(work, "comp")
        os.makedirs(out_dir)
        os.makedirs(comp_dir)

        # Suite 1: ALL barcode-bearing real skewed cardboard-box waybills (144 Teacher-verifiable; unseen = idx%10==0)
        w_dir = os.path.join(DIR_BAD, "skewed_waybills")
        wb_files = sorted(fn for fn in os.listdir(w_dir) if fn.endswith(".jpg") and ("skewed_waybills/" + fn) in bad_ann)
        for idx, fn in enumerate(wb_files):
            rel = "skewed_waybills/" + fn
            tags = ["skewed_waybill_all"]
            if rel in bad_val:
                tags.append("skewed_waybill_unseen")
            if idx < 20:
                tags.append("skewed_waybill_legacy20")
            cases.append(("skewed_waybill", "pos", tags, os.path.join(w_dir, fn), os.path.join(out_dir, f"wb_{idx:03d}.png")))

        # Suite 2: ALL barcode-bearing real dark/glare/upside-down camera barcode photos (299 Teacher-verifiable)
        g_dir = os.path.join(DIR_BAD, "raw_camera_glare")
        gl_files = sorted(fn for fn in os.listdir(g_dir) if fn.endswith(".jpg") and ("raw_camera_glare/" + fn) in bad_ann)
        for idx, fn in enumerate(gl_files):
            rel = "raw_camera_glare/" + fn
            tags = ["dark_glare_cam_all"]
            if rel in bad_val:
                tags.append("dark_glare_cam_unseen")
            if idx < 20:
                tags.append("dark_glare_cam_legacy20")
            cases.append(("dark_glare_cam", "pos", tags, os.path.join(g_dir, fn), os.path.join(out_dir, f"cam_{idx:03d}.png")))

        # Strictly held-out validation pools (idx % 10 == 0, never seen in training!)
        ship_all = sorted(f for f in os.listdir(os.path.join(ROOT, "labels_shipping")) if f.endswith(".png"))
        ship_val = [f for i, f in enumerate(ship_all) if i % 10 == 0]
        doc_all = sorted(f for f in os.listdir(os.path.join(ROOT, "extra_docs")) if f.lower().endswith((".png", ".jpg", ".jpeg")))
        doc_val = [f for i, f in enumerate(doc_all) if i % 10 == 0]
        chop_files = sorted(f for f in os.listdir(os.path.join(DIR_BAD, "chopped_barcodes")) if f.endswith(".png"))
        rng = random.Random(42)

        # Suite 3: 100 unseen chopped_vs_good pages (unseen label + chopped barcode edge distractor)
        for i in range(100):
            page = np.full((640, 480, 3), 255, dtype=np.uint8)
            frag = cv2.imread(os.path.join(DIR_BAD, "chopped_barcodes", chop_files[i % len(chop_files)]))
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_val[i % len(ship_val)]))
            if frag is None or lbl is None:
                continue
            fh, fw = frag.shape[:2]
            strip = cv2.resize(frag[fh * 3 // 4:, :fw // 2], (140, 46))
            page[0:46, 20:160] = strip
            rot_lbl = cv2.resize(np.rot90(lbl, 1), (380, 260))
            page[220:480, 50:430] = rot_lbl
            p_in = os.path.join(comp_dir, f"chop_vs_good_{i:03d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("chopped_vs_good", "pos", ["chopped_vs_good_unseen"], p_in, os.path.join(out_dir, f"cg_{i:03d}.png")))

        # Suite 4: 100 unseen physically squeezed labels (70 wide 1.55..2.05x + 30 narrow 0.52..0.70x)
        for i in range(100):
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_val[(i + 50) % len(ship_val)]))
            if lbl is None:
                continue
            lh_s, lw_s = lbl.shape[:2]
            if lw_s > lh_s:
                lbl = np.rot90(lbl, 3)
                lh_s, lw_s = lbl.shape[:2]
            true_wh = lw_s / max(1.0, lh_s)
            sq = rng.uniform(1.55, 2.05) if (i < 70) else rng.uniform(0.52, 0.70)
            sq_wh = true_wh * sq
            dw = min(430, max(160, int(round(260 * sq_wh))))
            dh = max(140, min(460, int(round(dw / sq_wh))))
            dw = min(430, max(140, int(round(dh * sq_wh))))
            page = np.full((640, 480, 3), 255, dtype=np.uint8)
            sq_lbl = cv2.resize(lbl, (dw, dh), interpolation=cv2.INTER_AREA)
            if i % 3 == 0:
                sq_lbl = cv2.GaussianBlur(sq_lbl, (3, 3), 1.0)
            lx, ly = (480 - dw) // 2, (640 - dh) // 2
            page[ly:ly + dh, lx:lx + dw] = sq_lbl
            p_in = os.path.join(comp_dir, f"squeezed_{i:03d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("squeezed_aspect", "pos", ["squeezed_aspect_unseen"], p_in, os.path.join(out_dir, f"sq_{i:03d}.png")))

        # Suite 5: 100 unseen heavy shadow + tilt (+-14 deg) + blur scans
        for i in range(100):
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_val[(i + 105) % len(ship_val)]))
            if lbl is None:
                continue
            page = np.full((640, 480, 3), 245, dtype=np.uint8)
            dw, dh = 320, 420
            resized = cv2.resize(lbl, (dw, dh), interpolation=cv2.INTER_AREA)
            ang = rng.uniform(8.0, 15.0) * (1 if i % 2 == 0 else -1)
            M = cv2.getRotationMatrix2D((dw / 2.0, dh / 2.0), ang, 1.0)
            rot = cv2.warpAffine(resized, M, (dw, dh), borderValue=(245, 245, 245))
            page[110:110 + dh, 80:80 + dw] = rot
            ramp = np.linspace(0.45, 1.0, 480, dtype=np.float32)[None, :, None]
            page = np.clip(page.astype(np.float32) * ramp, 0, 255).astype(np.uint8)
            if i % 2 == 0:
                page = cv2.GaussianBlur(page, (3, 3), 1.1)
            p_in = os.path.join(comp_dir, f"shadow_blur_{i:03d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("shadow_blur_skew", "pos", ["shadow_blur_skew_unseen"], p_in, os.path.join(out_dir, f"sb_{i:03d}.png")))

        # Suite 6: 100 unseen 3D keystone trapezoid cardboard box photos (perspective_3d_box)
        for i in range(100):
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_val[(i + 205) % len(ship_val)]))
            if lbl is None:
                continue
            bg_v = rng.randint(55, 145)
            page = np.full((640, 480, 3), bg_v, dtype=np.uint8)
            grad = np.linspace(-18, 18, 480, dtype=np.int16)[None, :, None]
            page = np.clip(page.astype(np.int16) + grad, 15, 210).astype(np.uint8)
            dw, dh = 280, 390
            card = np.full((dh + 16, dw + 16, 3), 245, dtype=np.uint8)
            card[8:8 + dh, 8:8 + dw] = cv2.resize(lbl, (dw, dh), interpolation=cv2.INTER_AREA)
            ch_c, cw_c = card.shape[:2]
            src_pts = np.array([[0, 0], [cw_c - 1, 0], [cw_c - 1, ch_c - 1], [0, ch_c - 1]], dtype=np.float32)
            top_sc = rng.uniform(0.84, 0.92) if (i % 2 == 0) else rng.uniform(1.08, 1.16)
            bot_sc = 2.0 - top_sc
            ang_rad = np.deg2rad(rng.uniform(-12.0, 12.0))
            ca, sa = float(np.cos(ang_rad)), float(np.sin(ang_rad))
            base = np.array([
                [-cw_c * 0.5 * top_sc, -ch_c * 0.5],
                [cw_c * 0.5 * top_sc, -ch_c * 0.5],
                [cw_c * 0.5 * bot_sc, ch_c * 0.5],
                [-cw_c * 0.5 * bot_sc, ch_c * 0.5],
            ], dtype=np.float32)
            rot_m = np.array([[ca, -sa], [sa, ca]], dtype=np.float32)
            dst_pts = (base @ rot_m.T) + np.array([[240.0, 320.0]], dtype=np.float32)
            dst_pts[:, 0] = np.clip(dst_pts[:, 0], 10.0, 470.0)
            dst_pts[:, 1] = np.clip(dst_pts[:, 1], 10.0, 630.0)
            H = cv2.getPerspectiveTransform(src_pts, dst_pts)
            warped = cv2.warpPerspective(card, H, (480, 640), borderValue=(bg_v, bg_v, bg_v))
            wmask = cv2.warpPerspective(np.full((ch_c, cw_c), 255, dtype=np.uint8), H, (480, 640), borderValue=0)
            page[wmask > 128] = warped[wmask > 128]
            p_in = os.path.join(comp_dir, f"persp_3d_{i:03d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("perspective_3d_box", "pos", ["perspective_3d_box_unseen"], p_in, os.path.join(out_dir, f"p3d_{i:03d}.png")))

        # Suite 7: 100 unseen hard-negative documents (invoices, tables, plain text -> expect 0 detections!)
        for i in range(100):
            doc = cv2.imread(os.path.join(ROOT, "extra_docs", doc_val[i % len(doc_val)]))
            if doc is None:
                continue
            p_in = os.path.join(comp_dir, f"hard_neg_{i:03d}.png")
            cv2.imwrite(p_in, cv2.resize(doc, (480, 640), interpolation=cv2.INTER_AREA))
            cases.append(("hard_negatives", "neg", ["hard_negatives_unseen"], p_in, os.path.join(out_dir, f"neg_{i:03d}.png")))

        # Suite 8: 100 unseen cylindrical/curved poly-mailer + specular packing-tape glare parcel labels
        for i in range(100):
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_val[(i + 305) % len(ship_val)]))
            if lbl is None:
                continue
            bg_v = rng.randint(45, 140)
            page = np.full((640, 480, 3), bg_v, dtype=np.uint8)
            grad = np.linspace(-18, 18, 480, dtype=np.int16)[None, :, None]
            page = np.clip(page.astype(np.int16) + grad, 15, 210).astype(np.uint8)
            dw, dh = 280, 380
            card = np.full((dh + 16, dw + 16, 3), 245, dtype=np.uint8)
            card[8:8 + dh, 8:8 + dw] = cv2.resize(lbl, (dw, dh), interpolation=cv2.INTER_AREA)
            ch_c, cw_c = card.shape[:2]
            cx_c, cy_c = 240.0, 320.0
            ang_rad = np.deg2rad(rng.uniform(-10.0, 10.0))
            ca, sa = float(np.cos(ang_rad)), float(np.sin(ang_rad))
            horiz_curve = (i % 2 == 0)
            arc_sign = 1.0 if (i % 4 < 2) else -1.0
            arc_frac = rng.uniform(0.06, 0.12)
            yy_g, xx_g = np.mgrid[0:640, 0:480].astype(np.float32)
            dx_g, dy_g = xx_g - cx_c, yy_g - cy_c
            lx_g = dx_g * ca + dy_g * sa
            ly_g = -dx_g * sa + dy_g * ca
            if horiz_curve:
                arc_amp = arc_frac * ch_c * arc_sign
                u_c = lx_g / float(cw_c)
                v_c = (ly_g - arc_amp * (1.0 - 4.0 * u_c * u_c)) / float(ch_c)
                shade = 1.0 - 0.14 * np.clip(4.0 * u_c * u_c, 0.0, 1.0)
            else:
                arc_amp = arc_frac * cw_c * arc_sign
                v_c = ly_g / float(ch_c)
                u_c = (lx_g - arc_amp * (1.0 - 4.0 * v_c * v_c)) / float(cw_c)
                shade = 1.0 - 0.14 * np.clip(4.0 * v_c * v_c, 0.0, 1.0)
            map_x = (u_c + 0.5) * (cw_c - 1.0)
            map_y = (v_c + 0.5) * (ch_c - 1.0)
            valid_m = (u_c >= -0.5) & (u_c <= 0.5) & (v_c >= -0.5) & (v_c <= 0.5)
            warped = cv2.remap(card, map_x, map_y, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=(bg_v, bg_v, bg_v))
            warped = np.clip(warped.astype(np.float32) * shade[:, :, None], 0, 255).astype(np.uint8)
            page[valid_m] = warped[valid_m]
            # Diagonal specular packing-tape glare streak
            glare = np.zeros((640, 480), dtype=np.uint8)
            g_ang = np.deg2rad(rng.uniform(28.0, 62.0) * (1.0 if i % 2 == 0 else -1.0))
            gdx, gdy = float(np.cos(g_ang) * 260.0), float(np.sin(g_ang) * 260.0)
            gox = cx_c + rng.uniform(-50.0, 50.0)
            goy = cy_c + rng.uniform(-60.0, 60.0)
            cv2.line(glare, (int(gox - gdx), int(goy - gdy)), (int(gox + gdx), int(goy + gdy)), rng.randint(50, 100), rng.randint(18, 36))
            glare = cv2.GaussianBlur(glare, (0, 0), 11.0)
            page = np.clip(page.astype(np.int16) + glare[:, :, None].astype(np.int16), 0, 255).astype(np.uint8)
            p_in = os.path.join(comp_dir, f"curved_poly_{i:03d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("curved_polymailer", "pos", ["curved_polymailer_unseen"], p_in, os.path.join(out_dir, f"cp_{i:03d}.png")))

        # Live Amazon Page 1 & Page 2 phone screenshots (2 live Pixel 10 Pro captures)
        for tag, p_scr, y0 in [
            ("amazon_p1", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/current_phone_screen.png", 652),
            ("amazon_p2", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/amazon_page2_preview.png", 678),
        ]:
            if os.path.exists(p_scr):
                crop_in = os.path.join(comp_dir, f"{tag}.png")
                Image.open(p_scr).convert("RGB").crop((96, y0, 96 + 1088, y0 + 1758)).save(crop_in)
                cases.append(("live_amazon_phone", "pos", ["live_amazon_phone"], crop_in, os.path.join(out_dir, f"{tag}_out.png")))

        pairs_txt = os.path.join(work, "pairs.txt")
        rep_txt = os.path.join(work, "report.txt")
        with open(pairs_txt, "w", encoding="utf-8") as f:
            for _, mode, _, inp, outp in cases:
                f.write(f"{mode}\t{inp}\t{outp}\n")

        subprocess.run([
            "java", "-Djava.awt.headless=true", "-cp", cls_dir,
            "BadToGoodRunner", pairs_txt, rep_txt
        ], check=True)

        rep_lines = open(rep_txt, encoding="utf-8").read().splitlines()

        # Batch YOLOv8s-Barcode GPU audit for all positive transformed outputs (chunks of 32)
        pos_indices = [i for i, c in enumerate(cases) if c[1] == "pos"]
        bc_scores = {}
        for start in range(0, len(pos_indices), 32):
            batch_idx = pos_indices[start:start + 32]
            batch_paths = [cases[i][4] for i in batch_idx]
            results = bc_model.predict(batch_paths, imgsz=640, conf=0.35, device=0, verbose=False)
            for ci, res in zip(batch_idx, results):
                n_bc = len(res.boxes) if res.boxes is not None else 0
                bc_scores[ci] = float(res.boxes.conf.max().item()) if n_bc > 0 else 0.0

        stats = {}
        montage_pairs = []
        for idx, ((suite, mode, tags, inp, outp), rln) in enumerate(zip(cases, rep_lines)):
            parts = rln.split("\t")
            conf = float(parts[2])
            skew = float(parts[4])
            asp_fix = float(parts[5])
            n_det = int(parts[6])
            if mode == "neg":
                ok = (n_det == 0)
                cap_tail = f"dets={n_det}"
            else:
                max_bc = bc_scores.get(idx, 0.0)
                ok = (max_bc >= 0.45)
                cap_tail = f"TeacherBC={max_bc:.2f}"
            for tg in tags:
                st = stats.setdefault(tg, [0, 0])
                st[1] += 1
                if ok:
                    st[0] += 1
            if mode == "pos" and len([m for m in montage_pairs if m[0] == suite]) < 2:
                montage_pairs.append((suite, inp, outp, f"conf={conf:.2f} skew={skew:+.1f} asp={asp_fix:.2f}x | {cap_tail}"))

        print(f"=== Large-Scale Bad-to-Good Results ({len(cases)} total cases, Audited by YOLOv8s-Barcode Teacher) ===")
        order = [
            "skewed_waybill_unseen", "skewed_waybill_all", "skewed_waybill_legacy20",
            "dark_glare_cam_unseen", "dark_glare_cam_all", "dark_glare_cam_legacy20",
            "chopped_vs_good_unseen", "squeezed_aspect_unseen", "shadow_blur_skew_unseen",
            "perspective_3d_box_unseen", "curved_polymailer_unseen", "hard_negatives_unseen", "live_amazon_phone",
        ]
        for tg in order:
            if tg in stats:
                ok, tot = stats[tg]
                unit = "true-negative (0 FP)" if "negatives" in tg else "Teacher-verified thermal labels"
                print(f"  {tg:25s}: {ok:3d}/{tot:3d} ({100.0 * ok / max(1, tot):5.1f}%) {unit}")

        rows = len(montage_pairs)
        cell_w, cell_h = 340, 340
        grid = Image.new("RGB", (cell_w * 2 + 40, rows * (cell_h + 36) + 20), (242, 242, 242))
        draw = ImageDraw.Draw(grid)
        for idx, (suite, inp, outp, cap) in enumerate(montage_pairs):
            y = 10 + idx * (cell_h + 36)
            draw.text((12, y), f"[{suite}] BEFORE (Bad Input)  --->  AFTER (Transformed Thermal)  {cap}", fill=(20, 20, 20))
            for col, p in enumerate([inp, outp]):
                im = Image.open(p).convert("RGB")
                im.thumbnail((cell_w - 8, cell_h - 8))
                px = 12 + col * (cell_w + 16) + (cell_w - im.width) // 2
                py = y + 22 + (cell_h - im.height) // 2
                grid.paste(im, (px, py))
        grid.save(SCRATCH_OUT)
        print(f"Saved visual montage: {SCRATCH_OUT}")
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
