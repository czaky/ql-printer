package org.qlprint;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Universal 1-Tap Label Printer for Android:
 *   - PDFs (ACTION_SEND / ACTION_VIEW)
 *   - Single or multiple Photos / Photo Edits (ACTION_SEND / ACTION_VIEW / ACTION_SEND_MULTIPLE)
 *   - Webpages shared from Chrome/browsers (renders live WebView or prints Title/URL text)
 *   - Highlighted text from any app (ACTION_PROCESS_TEXT) & shared notes (ACTION_SEND text/plain)
 *   - Quick Text Label composer (with Clipboard Paste & Bold Header)
 *
 * Automatically discovers printers on Wi-Fi if none are saved, auto-selects Photo Dithering
 * vs Sharp Barcode mode, and renders a live WYSIWYG thermal preview.
 */
public class SharePrintActivity extends Activity {

    private static final int MODE_PDF = 0;
    private static final int MODE_IMAGE = 1;
    private static final int MODE_TEXT = 2;
    private static final int MODE_WEB = 3;

    private String[] rotLabels;

    private SharedPreferences prefs;
    private List<PrinterStore.PrinterEntry> printers = new ArrayList<>();
    private volatile PrinterStore.PrinterEntry selectedPrinter;

    private int inputMode = MODE_TEXT;
    private volatile File tempPdf;
    private final List<Uri> imageUris = new ArrayList<>();
    private final List<File> cachedImages = new ArrayList<>();
    private volatile Bitmap sourceBitmap;
    private volatile int pageCount = 0;

    private String sharedUrl = null;
    private String initialText = "";
    private boolean boldFirstLine = true;
    private WebView webView;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean optAutoCrop;
    private boolean optSplitMulti;
    private int optHalftone;
    private boolean userChangedHalftone = false;
    private boolean suppressHalftoneCallback = false;
    private int optCutMode;
    private int optFitMode = BrotherRaster.FIT_BOTH;
    private int optRotation = Rasterizer.ROTATE_AUTO;
    private int copies = 1;

