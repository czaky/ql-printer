package org.qlprint;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Pure-Java multi-core QLN7 (v3.1) flat-NHWC two-stage MobileNetV3-Large + 288x288 Haar Wavelet (HWD) +
 * RepVGG-PAN + GFLv2/Normalized-QFL + Power-Spaced DFL + +12% Decoupled AABB/Quad/9x9 UVDoc Mesh detector.
 *
 * Stage A (288x288x8 -> 36x36x66):
 *   Lossless 2x2 Haar Wavelet Downsampling (HWD on ch0 & ch4 -> 144x144x8 -> 1x1x16) fused into
 *   stem + ALL 15 pretrained ImageNet-1K V2 MobileNetV3-Large blocks (features[1..15]) + lat5 (160->128) +
 *   Bi-directional RepVGG-folded Lite-PAN neck (C2 72x72 + C3 36x36 + C4 18x18 + C5 9x9 -> P3 36x36x128) +
 *   FP32 Power-Spaced (gamma=1.5) 16-bin DFL + GFLv2 Top-4 Quality Refinement Head.
 *
 * Stage B (160x160x8, +12% Context Padding -> 363 FP32 logits):
 *   Pretrained ImageNet-1K MobileNetV3-Small backbone (features[0..12]) zooming into each
 *   +12%-padded candidate ROI with a spatial-preserving 5x5x64 NHWC head predicting:
 *   [0] roiValid, [1..64] 4x16-bin uniform DFL tight AABB, [65..192] 8x16-bin uniform DFL 4-corner quad,
 *   [193..196] 4-class orientation softmax (0/90/180/270 deg), [197] fine skew residual (25*tanh),
 *   [198] logAspectFix, [199] illuminationNeed, [200] sharpenNeed,
 *   [201..362] 9x9 residual backward mesh displacement (du, dv) = 0.12*tanh(z).
 *
 * Zero Android dependencies, zero native .so libraries, zero external API keys.
 */
public final class QlLabelNet {

    public static final int IN_SIZE = 288;
    public static final int STAGE_B_IN = 160;
    public static final int IN_CH = 8;
    public static final int GRID = 36;
    public static final int DFL_BINS = 16;
    public static final int MESH_GRID = 9;
    public static final int STAGE_B_OUT = 363;

    public static final int KIND_SHIPPING = 0;
    public static final int KIND_SLIP = 1;

    private static final int MAGIC_V7 = 0x514C4E37; // "QLN7"
    private static final int ACT_NONE = 0;
    private static final int ACT_RELU = 1;
    private static final int ACT_HSWISH = 2;

    /** Power-spaced [0..1] DFL bin positions (gamma = 1.5): 3.9x denser near small boxes/QR codes. */
    public static final float[] DFL_POS = new float[DFL_BINS];
    static {
        for (int b = 0; b < DFL_BINS; b++) {
            DFL_POS[b] = (float) Math.pow(b / 15.0, 1.5);
        }
    }

