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
 * Pure-Java multi-core QLN5 two-stage MobileNetV3 + Lite-PAN + 16-bin DFL + Crop-Zoom detector.
 *
 * Stage A (256x256x8 -> 32x32x67):
 *   Pretrained ImageNet-1K V2 MobileNetV3-Large backbone (features[0..15]) +
 *   Bi-directional Lite-PAN neck (C2 64x64 + C3 32x32 + C4 16x16 + C5 8x8 -> P3 32x32x128) +
 *   FP32 16-bin Distribution Focal Loss (DFL) + FCOS centerness detection head.
 *
 * Stage B (160x160x8 -> 71):
 *   Pretrained ImageNet-1K MobileNetV3-Small backbone (features[0..12]) zooming into each
 *   +10%-padded candidate ROI (~640..1024 effective page DPI) with a spatial-preserving 5x5x64
 *   head predicting: [0] roiValid, [1..64] 4x16-bin DFL box snap, [65] rot90, [66] rot180,
 *   [67] angleDeg, [68] logAspectFix, [69] illuminationNeed, [70] sharpenNeed.
 *
 * Zero Android dependencies, zero native .so libraries, zero external API keys.
 */
public final class QlLabelNet {

    public static final int IN_SIZE = 256;
    public static final int STAGE_B_IN = 160;
    public static final int IN_CH = 8;
    public static final int GRID = 32;
    public static final int DFL_BINS = 16;

    public static final int KIND_SHIPPING = 0;
    public static final int KIND_SLIP = 1;

    private static final int MAGIC_V5 = 0x514C4E35; // "QLN5"
    private static final int ACT_NONE = 0;
    private static final int ACT_RELU = 1;
    private static final int ACT_HSWISH = 2;

