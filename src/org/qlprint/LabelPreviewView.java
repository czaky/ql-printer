package org.qlprint;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Realistic physical thermal label preview canvas:
 *   - Renders the white label paper in its exact physical aspect ratio (paperWidthMm : paperLengthMm),
 *     centered on a subtle backdrop so portrait strips look like real portrait labels.
 *   - Places the WYSIWYG raster bitmap inside its true physical printable margins.
 *   - Draws a horizontal width ruler guide along the top edge and a vertical length ruler guide
 *     along the left edge with tiny characters stacked vertically one on top of another.
 */
public class LabelPreviewView extends View {

    private Bitmap printableBmp;
    private float paperWidthMm = 62f;
    private float paperLengthMm = 100f;
    private float printableWidthMm = 58.9f;
    private float printableHeightMm = 94f;
    private boolean dieCut = false;
    private boolean roundDieCut = false;
    private String horizAxisText = "";
    private String vertAxisText = "";

    private final Paint backdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paperPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cutLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private final RectF backdropRect = new RectF();
    private final RectF paperRect = new RectF();
    private final RectF shadowRect = new RectF();
    private final RectF contentRect = new RectF();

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
    }

    /** Updates the rendered label bitmap, physical paper dimensions, and ruler axis labels. */
    public void setLabel(Bitmap bmp, float paperWidthMm, float paperLengthMm,
                         float printableWidthMm, float printableHeightMm,
                         boolean dieCut, boolean roundDieCut,
                         String horizAxisText, String vertAxisText) {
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

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float pad = UiHelper.dp(getContext(), 8);
        float sideGutter = UiHelper.dp(getContext(), 26);
        float topGutter = UiHelper.dp(getContext(), 20);
        float corner = UiHelper.dp(getContext(), 10);

        backdropRect.set(0, 0, w, h);
        canvas.drawRoundRect(backdropRect, corner, corner, backdropPaint);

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
            contentRect.set(cl, ct, cl + cw, ct + ch);
            canvas.drawBitmap(printableBmp, null, contentRect, bmpPaint);
        }

        // Paper border (and subtle dashed cut-edge indicators for continuous roll)
        canvas.drawRoundRect(paperRect, paperRadius, paperRadius, borderPaint);
        if (!dieCut) {
            canvas.drawLine(paperRect.left, paperRect.top, paperRect.right, paperRect.top, cutLinePaint);
            canvas.drawLine(paperRect.left, paperRect.bottom, paperRect.right, paperRect.bottom, cutLinePaint);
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
            // Left & right ticks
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

            // Top & bottom ticks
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
                canvas.drawText(String.valueOf(vertAxisText.charAt(i)),
                        axisX, startY + i * lineStep, axisTextPaint);
            }
        }
    }
}
