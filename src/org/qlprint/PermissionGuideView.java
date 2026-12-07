package org.qlprint;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Pure-Canvas Day/Night-aware miniature Android Settings walkthrough shown inside the
 * Setup & Permissions dialog. Visually illustrates where to tap for:
 *   1. Android 13+ sideloaded APK unlock: App info -> top-right ⋮ -> Allow restricted settings
 *   2. Enabling the "Display over other apps" toggle switch for QL-Printer
 *
 * Zero bitmap bloat; automatically localized and scaled to screen density / font scale.
 */
public class PermissionGuideView extends View {

    private boolean showRestrictedStep = true;
    private boolean overlayGranted = false;

    private final Paint cardBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPrimaryPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textSecondaryPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint warnRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint okBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint okFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whitePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmpRect = new RectF();

    public PermissionGuideView(Context context) {
        super(context);
        initPaints(context);
    }

    private void initPaints(Context c) {
        cardBgPaint.setStyle(Paint.Style.FILL);
        cardBgPaint.setColor(UiHelper.color(c, R.color.bg_card));

        cardStrokePaint.setStyle(Paint.Style.STROKE);
        cardStrokePaint.setStrokeWidth(Math.max(1.5f, UiHelper.dp(c, 1)));
        cardStrokePaint.setColor(UiHelper.color(c, R.color.stroke_card));

        barPaint.setStyle(Paint.Style.FILL);
        barPaint.setColor(UiHelper.color(c, R.color.bg_subpanel));

        textPrimaryPaint.setColor(UiHelper.color(c, R.color.text_primary));
        textPrimaryPaint.setTypeface(Typeface.DEFAULT_BOLD);

        textSecondaryPaint.setColor(UiHelper.color(c, R.color.text_secondary));
        textSecondaryPaint.setTypeface(Typeface.DEFAULT);

        accentPaint.setStyle(Paint.Style.FILL);
        accentPaint.setColor(UiHelper.color(c, R.color.accent));

        accentStrokePaint.setStyle(Paint.Style.STROKE);
        accentStrokePaint.setStrokeWidth(Math.max(2f, UiHelper.dp(c, 2)));
        accentStrokePaint.setColor(UiHelper.color(c, R.color.accent));

        warnRingPaint.setStyle(Paint.Style.STROKE);
        warnRingPaint.setStrokeWidth(Math.max(2.5f, UiHelper.dp(c, 2)));
        warnRingPaint.setColor(UiHelper.color(c, R.color.status_warn_fg));

        okBgPaint.setStyle(Paint.Style.FILL);
        okBgPaint.setColor(UiHelper.color(c, R.color.status_ok_bg));

        okFgPaint.setColor(UiHelper.color(c, R.color.status_ok_fg));
        okFgPaint.setTypeface(Typeface.DEFAULT_BOLD);

        whitePaint.setStyle(Paint.Style.FILL);
        whitePaint.setColor(UiHelper.color(c, R.color.accent_text));
        whitePaint.setTypeface(Typeface.DEFAULT_BOLD);
    }

    public void setState(boolean showRestrictedStep, boolean overlayGranted) {
        if (this.showRestrictedStep != showRestrictedStep || this.overlayGranted != overlayGranted) {
            this.showRestrictedStep = showRestrictedStep;
            this.overlayGranted = overlayGranted;
            requestLayout();
            invalidate();
        }
    }

    private boolean isStacked(int widthPx) {
        if (!showRestrictedStep) return false;
        return widthPx < UiHelper.dp(getContext(), 290) || UiHelper.fontScale(getContext()) >= 1.35f;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        if (w <= 0) w = UiHelper.dp(getContext(), 300);
        int desiredH;
        if (!showRestrictedStep) {
            desiredH = UiHelper.dp(getContext(), 116);
        } else if (isStacked(w)) {
            desiredH = UiHelper.dp(getContext(), 264);
        } else {
            desiredH = UiHelper.dp(getContext(), 138);
        }
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        Context c = getContext();
        float pad = UiHelper.dp(c, 2);
        float gap = UiHelper.dp(c, 8);

        if (!showRestrictedStep) {
            drawOverlayCard(canvas, pad, pad, w - pad, h - pad, overlayGranted);
            return;
        }
        if (isStacked(w)) {
            float mid = (h - gap) / 2f;
            drawRestrictedCard(canvas, pad, pad, w - pad, mid);
            drawOverlayCard(canvas, pad, mid + gap, w - pad, h - pad, overlayGranted);
        } else {
            float mid = (w - gap) / 2f;
            drawRestrictedCard(canvas, pad, pad, mid, h - pad);
            drawOverlayCard(canvas, mid + gap, pad, w - pad, h - pad, overlayGranted);
        }
    }