    private static final int WORKERS = Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors()));
    private static final ExecutorService POOL = (WORKERS > 1) ? Executors.newFixedThreadPool(
            WORKERS - 1, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "qln5-worker");
                    t.setDaemon(true);
                    return t;
                }
            }) : null;

    /** Single detected label or RMA slip region with distortion & restoration predictions. */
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

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float stretchedProb) {
            this(x0, y0, x1, y1, kind, confidence, rot90Prob, 0f, 0f, 1.0f, 0f, 0f);
        }

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float stretchedProb, float angleDeg) {
            this(x0, y0, x1, y1, kind, confidence, rot90Prob, 0f, angleDeg, 1.0f, 0f, 0f);
        }

        public Detection(int x0, int y0, int x1, int y1, int kind,
                         float confidence, float rot90Prob, float rot180Prob,
                         float angleDeg, float aspectFix,
                         float illuminationNeed, float sharpenNeed) {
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
            this.stretchedProb = Math.min(1f,
                    Math.abs((float) Math.log(Math.max(0.25f, aspectFix))) / 0.35f);
        }
    }

    /** Self-describing Conv2d (standard, pointwise 1x1, or depthwise) with folded BN weights. */
    public static final class ConvOp {
        public final int inCh;
        public final int outCh;
        public final int kSize;
        public final int stride;
        public final int groups;
        public final int pad;
        public final int act;
        public final float[] w;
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

    // Stage A: MobileNetV3-Large + Lite-PAN + 16-bin DFL Head
    private final ConvOp sAStem;
    private final MV3Block[] sABlocks; // 15 blocks (mv3_large.features[1..15])
    private final ConvOp lat5;
    private final ConvOp lat4;
    private final MV3Block pan4;
    private final ConvOp lat3;
    private final ConvOp down2Dw;
    private final ConvOp down2Pw;
    private final MV3Block pan3a;
    private final MV3Block pan3b;
    private final ConvOp headA;

    // Stage B: MobileNetV3-Small Crop-Zoom Verifier + DFL Box Snap + Distortion/Restoration Head
    private final ConvOp sBStem;
    private final MV3Block[] sBBlocks; // 11 blocks (mv3_small.features[1..11])
    private final ConvOp sBLastConv;
    private final ConvOp sBProj;
    private final ConvOp sBFc1;
    private final ConvOp sBHead;

    private QlLabelNet(ConvOp sAStem, MV3Block[] sABlocks,
                       ConvOp lat5, ConvOp lat4, MV3Block pan4,
                       ConvOp lat3, ConvOp down2Dw, ConvOp down2Pw,
                       MV3Block pan3a, MV3Block pan3b, ConvOp headA,
                       ConvOp sBStem, MV3Block[] sBBlocks, ConvOp sBLastConv,
                       ConvOp sBProj, ConvOp sBFc1, ConvOp sBHead) {
        this.sAStem = sAStem;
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

    /** Loads a quantized QLN5 (Mixed INT8-H MobileNetV3-PAN-DFL + Crop-Zoom) model from an InputStream. */
    public static QlLabelNet load(InputStream in) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        int magic = dis.readInt();
        if (magic != MAGIC_V5) {
            throw new IOException("Invalid QlLabelNet magic: 0x" + Integer.toHexString(magic));
        }
        ConvOp sAStem = readConvOp(dis);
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

        ConvOp sBStem = readConvOp(dis);
        MV3Block[] sBBlocks = new MV3Block[11];
        for (int i = 0; i < 11; i++) sBBlocks[i] = readMV3Block(dis);
        ConvOp sBLastConv = readConvOp(dis);
        ConvOp sBProj = readConvOp(dis);
        ConvOp sBFc1 = readConvOp(dis);
        ConvOp sBHead = readConvOp(dis);

        return new QlLabelNet(sAStem, sABlocks, lat5, lat4, pan4, lat3, down2Dw, down2Pw,
                pan3a, pan3b, headA, sBStem, sBBlocks, sBLastConv, sBProj, sBFc1, sBHead);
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

    /** Extracts 256x256x8 full-page structural, brightness, anisotropy & sharpness features. */
    public static float[] extractFeatures(int[] lum, int w, int h) {
        return extractFeaturesWindow(lum, w, h, 0, 0, w - 1, h - 1, IN_SIZE);
    }

    /**
     * Extracts {@code outSize x outSize x 8} CHW features directly from sub-window {@code [wx0..wx1, wy0..wy1]}
     * without copying {@code lum}. Auto-levels ch0..ch3 against the window's p02..p90 histogram.
     */
    public static float[] extractFeaturesWindow(int[] lum, int w, int h,
                                                int wx0, int wy0, int wx1, int wy1, int outSize) {
        float[] feat = new float[IN_CH * outSize * outSize];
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

        final int plane = outSize * outSize;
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
                int idx = rowBase + gx;
                feat[idx] = sumInk * inv;
                feat[plane + idx] = Math.min(1f, sumGx * inv * 2.5f);
                feat[2 * plane + idx] = Math.min(1f, sumGy * inv * 2.5f);
                feat[3 * plane + idx] = (255 - minV) * inv255;
                feat[4 * plane + idx] = meanRaw * inv255;
                feat[5 * plane + idx] = Math.min(1f, stdRaw / 96f);
                feat[6 * plane + idx] = 0.5f + 0.5f * ((sumGx - sumGy) / (float) (sumGx + sumGy + 16 * denom));
                feat[7 * plane + idx] = Math.min(1f, sumLap * inv * 2.0f);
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

    /** Multi-core ConvOp forward (4x register-blocked pointwise 1x1, specialized depthwise, or standard). */
    public static float[] forwardConv(final ConvOp l, final float[] in, final int inH, final int inW) {
        final int outH = (inH + 2 * l.pad - l.kSize) / l.stride + 1;
        final int outW = (inW + 2 * l.pad - l.kSize) / l.stride + 1;
        final int outPlane = outH * outW;
        final int inPlane = inH * inW;
        final float[] out = new float[l.outCh * outPlane];
        final int k = l.kSize;

        // Fast path 1: Pointwise 1x1 (4x output-channel register blocking + multi-core)
        if (k == 1 && l.stride == 1 && l.pad == 0 && l.groups == 1) {
            final boolean doParallel = (long) l.outCh * l.inCh * outPlane >= 131072L;
            RangeTask pwTask = new RangeTask() {
                @Override
                public void run(int ocStart, int ocEnd) {
                    int oc = ocStart;
                    for (; oc + 3 < ocEnd; oc += 4) {
                        int o0 = oc * outPlane, o1 = (oc + 1) * outPlane;
                        int o2 = (oc + 2) * outPlane, o3 = (oc + 3) * outPlane;
                        float b0 = l.b[oc], b1 = l.b[oc + 1], b2 = l.b[oc + 2], b3 = l.b[oc + 3];
                        for (int i = 0; i < outPlane; i++) {
                            out[o0 + i] = b0;
                            out[o1 + i] = b1;
                            out[o2 + i] = b2;
                            out[o3 + i] = b3;
                        }
                        int w0Base = oc * l.inCh, w1Base = (oc + 1) * l.inCh;
                        int w2Base = (oc + 2) * l.inCh, w3Base = (oc + 3) * l.inCh;
                        for (int ic = 0; ic < l.inCh; ic++) {
                            float w0 = l.w[w0Base + ic], w1 = l.w[w1Base + ic];
                            float w2 = l.w[w2Base + ic], w3 = l.w[w3Base + ic];
                            int iBase = ic * inPlane;
                            for (int i = 0; i < outPlane; i++) {
                                float xv = in[iBase + i];
                                out[o0 + i] += xv * w0;
                                out[o1 + i] += xv * w1;
                                out[o2 + i] += xv * w2;
                                out[o3 + i] += xv * w3;
                            }
                        }
                        if (l.act != ACT_NONE) {
                            applyAct(out, o0, outPlane, l.act);
                            applyAct(out, o1, outPlane, l.act);
                            applyAct(out, o2, outPlane, l.act);
                            applyAct(out, o3, outPlane, l.act);
                        }
                    }
                    for (; oc < ocEnd; oc++) {
                        int oBase = oc * outPlane;
                        float bias = l.b[oc];
                        for (int i = 0; i < outPlane; i++) out[oBase + i] = bias;
                        int wBase = oc * l.inCh;
                        for (int ic = 0; ic < l.inCh; ic++) {
                            float wv = l.w[wBase + ic];
                            int iBase = ic * inPlane;
                            for (int i = 0; i < outPlane; i++) out[oBase + i] += in[iBase + i] * wv;
                        }
                        if (l.act != ACT_NONE) applyAct(out, oBase, outPlane, l.act);
                    }
                }
            };
            if (doParallel) parallelFor(l.outCh, pwTask);
            else pwTask.run(0, l.outCh);
            return out;
        }

        // Fast path 2: Depthwise k x k (groups == inCh == outCh)
        if (l.groups == l.inCh && l.inCh == l.outCh) {
            final int k2 = k * k;
            final boolean doParallel = (long) l.outCh * outPlane * k2 >= 131072L;
            RangeTask dwTask = new RangeTask() {
                @Override
                public void run(int cStart, int cEnd) {
                    for (int c = cStart; c < cEnd; c++) {
                        int oBase = c * outPlane;
                        int iBase = c * inPlane;
                        int wBase = c * k2;
                        float bias = l.b[c];
                        for (int i = 0; i < outPlane; i++) out[oBase + i] = bias;
                        for (int ky = 0; ky < k; ky++) {
                            int dy = ky - l.pad;
                            for (int kx = 0; kx < k; kx++) {
                                float wv = l.w[wBase + ky * k + kx];
                                if (wv == 0f) continue;
                                int dx = kx - l.pad;
                                if (l.stride == 1) {
                                    int oyMin = Math.max(0, -dy);
                                    int oyMax = Math.min(outH, inH - dy);
                                    int oxMin = Math.max(0, -dx);
                                    int oxMax = Math.min(outW, inW - dx);
                                    for (int oy = oyMin; oy < oyMax; oy++) {
                                        int oRow = oBase + oy * outW;
                                        int iRow = iBase + (oy + dy) * inW + dx;
                                        for (int ox = oxMin; ox < oxMax; ox++) {
                                            out[oRow + ox] += in[iRow + ox] * wv;
                                        }
                                    }
                                } else {
                                    int oyMin = 0;
                                    while (oyMin < outH && oyMin * l.stride + dy < 0) oyMin++;
                                    int oyMax = outH;
                                    while (oyMax > oyMin && (oyMax - 1) * l.stride + dy >= inH) oyMax--;
                                    int oxMin = 0;
                                    while (oxMin < outW && oxMin * l.stride + dx < 0) oxMin++;
                                    int oxMax = outW;
                                    while (oxMax > oxMin && (oxMax - 1) * l.stride + dx >= inW) oxMax--;
                                    for (int oy = oyMin; oy < oyMax; oy++) {
                                        int oRow = oBase + oy * outW;
                                        int iRow = iBase + (oy * l.stride + dy) * inW + dx;
                                        for (int ox = oxMin; ox < oxMax; ox++) {
                                            out[oRow + ox] += in[iRow + ox * l.stride] * wv;
                                        }
                                    }
                                }
                            }
                        }
                        if (l.act != ACT_NONE) applyAct(out, oBase, outPlane, l.act);
                    }
                }
            };
            if (doParallel) parallelFor(l.outCh, dwTask);
            else dwTask.run(0, l.outCh);
            return out;
        }

        // Standard k x k conv (groups == 1, e.g. stem)
        final int perOut = l.inCh * k * k;
        final boolean doParallel = (long) l.outCh * perOut * outPlane >= 131072L;
        RangeTask stdTask = new RangeTask() {
            @Override
            public void run(int ocStart, int ocEnd) {
                for (int oc = ocStart; oc < ocEnd; oc++) {
                    int oBase = oc * outPlane;
                    int wOutBase = oc * perOut;
                    float bias = l.b[oc];
                    for (int i = 0; i < outPlane; i++) out[oBase + i] = bias;
                    for (int ic = 0; ic < l.inCh; ic++) {
                        int iBase = ic * inPlane;
                        int wInBase = wOutBase + ic * k * k;
                        for (int ky = 0; ky < k; ky++) {
                            int dy = ky - l.pad;
                            for (int kx = 0; kx < k; kx++) {
                                float wv = l.w[wInBase + ky * k + kx];
                                if (wv == 0f) continue;
                                int dx = kx - l.pad;
                                int oyMin = 0;
                                while (oyMin < outH && oyMin * l.stride + dy < 0) oyMin++;
                                int oyMax = outH;
                                while (oyMax > oyMin && (oyMax - 1) * l.stride + dy >= inH) oyMax--;
                                int oxMin = 0;
                                while (oxMin < outW && oxMin * l.stride + dx < 0) oxMin++;
                                int oxMax = outW;
                                while (oxMax > oxMin && (oxMax - 1) * l.stride + dx >= inW) oxMax--;
                                for (int oy = oyMin; oy < oyMax; oy++) {
                                    int oRow = oBase + oy * outW;
                                    int iRow = iBase + (oy * l.stride + dy) * inW + dx;
                                    for (int ox = oxMin; ox < oxMax; ox++) {
                                        out[oRow + ox] += in[iRow + ox * l.stride] * wv;
                                    }
                                }
                            }
                        }
                    }
                    if (l.act != ACT_NONE) applyAct(out, oBase, outPlane, l.act);
                }
            }
        };
        if (doParallel) parallelFor(l.outCh, stdTask);
        else stdTask.run(0, l.outCh);
        return out;
    }

    private static float[] forwardMV3(MV3Block blk, float[] in, int inH, int inW) {
        float[] x = blk.hasExpand ? forwardConv(blk.pwExpand, in, inH, inW) : in;
        x = forwardConv(blk.dwConv, x, inH, inW);
        int outH = (inH + 2 * blk.dwConv.pad - blk.dwConv.kSize) / blk.dwConv.stride + 1;
        int outW = (inW + 2 * blk.dwConv.pad - blk.dwConv.kSize) / blk.dwConv.stride + 1;
        if (blk.hasSe) {
            int ch = blk.dwConv.outCh;
            int plane = outH * outW;
            float invP = 1f / plane;
            float[] gap = new float[ch];
            for (int c = 0; c < ch; c++) {
                float s = 0f;
                int base = c * plane;
                for (int i = 0; i < plane; i++) s += x[base + i];
                gap[c] = s * invP;
            }
            float[] se = forwardConv(blk.seFc1, gap, 1, 1);
            se = forwardConv(blk.seFc2, se, 1, 1);
            final float inv6 = 1f / 6f;
            for (int c = 0; c < ch; c++) {
                float v = se[c];
                float gate = (v <= -3f) ? 0f : (v >= 3f ? 1f : (v + 3f) * inv6);
                int base = c * plane;
                for (int i = 0; i < plane; i++) x[base + i] *= gate;
            }
        }
        float[] out = forwardConv(blk.pwProject, x, outH, outW);
        if (blk.residual && out.length == in.length) {
            for (int i = 0; i < out.length; i++) out[i] += in[i];
        }
        return out;
    }

    private static float[] upsample2xAdd(float[] low, int lowH, int lowW, int ch, float[] high) {
        int hiH = lowH * 2;
        int hiW = lowW * 2;
        int loPlane = lowH * lowW;
        int hiPlane = hiH * hiW;
        float[] out = new float[ch * hiPlane];
        for (int c = 0; c < ch; c++) {
            int loBase = c * loPlane;
            int hiBase = c * hiPlane;
            for (int y = 0; y < lowH; y++) {
                int loRow = loBase + y * lowW;
                int hiRow0 = hiBase + (y * 2) * hiW;
                int hiRow1 = hiRow0 + hiW;
                for (int x = 0; x < lowW; x++) {
                    float v = low[loRow + x];
                    int x2 = x * 2;
                    out[hiRow0 + x2] = v + high[hiRow0 + x2];
                    out[hiRow0 + x2 + 1] = v + high[hiRow0 + x2 + 1];
                    out[hiRow1 + x2] = v + high[hiRow1 + x2];
                    out[hiRow1 + x2 + 1] = v + high[hiRow1 + x2 + 1];
                }
            }
        }
        return out;
    }

    /** Runs Stage A (MobileNetV3-Large + Lite-PAN) on 256x256x8 input, returning 67x32x32 logits. */
    public float[] forwardStageA(float[] feat256) {
        float[] x = forwardConv(sAStem, feat256, 256, 256); // 128x128x16
        int cur = 128;
        float[] c2 = null, c3 = null, c4 = null, c5 = null;
        for (int i = 0; i < sABlocks.length; i++) {
            MV3Block b = sABlocks[i];
            x = forwardMV3(b, x, cur, cur);
            cur = (cur + 2 * b.dwConv.pad - b.dwConv.kSize) / b.dwConv.stride + 1;
            if (i == 2) c2 = x;       // 64x64x24
            else if (i == 5) c3 = x;  // 32x32x40
            else if (i == 11) c4 = x; // 16x16x112
            else if (i == 14) c5 = x; // 8x8x160
        }
        float[] l5 = forwardConv(lat5, c5, 8, 8);       // 8x8x128
        float[] l4 = forwardConv(lat4, c4, 16, 16);     // 16x16x128
        float[] p4 = forwardMV3(pan4, upsample2xAdd(l5, 8, 8, 128, l4), 16, 16); // 16x16x128
        float[] l3 = forwardConv(lat3, c3, 32, 32);     // 32x32x128
        float[] d2 = forwardConv(down2Dw, c2, 64, 64);  // 32x32x24
        d2 = forwardConv(down2Pw, d2, 32, 32);          // 32x32x128
        float[] p3In = upsample2xAdd(p4, 16, 16, 128, l3);
        for (int i = 0; i < p3In.length; i++) p3In[i] += d2[i];
        float[] p3 = forwardMV3(pan3a, p3In, 32, 32);
        p3 = forwardMV3(pan3b, p3, 32, 32);
        return forwardConv(headA, p3, 32, 32);          // 32x32x67
    }

    /** Runs Stage B (MobileNetV3-Small Crop-Zoom Refiner) on 160x160x8 input, returning 71 logits. */
    public float[] forwardStageB(float[] feat160) {
        float[] x = forwardConv(sBStem, feat160, 160, 160); // 80x80x16
        int cur = 80;
        for (int i = 0; i < sBBlocks.length; i++) {
            MV3Block b = sBBlocks[i];
            x = forwardMV3(b, x, cur, cur);
            cur = (cur + 2 * b.dwConv.pad - b.dwConv.kSize) / b.dwConv.stride + 1;
        }
        x = forwardConv(sBLastConv, x, cur, cur); // 5x5x576
        x = forwardConv(sBProj, x, cur, cur);     // 5x5x64 = 1600 floats in CHW
        x = forwardConv(sBFc1, x, 1, 1);          // 384
        return forwardConv(sBHead, x, 1, 1);      // 71
    }

    public static float sigmoid(float z) {
        if (z > 16f) return 1f;
        if (z < -16f) return 0f;
        return 1f / (1f + (float) Math.exp(-z));
    }

    private static float decodeDfl16(float[] logits, int base, int stride) {
        float maxV = logits[base];
        for (int b = 1; b < DFL_BINS; b++) {
            float v = logits[base + b * stride];
            if (v > maxV) maxV = v;
        }
        float sumExp = 0f;
        float weighted = 0f;
        for (int b = 0; b < DFL_BINS; b++) {
            float e = (float) Math.exp(logits[base + b * stride] - maxV);
            sumExp += e;
            weighted += e * b;
        }
        return (weighted / Math.max(1e-7f, sumExp)) / (DFL_BINS - 1);
    }

    private void collectStageAProposals(int[] lum, int w, int h, int wy0, int wy1,
                                        float preThr, ArrayList<Detection> raw) {
        int tileH = wy1 - wy0 + 1;
        float[] featA = extractFeaturesWindow(lum, w, h, 0, wy0, w - 1, wy1, IN_SIZE);
        float[] logitsA = forwardStageA(featA);
        final int plane = GRID * GRID;

        for (int gy = 0; gy < GRID; gy++) {
            float cy = (gy + 0.5f) / GRID;
            for (int gx = 0; gx < GRID; gx++) {
                float cx = (gx + 0.5f) / GRID;
                int idx = gy * GRID + gx;
                float pShip = sigmoid(logitsA[idx]);
                float pSlip = sigmoid(logitsA[plane + idx]);
                int kind = (pShip >= pSlip) ? KIND_SHIPPING : KIND_SLIP;
                float cls = Math.max(pShip, pSlip);
                if (cls < preThr) continue;
                float cness = sigmoid(logitsA[2 * plane + idx]);
                float score = cls * (0.35f + 0.65f * (float) Math.sqrt(cness));
                if (score < preThr) continue;

                float dl = decodeDfl16(logitsA, 3 * plane + idx, plane);
                float dt = decodeDfl16(logitsA, 19 * plane + idx, plane);
                float dr = decodeDfl16(logitsA, 35 * plane + idx, plane);
                float db = decodeDfl16(logitsA, 51 * plane + idx, plane);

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

    /** Two-stage QLN5 prediction: 256x256 FPN-DFL proposals -> 160x160 Crop-Zoom verification & snap. */
    public List<Detection> predict(int[] lum, int w, int h, float confThr) {
        ArrayList<Detection> out = new ArrayList<>();
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return out;

        // ---- Stage A: 256x256x8 Full-Page Multi-Scale Proposals (+ vertical tiling for >1.95:1 tall pages) ----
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

        // ---- Stage B: 160x160x8 High-Res Crop-Zoom Verifier, DFL Snap & Distortion/Restoration ----
        ArrayList<Detection> kept = new ArrayList<>();
        for (Detection p : proposals) {
            int pw = p.x1 - p.x0 + 1;
            int ph = p.y1 - p.y0 + 1;
            int padX = Math.max(8, Math.round(pw * 0.10f));
            int padY = Math.max(8, Math.round(ph * 0.10f));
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

            float rx0 = decodeDfl16(bOut, 1, 1);
            float ry0 = decodeDfl16(bOut, 17, 1);
            float rx1 = decodeDfl16(bOut, 33, 1);
            float ry1 = decodeDfl16(bOut, 49, 1);
            float bx0 = zx0 + rx0 * zw;
            float by0 = zy0 + ry0 * zh;
            float bx1 = zx0 + rx1 * zw;
            float by1 = zy0 + ry1 * zh;
            int fx0 = Math.max(0, Math.min(w - 2, Math.round(0.20f * p.x0 + 0.80f * bx0)));
            int fy0 = Math.max(0, Math.min(h - 2, Math.round(0.20f * p.y0 + 0.80f * by0)));
            int fx1 = Math.max(fx0 + 1, Math.min(w - 1, Math.round(0.20f * p.x1 + 0.80f * bx1)));
            int fy1 = Math.max(fy0 + 1, Math.min(h - 1, Math.round(0.20f * p.y1 + 0.80f * by1)));
            if ((fx1 - fx0 + 1) < w / 10 || (fy1 - fy0 + 1) < h / 12) continue;

            float rot90 = sigmoid(bOut[65]);
            float rot180 = sigmoid(bOut[66]);
            float angleDeg = (float) Math.tanh(bOut[67]) * 25f;
            float aspectFix = (float) Math.exp(Math.tanh(bOut[68]) * 0.85);
            float illumNeed = sigmoid(bOut[69]);
            float sharpNeed = sigmoid(bOut[70]);

            // Conditional 2nd Stage B zoom pass (~27 ms) on shifted/clipped boxes (>7.5% edge shift) or >8 deg skew
            boolean bigShift = Math.abs(bx0 - p.x0) > pw * 0.075f
                    || Math.abs(bx1 - p.x1) > pw * 0.075f
                    || Math.abs(by0 - p.y0) > ph * 0.075f
                    || Math.abs(by1 - p.y1) > ph * 0.075f
                    || Math.abs(angleDeg) > 8.0f;
            if (bigShift) {
                int pw2 = fx1 - fx0 + 1;
                int ph2 = fy1 - fy0 + 1;
                int padX2 = Math.max(8, Math.round(pw2 * 0.10f));
                int padY2 = Math.max(8, Math.round(ph2 * 0.10f));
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
                    float bx0_2 = zx0_2 + decodeDfl16(bOut2, 1, 1) * zw2;
                    float by0_2 = zy0_2 + decodeDfl16(bOut2, 17, 1) * zh2;
                    float bx1_2 = zx0_2 + decodeDfl16(bOut2, 33, 1) * zw2;
                    float by1_2 = zy0_2 + decodeDfl16(bOut2, 49, 1) * zh2;
                    int nx0 = Math.max(0, Math.min(w - 2, Math.round(0.20f * fx0 + 0.80f * bx0_2)));
                    int ny0 = Math.max(0, Math.min(h - 2, Math.round(0.20f * fy0 + 0.80f * by0_2)));
                    int nx1 = Math.max(nx0 + 1, Math.min(w - 1, Math.round(0.20f * fx1 + 0.80f * bx1_2)));
                    int ny1 = Math.max(ny0 + 1, Math.min(h - 1, Math.round(0.20f * fy1 + 0.80f * by1_2)));
                    if ((nx1 - nx0 + 1) >= w / 10 && (ny1 - ny0 + 1) >= h / 12) {
                        fx0 = nx0;
                        fy0 = ny0;
                        fx1 = nx1;
                        fy1 = ny1;
                    }
                    rot90 = sigmoid(bOut2[65]);
                    rot180 = sigmoid(bOut2[66]);
                    angleDeg = (float) Math.tanh(bOut2[67]) * 25f;
                    aspectFix = (float) Math.exp(Math.tanh(bOut2[68]) * 0.85);
                    illumNeed = sigmoid(bOut2[69]);
                    sharpNeed = sigmoid(bOut2[70]);
                    finalConf = Math.max(finalConf, 0.42f * p.confidence + 0.58f * roiValid2);
                }
            }

            kept.add(new Detection(fx0, fy0, fx1, fy1, p.kind, finalConf,
                    rot90, rot180, angleDeg, aspectFix, illumNeed, sharpNeed));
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
