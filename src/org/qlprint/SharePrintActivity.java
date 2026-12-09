package org.qlprint;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.Patterns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;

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
    private final List<BrotherRaster.SourceHints> cachedImageHints = new ArrayList<>();
    private volatile BrotherRaster.SourceHints sourceHints = BrotherRaster.SourceHints.UNKNOWN;
    private String incomingReferrerPkg = null;
    private volatile Bitmap sourceBitmap;
    private volatile int pageCount = 0;

    private String sharedUrl = null;
    private String initialText = "";
    private boolean boldFirstLine = true;
    private int textGenMode = Rasterizer.GEN_TEXT_ONLY;
    private boolean pendingClipboardAutoPaste = false;
    private WebView webView;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean optAutoCrop;
    private boolean optAutoLength = true;
    private boolean optSplitMulti;
    private int optCropMode;
    private int optPrintScope;
    private boolean userPickedScope = false;
    private boolean autoScopeEnabled = true;
    private boolean mediaTransitionHold = false;
    private long mediaHoldReleaseAtMs = 0L;
    private boolean suppressScopeSpinCallback = false;
    private Rasterizer.ScopeInspection lastScopeInfo = null;
    private int optHalftone;
    private int autoDetectedHalftone = BrotherRaster.HALFTONE_AUTO;
    private boolean userChangedHalftone = false;
    private boolean suppressHalftoneCallback = false;
    private int optCutMode;
    private int optFitMode = BrotherRaster.FIT_BOTH;
    private int optRotation = Rasterizer.ROTATE_AUTO;
    private int optThresholdPct = PrinterStore.DEFAULT_THRESHOLD_PCT;
    private int optGammaX100 = PrinterStore.DEFAULT_PHOTO_GAMMA_X100;
    private int optTargetRows = 0;
    private int copies = 1;
    private String psJobToken = null;
    private boolean psJobCompleted = false;
    private volatile int previewLabelIndex = 0;
    private volatile int lastTotalItems = 1;
    private volatile int lastPreviewRotDeg = -1;
    private final float[][] scopeCustomCrop = new float[4][];
    private final int[] scopeLockedRot = new int[]{-1, -1, -1, -1};
    private final HashMap<String, float[]> itemCustomCrops = new HashMap<>();
    private final HashMap<String, Integer> itemLockedRot = new HashMap<>();
    private final HashSet<Integer> uncheckedItems = new HashSet<>();
    private final AtomicInteger previewSeq = new AtomicInteger(0);
    private final AtomicInteger textRenderSeq = new AtomicInteger(0);
    private volatile boolean sensorPollInFlight = false;
    private volatile boolean printJobInFlight = false;

    private Spinner printerSpin;
    private TextView mediaBadge;
    private TextView printerIssueBanner;
    private TextView smartHint;
    private LabelPreviewView previewView;
    private LinearLayout scopeChipRow;
    private LinearLayout itemTabBar;
    private HorizontalScrollView itemTabScroll;
    private LinearLayout itemTabStrip;
    private TextView itemAllNoneChip;
    private TextView previewMeta;
    private TextView resetCropChip;
    private TextView rotateChip;
    private LinearLayout scopeSpinBox;
    private Spinner scopeSpinRef;
    private TextView copiesText;
    private TextView printBtn;
    private Spinner halftoneSpin;
    private LinearLayout gammaBox;
    private LinearLayout fitBox;
    private LinearLayout textCard;
    private LinearLayout textGenChipRow;
    private EditText textEdit;
    private LinearLayout webModeRow;
    private TextView webChip, textChip;
    private Bitmap currentPreviewBmp;
    private volatile boolean bufferedJobAwaitingStart = false;
    private String bufferedJobPrinterId = null;
    private long bufferedPrintingStartedAtMs = -1L;
    private int bufferedIdleClearPolls = 0;
    private int bufferedOfflinePolls = 0;

    private void resetBufferedJobWatch() {
        bufferedJobAwaitingStart = false;
        bufferedJobPrinterId = null;
        bufferedPrintingStartedAtMs = -1L;
        bufferedIdleClearPolls = 0;
        bufferedOfflinePolls = 0;
    }

    private void finishPrintSuccess(String targetName) {
        resetBufferedJobWatch();
        printJobInFlight = false;
        uiHandler.removeCallbacks(liveSensorPoll);
        if (psJobToken != null) {
            psJobCompleted = true;
            QlPrintService.completePendingJob(psJobToken, null);
        }
        Toast.makeText(SharePrintActivity.this,
                getString(R.string.sent_to_printer, targetName),
                Toast.LENGTH_SHORT).show();
        setResult(Activity.RESULT_OK);
        finish();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("ql", MODE_PRIVATE);
        CrashLog.install(this);
        Rasterizer.initLabelNet(this);
        rotLabels = getResources().getStringArray(R.array.rotate_short_labels);

        optAutoCrop = prefs.getBoolean("auto_crop", true);
        optAutoLength = prefs.getBoolean("auto_doc_length", true);
        optSplitMulti = prefs.getBoolean("split_multi", true);
        optCropMode = PrinterStore.readCropMode(prefs);
        optPrintScope = PrinterStore.readPrintScope(prefs);
        optHalftone = PrinterStore.readDefaultHalftoneMode(prefs);
        autoDetectedHalftone = optHalftone;
        optCutMode = QlPrintService.readDefaultCutMode(prefs);
        optThresholdPct = PrinterStore.readThresholdPct(prefs);
        optGammaX100 = PrinterStore.readPhotoGammaX100(prefs);

        printers = PrinterStore.loadAll(this);
        selectedPrinter = PrinterStore.getDefaultPrinter(this);

        applyPendingPrintServiceJob();
        autoScopeEnabled = !userPickedScope && (optPrintScope == BrotherRaster.SCOPE_SMART_AUTO);
        classifyIntent();
        if (savedInstanceState != null) {
            copies = Math.max(1, Math.min(99, savedInstanceState.getInt("copies", copies)));
            optRotation = Math.max(0, Math.min(rotLabels.length - 1,
                    savedInstanceState.getInt("opt_rotation", optRotation)));
            optPrintScope = Math.max(0, Math.min(3, savedInstanceState.getInt("opt_print_scope", optPrintScope)));
            userPickedScope = savedInstanceState.getBoolean("user_picked_scope", userPickedScope);
            autoScopeEnabled = savedInstanceState.getBoolean("auto_scope_enabled", autoScopeEnabled);
            optCropMode = Math.max(0, Math.min(2, savedInstanceState.getInt("opt_crop_mode", optCropMode)));
            optHalftone = Math.max(0, Math.min(2, savedInstanceState.getInt("opt_halftone", optHalftone)));
            userChangedHalftone = savedInstanceState.getBoolean("user_changed_halftone", userChangedHalftone);
            optCutMode = Math.max(0, Math.min(2, savedInstanceState.getInt("opt_cut_mode", optCutMode)));
            optFitMode = Math.max(0, Math.min(3, savedInstanceState.getInt("opt_fit_mode", optFitMode)));
            optThresholdPct = Math.max(10, Math.min(95, savedInstanceState.getInt("opt_threshold", optThresholdPct)));
            optGammaX100 = Math.max(55, Math.min(260, savedInstanceState.getInt("opt_gamma", optGammaX100)));
            optAutoCrop = savedInstanceState.getBoolean("opt_auto_crop", optAutoCrop);
            optAutoLength = savedInstanceState.getBoolean("opt_auto_length", optAutoLength);
            optSplitMulti = savedInstanceState.getBoolean("opt_split_multi", optSplitMulti);
            boldFirstLine = savedInstanceState.getBoolean("bold_first_line", boldFirstLine);
            textGenMode = Math.max(0, Math.min(3, savedInstanceState.getInt("text_gen_mode", textGenMode)));
            previewLabelIndex = Math.max(0, savedInstanceState.getInt("preview_label_idx", previewLabelIndex));
            for (int s = 1; s <= 3; s++) {
                float[] savedCrop = savedInstanceState.getFloatArray("custom_crop_" + s);
                if (savedCrop != null && savedCrop.length == 4) {
                    scopeCustomCrop[s] = savedCrop;
                }
                scopeLockedRot[s] = savedInstanceState.getInt("locked_rot_" + s, -1);
            }
            String[] savedRotKeys = savedInstanceState.getStringArray("item_locked_rot_keys");
            int[] savedRotVals = savedInstanceState.getIntArray("item_locked_rot_vals");
            if (savedRotKeys != null && savedRotVals != null && savedRotKeys.length == savedRotVals.length) {
                for (int i = 0; i < savedRotKeys.length; i++) {
                    if (savedRotKeys[i] != null) itemLockedRot.put(savedRotKeys[i], savedRotVals[i]);
                }
            }
            int[] savedUnchecked = savedInstanceState.getIntArray("unchecked_items");
            if (savedUnchecked != null) {
                for (int idx : savedUnchecked) uncheckedItems.add(idx);
            }
        }
        if (inputMode == MODE_TEXT && optHalftone == BrotherRaster.HALFTONE_AUTO) {
            optHalftone = BrotherRaster.HALFTONE_SHARP;
        }
        View rootView = buildUi();
        setContentView(rootView);
        UiHelper.applyEdgeToEdge(this, rootView, true);

        if (printers.isEmpty()) {
            autoDiscoverPrintersAsync();
        } else {
            refreshSensorAsync();
        }
        loadInputAsync();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("copies", copies);
        out.putInt("opt_rotation", optRotation);
        out.putInt("opt_print_scope", optPrintScope);
        out.putBoolean("user_picked_scope", userPickedScope);
        out.putBoolean("auto_scope_enabled", autoScopeEnabled);
        out.putInt("opt_crop_mode", optCropMode);
        out.putInt("opt_halftone", optHalftone);
        out.putBoolean("user_changed_halftone", userChangedHalftone);
        out.putInt("opt_cut_mode", optCutMode);
        out.putInt("opt_fit_mode", optFitMode);
        out.putInt("opt_threshold", optThresholdPct);
        out.putInt("opt_gamma", optGammaX100);
        out.putBoolean("opt_auto_crop", optAutoCrop);
        out.putBoolean("opt_auto_length", optAutoLength);
        out.putBoolean("opt_split_multi", optSplitMulti);
        out.putBoolean("bold_first_line", boldFirstLine);
        out.putInt("text_gen_mode", textGenMode);
        out.putInt("preview_label_idx", previewLabelIndex);
        for (int s = 1; s <= 3; s++) {
            if (scopeCustomCrop[s] != null) {
                out.putFloatArray("custom_crop_" + s, scopeCustomCrop[s]);
            }
            if (scopeLockedRot[s] >= 0) {
                out.putInt("locked_rot_" + s, scopeLockedRot[s]);
            }
        }
        if (!itemLockedRot.isEmpty()) {
            String[] rKeys = new String[itemLockedRot.size()];
            int[] rVals = new int[itemLockedRot.size()];
            int rk = 0;
            for (java.util.Map.Entry<String, Integer> en : itemLockedRot.entrySet()) {
                rKeys[rk] = en.getKey();
                rVals[rk] = en.getValue();
                rk++;
            }
            out.putStringArray("item_locked_rot_keys", rKeys);
            out.putIntArray("item_locked_rot_vals", rVals);
        }
        if (!uncheckedItems.isEmpty()) {
            int[] arr = new int[uncheckedItems.size()];
            int k = 0;
            for (Integer idx : uncheckedItems) arr[k++] = idx;
            out.putIntArray("unchecked_items", arr);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!printJobInFlight && selectedPrinter != null && !sensorPollInFlight) {
            refreshSensorAsync();
        }
        scheduleNextSensorPoll();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && pendingClipboardAutoPaste) {
            pendingClipboardAutoPaste = false;
            pasteClipboard();
        }
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(liveSensorPoll);
        super.onPause();
    }

    private final Runnable liveSensorPoll = new Runnable() {
        @Override
        public void run() {
            if (!UiHelper.isActivityAlive(SharePrintActivity.this) || printJobInFlight) return;
            if (selectedPrinter != null && !sensorPollInFlight) {
                refreshSensorAsync();
            }
            scheduleNextSensorPoll();
        }
    };

    private void scheduleNextSensorPoll() {
        uiHandler.removeCallbacks(liveSensorPoll);
        long intervalMs = bufferedJobAwaitingStart
                ? 500L
                : ((selectedPrinter != null && selectedPrinter.classifyIssue().isErrorOrWarning())
                        ? 3500L : PrinterStore.readPollIntervalMs(prefs));
        uiHandler.postDelayed(liveSensorPoll, intervalMs);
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
        if (!printJobInFlight && sourceBitmap != null && !sourceBitmap.isRecycled()) {
            sourceBitmap.recycle();
        }
        if (isFinishing()) {
            if (psJobToken != null) {
                if (!psJobCompleted) {
                    QlPrintService.cancelPendingJob(psJobToken);
                }
            } else if (tempPdf != null) {
                tempPdf.delete();
            }
            synchronized (cachedImages) {
                for (File f : cachedImages) f.delete();
                cachedImages.clear();
            }
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (psJobToken != null && !psJobCompleted) {
            QlPrintService.cancelPendingJob(psJobToken);
            psJobToken = null;
        }
        setIntent(intent);
        recreate();
    }

    private void applyPendingPrintServiceJob() {
        Intent i = getIntent();
        if (i == null) return;
        String tok = i.getStringExtra("ps_job_token");
        if (tok == null) return;
        QlPrintService.PendingServiceJob pj = QlPrintService.peekPendingJob(tok);
        if (pj == null) return;
        QlPrintService.markPreviewOpened(tok);
        psJobToken = tok;
        inputMode = MODE_PDF;
        tempPdf = pj.pdfFile;
        QlPrintService.JobOptions o = pj.opts;
        if (o != null) {
            if (o.printerId != null) {
                for (PrinterStore.PrinterEntry pe : printers) {
                    if (o.printerId.equals(pe.id)) {
                        selectedPrinter = pe;
                        break;
                    }
                }
            }
            copies = Math.max(1, Math.min(99, o.copies));
            optTargetRows = o.targetRows;
            optAutoCrop = o.autoCrop;
            optAutoLength = o.autoLength;
            optSplitMulti = o.splitMulti;
            optHalftone = o.halftoneMode;
            if (o.halftoneMode != BrotherRaster.HALFTONE_AUTO) userChangedHalftone = true;
            optCutMode = o.cutMode;
            optRotation = Math.max(0, Math.min(rotLabels.length - 1, o.rotationMode));
            optFitMode = o.fitMode;
            optThresholdPct = o.thresholdPct;
            optGammaX100 = o.gammaX100;
            optCropMode = o.cropMode;
            optPrintScope = o.printScope;
            userPickedScope = pj.explicitScope;
        }
    }

    private void classifyIntent() {
        if (psJobToken != null) {
            sourceHints = BrotherRaster.SourceHints.PDF;
            return;
        }
        captureIncomingReferrer();
        Intent i = getIntent();
        if (i == null || i.getBooleanExtra("quick_text_mode", false)
                || i.getBooleanExtra("clipboard_qr_mode", false)) {
            inputMode = MODE_TEXT;
            sourceHints = BrotherRaster.SourceHints.TEXT;
            initialText = "";
            if (i != null && i.getBooleanExtra("clipboard_qr_mode", false)) {
                textGenMode = Rasterizer.GEN_QR_ONLY;
                pendingClipboardAutoPaste = true;
            }
            return;
        }
        String action = i.getAction();
        String mime = i.getType() != null ? i.getType().toLowerCase(Locale.US) : "";

        if ("android.intent.action.PROCESS_TEXT".equals(action)) {
            CharSequence cs = i.getCharSequenceExtra("android.intent.extra.PROCESS_TEXT");
            initialText = cs != null ? cs.toString().trim() : "";
            inputMode = MODE_TEXT;
            sourceHints = BrotherRaster.SourceHints.TEXT;
            if (QlBarcodeGen.looksLikeQrPayload(initialText)) {
                textGenMode = Rasterizer.GEN_QR_ONLY;
            }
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
            sourceHints = (inputMode == MODE_WEB)
                    ? BrotherRaster.SourceHints.WEBPAGE
                    : BrotherRaster.SourceHints.TEXT;
            return;
        }

        Uri uri = Intent.ACTION_SEND.equals(action)
                ? (Uri) i.getParcelableExtra(Intent.EXTRA_STREAM)
                : i.getData();
        if (uri != null) {
            String resolved = mime;
            if (resolved.isEmpty() || "*/*".equals(resolved) || "application/octet-stream".equals(resolved)) {
                try {
                    String crType = getContentResolver().getType(uri);
                    if (crType != null) resolved = crType.toLowerCase(Locale.US);
                } catch (Throwable ignored) {
                }
            }
            if (resolved.isEmpty() || "*/*".equals(resolved) || "application/octet-stream".equals(resolved)) {
                String ext = MimeTypeMap.getFileExtensionFromUrl(uri.toString());
                if (ext != null && !ext.isEmpty()) {
                    String mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.US));
                    if (mapped != null) resolved = mapped.toLowerCase(Locale.US);
                }
            }
            boolean isPdf = resolved.contains("pdf") || uri.toString().toLowerCase(Locale.US).endsWith(".pdf");
            if (isPdf) {
                inputMode = MODE_PDF;
                sourceHints = new BrotherRaster.SourceHints(
                        BrotherRaster.SourceHints.ORIGIN_PDF, false, false,
                        incomingReferrerPkg, "application/pdf", queryDisplayName(uri));
            } else {
                imageUris.add(uri);
                inputMode = MODE_IMAGE;
            }
        } else {
            inputMode = MODE_TEXT;
            sourceHints = BrotherRaster.SourceHints.TEXT;
        }
    }

    private void captureIncomingReferrer() {
        try {
            if (Build.VERSION.SDK_INT >= 22) {
                Uri ref = getReferrer();
                if (ref != null && "android-app".equals(ref.getScheme())) {
                    incomingReferrerPkg = ref.getHost();
                    return;
                }
            }
            Intent i = getIntent();
            if (i != null) {
                String refName = i.getStringExtra(Intent.EXTRA_REFERRER_NAME);
                if (refName != null && refName.startsWith("android-app://")) {
                    incomingReferrerPkg = Uri.parse(refName).getHost();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private String queryDisplayName(Uri uri) {
        if (uri == null) return null;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return uri.getLastPathSegment();
    }

    private BrotherRaster.SourceHints buildImageSourceHints(Uri uri, File cachedFile) {
        String displayName = queryDisplayName(uri);
        String mime = null;
        try {
            if (uri != null) mime = getContentResolver().getType(uri);
        } catch (Throwable ignored) {
        }
        boolean hasCameraExif = false;
        int rawW = 0;
        int rawH = 0;
        if (cachedFile != null && cachedFile.exists()) {
            try {
                BitmapFactory.Options b = new BitmapFactory.Options();
                b.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(cachedFile.getAbsolutePath(), b);
                rawW = b.outWidth;
                rawH = b.outHeight;
            } catch (Throwable ignored) {
            }
            try {
                ExifInterface exif = new ExifInterface(cachedFile.getAbsolutePath());
                hasCameraExif = !TextUtils.isEmpty(exif.getAttribute(ExifInterface.TAG_MAKE))
                        || !TextUtils.isEmpty(exif.getAttribute(ExifInterface.TAG_MODEL))
                        || !TextUtils.isEmpty(exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH))
                        || !TextUtils.isEmpty(exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME))
                        || !TextUtils.isEmpty(exif.getAttribute("FNumber"))
                        || !TextUtils.isEmpty(exif.getAttribute("ISOSpeedRatings"));
            } catch (Throwable ignored) {
            }
        }
        boolean matchesScreen = false;
        if (rawW > 0 && rawH > 0) {
            try {
                int scrW;
                int scrH;
                if (Build.VERSION.SDK_INT >= 30) {
                    scrW = getWindowManager().getCurrentWindowMetrics().getBounds().width();
                    scrH = getWindowManager().getCurrentWindowMetrics().getBounds().height();
                } else {
                    DisplayMetrics dm = getResources().getDisplayMetrics();
                    scrW = dm.widthPixels;
                    scrH = dm.heightPixels;
                }
                int imgShort = Math.min(rawW, rawH);
                int imgLong = Math.max(rawW, rawH);
                int scrShort = Math.min(scrW, scrH);
                int scrLong = Math.max(scrW, scrH);
                matchesScreen = (scrShort > 0 && scrLong > 0)
                        && Math.abs(imgShort - scrShort) <= 4
                        && imgLong >= (scrLong * 85) / 100
                        && imgLong <= (scrLong * 115) / 100;
            } catch (Throwable ignored) {
            }
        }
        return BrotherRaster.SourceHints.classifyImage(
                hasCameraExif, matchesScreen, incomingReferrerPkg, mime, displayName);
    }

    private static String extractFirstUrl(String text) {
        if (text == null) return null;
        Matcher m = Patterns.WEB_URL.matcher(text);
        while (m.find()) {
            String cand = m.group();
            String low = cand.toLowerCase(Locale.US);
            if (low.startsWith("http://") || low.startsWith("https://")) {
                return cand;
            }
        }
        return null;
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

        String sub = psJobToken != null ? getString(R.string.share_sub_print_svc)
                : (inputMode == MODE_WEB ? getString(R.string.share_sub_web)
                : (inputMode == MODE_TEXT ? getString(R.string.share_sub_text)
                : (inputMode == MODE_IMAGE ? getString(R.string.share_sub_image)
                : getString(R.string.share_sub_pdf))));
        LinearLayout hdr = UiHelper.headerBar(this, getString(R.string.print_label_title), sub);
        hdr.setPadding(0, 0, 0, UiHelper.dp(this, 8));
        root.addView(hdr);

        // 1. Target Printer Card (compact: title + live LED/media pill inline, spinner + issue banner below)
        LinearLayout pCard = compactCard();
        mediaBadge = UiHelper.pill(this, getString(R.string.pill_scanning),
                R.drawable.bg_pill_info, R.color.status_info_fg);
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

        printerIssueBanner = new TextView(this);
        printerIssueBanner.setTextSize(12);
        printerIssueBanner.setTypeface(null, Typeface.BOLD);
        int bPadH = UiHelper.dp(this, 10);
        int bPadV = UiHelper.dp(this, 7);
        printerIssueBanner.setPadding(bPadH, bPadV, bPadH, bPadV);
        printerIssueBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams ibLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ibLp.topMargin = UiHelper.dp(this, 6);
        pCard.addView(printerIssueBanner, ibLp);
        updatePrinterStatusUi();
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

        textGenChipRow = new LinearLayout(this);
        textGenChipRow.setOrientation(LinearLayout.HORIZONTAL);
        textGenChipRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tgcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tgcLp.topMargin = UiHelper.dp(this, 6);
        int[] genLabels = {
                R.string.chip_gen_text, R.string.chip_gen_qr,
                R.string.chip_gen_qr_text, R.string.chip_gen_barcode
        };
        for (int gm = 0; gm < genLabels.length; gm++) {
            final int modeVal = gm;
            TextView gChip = UiHelper.chipButton(this, getString(genLabels[gm]),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            if (textGenMode != modeVal) {
                                textGenMode = modeVal;
                                refreshTextGenChips();
                                renderTextAndPreview();
                            }
                        }
                    });
            gChip.setTag(modeVal);
            gChip.setTextSize(11.5f);
            gChip.setMinHeight(UiHelper.dp(this, 34));
            gChip.setPadding(UiHelper.dp(this, 6), UiHelper.dp(this, 4),
                    UiHelper.dp(this, 6), UiHelper.dp(this, 4));
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (gm > 0) glp.leftMargin = UiHelper.dp(this, 4);
            textGenChipRow.addView(gChip, glp);
        }
        textCard.addView(textGenChipRow, tgcLp);
        refreshTextGenChips();

        textEdit = UiHelper.styledInput(this, getString(R.string.hint_label_text),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        textEdit.setMinLines(2);
        textEdit.setMaxLines(3);
        textEdit.setGravity(Gravity.TOP | Gravity.START);
        textEdit.setText(initialText);
        LinearLayout.LayoutParams teLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        teLp.topMargin = UiHelper.dp(this, 6);
        textEdit.setLayoutParams(teLp);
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
                        clearAllLockedRots();
                        rotateChip.setText("\u21BB " + rotLabels[optRotation]);
                        rebuildPreviewAsync();
                    }
                });
        rotateChip.setTextSize(12);
        rotateChip.setMinHeight(UiHelper.dp(this, 34));
        rotateChip.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                UiHelper.dp(this, 10), UiHelper.dp(this, 4));

        resetCropChip = UiHelper.chipButton(this, "\u21BA " + getString(R.string.btn_reset_crop),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int slot = effectiveScopeSlot();
                        itemCustomCrops.remove(cropKey(slot, previewLabelIndex));
                        scopeCustomCrop[slot] = null;
                        clearActiveLockedRot(slot, previewLabelIndex);
                        updateResetCropChipVisibility();
                        rebuildPreviewAsync();
                    }
                });
        resetCropChip.setTextSize(12);
        resetCropChip.setMinHeight(UiHelper.dp(this, 34));
        resetCropChip.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                UiHelper.dp(this, 10), UiHelper.dp(this, 4));
        resetCropChip.setVisibility(View.GONE);

        LinearLayout prevActions = new LinearLayout(this);
        prevActions.setOrientation(LinearLayout.HORIZONTAL);
        prevActions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rcLp.rightMargin = UiHelper.dp(this, 6);
        prevActions.addView(resetCropChip, rcLp);
        prevActions.addView(rotateChip);

        TextView prevTitle = UiHelper.sectionTitle(this, getString(R.string.preview_section));
        prevTitle.setPadding(0, 0, 0, 0);
        LinearLayout prevHdr = UiHelper.headerWithAction(this, prevTitle, prevActions);
        prevHdr.setPadding(0, 0, 0, UiHelper.dp(this, 6));
        prevCard.addView(prevHdr);

        scopeChipRow = new LinearLayout(this);
        scopeChipRow.setOrientation(LinearLayout.HORIZONTAL);
        scopeChipRow.setGravity(Gravity.CENTER_VERTICAL);
        scopeChipRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.bottomMargin = UiHelper.dp(this, 6);
        prevCard.addView(scopeChipRow, scLp);

        // Multi-item horizontal tabulation bar (◀ [✔ #1] [✔ #2] ... [All/None] ▶)
        itemTabBar = new LinearLayout(this);
        itemTabBar.setOrientation(LinearLayout.HORIZONTAL);
        itemTabBar.setGravity(Gravity.CENTER_VERTICAL);
        itemTabBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbLp.bottomMargin = UiHelper.dp(this, 6);

        TextView prevTabBtn = UiHelper.chipButton(this, "\u25C2", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (lastTotalItems > 1) {
                    previewLabelIndex = (previewLabelIndex - 1 + lastTotalItems) % lastTotalItems;
                    rebuildPreviewAsync();
                }
            }
        });
        prevTabBtn.setTextSize(13);
        prevTabBtn.setMinWidth(UiHelper.dp(this, 36));
        prevTabBtn.setMinHeight(UiHelper.dp(this, 34));
        prevTabBtn.setPadding(UiHelper.dp(this, 8), UiHelper.dp(this, 4),
                UiHelper.dp(this, 8), UiHelper.dp(this, 4));
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navLp.rightMargin = UiHelper.dp(this, 4);
        itemTabBar.addView(prevTabBtn, navLp);

        itemTabScroll = new HorizontalScrollView(this);
        itemTabScroll.setHorizontalScrollBarEnabled(false);
        itemTabStrip = new LinearLayout(this);
        itemTabStrip.setOrientation(LinearLayout.HORIZONTAL);
        itemTabStrip.setGravity(Gravity.CENTER_VERTICAL);
        itemTabScroll.addView(itemTabStrip);
        itemTabBar.addView(itemTabScroll, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        itemAllNoneChip = UiHelper.chipButton(this, getString(R.string.chip_select_none),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (lastTotalItems <= 1) return;
                        boolean anyChecked = countCheckedItems(lastTotalItems) > 0;
                        uncheckedItems.clear();
                        if (anyChecked) {
                            for (int i = 0; i < lastTotalItems; i++) uncheckedItems.add(i);
                        }
                        refreshItemTabBar(lastTotalItems, previewLabelIndex);
                        previewView.setItemCheckState(true, !uncheckedItems.contains(previewLabelIndex),
                                getString(R.string.badge_skipped));
                        refreshPrintButtonLabel();
                    }
                });
        itemAllNoneChip.setTextSize(11);
        itemAllNoneChip.setMinHeight(UiHelper.dp(this, 34));
        itemAllNoneChip.setPadding(UiHelper.dp(this, 8), UiHelper.dp(this, 4),
                UiHelper.dp(this, 8), UiHelper.dp(this, 4));
        LinearLayout.LayoutParams anLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        anLp.leftMargin = UiHelper.dp(this, 4);
        anLp.rightMargin = UiHelper.dp(this, 4);
        itemTabBar.addView(itemAllNoneChip, anLp);

        TextView nextTabBtn = UiHelper.chipButton(this, "\u25B8", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (lastTotalItems > 1) {
                    previewLabelIndex = (previewLabelIndex + 1) % lastTotalItems;
                    rebuildPreviewAsync();
                }
            }
        });
        nextTabBtn.setTextSize(13);
        nextTabBtn.setMinWidth(UiHelper.dp(this, 36));
        nextTabBtn.setMinHeight(UiHelper.dp(this, 34));
        nextTabBtn.setPadding(UiHelper.dp(this, 8), UiHelper.dp(this, 4),
                UiHelper.dp(this, 8), UiHelper.dp(this, 4));
        itemTabBar.addView(nextTabBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        prevCard.addView(itemTabBar, tbLp);

        previewView = new LabelPreviewView(this);
        previewView.setOnCropChangeListener(new LabelPreviewView.OnCropChangeListener() {
            @Override
            public void onCropChanged(float[] newNormCrop) {
                if (newNormCrop == null || newNormCrop.length < 4) return;
                int slot = effectiveScopeSlot();
                float[] copy = new float[]{
                        newNormCrop[0], newNormCrop[1], newNormCrop[2], newNormCrop[3]
                };
                if (lastTotalItems > 1) {
                    itemCustomCrops.put(cropKey(slot, previewLabelIndex), copy);
                } else {
                    scopeCustomCrop[slot] = copy;
                }
                lockActiveRotIfUnset(slot, previewLabelIndex, lastPreviewRotDeg);
                updateResetCropChipVisibility();
                rebuildPreviewAsync();
            }
        });
        previewView.setOnItemCheckToggleListener(new LabelPreviewView.OnItemCheckToggleListener() {
            @Override
            public void onItemCheckToggled(boolean checked) {
                if (checked) uncheckedItems.remove(previewLabelIndex);
                else uncheckedItems.add(previewLabelIndex);
                refreshItemTabBar(lastTotalItems, previewLabelIndex);
                refreshPrintButtonLabel();
            }
        });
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

        // 5. Below-the-Fold Per-Job Options Card (flat, sorted top-to-bottom — no nested Advanced dropdown)
        LinearLayout optCard = compactCard();

        // Everyday per-job controls first: Label fit (die-cut), Cutter, Graphics
        fitBox = new LinearLayout(this);
        fitBox.setOrientation(LinearLayout.VERTICAL);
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
                    updateGammaVisibility();
                    rebuildPreviewAsync();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        // Lower section: Detection, Darkness & Photo tuning overrides
        optCard.addView(UiHelper.divider(this));

        if (inputMode != MODE_TEXT) {
            scopeSpinBox = new LinearLayout(this);
            scopeSpinBox.setOrientation(LinearLayout.VERTICAL);
            scopeSpinRef = UiHelper.addLabeledSpinner(this, scopeSpinBox,
                    getString(R.string.lbl_print_scope),
                    getResources().getStringArray(R.array.print_scope_modes), optPrintScope);
            scopeSpinRef.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                    if (suppressScopeSpinCallback) return;
                    if (optPrintScope != pos) {
                        userPickedScope = true;
                        optPrintScope = pos;
                        previewLabelIndex = 0;
                        if (!userChangedHalftone && PrinterStore.readDefaultHalftoneMode(prefs) == BrotherRaster.HALFTONE_AUTO) {
                            setHalftoneProgrammatic(autoDetectedHalftone);
                        }
                        refreshScopeChipHighlights();
                        rebuildPreviewAsync();
                    }
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            optCard.addView(scopeSpinBox);

            optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_crop),
                    getString(R.string.sw_auto_crop_sub), optAutoCrop,
                    new CompoundButton.OnCheckedChangeListener() {
                        @Override
                        public void onCheckedChanged(CompoundButton b, boolean checked) {
                            optAutoCrop = checked;
                            previewLabelIndex = 0;
                            rebuildPreviewAsync();
                        }
                    }));

            optCard.addView(UiHelper.switchRow(this, getString(R.string.sw_split_multi),
                    getString(R.string.sw_split_multi_sub), optSplitMulti,
                    new CompoundButton.OnCheckedChangeListener() {
                        @Override
                        public void onCheckedChanged(CompoundButton b, boolean checked) {
                            optSplitMulti = checked;
                            previewLabelIndex = 0;
                            rebuildPreviewAsync();
                        }
                    }));

            Spinner cropSpin = UiHelper.addLabeledSpinner(this, optCard,
                    getString(R.string.lbl_crop_mode),
                    getResources().getStringArray(R.array.crop_modes), optCropMode);
            cropSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                    if (optCropMode != pos) {
                        optCropMode = pos;
                        rebuildPreviewAsync();
                    }
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
        }

        optCard.addView(UiHelper.sliderRow(this, getString(R.string.lbl_darkness_short),
                10, 95, optThresholdPct,
                new UiHelper.SliderFormatter() {
                    @Override
                    public String format(int value) {
                        return value + "%";
                    }
                },
                new UiHelper.OnSliderChangeListener() {
                    @Override
                    public void onChanged(int value, boolean fromUser, boolean isFinal) {
                        if (!fromUser) return;
                        optThresholdPct = value;
                        scheduleSliderPreview(isFinal);
                    }
                }, null, null));

        gammaBox = new LinearLayout(this);
        gammaBox.setOrientation(LinearLayout.VERTICAL);
        gammaBox.addView(UiHelper.sliderRow(this, getString(R.string.lbl_photo_gamma_short),
                55, 260, optGammaX100,
                new UiHelper.SliderFormatter() {
                    @Override
                    public String format(int value) {
                        return String.format(Locale.US, "%.2f", value / 100.0);
                    }
                },
                new UiHelper.OnSliderChangeListener() {
                    @Override
                    public void onChanged(int value, boolean fromUser, boolean isFinal) {
                        if (!fromUser) return;
                        optGammaX100 = value;
                        scheduleSliderPreview(isFinal);
                    }
                }, null, null));
        optCard.addView(gammaBox);
        updateGammaVisibility();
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
        minusBtn.setContentDescription(getString(R.string.lbl_copies) + " \u2212");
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
        plusBtn.setContentDescription(getString(R.string.lbl_copies) + " +");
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
        slp.setMargins(sm, UiHelper.dp(this, 8), sm, sm);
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

    private final Runnable debouncedSliderPreview = new Runnable() {
        @Override
        public void run() {
            if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                rebuildPreviewAsync();
            }
        }
    };

    private void scheduleSliderPreview(boolean isFinal) {
        uiHandler.removeCallbacks(debouncedSliderPreview);
        if (isFinal) {
            rebuildPreviewAsync();
        } else {
            uiHandler.postDelayed(debouncedSliderPreview, 65L);
        }
    }

    private void updateFitVisibility() {
        if (fitBox != null) {
            boolean fixed = selectedPrinter != null && selectedPrinter.effectiveIsDieCut();
            fitBox.setVisibility(fixed ? View.VISIBLE : View.GONE);
        }
    }

    private void updateGammaVisibility() {
        if (gammaBox != null) {
            gammaBox.setVisibility(optHalftone == BrotherRaster.HALFTONE_SHARP ? View.GONE : View.VISIBLE);
        }
    }

    private void updatePrinterStatusUi() {
        if (mediaBadge == null) return;
        PrinterStore.PrinterEntry cur = selectedPrinter;
        if (cur == null) {
            UiHelper.applyLedStyle(this, mediaBadge, getString(R.string.pill_scanning),
                    BrotherRaster.LED_BLUE, BrotherRaster.BLINK_SLOW);
            if (printerIssueBanner != null) printerIssueBanner.setVisibility(View.GONE);
            return;
        }
        BrotherRaster.IssueInfo issue = cur.classifyIssue();
        UiHelper.applyStatusPill(this, mediaBadge, issue, cur.effectiveMediaSummary(this));
        if (printerIssueBanner != null) {
            if (issue.isErrorOrWarning()) {
                printerIssueBanner.setText(cur.effectiveMediaSummary(this) + " \u2022 "
                        + UiHelper.formatIssue(this, issue, true));
                printerIssueBanner.setBackgroundResource(
                        issue.ledColor == BrotherRaster.LED_RED
                                ? R.drawable.bg_banner_err : R.drawable.bg_banner_warn);
                printerIssueBanner.setTextColor(UiHelper.color(this, UiHelper.ledFgColorRes(issue.ledColor)));
                printerIssueBanner.setVisibility(View.VISIBLE);
            } else {
                printerIssueBanner.setVisibility(View.GONE);
            }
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

    private void setPrintButtonEnabled(boolean enabled) {
        if (printBtn == null) return;
        printBtn.setEnabled(enabled);
        printBtn.setTextColor(UiHelper.color(this,
                enabled ? R.color.accent_text : R.color.text_secondary));
        printBtn.setAlpha(enabled ? 1.0f : 0.72f);
    }

    private BrotherRaster.TargetGeometry resolveEntryGeometry(PrinterStore.PrinterEntry entry) {
        String model = entry != null ? entry.model : "QL-1110NWB";
        boolean dieCut = entry != null && entry.effectiveIsDieCut();
        int rollMm = entry != null ? entry.effectiveRollMm() : 62;
        BrotherRaster.DieCutSpec spec = dieCut
                ? BrotherRaster.lookupDieCut(entry.effectiveDieCutId()) : null;
        return BrotherRaster.resolveGeometry(model, dieCut, spec, rollMm);
    }

    private boolean isGeometrySmall(BrotherRaster.TargetGeometry geom) {
        if (geom == null) return false;
        int effTargetRows = optTargetRows > 0
                ? optTargetRows : QlPrintService.milsToDots(QlPrintService.mmToMils(100));
        int areaRows = geom.dieCut ? geom.fixedRows : effTargetRows;
        return BrotherRaster.isSmallPrintMedium(geom.printablePx, areaRows, geom.dieCut, optAutoLength);
    }

    private boolean isCurrentMediumSmall() {
        return isGeometrySmall(resolveEntryGeometry(selectedPrinter));
    }

    private int resolveRecommendedScope(Rasterizer.ScopeInspection info) {
        if (info == null) return BrotherRaster.SCOPE_FULL_PAGE;
        BrotherRaster.TargetGeometry geom = resolveEntryGeometry(selectedPrinter);
        if (geom == null) return info.recommendedScope;
        int effTargetRows = optTargetRows > 0
                ? optTargetRows : QlPrintService.milsToDots(QlPrintService.mmToMils(100));
        int areaRows = geom.dieCut ? geom.fixedRows : effTargetRows;
        return info.recommendedScopeForMedia(geom.printablePx, areaRows, geom.dieCut, optAutoLength);
    }

    private void syncScopeSpinnerProgrammatic(int scopeVal) {
        if (scopeSpinRef != null && scopeSpinRef.getSelectedItemPosition() != scopeVal) {
            suppressScopeSpinCallback = true;
            scopeSpinRef.setSelection(scopeVal);
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    suppressScopeSpinCallback = false;
                }
            });
        }
    }

    private void applySmartScopeForCurrentMedia() {
        if (inputMode == MODE_TEXT || lastScopeInfo == null) return;
        if (autoScopeEnabled && !userPickedScope) {
            optPrintScope = resolveRecommendedScope(lastScopeInfo);
            syncScopeSpinnerProgrammatic(optPrintScope);
        }
        populateScopeChips(lastScopeInfo);
    }

    private final Runnable deferredMediaScopeUpdate = new Runnable() {
        @Override
        public void run() {
            if (!UiHelper.isActivityAlive(SharePrintActivity.this) || printJobInFlight) return;
            applySmartScopeForCurrentMedia();
            previewLabelIndex = 0;
            if (inputMode == MODE_TEXT) renderTextAndPreview();
            else rebuildPreviewAsync();
        }
    };

    private final Runnable releaseMediaHoldRunnable = new Runnable() {
        @Override
        public void run() {
            if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
            long now = SystemClock.uptimeMillis();
            if (now < mediaHoldReleaseAtMs) {
                uiHandler.postDelayed(this, mediaHoldReleaseAtMs - now);
                return;
            }
            mediaTransitionHold = false;
            if (!printJobInFlight) {
                setPrintButtonEnabled(true);
            }
        }
    };

    private void triggerAutoDetectMediaTransition(boolean smallClassChanged) {
        if (printJobInFlight) return;
        mediaTransitionHold = true;
        mediaHoldReleaseAtMs = SystemClock.uptimeMillis() + 1800L;
        setPrintButtonEnabled(false);
        if (smallClassChanged && autoScopeEnabled) {
            userPickedScope = false;
        }
        uiHandler.removeCallbacks(deferredMediaScopeUpdate);
        uiHandler.removeCallbacks(releaseMediaHoldRunnable);
        uiHandler.postDelayed(deferredMediaScopeUpdate, 550L);
        uiHandler.postDelayed(releaseMediaHoldRunnable, 1800L);
    }

    private void populatePrinterSpinner() {
        if (printers.isEmpty()) {
            UiHelper.styleSpinner(this, printerSpin,
                    new String[]{getString(R.string.searching_wifi_placeholder)}, 0);
            return;
        }
        String[] names = new String[printers.size()];
        int sel = 0;
        for (int i = 0; i < printers.size(); i++) {
            names[i] = printers.get(i).displayTitle() + " (" + printers.get(i).endpointSummary() + ")";
            if (selectedPrinter != null && printers.get(i).id.equals(selectedPrinter.id)) sel = i;
        }
        UiHelper.styleSpinner(this, printerSpin, names, sel);
        printerSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos >= 0 && pos < printers.size()) {
                    PrinterStore.PrinterEntry picked = printers.get(pos);
                    if (selectedPrinter != null && picked.id.equals(selectedPrinter.id)) return;
                    resetBufferedJobWatch();
                    selectedPrinter = picked;
                    updateFitVisibility();
                    updatePrinterStatusUi();
                    applySmartScopeForCurrentMedia();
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
        final BrotherRaster.TargetGeometry prevGeom =
                selectedPrinter != null ? resolveEntryGeometry(selectedPrinter) : null;
        UiHelper.applyLedStyle(this, mediaBadge, getString(R.string.pill_scanning),
                BrotherRaster.LED_BLUE, BrotherRaster.BLINK_SLOW);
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
                            updatePrinterStatusUi();
                            BrotherRaster.TargetGeometry nowGeom = resolveEntryGeometry(selectedPrinter);
                            boolean geometryChanged = prevGeom != null
                                    && (prevGeom.dieCut != nowGeom.dieCut
                                    || prevGeom.printablePx != nowGeom.printablePx
                                    || prevGeom.fixedRows != nowGeom.fixedRows);
                            if (geometryChanged) {
                                triggerAutoDetectMediaTransition(
                                        isGeometrySmall(prevGeom) != isGeometrySmall(nowGeom));
                            } else {
                                applySmartScopeForCurrentMedia();
                                if (inputMode == MODE_TEXT) renderTextAndPreview();
                                else rebuildPreviewAsync();
                            }
                        } else {
                            UiHelper.applyLedStyle(SharePrintActivity.this, mediaBadge,
                                    getString(R.string.pill_not_found),
                                    BrotherRaster.LED_ORANGE, BrotherRaster.BLINK_STEADY);
                            if (printerIssueBanner != null) printerIssueBanner.setVisibility(View.GONE);
                        }
                    }
                });
            }
        }).start();
    }

    private void refreshSensorAsync() {
        final PrinterStore.PrinterEntry cur = selectedPrinter;
        if (cur == null || sensorPollInFlight) return;
        sensorPollInFlight = true;
        final BrotherRaster.TargetGeometry prevGeom = resolveEntryGeometry(cur);
        final boolean prevTwoColor = cur.effectiveTwoColor();
        final String prevModel = cur.model;
        final int timeoutMs = Math.min(1200, PrinterStore.readNetTimeoutMs(prefs));
        final boolean passiveOnly = bufferedJobAwaitingStart;

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final QlTransport.ProbeResult pr = passiveOnly
                            ? QlTransport.probePassiveLive(
                                    SharePrintActivity.this, cur, Math.min(800, timeoutMs))
                            : QlTransport.probeBestLive(
                                    SharePrintActivity.this, cur, timeoutMs);
                    final boolean reachable = pr.reachable;
                    PrinterStore.PrinterEntry updated = PrinterStore.updateSensor(
                            SharePrintActivity.this, cur.id, pr.media, pr.reachable, pr.verifiedTransport);
                    if (updated != null) selectedPrinter = updated;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!UiHelper.isActivityAlive(SharePrintActivity.this) || printJobInFlight) return;
                            if (!reachable && cur.lastSeenMs == 0L) {
                                // IP may have changed via DHCP; self-heal seamlessly in background
                                autoDiscoverPrintersAsync();
                                return;
                            }
                            updatePrinterStatusUi();
                            updateFitVisibility();
                            PrinterStore.PrinterEntry now = selectedPrinter;
                            if (bufferedJobAwaitingStart && now != null && now.id.equals(bufferedJobPrinterId)) {
                                if (!reachable) bufferedOfflinePolls++;
                                else bufferedOfflinePolls = 0;
                                boolean effReachable = reachable || bufferedOfflinePolls < 3;
                                BrotherRaster.DetectedMedia det = pr.media;
                                boolean hasFault = reachable && (QlTransport.hasDetectedFault(det)
                                        || now.classifyIssue().isErrorOrWarning());
                                boolean isPrinting = reachable && !hasFault
                                        && (now.lastIssueCode == BrotherRaster.ISSUE_PRINTING
                                        || now.printerState == 4
                                        || (det != null && (det.issueCode == BrotherRaster.ISSUE_PRINTING
                                        || det.printerState == 4 || det.queuedJobs > 0)));
                                if (reachable && !hasFault && !isPrinting && bufferedPrintingStartedAtMs < 0L) {
                                    bufferedIdleClearPolls++;
                                } else if (hasFault || isPrinting) {
                                    bufferedIdleClearPolls = 0;
                                }
                                long elapsedPrintingMs = (bufferedPrintingStartedAtMs >= 0L)
                                        ? (SystemClock.uptimeMillis() - bufferedPrintingStartedAtMs) : -1L;
                                int action = BrotherRaster.evaluateBufferedPrintRecovery(
                                        effReachable, hasFault, isPrinting,
                                        elapsedPrintingMs, bufferedIdleClearPolls);
                                if (action == BrotherRaster.RECOVERY_PRINT_COMMENCED) {
                                    if (bufferedPrintingStartedAtMs < 0L) {
                                        bufferedPrintingStartedAtMs = SystemClock.uptimeMillis();
                                    }
                                    setPrintButtonEnabled(false);
                                    printBtn.setText(getString(R.string.btn_printing));
                                    if (printerIssueBanner != null) {
                                        printerIssueBanner.setVisibility(View.GONE);
                                    }
                                    scheduleNextSensorPoll();
                                    return;
                                } else if (action == BrotherRaster.RECOVERY_PRINT_COMPLETED_OK) {
                                    finishPrintSuccess(now.displayTitle());
                                    return;
                                } else if (action == BrotherRaster.RECOVERY_CANCELLED_OR_LOST) {
                                    resetBufferedJobWatch();
                                    setPrintButtonEnabled(!mediaTransitionHold);
                                    printBtn.setText(getString(R.string.btn_print_label));
                                } else if (hasFault && bufferedPrintingStartedAtMs >= 0L) {
                                    bufferedPrintingStartedAtMs = -1L;
                                    setPrintButtonEnabled(!mediaTransitionHold);
                                    printBtn.setText(getString(R.string.btn_print_label));
                                }
                            }
                            BrotherRaster.TargetGeometry nowGeom =
                                    now != null ? resolveEntryGeometry(now) : null;
                            boolean geometryChanged = nowGeom != null
                                    && (prevGeom.dieCut != nowGeom.dieCut
                                    || prevGeom.printablePx != nowGeom.printablePx
                                    || prevGeom.fixedRows != nowGeom.fixedRows);
                            boolean otherChanged = now != null && !geometryChanged
                                    && (now.effectiveTwoColor() != prevTwoColor
                                    || (now.model != null && !now.model.equals(prevModel)));
                            if (geometryChanged) {
                                triggerAutoDetectMediaTransition(
                                        isGeometrySmall(prevGeom) != isGeometrySmall(nowGeom));
                            } else if (otherChanged) {
                                if (inputMode == MODE_TEXT) renderTextAndPreview();
                                else rebuildPreviewAsync();
                            }
                        }
                    });
                } finally {
                    sensorPollInFlight = false;
                }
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
                previewMeta.setText(getString(R.string.nothing_to_print));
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
                        long stamp = System.currentTimeMillis();
                        for (int idx = 0; idx < pendingUris.size(); idx++) {
                            Uri u = pendingUris.get(idx);
                            File copy = copyUriToCache(u,
                                    "share_img_" + stamp + "_" + idx + ".img");
                            if (copy != null) {
                                BrotherRaster.SourceHints imgHints = buildImageSourceHints(u, copy);
                                synchronized (cachedImages) {
                                    cachedImages.add(copy);
                                    cachedImageHints.add(imgHints);
                                }
                                if (firstBmp == null) {
                                    sourceHints = imgHints;
                                    firstBmp = decodeBitmapExifAware(copy.getAbsolutePath());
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
                                    previewMeta.setText(getString(R.string.preview_error, e.getMessage()));
                                }
                            }
                        });
                    }
                }
            }).start();
            return;
        }

        // MODE_PDF
        final File preSpooled = (tempPdf != null && tempPdf.exists()) ? tempPdf : null;
        Intent i = getIntent();
        final Uri uri = (preSpooled == null && i != null)
                ? (Intent.ACTION_SEND.equals(i.getAction())
                ? (Uri) i.getParcelableExtra(Intent.EXTRA_STREAM) : i.getData())
                : null;
        if (preSpooled == null && uri == null) {
            previewMeta.setText(getString(R.string.nothing_to_print));
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File f = (preSpooled != null) ? preSpooled
                            : copyUriToCache(uri, "share_" + System.currentTimeMillis() + ".pdf");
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
                                if (psJobToken == null) setIntent(new Intent());
                                rebuildPreviewAsync();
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

    private void loadWebpage() {
        if (sharedUrl == null) return;
        previewMeta.setText(getString(R.string.loading_webpage, sharedUrl));
        if (webView == null) {
            try {
                WebView.enableSlowWholeDocumentDraw();
            } catch (Throwable ignored) {
            }
            webView = new WebView(this);
            WebSettings ws = webView.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(true);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            webView.setBackgroundColor(Color.WHITE);
        }
        final int webW = 1080;
        webView.measure(
                View.MeasureSpec.makeMeasureSpec(webW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY));
        webView.layout(0, 0, webW, 1600);
        webView.setWebViewClient(new WebViewClient() {
            private boolean isAllowedWebUrl(Uri u) {
                if (u == null || u.getScheme() == null) return false;
                String s = u.getScheme().toLowerCase(Locale.US);
                return "https".equals(s) || "http".equals(s);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return request == null || !isAllowedWebUrl(request.getUrl());
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return url == null || !isAllowedWebUrl(Uri.parse(url));
            }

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

    private void refreshTextGenChips() {
        if (textGenChipRow == null) return;
        for (int i = 0; i < textGenChipRow.getChildCount(); i++) {
            View child = textGenChipRow.getChildAt(i);
            if (child instanceof TextView && child.getTag() instanceof Integer) {
                boolean active = ((Integer) child.getTag()).intValue() == textGenMode;
                TextView tv = (TextView) child;
                tv.setBackgroundResource(active ? R.drawable.bg_pill_ok : R.drawable.bg_chip);
                tv.setTextColor(UiHelper.color(this, active ? R.color.status_ok_fg : R.color.text_primary));
                tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            }
        }
    }

    private void renderTextAndPreview() {
        final PrinterStore.PrinterEntry cur = selectedPrinter;
        final String model = cur != null ? cur.model : "QL-1110NWB";
        final boolean dieCut = cur != null && cur.effectiveIsDieCut();
        final int rollMm = cur != null ? cur.effectiveRollMm() : 62;
        final BrotherRaster.DieCutSpec spec = dieCut ? BrotherRaster.lookupDieCut(cur.effectiveDieCutId()) : null;
        final String txt = textEdit != null ? textEdit.getText().toString() : initialText;
        final boolean bold = boldFirstLine;
        final int genMode = textGenMode;
        final int seq = textRenderSeq.incrementAndGet();

        new Thread(new Runnable() {
            @Override
            public void run() {
                BrotherRaster.TargetGeometry geom = BrotherRaster.resolveGeometry(model, dieCut, spec, rollMm);
                Bitmap bmp = Rasterizer.renderGeneratedLabelBitmap(
                        txt, genMode, geom.printablePx, geom.fixedRows, bold);
                if (seq != textRenderSeq.get() || !UiHelper.isActivityAlive(SharePrintActivity.this)) {
                    bmp.recycle();
                    return;
                }
                setSourceBitmap(bmp);
                pageCount = 1;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (UiHelper.isActivityAlive(SharePrintActivity.this) && seq == textRenderSeq.get()) {
                            rebuildPreviewAsync();
                        }
                    }
                });
            }
        }).start();
    }

    private void setHalftoneProgrammatic(final int mode) {
        optHalftone = mode;
        updateGammaVisibility();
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

    private static Bitmap decodeBitmapExifAware(String path) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
        int sample = 1;
        while (maxDim / sample > 3600) {
            sample <<= 1;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bmp = BitmapFactory.decodeFile(path, opts);
        if (bmp == null) return null;
        try {
            ExifInterface exif = new ExifInterface(path);
            int ori = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            Matrix m = new Matrix();
            if (ori == ExifInterface.ORIENTATION_ROTATE_90) {
                m.postRotate(90f);
            } else if (ori == ExifInterface.ORIENTATION_ROTATE_180) {
                m.postRotate(180f);
            } else if (ori == ExifInterface.ORIENTATION_ROTATE_270) {
                m.postRotate(270f);
            } else if (ori == ExifInterface.ORIENTATION_FLIP_HORIZONTAL) {
                m.postScale(-1f, 1f);
            } else if (ori == ExifInterface.ORIENTATION_FLIP_VERTICAL) {
                m.postScale(1f, -1f);
            } else if (ori == ExifInterface.ORIENTATION_TRANSPOSE) {
                m.postRotate(90f);
                m.postScale(-1f, 1f);
            } else if (ori == ExifInterface.ORIENTATION_TRANSVERSE) {
                m.postRotate(270f);
                m.postScale(-1f, 1f);
            } else {
                return bmp;
            }
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) bmp.recycle();
            return rotated;
        } catch (Throwable ignored) {
            return bmp;
        }
    }

    private void autoDetectDitherFor(final Bitmap bmp) {
        if (bmp == null) return;
        int cropMarginPx = Rasterizer.cropMarginMmToPx(PrinterStore.readCropMarginMm(prefs));
        final Rasterizer.ScopeInspection scopeInfo = Rasterizer.inspectScopes(
                bmp, cropMarginPx, optCropMode, sourceHints);
        lastScopeInfo = scopeInfo;
        final int recScope = resolveRecommendedScope(scopeInfo);
        if (autoScopeEnabled && !userPickedScope) {
            optPrintScope = recScope;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (UiHelper.isActivityAlive(SharePrintActivity.this)) {
                    if (autoScopeEnabled && !userPickedScope) {
                        optPrintScope = resolveRecommendedScope(scopeInfo);
                        syncScopeSpinnerProgrammatic(optPrintScope);
                    }
                    populateScopeChips(scopeInfo);
                }
            }
        });
        if (userChangedHalftone) return;
        if (PrinterStore.readDefaultHalftoneMode(prefs) != BrotherRaster.HALFTONE_AUTO) return;
        final int detected = ((recScope == BrotherRaster.SCOPE_LABELS_ONLY
                || recScope == BrotherRaster.SCOPE_BARCODE_QR_ONLY)
                && scopeInfo.isPhoto && !scopeInfo.keepPhoto)
                ? BrotherRaster.HALFTONE_SHARP
                : Rasterizer.detectOptimalHalftone(bmp);
        autoDetectedHalftone = BrotherRaster.HALFTONE_AUTO;
        optHalftone = BrotherRaster.HALFTONE_AUTO;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
                if (!userChangedHalftone) {
                    setHalftoneProgrammatic(autoDetectedHalftone);
                }
                smartHint.setText(getString(R.string.smart_region_fmt,
                        UiHelper.localizeHalftoneMode(SharePrintActivity.this, detected)));
                smartHint.setVisibility(View.VISIBLE);
            }
        });
    }

    private void populateScopeChips(final Rasterizer.ScopeInspection info) {
        if (scopeChipRow == null) return;
        scopeChipRow.removeAllViews();
        if (inputMode == MODE_TEXT || info == null
                || (!info.hasLabel && !info.hasQr && !info.hasBarcode)) {
            scopeChipRow.setVisibility(View.GONE);
            return;
        }
        int fullLabelRes = info.isPhoto ? R.string.chip_scope_photo : R.string.chip_scope_full_page;
        boolean preferQrFirst = !info.keepPhoto && info.hasQr
                && resolveRecommendedScope(info) == BrotherRaster.SCOPE_BARCODE_QR_ONLY;
        if (preferQrFirst) {
            addScopeChip(getString(R.string.chip_scope_qr), BrotherRaster.SCOPE_BARCODE_QR_ONLY, info);
            if (info.hasLabel) addScopeChip(getString(R.string.chip_scope_label), BrotherRaster.SCOPE_LABELS_ONLY, info);
            addScopeChip(getString(fullLabelRes), BrotherRaster.SCOPE_FULL_PAGE, info);
        } else if (info.isPhoto) {
            addScopeChip(getString(fullLabelRes), BrotherRaster.SCOPE_FULL_PAGE, info);
            if (info.hasLabel) addScopeChip(getString(R.string.chip_scope_label), BrotherRaster.SCOPE_LABELS_ONLY, info);
            if (info.hasQr) addScopeChip(getString(R.string.chip_scope_qr), BrotherRaster.SCOPE_BARCODE_QR_ONLY, info);
            else if (info.hasBarcode) addScopeChip(getString(R.string.chip_scope_barcode), BrotherRaster.SCOPE_BARCODE_QR_ONLY, info);
        } else {
            if (info.hasLabel) addScopeChip(getString(R.string.chip_scope_label), BrotherRaster.SCOPE_LABELS_ONLY, info);
            if (info.hasQr) addScopeChip(getString(R.string.chip_scope_qr), BrotherRaster.SCOPE_BARCODE_QR_ONLY, info);
            else if (info.hasBarcode) addScopeChip(getString(R.string.chip_scope_barcode), BrotherRaster.SCOPE_BARCODE_QR_ONLY, info);
            addScopeChip(getString(fullLabelRes), BrotherRaster.SCOPE_FULL_PAGE, info);
        }
        boolean showChips = scopeChipRow.getChildCount() >= 2;
        scopeChipRow.setVisibility(showChips ? View.VISIBLE : View.GONE);
        if (scopeSpinBox != null) {
            scopeSpinBox.setVisibility(showChips ? View.GONE : View.VISIBLE);
        }
        refreshScopeChipHighlights();
    }

    private void addScopeChip(String text, final int scopeVal, final Rasterizer.ScopeInspection info) {
        TextView chip = UiHelper.chipButton(this, text, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                userPickedScope = true;
                optPrintScope = scopeVal;
                previewLabelIndex = 0;
                syncScopeSpinnerProgrammatic(scopeVal);
                if (!userChangedHalftone && PrinterStore.readDefaultHalftoneMode(prefs) == BrotherRaster.HALFTONE_AUTO) {
                    setHalftoneProgrammatic(autoDetectedHalftone);
                }
                refreshScopeChipHighlights();
                rebuildPreviewAsync();
            }
        });
        chip.setTag(scopeVal);
        chip.setTextSize(12);
        chip.setMinHeight(UiHelper.dp(this, 34));
        chip.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                UiHelper.dp(this, 10), UiHelper.dp(this, 4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (scopeChipRow.getChildCount() > 0) lp.leftMargin = UiHelper.dp(this, 6);
        scopeChipRow.addView(chip, lp);
    }

    private int effectiveScopeSlot() {
        int s = optPrintScope;
        if (s == BrotherRaster.SCOPE_SMART_AUTO && lastScopeInfo != null) {
            s = resolveRecommendedScope(lastScopeInfo);
        }
        if (s < BrotherRaster.SCOPE_LABELS_ONLY || s > BrotherRaster.SCOPE_FULL_PAGE) {
            s = BrotherRaster.SCOPE_FULL_PAGE;
        }
        return s;
    }

    private static String cropKey(int scopeSlot, int itemIdx) {
        return scopeSlot + ":" + itemIdx;
    }

    private void lockActiveRotIfUnset(int scopeSlot, int itemIdx, int currentRotDeg) {
        if (currentRotDeg != 0 && currentRotDeg != 90
                && currentRotDeg != 180 && currentRotDeg != 270) return;
        if (lastTotalItems > 1) {
            String k = cropKey(scopeSlot, itemIdx);
            if (!itemLockedRot.containsKey(k)) {
                itemLockedRot.put(k, currentRotDeg);
            }
        } else if (scopeSlot >= 0 && scopeSlot < scopeLockedRot.length && scopeLockedRot[scopeSlot] < 0) {
            scopeLockedRot[scopeSlot] = currentRotDeg;
        }
    }

    private void clearActiveLockedRot(int scopeSlot, int itemIdx) {
        itemLockedRot.remove(cropKey(scopeSlot, itemIdx));
        if (scopeSlot >= 0 && scopeSlot < scopeLockedRot.length) {
            scopeLockedRot[scopeSlot] = -1;
        }
    }

    private void clearAllLockedRots() {
        itemLockedRot.clear();
        for (int i = 0; i < scopeLockedRot.length; i++) scopeLockedRot[i] = -1;
    }

    private static int resolveLockedRot(HashMap<String, Integer> itemRots,
                                        int singleLockedRot, int scopeSlot, int itemIdx,
                                        boolean allowSingleFallback) {
        Integer v = itemRots.get(cropKey(scopeSlot, itemIdx));
        if (v != null) return v.intValue();
        return allowSingleFallback ? singleLockedRot : -1;
    }

    private float[] getCustomCropFor(int scopeSlot, int itemIdx) {
        if (inputMode == MODE_TEXT) return null;
        float[] perItem = itemCustomCrops.get(cropKey(scopeSlot, itemIdx));
        if (perItem != null) return perItem.clone();
        return (lastTotalItems <= 1 && scopeCustomCrop[scopeSlot] != null)
                ? scopeCustomCrop[scopeSlot].clone() : null;
    }

    private int countCheckedItems(int total) {
        int c = 0;
        for (int i = 0; i < total; i++) {
            if (!uncheckedItems.contains(i)) c++;
        }
        return c;
    }

    private void refreshPrintButtonLabel() {
        if (printBtn == null || printJobInFlight) return;
        if (lastTotalItems > 1) {
            int sel = countCheckedItems(lastTotalItems);
            printBtn.setText(getString(R.string.btn_print_selected_fmt, sel, lastTotalItems));
            setPrintButtonEnabled(!mediaTransitionHold && sel > 0);
        } else {
            printBtn.setText(getString(R.string.btn_print_label));
            setPrintButtonEnabled(!mediaTransitionHold);
        }
    }

    private void refreshItemTabBar(final int total, final int activeIdx) {
        if (itemTabBar == null || itemTabStrip == null) return;
        if (total <= 1) {
            itemTabBar.setVisibility(View.GONE);
            return;
        }
        itemTabBar.setVisibility(View.VISIBLE);
        itemTabStrip.removeAllViews();
        int checkedCount = countCheckedItems(total);
        if (itemAllNoneChip != null) {
            itemAllNoneChip.setText(getString(checkedCount > 0
                    ? R.string.chip_select_none : R.string.chip_select_all));
        }
        for (int i = 0; i < total; i++) {
            final int idx = i;
            final boolean isChecked = !uncheckedItems.contains(idx);
            final boolean isActive = (idx == activeIdx);
            String label = (isChecked ? "\u2714 " : "\u2610 ") + "#" + (idx + 1);
            TextView tab = UiHelper.chipButton(this, label, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (previewLabelIndex == idx) {
                        if (uncheckedItems.contains(idx)) uncheckedItems.remove(idx);
                        else uncheckedItems.add(idx);
                        boolean nowChecked = !uncheckedItems.contains(idx);
                        previewView.setItemCheckState(true, nowChecked, getString(R.string.badge_skipped));
                        refreshItemTabBar(lastTotalItems, previewLabelIndex);
                        refreshPrintButtonLabel();
                    } else {
                        previewLabelIndex = idx;
                        rebuildPreviewAsync();
                    }
                }
            });
            tab.setTextSize(11.5f);
            tab.setMinHeight(UiHelper.dp(this, 34));
            tab.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                    UiHelper.dp(this, 10), UiHelper.dp(this, 4));
            if (isActive) {
                tab.setBackgroundResource(isChecked ? R.drawable.bg_pill_ok : R.drawable.bg_pill_warn);
                tab.setTextColor(UiHelper.color(this,
                        isChecked ? R.color.status_ok_fg : R.color.status_warn_fg));
                tab.setTypeface(null, Typeface.BOLD);
            } else {
                tab.setBackgroundResource(R.drawable.bg_chip);
                tab.setTextColor(UiHelper.color(this,
                        isChecked ? R.color.text_primary : R.color.text_secondary));
                tab.setAlpha(isChecked ? 1.0f : 0.65f);
            }
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) tlp.leftMargin = UiHelper.dp(this, 4);
            itemTabStrip.addView(tab, tlp);
        }
    }

    private void updateResetCropChipVisibility() {
        if (resetCropChip == null) return;
        int slot = effectiveScopeSlot();
        boolean hasCustom = inputMode != MODE_TEXT
                && (itemCustomCrops.containsKey(cropKey(slot, previewLabelIndex))
                || (lastTotalItems <= 1 && scopeCustomCrop[slot] != null));
        resetCropChip.setVisibility(hasCustom ? View.VISIBLE : View.GONE);
    }

    private void refreshScopeChipHighlights() {
        if (scopeChipRow == null) return;
        int effScope = effectiveScopeSlot();
        updateResetCropChipVisibility();
        for (int i = 0; i < scopeChipRow.getChildCount(); i++) {
            View child = scopeChipRow.getChildAt(i);
            if (child instanceof TextView && child.getTag() instanceof Integer) {
                boolean active = ((Integer) child.getTag()).intValue() == effScope;
                TextView tv = (TextView) child;
                tv.setBackgroundResource(active ? R.drawable.bg_pill_ok : R.drawable.bg_chip);
                tv.setTextColor(UiHelper.color(this, active ? R.color.status_ok_fg : R.color.text_primary));
                tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            }
        }
    }

    private synchronized void setSourceBitmap(Bitmap bmp) {
        sourceBitmap = bmp;
    }

    /** Hard cap for shared files copied into the cache (guards against runaway streams). */
    private static final long MAX_SHARED_FILE_BYTES = 256L * 1024 * 1024;

    private File copyUriToCache(Uri uri, String filename) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) return null;
        File f = new File(getCacheDir(), filename);
        boolean ok = false;
        try {
            FileOutputStream out = new FileOutputStream(f);
            try {
                byte[] buf = new byte[65536];
                long total = 0;
                int r;
                while ((r = in.read(buf)) != -1) {
                    total += r;
                    if (total > MAX_SHARED_FILE_BYTES) throw new IOException("File too large");
                    out.write(buf, 0, r);
                }
                ok = true;
            } finally {
                out.close();
            }
        } finally {
            in.close();
            if (!ok) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }
        return f;
    }

    private void rebuildPreviewAsync() {
        final Bitmap src = sourceBitmap;
        final PrinterStore.PrinterEntry cur = selectedPrinter;
        if (src == null || src.isRecycled()) return;
        final int seq = previewSeq.incrementAndGet();
        final String model = cur != null ? cur.model : "QL-1110NWB";
        final boolean dieCut = cur != null && cur.effectiveIsDieCut();
        final int rollMm = cur != null ? cur.effectiveRollMm() : 62;
        final boolean twoColor = cur != null && cur.effectiveTwoColor();
        final BrotherRaster.DieCutSpec spec = dieCut
                ? BrotherRaster.lookupDieCut(cur.effectiveDieCutId()) : null;
        final int th = Rasterizer.thresholdPercentToByte(optThresholdPct);
        final int cropMarginPx = Rasterizer.cropMarginMmToPx(PrinterStore.readCropMarginMm(prefs));
        final BrotherRaster.HalftoneTuning tuning = PrinterStore.readHalftoneTuning(prefs, optGammaX100);
        final boolean doCrop = (inputMode != MODE_TEXT) && optAutoCrop;
        final boolean doSplit = (inputMode != MODE_TEXT) && optSplitMulti;
        final int halftone = optHalftone;
        final int effScopeSlot = effectiveScopeSlot();
        final float[] singleCustomCrop = (inputMode != MODE_TEXT && scopeCustomCrop[effScopeSlot] != null)
                ? scopeCustomCrop[effScopeSlot].clone() : null;
        final int singleLockedRot = scopeLockedRot[effScopeSlot];
        final HashMap<String, float[]> itemCropsSnapshot = new HashMap<>(itemCustomCrops);
        final HashMap<String, Integer> itemRotsSnapshot = new HashMap<>(itemLockedRot);
        // UI-thread snapshot; these locals shadow the same-named fields so the worker
        // never reads mutable activity state.
        final int optTargetRows = this.optTargetRows;
        final boolean optAutoLength = this.optAutoLength;
        final int optRotation = this.optRotation;
        final int optFitMode = this.optFitMode;
        final int optCropMode = this.optCropMode;
        final int optPrintScope = this.optPrintScope;
        final int inputMode = this.inputMode;
        final File tempPdf = this.tempPdf;
        final int previewIdxSnapshot = previewLabelIndex;
        final List<File> cachedImages;
        final List<BrotherRaster.SourceHints> cachedImageHints;
        synchronized (this.cachedImages) {
            cachedImages = new ArrayList<>(this.cachedImages);
            cachedImageHints = new ArrayList<>(this.cachedImageHints);
        }
        final BrotherRaster.SourceHints sourceHints = this.sourceHints;

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BrotherRaster.TargetGeometry geom =
                            BrotherRaster.resolveGeometry(model, dieCut, spec, rollMm);
                    int effTargetRows = optTargetRows > 0
                            ? optTargetRows : QlPrintService.milsToDots(QlPrintService.mmToMils(100));

                    final List<Rasterizer.PageRaster> list;
                    Bitmap activeGuideSrc = src;
                    if (inputMode == MODE_PDF && tempPdf != null && tempPdf.exists()) {
                        list = new ArrayList<>();
                        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(
                                tempPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                        PdfRenderer renderer = null;
                        try {
                            renderer = new PdfRenderer(pfd);
                            int maxPrevPages = Math.min(renderer.getPageCount(), 24);
                            for (int pi = 0; pi < maxPrevPages; pi++) {
                                PdfRenderer.Page pg = renderer.openPage(pi);
                                try {
                                    float[] pCrop = itemCropsSnapshot.get(cropKey(effScopeSlot, list.size()));
                                    if (pCrop == null && maxPrevPages == 1) pCrop = singleCustomCrop;
                                    if (pCrop != null) {
                                        int lockedRot = resolveLockedRot(itemRotsSnapshot, singleLockedRot,
                                                effScopeSlot, list.size(), maxPrevPages == 1);
                                        list.add(Rasterizer.renderPageCustomCrop(
                                                pg, pCrop, geom.devicePx, geom.printablePx,
                                                geom.rightMargin, effTargetRows, geom.fixedRows, dieCut,
                                                th, optAutoLength, halftone, optRotation, rollMm, twoColor,
                                                dieCut ? optFitMode : BrotherRaster.FIT_BOTH,
                                                tuning, effScopeSlot, lockedRot, sourceHints));
                                    } else {
                                        list.addAll(Rasterizer.renderPageMulti(
                                                pg, geom.devicePx, geom.printablePx, geom.rightMargin,
                                                effTargetRows, geom.fixedRows, dieCut, th, optAutoLength,
                                                doCrop, doSplit, halftone, optRotation, rollMm, twoColor,
                                                dieCut ? optFitMode : BrotherRaster.FIT_BOTH,
                                                cropMarginPx, tuning, optCropMode, optPrintScope, sourceHints));
                                    }
                                } finally {
                                    pg.close();
                                }
                            }
                        } finally {
                            if (renderer != null) renderer.close();
                            else pfd.close();
                        }
                    } else if (inputMode == MODE_IMAGE && cachedImages.size() > 1) {
                        list = new ArrayList<>();
                        List<File> files = cachedImages;
                        int targetIdx = Math.max(0, previewIdxSnapshot);
                        for (int fi = 0; fi < files.size(); fi++) {
                            Bitmap ib = decodeBitmapExifAware(files.get(fi).getAbsolutePath());
                            if (ib == null) continue;
                            BrotherRaster.SourceHints fiHints = (fi < cachedImageHints.size())
                                    ? cachedImageHints.get(fi) : sourceHints;
                            boolean keepAsGuide = false;
                            try {
                                float[] iCrop = itemCropsSnapshot.get(cropKey(effScopeSlot, list.size()));
                                int beforeSz = list.size();
                                if (iCrop != null) {
                                    int lockedRot = resolveLockedRot(itemRotsSnapshot, singleLockedRot,
                                            effScopeSlot, list.size(), false);
                                    list.add(Rasterizer.renderBitmapCustomCrop(
                                            ib, iCrop, geom.devicePx, geom.printablePx, geom.rightMargin,
                                            effTargetRows, geom.fixedRows, dieCut, th, optAutoLength,
                                            halftone, optRotation, rollMm, twoColor,
                                            dieCut ? optFitMode : BrotherRaster.FIT_BOTH,
                                            tuning, effScopeSlot, lockedRot, fiHints));
                                } else {
                                    list.addAll(Rasterizer.renderBitmapMulti(
                                            ib, geom.devicePx, geom.printablePx, geom.rightMargin,
                                            effTargetRows, geom.fixedRows, dieCut, th, optAutoLength,
                                            doCrop, doSplit, halftone, optRotation, rollMm, twoColor,
                                            dieCut ? optFitMode : BrotherRaster.FIT_BOTH,
                                            cropMarginPx, tuning, optCropMode, optPrintScope, fiHints));
                                }
                                if (targetIdx >= beforeSz && targetIdx < list.size()) {
                                    activeGuideSrc = ib;
                                    keepAsGuide = true;
                                }
                            } finally {
                                if (!keepAsGuide) ib.recycle();
                            }
                        }
                    } else if (singleCustomCrop != null
                            || itemCropsSnapshot.containsKey(cropKey(effScopeSlot, previewIdxSnapshot))) {
                        float[] cCrop = itemCropsSnapshot.get(cropKey(effScopeSlot, previewIdxSnapshot));
                        if (cCrop == null) cCrop = singleCustomCrop;
                        int lockedRot = resolveLockedRot(itemRotsSnapshot, singleLockedRot,
                                effScopeSlot, previewIdxSnapshot, true);
                        list = new ArrayList<>(1);
                        list.add(Rasterizer.renderBitmapCustomCrop(
                                src, cCrop, geom.devicePx, geom.printablePx, geom.rightMargin,
                                effTargetRows, geom.fixedRows, dieCut, th, optAutoLength,
                                halftone, optRotation, rollMm, twoColor,
                                dieCut ? optFitMode : BrotherRaster.FIT_BOTH,
                                tuning, effScopeSlot, lockedRot, sourceHints));
                    } else {
                        list = Rasterizer.renderBitmapMulti(
                                src, geom.devicePx, geom.printablePx, geom.rightMargin,
                                effTargetRows, geom.fixedRows, dieCut, th, optAutoLength,
                                doCrop, doSplit, halftone, optRotation, rollMm, twoColor,
                                dieCut ? optFitMode : BrotherRaster.FIT_BOTH,
                                cropMarginPx, tuning, optCropMode, optPrintScope, sourceHints);
                    }
                    final Bitmap fGuideSrc = activeGuideSrc;
                    if (list.isEmpty() || seq != previewSeq.get()) return;
                    final int splitCount = list.size();
                    final int showIdx = ((previewIdxSnapshot % splitCount) + splitCount) % splitCount;
                    final Rasterizer.PageRaster pr = list.get(showIdx);
                    final Bitmap bmp = Rasterizer.previewBitmap(pr, geom.devicePx, geom.printablePx, geom.rightMargin);
                    if (seq != previewSeq.get()) {
                        bmp.recycle();
                        return;
                    }
                    final boolean imp = UiHelper.isImperial(SharePrintActivity.this);
                    final float paperWMm;
                    final float paperLMm;
                    final boolean roundDc;
                    if (dieCut) {
                        int[] dims = BrotherRaster.dieCutDimsMm(geom.spec);
                        paperWMm = dims[0];
                        paperLMm = dims[1];
                        roundDc = dims[0] == dims[1];
                    } else {
                        paperWMm = rollMm;
                        paperLMm = BrotherRaster.continuousPaperLengthMm(pr.rows);
                        roundDc = false;
                    }
                    final float printWMm = geom.printablePx * 25.4f / 300f;
                    final float printHMm = pr.rows * 25.4f / 300f;
                    final String hAxis = BrotherRaster.formatAxisLabel(paperWMm, imp, true);
                    final String vAxis = BrotherRaster.formatAxisLabel(paperLMm, imp, false);
                    final String sizeText = BrotherRaster.formatAreaMeasure(paperWMm, paperLMm, imp, true);

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!UiHelper.isActivityAlive(SharePrintActivity.this)
                                    || seq != previewSeq.get()) {
                                bmp.recycle();
                                return;
                            }
                            if (currentPreviewBmp != null && !currentPreviewBmp.isRecycled()) {
                                currentPreviewBmp.recycle();
                            }
                            currentPreviewBmp = bmp;
                            previewLabelIndex = showIdx;
                            lastTotalItems = splitCount;
                            lastPreviewRotDeg = pr.rotDeg;
                            previewView.setLabel(bmp, paperWMm, paperLMm, printWMm, printHMm,
                                    dieCut, roundDc, hAxis, vAxis);
                            boolean handlesOn = (inputMode != MODE_TEXT && fGuideSrc != null && !fGuideSrc.isRecycled());
                            previewView.setCropHandleState(handlesOn, handlesOn ? fGuideSrc : null,
                                    pr.normCrop, pr.rotDeg, pr.drawnFracW, pr.drawnFracH);
                            boolean showCheck = splitCount > 1;
                            previewView.setItemCheckState(showCheck, !uncheckedItems.contains(showIdx),
                                    getString(R.string.badge_skipped));
                            refreshItemTabBar(splitCount, showIdx);
                            refreshPrintButtonLabel();
                            updateResetCropChipVisibility();
                            if (mediaTransitionHold) {
                                mediaHoldReleaseAtMs = Math.max(mediaHoldReleaseAtMs,
                                        SystemClock.uptimeMillis() + 1100L);
                                uiHandler.removeCallbacks(releaseMediaHoldRunnable);
                                uiHandler.postDelayed(releaseMediaHoldRunnable,
                                        Math.max(50L, mediaHoldReleaseAtMs - SystemClock.uptimeMillis()));
                            }
                            String multi = "";
                            if (splitCount > 1) {
                                multi = String.format(Locale.US, "#%d/%d \u2022 ", showIdx + 1, splitCount);
                            } else if (pageCount > 1) {
                                multi = getString(inputMode == MODE_IMAGE
                                        ? R.string.preview_img_of_fmt
                                        : R.string.preview_page_of_fmt, pageCount);
                            }
                            previewMeta.setText(multi + sizeText);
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
        if (printJobInFlight || mediaTransitionHold) return;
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
        printJobInFlight = true;
        resetBufferedJobWatch();
        uiHandler.removeCallbacks(liveSensorPoll);
        uiHandler.removeCallbacks(deferredMediaScopeUpdate);
        uiHandler.removeCallbacks(releaseMediaHoldRunnable);
        setPrintButtonEnabled(false);
        printBtn.setText(getString(R.string.btn_printing));
        if (mediaBadge != null) {
            UiHelper.applyStatusPill(this, mediaBadge,
                    BrotherRaster.issueForCode(BrotherRaster.ISSUE_PRINTING), null);
        }
        if (printerIssueBanner != null) {
            printerIssueBanner.setVisibility(View.GONE);
        }

        final int th = Rasterizer.thresholdPercentToByte(optThresholdPct);
        final int cropMarginPx = Rasterizer.cropMarginMmToPx(PrinterStore.readCropMarginMm(prefs));
        final BrotherRaster.HalftoneTuning tuning = PrinterStore.readHalftoneTuning(prefs, optGammaX100);
        final int timeoutMs = PrinterStore.readNetTimeoutMs(prefs);
        final boolean hq = prefs.getBoolean("hq", true);
        final int maxLenMm = PrinterStore.readMaxLenMm(prefs);
        final boolean allowLong = prefs.getBoolean("allow_long", false);
        final boolean doCrop = (inputMode != MODE_TEXT) && optAutoCrop;
        final boolean doSplit = (inputMode != MODE_TEXT) && optSplitMulti;
        final int halftone = optHalftone;
        // UI-thread snapshot; these locals shadow the same-named fields so the worker
        // never reads mutable activity state.
        final int optTargetRows = this.optTargetRows;
        final boolean optAutoLength = this.optAutoLength;
        final int optRotation = this.optRotation;
        final int optFitMode = this.optFitMode;
        final int optCropMode = this.optCropMode;
        final int optCutMode = this.optCutMode;
        final int optPrintScope = this.optPrintScope;
        final int copies = this.copies;
        final int inputMode = this.inputMode;
        final boolean autoScopeEnabled = this.autoScopeEnabled;
        final boolean userPickedScope = this.userPickedScope;
        final Rasterizer.ScopeInspection lastScopeInfo = this.lastScopeInfo;
        final File tempPdf = this.tempPdf;
        final Bitmap sourceBitmap = this.sourceBitmap;
        final int effSlotSnapshot = effectiveScopeSlot();
        final float[][] scopeCustomCrop = new float[this.scopeCustomCrop.length][];
        for (int s = 0; s < scopeCustomCrop.length; s++) {
            if (this.scopeCustomCrop[s] != null) scopeCustomCrop[s] = this.scopeCustomCrop[s].clone();
        }
        final int[] scopeLockedRot = this.scopeLockedRot.clone();
        final HashMap<String, float[]> itemCustomCrops = new HashMap<>(this.itemCustomCrops);
        final HashMap<String, Integer> itemLockedRot = new HashMap<>(this.itemLockedRot);
        final HashSet<Integer> uncheckedItems = new HashSet<>(this.uncheckedItems);
        final List<File> cachedImages;
        final List<BrotherRaster.SourceHints> cachedImageHints;
        synchronized (this.cachedImages) {
            cachedImages = new ArrayList<>(this.cachedImages);
            cachedImageHints = new ArrayList<>(this.cachedImageHints);
        }
        final BrotherRaster.SourceHints sourceHints = this.sourceHints;

        new Thread(new Runnable() {
            @Override
            public void run() {
                String errMsg = null;
                boolean streamBuffered = false;
                PrinterStore.PrinterEntry cur = initial;
                try {
                    String model = cur.model;
                    boolean dieCut = cur.effectiveIsDieCut();
                    int rollMm = cur.effectiveRollMm();
                    BrotherRaster.DieCutSpec spec = dieCut
                            ? BrotherRaster.lookupDieCut(cur.effectiveDieCutId()) : null;

                    LanDiscovery.PreflightResult pf = LanDiscovery.preflightAndHeal(
                            SharePrintActivity.this, cur, timeoutMs);
                    cur = pf.entry;
                    selectedPrinter = cur;
                    BrotherRaster.DetectedMedia det = pf.media;
                    if (det != null) {
                        if (det.error != null) throw new IOException(det.error);
                        if (det.mediaType == 0x00) throw new IOException("No media loaded");
                        if (cur.autoDetect) {
                            if (det.model != null) model = det.model;
                            if (det.isUsable()) {
                                dieCut = det.dieCut;
                                if (dieCut) spec = det.dieCutSpec;
                                else rollMm = det.rollMm;
                            }
                        }
                    }
                    boolean twoColor = cur.effectiveTwoColor() && !dieCut && rollMm == 62;

                    BrotherRaster.TargetGeometry geom =
                            BrotherRaster.resolveGeometry(model, dieCut, spec, rollMm);
                    int targetRows = optTargetRows > 0
                            ? optTargetRows : QlPrintService.milsToDots(QlPrintService.mmToMils(100));

                    List<Rasterizer.PageRaster> rendered = new ArrayList<>();

                    int fitMode = dieCut ? optFitMode : BrotherRaster.FIT_BOTH;
                    int effPrintScope = optPrintScope;
                    if (autoScopeEnabled && !userPickedScope && lastScopeInfo != null) {
                        effPrintScope = lastScopeInfo.recommendedScopeForMedia(
                                geom.printablePx, dieCut ? geom.fixedRows : targetRows,
                                dieCut, optAutoLength);
                    }
                    int printSlot = (effPrintScope >= BrotherRaster.SCOPE_LABELS_ONLY
                            && effPrintScope <= BrotherRaster.SCOPE_FULL_PAGE)
                            ? effPrintScope : effSlotSnapshot;
                    float[] printCustomCrop = (inputMode != MODE_TEXT && scopeCustomCrop[printSlot] != null)
                            ? scopeCustomCrop[printSlot].clone() : null;
                    final int printSingleLockedRot = scopeLockedRot[printSlot];
                    final HashMap<String, float[]> printItemCrops = new HashMap<>(itemCustomCrops);
                    final HashMap<String, Integer> printItemRots = new HashMap<>(itemLockedRot);
                    final HashSet<Integer> printUnchecked = new HashSet<>(uncheckedItems);

                    if (inputMode == MODE_PDF && tempPdf != null) {
                        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(
                                tempPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                        PdfRenderer renderer = null;
                        try {
                            renderer = new PdfRenderer(pfd);
                            for (int i = 0; i < renderer.getPageCount(); i++) {
                                PdfRenderer.Page pg = renderer.openPage(i);
                                try {
                                    float[] pCrop = printItemCrops.get(cropKey(printSlot, rendered.size()));
                                    if (pCrop == null && renderer.getPageCount() == 1) pCrop = printCustomCrop;
                                    if (pCrop != null) {
                                        int lockedRot = resolveLockedRot(printItemRots, printSingleLockedRot,
                                                printSlot, rendered.size(), renderer.getPageCount() == 1);
                                        rendered.add(Rasterizer.renderPageCustomCrop(
                                                pg, pCrop, geom.devicePx, geom.printablePx,
                                                geom.rightMargin, targetRows, geom.fixedRows, dieCut,
                                                th, optAutoLength, halftone, optRotation, rollMm, twoColor,
                                                fitMode, tuning, printSlot, lockedRot, sourceHints));
                                    } else {
                                        rendered.addAll(Rasterizer.renderPageMulti(
                                                pg, geom.devicePx, geom.printablePx, geom.rightMargin, targetRows,
                                                geom.fixedRows, dieCut, th, optAutoLength, doCrop, doSplit,
                                                halftone, optRotation, rollMm, twoColor, fitMode,
                                                cropMarginPx, tuning, optCropMode, effPrintScope, sourceHints));
                                    }
                                } finally {
                                    pg.close();
                                }
                            }
                        } finally {
                            if (renderer != null) renderer.close();
                            else pfd.close();
                        }
                    } else if (inputMode == MODE_IMAGE && !cachedImages.isEmpty()) {
                        List<File> files = cachedImages;
                        int imgScope = (files.size() > 1 && autoScopeEnabled && !userPickedScope)
                                ? BrotherRaster.SCOPE_SMART_AUTO : effPrintScope;
                        for (int fi = 0; fi < files.size(); fi++) {
                            File f = files.get(fi);
                            BrotherRaster.SourceHints fiHints = (fi < cachedImageHints.size())
                                    ? cachedImageHints.get(fi) : sourceHints;
                            Bitmap bmp = decodeBitmapExifAware(f.getAbsolutePath());
                            if (bmp == null) continue;
                            try {
                                float[] iCrop = printItemCrops.get(cropKey(printSlot, rendered.size()));
                                if (iCrop == null && files.size() == 1) iCrop = printCustomCrop;
                                if (iCrop != null) {
                                    int lockedRot = resolveLockedRot(printItemRots, printSingleLockedRot,
                                            printSlot, rendered.size(), files.size() == 1);
                                    rendered.add(Rasterizer.renderBitmapCustomCrop(
                                            bmp, iCrop, geom.devicePx, geom.printablePx,
                                            geom.rightMargin, targetRows, geom.fixedRows, dieCut,
                                            th, optAutoLength, halftone, optRotation, rollMm, twoColor,
                                            fitMode, tuning, printSlot, lockedRot, fiHints));
                                } else {
                                    rendered.addAll(Rasterizer.renderBitmapMulti(
                                            bmp, geom.devicePx, geom.printablePx, geom.rightMargin, targetRows,
                                            geom.fixedRows, dieCut, th, optAutoLength, doCrop, doSplit,
                                            halftone, optRotation, rollMm, twoColor, fitMode,
                                            cropMarginPx, tuning, optCropMode, imgScope, fiHints));
                                }
                            } finally {
                                bmp.recycle();
                            }
                        }
                    } else if (printCustomCrop != null) {
                        int lockedRot = resolveLockedRot(printItemRots, printSingleLockedRot,
                                printSlot, 0, true);
                        rendered.add(Rasterizer.renderBitmapCustomCrop(
                                sourceBitmap, printCustomCrop, geom.devicePx, geom.printablePx,
                                geom.rightMargin, targetRows, geom.fixedRows, dieCut,
                                th, optAutoLength, halftone, optRotation, rollMm, twoColor,
                                fitMode, tuning, printSlot, lockedRot, sourceHints));
                    } else {
                        rendered.addAll(Rasterizer.renderBitmapMulti(
                                sourceBitmap, geom.devicePx, geom.printablePx, geom.rightMargin, targetRows,
                                geom.fixedRows, dieCut, th, optAutoLength, doCrop, doSplit,
                                halftone, optRotation, rollMm, twoColor, fitMode,
                                cropMarginPx, tuning, optCropMode, effPrintScope, sourceHints));
                    }

                    if (!printUnchecked.isEmpty() && rendered.size() > 1) {
                        List<Rasterizer.PageRaster> selected = new ArrayList<>(rendered.size());
                        for (int ri = 0; ri < rendered.size(); ri++) {
                            if (!printUnchecked.contains(ri)) selected.add(rendered.get(ri));
                        }
                        if (selected.isEmpty()) throw new IOException("No labels selected");
                        rendered = selected;
                    }

                    byte[] stream = Rasterizer.encodePages(rendered, copies, model, dieCut, geom.spec,
                            rollMm, twoColor, optCutMode, hq, maxLenMm, allowLong);
                    String netErr = QlTransport.sendWithFailover(
                            SharePrintActivity.this, cur, stream, PrinterStore.readNetTimeoutMs(prefs));
                    streamBuffered = (netErr == null)
                            || QlTransport.isPrinterHardwareFaultError(netErr);
                    if (streamBuffered) {
                        PrinterStore.saveLastJob(SharePrintActivity.this, cur,
                                rendered.size() * copies, stream);
                    }
                    if (netErr != null) throw new IOException(netErr);
                } catch (Exception e) {
                    errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                }

                final String fErr = errMsg;
                final boolean fBuffered = streamBuffered;
                final PrinterStore.PrinterEntry fCur = cur;
                final String targetName = cur.displayTitle();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SharePrintActivity.this)) return;
                        setPrintButtonEnabled(!mediaTransitionHold);
                        printBtn.setText(getString(R.string.btn_print_label));
                        if (fErr == null) {
                            finishPrintSuccess(targetName);
                        } else {
                            printJobInFlight = false;
                            if (fBuffered && QlTransport.isPrinterHardwareFaultError(fErr)) {
                                bufferedJobAwaitingStart = true;
                                bufferedJobPrinterId = fCur.id;
                                bufferedPrintingStartedAtMs = -1L;
                                bufferedIdleClearPolls = 0;
                                bufferedOfflinePolls = 0;
                            }
                            PrinterStore.PrinterEntry refreshed = PrinterStore.getById(SharePrintActivity.this, fCur.id);
                            if (refreshed != null) selectedPrinter = refreshed;
                            updatePrinterStatusUi();
                            if (selectedPrinter != null && !selectedPrinter.classifyIssue().isErrorOrWarning()
                                    && mediaBadge != null) {
                                BrotherRaster.IssueInfo errIssue =
                                        BrotherRaster.classifyIssue(true, fErr, 5, null, false);
                                UiHelper.applyStatusPill(SharePrintActivity.this, mediaBadge, errIssue, null);
                                if (printerIssueBanner != null) {
                                    printerIssueBanner.setText(UiHelper.formatIssue(
                                            SharePrintActivity.this, errIssue, true));
                                    printerIssueBanner.setBackgroundResource(
                                            errIssue.ledColor == BrotherRaster.LED_RED
                                                    ? R.drawable.bg_banner_err : R.drawable.bg_banner_warn);
                                    printerIssueBanner.setTextColor(UiHelper.color(
                                            SharePrintActivity.this, UiHelper.ledFgColorRes(errIssue.ledColor)));
                                    printerIssueBanner.setVisibility(View.VISIBLE);
                                }
                            }
                            scheduleNextSensorPoll();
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
