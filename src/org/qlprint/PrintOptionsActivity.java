package org.qlprint;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.print.PrintJobInfo;
import android.print.PrinterInfo;
import android.printservice.PrintService;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.Locale;

/**
 * Native Android Print Sheet "More options" activity
 * (declared via android:advancedPrintOptionsActivity).
 *
 * Allows overriding crop, auto-length, Sharp vs Dithered mode, cut mode,
 * and orientation for a single print job without altering global defaults.
 */
public class PrintOptionsActivity extends Activity {

    private PrintJobInfo incomingJob;
    private boolean optAutoCrop;
    private boolean optAutoLength;
    private boolean optSplitMulti;
    private int optThresholdPct;
    private int optGammaX100;
    private Spinner halftoneSpin;
    private Spinner cropSpin;
    private Spinner printScopeSpin;
    private LinearLayout cropSwitchesBox;
    private LinearLayout previewPermBanner;
    private LinearLayout gammaBox;
    private TextView gammaValText;
    private TextView darknessValText;
    private Spinner cutSpin;
    private Spinner rotSpin;
    private Spinner fitSpin;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);
        Rasterizer.initLabelNet(this);

        Intent intent = getIntent();
        incomingJob = intent != null
                ? (PrintJobInfo) intent.getParcelableExtra(PrintService.EXTRA_PRINT_JOB_INFO) : null;
        PrinterInfo pInfo = intent != null
                ? (PrinterInfo) intent.getParcelableExtra(PrintService.EXTRA_PRINTER_INFO) : null;

        SharedPreferences p = getSharedPreferences("ql", MODE_PRIVATE);
        optAutoCrop = p.getBoolean("auto_crop", true);
        optAutoLength = p.getBoolean("auto_doc_length", true);
        optSplitMulti = p.getBoolean("split_multi", true);
        int halftoneMode = PrinterStore.readDefaultHalftoneMode(p);
        int cropMode = PrinterStore.readCropMode(p);
        int printScope = PrinterStore.readPrintScope(p);
        int cutMode = QlPrintService.readDefaultCutMode(p);
        int rotMode = Rasterizer.ROTATE_AUTO;
        int fitMode = BrotherRaster.FIT_BOTH;
        optThresholdPct = PrinterStore.readThresholdPct(p);
        optGammaX100 = PrinterStore.readPhotoGammaX100(p);

        if (incomingJob != null) {
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_AUTO_CROP)) {
                optAutoCrop = incomingJob.getAdvancedIntOption(QlPrintService.OPT_AUTO_CROP) != 0;
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_AUTO_LENGTH)) {
                optAutoLength = incomingJob.getAdvancedIntOption(QlPrintService.OPT_AUTO_LENGTH) != 0;
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_SPLIT_MULTI)) {
                optSplitMulti = incomingJob.getAdvancedIntOption(QlPrintService.OPT_SPLIT_MULTI) != 0;
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_HALFTONE)) {
                halftoneMode = incomingJob.getAdvancedIntOption(QlPrintService.OPT_HALFTONE);
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_CROP_MODE)) {
                cropMode = Math.max(0, Math.min(2,
                        incomingJob.getAdvancedIntOption(QlPrintService.OPT_CROP_MODE)));
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_PRINT_SCOPE)) {
                printScope = Math.max(0, Math.min(3,
                        incomingJob.getAdvancedIntOption(QlPrintService.OPT_PRINT_SCOPE)));
            } else if (incomingJob.getAttributes() != null
                    && incomingJob.getAttributes().getMediaSize() != null) {
                int msScope = QlPrintService.parseScopeFromMediaId(
                        incomingJob.getAttributes().getMediaSize().getId());
                if (msScope >= 0) printScope = msScope;
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_CUT_MODE)) {
                cutMode = incomingJob.getAdvancedIntOption(QlPrintService.OPT_CUT_MODE);
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_ROTATE)) {
                rotMode = incomingJob.getAdvancedIntOption(QlPrintService.OPT_ROTATE);
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_FIT_MODE)) {
                fitMode = incomingJob.getAdvancedIntOption(QlPrintService.OPT_FIT_MODE);
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_THRESHOLD)) {
                optThresholdPct = Math.max(10, Math.min(95,
                        incomingJob.getAdvancedIntOption(QlPrintService.OPT_THRESHOLD)));
            }
            if (incomingJob.hasAdvancedOption(QlPrintService.OPT_GAMMA_X100)) {
                optGammaX100 = Math.max(80, Math.min(240,
                        incomingJob.getAdvancedIntOption(QlPrintService.OPT_GAMMA_X100)));
            }
        }

        setContentView(buildUi(pInfo, halftoneMode, cropMode, printScope, cutMode, rotMode, fitMode));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (previewPermBanner != null) {
            SharedPreferences p = getSharedPreferences("ql", MODE_PRIVATE);
            previewPermBanner.setVisibility(
                    UiHelper.needsPreviewPermissionBanner(this, p) ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (previewPermBanner != null) {
            SharedPreferences p = getSharedPreferences("ql", MODE_PRIVATE);
            previewPermBanner.setVisibility(
                    UiHelper.needsPreviewPermissionBanner(this, p) ? View.VISIBLE : View.GONE);
        }
    }

    private View buildUi(PrinterInfo pInfo, int halftoneMode, int cropMode, int printScope, int cutMode, int rotMode, int fitMode) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiHelper.dp(this, 16);
        root.setPadding(pad, pad, pad, pad);

        String sub = pInfo != null ? pInfo.getName() : getString(R.string.print_options_subtitle);
        root.addView(UiHelper.headerBar(this, getString(R.string.print_options_title), sub));

        // Live media info summary if printer is known
        boolean isDieCut = false;
        if (pInfo != null && pInfo.getId() != null) {
            PrinterStore.PrinterEntry entry = PrinterStore.getById(this, pInfo.getId().getLocalId());
            if (entry != null) {
                isDieCut = entry.effectiveIsDieCut();
                LinearLayout mediaCard = UiHelper.card(this);
                BrotherRaster.IssueInfo issue = entry.classifyIssue();
                TextView statusPill = UiHelper.pill(this, "", R.drawable.bg_pill_ok, R.color.status_ok_fg);
                UiHelper.applyStatusPill(this, statusPill, issue, null);
                TextView mTitle = UiHelper.sectionTitle(this, getString(R.string.target_printer_media_section));
                mTitle.setPadding(0, 0, 0, 0);
                mediaCard.addView(UiHelper.headerWithAction(this, mTitle, statusPill));
                TextView subTv = UiHelper.bodyText(this,
                        entry.displayTitle() + " \u2022 " + entry.effectiveMediaSummary(this), false);
                subTv.setPadding(0, UiHelper.dp(this, 4), 0, 0);
                mediaCard.addView(subTv);
                if (issue.isErrorOrWarning()) {
                    TextView banner = new TextView(this);
                    banner.setText(UiHelper.formatIssue(this, issue, true));
                    banner.setTextSize(12);
                    banner.setTypeface(null, Typeface.BOLD);
                    banner.setTextColor(UiHelper.color(this, UiHelper.ledFgColorRes(issue.ledColor)));
                    banner.setBackgroundResource(issue.ledColor == BrotherRaster.LED_RED
                            ? R.drawable.bg_banner_err : R.drawable.bg_banner_warn);
                    int bpH = UiHelper.dp(this, 10);
                    int bpV = UiHelper.dp(this, 7);
                    banner.setPadding(bpH, bpV, bpH, bpV);
                    LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    blp2.topMargin = UiHelper.dp(this, 6);
                    mediaCard.addView(banner, blp2);
                }
                root.addView(mediaCard);
            }
        }

        LinearLayout optCard = UiHelper.card(this);
        optCard.addView(UiHelper.sectionTitle(this, getString(R.string.this_print_job_section)));

        SharedPreferences p = getSharedPreferences("ql", MODE_PRIVATE);
        previewPermBanner = UiHelper.buildPreviewPermBanner(this);
        previewPermBanner.setVisibility(
                UiHelper.needsPreviewPermissionBanner(this, p) ? View.VISIBLE : View.GONE);
        optCard.addView(previewPermBanner);

        printScopeSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_print_scope),
                getResources().getStringArray(R.array.print_scope_modes), printScope);

        cropSwitchesBox = new LinearLayout(this);
        cropSwitchesBox.setOrientation(LinearLayout.VERTICAL);
        cropSwitchesBox.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_crop),
                getString(R.string.sw_auto_crop_sub), optAutoCrop,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                        optAutoCrop = isChecked;
                    }
                }));

        cropSwitchesBox.addView(UiHelper.switchRow(this, getString(R.string.sw_split_multi),
                getString(R.string.sw_split_multi_sub), optSplitMulti,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                        optSplitMulti = isChecked;
                    }
                }));
        cropSwitchesBox.setVisibility(printScope == BrotherRaster.SCOPE_FULL_PAGE ? View.GONE : View.VISIBLE);
        optCard.addView(cropSwitchesBox);

        printScopeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                cropSwitchesBox.setVisibility(pos == BrotherRaster.SCOPE_FULL_PAGE ? View.GONE : View.VISIBLE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_length),
                getString(R.string.sw_auto_length_sub), optAutoLength,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                        optAutoLength = isChecked;
                    }
                }));

        optCard.addView(UiHelper.divider(this));

        cropSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_crop_mode),
                getResources().getStringArray(R.array.crop_modes), cropMode);

        halftoneSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_graphics_mode),
                getResources().getStringArray(R.array.halftone_modes), halftoneMode);

        gammaBox = new LinearLayout(this);
        gammaBox.setOrientation(LinearLayout.VERTICAL);
        TextView[] gammaOut = new TextView[1];
        gammaBox.addView(UiHelper.stepperRow(this, getString(R.string.lbl_photo_gamma_short),
                String.format(Locale.US, "%.2f", optGammaX100 / 100.0),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (optGammaX100 > 80) {
                            optGammaX100 = Math.max(80, optGammaX100 - 5);
                            gammaValText.setText(String.format(Locale.US, "%.2f", optGammaX100 / 100.0));
                        }
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (optGammaX100 < 240) {
                            optGammaX100 = Math.min(240, optGammaX100 + 5);
                            gammaValText.setText(String.format(Locale.US, "%.2f", optGammaX100 / 100.0));
                        }
                    }
                }, gammaOut));
        gammaValText = gammaOut[0];
        gammaBox.setVisibility(halftoneMode == BrotherRaster.HALFTONE_SHARP ? View.GONE : View.VISIBLE);
        optCard.addView(gammaBox);

        halftoneSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                gammaBox.setVisibility(pos == BrotherRaster.HALFTONE_SHARP ? View.GONE : View.VISIBLE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        TextView[] darkOut = new TextView[1];
        optCard.addView(UiHelper.stepperRow(this, getString(R.string.lbl_darkness_short),
                optThresholdPct + "%",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (optThresholdPct > 10) {
                            optThresholdPct = Math.max(10, optThresholdPct - 5);
                            darknessValText.setText(optThresholdPct + "%");
                        }
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (optThresholdPct < 95) {
                            optThresholdPct = Math.min(95, optThresholdPct + 5);
                            darknessValText.setText(optThresholdPct + "%");
                        }
                    }
                }, darkOut));
        darknessValText = darkOut[0];

        optCard.addView(UiHelper.divider(this));

        if (isDieCut) {
            fitSpin = UiHelper.addLabeledSpinner(this, optCard,
                    getString(R.string.lbl_fit_mode),
                    getResources().getStringArray(R.array.fit_modes), fitMode);
        }
        cutSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_cutter_mode),
                getResources().getStringArray(R.array.cut_modes), cutMode);
        rotSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_orientation),
                getResources().getStringArray(R.array.orientation_modes), rotMode);

        root.addView(optCard);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = UiHelper.dp(this, 6);
        TextView applyBtn = UiHelper.primaryButton(this, getString(R.string.btn_apply_job),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        applyAndFinish();
                    }
                });
        root.addView(applyBtn, blp);

        scroll.addView(root);
        return scroll;
    }

    private void applyAndFinish() {
        if (incomingJob == null) {
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        PrintJobInfo.Builder b = new PrintJobInfo.Builder(incomingJob);
        b.putAdvancedOption(QlPrintService.OPT_AUTO_CROP, optAutoCrop ? 1 : 0);
        b.putAdvancedOption(QlPrintService.OPT_AUTO_LENGTH, optAutoLength ? 1 : 0);
        b.putAdvancedOption(QlPrintService.OPT_SPLIT_MULTI, optSplitMulti ? 1 : 0);
        b.putAdvancedOption(QlPrintService.OPT_HALFTONE, halftoneSpin.getSelectedItemPosition());
        b.putAdvancedOption(QlPrintService.OPT_CROP_MODE, cropSpin.getSelectedItemPosition());
        b.putAdvancedOption(QlPrintService.OPT_PRINT_SCOPE, printScopeSpin.getSelectedItemPosition());
        b.putAdvancedOption(QlPrintService.OPT_CUT_MODE, cutSpin.getSelectedItemPosition());
        b.putAdvancedOption(QlPrintService.OPT_ROTATE, rotSpin.getSelectedItemPosition());
        b.putAdvancedOption(QlPrintService.OPT_THRESHOLD, optThresholdPct);
        b.putAdvancedOption(QlPrintService.OPT_GAMMA_X100, optGammaX100);
        if (fitSpin != null) {
            b.putAdvancedOption(QlPrintService.OPT_FIT_MODE, fitSpin.getSelectedItemPosition());
        }

        Intent res = new Intent();
        res.putExtra(PrintService.EXTRA_PRINT_JOB_INFO, b.build());
        setResult(RESULT_OK, res);
        finish();
    }
}