    private Spinner printerSpin;
    private TextView mediaBadge;
    private TextView smartHint;
    private TextView warningPill;
    private LabelPreviewView previewView;
    private TextView previewMeta;
    private TextView rotateChip;
    private TextView copiesText;
    private TextView printBtn;
    private Spinner halftoneSpin;
    private LinearLayout fitBox;
    private LinearLayout textCard;
    private EditText textEdit;
    private LinearLayout webModeRow;
    private TextView webChip, textChip;
    private Bitmap currentPreviewBmp;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            WebView.enableSlowWholeDocumentDraw();
        } catch (Throwable ignored) {
        }
        prefs = getSharedPreferences("ql", MODE_PRIVATE);
        CrashLog.install(this);
        rotLabels = getResources().getStringArray(R.array.rotate_short_labels);

        optAutoCrop = prefs.getBoolean("auto_crop", true);
        optSplitMulti = prefs.getBoolean("split_multi", true);
        optHalftone = PrinterStore.readDefaultHalftoneMode(prefs);
        optCutMode = QlPrintService.readDefaultCutMode(prefs);

        printers = PrinterStore.loadAll(this);
        selectedPrinter = PrinterStore.getDefaultPrinter(this);

        classifyIntent();
        if (inputMode == MODE_TEXT && optHalftone == BrotherRaster.HALFTONE_AUTO) {
            optHalftone = BrotherRaster.HALFTONE_SHARP;
        }
        setContentView(buildUi());

        if (printers.isEmpty()) {
            autoDiscoverPrintersAsync();
        } else {
            refreshSensorAsync();
        }
        loadInputAsync();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
        if (currentPreviewBmp != null && !currentPreviewBmp.isRecycled()) {
            currentPreviewBmp.recycle();
        }
        if (sourceBitmap != null && !sourceBitmap.isRecycled()) {
            sourceBitmap.recycle();
        }
        if (tempPdf != null) tempPdf.delete();
        synchronized (cachedImages) {
            for (File f : cachedImages) f.delete();
            cachedImages.clear();
        }
        super.onDestroy();
    }

    private void classifyIntent() {
        Intent i = getIntent();
        if (i == null || i.getBooleanExtra("quick_text_mode", false)) {
            inputMode = MODE_TEXT;
            initialText = "";
            return;
        }
        String action = i.getAction();
        String mime = i.getType() != null ? i.getType().toLowerCase() : "";

        if ("android.intent.action.PROCESS_TEXT".equals(action)) {
            CharSequence cs = i.getCharSequenceExtra("android.intent.extra.PROCESS_TEXT");
            initialText = cs != null ? cs.toString().trim() : "";
            inputMode = MODE_TEXT;
            return;
        }

        if (Intent.ACTION_SEND_MULTIPLE.equals(action) && mime.startsWith("image/")) {
            ArrayList<Uri> uris = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (uris != null) imageUris.addAll(uris);
            inputMode = MODE_IMAGE;
            return;
        }

        if (Intent.ACTION_SEND.equals(action) && mime.startsWith("text/")) {
            String txt = i.getStringExtra(Intent.EXTRA_TEXT);
            String subj = i.getStringExtra(Intent.EXTRA_SUBJECT);
            String combined = (subj != null && !subj.trim().isEmpty() && txt != null && !txt.contains(subj))
                    ? (subj.trim() + "\n" + txt.trim())
                    : (txt != null ? txt.trim() : "");
            initialText = combined;
            sharedUrl = extractFirstUrl(combined);
            inputMode = (sharedUrl != null) ? MODE_WEB : MODE_TEXT;
            return;
        }

        Uri uri = Intent.ACTION_SEND.equals(action)
                ? (Uri) i.getParcelableExtra(Intent.EXTRA_STREAM)
                : i.getData();
        if (uri != null) {
            boolean isPdf = mime.contains("pdf") || uri.toString().toLowerCase().endsWith(".pdf");
            if (isPdf) {
                inputMode = MODE_PDF;
            } else {
                imageUris.add(uri);
                inputMode = MODE_IMAGE;
            }
        } else {
            inputMode = MODE_TEXT;
        }
    }

    private static String extractFirstUrl(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("https?://\\S+", Pattern.CASE_INSENSITIVE).matcher(text);
        return m.find() ? m.group() : null;
    }

    private LinearLayout compactCard() {
        LinearLayout l = UiHelper.card(this);
        int p = UiHelper.dp(this, 12);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) l.getLayoutParams();
        lp.bottomMargin = UiHelper.dp(this, 8);
        return l;
    }

    private View buildUi() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int hPad = UiHelper.dp(this, 12);
        root.setPadding(hPad, UiHelper.dp(this, 10), hPad, UiHelper.dp(this, 8));

        String sub = inputMode == MODE_WEB ? getString(R.string.share_sub_web)
                : (inputMode == MODE_TEXT ? getString(R.string.share_sub_text)
                : (inputMode == MODE_IMAGE ? getString(R.string.share_sub_image)
                : getString(R.string.share_sub_pdf)));
        LinearLayout hdr = UiHelper.headerBar(this, getString(R.string.print_label_title), sub);
        hdr.setPadding(0, 0, 0, UiHelper.dp(this, 8));
        root.addView(hdr);

        // 1. Target Printer Card (compact: title + live media pill inline, spinner directly below)
        LinearLayout pCard = compactCard();
        boolean hasCachedErr = selectedPrinter != null
                && selectedPrinter.lastError != null && !selectedPrinter.lastError.isEmpty();
        mediaBadge = UiHelper.pill(this,
                selectedPrinter == null ? "\u25CF " + getString(R.string.searching_wifi)
                        : (hasCachedErr
                                ? "\u25B2 " + UiHelper.localizeError(this, selectedPrinter.lastError, false)
                                : "\u25CF " + selectedPrinter.effectiveMediaSummary(this)),
                selectedPrinter == null ? R.drawable.bg_pill_info
                        : (hasCachedErr ? R.drawable.bg_pill_warn : R.drawable.bg_pill_ok),
                selectedPrinter == null ? R.color.status_info_fg
                        : (hasCachedErr ? R.color.status_warn_fg : R.color.status_ok_fg));
        if (UiHelper.fontScale(this) < 1.35f) {
            mediaBadge.setSingleLine(true);
            mediaBadge.setEllipsize(TextUtils.TruncateAt.END);
        }
        TextView pTitle = UiHelper.sectionTitle(this, getString(R.string.target_printer_section));
        pTitle.setPadding(0, 0, 0, 0);
        pCard.addView(UiHelper.headerWithAction(this, pTitle, mediaBadge));

        printerSpin = new Spinner(this);
        populatePrinterSpinner();
        LinearLayout.LayoutParams psLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        psLp.topMargin = UiHelper.dp(this, 4);
        pCard.addView(printerSpin, psLp);
        root.addView(pCard);

        // 2. Webpage vs Text Mode Switcher (only when a URL was shared from a browser)
        webChip = UiHelper.chipButton(this, getString(R.string.btn_mode_web), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                inputMode = MODE_WEB;
                if (!userChangedHalftone && PrinterStore.readDefaultHalftoneMode(prefs) == BrotherRaster.HALFTONE_AUTO) {
                    setHalftoneProgrammatic(BrotherRaster.HALFTONE_AUTO);
                }
                updateModeUi();
                loadWebpage();
            }
        });
        textChip = UiHelper.chipButton(this, getString(R.string.btn_mode_text), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                inputMode = MODE_TEXT;
                if (!userChangedHalftone && PrinterStore.readDefaultHalftoneMode(prefs) == BrotherRaster.HALFTONE_AUTO) {
                    setHalftoneProgrammatic(BrotherRaster.HALFTONE_SHARP);
                }
                updateModeUi();
                renderTextAndPreview();
            }
        });
        webModeRow = UiHelper.buttonRow(this, webChip, textChip);
        webModeRow.setVisibility(sharedUrl != null ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams wmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wmLp.bottomMargin = UiHelper.dp(this, 8);
        webModeRow.setLayoutParams(wmLp);
        root.addView(webModeRow);

        // 3. Editable Text Label Card (visible in MODE_TEXT)
        textCard = compactCard();
        TextView tTitle = UiHelper.sectionTitle(this, getString(R.string.label_text_section));
        TextView pasteBtn = UiHelper.chipButton(this, getString(R.string.btn_paste), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pasteClipboard();
            }
        });
        textCard.addView(UiHelper.headerWithAction(this, tTitle, pasteBtn));

        textEdit = new EditText(this);
        textEdit.setHint(getString(R.string.hint_label_text));
        textEdit.setMinLines(2);
        textEdit.setMaxLines(3);
        textEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        textEdit.setTextColor(UiHelper.color(this, R.color.text_primary));
        textEdit.setText(initialText);
        textEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (inputMode == MODE_TEXT) {
                    uiHandler.removeCallbacks(debouncedTextRender);
                    uiHandler.postDelayed(debouncedTextRender, 180);
                }
            }
        });
        textCard.addView(textEdit);

        textCard.addView(UiHelper.switchRow(this, getString(R.string.sw_bold_first),
                getString(R.string.sw_bold_first_sub), boldFirstLine,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        boldFirstLine = checked;
                        if (inputMode == MODE_TEXT) renderTextAndPreview();
                    }
                }));
        root.addView(textCard);

        // 4. WYSIWYG Preview Card (always above the fold alongside Printer + pinned Print bar)
        LinearLayout prevCard = compactCard();
        rotateChip = UiHelper.chipButton(this, "\u21BB " + rotLabels[optRotation],
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        optRotation = (optRotation + 1) % rotLabels.length;
                        rotateChip.setText("\u21BB " + rotLabels[optRotation]);
                        rebuildPreviewAsync();
                    }
                });
        rotateChip.setTextSize(12);
        rotateChip.setMinHeight(UiHelper.dp(this, 34));
        rotateChip.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                UiHelper.dp(this, 10), UiHelper.dp(this, 4));
        TextView prevTitle = UiHelper.sectionTitle(this, getString(R.string.preview_section));
        prevTitle.setPadding(0, 0, 0, 0);
        LinearLayout prevHdr = UiHelper.headerWithAction(this, prevTitle, rotateChip);
        prevHdr.setPadding(0, 0, 0, UiHelper.dp(this, 6));
        prevCard.addView(prevHdr);

        warningPill = UiHelper.pill(this, "", R.drawable.bg_pill_warn, R.color.status_warn_fg);
        warningPill.setVisibility(View.GONE);
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wLp.bottomMargin = UiHelper.dp(this, 6);
        prevCard.addView(warningPill, wLp);

        previewView = new LabelPreviewView(this);
        prevCard.addView(previewView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        previewMeta = UiHelper.bodyText(this, getString(R.string.preparing_preview), true);
        previewMeta.setPadding(0, UiHelper.dp(this, 4), 0, 0);
        prevCard.addView(previewMeta);

        smartHint = UiHelper.bodyText(this, "", true);
        smartHint.setTextSize(12);
        smartHint.setVisibility(View.GONE);
        prevCard.addView(smartHint);
        root.addView(prevCard);

        // 5. Quick Options Card (below preview inside ScrollView)
        LinearLayout optCard = compactCard();
        optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_crop),
                getString(R.string.sw_auto_crop_sub), optAutoCrop,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        optAutoCrop = checked;
                        rebuildPreviewAsync();
                    }
                }));

        if (inputMode != MODE_TEXT) {
            optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_split_multi),
                    getString(R.string.sw_split_multi_sub), optSplitMulti,
                    new CompoundButton.OnCheckedChangeListener() {
                        @Override
                        public void onCheckedChanged(CompoundButton b, boolean checked) {
                            optSplitMulti = checked;
                            rebuildPreviewAsync();
                        }
                    }));
        }

        optCard.addView(UiHelper.divider(this));

        halftoneSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_graphics_mode),
                getResources().getStringArray(R.array.halftone_modes), optHalftone);
        halftoneSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (suppressHalftoneCallback) return;
                if (optHalftone != pos) {
                    userChangedHalftone = true;
                    optHalftone = pos;
                    rebuildPreviewAsync();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        fitBox = new LinearLayout(this);
        fitBox.setOrientation(LinearLayout.VERTICAL);
        fitBox.addView(UiHelper.divider(this));
        Spinner fitSpin = UiHelper.addLabeledSpinner(this, fitBox,
                getString(R.string.lbl_fit_mode),
                getResources().getStringArray(R.array.fit_modes), optFitMode);
        fitSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (optFitMode != pos) {
                    optFitMode = pos;
                    rebuildPreviewAsync();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        optCard.addView(fitBox);

        optCard.addView(UiHelper.divider(this));

        Spinner cutSpin = UiHelper.addLabeledSpinner(this, optCard,
                getString(R.string.lbl_cutter_mode),
                getResources().getStringArray(R.array.cut_modes), optCutMode);
        cutSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                optCutMode = pos;
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(optCard);

        scroll.addView(root);
        screen.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 6. Pinned Bottom Action Bar (always visible on the first screen — zero scrolling to Print)
        View barBorder = new View(this);
        barBorder.setBackgroundColor(UiHelper.color(this, R.color.stroke_card));
        screen.addView(barBorder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiHelper.dp(this, 1)));

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setBackgroundColor(UiHelper.color(this, R.color.bg_card));
        bottomBar.setPadding(hPad, UiHelper.dp(this, 8), hPad, UiHelper.dp(this, 8));

        LinearLayout copyBox = new LinearLayout(this);
        copyBox.setOrientation(LinearLayout.HORIZONTAL);
        copyBox.setGravity(Gravity.CENTER_VERTICAL);
        TextView minusBtn = UiHelper.chipButton(this, "\u2212", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (copies > 1) {
                    copies--;
                    copiesText.setText(copies + "\u00d7");
                }
            }
        });
        minusBtn.setMinWidth(UiHelper.dp(this, 42));
        minusBtn.setContentDescription(getString(R.string.lbl_copies));
        copyBox.addView(minusBtn);

        copiesText = UiHelper.bodyText(this, copies + "\u00d7", false);
        copiesText.setTypeface(null, Typeface.BOLD);
        copiesText.setPadding(UiHelper.dp(this, 10), 0, UiHelper.dp(this, 10), 0);
        copiesText.setContentDescription(getString(R.string.lbl_copies));
        copyBox.addView(copiesText);

        TextView plusBtn = UiHelper.chipButton(this, "+", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (copies < 99) {
                    copies++;
                    copiesText.setText(copies + "\u00d7");
                }
            }
        });
        plusBtn.setMinWidth(UiHelper.dp(this, 42));
        plusBtn.setContentDescription(getString(R.string.lbl_copies));
        copyBox.addView(plusBtn);

        printBtn = UiHelper.primaryButton(this, getString(R.string.btn_print_label), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                executePrint();
            }
        });

        if (UiHelper.fontScale(this) >= 1.4f) {
            bottomBar.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cbLp.gravity = Gravity.CENTER_HORIZONTAL;
            cbLp.bottomMargin = UiHelper.dp(this, 6);
            bottomBar.addView(copyBox, cbLp);
            bottomBar.addView(printBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            bottomBar.setOrientation(LinearLayout.HORIZONTAL);
            bottomBar.setGravity(Gravity.CENTER_VERTICAL);
            bottomBar.addView(copyBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            btnLp.leftMargin = UiHelper.dp(this, 10);
            bottomBar.addView(printBtn, btnLp);
        }
        screen.addView(bottomBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(UiHelper.color(this, R.color.bg_screen));
        sheetBg.setCornerRadius(UiHelper.dp(this, 16));
        sheetBg.setStroke(UiHelper.dp(this, 1), UiHelper.color(this, R.color.stroke_card));
        screen.setBackground(sheetBg);
        screen.setClipToOutline(true);
        screen.setClickable(true);

        FrameLayout backdrop = new FrameLayout(this);
        backdrop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setResult(Activity.RESULT_OK);
                finish();
            }
        });
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        int sm = UiHelper.dp(this, 8);
        slp.setMargins(sm, UiHelper.dp(this, 20), sm, sm);
        backdrop.addView(screen, slp);

        updateModeUi();
        return backdrop;
    }

    private final Runnable debouncedTextRender = new Runnable() {
        @Override
        public void run() {
            renderTextAndPreview();
        }
    };

    private void updateFitVisibility() {
        if (fitBox != null) {
            boolean fixed = selectedPrinter != null && selectedPrinter.effectiveIsDieCut();
            fitBox.setVisibility(fixed ? View.VISIBLE : View.GONE);
        }
    }

    private void updateModeUi() {
        textCard.setVisibility(inputMode == MODE_TEXT ? View.VISIBLE : View.GONE);
        updateFitVisibility();
        if (sharedUrl != null) {
            webChip.setBackgroundResource(inputMode == MODE_WEB ? R.drawable.bg_btn_primary : R.drawable.bg_chip);
            webChip.setTextColor(UiHelper.color(this, inputMode == MODE_WEB ? R.color.accent_text : R.color.chip_fg));
            textChip.setBackgroundResource(inputMode == MODE_TEXT ? R.drawable.bg_btn_primary : R.drawable.bg_chip);
            textChip.setTextColor(UiHelper.color(this, inputMode == MODE_TEXT ? R.color.accent_text : R.color.chip_fg));
        }
    }

    private void populatePrinterSpinner() {
        if (printers.isEmpty()) {
            printerSpin.setAdapter(new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_dropdown_item,
                    new String[]{getString(R.string.searching_wifi_placeholder)}));
            return;
        }
        String[] names = new String[printers.size()];
        int sel = 0;
        for (int i = 0; i < printers.size(); i++) {
            names[i] = printers.get(i).displayTitle() + " (" + printers.get(i).ip + ")";
            if (selectedPrinter != null && printers.get(i).id.equals(selectedPrinter.id)) sel = i;
        }
        printerSpin.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, names));
        printerSpin.setSelection(sel);
        printerSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos >= 0 && pos < printers.size()) {
                    selectedPrinter = printers.get(pos);
                    updateFitVisibility();
                    refreshSensorAsync();
                    if (inputMode == MODE_TEXT) renderTextAndPreview();
                    else rebuildPreviewAsync();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void pasteClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence cs = cd.getItemAt(0).coerceToText(this);
                    if (cs != null) {
                        textEdit.setText(cs.toString());
                        textEdit.setSelection(textEdit.getText().length());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void autoDiscoverPrintersAsync() {
        mediaBadge.setText("\u25CF " + getString(R.string.searching_wifi));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<PrinterStore.PrinterEntry> found =
                        LanDiscovery.discoverAndSync(SharePrintActivity.this, true);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
                        printers = found;
                        selectedPrinter = PrinterStore.getDefaultPrinter(SharePrintActivity.this);
                        populatePrinterSpinner();
                        updateFitVisibility();
                        if (selectedPrinter != null) {
                            mediaBadge.setText("\u25CF " + selectedPrinter.effectiveMediaSummary(SharePrintActivity.this));
                            mediaBadge.setBackgroundResource(R.drawable.bg_pill_ok);
                            mediaBadge.setTextColor(UiHelper.color(SharePrintActivity.this, R.color.status_ok_fg));
                            if (inputMode == MODE_TEXT) renderTextAndPreview();
                            else rebuildPreviewAsync();
                        } else {
                            mediaBadge.setText(getString(R.string.no_printer_badge));
                            mediaBadge.setBackgroundResource(R.drawable.bg_pill_warn);
                            mediaBadge.setTextColor(UiHelper.color(SharePrintActivity.this, R.color.status_warn_fg));
                        }
                    }
                });
            }
        }).start();
    }

    private void refreshSensorAsync() {
        final PrinterStore.PrinterEntry cur = selectedPrinter;
        if (cur == null || !cur.autoDetect) return;
        final boolean prevDieCut = cur.effectiveIsDieCut();
        final int prevRoll = cur.effectiveRollMm();
        final String prevDcId = cur.effectiveDieCutId();
        final boolean prevTwoColor = cur.effectiveTwoColor();
        final String prevModel = cur.model;

        new Thread(new Runnable() {
            @Override
            public void run() {
                final BrotherRaster.DetectedMedia det =
                        QlNet.detectMedia(cur.ip, cur.port, cur.model, 800, 800);
                final boolean reachable = det != null || QlNet.probe(cur.ip, cur.port, 500);
                if (det != null) {
                    PrinterStore.PrinterEntry updated =
                            PrinterStore.updateSensor(SharePrintActivity.this, cur.id, det, true);
                    if (updated != null) selectedPrinter = updated;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
                        if (!reachable) {
                            // IP may have changed via DHCP; self-heal seamlessly in background
                            autoDiscoverPrintersAsync();
                            return;
                        }
                        if (det != null && det.error != null) {
                            mediaBadge.setText("\u25B2 " + UiHelper.localizeError(
                                    SharePrintActivity.this, det.error, false));
                            mediaBadge.setBackgroundResource(R.drawable.bg_pill_warn);
                            mediaBadge.setTextColor(UiHelper.color(SharePrintActivity.this, R.color.status_warn_fg));
                        } else if (selectedPrinter != null) {
                            mediaBadge.setText("\u25CF " + selectedPrinter.effectiveMediaSummary(SharePrintActivity.this));
                            mediaBadge.setBackgroundResource(R.drawable.bg_pill_ok);
                            mediaBadge.setTextColor(UiHelper.color(SharePrintActivity.this, R.color.status_ok_fg));
                        }
                        updateFitVisibility();
                        PrinterStore.PrinterEntry now = selectedPrinter;
                        boolean changed = now != null && (now.effectiveIsDieCut() != prevDieCut
                                || now.effectiveRollMm() != prevRoll
                                || !now.effectiveDieCutId().equals(prevDcId)
                                || now.effectiveTwoColor() != prevTwoColor
                                || (now.model != null && !now.model.equals(prevModel)));
                        if (changed) {
                            if (inputMode == MODE_TEXT) renderTextAndPreview();
                            else rebuildPreviewAsync();
                        }
                    }
                });
            }
        }).start();
    }

    private void loadInputAsync() {
        if (inputMode == MODE_TEXT) {
            renderTextAndPreview();
            return;
        }
        if (inputMode == MODE_WEB) {
            loadWebpage();
            return;
        }
        if (inputMode == MODE_IMAGE) {
            if (imageUris.isEmpty()) {
                previewMeta.setText("No image received.");
                return;
            }
            final List<Uri> pendingUris = new ArrayList<>(imageUris);
            imageUris.clear();
            pageCount = pendingUris.size();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Bitmap firstBmp = null;
                        if (pendingUris.size() == 1) {
                            firstBmp = decodeUriBitmap(pendingUris.get(0));
                        } else {
                            long stamp = System.currentTimeMillis();
                            for (int idx = 0; idx < pendingUris.size(); idx++) {
                                File copy = copyUriToCache(pendingUris.get(idx),
                                        "share_img_" + stamp + "_" + idx + ".img");
                                if (copy != null) {
                                    synchronized (cachedImages) {
                                        cachedImages.add(copy);
                                    }
                                    if (firstBmp == null) {
                                        firstBmp = BitmapFactory.decodeFile(copy.getAbsolutePath());
                                    }
                                }
                            }
                        }
                        if (firstBmp == null) throw new IOException("Cannot decode image");
                        setSourceBitmap(firstBmp);
                        autoDetectDitherFor(firstBmp);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                                    setIntent(new Intent());
                                    rebuildPreviewAsync();
                                }
                            }
                        });
                    } catch (final Exception e) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                                    previewMeta.setText("Failed to load image: " + e.getMessage());
                                }
                            }
                        });
                    }
                }
            }).start();
            return;
        }

        // MODE_PDF
        Intent i = getIntent();
        final Uri uri = Intent.ACTION_SEND.equals(i.getAction())
                ? (Uri) i.getParcelableExtra(Intent.EXTRA_STREAM) : i.getData();
        if (uri == null) {
            previewMeta.setText("No PDF URI provided.");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File f = copyUriToCache(uri, "share_" + System.currentTimeMillis() + ".pdf");
                    if (f == null) throw new IOException("Cannot read shared PDF");
                    tempPdf = f;
                    ParcelFileDescriptor pfd = ParcelFileDescriptor.open(
                            f, ParcelFileDescriptor.MODE_READ_ONLY);
                    PdfRenderer renderer = null;
                    try {
                        renderer = new PdfRenderer(pfd);
                        pageCount = renderer.getPageCount();
                        if (pageCount > 0) {
                            PdfRenderer.Page pg = renderer.openPage(0);
                            try {
                                Bitmap bmp = Rasterizer.render300(pg);
                                setSourceBitmap(bmp);
                                autoDetectDitherFor(bmp);
                            } finally {
                                pg.close();
                            }
                        }
                    } finally {
                        if (renderer != null) renderer.close();
                        else pfd.close();
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                                setIntent(new Intent());
                                rebuildPreviewAsync();
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                                previewMeta.setText("Failed to load PDF: " + e.getMessage());
                            }
                        }
                    });
                }
            }
        }).start();
    }

    private void loadWebpage() {
        if (sharedUrl == null) return;
        previewMeta.setText(getString(R.string.loading_webpage, sharedUrl));
        if (webView == null) {
            webView = new WebView(this);
            WebSettings ws = webView.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(true);
            webView.setBackgroundColor(Color.WHITE);
        }
        final int webW = 1080;
        webView.measure(
                View.MeasureSpec.makeMeasureSpec(webW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY));
        webView.layout(0, 0, webW, 1600);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(final WebView view, String url) {
                uiHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SharePrintActivity.this) || inputMode != MODE_WEB) {
                            return;
                        }
                        int contentH = Math.max(800,
                                Math.min(3600, Math.round(view.getContentHeight() * view.getScale())));
                        view.measure(
                                View.MeasureSpec.makeMeasureSpec(webW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(contentH, View.MeasureSpec.EXACTLY));
                        view.layout(0, 0, webW, contentH);
                        Bitmap bmp = Bitmap.createBitmap(webW, contentH, Bitmap.Config.ARGB_8888);
                        bmp.eraseColor(Color.WHITE);
                        Canvas c = new Canvas(bmp);
                        view.draw(c);
                        setSourceBitmap(bmp);
                        pageCount = 1;
                        autoDetectDitherFor(bmp);
                        rebuildPreviewAsync();
                    }
                }, 450);
            }
        });
        webView.loadUrl(sharedUrl);
    }

    private void renderTextAndPreview() {
        PrinterStore.PrinterEntry cur = selectedPrinter;
        boolean dieCut = cur != null && cur.effectiveIsDieCut();
        int rollMm = cur != null ? cur.effectiveRollMm() : 62;
        BrotherRaster.DieCutSpec spec = dieCut ? BrotherRaster.lookupDieCut(cur.effectiveDieCutId()) : null;
        int printablePx = dieCut ? spec.printablePx : BrotherRaster.rollParams(rollMm)[1];
        int fixedRows = dieCut ? spec.rows : 0;

        String txt = textEdit != null ? textEdit.getText().toString() : initialText;
        Bitmap bmp = Rasterizer.renderTextBitmap(txt, printablePx, fixedRows, boldFirstLine);
        setSourceBitmap(bmp);
        pageCount = 1;
        rebuildPreviewAsync();
    }

    private void setHalftoneProgrammatic(final int mode) {
        optHalftone = mode;
        if (halftoneSpin != null && halftoneSpin.getSelectedItemPosition() != mode) {
            suppressHalftoneCallback = true;
            halftoneSpin.setSelection(mode);
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    suppressHalftoneCallback = false;
                }
            });
        }
    }

    private void autoDetectDitherFor(final Bitmap bmp) {
        if (bmp == null || userChangedHalftone) return;
        if (PrinterStore.readDefaultHalftoneMode(prefs) != BrotherRaster.HALFTONE_AUTO) return;
        final int detected = Rasterizer.detectOptimalHalftone(bmp);
        optHalftone = detected;
        final String regions = detected == BrotherRaster.HALFTONE_DITHER ? "photo dither"
                : (detected == BrotherRaster.HALFTONE_SHARP ? "sharp B/W"
                : "mixed sharp text/barcode + photo dither");
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
                if (!userChangedHalftone) {
                    setHalftoneProgrammatic(detected);
                }
                smartHint.setText(getString(R.string.smart_region_fmt,
                        UiHelper.localizeRegions(SharePrintActivity.this, regions)));
                smartHint.setVisibility(View.VISIBLE);
            }
        });
    }

    private synchronized void setSourceBitmap(Bitmap bmp) {
        sourceBitmap = bmp;
    }

    private File copyUriToCache(Uri uri, String filename) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) return null;
        File f = new File(getCacheDir(), filename);
        try {
            FileOutputStream out = new FileOutputStream(f);
            try {
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        return f;
    }

    private Bitmap decodeUriBitmap(Uri uri) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) return null;
        try {
            return BitmapFactory.decodeStream(in);
        } finally {
            in.close();
        }
    }

    private void rebuildPreviewAsync() {
        final Bitmap src = sourceBitmap;
        final PrinterStore.PrinterEntry cur = selectedPrinter;
        if (src == null || src.isRecycled()) return;
        final String model = cur != null ? cur.model : "QL-1110NWB";
        final boolean dieCut = cur != null && cur.effectiveIsDieCut();
        final int rollMm = cur != null ? cur.effectiveRollMm() : 62;
        final boolean twoColor = cur != null && cur.effectiveTwoColor();
        final BrotherRaster.DieCutSpec spec = dieCut
                ? BrotherRaster.lookupDieCut(cur.effectiveDieCutId()) : null;
        final int th = Rasterizer.thresholdPercentToByte(prefs.getInt("threshold", 70));
        final boolean doCrop = (inputMode != MODE_TEXT) && optAutoCrop;
        final boolean doSplit = (inputMode != MODE_TEXT) && optSplitMulti;
        final int halftone = optHalftone;

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int[] mp = BrotherRaster.modelParams(model);
                    int devicePx = mp[0] * 8;
                    int[] roll = BrotherRaster.rollParams(rollMm);
                    int printablePx = dieCut ? spec.printablePx : roll[1];
                    int rightMargin = dieCut ? spec.rightMargin(mp[1]) : (roll[2] + mp[1]);
                    int fixedRows = dieCut ? spec.rows : 0;

                    final List<Rasterizer.PageRaster> list = Rasterizer.renderBitmapMulti(
                            src, devicePx, printablePx, rightMargin,
                            QlPrintService.milsToDots(QlPrintService.mmToMils(100)),
                            fixedRows, dieCut, th, true, doCrop, doSplit, halftone,
                            optRotation, rollMm, twoColor,
                            dieCut ? optFitMode : BrotherRaster.FIT_BOTH);
                    final Rasterizer.PageRaster pr = list.get(0);
                    final int splitCount = list.size();
                    final Bitmap bmp = Rasterizer.previewBitmap(pr, devicePx, printablePx, rightMargin);
                    final boolean imp = UiHelper.isImperial(SharePrintActivity.this);
                    final float paperWMm;
                    final float paperLMm;
                    final boolean roundDc;
                    if (dieCut) {
                        int[] dims = BrotherRaster.dieCutDimsMm(spec);
                        paperWMm = dims[0];
                        paperLMm = dims[1];
                        roundDc = dims[0] == dims[1];
                    } else {
                        paperWMm = rollMm;
                        paperLMm = BrotherRaster.continuousPaperLengthMm(pr.rows);
                        roundDc = false;
                    }
                    final float printWMm = printablePx * 25.4f / 300f;
                    final float printHMm = pr.rows * 25.4f / 300f;
                    final String hAxis = BrotherRaster.formatAxisLabel(paperWMm, imp, true);
                    final String vAxis = BrotherRaster.formatAxisLabel(paperLMm, imp, false);
                    final String sizeText = BrotherRaster.formatAreaMeasure(paperWMm, paperLMm, imp, true);

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!UiHelper.isActivityAlive(SharePrintActivity.this)) {
                                bmp.recycle();
                                return;
                            }
                            if (currentPreviewBmp != null && !currentPreviewBmp.isRecycled()) {
                                currentPreviewBmp.recycle();
                            }
                            currentPreviewBmp = bmp;
                            previewView.setLabel(bmp, paperWMm, paperLMm, printWMm, printHMm,
                                    dieCut, roundDc, hAxis, vAxis);
                            String multi = "";
                            if (splitCount > 1) {
                                multi = getString(R.string.preview_split_fmt, splitCount);
                            } else if (pageCount > 1) {
                                multi = getString(inputMode == MODE_IMAGE
                                        ? R.string.preview_img_of_fmt
                                        : R.string.preview_page_of_fmt, pageCount);
                            }
                            previewMeta.setText(multi + sizeText);
                            if (pr.warning != null) {
                                warningPill.setText("\u25B2 " + pr.warning);
                                warningPill.setVisibility(View.VISIBLE);
                            } else {
                                warningPill.setVisibility(View.GONE);
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                                previewMeta.setText(getString(R.string.preview_error, e.getMessage()));
                            }
                        }
                    });
                }
            }
        }).start();
    }

    private void executePrint() {
        final PrinterStore.PrinterEntry initial = selectedPrinter;
        if (initial == null) {
            Toast.makeText(this, getString(R.string.still_searching), Toast.LENGTH_SHORT).show();
            autoDiscoverPrintersAsync();
            return;
        }
        boolean hasCachedImgs;
        synchronized (cachedImages) {
            hasCachedImgs = !cachedImages.isEmpty();
        }
        if (sourceBitmap == null && tempPdf == null && !hasCachedImgs) {
            Toast.makeText(this, getString(R.string.nothing_to_print), Toast.LENGTH_SHORT).show();
            return;
        }
        printBtn.setEnabled(false);
        printBtn.setText(getString(R.string.btn_printing));

        final int th = Rasterizer.thresholdPercentToByte(prefs.getInt("threshold", 70));
        final boolean hq = prefs.getBoolean("hq", true);
        final int maxLenMm = Math.max(30, prefs.getInt("max_len_mm", 250));
        final boolean allowLong = prefs.getBoolean("allow_long", false);
        final boolean doCrop = (inputMode != MODE_TEXT) && optAutoCrop;
        final boolean doSplit = (inputMode != MODE_TEXT) && optSplitMulti;
        final int halftone = optHalftone;

        new Thread(new Runnable() {
            @Override
            public void run() {
                String errMsg = null;
                PrinterStore.PrinterEntry cur = initial;
                try {
                    String model = cur.model;
                    boolean dieCut = cur.effectiveIsDieCut();
                    int rollMm = cur.effectiveRollMm();
                    BrotherRaster.DieCutSpec spec = dieCut
                            ? BrotherRaster.lookupDieCut(cur.effectiveDieCutId()) : null;

                    BrotherRaster.DetectedMedia det =
                            QlNet.detectMedia(cur.ip, cur.port, model, 1200, 1200);
                    if (det == null && !QlNet.probe(cur.ip, cur.port, 700)) {
                        PrinterStore.PrinterEntry healed =
                                LanDiscovery.healPrinter(SharePrintActivity.this, cur.id);
                        if (healed != null) {
                            cur = healed;
                            selectedPrinter = healed;
                            det = QlNet.detectMedia(cur.ip, cur.port, cur.model, 1200, 1200);
                        }
                    }
                    if (cur.autoDetect && det != null) {
                        PrinterStore.PrinterEntry up =
                                PrinterStore.updateSensor(SharePrintActivity.this, cur.id, det, true);
                        if (up != null) cur = up;
                        if (det.error != null) throw new IOException("Printer not ready: " + det.error);
                        if (det.mediaType == 0x00) throw new IOException("No media loaded");
                        if (det.model != null) model = det.model;
                        if (det.isUsable()) {
                            dieCut = det.dieCut;
                            if (dieCut) spec = det.dieCutSpec;
                            else rollMm = det.rollMm;
                        }
                    }
                    boolean twoColor = cur.effectiveTwoColor() && !dieCut && rollMm == 62;

                    int[] mp = BrotherRaster.modelParams(model);
                    int devicePx = mp[0] * 8;
                    int[] roll = BrotherRaster.rollParams(rollMm);
                    int printablePx = dieCut ? spec.printablePx : roll[1];
                    int rightMargin = dieCut ? spec.rightMargin(mp[1]) : (roll[2] + mp[1]);
                    int fixedRows = dieCut ? spec.rows : 0;
                    int targetRows = QlPrintService.milsToDots(QlPrintService.mmToMils(100));

                    List<Rasterizer.PageRaster> rendered = new ArrayList<>();

                    int fitMode = dieCut ? optFitMode : BrotherRaster.FIT_BOTH;

                    if (inputMode == MODE_PDF && tempPdf != null) {
                        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(
                                tempPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                        PdfRenderer renderer = null;
                        try {
                            renderer = new PdfRenderer(pfd);
                            for (int i = 0; i < renderer.getPageCount(); i++) {
                                PdfRenderer.Page pg = renderer.openPage(i);
                                try {
                                    rendered.addAll(Rasterizer.renderPageMulti(
                                            pg, devicePx, printablePx, rightMargin, targetRows,
                                            fixedRows, dieCut, th, true, doCrop, doSplit,
                                            halftone, optRotation, rollMm, twoColor, fitMode));
                                } finally {
                                    pg.close();
                                }
                            }
                        } finally {
                            if (renderer != null) renderer.close();
                            else pfd.close();
                        }
                    } else if (inputMode == MODE_IMAGE && !cachedImages.isEmpty()) {
                        List<File> files;
                        synchronized (cachedImages) {
                            files = new ArrayList<>(cachedImages);
                        }
                        for (File f : files) {
                            Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
                            if (bmp == null) continue;
                            try {
                                rendered.addAll(Rasterizer.renderBitmapMulti(
                                        bmp, devicePx, printablePx, rightMargin, targetRows,
                                        fixedRows, dieCut, th, true, doCrop, doSplit,
                                        halftone, optRotation, rollMm, twoColor, fitMode));
                            } finally {
                                bmp.recycle();
                            }
                        }
                    } else {
                        rendered.addAll(Rasterizer.renderBitmapMulti(
                                sourceBitmap, devicePx, printablePx, rightMargin, targetRows,
                                fixedRows, dieCut, th, true, doCrop, doSplit,
                                halftone, optRotation, rollMm, twoColor, fitMode));
                    }

                    byte[] stream = Rasterizer.encodePages(rendered, copies, model, dieCut, spec,
                            rollMm, twoColor, optCutMode, hq, maxLenMm, allowLong);
                    String netErr = QlNet.send(cur.ip, cur.port, stream);
                    if (netErr != null) throw new IOException(netErr);

                    PrinterStore.saveLastJob(SharePrintActivity.this, cur,
                            rendered.size() * copies, stream);
                } catch (Exception e) {
                    errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                }

                final String fErr = errMsg;
                final String targetName = cur.displayTitle();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
                        printBtn.setEnabled(true);
                        printBtn.setText(getString(R.string.btn_print_label));
                        if (fErr == null) {
                            Toast.makeText(SharePrintActivity.this,
                                    getString(R.string.sent_to_printer, targetName),
                                    Toast.LENGTH_SHORT).show();
                            setResult(Activity.RESULT_OK);
                            finish();
                        } else {
                            Toast.makeText(SharePrintActivity.this,
                                    getString(R.string.print_failed,
                                            UiHelper.localizeError(SharePrintActivity.this, fErr, false)),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }).start();
    }
}
