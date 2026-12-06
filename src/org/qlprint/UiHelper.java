package org.qlprint;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

/** Shared UI factory helpers for cohesive Day/Night cards, pills, chips, and switch rows. */
public final class UiHelper {

    private UiHelper() {
    }

    public static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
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
        if (a == null || a.isFinishing()) return false;
        return Build.VERSION.SDK_INT < 17 || !a.isDestroyed();
    }

    public static LinearLayout headerBar(Context c, String title, String subtitle) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(c, 4), 0, dp(c, 12));

        ImageView icon = new ImageView(c);
        icon.setImageResource(R.drawable.ic_printer);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(c, 32), dp(c, 32));
        ilp.rightMargin = dp(c, 12);
        row.addView(icon, ilp);

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView tv = new TextView(c);
        tv.setText(title);
        tv.setTextSize(21);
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
        t.setTextColor(color(c, fgColorRes));
        t.setBackgroundResource(bgRes);
        t.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        return t;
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
        t.setMinHeight(dp(c, 44));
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

        Switch sw = new Switch(c);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);
        return row;
    }

    /**
     * Adds a secondary label + accessible wrapping Spinner to {@code parent}.
     * Supports multi-line text in both the selected view and dropdown items for large fonts.
     */
    public static Spinner addLabeledSpinner(final Context c, LinearLayout parent, String label,
                                            final String[] items, int selectedIdx) {
        TextView lbl = bodyText(c, label, true);
        lbl.setPadding(0, dp(c, 4), 0, dp(c, 2));
        parent.addView(lbl);
        Spinner sp = new Spinner(c);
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
        sp.setSelection(Math.max(0, Math.min(items.length - 1, selectedIdx)));
        parent.addView(sp);
        return sp;
    }

    /** Translates common pure-Java printer hardware errors + optional troubleshooting hint. */
    public static String localizeError(Context c, String rawErr, boolean withHint) {
        if (rawErr == null || rawErr.isEmpty()) return "";
        String l = rawErr.toLowerCase(Locale.US);
        String base = rawErr;
        String hint = "";
        if (l.contains("cover")) {
            base = c.getString(R.string.err_cover_open);
            hint = c.getString(R.string.hint_cover_open);
        } else if (l.contains("no media") || l.contains("empty")) {
            base = c.getString(R.string.err_no_media);
            hint = c.getString(R.string.hint_no_media);
        } else if (l.contains("jam")) {
            base = c.getString(R.string.err_jam);
            hint = c.getString(R.string.hint_jam);
        } else if (l.contains("wrong media")) {
            base = c.getString(R.string.err_wrong_media);
            hint = c.getString(R.string.hint_wrong_media);
        } else if (l.contains("offline") || l.contains("unreachable")) {
            base = c.getString(R.string.err_offline);
            hint = c.getString(R.string.hint_offline);
        }
        return (withHint && !hint.isEmpty()) ? (base + " \u2014 " + hint) : base;
    }

    /** Localizes region-adaptive halftone summary strings returned by pure-Java BrotherRaster. */
    public static String localizeRegions(Context c, String rawRegions) {
        if (rawRegions == null) return c.getString(R.string.region_sharp);
        if (rawRegions.contains("mixed")) return c.getString(R.string.region_mixed);
        if (rawRegions.contains("photo")) return c.getString(R.string.region_photo);
        return c.getString(R.string.region_sharp);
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
}
