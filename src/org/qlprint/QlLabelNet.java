package org.qlprint;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java multi-core QLN8 (v3.2) flat-NHWC ART-SDOT INT8 two-stage label & restoration detector:
 *
 * Stage A (224x320x4 portrait / auto-transposed landscape -> 28x40x6):
 *   Fast integer 4-ch feature pass + lossless 2x2 Haar Wavelet Downsampling (112x160x16) +
 *   1x1 stem + 15-block pretrained MobileNetV3-Large (top-320 importance-pruned C4/C5, ReLU in strides 2-8) +
 *   streamlined 96-ch RepVGG-folded Lite-PAN (C3/C4/C5 -> P3 28x40x96) +
 *   direct 6-ch QFL+IoU head (2 IoU-aware class logits + 4 sigmoid LTRB distances; zero Math.exp in head).
 *   Quantized 1x1 pointwise layers execute directly on byte[] INT8 weights & dynamic per-pixel byte[]
 *   activations to trigger Android ART ARMv8.2 SDOT SIMD (16 MACs/instruction) with 4x smaller cache footprint.
 *
 * Stage B (160x160x8, +12% Context Padding -> 219 FP32 logits):
 *   Pretrained MobileNetV3-Small backbone (also accelerated by byte[] INT8 SDOT 1x1 layers) predicting:
 *   [0] roiValid, [1..64] 4x16-bin peak+/-2 DFL tight AABB, [65..192] 8x16-bin peak+/-2 DFL 4-corner quad,
 *   [193..196] 4-class orientation softmax (0/90/180/270 deg), [197] fine skew residual (25*tanh),
 *   [198] logAspectFix, [199] illuminationNeed, [200] sharpenNeed,
 *   [201..218] 3x3 quadratic curved-surface displacement grid (18 DoF, smoothly evaluated to 9x9 meshXY).
 *
 * Zero Android dependencies, zero native .so libraries, zero external API keys.
 */
public final class QlLabelNet {

    public static final int STAGE_A_W = 224;
    public static final int STAGE_A_H = 320;
    public static final int STAGE_A_CH = 4;
    public static final int GRID_W = 28;
    public static final int GRID_H = 40;
    public static final int IN_SIZE = STAGE_A_H;

    public static final int STAGE_B_IN = 160;
    public static final int IN_CH = 8;
    public static final int DFL_BINS = 16;
    public static final int MESH_CTRL = 3;
    public static final int MESH_GRID = 9;
    public static final int STAGE_B_OUT = 219;

    public static final int KIND_SHIPPING = 0;
    public static final int KIND_SLIP = 1;

    private static final int MAGIC_V8 = 0x514C4E38; // "QLN8"
    private static final int ACT_NONE = 0;
    private static final int ACT_RELU = 1;
    private static final int ACT_HSWISH = 2;

    /** Capped to 4 threads max to stay on Prime/Mid ARM big.LITTLE cores and avoid A520 stragglers. */
    private static final int WORKERS = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
    private static final ExecutorService POOL = createWorkerPool();

