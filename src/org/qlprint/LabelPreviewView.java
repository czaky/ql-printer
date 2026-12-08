package org.qlprint;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.Arrays;
import java.util.Collections;

/**
 * Realistic physical thermal label preview canvas with default-visible interactive crop handles:
 *   - At rest: renders the white label paper in its exact physical aspect ratio with WYSIWYG
 *     thermal raster pixels, width/length ruler guides, and corner/edge crop handles framing the
 *     active printed content region.
 *   - While dragging a corner or edge handle: switches smoothly at 60 fps into a rotated
 *     source-context view (dimmed exterior scrim + rule-of-thirds grid + 1:1 delta crop box)
 *     so the user can trim inward or expand outward across the entire source page/photo.
 */
public class LabelPreviewView extends View {

    public interface OnCropChangeListener {
        void onCropChanged(float[] newNormCrop);
    }

    public interface OnItemCheckToggleListener {
        void onItemCheckToggled(boolean checked);
    }

    private Bitmap printableBmp;
    private Bitmap displayCacheBmp;
    private Bitmap displayCacheSrc;
    private int displayCacheW = 0;
    private int displayCacheH = 0;
    private float paperWidthMm = 62f;
    private float paperLengthMm = 100f;
    private float printableWidthMm = 58.9f;
    private float printableHeightMm = 94f;
    private boolean dieCut = false;
    private boolean roundDieCut = false;
    private String horizAxisText = "";
    private String vertAxisText = "";

    // Interactive crop handle state
    private boolean cropHandlesEnabled = false;
    private Bitmap sourceGuideBmp = null;
    private float[] normCrop = new float[]{0f, 0f, 1f, 1f};
    private int cropRotDeg = 0;
    private float drawnFracW = 1f;
    private float drawnFracH = 1f;
    private OnCropChangeListener cropChangeListener;

    // Interactive per-label / per-page corner check badge
    private boolean showCheckHandle = false;
    private boolean itemChecked = true;
    private String skippedLabel = "SKIPPED";
    private OnItemCheckToggleListener checkToggleListener;
    private boolean pressingCheckBadge = false;

    private boolean isDraggingCrop = false;
    private int activeHandle = BrotherRaster.CROP_HANDLE_NONE;
    private float lastTouchX = 0f;
    private float lastTouchY = 0f;
    private long dragEnterStartMs = 0L;
    private long lastDragFrameMs = 0L;
    private long lastMoveTimeMs = 0L;
    private float smoothedFingerSpeedDpPerSec = 0f;
    private float smoothedVelXPxPerSec = 0f;
    private float smoothedVelYPxPerSec = 0f;
    private float dragRestCropW = 0f;
    private float dragRestCropH = 0f;
    private float dragStartPageW = 0f;
    private float dragStartPageH = 0f;
    private float pullAnchorLeftX = 0f;
    private float pullAnchorRightX = 0f;
    private float pullAnchorTopY = 0f;
    private float pullAnchorBottomY = 0f;
    private boolean calloutOnLeft = false;
    private final int[] tmpWinLoc = new int[2];
    private final int[] tmpRootLoc = new int[2];
    private final float[] tmpBaseWH = new float[2];
    /** Last gesture-exclusion tuple pushed to the window (avoids per-frame allocations). */
    private final int[] lastExclusion = new int[7];
    private boolean exclusionActive = false;

    private final Paint backdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paperPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cutLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private final Paint cropFramePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activeGuidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleAccentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePillHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkUncheckedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkMarkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint skippedScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint skippedPillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint skippedTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint calloutBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint calloutBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint calloutActiveEdgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF backdropRect = new RectF();
    private final RectF paperRect = new RectF();
    private final RectF shadowRect = new RectF();
    private final RectF contentRect = new RectF();
    private final RectF handleRect = new RectF();
    private final RectF srcDrawRect = new RectF();
    private final RectF idealPageRect = new RectF();
    private final RectF animStartPageRect = new RectF();
    private final RectF drawPageRect = new RectF();
    private final RectF liveCropViewRect = new RectF();
    private final RectF calloutOuterRect = new RectF();
    private final RectF calloutInnerRect = new RectF();
    private final RectF calloutCropRect = new RectF();
    private final RectF pillRect = new RectF();
    private final RectF checkBadgeRect = new RectF();
    private final RectF skippedPillRect = new RectF();
    private final Matrix srcMatrix = new Matrix();
    private final Matrix calloutMatrix = new Matrix();

