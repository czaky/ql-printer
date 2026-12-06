package org.qlprint;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.print.PrintJobInfo;
import android.print.PrinterInfo;
import android.printservice.PrintService;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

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
    private Spinner halftoneSpin;
    private Spinner cutSpin;
    private Spinner rotSpin;
    private Spinner fitSpin;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);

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
        int cutMode = QlPrintService.readDefaultCutMode(p);
        int rotMode = Rasterizer.ROTATE_AUTO;
        int fitMode = BrotherRaster.FIT_BOTH;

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
            } else if (incomingJob.hasAdvancedOption(QlPrintService.OPT_DITHER)) {
                halftoneMode = incomingJob.getAdvancedIntOption(QlPrintService.OPT_DITHER) != 0
                        ? BrotherRaster.HALFTONE_DITHER : BrotherRaster.HALFTONE_SHARP;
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
        }

        setContentView(buildUi(pInfo, halftoneMode, cutMode, rotMode, fitMode));
    }

    private View buildUi(PrinterInfo pInfo, int halftoneMode, int cutMode, int rotMode, int fitMode) {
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
                mediaCard.addView(UiHelper.sectionTitle(this, getString(R.string.target_printer_media_section)));
                mediaCard.addView(UiHelper.bodyText(this,
                        entry.displayTitle() + " \u2022 " + entry.effectiveMediaSummary(this), false));
                if (entry.lastError != null && !entry.lastError.isEmpty()) {
                    mediaCard.addView(UiHelper.pill(this,
                            "\u25B2 " + UiHelper.localizeError(this, entry.lastError, false),
                            R.drawable.bg_pill_warn, R.color.status_warn_fg));
                }
                root.addView(mediaCard);
            }
        }

        LinearLayout optCard = UiHelper.card(this);
        optCard.addView(UiHelper.sectionTitle(this, getString(R.string.this_print_job_section)));

        optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_crop),
                getString(R.string.sw_auto_crop_sub), optAutoCrop,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                        optAutoCrop = isChecked;
                    }
                }));

        optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_length),
                getString(R.string.sw_auto_length_sub), optAutoLength,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                        optAutoLength = isChecked;
                    }
                }));

        optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_split_multi),
                getString(R.string.sw_split_multi_sub), optSplitMulti,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                        optSplitMulti = isChecked;
                    }
                }));

        optCard.addView(UiHelper.divider(this));

        halftoneSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_graphics_mode),
                getResources().getStringArray(R.array.halftone_modes), halftoneMode);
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
        b.putAdvancedOption(QlPrintService.OPT_CUT_MODE, cutSpin.getSelectedItemPosition());
        b.putAdvancedOption(QlPrintService.OPT_ROTATE, rotSpin.getSelectedItemPosition());
        if (fitSpin != null) {
            b.putAdvancedOption(QlPrintService.OPT_FIT_MODE, fitSpin.getSelectedItemPosition());
        }

        Intent res = new Intent();
        res.putExtra(PrintService.EXTRA_PRINT_JOB_INFO, b.build());
        setResult(RESULT_OK, res);
        finish();
    }
}