    private static final int WORKERS = Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors()));
    private static final ExecutorService POOL = (WORKERS > 1) ? Executors.newFixedThreadPool(
            WORKERS - 1, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "qln7-worker");
                    t.setDaemon(true);
                    return t;
                }
            }) : null;

    /** Thread-local ping-pong scratch arena for sequential forwardConv buffers (4 slots: expand, dw, pp0, pp1). */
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

    /** Self-describing NHWC Conv2d (tiled [OC/4][IC][4] pointwise 1x1, tap-major depthwise, or standard k x k). */
    public static final class ConvOp {
        public final int inCh;
        public final int outCh;
        public final int kSize;
        public final int stride;
        public final int groups;
        public final int pad;
        public final int act;
        public final float[] w;
        public final float[] wTiled;
        public final float[] b;

        public ConvOp(int inCh, int outCh, int kSize, int stride, int groups,
                      int pad, int act, float[] w, float[] b) {
            this.inCh = inCh;
            this.outCh = outCh;
            this.kSize = kSize;
            this.stride = stride;
            this.groups = groups;
            this.pad = pad;
            this.act = act;
            this.w = w;
            this.b = b;
            if (kSize == 1 && stride == 1 && pad == 0 && groups == 1) {
                int ocBlocks = (outCh + 3) / 4;
                float[] tiled = new float[ocBlocks * inCh * 4];
                for (int ob = 0; ob < ocBlocks; ob++) {
                    int oc0 = ob * 4;
                    int blkBase = ob * inCh * 4;
                    int r0 = oc0 * inCh;
                    int r1 = (oc0 + 1 < outCh) ? (oc0 + 1) * inCh : -1;
                    int r2 = (oc0 + 2 < outCh) ? (oc0 + 2) * inCh : -1;
                    int r3 = (oc0 + 3 < outCh) ? (oc0 + 3) * inCh : -1;
                    for (int ic = 0; ic < inCh; ic++) {
                        int dst = blkBase + ic * 4;
                        tiled[dst] = w[r0 + ic];
                        tiled[dst + 1] = (r1 >= 0) ? w[r1 + ic] : 0f;
                        tiled[dst + 2] = (r2 >= 0) ? w[r2 + ic] : 0f;
                        tiled[dst + 3] = (r3 >= 0) ? w[r3 + ic] : 0f;
                    }
                }
                this.wTiled = tiled;
            } else {
                this.wTiled = null;
            }
        }
    }

    /** MobileNetV3 Inverted-Residual + optional FP32 Squeeze-and-Excitation block. */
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

    // Stage A: Full 15-block MobileNetV3-Large + 288x288 HWD + RepVGG-PAN + Power-DFL + GFLv2
    private final ConvOp sAStem;
    private final ConvOp hwdProj;      // 8 -> 16 HSWISH (144x144)
    private final MV3Block[] sABlocks; // 15 blocks (mv3_large.features[1..15])
    private final ConvOp lat5;         // 160 -> 128 HSWISH (9x9)
    private final ConvOp lat4;
    private final MV3Block pan4;
    private final ConvOp lat3;
    private final ConvOp down2Dw;
    private final ConvOp down2Pw;
    private final MV3Block pan3a;
    private final MV3Block pan3b;
    private final ConvOp headA;        // 128 -> 66 (FP32)
    private final ConvOp gflFc1;       // 16 -> 32 ReLU (FP32)
    private final ConvOp gflFc2;       // 32 -> 2 (FP32)

    // Stage B: MobileNetV3-Small +12% Crop-Zoom Verifier + Decoupled AABB + 4-Corner Quad + 9x9 Mesh
    private final ConvOp sBStem;
    private final MV3Block[] sBBlocks; // 11 blocks (mv3_small.features[1..11])
    private final ConvOp sBLastConv;
    private final ConvOp sBProj;
    private final ConvOp sBFc1;
    private final ConvOp sBHead;       // 384 -> 363 (FP32)

    private QlLabelNet(ConvOp sAStem, ConvOp hwdProj, MV3Block[] sABlocks, ConvOp lat5,
                       ConvOp lat4, MV3Block pan4,
                       ConvOp lat3, ConvOp down2Dw, ConvOp down2Pw,
                       MV3Block pan3a, MV3Block pan3b, ConvOp headA,
                       ConvOp gflFc1, ConvOp gflFc2,
                       ConvOp sBStem, MV3Block[] sBBlocks, ConvOp sBLastConv,
                       ConvOp sBProj, ConvOp sBFc1, ConvOp sBHead) {
        this.sAStem = sAStem;
        this.hwdProj = hwdProj;
        this.sABlocks = sABlocks;
        this.lat5 = lat5;
        this.lat4 = lat4;
        this.pan4 = pan4;
        this.lat3 = lat3;
        this.down2Dw = down2Dw;
        this.down2Pw = down2Pw;
        this.pan3a = pan3a;
        this.pan3b = pan3b;
        this.headA = headA;
        this.gflFc1 = gflFc1;
        this.gflFc2 = gflFc2;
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

        // Depthwise k x k: stored in [k * k, ch] tap-major NHWC layout
        if (groups == inCh && inCh == outCh && inCh > 1) {
            int k2 = kSize * kSize;
            float[] w = new float[k2 * outCh];
            float[] b = new float[outCh];
            if (isFp32 != 0) {
                for (int c = 0; c < outCh; c++) b[c] = dis.readFloat();
                for (int i = 0; i < w.length; i++) w[i] = dis.readFloat();
            } else {
                float[] scales = new float[outCh];
                for (int c = 0; c < outCh; c++) scales[c] = dis.readFloat();
                for (int c = 0; c < outCh; c++) b[c] = dis.readFloat();
                byte[] qBuf = new byte[outCh];
                for (int t = 0; t < k2; t++) {
                    dis.readFully(qBuf);
                    int off = t * outCh;
                    for (int c = 0; c < outCh; c++) {
                        w[off + c] = qBuf[c] * scales[c];
                    }
                }
            }
            return new ConvOp(inCh, outCh, kSize, stride, groups, pad, act, w, b);
        }

        // Pointwise 1x1 ([outCh, inCh]) or standard k x k ([outCh, k * k * inCh])
        int perOut = (inCh / Math.max(1, groups)) * kSize * kSize;
        float[] w = new float[outCh * perOut];
        float[] b = new float[outCh];
        if (isFp32 != 0) {
            for (int oc = 0; oc < outCh; oc++) {
                b[oc] = dis.readFloat();
                int off = oc * perOut;
                for (int i = 0; i < perOut; i++) {
                    w[off + i] = dis.readFloat();
                }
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
        return new ConvOp(inCh, outCh, kSize, stride, groups, pad, act, w, b);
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

    /** Loads a quantized QLN7 (Flat-NHWC Full MV3-Large+288 HWD+PAN + Decoupled AABB/Quad/9x9 Mesh) model. */
    public static QlLabelNet load(InputStream in) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        int magic = dis.readInt();
        if (magic != MAGIC_V7) {
            throw new IOException("Invalid QlLabelNet magic: 0x" + Integer.toHexString(magic));
        }
        ConvOp sAStem = readConvOp(dis);
        ConvOp hwdProj = readConvOp(dis);
        MV3Block[] sABlocks = new MV3Block[15];
        for (int i = 0; i < 15; i++) sABlocks[i] = readMV3Block(dis);
        ConvOp lat5 = readConvOp(dis);
        ConvOp lat4 = readConvOp(dis);
        MV3Block pan4 = readMV3Block(dis);
        ConvOp lat3 = readConvOp(dis);
        ConvOp down2Dw = readConvOp(dis);
        ConvOp down2Pw = readConvOp(dis);
        MV3Block pan3a = readMV3Block(dis);
        MV3Block pan3b = readMV3Block(dis);
        ConvOp headA = readConvOp(dis);
        ConvOp gflFc1 = readConvOp(dis);
        ConvOp gflFc2 = readConvOp(dis);

        ConvOp sBStem = readConvOp(dis);
        MV3Block[] sBBlocks = new MV3Block[11];
        for (int i = 0; i < 11; i++) sBBlocks[i] = readMV3Block(dis);
        ConvOp sBLastConv = readConvOp(dis);
        ConvOp sBProj = readConvOp(dis);
        ConvOp sBFc1 = readConvOp(dis);
        ConvOp sBHead = readConvOp(dis);

        return new QlLabelNet(sAStem, hwdProj, sABlocks, lat5, lat4, pan4, lat3, down2Dw, down2Pw,
                pan3a, pan3b, headA, gflFc1, gflFc2,
                sBStem, sBBlocks, sBLastConv, sBProj, sBFc1, sBHead);
    }

    /** Lightweight JIT warm-up (runs a small feature pass + Stage B forward to trigger ART JIT). */
    public void warmup() {
        int[] dummy = new int[64 * 64];
        extractFeaturesWindow(dummy, 64, 64, 0, 0, 63, 63, 64);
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

    /** Extracts 256x256x8 NHWC full-page structural, brightness, anisotropy & sharpness features. */
    public static float[] extractFeatures(int[] lum, int w, int h) {
        return extractFeaturesWindow(lum, w, h, 0, 0, w - 1, h - 1, IN_SIZE);
    }

    /**
     * Extracts {@code outSize x outSize x 8} flat NHWC features directly from sub-window
     * {@code [wx0..wx1, wy0..wy1]} without copying {@code lum}. Auto-levels ch0..ch3 against p02..p90.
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

    private static void parallelFor(int count, final RangeTask task) {
        if (POOL == null || count < WORKERS * 2) {
            task.run(0, count);
            return;
        }
        final int nChunks = Math.min(WORKERS, count);
        final CountDownLatch latch = new CountDownLatch(nChunks - 1);
        for (int t = 1; t < nChunks; t++) {
            final int s = (t * count) / nChunks;
            final int e = ((t + 1) * count) / nChunks;
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        task.run(s, e);
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        task.run(0, count / nChunks);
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

    /** Multi-core NHWC ConvOp forward (tiled [OC/4][IC][4] pointwise 1x1, tap-major depthwise, or standard k x k). */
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
        final float[] w = l.w;
        final float[] b = l.b;
        final int k = l.kSize;

        // Fast path 1: Pointwise 1x1 in NHWC with [OC/4][IC][4] cache-line-tiled weights & register accumulators
        if (k == 1 && l.stride == 1 && l.pad == 0 && l.groups == 1 && l.wTiled != null) {
            final float[] wt = l.wTiled;
            final int act = l.act;
            final boolean doParallel = outPlane >= WORKERS * 2
                    && (long) outCh * inCh * outPlane >= 131072L;
            RangeTask pwTask = new RangeTask() {
                @Override
                public void run(int pixStart, int pixEnd) {
                    final float inv6 = 1f / 6f;
                    for (int pix = pixStart; pix < pixEnd; pix++) {
                        int iBase = pix * inCh;
                        int oBase = pix * outCh;
                        int wOff = 0;
                        for (int oc = 0; oc < outCh; oc += 4) {
                            float acc0 = b[oc];
                            float acc1 = (oc + 1 < outCh) ? b[oc + 1] : 0f;
                            float acc2 = (oc + 2 < outCh) ? b[oc + 2] : 0f;
                            float acc3 = (oc + 3 < outCh) ? b[oc + 3] : 0f;
                            for (int ic = 0; ic < inCh; ic++) {
                                float xv = in[iBase + ic];
                                acc0 += xv * wt[wOff];
                                acc1 += xv * wt[wOff + 1];
                                acc2 += xv * wt[wOff + 2];
                                acc3 += xv * wt[wOff + 3];
                                wOff += 4;
                            }
                            if (act == ACT_RELU) {
                                if (acc0 < 0f) acc0 = 0f;
                                if (acc1 < 0f) acc1 = 0f;
                                if (acc2 < 0f) acc2 = 0f;
                                if (acc3 < 0f) acc3 = 0f;
                            } else if (act == ACT_HSWISH) {
                                acc0 = (acc0 <= -3f) ? 0f : (acc0 < 3f ? acc0 * (acc0 + 3f) * inv6 : acc0);
                                acc1 = (acc1 <= -3f) ? 0f : (acc1 < 3f ? acc1 * (acc1 + 3f) * inv6 : acc1);
                                acc2 = (acc2 <= -3f) ? 0f : (acc2 < 3f ? acc2 * (acc2 + 3f) * inv6 : acc2);
                                acc3 = (acc3 <= -3f) ? 0f : (acc3 < 3f ? acc3 * (acc3 + 3f) * inv6 : acc3);
                            }
                            if (oc + 3 < outCh) {
                                out[oBase + oc] = acc0;
                                out[oBase + oc + 1] = acc1;
                                out[oBase + oc + 2] = acc2;
                                out[oBase + oc + 3] = acc3;
                            } else {
                                out[oBase + oc] = acc0;
                                if (oc + 1 < outCh) out[oBase + oc + 1] = acc1;
                                if (oc + 2 < outCh) out[oBase + oc + 2] = acc2;
                            }
                        }
                    }
                }
            };
            if (doParallel) parallelFor(outPlane, pwTask);
            else pwTask.run(0, outPlane);
            return out;
        }

        // Fast path 2: Depthwise k x k in NHWC (weights [k * k, ch], unit-stride vector FMA across ch)
        if (l.groups == inCh && inCh == outCh && inCh > 1) {
            final int ch = outCh;
            final boolean doParallel = outH >= WORKERS * 2
                    && (long) ch * outPlane * k * k >= 131072L;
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
            if (doParallel) parallelFor(outH, dwTask);
            else dwTask.run(0, outH);
            return out;
        }

        // Standard k x k conv in NHWC (weights [outCh, k * k * inCh])
        final int perOut = k * k * inCh;
        final int kInCh = k * inCh;
        final boolean doParallel = outH >= WORKERS * 2
                && (long) outCh * perOut * outPlane >= 131072L;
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
        if (doParallel) parallelFor(outH, stdTask);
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
            double invP = 1.0 / plane;
            double[] gapD = new double[ch];
            for (int p = 0; p < plane; p++) {
                int pBase = p * ch;
                for (int c = 0; c < ch; c++) gapD[c] += x[pBase + c];
            }
            float[] gap = new float[ch];
            for (int c = 0; c < ch; c++) gap[c] = (float) (gapD[c] * invP);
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

    /** Runs Stage A (288x288 HWD + Full 15-block MV3-Large + RepVGG-PAN + GFLv2) -> 36x36x66 NHWC logits. */
    public float[] forwardStageA(float[] feat288) {
        // Lossless 2x2 Haar Wavelet Downsampling (HWD) on ch0 & ch4 -> 144x144x8 NHWC
        final int half = IN_SIZE / 2; // 144
        float[] hwd = acquireScratch(0, half * half * 8);
        for (int y = 0; y < half; y++) {
            int r0 = (2 * y) * IN_SIZE;
            int r1 = r0 + IN_SIZE;
            for (int x = 0; x < half; x++) {
                int i00 = (r0 + 2 * x) * IN_CH;
                int i01 = i00 + IN_CH;
                int i10 = (r1 + 2 * x) * IN_CH;
                int i11 = i10 + IN_CH;
                int o = (y * half + x) * 8;
                float a = feat288[i00];
                float b = feat288[i01];
                float c = feat288[i10];
                float d = feat288[i11];
                hwd[o] = 0.25f * (a + b + c + d);
                hwd[o + 1] = 0.25f * (a + b - c - d);
                hwd[o + 2] = 0.25f * (a - b + c - d);
                hwd[o + 3] = 0.25f * (a - b - c + d);
                a = feat288[i00 + 4];
                b = feat288[i01 + 4];
                c = feat288[i10 + 4];
                d = feat288[i11 + 4];
                hwd[o + 4] = 0.25f * (a + b + c + d);
                hwd[o + 5] = 0.25f * (a + b - c - d);
                hwd[o + 6] = 0.25f * (a - b + c - d);
                hwd[o + 7] = 0.25f * (a - b - c + d);
            }
        }
        int stemLen = half * half * 16;
        float[] x = forwardConvInto(sAStem, feat288, IN_SIZE, IN_SIZE, acquireScratch(2, stemLen));
        float[] hwdFeat = forwardConvInto(hwdProj, hwd, half, half, acquireScratch(1, stemLen));
        for (int i = 0; i < stemLen; i++) x[i] += hwdFeat[i];

        int cur = half; // 144
        int ppSlot = 3; // x currently lives in slot 2
        float[] c2 = null, c3 = null, c4 = null, c5 = null;
        for (int i = 0; i < sABlocks.length; i++) {
            MV3Block b = sABlocks[i];
            int nextCur = (cur + 2 * b.dwConv.pad - b.dwConv.kSize) / b.dwConv.stride + 1;
            boolean keepTap = (i == 2 || i == 5 || i == 11 || i == 14);
            float[] dst = keepTap ? null : acquireScratch(ppSlot, nextCur * nextCur * b.pwProject.outCh);
            x = forwardMV3(b, x, cur, cur, dst);
            cur = nextCur;
            if (i == 2) c2 = x;       // 72x72x24
            else if (i == 5) c3 = x;  // 36x36x40
            else if (i == 11) c4 = x; // 18x18x112
            else if (i == 14) c5 = x; // 9x9x160
            else ppSlot = (ppSlot == 2) ? 3 : 2;
        }
        float[] l5 = forwardConv(lat5, c5, 9, 9);       // 9x9x128
        float[] l4 = forwardConv(lat4, c4, 18, 18);     // 18x18x128
        float[] p4 = forwardMV3(pan4, upsample2xAdd(l5, 9, 9, 128, l4), 18, 18, null); // 18x18x128
        float[] l3 = forwardConv(lat3, c3, 36, 36);     // 36x36x128
        float[] d2 = forwardConvInto(down2Dw, c2, 72, 72, acquireScratch(2, 36 * 36 * 24));
        d2 = forwardConvInto(down2Pw, d2, 36, 36, acquireScratch(3, 36 * 36 * 128));
        float[] p3In = upsample2xAdd(p4, 18, 18, 128, l3);
        int p3Len = GRID * GRID * 128;
        for (int i = 0; i < p3Len; i++) p3In[i] += d2[i];
        float[] p3 = forwardMV3(pan3a, p3In, GRID, GRID, acquireScratch(2, p3Len));
        p3 = forwardMV3(pan3b, p3, GRID, GRID, acquireScratch(3, p3Len));
        float[] raw = forwardConv(headA, p3, GRID, GRID); // 36x36x66 NHWC

        // GFLv2 top-4 DFL probability quality refinement branch (16 -> 32 ReLU -> 2)
        final int plane = GRID * GRID;
        float[] top4 = acquireScratch(0, plane * 16);
        float[] probs = new float[DFL_BINS];
        for (int idx = 0; idx < plane; idx++) {
            int rawBase = idx * 66 + 2;
            int t4Base = idx * 16;
            for (int side = 0; side < 4; side++) {
                int sBase = rawBase + side * DFL_BINS;
                float maxV = raw[sBase];
                for (int b = 1; b < DFL_BINS; b++) {
                    float v = raw[sBase + b];
                    if (v > maxV) maxV = v;
                }
                float sumE = 0f;
                for (int b = 0; b < DFL_BINS; b++) {
                    float e = (float) Math.exp(raw[sBase + b] - maxV);
                    probs[b] = e;
                    sumE += e;
                }
                float invSum = 1f / Math.max(1e-7f, sumE);
                float a0 = -1f, a1 = -1f, a2 = -1f, a3 = -1f;
                for (int b = 0; b < DFL_BINS; b++) {
                    float p = probs[b] * invSum;
                    if (p > a0) {
                        a3 = a2; a2 = a1; a1 = a0; a0 = p;
                    } else if (p > a1) {
                        a3 = a2; a2 = a1; a1 = p;
                    } else if (p > a2) {
                        a3 = a2; a2 = p;
                    } else if (p > a3) {
                        a3 = p;
                    }
                }
                int o = t4Base + side * 4;
                top4[o] = a0;
                top4[o + 1] = a1;
                top4[o + 2] = a2;
                top4[o + 3] = a3;
            }
        }
        float[] qMid = forwardConvInto(gflFc1, top4, GRID, GRID, acquireScratch(1, plane * 32));
        float[] qDelta = forwardConvInto(gflFc2, qMid, GRID, GRID, acquireScratch(2, plane * 2));
        for (int idx = 0; idx < plane; idx++) {
            raw[idx * 66] += qDelta[idx * 2];
            raw[idx * 66 + 1] += qDelta[idx * 2 + 1];
        }
        return raw;
    }

    /** Runs Stage B (MobileNetV3-Small Crop-Zoom Refiner) on 160x160x8 NHWC input -> 363 FP32 logits. */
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
        return forwardConv(sBHead, x, 1, 1); // 363 FP32 logits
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

    /** Decodes 16 contiguous power-spaced (gamma=1.5) DFL logits in [0..1]. */
    public static float decodeDfl16Power(float[] logits, int base) {
        float maxV = logits[base];
        for (int b = 1; b < DFL_BINS; b++) {
            float v = logits[base + b];
            if (v > maxV) maxV = v;
        }
        float sumExp = 0f;
        float weighted = 0f;
        for (int b = 0; b < DFL_BINS; b++) {
            float e = (float) Math.exp(logits[base + b] - maxV);
            sumExp += e;
            weighted += e * DFL_POS[b];
        }
        return weighted / Math.max(1e-7f, sumExp);
    }

    private void collectStageAProposals(int[] lum, int w, int h, int wy0, int wy1,
                                        float preThr, ArrayList<Detection> raw) {
        int tileH = wy1 - wy0 + 1;
        float[] featA = extractFeaturesWindow(lum, w, h, 0, wy0, w - 1, wy1, IN_SIZE);
        float[] logitsA = forwardStageA(featA);

        for (int gy = 0; gy < GRID; gy++) {
            float cy = (gy + 0.5f) / GRID;
            for (int gx = 0; gx < GRID; gx++) {
                float cx = (gx + 0.5f) / GRID;
                int base = (gy * GRID + gx) * 66;
                float pShip = sigmoid(logitsA[base]);
                float pSlip = sigmoid(logitsA[base + 1]);
                int kind = (pShip >= pSlip) ? KIND_SHIPPING : KIND_SLIP;
                float score = Math.max(pShip, pSlip);
                if (score < preThr) continue;

                float dl = decodeDfl16Power(logitsA, base + 2);
                float dt = decodeDfl16Power(logitsA, base + 18);
                float dr = decodeDfl16Power(logitsA, base + 34);
                float db = decodeDfl16Power(logitsA, base + 50);

                int x0 = Math.max(0, Math.min(w - 2, Math.round((cx - dl) * w)));
                int y0 = Math.max(0, Math.min(h - 2, wy0 + Math.round((cy - dt) * tileH)));
                int x1 = Math.max(x0 + 1, Math.min(w - 1, Math.round((cx + dr) * w)));
                int y1 = Math.max(y0 + 1, Math.min(h - 1, wy0 + Math.round((cy + db) * tileH)));
                int bw = x1 - x0 + 1;
                int bh = y1 - y0 + 1;
                if (bw < w / 12 || bh < tileH / 14) continue;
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

    private static float[] decodeStageBMesh(float[] bOut, float[] quad, int fx0, int fy0, int fx1, int fy1,
                                            int zw, int zh, int w, int h, float[] outMaxCurv) {
        float maxCurv = 0f;
        float[] duv = new float[MESH_GRID * MESH_GRID * 2];
        for (int i = 0; i < MESH_GRID * MESH_GRID; i++) {
            float du = 0.12f * (float) Math.tanh(bOut[201 + i * 2]);
            float dv = 0.12f * (float) Math.tanh(bOut[201 + i * 2 + 1]);
            duv[i * 2] = du;
            duv[i * 2 + 1] = dv;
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
            for (int gx = 0; gx < MESH_GRID; gx++) {
                double dn = H[6] * gx + H[7] * gy + H[8];
                if (Math.abs(dn) < 1e-9) return null;
                double bx = (H[0] * gx + H[1] * gy + H[2]) / dn;
                double by = (H[3] * gx + H[4] * gy + H[5]) / dn;
                int idx = (gy * MESH_GRID + gx) * 2;
                float mx = (float) (bx + duv[idx] * zw);
                float my = (float) (by + duv[idx + 1] * zh);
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

    /** Two-stage QLN7 prediction: 288x288 HWD+MV3-Large proposals -> 160x160 +12% decoupled AABB/quad/9x9 mesh refiner. */
    public List<Detection> predict(int[] lum, int w, int h, float confThr) {
        ArrayList<Detection> out = new ArrayList<>();
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return out;

        // ---- Stage A: 288x288x8 Full-Page Multi-Scale Proposals (+ vertical tiling for >1.95:1 tall pages) ----
        final float preThr = confThr * 0.65f;
        ArrayList<Detection> raw = new ArrayList<>();
        collectStageAProposals(lum, w, h, 0, h - 1, preThr, raw);
        if (h * 100L > w * 195L && h >= 700) {
            collectStageAProposals(lum, w, h, 0, (h * 62) / 100, preThr, raw);
            collectStageAProposals(lum, w, h, (h * 38) / 100, h - 1, preThr, raw);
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
                proposals.add(new Detection(
                        Math.max(0, Math.min(w - 2, Math.round(sx0 / wSum))),
                        Math.max(0, Math.min(h - 2, Math.round(sy0 / wSum))),
                        Math.max(1, Math.min(w - 1, Math.round(sx1 / wSum))),
                        Math.max(1, Math.min(h - 1, Math.round(sy1 / wSum))),
                        seed.kind, seed.confidence, 0f, 0f));
            }
        }

        // ---- Stage B: 160x160x8 +12% Context Crop-Zoom Verifier, Decoupled AABB, 4-Corner Quad & 9x9 Mesh ----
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
