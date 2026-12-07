#!/usr/bin/env python3
"""
Bad-to-Good Transformation Test Suite:
Feeds real "bad cases" from tmp/ql_web_dataset/bad_cases/ (skewed cardboard waybills,
dark/flash-glare upside-down camera barcode photos, chopped-edge-fragment clutter pages,
and sideways/stretched live Amazon print screenshots) through the ACTUAL pure-Java
org.qlprint.QlLabelNet + org.qlprint.BrotherRaster transformation pipeline, then audits
every transformed thermal output with the 22.5 MB YOLOv8s-Barcode GPU Teacher and renders
a visual Before -> After montage at scratch/bad_to_good_grid.png.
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
            if (p.length < 2) continue;
            File inFile = new File(p[0]);
            File outFile = new File(p[1]);
            BufferedImage src = ImageIO.read(inFile);
            if (src == null) continue;
            int w = src.getWidth(), h = src.getHeight();
            int[] lum = toLum(src);

            long t0 = System.nanoTime();
            List<QlLabelNet.Detection> dets = net.predict(lum, w, h, 0.38f);
            long dt = System.nanoTime() - t0;
            if (idxCase >= 2) {
                sumPredictNs += dt;
                timedCount++;
            }
            idxCase++;
            int[] box;
            float conf = 0f;
            float netAngle = 0f;
            float netRot90 = -1f, netRot180 = -1f, netAsp = 1.0f;
            float netIllum = 0f, netSharp = 0f;
            if (!dets.isEmpty()) {
                QlLabelNet.Detection d = dets.get(0);
                conf = d.confidence;
                netAngle = d.angleDeg;
                netRot90 = d.rot90Prob;
                netRot180 = d.rot180Prob;
                netAsp = d.aspectFix;
                netIllum = d.illuminationNeed;
                netSharp = d.sharpenNeed;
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
            BufferedImage cropped = src.getSubimage(box[0], box[1], cw, ch);
            int[] cLum = toLum(cropped);

            BrotherRaster.AutoLayoutTransform tf = BrotherRaster.detectDistortedLabelTransform(
                    cLum, cw, ch, 1200, 1800, true, netRot90, netRot180, netAsp);
            float fineSkew = tf.autoStretch ? 0f
                    : BrotherRaster.estimateFineSkewDeg(cLum, cw, ch, 0, 0, cw - 1, ch - 1);
            if (!tf.autoStretch && fineSkew == 0f && Math.abs(netAngle) >= 2.5f) {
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

            // Neural-guided shadow/blur restoration to crisp thermal B/W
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
            report.append(String.format(Locale.US, "%s\t%d,%d,%d,%d\t%.2f\t%d\t%.1f\t%.2f%n",
                    inFile.getName(), box[0], box[1], box[2], box[3], conf, tf.rotDeg, fineSkew, aspFix));
        }
        Files.write(Paths.get(args[1]), report.toString().getBytes(StandardCharsets.UTF_8));
        if (timedCount > 0) {
            System.out.printf(Locale.US, "Java QlLabelNet.predict avg latency (%d warmed images): %.1f ms%n",
                    timedCount, (sumPredictNs / 1e6) / timedCount);
        }
    }
}
"""


