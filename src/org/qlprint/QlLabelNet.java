package org.qlprint;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java on-device Mixed INT8-H convolutional label, distortion & restoration detector (~845 KB).
 *
 * Architecture (QLN4, 834,324 params, 12 layers):
 *   Input: 96x96x8 feature map (meanInk, gradX, gradY, maxContrast, rawBrightness, localRawStd,
 *                               directionalAnisotropy, laplacianSharpness)
 *   L0:  Conv3x3(8   -> 40,  stride=2, pad=1) + ReLU              -> 48x48x40
 *   L1:  Conv3x3(40  -> 80,  stride=2, pad=1) + ReLU              -> 24x24x80
 *   L2:  Conv3x3(80  -> 80,  stride=1, pad=1) + Residual + ReLU   -> 24x24x80
 *   L3:  Conv3x3(80  -> 112, stride=1, dil=2, pad=2) + ReLU       -> 24x24x112
 *   L4:  Conv3x3(112 -> 112, stride=1, pad=1) + Residual + ReLU   -> 24x24x112
 *   L5:  Conv3x3(112 -> 112, stride=1, dil=3, pad=3) + Res+ReLU   -> 24x24x112
 *   L6:  Conv3x3(112 -> 112, stride=1, dil=6, pad=6) + Res+ReLU   -> 24x24x112
 *   L7:  Conv3x3(112 -> 128, stride=1, pad=1) + ReLU              -> 24x24x128
 *   L8:  Conv3x3(128 -> 128, stride=1, dil=2, pad=2) + Res+ReLU   -> 24x24x128
 *   L9:  Conv1x1(128 -> 160, stride=1, pad=0) + ReLU              -> 24x24x160
 *   L10: Conv1x1(160 -> 160, stride=1, pad=0) + Residual + ReLU   -> 24x24x160
 *   L11: Conv1x1(160 -> 12,  stride=1, pad=0) [FP32 head]         -> 24x24x12
 *     [0] shippingLabel logit, [1] rmaSlip logit,
 *     [2..5] FCOS normalized distances (dl, dt, dr, db),
 *     [6] rot90 (sideways 90/270) logit,
 *     [7] rot180 (upside-down 180/270) logit,
 *     [8] continuous fine skew angle (tanh * 25 deg),
 *     [9] continuous log aspect-fix multiplier (exp(tanh * 0.85) in [0.43..2.34]),
 *     [10] illumination / shadow / glare restoration need (sigmoid [0..1]),
 *     [11] blur / low-res sharpen restoration need (sigmoid [0..1])
 *
 * Zero Android dependencies, zero native .so libraries, zero external API keys.
 */
public final class QlLabelNet {

    public static final int IN_SIZE = 96;
    public static final int IN_CH = 8;
    public static final int GRID = 24;
    public static final int OUT_CH = 12;

    public static final int KIND_SHIPPING = 0;
    public static final int KIND_SLIP = 1;

    private static final int MAGIC_V4 = 0x514C4E34; // "QLN4" (12-layer 96x96x8 -> 24x24x12 Mixed INT8-H)
    private static final int NUM_LAYERS = 12;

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

    /** A single convolutional layer (weights stored in float for fast JVM/ART inference). */
    public static final class ConvLayer {
        public final int inCh;
        public final int outCh;
        public final int kSize;
        public final int stride;
        public final int dilation;
        public final int pad;
        public final boolean residual;
        public final boolean relu;
        public final float[] w; // [outCh * inCh * kSize * kSize]
        public final float[] b; // [outCh]

        public ConvLayer(int inCh, int outCh, int kSize, int stride, int dilation,
                         int pad, boolean residual, boolean relu, float[] w, float[] b) {
            this.inCh = inCh;
            this.outCh = outCh;
            this.kSize = kSize;
            this.stride = stride;
            this.dilation = dilation;
            this.pad = pad;
            this.residual = residual;
            this.relu = relu;
            this.w = w;
            this.b = b;
        }
    }

    public final ConvLayer[] layers;

    public QlLabelNet(ConvLayer[] layers) {
        if (layers == null || layers.length != NUM_LAYERS) {
            throw new IllegalArgumentException("Expected " + NUM_LAYERS + " layers");
        }
        this.layers = layers;
    }