    public LabelPreviewView(Context context) {
        super(context);
        backdropPaint.setColor(UiHelper.color(context, R.color.bg_subpanel));
        backdropPaint.setStyle(Paint.Style.FILL);

        shadowPaint.setColor(0x22000000);
        shadowPaint.setStyle(Paint.Style.FILL);

        paperPaint.setColor(Color.WHITE);
        paperPaint.setStyle(Paint.Style.FILL);

        borderPaint.setColor(UiHelper.color(context, R.color.stroke_card));
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, UiHelper.dp(context, 1)));

        cutLinePaint.setColor(UiHelper.color(context, R.color.text_secondary));
        cutLinePaint.setAlpha(120);
        cutLinePaint.setStyle(Paint.Style.STROKE);
        cutLinePaint.setStrokeWidth(Math.max(1f, UiHelper.dp(context, 1)));
        cutLinePaint.setPathEffect(new DashPathEffect(
                new float[]{UiHelper.dp(context, 4), UiHelper.dp(context, 3)}, 0f));

        axisPaint.setColor(UiHelper.color(context, R.color.preview_ruler));
        axisPaint.setAlpha(235);
        axisPaint.setStyle(Paint.Style.STROKE);
        axisPaint.setStrokeWidth(Math.max(1.2f, UiHelper.dp(context, 1)));

        axisTextPaint.setColor(UiHelper.color(context, R.color.preview_ruler));
        axisTextPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        axisTextPaint.setTextAlign(Paint.Align.CENTER);

        int accentColor = UiHelper.color(context, R.color.accent);
        cropFramePaint.setColor(accentColor);
        cropFramePaint.setAlpha(175);
        cropFramePaint.setStyle(Paint.Style.STROKE);
        cropFramePaint.setStrokeWidth(Math.max(1.2f, UiHelper.dp(context, 1)));

        activeGuidePaint.setColor(accentColor);
        activeGuidePaint.setAlpha(140);
        activeGuidePaint.setStyle(Paint.Style.STROKE);
        activeGuidePaint.setStrokeWidth(Math.max(1f, UiHelper.dp(context, 1)));
        activeGuidePaint.setPathEffect(new DashPathEffect(
                new float[]{UiHelper.dp(context, 4), UiHelper.dp(context, 3)}, 0f));

        handleHaloPaint.setColor(Color.WHITE);
        handleHaloPaint.setStyle(Paint.Style.STROKE);
        handleHaloPaint.setStrokeCap(Paint.Cap.ROUND);
        handleHaloPaint.setStrokeJoin(Paint.Join.ROUND);
        handleHaloPaint.setStrokeWidth(Math.max(4f, UiHelper.dp(context, 5)));

        handleAccentPaint.setColor(accentColor);
        handleAccentPaint.setStyle(Paint.Style.STROKE);
        handleAccentPaint.setStrokeCap(Paint.Cap.ROUND);
        handleAccentPaint.setStrokeJoin(Paint.Join.ROUND);
        handleAccentPaint.setStrokeWidth(Math.max(2.5f, UiHelper.dp(context, 3)));

        handleFillPaint.setColor(accentColor);
        handleFillPaint.setStyle(Paint.Style.FILL);

        handlePillHaloPaint.setColor(Color.WHITE);
        handlePillHaloPaint.setStyle(Paint.Style.STROKE);
        handlePillHaloPaint.setStrokeWidth(Math.max(1.5f, UiHelper.dp(context, 2)));

        scrimPaint.setColor(0x8A0B1120);
        scrimPaint.setStyle(Paint.Style.FILL);

        gridPaint.setColor(0x66FFFFFF);
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(Math.max(1f, UiHelper.dp(context, 1)));

        checkFillPaint.setColor(accentColor);
        checkFillPaint.setStyle(Paint.Style.FILL);

        checkUncheckedPaint.setColor(UiHelper.color(context, R.color.bg_card));
        checkUncheckedPaint.setStyle(Paint.Style.FILL);

        checkStrokePaint.setColor(UiHelper.color(context, R.color.stroke_card));
        checkStrokePaint.setStyle(Paint.Style.STROKE);
        checkStrokePaint.setStrokeWidth(Math.max(1.5f, UiHelper.dp(context, 2)));

        checkMarkPaint.setColor(UiHelper.color(context, R.color.accent_text));
        checkMarkPaint.setStyle(Paint.Style.STROKE);
        checkMarkPaint.setStrokeCap(Paint.Cap.ROUND);
        checkMarkPaint.setStrokeJoin(Paint.Join.ROUND);
        checkMarkPaint.setStrokeWidth(Math.max(2f, UiHelper.dp(context, 2) * 1.15f));

        skippedScrimPaint.setColor(0x99111827);
        skippedScrimPaint.setStyle(Paint.Style.FILL);

        skippedPillPaint.setColor(0xDD111827);
        skippedPillPaint.setStyle(Paint.Style.FILL);

        skippedTextPaint.setColor(Color.WHITE);
        skippedTextPaint.setTypeface(Typeface.DEFAULT_BOLD);
        skippedTextPaint.setTextAlign(Paint.Align.CENTER);
        skippedTextPaint.setTextSize(UiHelper.dp(context, 12));

        calloutBgPaint.setColor(0xF20F172A);
        calloutBgPaint.setStyle(Paint.Style.FILL);

        calloutBorderPaint.setColor(Color.WHITE);
        calloutBorderPaint.setAlpha(230);
        calloutBorderPaint.setStyle(Paint.Style.STROKE);
        calloutBorderPaint.setStrokeWidth(Math.max(1.5f, UiHelper.dp(context, 2)));

        calloutActiveEdgePaint.setColor(accentColor);
        calloutActiveEdgePaint.setStyle(Paint.Style.STROKE);
        calloutActiveEdgePaint.setStrokeWidth(Math.max(2.2f, UiHelper.dp(context, 2) * 1.25f));
    }

    public void setOnCropChangeListener(OnCropChangeListener listener) {
        this.cropChangeListener = listener;
    }

    public void setOnItemCheckToggleListener(OnItemCheckToggleListener listener) {
        this.checkToggleListener = listener;
    }

    public void setItemCheckState(boolean showHandle, boolean checked, String skippedText) {
        this.showCheckHandle = showHandle;
        this.itemChecked = checked;
        if (skippedText != null && !skippedText.isEmpty()) {
            this.skippedLabel = skippedText;
        }
        invalidate();
    }

    /** Updates interactive crop handles state (source context bitmap, normalized crop, rotation, drawn fraction). */
    public void setCropHandleState(boolean enabled, Bitmap sourceBmp, float[] norm,
                                   int rotDeg, float dfW, float dfH) {
        this.cropHandlesEnabled = enabled;
        this.sourceGuideBmp = sourceBmp;
        if (!isDraggingCrop) {
            if (norm != null && norm.length >= 4) {
                this.normCrop = new float[]{norm[0], norm[1], norm[2], norm[3]};
            } else {
                this.normCrop = new float[]{0f, 0f, 1f, 1f};
            }
            this.cropRotDeg = ((rotDeg % 360) + 360) % 360;
            this.drawnFracW = Math.max(0.05f, Math.min(1f, dfW));
            this.drawnFracH = Math.max(0.05f, Math.min(1f, dfH));
            invalidate();
        }
    }

    private void clearDisplayCache() {
        if (displayCacheBmp != null && !displayCacheBmp.isRecycled()) {
            displayCacheBmp.recycle();
        }
        displayCacheBmp = null;
        displayCacheSrc = null;
        displayCacheW = 0;
        displayCacheH = 0;
    }

    @Override
    protected void onDetachedFromWindow() {
        clearRootGestureExclusions();
        super.onDetachedFromWindow();
        clearDisplayCache();
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        updateSystemGestureExclusions();
    }

    private void clearRootGestureExclusions() {
        if (Build.VERSION.SDK_INT < 29) return;
        exclusionActive = false;
        try {
            setSystemGestureExclusionRects(Collections.<Rect>emptyList());
            View root = getRootView();
            if (root != null && root != this) {
                root.setSystemGestureExclusionRects(Collections.<Rect>emptyList());
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Registers a <= 188 dp vertical exclusion band (strictly under Android's 200 dp per-edge
     * WindowManager quota) on both this view and the window root view so left/right crop handle
     * drags on gesture-nav devices (e.g. Pixel 10 Pro) never trigger System Back / app switching.
     */
    private void updateSystemGestureExclusions() {
        if (Build.VERSION.SDK_INT < 29) return;
        int w = getWidth();
        int h = getHeight();
        if (!isAttachedToWindow() || !cropHandlesEnabled || (showCheckHandle && !itemChecked)
                || w <= 0 || h <= 0) {
            clearRootGestureExclusions();
            return;
        }
        try {
            int halfBand = UiHelper.dp(getContext(), 94);
            RectF active = isDraggingCrop ? liveCropViewRect : handleRect;
            int cy = isDraggingCrop
                    ? Math.round(lastTouchY)
                    : Math.round(active.isEmpty() ? h / 2f : active.centerY());
            if (isDraggingCrop) {
                // quantize while dragging so the band does not re-register on every move
                int step = UiHelper.dp(getContext(), 32);
                cy = (cy / step) * step;
            }
            int vy0 = Math.max(0, Math.min(Math.max(0, h - halfBand * 2), cy - halfBand));
            int vy1 = Math.min(h, vy0 + halfBand * 2);
            int viewEdgeW = Math.min(w, UiHelper.dp(getContext(), 72));

            View root = getRootView();
            boolean hasRoot = root != null && root != this && root.getWidth() > 0 && root.getHeight() > 0;
            int rootW = 0;
            int rootH = 0;
            int ry0 = 0;
            if (hasRoot) {
                getLocationInWindow(tmpWinLoc);
                root.getLocationInWindow(tmpRootLoc);
                rootH = root.getHeight();
                rootW = root.getWidth();
                ry0 = Math.max(0, Math.min(Math.max(0, rootH - halfBand * 2),
                        (tmpWinLoc[1] - tmpRootLoc[1]) + vy0));
            }
            int[] last = lastExclusion;
            if (exclusionActive && last[0] == w && last[1] == vy0 && last[2] == vy1
                    && last[3] == (hasRoot ? 1 : 0) && last[4] == rootW && last[5] == rootH
                    && last[6] == ry0) {
                return;
            }
            last[0] = w;
            last[1] = vy0;
            last[2] = vy1;
            last[3] = hasRoot ? 1 : 0;
            last[4] = rootW;
            last[5] = rootH;
            last[6] = ry0;
            exclusionActive = true;

            setSystemGestureExclusionRects(Arrays.asList(
                    new Rect(0, vy0, viewEdgeW, vy1),
                    new Rect(Math.max(0, w - viewEdgeW), vy0, w, vy1)));

            if (hasRoot) {
                int ry1 = Math.min(rootH, ry0 + halfBand * 2);
                int rootEdgeW = Math.min(rootW, UiHelper.dp(getContext(), 68));
                root.setSystemGestureExclusionRects(Arrays.asList(
                        new Rect(0, ry0, rootEdgeW, ry1),
                        new Rect(Math.max(0, rootW - rootEdgeW), ry0, rootW, ry1)));
            }
        } catch (Throwable ignored) {
        }
    }

    /** Updates the rendered label bitmap, physical paper dimensions, and ruler axis labels. */
    public void setLabel(Bitmap bmp, float paperWidthMm, float paperLengthMm,
                         float printableWidthMm, float printableHeightMm,
                         boolean dieCut, boolean roundDieCut,
                         String horizAxisText, String vertAxisText) {
        if (this.printableBmp != bmp) {
            clearDisplayCache();
        }
        this.printableBmp = bmp;
        this.paperWidthMm = Math.max(10f, paperWidthMm);
        this.paperLengthMm = Math.max(10f, paperLengthMm);
        this.printableWidthMm = Math.max(1f, Math.min(this.paperWidthMm, printableWidthMm));
        this.printableHeightMm = Math.max(1f, Math.min(this.paperLengthMm, printableHeightMm));
        this.dieCut = dieCut;
        this.roundDieCut = roundDieCut;
        this.horizAxisText = horizAxisText != null ? horizAxisText : "";
        this.vertAxisText = vertAxisText != null ? vertAxisText : "";
        requestLayout();
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int availW = MeasureSpec.getSize(widthMeasureSpec);
        if (availW <= 0) availW = UiHelper.dp(getContext(), 300);

        int pad = UiHelper.dp(getContext(), 8);
        int sideGutter = UiHelper.dp(getContext(), 26);
        int topGutter = UiHelper.dp(getContext(), 20);
        int maxPaperW = Math.max(UiHelper.dp(getContext(), 64), availW - sideGutter * 2);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int maxPaperH = Math.max(UiHelper.dp(getContext(), 220),
                Math.min(UiHelper.dp(getContext(), 440), screenH - UiHelper.dp(getContext(), 350)));

        float scale = Math.min(maxPaperW / paperWidthMm, maxPaperH / paperLengthMm);
        int paperH = Math.max(UiHelper.dp(getContext(), 48), Math.round(paperLengthMm * scale));
        int desiredH = pad * 2 + topGutter + paperH;
        setMeasuredDimension(availW, resolveSize(desiredH, heightMeasureSpec));
    }

    private void computeBaseSourceSize(int w, int h, float[] outBaseWH) {
        float margin = UiHelper.dp(getContext(), 24);
        float availW = Math.max(UiHelper.dp(getContext(), 48), w - margin * 2f);
        float availH = Math.max(UiHelper.dp(getContext(), 48), h - margin * 2f);
        if (sourceGuideBmp == null || sourceGuideBmp.isRecycled()) {
            outBaseWH[0] = availW;
            outBaseWH[1] = availH;
            return;
        }
        boolean swap = (cropRotDeg == 90 || cropRotDeg == 270);
        float rsw = swap ? sourceGuideBmp.getHeight() : sourceGuideBmp.getWidth();
        float rsh = swap ? sourceGuideBmp.getWidth() : sourceGuideBmp.getHeight();
        float sc = Math.min(availW / Math.max(1f, rsw), availH / Math.max(1f, rsh));
        outBaseWH[0] = rsw * sc;
        outBaseWH[1] = rsh * sc;
    }

    private void clampRectWithOverscroll(float left, float top, float zw, float zh,
                                         int w, int h, float margin, float zoom,
                                         RectF outRect) {
        float availW = Math.max(UiHelper.dp(getContext(), 48), w - margin * 2f);
        float availH = Math.max(UiHelper.dp(getContext(), 48), h - margin * 2f);
        if (zoom <= 1.02f) {
            if (zw <= availW) {
                left = (w - zw) * 0.5f;
            } else {
                left = Math.min(margin, Math.max(w - margin - zw, left));
            }
            if (zh <= availH) {
                top = (h - zh) * 0.5f;
            } else {
                top = Math.min(margin, Math.max(h - margin - zh, top));
            }
        } else {
            float overX = availW * 0.52f;
            float overY = availH * 0.52f;
            float minLeft = (w - margin - overX) - zw;
            float maxLeft = margin + overX;
            left = (minLeft > maxLeft)
                    ? ((w - zw) * 0.5f)
                    : Math.max(minLeft, Math.min(maxLeft, left));
            float minTop = (h - margin - overY) - zh;
            float maxTop = margin + overY;
            top = (minTop > maxTop)
                    ? ((h - zh) * 0.5f)
                    : Math.max(minTop, Math.min(maxTop, top));
        }
        outRect.set(left, top, left + zw, top + zh);
    }

    private void computeIdealDragViewport(int w, int h, float[] rotCrop, RectF outRect) {
        float margin = UiHelper.dp(getContext(), 24);
        float pad4 = Math.min(UiHelper.dp(getContext(), 48), Math.min(w, h) * 0.14f);
        float[] baseWH = tmpBaseWH;
        computeBaseSourceSize(w, h, baseWH);

        float maxBoxW = Math.max(UiHelper.dp(getContext(), 64), w - pad4 * 2f);
        float maxBoxH = Math.max(UiHelper.dp(getContext(), 64), h - pad4 * 2f);
        float zoom = QlLayout.computePreviewPreservingCropZoom(
                rotCrop, baseWH[0], baseWH[1], dragRestCropW, dragRestCropH, maxBoxW, maxBoxH);
        float zw = baseWH[0] * zoom;
        float zh = baseWH[1] * zoom;

        float midU = 0.5f * (rotCrop[0] + rotCrop[2]);
        float midV = 0.5f * (rotCrop[1] + rotCrop[3]);
        float left = (zoom > 1.02f) ? (w * 0.5f - midU * zw) : ((w - zw) * 0.5f);
        float top = (zoom > 1.02f) ? (h * 0.5f - midV * zh) : ((h - zh) * 0.5f);
        clampRectWithOverscroll(left, top, zw, zh, w, h, margin, zoom, outRect);
    }

    private void initAdaptiveDragViewport(int w, int h, float touchX, float touchY, int handle) {
        float[] rotStart = QlLayout.rotateNormalizedCrop(normCrop, cropRotDeg);
        float spanU = Math.max(0.02f, rotStart[2] - rotStart[0]);
        float spanV = Math.max(0.02f, rotStart[3] - rotStart[1]);
        if (!handleRect.isEmpty()) {
            dragRestCropW = handleRect.width();
            dragRestCropH = handleRect.height();
            float sZw = handleRect.width() / spanU;
            float sZh = handleRect.height() / spanV;
            float sL = handleRect.left - rotStart[0] * sZw;
            float sT = handleRect.top - rotStart[1] * sZh;
            animStartPageRect.set(sL, sT, sL + sZw, sT + sZh);
        } else {
            dragRestCropW = 0f;
            dragRestCropH = 0f;
            animStartPageRect.setEmpty();
        }

        computeIdealDragViewport(w, h, rotStart, idealPageRect);
        srcDrawRect.set(idealPageRect);
        dragStartPageW = Math.max(1f, idealPageRect.width());
        dragStartPageH = Math.max(1f, idealPageRect.height());

        if (animStartPageRect.isEmpty()) {
            animStartPageRect.set(srcDrawRect);
        }
        long now = SystemClock.uptimeMillis();
        dragEnterStartMs = now;
        lastDragFrameMs = now;
        lastMoveTimeMs = now;
        smoothedFingerSpeedDpPerSec = 0f;
        smoothedVelXPxPerSec = 0f;
        smoothedVelYPxPerSec = 0f;
        pullAnchorLeftX = touchX;
        pullAnchorRightX = touchX;
        pullAnchorTopY = touchY;
        pullAnchorBottomY = touchY;
        calloutOnLeft = (touchX > w * 0.5f);
    }

    private boolean stepContinuousDragFrame(int w, int h, long nowMs) {
        float dt = (lastDragFrameMs > 0L)
                ? Math.max(0.001f, Math.min(0.05f, (nowMs - lastDragFrameMs) / 1000f))
                : 0.016f;
        lastDragFrameMs = nowMs;
        smoothedFingerSpeedDpPerSec *= (float) Math.exp(-dt / 0.14f);
        float velDecay = (float) Math.exp(-dt / 0.09f);
        smoothedVelXPxPerSec *= velDecay;
        smoothedVelYPxPerSec *= velDecay;

        boolean autoExpanded = false;
        if (activeHandle != BrotherRaster.CROP_HANDLE_NONE
                && (activeHandle & BrotherRaster.CROP_HANDLE_MOVE) == 0) {
            float[] baseWH = tmpBaseWH;
            computeBaseSourceSize(w, h, baseWH);
            float baseW = baseWH[0];
            float baseH = baseWH[1];
            float edgeZone = Math.min(UiHelper.dp(getContext(), 38), Math.min(w, h) * 0.16f);
            float deadzone = UiHelper.dp(getContext(), 8);
            float rampSpan = UiHelper.dp(getContext(), 36);
            float maxHoldSpeedPx = UiHelper.dp(getContext(), 125);
            float curZoom = Math.max(1f, srcDrawRect.width() / Math.max(1f, baseW));
            float du = 0f;
            float dv = 0f;

            if ((activeHandle & BrotherRaster.CROP_HANDLE_LEFT) != 0) {
                du += QlLayout.computeLinearEdgePullDelta(
                        lastTouchX, pullAnchorLeftX, w, true, edgeZone, deadzone, rampSpan,
                        maxHoldSpeedPx, -smoothedVelXPxPerSec, baseW, curZoom, dt);
            }
            if ((activeHandle & BrotherRaster.CROP_HANDLE_RIGHT) != 0) {
                du += QlLayout.computeLinearEdgePullDelta(
                        lastTouchX, pullAnchorRightX, w, false, edgeZone, deadzone, rampSpan,
                        maxHoldSpeedPx, smoothedVelXPxPerSec, baseW, curZoom, dt);
            }
            if ((activeHandle & BrotherRaster.CROP_HANDLE_TOP) != 0) {
                dv += QlLayout.computeLinearEdgePullDelta(
                        lastTouchY, pullAnchorTopY, h, true, edgeZone, deadzone, rampSpan,
                        maxHoldSpeedPx, -smoothedVelYPxPerSec, baseH, curZoom, dt);
            }
            if ((activeHandle & BrotherRaster.CROP_HANDLE_BOTTOM) != 0) {
                dv += QlLayout.computeLinearEdgePullDelta(
                        lastTouchY, pullAnchorBottomY, h, false, edgeZone, deadzone, rampSpan,
                        maxHoldSpeedPx, smoothedVelYPxPerSec, baseH, curZoom, dt);
            }

            if (du != 0f || dv != 0f) {
                float[] next = QlLayout.applyCropHandleDelta(
                        normCrop, cropRotDeg, activeHandle, du, dv, 0.03f);
                if (Math.abs(next[0] - normCrop[0]) > 1e-5f
                        || Math.abs(next[1] - normCrop[1]) > 1e-5f
                        || Math.abs(next[2] - normCrop[2]) > 1e-5f
                        || Math.abs(next[3] - normCrop[3]) > 1e-5f) {
                    normCrop = next;
                    autoExpanded = true;
                }
            }
        }

        float[] rotNow = QlLayout.rotateNormalizedCrop(normCrop, cropRotDeg);
        computeIdealDragViewport(w, h, rotNow, idealPageRect);
        boolean zoomingOut = idealPageRect.width() < srcDrawRect.width() - 0.5f;
        float tau = zoomingOut ? 0.24f : ((smoothedFingerSpeedDpPerSec > 170f) ? 1.15f : 0.34f);
        float alpha = 1f - (float) Math.exp(-dt / tau);

        srcDrawRect.set(
                srcDrawRect.left + (idealPageRect.left - srcDrawRect.left) * alpha,
                srcDrawRect.top + (idealPageRect.top - srcDrawRect.top) * alpha,
                srcDrawRect.right + (idealPageRect.right - srcDrawRect.right) * alpha,
                srcDrawRect.bottom + (idealPageRect.bottom - srcDrawRect.bottom) * alpha);

        float diff = Math.abs(idealPageRect.left - srcDrawRect.left)
                + Math.abs(idealPageRect.top - srcDrawRect.top)
                + Math.abs(idealPageRect.right - srcDrawRect.right)
                + Math.abs(idealPageRect.bottom - srcDrawRect.bottom);
        return autoExpanded || diff > 1.0f;
    }

    private void drawCroppedDetailCallout(Canvas canvas, int w, int h,
                                          float[] rotNorm, float rsw, float rsh) {
        float boxSz = Math.min(UiHelper.dp(getContext(), 138), Math.min(w, h) * 0.42f);
        float cPad = UiHelper.dp(getContext(), 10);
        float hyst = UiHelper.dp(getContext(), 24);
        if (calloutOnLeft && lastTouchX < cPad + boxSz + hyst && lastTouchY < cPad + boxSz + hyst) {
            calloutOnLeft = false;
        } else if (!calloutOnLeft && lastTouchX > w - cPad - boxSz - hyst && lastTouchY < cPad + boxSz + hyst) {
            calloutOnLeft = true;
        }
        float bx = calloutOnLeft ? cPad : (w - cPad - boxSz);
        float by = cPad;
        calloutOuterRect.set(bx, by, bx + boxSz, by + boxSz);

        float sh = UiHelper.dp(getContext(), 2);
        shadowRect.set(calloutOuterRect.left + sh, calloutOuterRect.top + sh,
                calloutOuterRect.right + sh, calloutOuterRect.bottom + sh);
        float rad = UiHelper.dp(getContext(), 10);
        canvas.drawRoundRect(shadowRect, rad, rad, shadowPaint);
        canvas.drawRoundRect(calloutOuterRect, rad, rad, calloutBgPaint);

        float inset = UiHelper.dp(getContext(), 4);
        calloutInnerRect.set(calloutOuterRect.left + inset, calloutOuterRect.top + inset,
                calloutOuterRect.right - inset, calloutOuterRect.bottom - inset);

        float u0 = rotNorm[0], v0 = rotNorm[1], u1 = rotNorm[2], v1 = rotNorm[3];
        float haloU = Math.max(0.02f, (u1 - u0) * 0.22f);
        float haloV = Math.max(0.02f, (v1 - v0) * 0.22f);
        float wu0 = u0 - haloU, wu1 = u1 + haloU;
        float wv0 = v0 - haloV, wv1 = v1 + haloV;
        float midWinU = 0.5f * (wu0 + wu1);
        float midWinV = 0.5f * (wv0 + wv1);
        float winWsrc = Math.max(1f, (wu1 - wu0) * rsw);
        float winHsrc = Math.max(1f, (wv1 - wv0) * rsh);
        float cScale = Math.min(calloutInnerRect.width() / winWsrc,
                calloutInnerRect.height() / winHsrc);

        calloutMatrix.reset();
        calloutMatrix.setTranslate(-sourceGuideBmp.getWidth() / 2f, -sourceGuideBmp.getHeight() / 2f);
        if (cropRotDeg != 0) calloutMatrix.postRotate(cropRotDeg);
        calloutMatrix.postTranslate(-(midWinU - 0.5f) * rsw, -(midWinV - 0.5f) * rsh);
        calloutMatrix.postScale(cScale, cScale);
        calloutMatrix.postTranslate(calloutInnerRect.centerX(), calloutInnerRect.centerY());

        float icl = calloutInnerRect.centerX() + (u0 - midWinU) * rsw * cScale;
        float ict = calloutInnerRect.centerY() + (v0 - midWinV) * rsh * cScale;
        float icr = calloutInnerRect.centerX() + (u1 - midWinU) * rsw * cScale;
        float icb = calloutInnerRect.centerY() + (v1 - midWinV) * rsh * cScale;
        calloutCropRect.set(icl, ict, icr, icb);

        canvas.save();
        canvas.clipRect(calloutInnerRect);
        canvas.drawBitmap(sourceGuideBmp, calloutMatrix, bmpPaint);
        canvas.drawRect(calloutInnerRect.left, calloutInnerRect.top, calloutInnerRect.right, ict, scrimPaint);
        canvas.drawRect(calloutInnerRect.left, icb, calloutInnerRect.right, calloutInnerRect.bottom, scrimPaint);
        canvas.drawRect(calloutInnerRect.left, ict, icl, icb, scrimPaint);
        canvas.drawRect(icr, ict, calloutInnerRect.right, icb, scrimPaint);
        canvas.drawRect(calloutCropRect, cropFramePaint);

        boolean mv = (activeHandle & BrotherRaster.CROP_HANDLE_MOVE) != 0;
        if (mv || (activeHandle & BrotherRaster.CROP_HANDLE_LEFT) != 0) {
            canvas.drawLine(icl, ict, icl, icb, calloutActiveEdgePaint);
        }
        if (mv || (activeHandle & BrotherRaster.CROP_HANDLE_RIGHT) != 0) {
            canvas.drawLine(icr, ict, icr, icb, calloutActiveEdgePaint);
        }
        if (mv || (activeHandle & BrotherRaster.CROP_HANDLE_TOP) != 0) {
            canvas.drawLine(icl, ict, icr, ict, calloutActiveEdgePaint);
        }
        if (mv || (activeHandle & BrotherRaster.CROP_HANDLE_BOTTOM) != 0) {
            canvas.drawLine(icl, icb, icr, icb, calloutActiveEdgePaint);
        }
        canvas.restore();
        canvas.drawRoundRect(calloutOuterRect, rad, rad, calloutBorderPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float corner = UiHelper.dp(getContext(), 10);
        backdropRect.set(0, 0, w, h);
        canvas.drawRoundRect(backdropRect, corner, corner, backdropPaint);

        // Live 60-fps adaptive-zoomed rotated source-context view while user drags a crop handle
        if (isDraggingCrop && sourceGuideBmp != null && !sourceGuideBmp.isRecycled()) {
            long nowMs = SystemClock.uptimeMillis();
            if (srcDrawRect.isEmpty()) {
                initAdaptiveDragViewport(w, h, lastTouchX, lastTouchY, activeHandle);
            }
            boolean keepAnimating = stepContinuousDragFrame(w, h, nowMs);
            float t = (dragEnterStartMs > 0L)
                    ? Math.min(1f, (nowMs - dragEnterStartMs) / 150f) : 1f;
            float ease = 1f - (1f - t) * (1f - t) * (1f - t);
            if (t < 1f) {
                drawPageRect.set(
                        animStartPageRect.left + (srcDrawRect.left - animStartPageRect.left) * ease,
                        animStartPageRect.top + (srcDrawRect.top - animStartPageRect.top) * ease,
                        animStartPageRect.right + (srcDrawRect.right - animStartPageRect.right) * ease,
                        animStartPageRect.bottom + (srcDrawRect.bottom - animStartPageRect.bottom) * ease);
                keepAnimating = true;
            } else {
                drawPageRect.set(srcDrawRect);
            }
            if (keepAnimating) {
                postInvalidateOnAnimation();
            }

            boolean swap = (cropRotDeg == 90 || cropRotDeg == 270);
            float rsw = swap ? sourceGuideBmp.getHeight() : sourceGuideBmp.getWidth();
            float rsh = swap ? sourceGuideBmp.getWidth() : sourceGuideBmp.getHeight();
            srcMatrix.reset();
            srcMatrix.setTranslate(-sourceGuideBmp.getWidth() / 2f, -sourceGuideBmp.getHeight() / 2f);
            if (cropRotDeg != 0) srcMatrix.postRotate(cropRotDeg);
            srcMatrix.postScale(drawPageRect.width() / Math.max(1f, rsw),
                    drawPageRect.height() / Math.max(1f, rsh));
            srcMatrix.postTranslate(drawPageRect.centerX(), drawPageRect.centerY());

            canvas.save();
            canvas.clipRect(backdropRect);
            canvas.drawBitmap(sourceGuideBmp, srcMatrix, bmpPaint);

            float[] rotNorm = QlLayout.rotateNormalizedCrop(normCrop, cropRotDeg);
            float cl = drawPageRect.left + rotNorm[0] * drawPageRect.width();
            float ct = drawPageRect.top + rotNorm[1] * drawPageRect.height();
            float cr = drawPageRect.left + rotNorm[2] * drawPageRect.width();
            float cb = drawPageRect.top + rotNorm[3] * drawPageRect.height();
            liveCropViewRect.set(cl, ct, cr, cb);

            // Dim outside the live crop rectangle across the clipped card
            canvas.drawRect(0f, 0f, w, ct, scrimPaint);
            canvas.drawRect(0f, cb, w, h, scrimPaint);
            canvas.drawRect(0f, ct, cl, cb, scrimPaint);
            canvas.drawRect(cr, ct, w, cb, scrimPaint);

            // Full-card extended alignment hairlines along active dragged edge(s)
            boolean moveAll = (activeHandle & BrotherRaster.CROP_HANDLE_MOVE) != 0;
            if (moveAll || (activeHandle & BrotherRaster.CROP_HANDLE_LEFT) != 0) {
                canvas.drawLine(cl, 0f, cl, h, activeGuidePaint);
            }
            if (moveAll || (activeHandle & BrotherRaster.CROP_HANDLE_RIGHT) != 0) {
                canvas.drawLine(cr, 0f, cr, h, activeGuidePaint);
            }
            if (moveAll || (activeHandle & BrotherRaster.CROP_HANDLE_TOP) != 0) {
                canvas.drawLine(0f, ct, w, ct, activeGuidePaint);
            }
            if (moveAll || (activeHandle & BrotherRaster.CROP_HANDLE_BOTTOM) != 0) {
                canvas.drawLine(0f, cb, w, cb, activeGuidePaint);
            }

            // Rule-of-thirds guides inside active crop
            float cw3 = liveCropViewRect.width() / 3f;
            float ch3 = liveCropViewRect.height() / 3f;
            canvas.drawLine(cl + cw3, ct, cl + cw3, cb, gridPaint);
            canvas.drawLine(cl + cw3 * 2f, ct, cl + cw3 * 2f, cb, gridPaint);
            canvas.drawLine(cl, ct + ch3, cr, ct + ch3, gridPaint);
            canvas.drawLine(cl, ct + ch3 * 2f, cr, ct + ch3 * 2f, gridPaint);

            drawCropHandles(canvas, liveCropViewRect);

            // Automatic unobstructed opposite-corner zoomed callout when crop is small or occluded by finger
            float minCropDim = Math.min(liveCropViewRect.width(), liveCropViewRect.height());
            boolean upperOrLeftGrab = (activeHandle & (BrotherRaster.CROP_HANDLE_TOP
                    | BrotherRaster.CROP_HANDLE_LEFT | BrotherRaster.CROP_HANDLE_MOVE)) != 0;
            if (minCropDim < UiHelper.dp(getContext(), 115)
                    || (upperOrLeftGrab && minCropDim < UiHelper.dp(getContext(), 155))) {
                drawCroppedDetailCallout(canvas, w, h, rotNorm, rsw, rsh);
            }

            canvas.restore();
            updateSystemGestureExclusions();
            return;
        }

        float pad = UiHelper.dp(getContext(), 8);
        float sideGutter = UiHelper.dp(getContext(), 26);
        float topGutter = UiHelper.dp(getContext(), 20);

        float availPaperW = Math.max(UiHelper.dp(getContext(), 40), w - sideGutter * 2);
        float availPaperH = Math.max(UiHelper.dp(getContext(), 40), h - pad * 2 - topGutter);
        float scale = Math.min(availPaperW / paperWidthMm, availPaperH / paperLengthMm);
        float paperW = paperWidthMm * scale;
        float paperH = paperLengthMm * scale;

        float paperLeft = (w - paperW) / 2f;
        float paperTop = pad + topGutter + (availPaperH - paperH) / 2f;
        paperRect.set(paperLeft, paperTop, paperLeft + paperW, paperTop + paperH);

        // Subtle drop shadow under paper
        float shOff = UiHelper.dp(getContext(), 2);
        shadowRect.set(paperRect.left + shOff, paperRect.top + shOff,
                paperRect.right + shOff, paperRect.bottom + shOff);

        float paperRadius = roundDieCut ? (Math.min(paperW, paperH) / 2f)
                : (dieCut ? UiHelper.dp(getContext(), 6) : UiHelper.dp(getContext(), 2));
        canvas.drawRoundRect(shadowRect, paperRadius, paperRadius, shadowPaint);
        canvas.drawRoundRect(paperRect, paperRadius, paperRadius, paperPaint);

        // Draw printable thermal bitmap inside exact physical margins
        if (printableBmp != null && !printableBmp.isRecycled()) {
            float cw = printableWidthMm * scale;
            float ch = printableHeightMm * scale;
            float cl = paperRect.left + (paperW - cw) / 2f;
            float ct = paperRect.top + (paperH - ch) / 2f;
            int targetL = Math.round(cl);
            int targetT = Math.round(ct);
            int targetW = Math.max(1, Math.round(cw));
            int targetH = Math.max(1, Math.round(ch));
            contentRect.set(targetL, targetT, targetL + targetW, targetT + targetH);

            int srcW = printableBmp.getWidth();
            int srcH = printableBmp.getHeight();
            if (displayCacheBmp == null || displayCacheBmp.isRecycled()
                    || displayCacheSrc != printableBmp
                    || displayCacheW != targetW || displayCacheH != targetH) {
                clearDisplayCache();
                int[] srcPx = new int[srcW * srcH];
                printableBmp.getPixels(srcPx, 0, srcW, 0, 0, srcW, srcH);
                int[] dstPx = BrotherRaster.downsamplePreviewArgb(
                        srcPx, srcW, srcH, targetW, targetH);
                displayCacheBmp = Bitmap.createBitmap(
                        dstPx, targetW, targetH, Bitmap.Config.ARGB_8888);
                displayCacheSrc = printableBmp;
                displayCacheW = targetW;
                displayCacheH = targetH;
            }
            canvas.drawBitmap(displayCacheBmp, targetL, targetT, null);
        }

        // Paper border (and subtle dashed cut-edge indicators for continuous roll)
        canvas.drawRoundRect(paperRect, paperRadius, paperRadius, borderPaint);
        if (!dieCut) {
            canvas.drawLine(paperRect.left, paperRect.top, paperRect.right, paperRect.top, cutLinePaint);
            canvas.drawLine(paperRect.left, paperRect.bottom, paperRect.right, paperRect.bottom, cutLinePaint);
        }

        // Default-visible corner & edge crop handles framing the active printed content region
        if (cropHandlesEnabled && (!showCheckHandle || itemChecked)
                && printableBmp != null && !printableBmp.isRecycled()) {
            float hw = contentRect.width() * drawnFracW;
            float hh = contentRect.height() * drawnFracH;
            float hl = contentRect.centerX() - hw / 2f;
            float ht = contentRect.centerY() - hh / 2f;
            handleRect.set(hl, ht, hl + hw, ht + hh);
            drawCropHandles(canvas, handleRect);
        }

        // Dimmed skipped overlay when unchecked
        if (showCheckHandle && !itemChecked) {
            canvas.drawRoundRect(paperRect, paperRadius, paperRadius, skippedScrimPaint);
            float tw = skippedTextPaint.measureText(skippedLabel);
            float pw = tw + UiHelper.dp(getContext(), 18);
            float ph = UiHelper.dp(getContext(), 26);
            float pcx = paperRect.centerX();
            float pcy = paperRect.centerY();
            skippedPillRect.set(pcx - pw / 2f, pcy - ph / 2f, pcx + pw / 2f, pcy + ph / 2f);
            canvas.drawRoundRect(skippedPillRect, ph / 2f, ph / 2f, skippedPillPaint);
            Paint.FontMetrics fmSkip = skippedTextPaint.getFontMetrics();
            canvas.drawText(skippedLabel, pcx, pcy - (fmSkip.ascent + fmSkip.descent) / 2f, skippedTextPaint);
        }

        // Interactive top-right corner check badge (per-label / per-page selection)
        if (showCheckHandle) {
            float badgeSz = UiHelper.dp(getContext(), 28);
            float bMargin = UiHelper.dp(getContext(), 8);
            float bl = w - bMargin - badgeSz;
            float bt = bMargin;
            checkBadgeRect.set(bl, bt, bl + badgeSz, bt + badgeSz);
            float br = UiHelper.dp(getContext(), 8);
            if (itemChecked) {
                canvas.drawRoundRect(checkBadgeRect, br, br, checkFillPaint);
                canvas.drawRoundRect(checkBadgeRect, br, br, handlePillHaloPaint);
                float cx = checkBadgeRect.centerX();
                float cy = checkBadgeRect.centerY();
                float ck = badgeSz * 0.24f;
                canvas.drawLine(cx - ck, cy, cx - ck * 0.2f, cy + ck * 0.78f, checkMarkPaint);
                canvas.drawLine(cx - ck * 0.2f, cy + ck * 0.78f, cx + ck, cy - ck * 0.72f, checkMarkPaint);
            } else {
                canvas.drawRoundRect(checkBadgeRect, br, br, checkUncheckedPaint);
                canvas.drawRoundRect(checkBadgeRect, br, br, checkStrokePaint);
            }
        }

        // Horizontal width axis guide (above paper)
        if (!horizAxisText.isEmpty()) {
            float axisY = paperRect.top - UiHelper.dp(getContext(), 9);
            float tick = UiHelper.dp(getContext(), 3);
            float textSz = UiHelper.dp(getContext(), 10);
            axisTextPaint.setTextSize(textSz);
            float txtW = axisTextPaint.measureText(horizAxisText);
            if (txtW > paperW - UiHelper.dp(getContext(), 8)) {
                axisTextPaint.setTextSize(UiHelper.dp(getContext(), 8));
                txtW = axisTextPaint.measureText(horizAxisText);
            }
            float cx = paperRect.centerX();
            float gapHalf = txtW / 2f + UiHelper.dp(getContext(), 4);
            canvas.drawLine(paperRect.left, axisY - tick, paperRect.left, axisY + tick, axisPaint);
            canvas.drawLine(paperRect.right, axisY - tick, paperRect.right, axisY + tick, axisPaint);
            if (cx - gapHalf > paperRect.left + 2) {
                canvas.drawLine(paperRect.left, axisY, cx - gapHalf, axisY, axisPaint);
            }
            if (cx + gapHalf < paperRect.right - 2) {
                canvas.drawLine(cx + gapHalf, axisY, paperRect.right, axisY, axisPaint);
            }
            Paint.FontMetrics fm = axisTextPaint.getFontMetrics();
            float baseY = axisY - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(horizAxisText, cx, baseY, axisTextPaint);
        }

        // Vertical length axis guide (left of paper, tiny characters stacked vertically)
        if (!vertAxisText.isEmpty()) {
            float axisX = paperRect.left - UiHelper.dp(getContext(), 13);
            float tick = UiHelper.dp(getContext(), 3);
            int nChars = vertAxisText.length();
            float maxTextH = Math.max(UiHelper.dp(getContext(), 20), paperH - UiHelper.dp(getContext(), 14));
            float textSz = Math.min(UiHelper.dp(getContext(), 10),
                    Math.max(UiHelper.dp(getContext(), 7), maxTextH / Math.max(1, nChars * 1.15f)));
            axisTextPaint.setTextSize(textSz);
            float lineStep = textSz * 1.08f;
            float blockH = nChars * lineStep;
            float cy = paperRect.centerY();
            float gapTop = cy - blockH / 2f - UiHelper.dp(getContext(), 3);
            float gapBot = cy + blockH / 2f + UiHelper.dp(getContext(), 3);

            canvas.drawLine(axisX - tick, paperRect.top, axisX + tick, paperRect.top, axisPaint);
            canvas.drawLine(axisX - tick, paperRect.bottom, axisX + tick, paperRect.bottom, axisPaint);
            if (gapTop > paperRect.top + 2) {
                canvas.drawLine(axisX, paperRect.top, axisX, gapTop, axisPaint);
            }
            if (gapBot < paperRect.bottom - 2) {
                canvas.drawLine(axisX, gapBot, axisX, paperRect.bottom, axisPaint);
            }
            Paint.FontMetrics fm = axisTextPaint.getFontMetrics();
            float startY = cy - blockH / 2f + lineStep / 2f - (fm.ascent + fm.descent) / 2f;
            for (int i = 0; i < nChars; i++) {
                canvas.drawText(vertAxisText, i, i + 1,
                        axisX, startY + i * lineStep, axisTextPaint);
            }
        }
        updateSystemGestureExclusions();
    }

    private void drawCropHandles(Canvas canvas, RectF r) {
        canvas.drawRect(r, cropFramePaint);

        float arm = Math.min(UiHelper.dp(getContext(), 14),
                Math.min(r.width(), r.height()) * 0.28f);
        arm = Math.max(UiHelper.dp(getContext(), 6), arm);
        float out = UiHelper.dp(getContext(), 2);

        // 4 Outward-hugging Corner L-brackets (keeps interior QR finder squares 100% uncovered)
        drawCornerBracket(canvas, r.left - out, r.top - out, 1f, 1f, arm, handleHaloPaint);
        drawCornerBracket(canvas, r.right + out, r.top - out, -1f, 1f, arm, handleHaloPaint);
        drawCornerBracket(canvas, r.right + out, r.bottom + out, -1f, -1f, arm, handleHaloPaint);
        drawCornerBracket(canvas, r.left - out, r.bottom + out, 1f, -1f, arm, handleHaloPaint);

        drawCornerBracket(canvas, r.left - out, r.top - out, 1f, 1f, arm, handleAccentPaint);
        drawCornerBracket(canvas, r.right + out, r.top - out, -1f, 1f, arm, handleAccentPaint);
        drawCornerBracket(canvas, r.right + out, r.bottom + out, -1f, -1f, arm, handleAccentPaint);
        drawCornerBracket(canvas, r.left - out, r.bottom + out, 1f, -1f, arm, handleAccentPaint);

        // 4 Mid-edge pill handles
        float pillLong = Math.min(UiHelper.dp(getContext(), 16), Math.min(r.width(), r.height()) * 0.26f);
        pillLong = Math.max(UiHelper.dp(getContext(), 8), pillLong);
        float pillShort = UiHelper.dp(getContext(), 5);
        float pillRad = pillShort / 2f;

        // Top & Bottom edge pills
        drawEdgePill(canvas, r.centerX(), r.top, pillLong, pillShort, pillRad);
        drawEdgePill(canvas, r.centerX(), r.bottom, pillLong, pillShort, pillRad);
        // Left & Right edge pills
        drawEdgePill(canvas, r.left, r.centerY(), pillShort, pillLong, pillRad);
        drawEdgePill(canvas, r.right, r.centerY(), pillShort, pillLong, pillRad);
    }

    private static void drawCornerBracket(Canvas canvas, float cx, float cy,
                                          float dx, float dy, float arm, Paint p) {
        canvas.drawLine(cx, cy, cx + dx * arm, cy, p);
        canvas.drawLine(cx, cy, cx, cy + dy * arm, p);
    }

    private void drawEdgePill(Canvas canvas, float cx, float cy, float w, float h, float rad) {
        pillRect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
        canvas.drawRoundRect(pillRect, rad, rad, handlePillHaloPaint);
        canvas.drawRoundRect(pillRect, rad, rad, handleFillPaint);
    }

    private int hitTestHandles(RectF r, float x, float y) {
        if (r.width() < 4f || r.height() < 4f) return BrotherRaster.CROP_HANDLE_NONE;
        float cRad = UiHelper.dp(getContext(), 26);
        float cRadSq = cRad * cRad;
        // Corners checked first so diagonal drags always take priority over edge drags
        if (distSq(x, y, r.left, r.top) <= cRadSq) {
            return BrotherRaster.CROP_HANDLE_LEFT | BrotherRaster.CROP_HANDLE_TOP;
        }
        if (distSq(x, y, r.right, r.top) <= cRadSq) {
            return BrotherRaster.CROP_HANDLE_RIGHT | BrotherRaster.CROP_HANDLE_TOP;
        }
        if (distSq(x, y, r.right, r.bottom) <= cRadSq) {
            return BrotherRaster.CROP_HANDLE_RIGHT | BrotherRaster.CROP_HANDLE_BOTTOM;
        }
        if (distSq(x, y, r.left, r.bottom) <= cRadSq) {
            return BrotherRaster.CROP_HANDLE_LEFT | BrotherRaster.CROP_HANDLE_BOTTOM;
        }
        float eRad = UiHelper.dp(getContext(), 20);
        if (Math.abs(y - r.top) <= eRad && x >= r.left - eRad && x <= r.right + eRad) {
            return BrotherRaster.CROP_HANDLE_TOP;
        }
        if (Math.abs(y - r.bottom) <= eRad && x >= r.left - eRad && x <= r.right + eRad) {
            return BrotherRaster.CROP_HANDLE_BOTTOM;
        }
        if (Math.abs(x - r.left) <= eRad && y >= r.top - eRad && y <= r.bottom + eRad) {
            return BrotherRaster.CROP_HANDLE_LEFT;
        }
        if (Math.abs(x - r.right) <= eRad && y >= r.top - eRad && y <= r.bottom + eRad) {
            return BrotherRaster.CROP_HANDLE_RIGHT;
        }
        if (r.contains(x, y)) {
            return BrotherRaster.CROP_HANDLE_MOVE;
        }
        return BrotherRaster.CROP_HANDLE_NONE;
    }

    private static float distSq(float x0, float y0, float x1, float y1) {
        float dx = x0 - x1;
        float dy = y0 - y1;
        return dx * dx + dy * dy;
    }

    private boolean hitTestCheckBadge(float x, float y) {
        if (!showCheckHandle || checkBadgeRect.isEmpty()) return false;
        float pad = UiHelper.dp(getContext(), 12);
        return x >= checkBadgeRect.left - pad && x <= checkBadgeRect.right + pad
                && y >= checkBadgeRect.top - pad && y <= checkBadgeRect.bottom + pad;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (showCheckHandle) {
            if (action == MotionEvent.ACTION_DOWN && hitTestCheckBadge(event.getX(), event.getY())) {
                pressingCheckBadge = true;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            if (pressingCheckBadge) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    pressingCheckBadge = false;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    if (action == MotionEvent.ACTION_UP && hitTestCheckBadge(event.getX(), event.getY())) {
                        itemChecked = !itemChecked;
                        invalidate();
                        if (checkToggleListener != null) {
                            checkToggleListener.onItemCheckToggled(itemChecked);
                        }
                    }
                }
                return true;
            }
        }
        if (!cropHandlesEnabled || (showCheckHandle && !itemChecked)
                || printableBmp == null || printableBmp.isRecycled()) {
            return super.onTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_DOWN) {
            int hit = hitTestHandles(handleRect, event.getX(), event.getY());
            if (hit == BrotherRaster.CROP_HANDLE_NONE) {
                return false;
            }
            activeHandle = hit;
            isDraggingCrop = true;
            lastTouchX = event.getX();
            lastTouchY = event.getY();
            initAdaptiveDragViewport(getWidth(), getHeight(), lastTouchX, lastTouchY, activeHandle);
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            updateSystemGestureExclusions();
            invalidate();
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE && isDraggingCrop) {
            float curX = event.getX();
            float curY = event.getY();
            float rawDx = curX - lastTouchX;
            float rawDy = curY - lastTouchY;
            long nowMs = SystemClock.uptimeMillis();
            float dtMove = Math.max(0.008f, Math.min(0.10f, (nowMs - lastMoveTimeMs) / 1000f));
            lastMoveTimeMs = nowMs;
            float density = Math.max(0.75f, getResources().getDisplayMetrics().density);
            float instDpPerSec = ((float) Math.hypot(rawDx, rawDy) / density) / dtMove;
            smoothedFingerSpeedDpPerSec = smoothedFingerSpeedDpPerSec * 0.65f + instDpPerSec * 0.35f;
            smoothedVelXPxPerSec = smoothedVelXPxPerSec * 0.55f + (rawDx / dtMove) * 0.45f;
            smoothedVelYPxPerSec = smoothedVelYPxPerSec * 0.55f + (rawDy / dtMove) * 0.45f;

            float edgeZone = Math.min(UiHelper.dp(getContext(), 38),
                    Math.min(getWidth(), getHeight()) * 0.16f);
            if (curX > pullAnchorLeftX) pullAnchorLeftX = Math.min(edgeZone, curX);
            if (curX < pullAnchorRightX) pullAnchorRightX = Math.max(getWidth() - edgeZone, curX);
            if (curY > pullAnchorTopY) pullAnchorTopY = Math.min(edgeZone, curY);
            if (curY < pullAnchorBottomY) pullAnchorBottomY = Math.max(getHeight() - edgeZone, curY);

            float curDrawW = Math.max(1f, drawPageRect.isEmpty() ? srcDrawRect.width() : drawPageRect.width());
            float curDrawH = Math.max(1f, drawPageRect.isEmpty() ? srcDrawRect.height() : drawPageRect.height());
            boolean expandingX = ((activeHandle & BrotherRaster.CROP_HANDLE_LEFT) != 0 && rawDx < 0f)
                    || ((activeHandle & BrotherRaster.CROP_HANDLE_RIGHT) != 0 && rawDx > 0f);
            boolean expandingY = ((activeHandle & BrotherRaster.CROP_HANDLE_TOP) != 0 && rawDy < 0f)
                    || ((activeHandle & BrotherRaster.CROP_HANDLE_BOTTOM) != 0 && rawDy > 0f);
            float sdW = (expandingX && dragStartPageW > curDrawW)
                    ? (float) (Math.pow(curDrawW, 0.72) * Math.pow(dragStartPageW, 0.28))
                    : curDrawW;
            float sdH = (expandingY && dragStartPageH > curDrawH)
                    ? (float) (Math.pow(curDrawH, 0.72) * Math.pow(dragStartPageH, 0.28))
                    : curDrawH;
            float stepDu = rawDx / Math.max(1f, sdW);
            float stepDv = rawDy / Math.max(1f, sdH);
            lastTouchX = curX;
            lastTouchY = curY;
            normCrop = QlLayout.applyCropHandleDelta(
                    normCrop, cropRotDeg, activeHandle, stepDu, stepDv, 0.03f);
            updateSystemGestureExclusions();
            invalidate();
            return true;
        }
        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && isDraggingCrop) {
            isDraggingCrop = false;
            activeHandle = BrotherRaster.CROP_HANDLE_NONE;
            dragEnterStartMs = 0L;
            lastDragFrameMs = 0L;
            smoothedFingerSpeedDpPerSec = 0f;
            smoothedVelXPxPerSec = 0f;
            smoothedVelYPxPerSec = 0f;
            dragStartPageW = 0f;
            dragStartPageH = 0f;
            srcDrawRect.setEmpty();
            drawPageRect.setEmpty();
            idealPageRect.setEmpty();
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            updateSystemGestureExclusions();
            invalidate();
            if (action == MotionEvent.ACTION_UP && cropChangeListener != null) {
                cropChangeListener.onCropChanged(normCrop.clone());
            }
            return true;
        }
        return super.onTouchEvent(event);
    }
}