    private static ExecutorService createWorkerPool() {
        if (WORKERS <= 1) return null;
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                WORKERS - 1, WORKERS - 1, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "qln8-worker");
                        t.setDaemon(true);
                        return t;
                    }
                });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /** Thread-local ping-pong float scratch arena (4 slots: expand, dw, pp0, pp1). */
    private static final ThreadLocal<float[][]> SCRATCH_ARENA = new ThreadLocal<float[][]>() {
        @Override
        protected float[][] initialValue() {
            return new float[4][];
        }
    };

    private static float[] acquireScratch(int slot, int minLen) {
        float[][] arena = SCRATCH_ARENA.get();
        float[] buf = arena[slot];
        if (buf == null || buf.length < minLen) {
            buf = new float[minLen];
            arena[slot] = buf;
        }
        return buf;
    }

    /** Single detected label or RMA slip region with 4-corner quad, 9x9 mesh, orientation & restoration predictions. */
    public static final class Detection {
        public final int x0;
        public final int y0;
        public final int x1;
        public final int y1;
        public final int kind;
        public final float confidence;
        public final float rot90Prob;
        public final float rot180Prob;
        public final float stretchedProb;
        public final float angleDeg;
        public final float aspectFix;
        public final float illuminationNeed;
        public final float sharpenNeed;
        public final float[] quadXY;
        public final int orientQuadrant;
        public final float[] meshXY;
        public final float maxMeshCurvature;

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float stretchedProb) {
            this(x0, y0, x1, y1, kind, confidence, rot90Prob, 0f, 0f, 1.0f, 0f, 0f, null,
                    rot90Prob >= 0.5f ? 1 : 0, null, 0f);
        }

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float stretchedProb, float angleDeg) {
            this(x0, y0, x1, y1, kind, confidence, rot90Prob, 0f, angleDeg, 1.0f, 0f, 0f, null,
                    rot90Prob >= 0.5f ? 1 : 0, null, 0f);
        }

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float rot180Prob,
                         float angleDeg, float aspectFix,
                         float illuminationNeed, float sharpenNeed) {
            this(x0, y0, x1, y1, kind, confidence, rot90Prob, rot180Prob, angleDeg, aspectFix,
                    illuminationNeed, sharpenNeed, null,
                    (rot90Prob >= 0.5f) ? (rot180Prob >= 0.5f ? 3 : 1) : (rot180Prob >= 0.5f ? 2 : 0),
                    null, 0f);
        }

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float rot180Prob,
                         float angleDeg, float aspectFix,
                         float illuminationNeed, float sharpenNeed,
                         float[] quadXY, int orientQuadrant) {
            this(x0, y0, x1, y1, kind, confidence, rot90Prob, rot180Prob, angleDeg, aspectFix,
                    illuminationNeed, sharpenNeed, quadXY, orientQuadrant, null, 0f);
        }

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float rot180Prob,
                         float angleDeg, float aspectFix,
                         float illuminationNeed, float sharpenNeed,
                         float[] quadXY, int orientQuadrant,
                         float[] meshXY, float maxMeshCurvature) {
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.kind = kind;
            this.confidence = confidence;
            this.rot90Prob = rot90Prob;
            this.rot180Prob = rot180Prob;
            this.angleDeg = angleDeg;
            this.aspectFix = aspectFix;
            this.illuminationNeed = illuminationNeed;
            this.sharpenNeed = sharpenNeed;
            this.quadXY = quadXY;
            this.orientQuadrant = orientQuadrant;
            this.meshXY = meshXY;
            this.maxMeshCurvature = maxMeshCurvature;
            this.stretchedProb = Math.min(1f,
                    Math.abs((float) Math.log(Math.max(0.25f, aspectFix))) / 0.35f);
        }
    }

    /** Self-describing NHWC Conv2d (native byte[] INT8 SDOT 1x1, FP32 1x1, tap-major depthwise, or standard k x k). */
    public static final class ConvOp {
        public final int inCh;
        public final int outCh;
        public final int kSize;
        public final int stride;
        public final int groups;
        public final int pad;
        public final int act;
        public final float[] w;
        public final byte[] wInt8;
        public final float[] wScale;
        public final float[] b;

        public ConvOp(int inCh, int outCh, int kSize, int stride, int groups,
                      int pad, int act, float[] w, byte[] wInt8, float[] wScale, float[] b) {
            this.inCh = inCh;
            this.outCh = outCh;
            this.kSize = kSize;
            this.stride = stride;
            this.groups = groups;
            this.pad = pad;
            this.act = act;
            this.w = w;
            this.wInt8 = wInt8;
            this.wScale = wScale;
            this.b = b;
        }
    }

    /** MobileNetV3 Inverted-Residual + optional Squeeze-and-Excitation block. */
    public static final class MV3Block {
        public final boolean hasExpand;
        public final boolean hasSe;
        public final boolean residual;
        public final ConvOp pwExpand;
        public final ConvOp dwConv;
        public final ConvOp seFc1;
        public final ConvOp seFc2;
        public final ConvOp pwProject;

        public MV3Block(boolean hasExpand, boolean hasSe, boolean residual,
                        ConvOp pwExpand, ConvOp dwConv, ConvOp seFc1, ConvOp seFc2, ConvOp pwProject) {
            this.hasExpand = hasExpand;
            this.hasSe = hasSe;
            this.residual = residual;
            this.pwExpand = pwExpand;
            this.dwConv = dwConv;
            this.seFc1 = seFc1;
            this.seFc2 = seFc2;
            this.pwProject = pwProject;
        }
    }

    // Stage A: 224x320x4 HWD + 15-block Importance-Pruned MV3-Large + 96-ch Lite-PAN + 6-ch QFL Head
    private final ConvOp sAStem;       // 16 -> 16 ReLU (112x160)
    private final MV3Block[] sABlocks; // 15 blocks
    private final ConvOp lat5;         // 128 -> 96 ReLU (7x10)
    private final ConvOp lat4;         // 96 -> 96 ReLU (14x20)
    private final MV3Block pan4;       // 96 -> 128 -> 96 k=3 ReLU (14x20)
    private final ConvOp lat3;         // 40 -> 96 ReLU (28x40)
    private final MV3Block pan3;       // 96 -> 128 -> 96 k=5 ReLU (28x40)
    private final ConvOp headA;        // 96 -> 6 FP32 (28x40)

    // Stage B: MobileNetV3-Small +12% Crop-Zoom Verifier + Decoupled AABB + 4-Corner Quad + 3x3 Quadratic Mesh
    private final ConvOp sBStem;
    private final MV3Block[] sBBlocks; // 11 blocks (mv3_small.features[1..11])
    private final ConvOp sBLastConv;
    private final ConvOp sBProj;
    private final ConvOp sBFc1;
    private final ConvOp sBHead;       // 384 -> 219 FP32

    private QlLabelNet(ConvOp sAStem, MV3Block[] sABlocks,
                       ConvOp lat5, ConvOp lat4, MV3Block pan4,
                       ConvOp lat3, MV3Block pan3, ConvOp headA,
                       ConvOp sBStem, MV3Block[] sBBlocks, ConvOp sBLastConv,
                       ConvOp sBProj, ConvOp sBFc1, ConvOp sBHead) {
        this.sAStem = sAStem;
        this.sABlocks = sABlocks;
        this.lat5 = lat5;
        this.lat4 = lat4;
        this.pan4 = pan4;
        this.lat3 = lat3;
        this.pan3 = pan3;
        this.headA = headA;
        this.sBStem = sBStem;
        this.sBBlocks = sBBlocks;
        this.sBLastConv = sBLastConv;
        this.sBProj = sBProj;
        this.sBFc1 = sBFc1;
        this.sBHead = sBHead;
    }

    private static ConvOp readConvOp(DataInputStream dis) throws IOException {
        int inCh = dis.readUnsignedShort();
        int outCh = dis.readUnsignedShort();
        int kSize = dis.readUnsignedByte();
        int stride = dis.readUnsignedByte();
        int groups = dis.readUnsignedShort();
        int pad = dis.readUnsignedByte();
        int act = dis.readUnsignedByte();
        int isFp32 = dis.readUnsignedByte();

        // Depthwise k x k: stored in [k * k, ch] tap-major NHWC layout (tiny weights -> float[])
        if (groups == inCh && inCh == outCh && inCh > 1) {
            int k2 = kSize * kSize;
            float[] w = new float[k2 * outCh];
            float[] b = new float[outCh];
            if (isFp32 != 0) {
                readFloats(dis, b, 0, outCh);
                readFloats(dis, w, 0, w.length);
            } else {
                float[] scales = new float[outCh];
                readFloats(dis, scales, 0, outCh);
                readFloats(dis, b, 0, outCh);
                byte[] qBuf = new byte[outCh];
                for (int t = 0; t < k2; t++) {
                    dis.readFully(qBuf);
                    int off = t * outCh;
                    for (int c = 0; c < outCh; c++) {
                        w[off + c] = qBuf[c] * scales[c];
                    }
                }
            }
            return new ConvOp(inCh, outCh, kSize, stride, groups, pad, act, w, null, null, b);
        }

        // Quantized 1x1 pointwise: keep weights directly in compact byte[] wInt8 + float[] wScale for ART SDOT!
        if (kSize == 1 && stride == 1 && pad == 0 && groups == 1 && isFp32 == 0) {
            byte[] wInt8 = new byte[outCh * inCh];
            float[] wScale = new float[outCh];
            float[] b = new float[outCh];
            for (int oc = 0; oc < outCh; oc++) {
                wScale[oc] = dis.readFloat();
                b[oc] = dis.readFloat();
                dis.readFully(wInt8, oc * inCh, inCh);
            }
            return new ConvOp(inCh, outCh, kSize, stride, groups, pad, act, null, wInt8, wScale, b);
        }

        // FP32 1x1 pointwise or standard k x k ([outCh, k * k * inCh])
        int perOut = (inCh / Math.max(1, groups)) * kSize * kSize;
        float[] w = new float[outCh * perOut];
        float[] b = new float[outCh];
        if (isFp32 != 0) {
            for (int oc = 0; oc < outCh; oc++) {
                b[oc] = dis.readFloat();
                readFloats(dis, w, oc * perOut, perOut);
            }
        } else {
            byte[] qBuf = new byte[perOut];
            for (int oc = 0; oc < outCh; oc++) {
                float scale = dis.readFloat();
                b[oc] = dis.readFloat();
                dis.readFully(qBuf);
                int off = oc * perOut;
                for (int i = 0; i < perOut; i++) {
                    w[off + i] = qBuf[i] * scale;
                }
            }
        }
        return new ConvOp(inCh, outCh, kSize, stride, groups, pad, act, w, null, null, b);
    }

    private static void readFloats(DataInputStream dis, float[] dst, int off, int len) throws IOException {
        byte[] raw = new byte[len * 4];
        dis.readFully(raw);
        ByteBuffer.wrap(raw).asFloatBuffer().get(dst, off, len);
    }

    private static MV3Block readMV3Block(DataInputStream dis) throws IOException {
        int flags = dis.readUnsignedByte();
        boolean hasExpand = (flags & 1) != 0;
        boolean hasSe = (flags & 2) != 0;
        boolean residual = (flags & 4) != 0;
        ConvOp pwExpand = hasExpand ? readConvOp(dis) : null;
        ConvOp dwConv = readConvOp(dis);
        ConvOp seFc1 = hasSe ? readConvOp(dis) : null;
        ConvOp seFc2 = hasSe ? readConvOp(dis) : null;
        ConvOp pwProject = readConvOp(dis);
        return new MV3Block(hasExpand, hasSe, residual, pwExpand, dwConv, seFc1, seFc2, pwProject);
    }

    /** Loads a quantized QLN8 (Flat-NHWC ART-SDOT INT8 224x320 + 3x3 Quadratic Mesh) model. */
    public static QlLabelNet load(InputStream in) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        int magic = dis.readInt();
        if (magic != MAGIC_V8) {
            throw new IOException("Invalid QlLabelNet magic: 0x" + Integer.toHexString(magic));
        }
        ConvOp sAStem = readConvOp(dis);
        MV3Block[] sABlocks = new MV3Block[15];
        for (int i = 0; i < 15; i++) sABlocks[i] = readMV3Block(dis);
        ConvOp lat5 = readConvOp(dis);
        ConvOp lat4 = readConvOp(dis);
        MV3Block pan4 = readMV3Block(dis);
        ConvOp lat3 = readConvOp(dis);
        MV3Block pan3 = readMV3Block(dis);
        ConvOp headA = readConvOp(dis);

        ConvOp sBStem = readConvOp(dis);
        MV3Block[] sBBlocks = new MV3Block[11];
        for (int i = 0; i < 11; i++) sBBlocks[i] = readMV3Block(dis);
        ConvOp sBLastConv = readConvOp(dis);
        ConvOp sBProj = readConvOp(dis);
        ConvOp sBFc1 = readConvOp(dis);
        ConvOp sBHead = readConvOp(dis);

        return new QlLabelNet(sAStem, sABlocks, lat5, lat4, pan4, lat3, pan3, headA,
                sBStem, sBBlocks, sBLastConv, sBProj, sBFc1, sBHead);
    }

    /** Lightweight JIT warm-up (runs Stage A + Stage B forward to warm INT8 SDOT & depthwise loops). */
    public void warmup() {
        int[] dummy = new int[64 * 64];
        forwardStageA(extractFeaturesStageA(dummy, 64, 64, 0, 0, 63, 63, false));
        forwardStageB(new float[STAGE_B_IN * STAGE_B_IN * IN_CH]);
    }

    private static int histPct(int[] hist, int total, int pct) {
        int target = Math.max(1, (total * pct + 99) / 100);
        int acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= target) return i;
        }
        return 255;
    }

    /**
     * Fast integer-only 4-channel Stage A feature extractor outputting {@code 320 x 224 x 4} NHWC
     * ([autoLeveledInk, |dCol|, |dRow|, rawLum]). When {@code transpose == true} (landscape pages),
     * samples the sub-window transposed with zero buffer copy, swapping |dx| and |dy| identically.
     */
    public static float[] extractFeaturesStageA(int[] lum, int w, int h,
                                                int wx0, int wy0, int wx1, int wy1, boolean transpose) {
        float[] feat = new float[STAGE_A_H * STAGE_A_W * STAGE_A_CH];
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return feat;
        int rx0 = Math.max(0, Math.min(w - 1, wx0));
        int ry0 = Math.max(0, Math.min(h - 1, wy0));
        int rx1 = Math.max(rx0, Math.min(w - 1, wx1));
        int ry1 = Math.max(ry0, Math.min(h - 1, wy1));
        int rw = rx1 - rx0 + 1;
        int rh = ry1 - ry0 + 1;

        int totalPx = rw * rh;
        int hStep = Math.max(1, totalPx / 8192);
        int[] hist = new int[256];
        int hCount = 0;
        for (int i = 0; i < totalPx; i += hStep) {
            int ly = ry0 + (i / rw);
            int lx = rx0 + (i % rw);
            int v = lum[ly * w + lx];
            if (v < 0) v = 0;
            else if (v > 255) v = 255;
            hist[v]++;
            hCount++;
        }
        int p02 = histPct(hist, hCount, 2);
        int p90 = histPct(hist, hCount, 90);
        int whitePt = Math.max(160, p90 - 4);
        int blackPt = (p90 - p02 >= 50) ? Math.min(110, p02 + 4) : 0;
        int span = Math.max(40, whitePt - blackPt);

        final float inv255 = 1f / 255f;
        if (!transpose) {
            for (int gy = 0; gy < STAGE_A_H; gy++) {
                int y0 = ry0 + (gy * rh) / STAGE_A_H;
                int y1 = Math.max(y0 + 1, ry0 + ((gy + 1) * rh) / STAGE_A_H);
                if (y1 > ry1 + 1) y1 = ry1 + 1;
                int rowBase = gy * STAGE_A_W;
                int sy = Math.max(1, (y1 - y0) / 4);
                for (int gx = 0; gx < STAGE_A_W; gx++) {
                    int x0 = rx0 + (gx * rw) / STAGE_A_W;
                    int x1 = Math.max(x0 + 1, rx0 + ((gx + 1) * rw) / STAGE_A_W);
                    if (x1 > rx1 + 1) x1 = rx1 + 1;
                    int sx = Math.max(1, (x1 - x0) / 4);
                    int sumInk = 0, sumGx = 0, sumGy = 0, sumRaw = 0, count = 0;
                    for (int y = y0; y < y1; y += sy) {
                        int rOff = y * w;
                        int nextY = (y + 1 <= ry1) ? (rOff + w) : rOff;
                        for (int x = x0; x < x1; x += sx) {
                            int rv = lum[rOff + x];
                            if (rv < 0) rv = 0; else if (rv > 255) rv = 255;
                            sumRaw += rv;
                            int v = (rv <= blackPt) ? 0 : (rv >= whitePt ? 255 : ((rv - blackPt) * 255) / span);
                            sumInk += (255 - v);
                            int rvr = (x + 1 <= rx1) ? lum[rOff + x + 1] : rv;
                            if (rvr < 0) rvr = 0; else if (rvr > 255) rvr = 255;
                            int vr = (rvr <= blackPt) ? 0 : (rvr >= whitePt ? 255 : ((rvr - blackPt) * 255) / span);
                            int rvd = lum[nextY + x];
                            if (rvd < 0) rvd = 0; else if (rvd > 255) rvd = 255;
                            int vd = (rvd <= blackPt) ? 0 : (rvd >= whitePt ? 255 : ((rvd - blackPt) * 255) / span);
                            int dx = v - vr;
                            int dy = v - vd;
                            sumGx += (dx >= 0 ? dx : -dx);
                            sumGy += (dy >= 0 ? dy : -dy);
                            count++;
                        }
                    }
                    float inv = inv255 / Math.max(1, count);
                    int base = (rowBase + gx) * STAGE_A_CH;
                    feat[base] = sumInk * inv;
                    feat[base + 1] = Math.min(1f, sumGx * inv * 2.5f);
                    feat[base + 2] = Math.min(1f, sumGy * inv * 2.5f);
                    feat[base + 3] = sumRaw * inv;
                }
            }
        } else {
            // Transposed sampling: gy -> original X [rx0..rx1], gx -> original Y [ry0..ry1]
            // Transposed col-gradient = original |dy|; transposed row-gradient = original |dx|
            for (int gy = 0; gy < STAGE_A_H; gy++) {
                int x0 = rx0 + (gy * rw) / STAGE_A_H;
                int x1 = Math.max(x0 + 1, rx0 + ((gy + 1) * rw) / STAGE_A_H);
                if (x1 > rx1 + 1) x1 = rx1 + 1;
                int rowBase = gy * STAGE_A_W;
                int sx = Math.max(1, (x1 - x0) / 4);
                for (int gx = 0; gx < STAGE_A_W; gx++) {
                    int y0 = ry0 + (gx * rh) / STAGE_A_W;
                    int y1 = Math.max(y0 + 1, ry0 + ((gx + 1) * rh) / STAGE_A_W);
                    if (y1 > ry1 + 1) y1 = ry1 + 1;
                    int sy = Math.max(1, (y1 - y0) / 4);
                    int sumInk = 0, sumGx = 0, sumGy = 0, sumRaw = 0, count = 0;
                    for (int y = y0; y < y1; y += sy) {
                        int rOff = y * w;
                        int nextY = (y + 1 <= ry1) ? (rOff + w) : rOff;
                        for (int x = x0; x < x1; x += sx) {
                            int rv = lum[rOff + x];
                            if (rv < 0) rv = 0; else if (rv > 255) rv = 255;
                            sumRaw += rv;
                            int v = (rv <= blackPt) ? 0 : (rv >= whitePt ? 255 : ((rv - blackPt) * 255) / span);
                            sumInk += (255 - v);
                            int rvr = (x + 1 <= rx1) ? lum[rOff + x + 1] : rv;
                            if (rvr < 0) rvr = 0; else if (rvr > 255) rvr = 255;
                            int vr = (rvr <= blackPt) ? 0 : (rvr >= whitePt ? 255 : ((rvr - blackPt) * 255) / span);
                            int rvd = lum[nextY + x];
                            if (rvd < 0) rvd = 0; else if (rvd > 255) rvd = 255;
                            int vd = (rvd <= blackPt) ? 0 : (rvd >= whitePt ? 255 : ((rvd - blackPt) * 255) / span);
                            int dx = v - vr;
                            int dy = v - vd;
                            sumGx += (dx >= 0 ? dx : -dx);
                            sumGy += (dy >= 0 ? dy : -dy);
                            count++;
                        }
                    }
                    float inv = inv255 / Math.max(1, count);
                    int base = (rowBase + gx) * STAGE_A_CH;
                    feat[base] = sumInk * inv;
                    feat[base + 1] = Math.min(1f, sumGy * inv * 2.5f);
                    feat[base + 2] = Math.min(1f, sumGx * inv * 2.5f);
                    feat[base + 3] = sumRaw * inv;
                }
            }
        }
        return feat;
    }

    /**
     * Extracts {@code outSize x outSize x 8} flat NHWC features directly from sub-window
     * {@code [wx0..wx1, wy0..wy1]} for Stage B crop-zoom verification, aspect & restoration.
     */
    public static float[] extractFeaturesWindow(int[] lum, int w, int h,
                                                int wx0, int wy0, int wx1, int wy1, int outSize) {
        float[] feat = new float[outSize * outSize * IN_CH];
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h || outSize <= 0) return feat;
        int rx0 = Math.max(0, Math.min(w - 1, wx0));
        int ry0 = Math.max(0, Math.min(h - 1, wy0));
        int rx1 = Math.max(rx0, Math.min(w - 1, wx1));
        int ry1 = Math.max(ry0, Math.min(h - 1, wy1));
        int rw = rx1 - rx0 + 1;
        int rh = ry1 - ry0 + 1;

        int totalPx = rw * rh;
        int hStep = Math.max(1, totalPx / 8192);
        int[] hist = new int[256];
        int hCount = 0;
        for (int i = 0; i < totalPx; i += hStep) {
            int ly = ry0 + (i / rw);
            int lx = rx0 + (i % rw);
            int v = lum[ly * w + lx];
            if (v < 0) v = 0;
            else if (v > 255) v = 255;
            hist[v]++;
            hCount++;
        }
        int p02 = histPct(hist, hCount, 2);
        int p90 = histPct(hist, hCount, 90);
        int whitePt = Math.max(160, p90 - 4);
        int blackPt = (p90 - p02 >= 50) ? Math.min(110, p02 + 4) : 0;
        int span = Math.max(40, whitePt - blackPt);

        final float inv255 = 1f / 255f;

        for (int gy = 0; gy < outSize; gy++) {
            int y0 = ry0 + (gy * rh) / outSize;
            int y1 = Math.max(y0 + 1, ry0 + ((gy + 1) * rh) / outSize);
            if (y1 > ry1 + 1) y1 = ry1 + 1;
            int rowBase = gy * outSize;
            for (int gx = 0; gx < outSize; gx++) {
                int x0 = rx0 + (gx * rw) / outSize;
                int x1 = Math.max(x0 + 1, rx0 + ((gx + 1) * rw) / outSize);
                if (x1 > rx1 + 1) x1 = rx1 + 1;
                int sumInk = 0;
                int sumGx = 0;
                int sumGy = 0;
                int sumLap = 0;
                int sumRaw = 0;
                long sumRawSq = 0L;
                int minV = 255;
                int count = 0;
                int sy = Math.max(1, (y1 - y0) / 8);
                int sx = Math.max(1, (x1 - x0) / 8);
                for (int y = y0; y < y1; y += sy) {
                    int rOff = y * w;
                    int nextY = (y + 1 <= ry1) ? (rOff + w) : rOff;
                    for (int x = x0; x < x1; x += sx) {
                        int rv = lum[rOff + x];
                        if (rv < 0) rv = 0;
                        else if (rv > 255) rv = 255;
                        sumRaw += rv;
                        sumRawSq += (long) rv * rv;
                        int v = (rv <= blackPt) ? 0 : (rv >= whitePt ? 255 : ((rv - blackPt) * 255) / span);
                        if (v < minV) minV = v;
                        sumInk += (255 - v);
                        int rvr = (x + 1 <= rx1) ? lum[rOff + x + 1] : rv;
                        if (rvr < 0) rvr = 0;
                        else if (rvr > 255) rvr = 255;
                        int vr = (rvr <= blackPt) ? 0 : (rvr >= whitePt ? 255 : ((rvr - blackPt) * 255) / span);
                        int rvd = lum[nextY + x];
                        if (rvd < 0) rvd = 0;
                        else if (rvd > 255) rvd = 255;
                        int vd = (rvd <= blackPt) ? 0 : (rvd >= whitePt ? 255 : ((rvd - blackPt) * 255) / span);
                        int dx = v - vr;
                        int dy = v - vd;
                        int lap = dx + dy;
                        sumGx += (dx >= 0 ? dx : -dx);
                        sumGy += (dy >= 0 ? dy : -dy);
                        sumLap += (lap >= 0 ? lap : -lap);
                        count++;
                    }
                }
                int denom = Math.max(1, count);
                float inv = inv255 / denom;
                float meanRaw = sumRaw / (float) denom;
                float varRaw = (sumRawSq / (float) denom) - meanRaw * meanRaw;
                float stdRaw = varRaw > 0f ? (float) Math.sqrt(varRaw) : 0f;
                int base = (rowBase + gx) * IN_CH;
                feat[base] = sumInk * inv;
                feat[base + 1] = Math.min(1f, sumGx * inv * 2.5f);
                feat[base + 2] = Math.min(1f, sumGy * inv * 2.5f);
                feat[base + 3] = (255 - minV) * inv255;
                feat[base + 4] = meanRaw * inv255;
                feat[base + 5] = Math.min(1f, stdRaw / 96f);
                feat[base + 6] = 0.5f + 0.5f * ((sumGx - sumGy) / (float) (sumGx + sumGy + 16 * denom));
                feat[base + 7] = Math.min(1f, sumLap * inv * 2.0f);
            }
        }
        return feat;
    }

    private interface RangeTask {
        void run(int start, int end);
    }

    /** Dynamic AtomicInteger work-stealing across <= 4 fast cores to prevent ARM big.LITTLE stalls. */
    private static void parallelForDynamic(final int count, final int grain, final RangeTask task) {
        if (POOL == null || count <= grain * 2) {
            task.run(0, count);
            return;
        }
        final int nWorkers = Math.min(WORKERS, (count + grain - 1) / grain);
        if (nWorkers <= 1) {
            task.run(0, count);
            return;
        }
        final AtomicInteger next = new AtomicInteger(0);
        final CountDownLatch latch = new CountDownLatch(nWorkers - 1);
        for (int t = 1; t < nWorkers; t++) {
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        while (true) {
                            int s = next.getAndAdd(grain);
                            if (s >= count) break;
                            int e = s + grain;
                            if (e > count) e = count;
                            task.run(s, e);
                        }
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        while (true) {
            int s = next.getAndAdd(grain);
            if (s >= count) break;
            int e = s + grain;
            if (e > count) e = count;
            task.run(s, e);
        }
        try {
            latch.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void applyAct(float[] buf, int off, int len, int act) {
        if (act == ACT_RELU) {
            for (int i = off; i < off + len; i++) {
                if (buf[i] < 0f) buf[i] = 0f;
            }
        } else if (act == ACT_HSWISH) {
            final float inv6 = 1f / 6f;
            for (int i = off; i < off + len; i++) {
                float v = buf[i];
                if (v <= -3f) buf[i] = 0f;
                else if (v < 3f) buf[i] = v * (v + 3f) * inv6;
            }
        }
    }

    /** Multi-core NHWC ConvOp forward (native byte[] INT8 SDOT 1x1, FP32 1x1, tap-major DW, or standard k x k). */
    public static float[] forwardConv(final ConvOp l, final float[] in, final int inH, final int inW) {
        return forwardConvInto(l, in, inH, inW, null);
    }

    private static float[] forwardConvInto(final ConvOp l, final float[] in, final int inH, final int inW,
                                           final float[] outBuf) {
        final int outH = (inH + 2 * l.pad - l.kSize) / l.stride + 1;
        final int outW = (inW + 2 * l.pad - l.kSize) / l.stride + 1;
        final int outPlane = outH * outW;
        final int inCh = l.inCh;
        final int outCh = l.outCh;
        final int outLen = outPlane * outCh;
        final float[] out = (outBuf != null && outBuf.length >= outLen) ? outBuf : new float[outLen];
        final float[] b = l.b;
        final int k = l.kSize;

        // Fast path 1a: Quantized 1x1 pointwise on native byte[] weights & dynamic byte[] activations (ART SDOT)
        if (k == 1 && l.stride == 1 && l.pad == 0 && l.groups == 1 && l.wInt8 != null) {
            final byte[] wq = l.wInt8;
            final float[] ws = l.wScale;
            final int act = l.act;
            final boolean doParallel = outPlane >= 512 && (long) outCh * inCh * outPlane >= 131072L;
            RangeTask pwInt8Task = new RangeTask() {
                @Override
                public void run(int pixStart, int pixEnd) {
                    final float inv6 = 1f / 6f;
                    final byte[] xq = new byte[inCh];
                    for (int pix = pixStart; pix < pixEnd; pix++) {
                        int iBase = pix * inCh;
                        int oBase = pix * outCh;
                        float maxAbs = 0f;
                        for (int ic = 0; ic < inCh; ic++) {
                            float av = in[iBase + ic];
                            if (av < 0f) av = -av;
                            if (av > maxAbs) maxAbs = av;
                        }
                        if (maxAbs <= 1e-8f) {
                            for (int oc = 0; oc < outCh; oc++) {
                                float v = b[oc];
                                if (act == ACT_RELU) {
                                    if (v < 0f) v = 0f;
                                } else if (act == ACT_HSWISH) {
                                    v = (v <= -3f) ? 0f : (v < 3f ? v * (v + 3f) * inv6 : v);
                                }
                                out[oBase + oc] = v;
                            }
                            continue;
                        }
                        float xs = maxAbs * (1f / 127f);
                        float inv = 127f / maxAbs;
                        for (int ic = 0; ic < inCh; ic++) {
                            int q = Math.round(in[iBase + ic] * inv);
                            if (q > 127) q = 127;
                            else if (q < -127) q = -127;
                            xq[ic] = (byte) q;
                        }
                        for (int oc = 0; oc < outCh; oc++) {
                            int wBase = oc * inCh;
                            int acc = 0;
                            for (int ic = 0; ic < inCh; ic++) {
                                acc += xq[ic] * wq[wBase + ic];
                            }
                            float v = b[oc] + acc * (xs * ws[oc]);
                            if (act == ACT_RELU) {
                                if (v < 0f) v = 0f;
                            } else if (act == ACT_HSWISH) {
                                v = (v <= -3f) ? 0f : (v < 3f ? v * (v + 3f) * inv6 : v);
                            }
                            out[oBase + oc] = v;
                        }
                    }
                }
            };
            if (doParallel) parallelForDynamic(outPlane, 64, pwInt8Task);
            else pwInt8Task.run(0, outPlane);
            return out;
        }

        final float[] w = l.w;

        // Fast path 1b: FP32 1x1 pointwise (small SE gates, headA 96->6, sBHead 384->219)
        if (k == 1 && l.stride == 1 && l.pad == 0 && l.groups == 1) {
            final int act = l.act;
            final boolean doParallel = outPlane >= 512 && (long) outCh * inCh * outPlane >= 131072L;
            RangeTask pwFp32Task = new RangeTask() {
                @Override
                public void run(int pixStart, int pixEnd) {
                    final float inv6 = 1f / 6f;
                    for (int pix = pixStart; pix < pixEnd; pix++) {
                        int iBase = pix * inCh;
                        int oBase = pix * outCh;
                        for (int oc = 0; oc < outCh; oc++) {
                            int wBase = oc * inCh;
                            float acc = b[oc];
                            for (int ic = 0; ic < inCh; ic++) {
                                acc += in[iBase + ic] * w[wBase + ic];
                            }
                            if (act == ACT_RELU) {
                                if (acc < 0f) acc = 0f;
                            } else if (act == ACT_HSWISH) {
                                acc = (acc <= -3f) ? 0f : (acc < 3f ? acc * (acc + 3f) * inv6 : acc);
                            }
                            out[oBase + oc] = acc;
                        }
                    }
                }
            };
            if (doParallel) parallelForDynamic(outPlane, 64, pwFp32Task);
            else pwFp32Task.run(0, outPlane);
            return out;
        }

        // Fast path 2: Depthwise k x k in NHWC (weights [k * k, ch], unit-stride vector FMA across ch)
        if (l.groups == inCh && inCh == outCh && inCh > 1) {
            final int ch = outCh;
            final boolean doParallel = outPlane >= 512 && (long) ch * outPlane * k * k >= 131072L;
            RangeTask dwTask = new RangeTask() {
                @Override
                public void run(int oyStart, int oyEnd) {
                    for (int oy = oyStart; oy < oyEnd; oy++) {
                        int oRowBase = oy * outW * ch;
                        for (int ox = 0; ox < outW; ox++) {
                            System.arraycopy(b, 0, out, oRowBase + ox * ch, ch);
                        }
                        for (int ky = 0; ky < k; ky++) {
                            int iy = oy * l.stride + ky - l.pad;
                            if (iy < 0 || iy >= inH) continue;
                            int iRowBase = iy * inW * ch;
                            for (int kx = 0; kx < k; kx++) {
                                int dx = kx - l.pad;
                                int tapBase = (ky * k + kx) * ch;
                                int oxMin = 0;
                                while (oxMin < outW && oxMin * l.stride + dx < 0) oxMin++;
                                int oxMax = outW;
                                while (oxMax > oxMin && (oxMax - 1) * l.stride + dx >= inW) oxMax--;
                                for (int ox = oxMin; ox < oxMax; ox++) {
                                    int oPix = oRowBase + ox * ch;
                                    int iPix = iRowBase + (ox * l.stride + dx) * ch;
                                    for (int c = 0; c < ch; c++) {
                                        out[oPix + c] += in[iPix + c] * w[tapBase + c];
                                    }
                                }
                            }
                        }
                        if (l.act != ACT_NONE) {
                            applyAct(out, oRowBase, outW * ch, l.act);
                        }
                    }
                }
            };
            if (doParallel) parallelForDynamic(outH, 4, dwTask);
            else dwTask.run(0, outH);
            return out;
        }

        // Standard k x k conv in NHWC (used only by Stage B 3x3 stem)
        final int perOut = k * k * inCh;
        final int kInCh = k * inCh;
        final boolean doParallel = outPlane >= 512 && (long) outCh * perOut * outPlane >= 131072L;
        RangeTask stdTask = new RangeTask() {
            @Override
            public void run(int oyStart, int oyEnd) {
                for (int oy = oyStart; oy < oyEnd; oy++) {
                    for (int ox = 0; ox < outW; ox++) {
                        int oPix = (oy * outW + ox) * outCh;
                        int ix0 = ox * l.stride - l.pad;
                        boolean fullRowX = (ix0 >= 0 && ix0 + k <= inW);
                        for (int oc = 0; oc < outCh; oc++) {
                            float acc = b[oc];
                            int wOut = oc * perOut;
                            for (int ky = 0; ky < k; ky++) {
                                int iy = oy * l.stride + ky - l.pad;
                                if (iy < 0 || iy >= inH) continue;
                                int wRow = wOut + ky * kInCh;
                                if (fullRowX) {
                                    int iStart = (iy * inW + ix0) * inCh;
                                    for (int j = 0; j < kInCh; j++) {
                                        acc += in[iStart + j] * w[wRow + j];
                                    }
                                } else {
                                    for (int kx = 0; kx < k; kx++) {
                                        int ix = ix0 + kx;
                                        if (ix < 0 || ix >= inW) continue;
                                        int iPix = (iy * inW + ix) * inCh;
                                        int wTap = wRow + kx * inCh;
                                        for (int ic = 0; ic < inCh; ic++) {
                                            acc += in[iPix + ic] * w[wTap + ic];
                                        }
                                    }
                                }
                            }
                            out[oPix + oc] = acc;
                        }
                        if (l.act != ACT_NONE) {
                            applyAct(out, oPix, outCh, l.act);
                        }
                    }
                }
            }
        };
        if (doParallel) parallelForDynamic(outH, 4, stdTask);
        else stdTask.run(0, outH);
        return out;
    }

    private static float[] forwardMV3(MV3Block blk, float[] in, int inH, int inW, float[] outBuf) {
        float[] x;
        if (blk.hasExpand) {
            int expLen = inH * inW * blk.pwExpand.outCh;
            x = forwardConvInto(blk.pwExpand, in, inH, inW, acquireScratch(0, expLen));
        } else {
            x = in;
        }
        int outH = (inH + 2 * blk.dwConv.pad - blk.dwConv.kSize) / blk.dwConv.stride + 1;
        int outW = (inW + 2 * blk.dwConv.pad - blk.dwConv.kSize) / blk.dwConv.stride + 1;
        int dwLen = outH * outW * blk.dwConv.outCh;
        x = forwardConvInto(blk.dwConv, x, inH, inW, acquireScratch(1, dwLen));
        if (blk.hasSe) {
            int ch = blk.dwConv.outCh;
            int plane = outH * outW;
            float invP = 1f / plane;
            float[] gap = new float[ch];
            for (int p = 0; p < plane; p++) {
                int pBase = p * ch;
                for (int c = 0; c < ch; c++) gap[c] += x[pBase + c];
            }
            for (int c = 0; c < ch; c++) gap[c] *= invP;
            float[] se = forwardConv(blk.seFc1, gap, 1, 1);
            se = forwardConv(blk.seFc2, se, 1, 1);
            final float inv6 = 1f / 6f;
            float[] gate = new float[ch];
            for (int c = 0; c < ch; c++) {
                float v = se[c];
                gate[c] = (v <= -3f) ? 0f : (v >= 3f ? 1f : (v + 3f) * inv6);
            }
            for (int p = 0; p < plane; p++) {
                int pBase = p * ch;
                for (int c = 0; c < ch; c++) x[pBase + c] *= gate[c];
            }
        }
        int outLen = outH * outW * blk.pwProject.outCh;
        float[] out = forwardConvInto(blk.pwProject, x, outH, outW, outBuf);
        if (blk.residual) {
            for (int i = 0; i < outLen; i++) out[i] += in[i];
        }
        return out;
    }

    private static float[] upsample2xAdd(float[] low, int lowH, int lowW, int ch, float[] high) {
        int hiH = lowH * 2;
        int hiW = lowW * 2;
        float[] out = new float[hiH * hiW * ch];
        for (int y = 0; y < lowH; y++) {
            int hiY0 = y * 2;
            int hiY1 = hiY0 + 1;
            for (int x = 0; x < lowW; x++) {
                int loBase = (y * lowW + x) * ch;
                int h00 = (hiY0 * hiW + x * 2) * ch;
                int h01 = h00 + ch;
                int h10 = (hiY1 * hiW + x * 2) * ch;
                int h11 = h10 + ch;
                for (int c = 0; c < ch; c++) {
                    float v = low[loBase + c];
                    out[h00 + c] = v + high[h00 + c];
                    out[h01 + c] = v + high[h01 + c];
                    out[h10 + c] = v + high[h10 + c];
                    out[h11 + c] = v + high[h11 + c];
                }
            }
        }
        return out;
    }

    /** Runs Stage A (224x320x4 HWD + 15-blk Pruned MV3-Large + 96-ch PAN + 6-ch QFL Head) -> 28x40x6 NHWC logits. */
    public float[] forwardStageA(float[] featA) {
        // Lossless 2x2 Haar Wavelet Downsampling across all 4 channels -> 160x112x16 NHWC
        final int halfH = STAGE_A_H / 2; // 160
        final int halfW = STAGE_A_W / 2; // 112
        float[] hwd = acquireScratch(0, halfH * halfW * 16);
        for (int y = 0; y < halfH; y++) {
            int r0 = (2 * y) * STAGE_A_W;
            int r1 = r0 + STAGE_A_W;
            for (int x = 0; x < halfW; x++) {
                int i00 = (r0 + 2 * x) * STAGE_A_CH;
                int i01 = i00 + STAGE_A_CH;
                int i10 = (r1 + 2 * x) * STAGE_A_CH;
                int i11 = i10 + STAGE_A_CH;
                int o = (y * halfW + x) * 16;
                for (int c = 0; c < STAGE_A_CH; c++) {
                    float a = featA[i00 + c];
                    float b = featA[i01 + c];
                    float cc = featA[i10 + c];
                    float d = featA[i11 + c];
                    int oc = o + c * 4;
                    hwd[oc] = 0.25f * (a + b + cc + d);
                    hwd[oc + 1] = 0.25f * (a + b - cc - d);
                    hwd[oc + 2] = 0.25f * (a - b + cc - d);
                    hwd[oc + 3] = 0.25f * (a - b - cc + d);
                }
            }
        }
        int curH = halfH; // 160
        int curW = halfW; // 112
        float[] x = forwardConvInto(sAStem, hwd, curH, curW, acquireScratch(2, curH * curW * 16));
        int ppSlot = 3; // x currently lives in slot 2
        float[] c3 = null, c4 = null, c5 = null;
        for (int i = 0; i < sABlocks.length; i++) {
            MV3Block b = sABlocks[i];
            int nextH = (curH + 2 * b.dwConv.pad - b.dwConv.kSize) / b.dwConv.stride + 1;
            int nextW = (curW + 2 * b.dwConv.pad - b.dwConv.kSize) / b.dwConv.stride + 1;
            boolean keepTap = (i == 5 || i == 11 || i == 14);
            float[] dst = keepTap ? null : acquireScratch(ppSlot, nextH * nextW * b.pwProject.outCh);
            x = forwardMV3(b, x, curH, curW, dst);
            curH = nextH;
            curW = nextW;
            if (i == 5) c3 = x;       // 40x28x40
            else if (i == 11) c4 = x; // 20x14x96
            else if (i == 14) c5 = x; // 10x7x128
            else ppSlot = (ppSlot == 2) ? 3 : 2;
        }
        float[] l5 = forwardConv(lat5, c5, 10, 7);       // 10x7x96
        float[] l4 = forwardConv(lat4, c4, 20, 14);      // 20x14x96
        float[] p4 = forwardMV3(pan4, upsample2xAdd(l5, 10, 7, 96, l4), 20, 14, null); // 20x14x96
        float[] l3 = forwardConv(lat3, c3, 40, 28);      // 40x28x96
        float[] p3In = upsample2xAdd(p4, 20, 14, 96, l3); // 40x28x96
        float[] p3 = forwardMV3(pan3, p3In, GRID_H, GRID_W, acquireScratch(2, GRID_H * GRID_W * 96));
        return forwardConv(headA, p3, GRID_H, GRID_W);   // 40x28x6 FP32 NHWC
    }

    /** Runs Stage B (MobileNetV3-Small Crop-Zoom Refiner) on 160x160x8 NHWC input -> 219 FP32 logits. */
    public float[] forwardStageB(float[] feat160) {
        int cur = 80;
        float[] x = forwardConvInto(sBStem, feat160, 160, 160, acquireScratch(2, cur * cur * 16));
        int ppSlot = 3;
        for (int i = 0; i < sBBlocks.length; i++) {
            MV3Block b = sBBlocks[i];
            int nextCur = (cur + 2 * b.dwConv.pad - b.dwConv.kSize) / b.dwConv.stride + 1;
            x = forwardMV3(b, x, cur, cur, acquireScratch(ppSlot, nextCur * nextCur * b.pwProject.outCh));
            cur = nextCur;
            ppSlot = (ppSlot == 2) ? 3 : 2;
        }
        x = forwardConvInto(sBLastConv, x, cur, cur, acquireScratch(ppSlot, cur * cur * sBLastConv.outCh));
        ppSlot = (ppSlot == 2) ? 3 : 2;
        x = forwardConvInto(sBProj, x, cur, cur, acquireScratch(ppSlot, cur * cur * sBProj.outCh));
        ppSlot = (ppSlot == 2) ? 3 : 2;
        x = forwardConvInto(sBFc1, x, 1, 1, acquireScratch(ppSlot, sBFc1.outCh));
        return forwardConv(sBHead, x, 1, 1); // 219 FP32 logits
    }

    public static float sigmoid(float z) {
        if (z > 16f) return 1f;
        if (z < -16f) return 0f;
        return 1f / (1f + (float) Math.exp(-z));
    }

    /** Decodes 16 contiguous uniform DFL logits in [0..1] via peak +/- 2 windowed soft-argmax. */
    private static float decodeDfl16(float[] logits, int base) {
        int peak = 0;
        float maxV = logits[base];
        for (int b = 1; b < DFL_BINS; b++) {
            float v = logits[base + b];
            if (v > maxV) {
                maxV = v;
                peak = b;
            }
        }
        int b0 = Math.max(0, peak - 2);
        int b1 = Math.min(DFL_BINS - 1, peak + 2);
        float sumExp = 0f;
        float weighted = 0f;
        for (int b = b0; b <= b1; b++) {
            float e = (float) Math.exp(logits[base + b] - maxV);
            sumExp += e;
            weighted += e * b;
        }
        return (weighted / Math.max(1e-7f, sumExp)) / (DFL_BINS - 1);
    }

    private void collectStageAProposals(int[] lum, int w, int h, int wx0, int wy0, int wx1, int wy1,
                                        float preThr, ArrayList<Detection> raw) {
        int rw = wx1 - wx0 + 1;
        int rh = wy1 - wy0 + 1;
        boolean transpose = (rw > rh);
        float[] featA = extractFeaturesStageA(lum, w, h, wx0, wy0, wx1, wy1, transpose);
        float[] logitsA = forwardStageA(featA);

        for (int gy = 0; gy < GRID_H; gy++) {
            float cy = (gy + 0.5f) / GRID_H;
            for (int gx = 0; gx < GRID_W; gx++) {
                float cx = (gx + 0.5f) / GRID_W;
                int base = (gy * GRID_W + gx) * 6;
                float pShip = sigmoid(logitsA[base]);
                float pSlip = sigmoid(logitsA[base + 1]);
                int kind = (pShip >= pSlip) ? KIND_SHIPPING : KIND_SLIP;
                float score = Math.max(pShip, pSlip);
                if (score < preThr) continue;

                float dl = sigmoid(logitsA[base + 2]);
                float dt = sigmoid(logitsA[base + 3]);
                float dr = sigmoid(logitsA[base + 4]);
                float db = sigmoid(logitsA[base + 5]);

                float nx0 = Math.max(0f, cx - dl);
                float ny0 = Math.max(0f, cy - dt);
                float nx1 = Math.min(1f, cx + dr);
                float ny1 = Math.min(1f, cy + db);

                int x0, y0, x1, y1;
                if (!transpose) {
                    x0 = Math.max(0, Math.min(w - 2, wx0 + Math.round(nx0 * rw)));
                    y0 = Math.max(0, Math.min(h - 2, wy0 + Math.round(ny0 * rh)));
                    x1 = Math.max(x0 + 1, Math.min(w - 1, wx0 + Math.round(nx1 * rw)));
                    y1 = Math.max(y0 + 1, Math.min(h - 1, wy0 + Math.round(ny1 * rh)));
                } else {
                    x0 = Math.max(0, Math.min(w - 2, wx0 + Math.round(ny0 * rw)));
                    y0 = Math.max(0, Math.min(h - 2, wy0 + Math.round(nx0 * rh)));
                    x1 = Math.max(x0 + 1, Math.min(w - 1, wx0 + Math.round(ny1 * rw)));
                    y1 = Math.max(y0 + 1, Math.min(h - 1, wy0 + Math.round(nx1 * rh)));
                }
                int bw = x1 - x0 + 1;
                int bh = y1 - y0 + 1;
                if (bw < rw / 12 || bh < rh / 14) continue;
                raw.add(new Detection(x0, y0, x1, y1, kind, score, 0f, 0f));
            }
        }
    }

    private static float[] decodeStageBAabb(float[] bOut, int zx0, int zy0, int zw, int zh, int w, int h) {
        float rx0 = -0.06f + 1.12f * decodeDfl16(bOut, 1);
        float ry0 = -0.06f + 1.12f * decodeDfl16(bOut, 17);
        float rx1 = -0.06f + 1.12f * decodeDfl16(bOut, 33);
        float ry1 = -0.06f + 1.12f * decodeDfl16(bOut, 49);
        float bx0 = Math.max(0f, Math.min(w - 2f, zx0 + rx0 * zw));
        float by0 = Math.max(0f, Math.min(h - 2f, zy0 + ry0 * zh));
        float bx1 = Math.max(bx0 + 1f, Math.min(w - 1f, zx0 + rx1 * zw));
        float by1 = Math.max(by0 + 1f, Math.min(h - 1f, zy0 + ry1 * zh));
        return new float[]{bx0, by0, bx1, by1};
    }

    private static float[] decodeStageBQuad(float[] bOut, int zx0, int zy0, int zw, int zh, int w, int h) {
        float[] quad = new float[8];
        for (int ci = 0; ci < 4; ci++) {
            float rx = -0.06f + 1.12f * decodeDfl16(bOut, 65 + ci * 32);
            float ry = -0.06f + 1.12f * decodeDfl16(bOut, 65 + ci * 32 + 16);
            quad[ci * 2] = Math.max(0f, Math.min(w - 1f, zx0 + rx * zw));
            quad[ci * 2 + 1] = Math.max(0f, Math.min(h - 1f, zy0 + ry * zh));
        }
        return quad;
    }

    /**
     * Decodes Stage B's regularized 3x3 quadratic displacement grid ([201..218], 18 DoF) and
     * smoothly evaluates it onto the 9x9 backward meshXY (162 floats) using quadratic Lagrange basis.
     */
    private static float[] decodeStageBMesh(float[] bOut, float[] quad, int fx0, int fy0, int fx1, int fy1,
                                            int zw, int zh, int w, int h, float[] outMaxCurv) {
        float maxCurv = 0f;
        float[] cDu = new float[MESH_CTRL * MESH_CTRL];
        float[] cDv = new float[MESH_CTRL * MESH_CTRL];
        for (int i = 0; i < MESH_CTRL * MESH_CTRL; i++) {
            float du = 0.12f * (float) Math.tanh(bOut[201 + i * 2]);
            float dv = 0.12f * (float) Math.tanh(bOut[201 + i * 2 + 1]);
            cDu[i] = du;
            cDv[i] = dv;
            float mag = (float) Math.hypot(du, dv);
            if (mag > maxCurv) maxCurv = mag;
        }
        outMaxCurv[0] = maxCurv;
        if (maxCurv < 0.020f || quad == null || quad.length < 8) return null;

        float qx0 = Math.min(Math.min(quad[0], quad[2]), Math.min(quad[4], quad[6]));
        float qy0 = Math.min(Math.min(quad[1], quad[3]), Math.min(quad[5], quad[7]));
        float qx1 = Math.max(Math.max(quad[0], quad[2]), Math.max(quad[4], quad[6]));
        float qy1 = Math.max(Math.max(quad[1], quad[3]), Math.max(quad[5], quad[7]));
        float qIou = BrotherRaster.boxIou(Math.round(qx0), Math.round(qy0), Math.round(qx1), Math.round(qy1),
                fx0, fy0, fx1, fy1);
        if (qIou < 0.68f) return null;

        double[] H = BrotherRaster.solveHomography3x3(quad, MESH_GRID, MESH_GRID);
        if (H == null) return null;

        float[] mesh = new float[MESH_GRID * MESH_GRID * 2];
        for (int gy = 0; gy < MESH_GRID; gy++) {
            float ty = gy / (float) (MESH_GRID - 1);
            float wy0 = (1f - ty) * (1f - 2f * ty);
            float wy1 = 4f * ty * (1f - ty);
            float wy2 = ty * (2f * ty - 1f);
            for (int gx = 0; gx < MESH_GRID; gx++) {
                double dn = H[6] * gx + H[7] * gy + H[8];
                if (Math.abs(dn) < 1e-9) return null;
                double bx = (H[0] * gx + H[1] * gy + H[2]) / dn;
                double by = (H[3] * gx + H[4] * gy + H[5]) / dn;
                float tx = gx / (float) (MESH_GRID - 1);
                float wx0 = (1f - tx) * (1f - 2f * tx);
                float wx1 = 4f * tx * (1f - tx);
                float wx2 = tx * (2f * tx - 1f);
                float du = wy0 * (wx0 * cDu[0] + wx1 * cDu[1] + wx2 * cDu[2])
                         + wy1 * (wx0 * cDu[3] + wx1 * cDu[4] + wx2 * cDu[5])
                         + wy2 * (wx0 * cDu[6] + wx1 * cDu[7] + wx2 * cDu[8]);
                float dv = wy0 * (wx0 * cDv[0] + wx1 * cDv[1] + wx2 * cDv[2])
                         + wy1 * (wx0 * cDv[3] + wx1 * cDv[4] + wx2 * cDv[5])
                         + wy2 * (wx0 * cDv[6] + wx1 * cDv[7] + wx2 * cDv[8]);
                int idx = (gy * MESH_GRID + gx) * 2;
                float mx = (float) (bx + du * zw);
                float my = (float) (by + dv * zh);
                mesh[idx] = Math.max(0f, Math.min(w - 1f, mx));
                mesh[idx + 1] = Math.max(0f, Math.min(h - 1f, my));
            }
        }
        return mesh;
    }

    private static void decodeOrient4(float[] bOut, float[] outProbs, int[] outQuadrant) {
        float m = bOut[193];
        for (int i = 1; i < 4; i++) {
            if (bOut[193 + i] > m) m = bOut[193 + i];
        }
        float sum = 0f;
        int best = 0;
        float bestP = -1f;
        for (int i = 0; i < 4; i++) {
            float e = (float) Math.exp(bOut[193 + i] - m);
            outProbs[i] = e;
            sum += e;
        }
        float inv = 1f / Math.max(1e-7f, sum);
        for (int i = 0; i < 4; i++) {
            outProbs[i] *= inv;
            if (outProbs[i] > bestP) {
                bestP = outProbs[i];
                best = i;
            }
        }
        outQuadrant[0] = best;
    }

    /** Two-stage QLN8 prediction: 224x320 ART-SDOT Stage A -> 160x160 +12% Stage B refiner. */
    public List<Detection> predict(int[] lum, int w, int h, float confThr) {
        ArrayList<Detection> out = new ArrayList<>();
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return out;

        // ---- Stage A: 224x320x4 Portrait / Auto-Transposed Proposals (+ tiling for >2.15:1 ultra-tall pages) ----
        final float preThr = confThr * 0.65f;
        ArrayList<Detection> raw = new ArrayList<>();
        collectStageAProposals(lum, w, h, 0, 0, w - 1, h - 1, preThr, raw);
        if (h * 100L > w * 215L && h >= 700) {
            collectStageAProposals(lum, w, h, 0, 0, w - 1, (h * 62) / 100, preThr, raw);
            collectStageAProposals(lum, w, h, 0, (h * 38) / 100, w - 1, h - 1, preThr, raw);
        }
        if (raw.isEmpty()) return out;

        // Weighted Box Fusion (IoU >= 0.38) -> top <= 4 proposals for Stage B
        Collections.sort(raw, new Comparator<Detection>() {
            @Override
            public int compare(Detection a, Detection b) {
                return Float.compare(b.confidence, a.confidence);
            }
        });
        boolean[] used = new boolean[raw.size()];
        ArrayList<Detection> proposals = new ArrayList<>();
        for (int i = 0; i < raw.size() && proposals.size() < 4; i++) {
            if (used[i]) continue;
            Detection seed = raw.get(i);
            used[i] = true;
            float wSum = seed.confidence * seed.confidence;
            float sx0 = seed.x0 * wSum, sy0 = seed.y0 * wSum;
            float sx1 = seed.x1 * wSum, sy1 = seed.y1 * wSum;
            int support = 1;
            for (int j = i + 1; j < raw.size(); j++) {
                if (used[j]) continue;
                Detection o = raw.get(j);
                float iou = BrotherRaster.boxIou(seed.x0, seed.y0, seed.x1, seed.y1, o.x0, o.y0, o.x1, o.y1);
                if (iou >= 0.38f) {
                    used[j] = true;
                    support++;
                    float wj = o.confidence * o.confidence;
                    wSum += wj;
                    sx0 += o.x0 * wj;
                    sy0 += o.y0 * wj;
                    sx1 += o.x1 * wj;
                    sy1 += o.y1 * wj;
                }
            }
            if (support >= 2 || seed.confidence >= 0.65f) {
                float invW = 1f / Math.max(1e-8f, wSum);
                int px0 = Math.max(0, Math.min(w - 2, Math.round(sx0 * invW)));
                int py0 = Math.max(0, Math.min(h - 2, Math.round(sy0 * invW)));
                int px1 = Math.max(px0 + 1, Math.min(w - 1, Math.round(sx1 * invW)));
                int py1 = Math.max(py0 + 1, Math.min(h - 1, Math.round(sy1 * invW)));
                proposals.add(new Detection(px0, py0, px1, py1, seed.kind, seed.confidence, 0f, 0f));
            }
        }

        // ---- Stage B: 160x160x8 +12% Context Crop-Zoom Verifier, Decoupled AABB, 4-Corner Quad & 3x3 Mesh ----
        ArrayList<Detection> kept = new ArrayList<>();
        float[] oProbs = new float[4];
        int[] oQuad = new int[1];
        float[] maxCurvArr = new float[1];
        for (Detection p : proposals) {
            int pw = p.x1 - p.x0 + 1;
            int ph = p.y1 - p.y0 + 1;
            int padX = Math.max(8, Math.round(pw * 0.12f));
            int padY = Math.max(8, Math.round(ph * 0.12f));
            int zx0 = Math.max(0, p.x0 - padX);
            int zy0 = Math.max(0, p.y0 - padY);
            int zx1 = Math.min(w - 1, p.x1 + padX);
            int zy1 = Math.min(h - 1, p.y1 + padY);
            int zw = Math.max(1, zx1 - zx0 + 1);
            int zh = Math.max(1, zy1 - zy0 + 1);

            float[] featB = extractFeaturesWindow(lum, w, h, zx0, zy0, zx1, zy1, STAGE_B_IN);
            float[] bOut = forwardStageB(featB);

            float roiValid = sigmoid(bOut[0]);
            float finalConf = 0.42f * p.confidence + 0.58f * roiValid;
            if (roiValid < 0.32f || finalConf < confThr) continue;

            float[] aabb = decodeStageBAabb(bOut, zx0, zy0, zw, zh, w, h);
            float bx0 = aabb[0], by0 = aabb[1], bx1 = aabb[2], by1 = aabb[3];
            int fx0 = Math.max(0, Math.min(w - 2, Math.round(0.20f * p.x0 + 0.80f * bx0)));
            int fy0 = Math.max(0, Math.min(h - 2, Math.round(0.20f * p.y0 + 0.80f * by0)));
            int fx1 = Math.max(fx0 + 1, Math.min(w - 1, Math.round(0.20f * p.x1 + 0.80f * bx1)));
            int fy1 = Math.max(fy0 + 1, Math.min(h - 1, Math.round(0.20f * p.y1 + 0.80f * by1)));
            if ((fx1 - fx0 + 1) < w / 10 || (fy1 - fy0 + 1) < h / 12) continue;

            float[] quad = decodeStageBQuad(bOut, zx0, zy0, zw, zh, w, h);
            float[] meshXY = decodeStageBMesh(bOut, quad, fx0, fy0, fx1, fy1, zw, zh, w, h, maxCurvArr);
            float maxMeshCurv = maxCurvArr[0];

            decodeOrient4(bOut, oProbs, oQuad);
            float rot90 = oProbs[1] + oProbs[3];
            float rot180 = oProbs[2] + oProbs[3];
            int orientQuadrant = oQuad[0];
            float angleDeg = 25f * (float) Math.tanh(bOut[197]);
            float aspectFix = (float) Math.exp(Math.tanh(bOut[198]) * 0.85);
            float illumNeed = sigmoid(bOut[199]);
            float sharpNeed = sigmoid(bOut[200]);

            // Conditional 2nd Stage B zoom pass on shifted/clipped boxes (>7.5% edge shift) or >8 deg skew
            boolean bigShift = Math.abs(bx0 - p.x0) > pw * 0.075f
                    || Math.abs(bx1 - p.x1) > pw * 0.075f
                    || Math.abs(by0 - p.y0) > ph * 0.075f
                    || Math.abs(by1 - p.y1) > ph * 0.075f
                    || Math.abs(angleDeg) > 8.0f;
            if (bigShift) {
                int pw2 = fx1 - fx0 + 1;
                int ph2 = fy1 - fy0 + 1;
                int padX2 = Math.max(8, Math.round(pw2 * 0.12f));
                int padY2 = Math.max(8, Math.round(ph2 * 0.12f));
                int zx0_2 = Math.max(0, fx0 - padX2);
                int zy0_2 = Math.max(0, fy0 - padY2);
                int zx1_2 = Math.min(w - 1, fx1 + padX2);
                int zy1_2 = Math.min(h - 1, fy1 + padY2);
                int zw2 = Math.max(1, zx1_2 - zx0_2 + 1);
                int zh2 = Math.max(1, zy1_2 - zy0_2 + 1);

                float[] featB2 = extractFeaturesWindow(lum, w, h, zx0_2, zy0_2, zx1_2, zy1_2, STAGE_B_IN);
                float[] bOut2 = forwardStageB(featB2);
                float roiValid2 = sigmoid(bOut2[0]);
                if (roiValid2 >= 0.40f) {
                    float[] aabb2 = decodeStageBAabb(bOut2, zx0_2, zy0_2, zw2, zh2, w, h);
                    int nx0 = Math.max(0, Math.min(w - 2, Math.round(0.20f * fx0 + 0.80f * aabb2[0])));
                    int ny0 = Math.max(0, Math.min(h - 2, Math.round(0.20f * fy0 + 0.80f * aabb2[1])));
                    int nx1 = Math.max(nx0 + 1, Math.min(w - 1, Math.round(0.20f * fx1 + 0.80f * aabb2[2])));
                    int ny1 = Math.max(ny0 + 1, Math.min(h - 1, Math.round(0.20f * fy1 + 0.80f * aabb2[3])));
                    if ((nx1 - nx0 + 1) >= w / 10 && (ny1 - ny0 + 1) >= h / 12) {
                        fx0 = nx0;
                        fy0 = ny0;
                        fx1 = nx1;
                        fy1 = ny1;
                    }
                    quad = decodeStageBQuad(bOut2, zx0_2, zy0_2, zw2, zh2, w, h);
                    meshXY = decodeStageBMesh(bOut2, quad, fx0, fy0, fx1, fy1, zw2, zh2, w, h, maxCurvArr);
                    maxMeshCurv = maxCurvArr[0];
                    decodeOrient4(bOut2, oProbs, oQuad);
                    rot90 = oProbs[1] + oProbs[3];
                    rot180 = oProbs[2] + oProbs[3];
                    orientQuadrant = oQuad[0];
                    angleDeg = 25f * (float) Math.tanh(bOut2[197]);
                    aspectFix = (float) Math.exp(Math.tanh(bOut2[198]) * 0.85);
                    illumNeed = sigmoid(bOut2[199]);
                    sharpNeed = sigmoid(bOut2[200]);
                    finalConf = Math.max(finalConf, 0.42f * p.confidence + 0.58f * roiValid2);
                }
            }

            kept.add(new Detection(fx0, fy0, fx1, fy1, p.kind, finalConf,
                    rot90, rot180, angleDeg, aspectFix, illumNeed, sharpNeed,
                    quad, orientQuadrant, meshXY, maxMeshCurv));
        }

        // Asymmetric containment suppression: discard inner sub-boxes (>= 75% inside a larger label)
        if (kept.size() > 1) {
            ArrayList<Detection> filtered = new ArrayList<>(kept.size());
            for (int i = 0; i < kept.size(); i++) {
                Detection a = kept.get(i);
                long areaA = (long) (a.x1 - a.x0 + 1) * (a.y1 - a.y0 + 1);
                boolean suppressed = false;
                for (int j = 0; j < kept.size(); j++) {
                    if (i == j) continue;
                    Detection b = kept.get(j);
                    long areaB = (long) (b.x1 - b.x0 + 1) * (b.y1 - b.y0 + 1);
                    if (areaB <= areaA) continue;
                    if (b.confidence + 0.20f < a.confidence) continue;
                    int ix0 = Math.max(a.x0, b.x0);
                    int iy0 = Math.max(a.y0, b.y0);
                    int ix1 = Math.min(a.x1, b.x1);
                    int iy1 = Math.min(a.y1, b.y1);
                    if (ix1 >= ix0 && iy1 >= iy0) {
                        long inter = (long) (ix1 - ix0 + 1) * (iy1 - iy0 + 1);
                        if (inter * 100L >= areaA * 75L) {
                            suppressed = true;
                            break;
                        }
                    }
                }
                if (!suppressed) filtered.add(a);
            }
            kept = filtered;
        }

        // Reading order: top-to-bottom, left-to-right within the same horizontal band
        final int bandTol = Math.max(16, h / 8);
        Collections.sort(kept, new Comparator<Detection>() {
            @Override
            public int compare(Detection a, Detection b) {
                if (Math.abs(a.y0 - b.y0) <= bandTol) return Integer.compare(a.x0, b.x0);
                return Integer.compare(a.y0, b.y0);
            }
        });
        return kept;
    }
}