def main():
    bc_model = YOLO(os.path.join(DIR_REF, "YOLOV8s_Barcode_Detection.pt"))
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

        # Build test list across 4 bad-case suites
        cases = []  # (suite, in_path, out_path)
        out_dir = os.path.join(work, "out")
        os.makedirs(out_dir)

        # Suite 1: 20 real skewed cardboard-box waybills
        w_dir = os.path.join(DIR_BAD, "skewed_waybills")
        for fn in sorted(os.listdir(w_dir))[:20]:
            if fn.endswith(".jpg"):
                cases.append(("skewed_waybill", os.path.join(w_dir, fn), os.path.join(out_dir, "wb_" + fn + ".png")))

        # Suite 2: 20 real dark/glare/upside-down camera barcode photos
        g_dir = os.path.join(DIR_BAD, "raw_camera_glare")
        for fn in sorted(os.listdir(g_dir))[:20]:
            if fn.endswith(".jpg"):
                cases.append(("dark_glare_cam", os.path.join(g_dir, fn), os.path.join(out_dir, "cam_" + fn + ".png")))

        # Suite 3: 15 synthetic pages with half-chopped edge barcode distractor + complete clean shipping label
        ship_files = sorted(f for f in os.listdir(os.path.join(ROOT, "labels_shipping")) if f.endswith(".png"))
        chop_files = sorted(f for f in os.listdir(os.path.join(DIR_BAD, "chopped_barcodes")) if f.endswith(".png"))
        rng = random.Random(42)
        comp_dir = os.path.join(work, "comp")
        os.makedirs(comp_dir)
        for i in range(15):
            page = np.full((640, 480, 3), 255, dtype=np.uint8)
            frag = cv2.imread(os.path.join(DIR_BAD, "chopped_barcodes", chop_files[i % len(chop_files)]))
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_files[(i * 7) % len(ship_files)]))
            if frag is None or lbl is None:
                continue
            fh, fw = frag.shape[:2]
            strip = cv2.resize(frag[fh * 3 // 4:, :fw // 2], (140, 46))
            page[0:46, 20:160] = strip
            # Place complete label rotated 90 CCW in center
            rot_lbl = cv2.resize(np.rot90(lbl, 1), (380, 260))
            page[220:480, 50:430] = rot_lbl
            p_in = os.path.join(comp_dir, f"chop_vs_good_{i:02d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("chopped_vs_good", p_in, os.path.join(out_dir, f"cg_{i:02d}.png")))

        # Suite 4: Live Amazon Page 1 & Page 2 phone screenshots
        for tag, p_scr, y0 in [
            ("amazon_p1", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/current_phone_screen.png", 652),
            ("amazon_p2", "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/amazon_page2_preview.png", 678),
        ]:
            if os.path.exists(p_scr):
                crop_in = os.path.join(comp_dir, f"{tag}.png")
                Image.open(p_scr).convert("RGB").crop((96, y0, 96 + 1088, y0 + 1758)).save(crop_in)
                cases.append(("live_amazon", crop_in, os.path.join(out_dir, f"{tag}_out.png")))

        # Suite 5: 15 aspect-squeezed landscape/narrow shipping labels (+ mild blur/shadow)
        for i in range(15):
            lbl = cv2.imread(os.path.join(ROOT, "labels_shipping", ship_files[(i * 11 + 3) % len(ship_files)]))
            if lbl is None:
                continue
            page = np.full((640, 480, 3), 255, dtype=np.uint8)
            # Squeeze upright portrait label into wide landscape box (1.75x aspect distortion!)
            sq_lbl = cv2.resize(lbl, (420, 260), interpolation=cv2.INTER_AREA)
            if i % 3 == 0:
                sq_lbl = cv2.GaussianBlur(sq_lbl, (3, 3), 1.0)
            page[170:430, 30:450] = sq_lbl
            p_in = os.path.join(comp_dir, f"squeezed_{i:02d}.png")
            cv2.imwrite(p_in, page)
            cases.append(("squeezed_aspect", p_in, os.path.join(out_dir, f"sq_{i:02d}.png")))

        pairs_txt = os.path.join(work, "pairs.txt")
        rep_txt = os.path.join(work, "report.txt")
        with open(pairs_txt, "w", encoding="utf-8") as f:
            for _, inp, outp in cases:
                f.write(f"{inp}\t{outp}\n")

        subprocess.run([
            "java", "-Djava.awt.headless=true", "-cp", cls_dir,
            "BadToGoodRunner", pairs_txt, rep_txt
        ], check=True)

        rep_lines = open(rep_txt, encoding="utf-8").read().splitlines()
        stats = {}
        montage_pairs = []
        for (suite, inp, outp), rln in zip(cases, rep_lines):
            parts = rln.split("\t")
            conf = float(parts[2])
            skew = float(parts[4])
            asp_fix = float(parts[5]) if len(parts) > 5 else 1.0
            # Verify transformed output with YOLOv8s-Barcode GPU Teacher!
            res = bc_model.predict(outp, imgsz=640, conf=0.35, device=0, verbose=False)[0]
            n_bc = len(res.boxes) if res.boxes is not None else 0
            max_bc = float(res.boxes.conf.max().item()) if n_bc > 0 else 0.0
            ok = (n_bc > 0 and max_bc >= 0.45)
            st = stats.setdefault(suite, [0, 0])
            st[1] += 1
            if ok:
                st[0] += 1
            if len([m for m in montage_pairs if m[0] == suite]) < 2:
                montage_pairs.append((suite, inp, outp, f"conf={conf:.2f} skew={skew:+.1f} asp={asp_fix:.2f}x | TeacherBC={max_bc:.2f}"))

        print("=== Bad-to-Good Transformation Results (Audited by YOLOv8s-Barcode Teacher) ===")
        for suite, (ok, tot) in stats.items():
            print(f"  {suite:18s}: {ok:2d}/{tot:2d} ({100.0 * ok / max(1, tot):.1f}%) transformed into Teacher-verified thermal labels")

        # Render Before -> After visual verification montage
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
