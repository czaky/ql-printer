package org.qlprint;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

/** Shared UI factory helpers for cohesive Day/Night cards, pills, chips, and switch rows. */
public final class UiHelper {

    private UiHelper() {
    }

    public static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    public static float fontScale(Context c) {
        return c.getResources().getConfiguration().fontScale;
    }

    /**
     * Returns true when the Android system uses Imperial/US measurements (inches),
     * respecting Android 14+ Regional Preferences, ICU LocaleData (API 28+), and country fallback.
     */
    public static boolean isImperial(Context c) {
        Locale loc = Locale.getDefault();
        try {
            String tag = loc.toLanguageTag().toLowerCase(Locale.US);
            if (tag.contains("ms-metric") || tag.contains("ms-uksystem")) return false;
            if (tag.contains("ms-ussystem")) return true;
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                return android.icu.util.LocaleData.getMeasurementSystem(
                        android.icu.util.ULocale.forLocale(loc))
                        == android.icu.util.LocaleData.MeasurementSystem.US;
            } catch (Throwable ignored) {
            }
        }
        String country = loc.getCountry();
        return "US".equalsIgnoreCase(country)
                || "LR".equalsIgnoreCase(country)
                || "MM".equalsIgnoreCase(country);
    }

    /** Returns true when font scaling or narrow screen width calls for stacked full-width buttons. */
    public static boolean shouldStackButtons(Context c, int count) {
        float fs = fontScale(c);
        int sw = c.getResources().getConfiguration().screenWidthDp;
        if (fs >= 1.45f) return true;
        if (count >= 3) return fs >= 1.15f || (sw > 0 && sw < 360);
        if (count == 2) return fs >= 1.30f || (sw > 0 && sw < 340);
        return false;
    }

    public static int color(Context c, int resId) {
        if (Build.VERSION.SDK_INT >= 23) {
            return c.getColor(resId);
        }
        //noinspection deprecation
        return c.getResources().getColor(resId);
    }

    public static boolean isActivityAlive(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    /** Returns the app's short version label (e.g. "v2.7.2"), or "" if unavailable. */
    public static String appVersionName(Context c) {
        if (c == null) return "";
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) {
                return "v" + pi.versionName;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** Returns the app's version name and build code (e.g. "v2.7.2 (30)"), or "". */
    @SuppressWarnings("deprecation")
    public static String appVersionFull(Context c) {
        if (c == null) return "";
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) {
                long code = Build.VERSION.SDK_INT >= 28
                        ? pi.getLongVersionCode() : (long) pi.versionCode;
                return "v" + pi.versionName + " (" + code + ")";
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static LinearLayout headerBar(Context c, String title, String subtitle) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(c, 4), 0, dp(c, 12));

        ImageView icon = new ImageView(c);
        icon.setImageResource(R.drawable.ic_printer);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(c, 32), dp(c, 32));
        ilp.rightMargin = dp(c, 12);
        row.addView(icon, ilp);

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(c);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView tv = new TextView(c);
        tv.setText(title);
        tv.setTextSize(21);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(color(c, R.color.text_primary));
        titleRow.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        String ver = appVersionName(c);
        if (!ver.isEmpty()) {
            TextView verTv = new TextView(c);
            verTv.setText(ver);
            verTv.setTextSize(12);
            verTv.setTextColor(color(c, R.color.text_secondary));
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            vlp.leftMargin = dp(c, 8);
            titleRow.addView(verTv, vlp);
        }
        col.addView(titleRow);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(c);
            sub.setText(subtitle);
            sub.setTextSize(13);
            sub.setTextColor(color(c, R.color.text_secondary));
            col.addView(sub);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    /** Draws a crisp 48x48dp Android Material back arrow (<-) with borderless ripple touch feedback. */
    private static View backArrowButton(final Context c, final View.OnClickListener onBack) {
        final int fgColor = color(c, R.color.text_primary);
        final float strokeW = Math.max(2f, dp(c, 2));
        final float shaftHalf = dp(c, 8);
        final float headDx = dp(c, 6);
        final float headDy = dp(c, 6);
        View btn = new View(c) {
            private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            {
                p.setColor(fgColor);
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(strokeW);
                p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            }
            @Override
            protected void onDraw(android.graphics.Canvas canvas) {
                super.onDraw(canvas);
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                float leftX = cx - shaftHalf;
                float rightX = cx + shaftHalf;
                canvas.drawLine(leftX, cy, rightX, cy, p);
                canvas.drawLine(leftX, cy, leftX + headDx, cy - headDy, p);
                canvas.drawLine(leftX, cy, leftX + headDx, cy + headDy, p);
            }
        };
        int sz = dp(c, 48);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
        lp.leftMargin = -dp(c, 12);
        lp.rightMargin = dp(c, 4);
        btn.setLayoutParams(lp);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription("Back");
        TypedValue outVal = new TypedValue();
        int rippleAttr = Build.VERSION.SDK_INT >= 21
                ? android.R.attr.selectableItemBackgroundBorderless
                : android.R.attr.selectableItemBackground;
        if (c.getTheme().resolveAttribute(rippleAttr, outVal, true)) {
            btn.setBackgroundResource(outVal.resourceId);
        }
        btn.setOnClickListener(onBack);
        return btn;
    }

    /** Standard Android sub-screen top app bar with top-left back arrow (<-), title, and optional subtitle. */
    public static LinearLayout subScreenHeaderBar(Context c, String title, String subtitle,
                                                  View.OnClickListener onBack) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(c, 2), 0, dp(c, 10));

        row.addView(backArrowButton(c, onBack));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(c);
        tv.setText(title);
        tv.setTextSize(20);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(color(c, R.color.text_primary));
        col.addView(tv);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(c);
            sub.setText(subtitle);
            sub.setTextSize(13);
            sub.setTextColor(color(c, R.color.text_secondary));
            col.addView(sub);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    public static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundResource(R.drawable.bg_card);
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 12);
        l.setLayoutParams(lp);
        return l;
    }

    public static LinearLayout subPanel(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundResource(R.drawable.bg_subpanel);
        int p = dp(c, 12);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 8);
        lp.bottomMargin = dp(c, 8);
        l.setLayoutParams(lp);
        return l;
    }

    public static TextView sectionTitle(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(15);
        t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(color(c, R.color.text_primary));
        t.setPadding(0, 0, 0, dp(c, 6));
        return t;
    }

    public static TextView bodyText(Context c, String text, boolean secondary) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(secondary ? 13 : 14);
        t.setTextColor(color(c, secondary ? R.color.text_secondary : R.color.text_primary));
        return t;
    }

    public static TextView pill(Context c, String text, int bgRes, int fgColorRes) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(12);
        t.setTypeface(null, Typeface.BOLD);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setTextColor(color(c, fgColorRes));
        t.setBackgroundResource(bgRes);
        t.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        return t;
    }

    /**
     * Leak-free LED dot animator attached to a status pill {@link TextView}.
     * Animates ONLY the 8dp vector circle left compound drawable while attached to a window,
     * keeping the pill text crisp and steady with zero layout churn.
     */
    private static final class LedBlinkController implements View.OnAttachStateChangeListener, Runnable {
        private final TextView pill;
        private final GradientDrawable dot;
        private int blinkMode = BrotherRaster.BLINK_STEADY;
        private boolean attached = false;
        private boolean running = false;
        private boolean fastPhase = true;

        LedBlinkController(TextView pill, GradientDrawable dot) {
            this.pill = pill;
            this.dot = dot;
            this.attached = pill.isAttachedToWindow();
            pill.addOnAttachStateChangeListener(this);
        }

        void configure(int dotColor, int mode) {
            dot.setColor(dotColor);
            this.blinkMode = mode;
            stop();
            if (mode == BrotherRaster.BLINK_STEADY) {
                dot.setAlpha(255);
                dot.invalidateSelf();
            } else if (attached) {
                start();
            }
        }

        private void start() {
            if (running || blinkMode == BrotherRaster.BLINK_STEADY) return;
            running = true;
            pill.post(this);
        }

        private void stop() {
            running = false;
            pill.removeCallbacks(this);
        }

        @Override
        public void onViewAttachedToWindow(View v) {
            attached = true;
            if (blinkMode != BrotherRaster.BLINK_STEADY) start();
        }

        @Override
        public void onViewDetachedFromWindow(View v) {
            attached = false;
            stop();
        }

        @Override
        public void run() {
            if (!running || !attached) return;
            if (blinkMode == BrotherRaster.BLINK_FAST) {
                fastPhase = !fastPhase;
                dot.setAlpha(fastPhase ? 255 : 35);
                dot.invalidateSelf();
                pill.postDelayed(this, 150L);
            } else {
                // Smooth 1000 ms cosine pulse matching Brother QL's 1s slow pulsing LED
                double phase = (SystemClock.uptimeMillis() % 1000L) / 1000.0;
                double wave = 0.5 - 0.5 * Math.cos(phase * 2.0 * Math.PI);
                int alpha = 35 + (int) Math.round(220.0 * wave);
                dot.setAlpha(alpha);
                dot.invalidateSelf();
                pill.postDelayed(this, 80L);
            }
        }
    }

    /** Returns the foreground color resource for a Brother QL LED color constant. */
    public static int ledFgColorRes(int ledColor) {
        switch (ledColor) {
            case BrotherRaster.LED_RED: return R.color.status_err_fg;
            case BrotherRaster.LED_ORANGE: return R.color.status_warn_fg;
            case BrotherRaster.LED_BLUE: return R.color.status_info_fg;
            case BrotherRaster.LED_GREEN:
            default: return R.color.status_ok_fg;
        }
    }

    /** Returns the outlined pill drawable resource for a Brother QL LED color constant. */
    public static int ledPillBgRes(int ledColor) {
        switch (ledColor) {
            case BrotherRaster.LED_RED: return R.drawable.bg_pill_err;
            case BrotherRaster.LED_ORANGE: return R.drawable.bg_pill_warn;
            case BrotherRaster.LED_BLUE: return R.drawable.bg_pill_info;
            case BrotherRaster.LED_GREEN:
            default: return R.drawable.bg_pill_ok;
        }
    }

    /** Returns the short uppercase badge label for an {@link BrotherRaster.IssueInfo} code. */
    public static String issuePillLabel(Context c, BrotherRaster.IssueInfo issue) {
        if (issue == null) return c.getString(R.string.pill_ready);
        switch (issue.code) {
            case BrotherRaster.ISSUE_PRINTING: return c.getString(R.string.pill_printing);
            case BrotherRaster.ISSUE_SCANNING: return c.getString(R.string.pill_scanning);
            case BrotherRaster.ISSUE_COVER_OPEN: return c.getString(R.string.pill_cover);
            case BrotherRaster.ISSUE_COOLING: return c.getString(R.string.pill_cooling);
            case BrotherRaster.ISSUE_OFFLINE: return c.getString(R.string.pill_offline);
            case BrotherRaster.ISSUE_SIZE_MISMATCH: return c.getString(R.string.pill_size);
            case BrotherRaster.ISSUE_NO_MEDIA: return c.getString(R.string.pill_no_roll);
            case BrotherRaster.ISSUE_END_OF_MEDIA: return c.getString(R.string.pill_empty);
            case BrotherRaster.ISSUE_FEED_ERROR: return c.getString(R.string.pill_feed);
            case BrotherRaster.ISSUE_CUTTER_JAM: return c.getString(R.string.pill_cutter);
            case BrotherRaster.ISSUE_PAPER_JAM: return c.getString(R.string.pill_jam);
            case BrotherRaster.ISSUE_COMM_BUFFER: return c.getString(R.string.pill_comm);
            case BrotherRaster.ISSUE_SYSTEM_FAULT: return c.getString(R.string.pill_system);
            case BrotherRaster.ISSUE_PRINTER_ERROR: return c.getString(R.string.pill_error);
            case BrotherRaster.ISSUE_NONE:
            default: return c.getString(R.string.pill_ready);
        }
    }

    /**
     * Styles a status pill with the exact Brother QL LED color (background, outline, text)
     * and an animated 8dp vector LED dot (steady, 1s slow pulse, or 0.3s rapid blink).
     */
    public static void applyStatusPill(Context c, TextView pill, BrotherRaster.IssueInfo issue,
                                       String customReadyLabel) {
        BrotherRaster.IssueInfo info = issue != null
                ? issue : new BrotherRaster.IssueInfo(
                        BrotherRaster.ISSUE_NONE, BrotherRaster.LED_GREEN, BrotherRaster.BLINK_STEADY);
        String label = (info.code == BrotherRaster.ISSUE_NONE && customReadyLabel != null)
                ? customReadyLabel : issuePillLabel(c, info);
        applyLedStyle(c, pill, label, info.ledColor, info.blinkMode);
    }

    /** Styles a pill with explicit label, LED color, and blink cadence. */
    public static void applyLedStyle(Context c, TextView pill, String label,
                                     int ledColor, int blinkMode) {
        int fg = color(c, ledFgColorRes(ledColor));
        pill.setText(label);
        pill.setTextColor(fg);
        pill.setBackgroundResource(ledPillBgRes(ledColor));
        pill.setGravity(Gravity.CENTER_VERTICAL);

        LedBlinkController ctrl = (pill.getTag() instanceof LedBlinkController)
                ? (LedBlinkController) pill.getTag() : null;
        if (ctrl == null) {
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            int sz = dp(c, 8);
            dot.setSize(sz, sz);
            dot.setBounds(0, 0, sz, sz);
            pill.setCompoundDrawables(dot, null, null, null);
            pill.setCompoundDrawablePadding(dp(c, 6));
            ctrl = new LedBlinkController(pill, dot);
            pill.setTag(ctrl);
        }
        ctrl.configure(fg, blinkMode);
    }

    /** Builds a clean inline stepper row: Label on the left, [−] value [+] on the right. */
    public static LinearLayout stepperRow(Context c, String label, String initialValue,
                                          View.OnClickListener onMinus, View.OnClickListener onPlus,
                                          TextView[] outValueView) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(c, 6), 0, dp(c, 6));

        TextView lbl = bodyText(c, label, true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.rightMargin = dp(c, 8);
        row.addView(lbl, llp);

        TextView minus = chipButton(c, "\u2212", onMinus);
        minus.setMinWidth(dp(c, 48));
        minus.setMinHeight(dp(c, 48));
        minus.setContentDescription(label + " \u2212");
        minus.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        row.addView(minus);

        TextView val = bodyText(c, initialValue, false);
        val.setTypeface(null, Typeface.BOLD);
        val.setGravity(Gravity.CENTER);
        val.setMinWidth(dp(c, 52));
        val.setPadding(dp(c, 8), 0, dp(c, 8), 0);
        row.addView(val);
        if (outValueView != null && outValueView.length > 0) outValueView[0] = val;

        TextView plus = chipButton(c, "+", onPlus);
        plus.setMinWidth(dp(c, 48));
        plus.setMinHeight(dp(c, 48));
        plus.setContentDescription(label + " +");
        plus.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        row.addView(plus);

        return row;
    }

    /** Formatter turning an integer slider value into its live display string (e.g. "70%", "1.55"). */
    public interface SliderFormatter {
        String format(int value);
    }

    /** Callback for continuous slider drag & release events. */
    public interface OnSliderChangeListener {
        void onChanged(int value, boolean fromUser, boolean isFinal);
    }

    /** Builds a labeled continuous SeekBar slider row with live right-aligned value readout. */
    public static LinearLayout sliderRow(Context c, String label,
                                         final int minVal, final int maxVal, int initialVal,
                                         final SliderFormatter formatter,
                                         final OnSliderChangeListener listener,
                                         TextView[] outValueView,
                                         android.widget.SeekBar[] outSeekBar) {
        final int span = Math.max(1, maxVal - minVal);
        int clamped = Math.max(minVal, Math.min(maxVal, initialVal));

        LinearLayout container = new LinearLayout(c);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(0, dp(c, 6), 0, dp(c, 4));

        LinearLayout hdr = new LinearLayout(c);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView lbl = bodyText(c, label, true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.rightMargin = dp(c, 8);
        hdr.addView(lbl, llp);

        final TextView val = new TextView(c);
        val.setText(formatter != null ? formatter.format(clamped) : String.valueOf(clamped));
        val.setTextSize(13);
        val.setTypeface(null, Typeface.BOLD);
        val.setTextColor(color(c, R.color.text_primary));
        val.setGravity(Gravity.END);
        val.setMinWidth(dp(c, 48));
        hdr.addView(val);
        container.addView(hdr);

        android.widget.SeekBar bar = new android.widget.SeekBar(c);
        bar.setMax(span);
        bar.setProgress(clamped - minVal);
        bar.setContentDescription(label);
        bar.setPadding(dp(c, 6), dp(c, 4), dp(c, 6), dp(c, 2));
        if (Build.VERSION.SDK_INT >= 21) {
            android.content.res.ColorStateList accentTint =
                    android.content.res.ColorStateList.valueOf(color(c, R.color.accent));
            bar.setProgressTintList(accentTint);
            bar.setThumbTintList(accentTint);
        }
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar seekBar, int progress, boolean fromUser) {
                int v = minVal + progress;
                val.setText(formatter != null ? formatter.format(v) : String.valueOf(v));
                if (listener != null) listener.onChanged(v, fromUser, false);
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar seekBar) {
                int v = minVal + seekBar.getProgress();
                val.setText(formatter != null ? formatter.format(v) : String.valueOf(v));
                if (listener != null) listener.onChanged(v, true, true);
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(c, 2);
        container.addView(bar, blp);

        if (outValueView != null && outValueView.length > 0) outValueView[0] = val;
        if (outSeekBar != null && outSeekBar.length > 0) outSeekBar[0] = bar;
        return container;
    }

    public static TextView chipButton(Context c, String text, View.OnClickListener onClick) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(13);
        t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(color(c, R.color.chip_fg));
        t.setBackgroundResource(R.drawable.bg_chip);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setMinHeight(dp(c, 48));
        t.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
        t.setClickable(true);
        t.setOnClickListener(onClick);
        return t;
    }

    public static TextView primaryButton(Context c, String text, View.OnClickListener onClick) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(15);
        t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(color(c, R.color.accent_text));
        t.setBackgroundResource(R.drawable.bg_btn_primary);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(fontScale(c) < 1.35f);
        if (fontScale(c) >= 1.35f) t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setMinHeight(dp(c, 48));
        t.setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 12));
        t.setClickable(true);
        t.setOnClickListener(onClick);
        return t;
    }

    /**
     * Responsive button group: horizontal equal-weight row at normal font sizes,
     * automatically stacking into full-width 48dp accessible buttons at large font scales
     * or narrow screens so translated text never overflows or truncates unreadably.
     */
    public static LinearLayout buttonRow(Context c, TextView... buttons) {
        LinearLayout row = new LinearLayout(c);
        boolean stack = shouldStackButtons(c, buttons.length);
        row.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        for (int i = 0; i < buttons.length; i++) {
            TextView b = buttons[i];
            if (stack) {
                b.setSingleLine(false);
                b.setMaxLines(2);
                b.setMinHeight(dp(c, 48));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.topMargin = dp(c, 6);
                row.addView(b, lp);
            } else {
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                if (i > 0) lp.leftMargin = dp(c, 4);
                if (i < buttons.length - 1) lp.rightMargin = dp(c, 4);
                row.addView(b, lp);
            }
        }
        return row;
    }

    /** Responsive header row with a trailing pill/chip that stacks cleanly at large font scales. */
    public static LinearLayout headerWithAction(Context c, View titleView, View actionView) {
        LinearLayout row = new LinearLayout(c);
        if (fontScale(c) >= 1.35f) {
            row.setOrientation(LinearLayout.VERTICAL);
            row.addView(titleView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.topMargin = dp(c, 6);
            row.addView(actionView, alp);
        } else {
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            tlp.rightMargin = dp(c, 8);
            row.addView(titleView, tlp);
            row.addView(actionView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return row;
    }

    public static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(color(c, R.color.stroke_card));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 1)));
        lp.topMargin = dp(c, 8);
        lp.bottomMargin = dp(c, 8);
        v.setLayoutParams(lp);
        return v;
    }

    /** Creates a responsive key-value telemetry row (stacks vertically at large font sizes). */
    public static LinearLayout kvRow(Context c, String key, TextView valueView) {
        LinearLayout row = new LinearLayout(c);
        boolean stack = fontScale(c) >= 1.30f
                || (c.getResources().getConfiguration().screenWidthDp > 0
                        && c.getResources().getConfiguration().screenWidthDp < 350);
        row.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(c, stack ? 6 : 4), 0, dp(c, stack ? 6 : 4));

        TextView k = new TextView(c);
        k.setText(key);
        k.setTextSize(13);
        if (stack) k.setTypeface(null, Typeface.BOLD);
        k.setTextColor(color(c, R.color.text_secondary));

        valueView.setTextSize(13);
        valueView.setTextColor(color(c, R.color.text_primary));

        if (stack) {
            row.addView(k, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            vlp.topMargin = dp(c, 2);
            row.addView(valueView, vlp);
        } else {
            LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.40f);
            klp.rightMargin = dp(c, 8);
            row.addView(k, klp);
            row.addView(valueView, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.60f));
        }
        return row;
    }

    /** Creates a clean two-line title + subtitle row with a right-aligned Switch (48dp touch height). */
    public static LinearLayout switchRow(Context c, String title, String subtitle,
                                         boolean checked,
                                         CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(c, 48));
        row.setPadding(0, dp(c, 8), 0, dp(c, 8));

        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(c);
        tv.setText(title);
        tv.setTextSize(14);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(color(c, R.color.text_primary));
        textCol.addView(tv);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(c);
            sub.setText(subtitle);
            sub.setTextSize(12);
            sub.setTextColor(color(c, R.color.text_secondary));
            textCol.addView(sub);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        tlp.rightMargin = dp(c, 12);
        row.addView(textCol, tlp);

        final Switch sw = new Switch(c);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);

        TypedValue outVal = new TypedValue();
        if (c.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
            row.setBackgroundResource(outVal.resourceId);
        }
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sw.toggle();
            }
        });
        return row;
    }

    /** Creates a cohesive rounded interactive text input matching Day/Night cards & chips. */
    public static EditText styledInput(Context c, String hint, int inputType) {
        EditText et = new EditText(c);
        if (hint != null) et.setHint(hint);
        et.setInputType(inputType);
        et.setTextSize(14);
        et.setTextColor(color(c, R.color.text_primary));
        et.setHintTextColor(color(c, R.color.text_secondary));
        et.setBackgroundResource(R.drawable.bg_input);
        int ph = dp(c, 12);
        int pv = dp(c, 10);
        et.setPadding(ph, pv, ph, pv);
        et.setMinHeight(dp(c, 48));
        return et;
    }

    /**
     * Styles any {@link Spinner} with consistent rounded outlined surface, wrapping text,
     * and Day/Night dropdown rows so all selectors match across every screen.
     */
    public static void styleSpinner(final Context c, Spinner sp, final String[] items, int selectedIdx) {
        sp.setBackgroundResource(R.drawable.bg_input);
        sp.setPadding(dp(c, 6), 0, dp(c, 6), 0);
        sp.setAdapter(new ArrayAdapter<String>(c, android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup p) {
                TextView tv = (convertView instanceof TextView)
                        ? (TextView) convertView : new TextView(c);
                tv.setText(getItem(position));
                tv.setTextSize(14);
                tv.setTextColor(color(c, R.color.text_primary));
                tv.setSingleLine(false);
                tv.setMaxLines(2);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setGravity(Gravity.CENTER_VERTICAL);
                tv.setMinHeight(dp(c, 44));
                tv.setPadding(dp(c, 6), dp(c, 8), dp(c, 6), dp(c, 8));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup p) {
                TextView tv = (convertView instanceof TextView)
                        ? (TextView) convertView : new TextView(c);
                tv.setText(getItem(position));
                tv.setTextSize(15);
                tv.setTextColor(color(c, R.color.text_primary));
                tv.setBackgroundColor(color(c, R.color.bg_card));
                tv.setSingleLine(false);
                tv.setMaxLines(4);
                tv.setGravity(Gravity.CENTER_VERTICAL);
                tv.setMinHeight(dp(c, 48));
                tv.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
                return tv;
            }
        });
        if (items.length > 0) {
            sp.setSelection(Math.max(0, Math.min(items.length - 1, selectedIdx)));
        }
    }

    /**
     * Adds a secondary label + accessible wrapping Spinner to {@code parent}.
     * Supports multi-line text in both the selected view and dropdown items for large fonts.
     */
    public static Spinner addLabeledSpinner(final Context c, LinearLayout parent, String label,
                                            final String[] items, int selectedIdx) {
        TextView lbl = bodyText(c, label, true);
        lbl.setPadding(0, dp(c, 6), 0, dp(c, 4));
        parent.addView(lbl);
        Spinner sp = new Spinner(c);
        styleSpinner(c, sp, items, selectedIdx);
        parent.addView(sp);
        return sp;
    }

    /** Formats a localized error title + optional actionable troubleshooting hint for an issue. */
    public static String formatIssue(Context c, BrotherRaster.IssueInfo issue, boolean withHint) {
        if (issue == null || issue.code == BrotherRaster.ISSUE_NONE) {
            return c.getString(R.string.no_active_errors);
        }
        String base;
        String hint = "";
        switch (issue.code) {
            case BrotherRaster.ISSUE_COVER_OPEN:
                base = c.getString(R.string.err_cover_open);
                hint = c.getString(R.string.hint_cover_open);
                break;
            case BrotherRaster.ISSUE_COOLING:
                base = c.getString(R.string.err_cooling);
                hint = c.getString(R.string.hint_cooling);
                break;
            case BrotherRaster.ISSUE_OFFLINE:
                base = c.getString(R.string.err_offline);
                hint = c.getString(R.string.hint_offline);
                break;
            case BrotherRaster.ISSUE_SIZE_MISMATCH:
                base = c.getString(R.string.err_wrong_media);
                hint = c.getString(R.string.hint_wrong_media);
                break;
            case BrotherRaster.ISSUE_NO_MEDIA:
                base = c.getString(R.string.err_no_media);
                hint = c.getString(R.string.hint_no_media);
                break;
            case BrotherRaster.ISSUE_END_OF_MEDIA:
                base = c.getString(R.string.err_end_media);
                hint = c.getString(R.string.hint_end_media);
                break;
            case BrotherRaster.ISSUE_FEED_ERROR:
                base = c.getString(R.string.err_feed);
                hint = c.getString(R.string.hint_feed);
                break;
            case BrotherRaster.ISSUE_CUTTER_JAM:
                base = c.getString(R.string.err_cutter);
                hint = c.getString(R.string.hint_cutter);
                break;
            case BrotherRaster.ISSUE_PAPER_JAM:
                base = c.getString(R.string.err_jam);
                hint = c.getString(R.string.hint_jam);
                break;
            case BrotherRaster.ISSUE_COMM_BUFFER:
                base = c.getString(R.string.err_comm);
                hint = c.getString(R.string.hint_comm);
                break;
            case BrotherRaster.ISSUE_SYSTEM_FAULT:
                base = c.getString(R.string.err_system);
                hint = c.getString(R.string.hint_system);
                break;
            case BrotherRaster.ISSUE_PRINTING:
                base = c.getString(R.string.state_printing);
                break;
            case BrotherRaster.ISSUE_PRINTER_ERROR:
            default:
                base = c.getString(R.string.err_printer_gen);
                hint = c.getString(R.string.hint_printer_gen);
                break;
        }
        return (withHint && !hint.isEmpty()) ? (base + " \u2014 " + hint) : base;
    }

    /** Translates common pure-Java printer hardware errors + optional troubleshooting hint. */
    public static String localizeError(Context c, String rawErr, boolean withHint) {
        if (rawErr == null || rawErr.isEmpty()) return "";
        BrotherRaster.IssueInfo issue = BrotherRaster.classifyIssue(true, rawErr, 0, null, false);
        if (issue.code == BrotherRaster.ISSUE_PRINTER_ERROR
                && !rawErr.toLowerCase(Locale.US).contains("printer error")
                && !rawErr.toLowerCase(Locale.US).contains("system")
                && !rawErr.toLowerCase(Locale.US).contains("other-error")) {
            return rawErr;
        }
        return formatIssue(c, issue, withHint);
    }

    /** Localizes a detected {@code HALFTONE_*} mode directly without English string round-trips. */
    public static String localizeHalftoneMode(Context c, int halftoneMode) {
        if (halftoneMode == BrotherRaster.HALFTONE_DITHER) return c.getString(R.string.region_photo);
        if (halftoneMode == BrotherRaster.HALFTONE_SHARP) return c.getString(R.string.region_sharp);
        return c.getString(R.string.region_mixed);
    }

    /** Acquires a temporary non-reference-counted MulticastLock for mDNS discovery. */
    public static WifiManager.MulticastLock acquireMulticastLock(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiManager.MulticastLock lock = wm.createMulticastLock("ql-printer-ui-mdns");
                lock.setReferenceCounted(false);
                lock.acquire();
                return lock;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static void releaseMulticastLock(WifiManager.MulticastLock lock) {
        try {
            if (lock != null && lock.isHeld()) lock.release();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Opens Android App Permissions screen (where top-right ⋮ → "All permissions" lives on
     * GrapheneOS / Android 13–17), falling back cleanly to App Info if restricted by system.
     */
    public static void openAppPermissionsSettings(Activity act) {
        if (act == null) return;
        try {
            Intent i = new Intent("android.intent.action.MANAGE_APP_PERMISSIONS");
            i.putExtra("android.intent.extra.PACKAGE_NAME", act.getPackageName());
            act.startActivity(i);
            return;
        } catch (Throwable ignored) {
        }
        openAppInfoSettings(act);
    }

    /** Opens Android App Info for QL-Printer (needed on Android 13+ for ⋮ -> Allow restricted settings). */
    public static void openAppInfoSettings(Activity act) {
        if (act == null) return;
        try {
            Intent ai = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", act.getPackageName(), null));
            act.startActivity(ai);
        } catch (Throwable ignored) {
        }
    }

    /** Opens Android "Display over other apps" settings for QL-Printer (with safe fallbacks). */
    public static void openOverlayPermissionSettings(Activity act) {
        if (act == null) return;
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                Intent oi = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.fromParts("package", act.getPackageName(), null));
                act.startActivity(oi);
                return;
            } catch (Throwable ignored) {
            }
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                return;
            } catch (Throwable ignored) {
            }
        }
        openAppInfoSettings(act);
    }

    public static final int REQ_RUNTIME_NOTIF = 101;
    public static final int REQ_RUNTIME_NEARBY = 202;

    private static int lastPermReqCode = 0;
    private static long lastPermReqAtMs = 0L;
    private static boolean lastPermPreRationale = false;
    private static boolean autoSyncedNearbyGroup = false;

    /**
     * If BLUETOOTH_CONNECT is already granted (Settings shows "Nearby devices: Allowed") while
     * newly added BLUETOOTH_SCAN is still false, calls requestPermissions once so Android's
     * PermissionController auto-grants BLUETOOTH_SCAN from the NEARBY_DEVICES group immediately.
     */
    public static void syncSplitNearbyPermissionIfNeeded(Activity act) {
        if (act == null || Build.VERSION.SDK_INT < 31 || autoSyncedNearbyGroup) return;
        if (QlBluetooth.hasConnectPermission(act) && !QlBluetooth.hasScanPermission(act)) {
            autoSyncedNearbyGroup = true;
            try {
                act.requestPermissions(new String[]{
                        "android.permission.BLUETOOTH_CONNECT",
                        "android.permission.BLUETOOTH_SCAN"
                }, REQ_RUNTIME_NEARBY);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Opens Android App Notification Settings directly for QL-Printer (fallback to App Info). */
    public static void openAppNotificationSettings(Activity act) {
        if (act == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Intent ni = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                ni.putExtra(Settings.EXTRA_APP_PACKAGE, act.getPackageName());
                act.startActivity(ni);
                return;
            } catch (Throwable ignored) {
            }
        }
        openAppInfoSettings(act);
    }

    /**
     * Triggers the native Android in-app system pop-up for POST_NOTIFICATIONS on Android 13+,
     * falling back to App Notification Settings only if the OS silently suppresses the pop-up.
     */
    public static void openPreviewPermissionSetup(final Activity act) {
        if (act == null) return;
        if (Build.VERSION.SDK_INT >= 33
                && act.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            lastPermReqCode = REQ_RUNTIME_NOTIF;
            lastPermReqAtMs = SystemClock.uptimeMillis();
            lastPermPreRationale = act.shouldShowRequestPermissionRationale("android.permission.POST_NOTIFICATIONS");
            try {
                act.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_RUNTIME_NOTIF);
                return;
            } catch (Throwable ignored) {
                lastPermReqCode = 0;
            }
        }
        openAppNotificationSettings(act);
    }

    /** Returns short version name (e.g. "3.3.6") without build suffix, or "". */
    public static String appVersionShort(Context c) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Opens Android Print Services settings so the user can enable QL-Printer. */
    public static void openAndroidPrintSettings(Context c) {
        if (c == null) return;
        try {
            c.startActivity(new Intent(Settings.ACTION_PRINT_SETTINGS));
        } catch (Throwable t) {
            try {
                android.widget.Toast.makeText(c,
                        c.getString(R.string.fb_settings_error, t.getMessage()),
                        android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Opens Android Bluetooth settings so the user can toggle Bluetooth or pair a printer. */
    public static void openBluetoothSettings(Context c) {
        if (c == null) return;
        try {
            c.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (Throwable ignored) {
            if (c instanceof Activity) openAppInfoSettings((Activity) c);
        }
    }

    /**
     * Triggers the native Android in-app system pop-up for Nearby Devices (BLUETOOTH_CONNECT +
     * BLUETOOTH_SCAN) on Android 12+, or the native system "Turn on Bluetooth" pop-up if granted
     * while Bluetooth is off, falling back to Settings only if the OS suppresses the pop-up.
     */
    public static void requestBluetoothPermissions(Activity act) {
        if (act == null) return;
        if (Build.VERSION.SDK_INT >= 31 && !QlBluetooth.hasAllPermissions(act)) {
            java.util.ArrayList<String> missing = new java.util.ArrayList<>(2);
            if (!QlBluetooth.hasConnectPermission(act)) missing.add("android.permission.BLUETOOTH_CONNECT");
            if (!QlBluetooth.hasScanPermission(act)) missing.add("android.permission.BLUETOOTH_SCAN");
            if (!missing.isEmpty()) {
                lastPermReqCode = REQ_RUNTIME_NEARBY;
                lastPermReqAtMs = SystemClock.uptimeMillis();
                lastPermPreRationale = act.shouldShowRequestPermissionRationale("android.permission.BLUETOOTH_CONNECT")
                        || act.shouldShowRequestPermissionRationale("android.permission.BLUETOOTH_SCAN");
                try {
                    act.requestPermissions(missing.toArray(new String[0]), REQ_RUNTIME_NEARBY);
                    return;
                } catch (Throwable ignored) {
                    lastPermReqCode = 0;
                }
            }
            openAppPermissionsSettings(act);
            return;
        }
        if (!QlBluetooth.isBluetoothEnabled(act)) {
            try {
                act.startActivity(new Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE));
                return;
            } catch (Throwable ignored) {
            }
        }
        openBluetoothSettings(act);
    }

    /**
     * Handles onRequestPermissionsResult for native runtime pop-ups: if Android silently suppressed
     * the pop-up (< 220 ms denied with no rationale before or after), opens the exact OS settings page.
     */
    public static void handleRuntimePermissionResult(Activity act, int requestCode,
                                                     String[] permissions, int[] grantResults) {
        if (act == null || requestCode == 0 || requestCode != lastPermReqCode) return;
        long elapsed = SystemClock.uptimeMillis() - lastPermReqAtMs;
        boolean preRat = lastPermPreRationale;
        lastPermReqCode = 0;

        if (requestCode == REQ_RUNTIME_NEARBY) {
            if (QlBluetooth.hasAllPermissions(act)) return;
            boolean postRat = Build.VERSION.SDK_INT >= 31
                    && (act.shouldShowRequestPermissionRationale("android.permission.BLUETOOTH_CONNECT")
                    || act.shouldShowRequestPermissionRationale("android.permission.BLUETOOTH_SCAN"));
            if (elapsed < 220L && !preRat && !postRat) {
                openAppPermissionsSettings(act);
            }
        } else if (requestCode == REQ_RUNTIME_NOTIF) {
            if (QlPrintService.canPostNotifications(act)) return;
            boolean postRat = Build.VERSION.SDK_INT >= 33
                    && act.shouldShowRequestPermissionRationale("android.permission.POST_NOTIFICATIONS");
            if (elapsed < 220L && !preRat && !postRat) {
                openAppNotificationSettings(act);
            }
        }
    }

    /** Dynamically counts how many of the 4 setup items (Print Service, Overlay, Notifications, Nearby Devices) are enabled. */
    public static int countGrantedSetupItems(Context c) {
        if (c == null) return 0;
        int n = 0;
        if (QlPrintService.isServiceEnabled(c)) n++;
        if (QlPrintService.canOverlayPopup(c)) n++;
        if (QlPrintService.canPostNotifications(c)) n++;
        if (QlBluetooth.hasAllPermissions(c)) n++;
        return n;
    }

    /** Returns true when Preview before printing needs notification/overlay permission on Android 10+. */
    public static boolean needsPreviewPermissionBanner(Context c, SharedPreferences p) {
        return Build.VERSION.SDK_INT >= 29
                && PrinterStore.readPreviewPrintService(p)
                && !QlPrintService.canOverlayPopup(c)
                && !QlPrintService.canPostNotifications(c);
    }

    /** Borderless container below "Preview before printing" for the clickable orange overlay link. */
    public static LinearLayout buildPreviewPermBanner(Activity act) {
        LinearLayout panel = new LinearLayout(act);
        panel.setOrientation(LinearLayout.VERTICAL);
        refreshPreviewPermBanner(act, panel, act.getSharedPreferences("ql", Context.MODE_PRIVATE), null);
        return panel;
    }

    /**
     * Hides completely when overlay permission is active (or preview-before-printing is off).
     * When inactive, shows a single clickable orange "Needs overlay permission" line that opens
     * the Permissions dialog.
     */
    public static void refreshPreviewPermBanner(final Activity act, LinearLayout panel,
                                                SharedPreferences p, final Runnable openChecklist) {
        if (act == null || panel == null) return;
        panel.removeAllViews();
        if (Build.VERSION.SDK_INT < 23
                || !PrinterStore.readPreviewPrintService(p)
                || QlPrintService.canOverlayPopup(act)) {
            panel.setVisibility(View.GONE);
            return;
        }
        panel.setVisibility(View.VISIBLE);
        TextView tv = new TextView(act);
        tv.setText(act.getString(R.string.lbl_needs_overlay_perm));
        tv.setTextSize(13);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(color(act, R.color.status_warn_fg));
        tv.setPadding(dp(act, 2), dp(act, 2), dp(act, 8), dp(act, 8));
        TypedValue outVal = new TypedValue();
        if (act.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
            tv.setBackgroundResource(outVal.resourceId);
        }
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (openChecklist != null) openChecklist.run();
                else showPermissionsDialog(act, null);
            }
        });
        panel.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /**
     * Interactive, live-refreshing Permissions dialog shared by SettingsActivity and PrintOptionsActivity:
     *   1. Display Over Other Apps (Step 1 FIRST: App permissions → red-highlighted "All permissions",
     *      Step 2 SECOND: Display over other apps toggle)
     *   2. Preview Notifications fallback
     */
    public static void showPermissionsDialog(final Activity act, final Runnable[] activeRefreshHolder) {
        if (act == null) return;
        syncSplitNearbyPermissionIfNeeded(act);
        final android.app.Dialog dlg = new android.app.Dialog(act, R.style.AppTheme);

        ScrollView sv = new ScrollView(act);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(act, 16);
        root.setPadding(pad, dp(act, 12), pad, pad);

        LinearLayout hdr = subScreenHeaderBar(act, act.getString(R.string.perm_dialog_title), null,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dlg.dismiss();
                    }
                });
        final TextView summaryPill = pill(act, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        hdr.addView(summaryPill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(hdr);

        // ---- 1. Android Print Service (always visible with status + direct Print Settings button) ----
        final LinearLayout pService = subPanel(act);
        TextView tSvc = bodyText(act, act.getString(R.string.perm_print_title), false);
        tSvc.setTypeface(null, Typeface.BOLD);
        final TextView pillSvc = pill(act, "", R.drawable.bg_pill_warn, R.color.status_warn_fg);
        pService.addView(headerWithAction(act, tSvc, pillSvc));
        TextView dSvc = bodyText(act, act.getString(R.string.perm_print_desc), true);
        dSvc.setTextSize(12);
        dSvc.setPadding(0, dp(act, 4), 0, dp(act, 8));
        pService.addView(dSvc);
        TextView btnSvc = chipButton(act, act.getString(R.string.btn_open_print_settings),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openAndroidPrintSettings(act);
                    }
                });
        pService.addView(btnSvc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(pService);

        // ---- 1. Display Over Other Apps (+ 2-Step Visual Mini-Screen Walkthrough) ----
        LinearLayout p2 = subPanel(act);
        TextView t2 = bodyText(act, act.getString(R.string.perm_overlay_title), false);
        t2.setTypeface(null, Typeface.BOLD);
        final TextView pill2 = pill(act, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        p2.addView(headerWithAction(act, t2, pill2));
        TextView d2 = bodyText(act, act.getString(R.string.perm_overlay_desc), true);
        d2.setTextSize(12);
        d2.setPadding(0, dp(act, 4), 0, dp(act, 8));
        p2.addView(d2);

        // Step 1 FIRST: App permissions → top-right "All permissions" (highlighted in RED)
        final TextView restrictedTip = bodyText(act, act.getString(R.string.perm_restricted_tip), true);
        restrictedTip.setTextSize(11.5f);
        restrictedTip.setPadding(0, 0, 0, dp(act, 6));
        p2.addView(restrictedTip);

        final PermissionGuideView guideAllPerms =
                new PermissionGuideView(act, PermissionGuideView.MODE_ALL_PERMS);
        LinearLayout.LayoutParams g1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        g1Lp.bottomMargin = dp(act, 8);
        p2.addView(guideAllPerms, g1Lp);

        final TextView btnAppPerms = chipButton(act, act.getString(R.string.btn_perm_step1_appinfo),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openAppPermissionsSettings(act);
                    }
                });
        LinearLayout.LayoutParams s1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        s1Lp.bottomMargin = dp(act, 10);
        p2.addView(btnAppPerms, s1Lp);

        // Step 2 SECOND: Display over other apps toggle
        final PermissionGuideView guideOverlay =
                new PermissionGuideView(act, PermissionGuideView.MODE_OVERLAY);
        LinearLayout.LayoutParams g2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        g2Lp.bottomMargin = dp(act, 8);
        p2.addView(guideOverlay, g2Lp);

        final TextView btnOverlay = chipButton(act, act.getString(R.string.btn_perm_step2_overlay),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openOverlayPermissionSettings(act);
                    }
                });
        p2.addView(btnOverlay, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(p2);

        // ---- 2. Preview Notifications ----
        LinearLayout p3 = subPanel(act);
        TextView t3 = bodyText(act, act.getString(R.string.perm_notif_title), false);
        t3.setTypeface(null, Typeface.BOLD);
        final TextView pill3 = pill(act, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        p3.addView(headerWithAction(act, t3, pill3));
        TextView d3 = bodyText(act, act.getString(R.string.perm_notif_desc), true);
        d3.setTextSize(12);
        d3.setPadding(0, dp(act, 4), 0, dp(act, 8));
        p3.addView(d3);
        final TextView btn3 = chipButton(act, act.getString(R.string.btn_perm_allow_notif),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openPreviewPermissionSetup(act);
                    }
                });
        p3.addView(btn3, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(p3);

        // ---- 3. Bluetooth (Nearby Devices) ----
        LinearLayout pBt = subPanel(act);
        TextView tBt = bodyText(act, act.getString(R.string.perm_bt_title), false);
        tBt.setTypeface(null, Typeface.BOLD);
        final TextView pillBt = pill(act, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        pBt.addView(headerWithAction(act, tBt, pillBt));
        TextView dBt = bodyText(act, act.getString(R.string.perm_bt_desc), true);
        dBt.setTextSize(12);
        dBt.setPadding(0, dp(act, 4), 0, dp(act, 8));
        pBt.addView(dBt);
        final TextView btnBt = chipButton(act, act.getString(R.string.btn_perm_allow_bt),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        requestBluetoothPermissions(act);
                    }
                });
        pBt.addView(btnBt, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(pBt);

        sv.addView(root);

        final Runnable refreshDialog = new Runnable() {
            @Override
            public void run() {
                boolean svcOk = QlPrintService.isServiceEnabled(act);
                boolean ovlOk = QlPrintService.canOverlayPopup(act);
                boolean ntfOk = QlPrintService.canPostNotifications(act);
                boolean btOk = QlBluetooth.hasAllPermissions(act);
                int count = (svcOk ? 1 : 0) + (ovlOk ? 1 : 0) + (ntfOk ? 1 : 0) + (btOk ? 1 : 0);

                pService.setVisibility(View.VISIBLE);
                applyPermPill(act, pillSvc, svcOk, true);

                summaryPill.setText(act.getString(R.string.perm_summary_fmt, count, 4));
                boolean allGood = count == 4;
                summaryPill.setBackgroundResource(allGood ? R.drawable.bg_pill_ok
                        : (!svcOk ? R.drawable.bg_pill_warn : R.drawable.bg_pill_info));
                summaryPill.setTextColor(color(act, allGood ? R.color.status_ok_fg
                        : (!svcOk ? R.color.status_warn_fg : R.color.status_info_fg)));

                applyPermPill(act, pill2, ovlOk, false);
                applyPermPill(act, pill3, ntfOk, false);
                applyPermPill(act, pillBt, btOk, false);
                btnBt.setText(act.getString(btOk
                        ? R.string.btn_perm_bt_settings : R.string.btn_perm_allow_bt));

                boolean showStep1 = Build.VERSION.SDK_INT >= 33 && !ovlOk;
                guideAllPerms.setVisibility(showStep1 ? View.VISIBLE : View.GONE);
                restrictedTip.setVisibility(showStep1 ? View.VISIBLE : View.GONE);
                btnAppPerms.setVisibility(showStep1 ? View.VISIBLE : View.GONE);
                guideOverlay.setState(ovlOk);
                btnOverlay.setText(act.getString(showStep1
                        ? R.string.btn_perm_step2_overlay : R.string.btn_perm_open_overlay));
            }
        };
        refreshDialog.run();
        if (activeRefreshHolder != null && activeRefreshHolder.length > 0) {
            activeRefreshHolder[0] = refreshDialog;
        }

        dlg.setContentView(sv);
        applyWindowEdgeToEdge(act, dlg.getWindow(), sv, false);
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (activeRefreshHolder != null && activeRefreshHolder.length > 0
                        && activeRefreshHolder[0] == refreshDialog) {
                    activeRefreshHolder[0] = null;
                }
            }
        });
        dlg.show();
    }

    private static void applyPermPill(Context c, TextView pill, boolean granted, boolean required) {
        if (granted) {
            pill.setText("\u2714 " + c.getString(R.string.perm_pill_ok));
            pill.setBackgroundResource(R.drawable.bg_pill_ok);
            pill.setTextColor(color(c, R.color.status_ok_fg));
        } else if (required) {
            pill.setText(c.getString(R.string.perm_pill_req));
            pill.setBackgroundResource(R.drawable.bg_pill_warn);
            pill.setTextColor(color(c, R.color.status_warn_fg));
        } else {
            pill.setText(c.getString(R.string.perm_pill_opt));
            pill.setBackgroundResource(R.drawable.bg_pill_info);
            pill.setTextColor(color(c, R.color.status_info_fg));
        }
    }

    /**
     * Enables Android 15+ (targetSdkVersion 35) edge-to-edge display with idempotent WindowInsets
     * padding for system bars, display cutouts, and optional IME (soft keyboard).
     */
    public static void applyEdgeToEdge(final Activity act, final View contentRoot,
                                       final boolean includeIme) {
        if (act == null || contentRoot == null) return;
        applyWindowEdgeToEdge(act, act.getWindow(), contentRoot, includeIme);
    }

    /** Applies edge-to-edge WindowInsets to any Activity or full-screen Dialog window. */
    public static void applyWindowEdgeToEdge(final Context ctx, final android.view.Window win,
                                             final View contentRoot, final boolean includeIme) {
        if (ctx == null || contentRoot == null) return;
        configureEdgeToEdgeWindow(ctx, win);
        if (contentRoot instanceof ScrollView) {
            ((ScrollView) contentRoot).setClipToPadding(false);
        }
        final int baseL = contentRoot.getPaddingLeft();
        final int baseT = contentRoot.getPaddingTop();
        final int baseR = contentRoot.getPaddingRight();
        final int baseB = contentRoot.getPaddingBottom();
        contentRoot.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(
                    View v, android.view.WindowInsets insets) {
                if (Build.VERSION.SDK_INT >= 30) {
                    int mask = android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout()
                            | (includeIme ? android.view.WindowInsets.Type.ime() : 0);
                    android.graphics.Insets ins = insets.getInsets(mask);
                    v.setPadding(baseL + ins.left, baseT + ins.top,
                            baseR + ins.right, baseB + ins.bottom);
                    return android.view.WindowInsets.CONSUMED;
                }
                return applyLegacyWindowInsets(v, insets, baseL, baseT, baseR, baseB);
            }
        });
        contentRoot.requestApplyInsets();
    }

    private static boolean isNightMode(Context c) {
        int uiMode = c.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return uiMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    @SuppressWarnings("deprecation")
    private static void configureEdgeToEdgeWindow(Context ctx, android.view.Window win) {
        if (win == null) return;
        boolean lightBars = !isNightMode(ctx);
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
            if (Build.VERSION.SDK_INT >= 29) {
                win.setNavigationBarContrastEnforced(false);
            }
            win.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            win.setNavigationBarColor(android.graphics.Color.TRANSPARENT);
            android.view.WindowInsetsController ctrl = win.getInsetsController();
            if (ctrl != null) {
                int lightMask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(lightBars ? lightMask : 0, lightMask);
            }
        } else if (Build.VERSION.SDK_INT >= 21) {
            win.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            win.setNavigationBarColor(android.graphics.Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                win.setNavigationBarContrastEnforced(false);
            }
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (lightBars && Build.VERSION.SDK_INT >= 23) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (lightBars && Build.VERSION.SDK_INT >= 26) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            win.getDecorView().setSystemUiVisibility(flags);
        }
    }

    @SuppressWarnings("deprecation")
    private static android.view.WindowInsets applyLegacyWindowInsets(
            View v, android.view.WindowInsets insets,
            int baseL, int baseT, int baseR, int baseB) {
        v.setPadding(
                baseL + insets.getSystemWindowInsetLeft(),
                baseT + insets.getSystemWindowInsetTop(),
                baseR + insets.getSystemWindowInsetRight(),
                baseB + insets.getSystemWindowInsetBottom());
        return insets.consumeSystemWindowInsets();
    }
}