    /** Creates the canonical 12-layer QLN4 layout with zero-initialized weights. */
    public static ConvLayer[] createEmptyLayers() {
        return new ConvLayer[]{
                new ConvLayer(8, 40, 3, 2, 1, 1, false, true, new float[40 * 8 * 9], new float[40]),
                new ConvLayer(40, 80, 3, 2, 1, 1, false, true, new float[80 * 40 * 9], new float[80]),
                new ConvLayer(80, 80, 3, 1, 1, 1, true, true, new float[80 * 80 * 9], new float[80]),
                new ConvLayer(80, 112, 3, 1, 2, 2, false, true, new float[112 * 80 * 9], new float[112]),
                new ConvLayer(112, 112, 3, 1, 1, 1, true, true, new float[112 * 112 * 9], new float[112]),
                new ConvLayer(112, 112, 3, 1, 3, 3, true, true, new float[112 * 112 * 9], new float[112]),
                new ConvLayer(112, 112, 3, 1, 6, 6, true, true, new float[112 * 112 * 9], new float[112]),
                new ConvLayer(112, 128, 3, 1, 1, 1, false, true, new float[128 * 112 * 9], new float[128]),
                new ConvLayer(128, 128, 3, 1, 2, 2, true, true, new float[128 * 128 * 9], new float[128]),
                new ConvLayer(128, 160, 1, 1, 1, 0, false, true, new float[160 * 128], new float[160]),
                new ConvLayer(160, 160, 1, 1, 1, 0, true, true, new float[160 * 160], new float[160]),
                new ConvLayer(160, 12, 1, 1, 1, 0, false, false, new float[12 * 160], new float[12])
        };
    }

