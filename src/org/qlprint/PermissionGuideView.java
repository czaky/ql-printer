package org.qlprint;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Pure-Canvas Day/Night-aware miniature Android Material 3 Settings screen illustrations:
 *   - {@link #MODE_ALL_PERMS}: "App permissions" screen with top-right ⋮ → "All permissions"
 *     highlighted prominently in RED (must be enabled first on Android 13–17 / GrapheneOS).
 *   - {@link #MODE_OVERLAY}: "Display over other apps" screen with centered printer icon,
 *     version, elevated pill switch card "Allow display over other apps", and ⓘ caption.
 */
public class PermissionGuideView extends View {

    public static final int MODE_ALL_PERMS = 0;
    public static final int MODE_OVERLAY = 1;

    private final int guideMode;
    private boolean overlayGranted = false;

    private final Paint cardBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillCardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPrimaryPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textSecondaryPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint switchTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint switchThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint switchCheckPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint warnRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint redBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint redHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint redTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whitePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmpRect = new RectF();

    public PermissionGuideView(Context context) {
        this(context, MODE_OVERLAY);
    }

    public PermissionGuideView(Context context, int mode) {
        super(context);
        this.guideMode = mode;
        initPaints(context);
    }

    private void initPaints(Context c) {
        cardBgPaint.setStyle(Paint.Style.FILL);
        cardBgPaint.setColor(UiHelper.color(c, R.color.bg_screen));

        cardStrokePaint.setStyle(Paint.Style.STROKE);
        cardStrokePaint.setStrokeWidth(Math.max(1.5f, UiHelper.dp(c, 1)));
        cardStrokePaint.setColor(UiHelper.color(c, R.color.stroke_card));

        pillCardPaint.setStyle(Paint.Style.FILL);
        pillCardPaint.setColor(UiHelper.color(c, R.color.bg_card));

        textPrimaryPaint.setColor(UiHelper.color(c, R.color.text_primary));
        textPrimaryPaint.setTypeface(Typeface.DEFAULT_BOLD);

        textSecondaryPaint.setColor(UiHelper.color(c, R.color.text_secondary));
        textSecondaryPaint.setTypeface(Typeface.DEFAULT);

        accentPaint.setStyle(Paint.Style.FILL);
        accentPaint.setColor(UiHelper.color(c, R.color.accent));

        accentStrokePaint.setStyle(Paint.Style.STROKE);
        accentStrokePaint.setStrokeWidth(Math.max(2f, UiHelper.dp(c, 2)));
        accentStrokePaint.setColor(UiHelper.color(c, R.color.accent));

        switchTrackPaint.setStyle(Paint.Style.FILL);
        switchTrackPaint.setColor(UiHelper.color(c, R.color.chip_stroke));

        switchThumbPaint.setStyle(Paint.Style.FILL);
        switchThumbPaint.setColor(UiHelper.color(c, R.color.accent));

        switchCheckPaint.setStyle(Paint.Style.STROKE);
        switchCheckPaint.setStrokeCap(Paint.Cap.ROUND);
        switchCheckPaint.setStrokeJoin(Paint.Join.ROUND);
        switchCheckPaint.setStrokeWidth(Math.max(1.6f, UiHelper.dp(c, 2) * 0.85f));
        switchCheckPaint.setColor(UiHelper.color(c, R.color.accent_text));

        warnRingPaint.setStyle(Paint.Style.STROKE);
        warnRingPaint.setStrokeWidth(Math.max(2f, UiHelper.dp(c, 2)));
        warnRingPaint.setColor(UiHelper.color(c, R.color.status_warn_fg));

        int redCol = UiHelper.color(c, R.color.status_err_fg);
        redBorderPaint.setStyle(Paint.Style.STROKE);
        redBorderPaint.setStrokeWidth(Math.max(2.5f, UiHelper.dp(c, 2) * 1.25f));
        redBorderPaint.setColor(redCol);

        redHaloPaint.setStyle(Paint.Style.FILL);
        redHaloPaint.setColor((redCol & 0x00FFFFFF) | 0x26000000);

        redTextPaint.setColor(redCol);
        redTextPaint.setTypeface(Typeface.DEFAULT_BOLD);

        whitePaint.setStyle(Paint.Style.FILL);
        whitePaint.setColor(UiHelper.color(c, R.color.accent_text));

        iconStrokePaint.setStyle(Paint.Style.STROKE);
        iconStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        iconStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        iconStrokePaint.setStrokeWidth(Math.max(1.4f, UiHelper.dp(c, 2) * 0.75f));
        iconStrokePaint.setColor(UiHelper.color(c, R.color.text_secondary));
    }

    public void setState(boolean overlayGranted) {
        if (this.overlayGranted != overlayGranted) {
            this.overlayGranted = overlayGranted;
            invalidate();
        }
    }

    public void setState(boolean showRestrictedStep, boolean overlayGranted) {
        setState(overlayGranted);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        if (w <= 0) w = UiHelper.dp(getContext(), 300);
        int desiredH = UiHelper.dp(getContext(), guideMode == MODE_ALL_PERMS ? 162 : 178);
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (guideMode == MODE_ALL_PERMS) {
            drawAllPermsCard(canvas, w, h);
        } else {
            drawOverlayCard(canvas, w, h);
        }
    }

    private void drawPrinterCircle(Canvas canvas, Context c, float cx, float cy, float iconR) {
        canvas.drawCircle(cx, cy, iconR, accentPaint);
        float pw = iconR * 0.96f;
        float ph = iconR * 0.44f;
        tmpRect.set(cx - pw * 0.34f, cy - ph * 1.15f, cx + pw * 0.34f, cy - ph * 0.45f);
        canvas.drawRect(tmpRect, whitePaint);
        tmpRect.set(cx - pw * 0.56f, cy - ph * 0.45f, cx + pw * 0.56f, cy + ph * 0.60f);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 2), UiHelper.dp(c, 2), whitePaint);
        tmpRect.set(cx - pw * 0.30f, cy + ph * 0.20f, cx + pw * 0.30f, cy + ph * 0.95f);
        canvas.drawRect(tmpRect, accentPaint);
        tmpRect.set(cx - pw * 0.22f, cy + ph * 0.32f, cx + pw * 0.22f, cy + ph * 0.85f);
        canvas.drawRect(tmpRect, whitePaint);
    }

    /** Draws Step 1: Android 17 / GrapheneOS "App permissions" with top-right "All permissions" highlighted in RED. */
    private void drawAllPermsCard(Canvas canvas, int w, int h) {
        Context c = getContext();
        float pad = UiHelper.dp(c, 2);
        float innerPad = UiHelper.dp(c, 12);
        float rad = UiHelper.dp(c, 14);

        tmpRect.set(pad, pad, w - pad, h - pad);
        canvas.drawRoundRect(tmpRect, rad, rad, cardBgPaint);
        canvas.drawRoundRect(tmpRect, rad, rad, cardStrokePaint);

        // 1. Top bar: circular back button (←) + "App permissions" + top-right ⋮
        float backR = UiHelper.dp(c, 11);
        float backCx = pad + innerPad + backR;
        float backCy = pad + UiHelper.dp(c, 20);
        canvas.drawCircle(backCx, backCy, backR, pillCardPaint);
        float arrHalf = UiHelper.dp(c, 4);
        canvas.drawLine(backCx - arrHalf, backCy, backCx + arrHalf, backCy, iconStrokePaint);
        canvas.drawLine(backCx - arrHalf, backCy, backCx - arrHalf * 0.2f, backCy - arrHalf * 0.75f, iconStrokePaint);
        canvas.drawLine(backCx - arrHalf, backCy, backCx - arrHalf * 0.2f, backCy + arrHalf * 0.75f, iconStrokePaint);

        // Popped-up "All permissions" menu box anchored at top-right, highlighted in RED
        redTextPaint.setTextSize(UiHelper.dp(c, 11));
        redTextPaint.setTextAlign(Paint.Align.CENTER);
        String menuText = c.getString(R.string.guide_card1_menu);
        float maxMenuW = Math.max(UiHelper.dp(c, 92), w * 0.44f);
        String fittedMenu = fitText(menuText, redTextPaint, maxMenuW - UiHelper.dp(c, 16));
        float menuW = Math.min(maxMenuW, Math.max(UiHelper.dp(c, 84),
                redTextPaint.measureText(fittedMenu) + UiHelper.dp(c, 18)));
        float menuH = UiHelper.dp(c, 28);
        float menuR = w - pad - UiHelper.dp(c, 8);
        float menuL = menuR - menuW;
        float menuT = pad + UiHelper.dp(c, 7);
        float menuB = menuT + menuH;

        textPrimaryPaint.setTextSize(UiHelper.dp(c, 12));
        textPrimaryPaint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fmHdr = textPrimaryPaint.getFontMetrics();
        float hdrX = backCx + backR + UiHelper.dp(c, 8);
        float hdrMaxW = Math.max(UiHelper.dp(c, 40), menuL - hdrX - UiHelper.dp(c, 8));
        String hdr = fitText(c.getString(R.string.guide_card1_hdr), textPrimaryPaint, hdrMaxW);
        canvas.drawText(hdr, hdrX, backCy - (fmHdr.ascent + fmHdr.descent) / 2f, textPrimaryPaint);

        // 2. Centered Hero: Blue circle with printer icon + "QL-Printer"
        float cx = w / 2f;
        float iconR = UiHelper.dp(c, 15);
        float iconCy = backCy + UiHelper.dp(c, 28);
        drawPrinterCircle(canvas, c, cx, iconCy, iconR);

        textPrimaryPaint.setTextSize(UiHelper.dp(c, 12));
        textPrimaryPaint.setTextAlign(Paint.Align.CENTER);
        float nameY = iconCy + iconR + UiHelper.dp(c, 14);
        canvas.drawText(c.getString(R.string.app_name), cx, nameY, textPrimaryPaint);

        // 3. Subtle bottom "Allowed" permissions card preview (Network / Notifications)
        float cardT = nameY + UiHelper.dp(c, 10);
        float cardB = Math.min(h - pad - UiHelper.dp(c, 10), cardT + UiHelper.dp(c, 44));
        float cardL = pad + innerPad;
        float cardR = w - pad - innerPad;
        if (cardB > cardT + UiHelper.dp(c, 18)) {
            tmpRect.set(cardL, cardT, cardR, cardB);
            canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 12), UiHelper.dp(c, 12), pillCardPaint);
            float midY = (cardT + cardB) / 2f;
            canvas.drawLine(cardL + UiHelper.dp(c, 10), midY, cardR - UiHelper.dp(c, 10), midY, cardBgPaint);
            textSecondaryPaint.setTextSize(UiHelper.dp(c, 10));
            textSecondaryPaint.setTextAlign(Paint.Align.LEFT);
            Paint.FontMetrics fmSub = textSecondaryPaint.getFontMetrics();
            float r1Cy = (cardT + midY) / 2f;
            float r2Cy = (midY + cardB) / 2f;
            canvas.drawText("Network", cardL + UiHelper.dp(c, 12),
                    r1Cy - (fmSub.ascent + fmSub.descent) / 2f, textSecondaryPaint);
            canvas.drawText("Notifications", cardL + UiHelper.dp(c, 12),
                    r2Cy - (fmSub.ascent + fmSub.descent) / 2f, textSecondaryPaint);
        }

        // 4. Draw RED-highlighted top-right "All permissions" popup box on top of everything
        float haloPad = UiHelper.dp(c, 3);
        tmpRect.set(menuL - haloPad, menuT - haloPad, menuR + haloPad, menuB + haloPad);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 11), UiHelper.dp(c, 11), redHaloPaint);

        tmpRect.set(menuL, menuT, menuR, menuB);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 8), UiHelper.dp(c, 8), pillCardPaint);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 8), UiHelper.dp(c, 8), redBorderPaint);

        Paint.FontMetrics fmMenu = redTextPaint.getFontMetrics();
        canvas.drawText(fittedMenu, (menuL + menuR) / 2f,
                (menuT + menuB) / 2f - (fmMenu.ascent + fmMenu.descent) / 2f, redTextPaint);
    }

    /** Draws Step 2: Android 17 "Display over other apps" toggle screen. */
    private void drawOverlayCard(Canvas canvas, int w, int h) {
        Context c = getContext();
        float pad = UiHelper.dp(c, 2);
        float innerPad = UiHelper.dp(c, 12);
        float rad = UiHelper.dp(c, 14);

        // Outer Material 3 Settings sheet preview frame
        tmpRect.set(pad, pad, w - pad, h - pad);
        canvas.drawRoundRect(tmpRect, rad, rad, cardBgPaint);
        canvas.drawRoundRect(tmpRect, rad, rad, overlayGranted ? accentStrokePaint : cardStrokePaint);

        // 1. Top bar: circular back button (←) + "Display over other apps"
        float backR = UiHelper.dp(c, 11);
        float backCx = pad + innerPad + backR;
        float backCy = pad + UiHelper.dp(c, 20);
        canvas.drawCircle(backCx, backCy, backR, pillCardPaint);
        float arrHalf = UiHelper.dp(c, 4);
        canvas.drawLine(backCx - arrHalf, backCy, backCx + arrHalf, backCy, iconStrokePaint);
        canvas.drawLine(backCx - arrHalf, backCy, backCx - arrHalf * 0.2f, backCy - arrHalf * 0.75f, iconStrokePaint);
        canvas.drawLine(backCx - arrHalf, backCy, backCx - arrHalf * 0.2f, backCy + arrHalf * 0.75f, iconStrokePaint);

        textPrimaryPaint.setTextSize(UiHelper.dp(c, 12));
        textPrimaryPaint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fmHdr = textPrimaryPaint.getFontMetrics();
        float hdrX = backCx + backR + UiHelper.dp(c, 8);
        String hdr = fitText(c.getString(R.string.guide_card2_hdr), textPrimaryPaint, w - hdrX - innerPad);
        canvas.drawText(hdr, hdrX, backCy - (fmHdr.ascent + fmHdr.descent) / 2f, textPrimaryPaint);

        // 2. Centered Hero: Blue circle with printer icon + "QL-Printer" + version
        float cx = w / 2f;
        float iconR = UiHelper.dp(c, 16);
        float iconCy = backCy + UiHelper.dp(c, 26);
        drawPrinterCircle(canvas, c, cx, iconCy, iconR);

        textPrimaryPaint.setTextSize(UiHelper.dp(c, 12));
        textPrimaryPaint.setTextAlign(Paint.Align.CENTER);
        float nameY = iconCy + iconR + UiHelper.dp(c, 14);
        canvas.drawText(c.getString(R.string.app_name), cx, nameY, textPrimaryPaint);

        String ver = UiHelper.appVersionShort(c);
        textSecondaryPaint.setTextSize(UiHelper.dp(c, 10));
        textSecondaryPaint.setTextAlign(Paint.Align.CENTER);
        float verY = nameY + UiHelper.dp(c, 12);
        if (!ver.isEmpty()) {
            canvas.drawText(ver, cx, verY, textSecondaryPaint);
        }

        // 3. Elevated Rounded Pill Switch Card: "Allow display over other apps" + M3 switch
        float rowT = verY + UiHelper.dp(c, 8);
        float rowH = UiHelper.dp(c, 36);
        float rowB = rowT + rowH;
        float rowL = pad + innerPad;
        float rowR = w - pad - innerPad;
        tmpRect.set(rowL, rowT, rowR, rowB);
        canvas.drawRoundRect(tmpRect, UiHelper.dp(c, 14), UiHelper.dp(c, 14), pillCardPaint);

        float swW = UiHelper.dp(c, 38);
        float swH = UiHelper.dp(c, 22);
        float swR = rowR - UiHelper.dp(c, 10);
        float swL = swR - swW;
        float swCy = (rowT + rowB) / 2f;
        float swT = swCy - swH / 2f;
        float swB = swCy + swH / 2f;

        textPrimaryPaint.setTextSize(UiHelper.dp(c, 11));
        textPrimaryPaint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fmRow = textPrimaryPaint.getFontMetrics();
        String toggleLbl = fitText(c.getString(R.string.guide_card2_toggle),
                textPrimaryPaint, Math.max(20f, swL - rowL - UiHelper.dp(c, 18)));
        canvas.drawText(toggleLbl, rowL + UiHelper.dp(c, 12),
                swCy - (fmRow.ascent + fmRow.descent) / 2f, textPrimaryPaint);

        // Material 3 Expressive toggle switch (pill track + right circular thumb with ✓)
        tmpRect.set(swL, swT, swR, swB);
        canvas.drawRoundRect(tmpRect, swH / 2f, swH / 2f, switchTrackPaint);
        float thumbR = swH * 0.40f;
        float thumbCx = swR - swH * 0.50f;
        canvas.drawCircle(thumbCx, swCy, thumbR, switchThumbPaint);
        float ck = thumbR * 0.46f;
        canvas.drawLine(thumbCx - ck, swCy, thumbCx - ck * 0.2f, swCy + ck * 0.75f, switchCheckPaint);
        canvas.drawLine(thumbCx - ck * 0.2f, swCy + ck * 0.75f, thumbCx + ck, swCy - ck * 0.65f, switchCheckPaint);

        if (!overlayGranted) {
            float halo = UiHelper.dp(c, 3);
            tmpRect.set(swL - halo, swT - halo, swR + halo, swB + halo);
            canvas.drawRoundRect(tmpRect, (swH + halo * 2f) / 2f, (swH + halo * 2f) / 2f, warnRingPaint);
        }

        // 4. Footer ⓘ icon + muted system caption
        float infoR = UiHelper.dp(c, 6);
        float infoCx = rowL + infoR + UiHelper.dp(c, 2);
        float infoCy = Math.min(h - pad - UiHelper.dp(c, 12), rowB + UiHelper.dp(c, 14));
        canvas.drawCircle(infoCx, infoCy, infoR, iconStrokePaint);
        textSecondaryPaint.setTextSize(UiHelper.dp(c, 8));
        textSecondaryPaint.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics fmI = textSecondaryPaint.getFontMetrics();
        canvas.drawText("i", infoCx, infoCy - (fmI.ascent + fmI.descent) / 2f, textSecondaryPaint);

        textSecondaryPaint.setTextSize(UiHelper.dp(c, 10));
        textSecondaryPaint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fmCap = textSecondaryPaint.getFontMetrics();
        float capX = infoCx + infoR + UiHelper.dp(c, 6);
        String cap = fitText(c.getString(R.string.guide_overlay_caption),
                textSecondaryPaint, Math.max(20f, rowR - capX));
        canvas.drawText(cap, capX, infoCy - (fmCap.ascent + fmCap.descent) / 2f, textSecondaryPaint);
    }

    private static String fitText(String s, Paint p, float maxW) {
        if (s == null || maxW <= 0) return "";
        if (p.measureText(s) <= maxW) return s;
        int n = p.breakText(s, true, Math.max(1f, maxW - p.measureText("\u2026")), null);
        return n > 0 ? (s.substring(0, n) + "\u2026") : s;
    }
}