    /** Mini Android Settings screen 1: App info -> top-right ⋮ -> Allow restricted settings. */
    private void drawRestrictedCard(Canvas canvas, float l, float t, float r, float b) {
        Context c = getContext();
        float rad = UiHelper.dp(c, 10);
        float pad = UiHelper.dp(c, 8);
        float hdrH = UiHelper.dp(c, 26);

        tmpRect.set(l, t, r, b);
        canvas.drawRoundRect(tmpRect, rad, rad, cardBgPaint);
        canvas.drawRoundRect(tmpRect, rad, rad, cardStrokePaint);

        // Mini top bar
        tmpRect.set(l + 1, t + 1, r - 1, t + hdrH);
        canvas.drawRoundRect(tmpRect, rad - 1, rad - 1, barPaint);

        float hdrTextSz = UiHelper.dp(c, 10);
        textPrimaryPaint.setTextSize(hdrTextSz);
        textPrimaryPaint.setTextAlign(Paint.Align.LEFT);
        String hdr = fitText(c.getString(R.string.guide_card1_hdr), textPrimaryPaint, (r - l) - UiHelper.dp(c, 34));
        canvas.drawText(hdr, l + pad, t + hdrH * 0.68f, textPrimaryPaint);

        // Highlighted top-right ⋮ 3-dot icon
        float dotX = r - UiHelper.dp(c, 14);
        float dotCy = t + hdrH * 0.5f;
        float dotR = Math.max(1.5f, UiHelper.dp(c, 2) * 0.75f);
        float dotGap = UiHelper.dp(c, 4);
        canvas.drawCircle(dotX, dotCy - dotGap, dotR, textPrimaryPaint);
        canvas.drawCircle(dotX, dotCy, dotR, textPrimaryPaint);
        canvas.drawCircle(dotX, dotCy + dotGap, dotR, textPrimaryPaint);
        canvas.drawCircle(dotX, dotCy, UiHelper.dp(c, 10), warnRingPaint);

        // Mini app row (QL-Printer)
        float rowY = t + hdrH + UiHelper.dp(c, 16);
        float iconSz = UiHelper.dp(c, 14);
        tmpRect.set(l + pad, rowY - iconSz * 0.72f, l + pad + iconSz, rowY + iconSz * 0.28f);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 3), UiHelper.dp(c, 3), accentPaint);
        textSecondaryPaint.setTextSize(UiHelper.dp(c, 10));
        textSecondaryPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(c.getString(R.string.app_name), l + pad + iconSz + UiHelper.dp(c, 6), rowY, textSecondaryPaint);

        // Pop-down overflow menu box highlighting "Allow restricted settings"
        float menuTop = t + hdrH + UiHelper.dp(c, 28);
        float menuBot = Math.min(b - pad, menuTop + UiHelper.dp(c, 34));
        float menuLeft = l + pad;
        float menuRight = r - pad;
        tmpRect.set(menuLeft, menuTop, menuRight, menuBot);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 7), UiHelper.dp(c, 7), okBgPaint);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 7), UiHelper.dp(c, 7), accentStrokePaint);

        okFgPaint.setTextSize(UiHelper.dp(c, 10));
        okFgPaint.setTextAlign(Paint.Align.CENTER);
        String menuTxt = fitText("\u2714 " + c.getString(R.string.guide_card1_menu), okFgPaint, (menuRight - menuLeft) - UiHelper.dp(c, 10));
        Paint.FontMetrics fm = okFgPaint.getFontMetrics();
        float textY = (menuTop + menuBot) / 2f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(menuTxt, (menuLeft + menuRight) / 2f, textY, okFgPaint);
    }

    /** Mini Android Settings screen 2: Display over other apps -> QL-Printer -> Toggle ON. */
    private void drawOverlayCard(Canvas canvas, float l, float t, float r, float b, boolean granted) {
        Context c = getContext();
        float rad = UiHelper.dp(c, 10);
        float pad = UiHelper.dp(c, 8);
        float hdrH = UiHelper.dp(c, 26);

        tmpRect.set(l, t, r, b);
        canvas.drawRoundRect(tmpRect, rad, rad, cardBgPaint);
        canvas.drawRoundRect(tmpRect, rad, rad, granted ? accentStrokePaint : cardStrokePaint);

        // Mini top bar
        tmpRect.set(l + 1, t + 1, r - 1, t + hdrH);
        canvas.drawRoundRect(tmpRect, rad - 1, rad - 1, barPaint);

        textPrimaryPaint.setTextSize(UiHelper.dp(c, 10));
        textPrimaryPaint.setTextAlign(Paint.Align.LEFT);
        String hdr = fitText(c.getString(R.string.guide_card2_hdr), textPrimaryPaint, (r - l) - pad * 2);
        canvas.drawText(hdr, l + pad, t + hdrH * 0.68f, textPrimaryPaint);

        // Row: QL-Printer + Toggle Switch ON
        float cy = (t + hdrH + b - UiHelper.dp(c, 22)) / 2f;
        float swW = UiHelper.dp(c, 34);
        float swH = UiHelper.dp(c, 18);
        float swR = r - pad;
        float swL = swR - swW;
        float swT = cy - swH / 2f;
        float swB = cy + swH / 2f;

        textSecondaryPaint.setTextSize(UiHelper.dp(c, 10));
        textSecondaryPaint.setTextAlign(Paint.Align.LEFT);
        String appLbl = fitText(c.getString(R.string.app_name), textSecondaryPaint, Math.max(20, (swL - l) - pad * 2));
        Paint.FontMetrics fm2 = textSecondaryPaint.getFontMetrics();
        canvas.drawText(appLbl, l + pad, cy - (fm2.ascent + fm2.descent) / 2f, textSecondaryPaint);

        // Toggle pill (ON) + highlight ring
        tmpRect.set(swL, swT, swR, swB);
        canvas.drawRoundRect(tmpRect, swH / 2f, swH / 2f, accentPaint);
        float thumbR = swH * 0.36f;
        canvas.drawCircle(swR - swH * 0.5f, cy, thumbR, whitePaint);
        if (!granted) {
            tmpRect.set(swL - UiHelper.dp(c, 3), swT - UiHelper.dp(c, 3),
                    swR + UiHelper.dp(c, 3), swB + UiHelper.dp(c, 3));
            canvas.drawRoundRect(tmpRect, (swH + UiHelper.dp(c, 6)) / 2f,
                    (swH + UiHelper.dp(c, 6)) / 2f, warnRingPaint);
        }

        // Bottom pill badge ("✔ Allow ON")
        float pillH = UiHelper.dp(c, 20);
        float pillB = b - pad;
        float pillT = pillB - pillH;
        tmpRect.set(l + pad, pillT, r - pad, pillB);
        canvas.drawRoundRect(tmpRect, pillH / 2f, pillH / 2f, okBgPaint);
        okFgPaint.setTextSize(UiHelper.dp(c, 10));
        okFgPaint.setTextAlign(Paint.Align.CENTER);
        String badge = fitText("\u2714 " + c.getString(R.string.guide_card2_toggle), okFgPaint, (r - l) - pad * 3);
        Paint.FontMetrics fm3 = okFgPaint.getFontMetrics();
        canvas.drawText(badge, (l + r) / 2f, (pillT + pillB) / 2f - (fm3.ascent + fm3.descent) / 2f, okFgPaint);
    }

    private static String fitText(String s, Paint p, float maxW) {
        if (s == null || maxW <= 0) return "";
        if (p.measureText(s) <= maxW) return s;
        int n = p.breakText(s, true, Math.max(1f, maxW - p.measureText("\u2026")), null);
        return n > 0 ? (s.substring(0, n) + "\u2026") : s;
    }
}