    /** Loads a quantized QLN4 (Mixed INT8-H: INT8 backbone + FP32 head) model from an InputStream. */
    public static QlLabelNet load(InputStream in) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        int magic = dis.readInt();
        if (magic != MAGIC_V4) {
            throw new IOException("Invalid QlLabelNet magic: 0x" + Integer.toHexString(magic));
        }
        int nLayers = dis.readUnsignedByte();
        if (nLayers != NUM_LAYERS) {
            throw new IOException("Unexpected layer count: " + nLayers);
        }
        ConvLayer[] ls = createEmptyLayers();
        for (int li = 0; li < NUM_LAYERS; li++) {
            ConvLayer l = ls[li];
            int inC = dis.readUnsignedShort();
            int outC = dis.readUnsignedShort();
            int k = dis.readUnsignedByte();
            if (inC != l.inCh || outC != l.outCh || k != l.kSize) {
                throw new IOException("Layer " + li + " shape mismatch");
            }
            int perOut = inC * k * k;
            if (li == NUM_LAYERS - 1) {
                for (int oc = 0; oc < outC; oc++) {
                    l.b[oc] = dis.readFloat();
                    int off = oc * perOut;
                    for (int i = 0; i < perOut; i++) {
                        l.w[off + i] = dis.readFloat();
                    }
                }
            } else {
                for (int oc = 0; oc < outC; oc++) {
                    float scale = dis.readFloat();
                    l.b[oc] = dis.readFloat();
                    int off = oc * perOut;
                    for (int i = 0; i < perOut; i++) {
                        l.w[off + i] = dis.readByte() * scale;
                    }
                }
            }
        }
        return new QlLabelNet(ls);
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
     * Extracts a 96x96x8 structural, brightness, anisotropy & sharpness feature tensor in CHW order:
     *   ch0: mean paper-normalized ink density
     *   ch1: mean horizontal edge / vertical-bar gradient |dx|
     *   ch2: mean vertical edge / horizontal-bar gradient |dy|
     *   ch3: max dark contrast (preserves 1-px dashed/dotted/gray borders without aliasing)
     *   ch4: raw un-leveled brightness (separates bright white stickers from dark cardboard)
     *   ch5: local raw luminance std / 96 (captures texture/barcode contrast under shadows & glare)
     *   ch6: directional edge anisotropy 0.5 + 0.5*(sumGx - sumGy)/(sumGx + sumGy + 16*n)
     *   ch7: local Laplacian sharpness |2*v - vr - vd| (separates blur/low-res from crisp vectors)
     */
    public static float[] extractFeatures(int[] lum, int w, int h) {
        float[] feat = new float[IN_CH * IN_SIZE * IN_SIZE];
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return feat;

        // Fast strided histogram for paper-white & black-point normalization
        int totalPx = w * h;
        int hStep = Math.max(1, totalPx / 8192);
        int[] hist = new int[256];
        int hCount = 0;
        for (int i = 0; i < totalPx; i += hStep) {
            int v = lum[i];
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

        final int plane = IN_SIZE * IN_SIZE;
        final float inv255 = 1f / 255f;

        for (int gy = 0; gy < IN_SIZE; gy++) {
            int y0 = (gy * h) / IN_SIZE;
            int y1 = Math.max(y0 + 1, ((gy + 1) * h) / IN_SIZE);
            if (y1 > h) y1 = h;
            int rowBase = gy * IN_SIZE;
            for (int gx = 0; gx < IN_SIZE; gx++) {
                int x0 = (gx * w) / IN_SIZE;
                int x1 = Math.max(x0 + 1, ((gx + 1) * w) / IN_SIZE);
                if (x1 > w) x1 = w;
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
                    int nextY = (y + 1 < h) ? (rOff + w) : rOff;
                    for (int x = x0; x < x1; x += sx) {
                        int rv = lum[rOff + x];
                        if (rv < 0) rv = 0;
                        else if (rv > 255) rv = 255;
                        sumRaw += rv;
                        sumRawSq += (long) rv * rv;
                        int v = (rv <= blackPt) ? 0 : (rv >= whitePt ? 255 : ((rv - blackPt) * 255) / span);
                        if (v < minV) minV = v;
                        sumInk += (255 - v);
                        int rvr = (x + 1 < w) ? lum[rOff + x + 1] : rv;
                        int vr = (rvr <= blackPt) ? 0 : (rvr >= whitePt ? 255 : ((rvr - blackPt) * 255) / span);
                        int rvd = lum[nextY + x];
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

    /** Forward pass through a single ConvLayer (CHW tensors). */
    public static float[] forwardLayer(ConvLayer l, float[] in, int inH, int inW) {
        int outH = (inH + 2 * l.pad - l.dilation * (l.kSize - 1) - 1) / l.stride + 1;
        int outW = (inW + 2 * l.pad - l.dilation * (l.kSize - 1) - 1) / l.stride + 1;
        int outPlane = outH * outW;
        int inPlane = inH * inW;
        float[] out = new float[l.outCh * outPlane];
        int k = l.kSize;
        int perOut = l.inCh * k * k;

        if (k == 1 && l.stride == 1 && l.pad == 0) {
            for (int oc = 0; oc < l.outCh; oc++) {
                int oBase = oc * outPlane;
                int wBase = oc * l.inCh;
                float bias = l.b[oc];
                for (int i = 0; i < outPlane; i++) out[oBase + i] = bias;
                for (int ic = 0; ic < l.inCh; ic++) {
                    float wv = l.w[wBase + ic];
                    int iBase = ic * inPlane;
                    for (int i = 0; i < outPlane; i++) {
                        out[oBase + i] += in[iBase + i] * wv;
                    }
                }
                if (l.residual && l.inCh == l.outCh && inH == outH && inW == outW) {
                    int iBase = oc * inPlane;
                    for (int i = 0; i < outPlane; i++) {
                        out[oBase + i] += in[iBase + i];
                    }
                }
                if (l.relu) {
                    for (int i = 0; i < outPlane; i++) {
                        if (out[oBase + i] < 0f) out[oBase + i] = 0f;
                    }
                }
            }
            return out;
        }

        for (int oc = 0; oc < l.outCh; oc++) {
            int oBase = oc * outPlane;
            int wOutBase = oc * perOut;
            float bias = l.b[oc];
            for (int i = 0; i < outPlane; i++) out[oBase + i] = bias;
            for (int ic = 0; ic < l.inCh; ic++) {
                int iBase = ic * inPlane;
                int wInBase = wOutBase + ic * k * k;
                for (int ky = 0; ky < k; ky++) {
                    int dy = ky * l.dilation - l.pad;
                    for (int kx = 0; kx < k; kx++) {
                        float wv = l.w[wInBase + ky * k + kx];
                        if (wv == 0f) continue;
                        int dx = kx * l.dilation - l.pad;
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
            }
            if (l.residual && l.inCh == l.outCh && inH == outH && inW == outW) {
                int iBase = oc * inPlane;
                for (int i = 0; i < outPlane; i++) {
                    out[oBase + i] += in[iBase + i];
                }
            }
            if (l.relu) {
                for (int i = 0; i < outPlane; i++) {
                    if (out[oBase + i] < 0f) out[oBase + i] = 0f;
                }
            }
        }
        return out;
    }

    /** Runs full forward inference on a 96x96x8 feature map, returning raw 12x24x24 logits. */
    public float[] forwardFeatures(float[] feat) {
        float[] x = feat;
        int cur = IN_SIZE;
        for (int i = 0; i < NUM_LAYERS; i++) {
            ConvLayer l = layers[i];
            x = forwardLayer(l, x, cur, cur);
            cur = (cur + 2 * l.pad - l.dilation * (l.kSize - 1) - 1) / l.stride + 1;
        }
        return x;
    }

    public static float sigmoid(float z) {
        if (z > 16f) return 1f;
        if (z < -16f) return 0f;
        return 1f / (1f + (float) Math.exp(-z));
    }

    /** Predicts shipping label and RMA slip boxes with orientation probabilities in [w x h] pixels. */
    public List<Detection> predict(int[] lum, int w, int h, float confThr) {
        ArrayList<Detection> raw = new ArrayList<>();
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return raw;
        float[] feat = extractFeatures(lum, w, h);
        float[] logits = forwardFeatures(feat);
        final int plane = GRID * GRID;

        for (int gy = 0; gy < GRID; gy++) {
            float cy = (gy + 0.5f) / GRID;
            for (int gx = 0; gx < GRID; gx++) {
                float cx = (gx + 0.5f) / GRID;
                int idx = gy * GRID + gx;
                float pShip = sigmoid(logits[idx]);
                float pSlip = sigmoid(logits[plane + idx]);
                int kind = (pShip >= pSlip) ? KIND_SHIPPING : KIND_SLIP;
                float conf = Math.max(pShip, pSlip);
                if (conf < confThr) continue;

                float dl = sigmoid(logits[2 * plane + idx]);
                float dt = sigmoid(logits[3 * plane + idx]);
                float dr = sigmoid(logits[4 * plane + idx]);
                float db = sigmoid(logits[5 * plane + idx]);
                float rot90 = sigmoid(logits[6 * plane + idx]);
                float rot180 = sigmoid(logits[7 * plane + idx]);
                float angleDeg = (float) Math.tanh(logits[8 * plane + idx]) * 25f;
                float aspectFix = (float) Math.exp(Math.tanh(logits[9 * plane + idx]) * 0.85);
                float illumNeed = sigmoid(logits[10 * plane + idx]);
                float sharpNeed = sigmoid(logits[11 * plane + idx]);

                int x0 = Math.max(0, Math.min(w - 2, Math.round((cx - dl) * w)));
                int y0 = Math.max(0, Math.min(h - 2, Math.round((cy - dt) * h)));
                int x1 = Math.max(x0 + 1, Math.min(w - 1, Math.round((cx + dr) * w)));
                int y1 = Math.max(y0 + 1, Math.min(h - 1, Math.round((cy + db) * h)));
                int bw = x1 - x0 + 1;
                int bh = y1 - y0 + 1;
                if (bw < w / 10 || bh < h / 12) continue;
                raw.add(new Detection(x0, y0, x1, y1, kind, conf, rot90, rot180,
                        angleDeg, aspectFix, illumNeed, sharpNeed));
            }
        }
        if (raw.isEmpty()) return raw;

        // Sort highest confidence first, apply Weighted Box Fusion across overlapping cells (IoU >= 0.40)
        Collections.sort(raw, new Comparator<Detection>() {
            @Override
            public int compare(Detection a, Detection b) {
                return Float.compare(b.confidence, a.confidence);
            }
        });
        boolean[] used = new boolean[raw.size()];
        ArrayList<Detection> kept = new ArrayList<>();
        for (int i = 0; i < raw.size() && kept.size() < 4; i++) {
            if (used[i]) continue;
            Detection seed = raw.get(i);
            used[i] = true;
            float wSum = seed.confidence * seed.confidence;
            float sx0 = seed.x0 * wSum, sy0 = seed.y0 * wSum;
            float sx1 = seed.x1 * wSum, sy1 = seed.y1 * wSum;
            float sRot90 = seed.rot90Prob * wSum, sRot180 = seed.rot180Prob * wSum;
            float sAng = seed.angleDeg * wSum;
            float sLogAsp = (float) Math.log(Math.max(0.25f, seed.aspectFix)) * wSum;
            float sIllum = seed.illuminationNeed * wSum;
            float sSharp = seed.sharpenNeed * wSum;
            int support = 1;
            for (int j = i + 1; j < raw.size(); j++) {
                if (used[j]) continue;
                Detection o = raw.get(j);
                float iou = BrotherRaster.boxIou(seed.x0, seed.y0, seed.x1, seed.y1, o.x0, o.y0, o.x1, o.y1);
                if (iou >= 0.40f) {
                    used[j] = true;
                    support++;
                    float wj = o.confidence * o.confidence;
                    wSum += wj;
                    sx0 += o.x0 * wj;
                    sy0 += o.y0 * wj;
                    sx1 += o.x1 * wj;
                    sy1 += o.y1 * wj;
                    sRot90 += o.rot90Prob * wj;
                    sRot180 += o.rot180Prob * wj;
                    sAng += o.angleDeg * wj;
                    sLogAsp += (float) Math.log(Math.max(0.25f, o.aspectFix)) * wj;
                    sIllum += o.illuminationNeed * wj;
                    sSharp += o.sharpenNeed * wj;
                }
            }
            if (support >= 2 || seed.confidence >= 0.72f) {
                kept.add(new Detection(
                        Math.max(0, Math.min(w - 2, Math.round(sx0 / wSum))),
                        Math.max(0, Math.min(h - 2, Math.round(sy0 / wSum))),
                        Math.max(1, Math.min(w - 1, Math.round(sx1 / wSum))),
                        Math.max(1, Math.min(h - 1, Math.round(sy1 / wSum))),
                        seed.kind, seed.confidence,
                        sRot90 / wSum, sRot180 / wSum,
                        sAng / wSum, (float) Math.exp(sLogAsp / wSum),
                        sIllum / wSum, sSharp / wSum));
            }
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
