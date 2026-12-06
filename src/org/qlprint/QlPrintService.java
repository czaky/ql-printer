package org.qlprint;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.pdf.PdfRenderer;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrintJobInfo;
import android.print.PrintManager;
import android.print.PrinterCapabilitiesInfo;
import android.print.PrinterId;
import android.print.PrinterInfo;
import android.printservice.PrintDocument;
import android.printservice.PrintJob;
import android.printservice.PrintService;
import android.printservice.PrinterDiscoverySession;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Independent Android Print Service for Brother QL label printers.
 *
 * Supports multi-printer mDNS auto-discovery, live IPP/HTTP/TCP sensor detection,
 * per-job advanced print options, Atkinson dithering, and flexible cut modes.
 *
 * Android threading rule: ALL PrintJob / PrintDocument / PrinterDiscoverySession
 * calls MUST run on the MAIN thread. Rendering and network I/O run on background
 * executors; UI/framework callbacks are posted back via {@code mainHandler}.
 */
public class QlPrintService extends PrintService {

    private static final String TAG = "QlPrintService";
    private static final String SEARCHING_ID = "ql-searching-placeholder";

    // Per-job advanced option keys (shared with PrintOptionsActivity)
    public static final String OPT_AUTO_CROP = "opt_auto_crop";
    public static final String OPT_AUTO_LENGTH = "opt_auto_length";
    public static final String OPT_HALFTONE = "opt_halftone";
    public static final String OPT_SPLIT_MULTI = "opt_split_multi";
    public static final String OPT_CUT_MODE = "opt_cut_mode";
    public static final String OPT_ROTATE = "opt_rotate";
    public static final String OPT_FIT_MODE = "opt_fit_mode";
    public static final String OPT_THRESHOLD = "opt_threshold";
    public static final String OPT_GAMMA_X100 = "opt_gamma_x100";
    public static final String OPT_CROP_MODE = "opt_crop_mode";
    public static final String OPT_PRINT_SCOPE = "opt_print_scope";

    private ExecutorService executor;
    private ExecutorService discoveryExecutor;
    private Handler mainHandler;
    private WifiManager.MulticastLock multicastLock;
    private static volatile long lastReportLogMs = 0L;

    @Override
    public void onCreate() {
        super.onCreate();
        CrashLog.install(this);
        Rasterizer.initLabelNet(this);
        executor = Executors.newSingleThreadExecutor();
        discoveryExecutor = Executors.newSingleThreadExecutor();
        mainHandler = new Handler(Looper.getMainLooper());
        CrashLog.writeInfo(this, "Print service process started (bound by Android)");
        // Pre-warm printer & live media cache in background so Share-to-Print & Print dialogs open instantaneously
        discoveryExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    PrinterStore.PrinterEntry def = PrinterStore.getDefaultPrinter(QlPrintService.this);
                    if (def == null || (System.currentTimeMillis() - def.lastSeenMs) > 120000L) {
                        LanDiscovery.discoverAndSync(QlPrintService.this, false);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    @Override
    public void onDestroy() {
        releaseMulticastLock();
        CrashLog.writeInfo(this, "Print service process stopped");
        if (executor != null) executor.shutdownNow();
        if (discoveryExecutor != null) discoveryExecutor.shutdownNow();
        super.onDestroy();
    }

    public SharedPreferences prefs() {
        return getSharedPreferences("ql", MODE_PRIVATE);
    }

    /**
     * Checks whether QL-Printer is enabled in Android System Printing across all API levels:
     *   - API 33+ (Android 13+): official {@link PrintManager#isPrintServiceEnabled(ComponentName)}
     *   - API 24-32 (Android 7-12): enabled unless listed in {@code disabled_print_services}
     *   - API 21-23 (Android 5-6): enabled only if listed in {@code enabled_print_services}
     */
    public static boolean isServiceEnabled(Context c) {
        if (c == null) return false;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                PrintManager pm = (PrintManager) c.getSystemService(Context.PRINT_SERVICE);
                if (pm != null) {
                    return pm.isPrintServiceEnabled(new ComponentName(c, QlPrintService.class));
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            String pkg = c.getPackageName();
            if (Build.VERSION.SDK_INT >= 24) {
                String disabled = Settings.Secure.getString(
                        c.getContentResolver(), "disabled_print_services");
                if (disabled != null && disabled.contains(pkg)) return false;
                String enabled = Settings.Secure.getString(
                        c.getContentResolver(), "enabled_print_services");
                if (enabled != null && enabled.contains(pkg)) return true;
                return true;
            }
            String enabled = Settings.Secure.getString(
                    c.getContentResolver(), "enabled_print_services");
            return enabled != null && enabled.contains(pkg);
        } catch (Throwable ignored) {
            return Build.VERSION.SDK_INT >= 24;
        }
    }

    /** Reads configured default cut mode (migrating legacy boolean "cut"). */
    public static int readDefaultCutMode(SharedPreferences p) {
        if (p.contains("cut_mode")) {
            return p.getInt("cut_mode", BrotherRaster.CUT_EACH);
        }
        return p.getBoolean("cut", true) ? BrotherRaster.CUT_EACH : BrotherRaster.CUT_NONE;
    }

    private synchronized void acquireMulticastLock() {
        if (multicastLock == null || !multicastLock.isHeld()) {
            multicastLock = UiHelper.acquireMulticastLock(this);
        }
    }

    private synchronized void releaseMulticastLock() {
        UiHelper.releaseMulticastLock(multicastLock);
        multicastLock = null;
    }

    // ------------------------------------------------------------------ //
    // Printer discovery & capabilities
    // ------------------------------------------------------------------ //

    private class Session extends PrinterDiscoverySession {
        private volatile boolean destroyed = false;
        private volatile boolean placeholderShown = false;
        private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
        private volatile long lastRefreshMs = 0L;

        @Override
        public void onStartPrinterDiscovery(List<PrinterId> priorityList) {
            acquireMulticastLock();
            publishStoredPrinters();
            refreshPrintersAsync();
        }

        @Override
        public void onStopPrinterDiscovery() {
            releaseMulticastLock();
        }

        @Override
        public void onValidatePrinters(List<PrinterId> printerIds) {
            publishStoredPrinters();
            refreshPrintersAsync();
        }

        @Override
        public void onStartPrinterStateTracking(PrinterId printerId) {
            publishStoredPrinters();
            refreshPrintersAsync();
        }

        @Override
        public void onStopPrinterStateTracking(PrinterId printerId) {
        }

        @Override
        public void onDestroy() {
            destroyed = true;
            releaseMulticastLock();
        }

        private void publishStoredPrinters() {
            if (destroyed) return;
            try {
                List<PrinterStore.PrinterEntry> stored = PrinterStore.loadAll(QlPrintService.this);
                List<PrinterInfo> infos = buildAllPrinters();
                if (!stored.isEmpty() && placeholderShown) {
                    removePrinters(Collections.singletonList(generatePrinterId(SEARCHING_ID)));
                    placeholderShown = false;
                } else if (stored.isEmpty()) {
                    placeholderShown = true;
                }
                if (!infos.isEmpty()) addPrinters(infos);
                long now = System.currentTimeMillis();
                if (now - lastReportLogMs > 30000) {
                    lastReportLogMs = now;
                    CrashLog.writeInfo(QlPrintService.this,
                            "Reported " + infos.size() + " printer(s) to Android print dialog.");
                }
            } catch (Throwable t) {
                Log.e(TAG, "Error during printer discovery", t);
                CrashLog.write(QlPrintService.this, "Printer discovery", t);
            }
        }

        private void refreshPrintersAsync() {
            if (destroyed || discoveryExecutor == null || discoveryExecutor.isShutdown()) return;
            long now = System.currentTimeMillis();
            if (now - lastRefreshMs < 2000) return;
            if (!refreshInFlight.compareAndSet(false, true)) return;

            try {
                discoveryExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            LanDiscovery.discoverAndSync(QlPrintService.this, false);
                            if (mainHandler != null) {
                                mainHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!destroyed) {
                                            publishStoredPrinters();
                                        }
                                    }
                                });
                            }
                        } finally {
                            lastRefreshMs = System.currentTimeMillis();
                            refreshInFlight.set(false);
                        }
                    }
                });
            } catch (Throwable t) {
                refreshInFlight.set(false);
            }
        }
    }

    private List<PrinterInfo> buildAllPrinters() {
        List<PrinterStore.PrinterEntry> entries = PrinterStore.loadAll(this);
        List<PrinterInfo> out = new ArrayList<>();
        if (entries.isEmpty()) {
            out.add(buildPlaceholderPrinter());
            return out;
        }
        for (PrinterStore.PrinterEntry e : entries) {
            out.add(buildPrinter(e));
        }
        return out;
    }

    private PrinterInfo buildPlaceholderPrinter() {
        PrinterId pid = generatePrinterId(SEARCHING_ID);
        PrinterInfo.Builder ib = new PrinterInfo.Builder(
                pid, getString(R.string.searching_wifi_placeholder), PrinterInfo.STATUS_BUSY);
        ib.setDescription(getString(R.string.searching_wifi_desc));
        ib.setInfoIntent(buildInfoIntent(null));
        return ib.build();
    }

    private PendingIntent buildInfoIntent(String printerId) {
        Intent intent = new Intent(this, SettingsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (printerId != null) intent.putExtra("printer_id", printerId);
        int reqCode = printerId != null ? printerId.hashCode() : 0;
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(this, reqCode, intent, flags);
    }

    private PrinterInfo buildPrinter(PrinterStore.PrinterEntry e) {
        SharedPreferences p = prefs();
        boolean allowLong = p.getBoolean("allow_long", false);

        PrinterId pid = generatePrinterId(e.id);
        PrinterCapabilitiesInfo.Builder cb = new PrinterCapabilitiesInfo.Builder(pid);

        boolean diecut = e.effectiveIsDieCut();
        int roll = e.effectiveRollMm();
        String diecutId = e.effectiveDieCutId();

        boolean imp = UiHelper.isImperial(this);
        if (diecut) {
            BrotherRaster.DieCutSpec spec = BrotherRaster.lookupDieCut(diecutId);
            int[] dims = BrotherRaster.dieCutDimsMm(spec);
            cb.addMediaSize(new PrintAttributes.MediaSize(
                    spec.id, BrotherRaster.formatAreaMeasure(dims[0], dims[1], imp, true),
                    mmToMils(spec.tapeMm), mmToMils(spec.lenMm)), true);
        } else {
            int lastFmt = e.lastFmtMm > 0 ? e.lastFmtMm : 100;
            int defaultLen = 100;
            for (int len : mediaLengths(allowLong)) {
                if (Math.abs(len - lastFmt) < Math.abs(defaultLen - lastFmt)) defaultLen = len;
            }
            String defaultId = roll + "x" + defaultLen;
            for (PrintAttributes.MediaSize ms : buildMediaSizes(roll, allowLong, imp)) {
                cb.addMediaSize(ms, ms.getId().equals(defaultId));
            }
        }
        cb.addResolution(new PrintAttributes.Resolution("ql300", "300 dpi", 300, 300), true);
        cb.setColorModes(PrintAttributes.COLOR_MODE_MONOCHROME,
                PrintAttributes.COLOR_MODE_MONOCHROME);
        cb.setMinMargins(new PrintAttributes.Margins(0, 0, 0, 0));
        cb.setDuplexModes(PrintAttributes.DUPLEX_MODE_NONE,
                PrintAttributes.DUPLEX_MODE_NONE);

        BrotherRaster.IssueInfo issue = e.classifyIssue();
        boolean hasError = issue.isErrorOrWarning();
        int status = hasError ? PrinterInfo.STATUS_UNAVAILABLE
                : (issue.code == BrotherRaster.ISSUE_PRINTING ? PrinterInfo.STATUS_BUSY : PrinterInfo.STATUS_IDLE);
        String mediaSum = e.effectiveMediaSummary(this);
        String displayName = e.displayTitle() + " \u2022 " + mediaSum
                + " [" + getString(R.string.app_name) + "]";

        PrinterInfo.Builder ib = new PrinterInfo.Builder(pid, displayName, status);
        ib.setCapabilities(cb.build());
        ib.setInfoIntent(buildInfoIntent(e.id));

        String desc = hasError
                ? (UiHelper.formatIssue(this, issue, false) + " \u2013 " + e.ip)
                : (mediaSum + " \u2013 " + e.ip);
        ib.setDescription(desc);
        return ib.build();
    }

    /** Offered label lengths for continuous rolls. */
    static int[] mediaLengths(boolean includeLong) {
        java.util.TreeSet<Integer> set = new java.util.TreeSet<>();
        set.add(29);
        set.add(30);
        for (int len = 35; len <= 200; len += 5) set.add(len);
        set.add(111);
        set.add(136);
        set.add(168);
        set.add(195);
        for (int len = 210; len <= 250; len += 10) set.add(len);
        if (includeLong) {
            for (int len : new int[]{300, 400, 500, 750, 1000, 1500, 2000, 2500, 3000}) {
                set.add(len);
            }
        }
        int[] out = new int[set.size()];
        int i = 0;
        for (int v : set) out[i++] = v;
        return out;
    }

    static List<PrintAttributes.MediaSize> buildMediaSizes(int rollMm, boolean includeLong,
                                                           boolean imperial) {
        List<PrintAttributes.MediaSize> sizes = new ArrayList<>();
        for (int lenMm : mediaLengths(includeLong)) {
            sizes.add(new PrintAttributes.MediaSize(
                    rollMm + "x" + lenMm,
                    BrotherRaster.formatAreaMeasure(rollMm, lenMm, imperial, true),
                    mmToMils(rollMm), mmToMils(lenMm)));
        }
        return sizes;
    }

    static int mmToMils(int mm) {
        return (int) Math.round(mm * 1000.0 / 25.4);
    }

    static int milsToDots(int mils) {
        return (int) Math.round(mils * 300.0 / 25400.0);
    }

    // ------------------------------------------------------------------ //
    // Print job execution
    // ------------------------------------------------------------------ //

    @Override
    protected PrinterDiscoverySession onCreatePrinterDiscoverySession() {
        return new Session();
    }

    @Override
    protected void onRequestCancelPrintJob(PrintJob printJob) {
        printJob.cancel();
    }

    private static final class JobOptions {
        final String printerId;
        final int copies;
        final int targetRows;
        final boolean autoCrop;
        final boolean autoLength;
        final boolean splitMulti;
        final int halftoneMode;
        final int cutMode;
        final int rotationMode;
        final int fitMode;
        final int thresholdPct;
        final int gammaX100;
        final int cropMode;
        final int printScope;

        JobOptions(String printerId, int copies, int targetRows,
                   boolean autoCrop, boolean autoLength, boolean splitMulti,
                   int halftoneMode, int cutMode, int rotationMode, int fitMode,
                   int thresholdPct, int gammaX100, int cropMode, int printScope) {
            this.printerId = printerId;
            this.copies = copies;
            this.targetRows = targetRows;
            this.autoCrop = autoCrop;
            this.autoLength = autoLength;
            this.splitMulti = splitMulti;
            this.halftoneMode = halftoneMode;
            this.cutMode = cutMode;
            this.rotationMode = rotationMode;
            this.fitMode = fitMode;
            this.thresholdPct = thresholdPct;
            this.gammaX100 = gammaX100;
            this.cropMode = cropMode;
            this.printScope = printScope;
        }
    }

    @Override
    protected void onPrintJobQueued(final PrintJob job) {
        // Main thread: all PrintJob / PrintDocument reads happen here.
        try {
            if (job.isCancelled()) return;
            CrashLog.writeInfo(this, "Print job received");
            job.start();

            SharedPreferences p = prefs();
            PrintJobInfo info = job.getInfo();
            String printerId = (info != null && info.getPrinterId() != null)
                    ? info.getPrinterId().getLocalId() : null;

            int copiesReq = Math.max(1, info != null ? info.getCopies() : 1);
            int copies = Math.min(copiesReq, 99);
            if (copies < copiesReq) {
                CrashLog.writeInfo(this, "Copy count capped from " + copiesReq + " to 99");
            }
            PrintAttributes attrs = info != null ? info.getAttributes() : null;
            PrintAttributes.MediaSize ms = attrs != null ? attrs.getMediaSize() : null;
            int targetRows = ms != null
                    ? milsToDots(ms.getHeightMils()) : milsToDots(mmToMils(100));

            boolean autoCrop = job.hasAdvancedOption(OPT_AUTO_CROP)
                    ? (job.getAdvancedIntOption(OPT_AUTO_CROP) != 0)
                    : p.getBoolean("auto_crop", true);
            boolean autoLength = job.hasAdvancedOption(OPT_AUTO_LENGTH)
                    ? (job.getAdvancedIntOption(OPT_AUTO_LENGTH) != 0)
                    : p.getBoolean("auto_doc_length", true);
            boolean splitMulti = job.hasAdvancedOption(OPT_SPLIT_MULTI)
                    ? (job.getAdvancedIntOption(OPT_SPLIT_MULTI) != 0)
                    : p.getBoolean("split_multi", true);
            int halftoneMode = job.hasAdvancedOption(OPT_HALFTONE)
                    ? job.getAdvancedIntOption(OPT_HALFTONE)
                    : PrinterStore.readDefaultHalftoneMode(p);
            int cutMode = job.hasAdvancedOption(OPT_CUT_MODE)
                    ? job.getAdvancedIntOption(OPT_CUT_MODE)
                    : readDefaultCutMode(p);
            int rotationMode = job.hasAdvancedOption(OPT_ROTATE)
                    ? job.getAdvancedIntOption(OPT_ROTATE)
                    : Rasterizer.ROTATE_AUTO;
            int fitMode = job.hasAdvancedOption(OPT_FIT_MODE)
                    ? job.getAdvancedIntOption(OPT_FIT_MODE)
                    : BrotherRaster.FIT_BOTH;
            int thresholdPct = job.hasAdvancedOption(OPT_THRESHOLD)
                    ? Math.max(10, Math.min(95, job.getAdvancedIntOption(OPT_THRESHOLD)))
                    : PrinterStore.readThresholdPct(p);
            int gammaX100 = job.hasAdvancedOption(OPT_GAMMA_X100)
                    ? Math.max(80, Math.min(240, job.getAdvancedIntOption(OPT_GAMMA_X100)))
                    : PrinterStore.readPhotoGammaX100(p);
            int cropMode = job.hasAdvancedOption(OPT_CROP_MODE)
                    ? Math.max(0, Math.min(2, job.getAdvancedIntOption(OPT_CROP_MODE)))
                    : PrinterStore.readCropMode(p);
            int printScope = job.hasAdvancedOption(OPT_PRINT_SCOPE)
                    ? Math.max(0, Math.min(3, job.getAdvancedIntOption(OPT_PRINT_SCOPE)))
                    : PrinterStore.readPrintScope(p);

            PrintDocument doc = job.getDocument();
            ParcelFileDescriptor pfd = doc != null ? doc.getData() : null;
            if (pfd == null) {
                job.fail("Print document missing");
                return;
            }

            final JobOptions opts = new JobOptions(
                    printerId, copies, targetRows, autoCrop, autoLength, splitMulti,
                    halftoneMode, cutMode, rotationMode, fitMode, thresholdPct, gammaX100,
                    cropMode, printScope);
            final ParcelFileDescriptor fPfd = pfd;

            executor.execute(new Runnable() {
                @Override
                public void run() {
                    processJob(job, fPfd, opts);
                }
            });
        } catch (final Throwable t) {
            Log.e(TAG, "Error accepting print job", t);
            CrashLog.write(this, "Accept job", t);
            finishOnMain(job, t.getMessage() != null ? t.getMessage()
                    : t.getClass().getSimpleName());
        }
    }

    private void processJob(final PrintJob job, ParcelFileDescriptor pfd, JobOptions opts) {
        File pdf = null;
        try {
            SharedPreferences p = prefs();
            PrinterStore.PrinterEntry entry = PrinterStore.getById(this, opts.printerId);
            if (entry == null) entry = PrinterStore.getDefaultPrinter(this);
            if (entry == null || entry.ip == null || entry.ip.trim().isEmpty()) {
                throw new IOException("No printer configured: open QL-Printer and discover or add a printer.");
            }

            String ip = entry.ip.trim();
            int port = entry.port > 0 ? entry.port : 9100;
            String model = entry.model != null ? entry.model : "QL-1110NWB";
            boolean autoDetect = entry.autoDetect;
            boolean diecut = entry.effectiveIsDieCut();
            int rollMm = entry.effectiveRollMm();
            BrotherRaster.DieCutSpec spec = diecut
                    ? BrotherRaster.lookupDieCut(entry.effectiveDieCutId()) : null;

            int thresholdPct = opts.thresholdPct;
            int cropMarginPx = Rasterizer.cropMarginMmToPx(PrinterStore.readCropMarginMm(p));
            BrotherRaster.HalftoneTuning tuning = PrinterStore.readHalftoneTuning(p, opts.gammaX100);
            int timeoutMs = PrinterStore.readNetTimeoutMs(p);
            int maxLenMm = PrinterStore.readMaxLenMm(p);
            boolean allowLong = p.getBoolean("allow_long", false);
            boolean hq = p.getBoolean("hq", true);

            updateProgressOnMain(job, 0.1f, getString(R.string.svc_checking_sensors));

            // Pre-flight status query + DHCP self-healing: IPP+SNMP -> HTTP -> Raw TCP
            LanDiscovery.PreflightResult pf = LanDiscovery.preflightAndHeal(this, entry, timeoutMs);
            entry = pf.entry;
            ip = entry.ip.trim();
            port = entry.port > 0 ? entry.port : 9100;
            model = entry.model != null ? entry.model : model;
            BrotherRaster.DetectedMedia detected = pf.media;

            if (detected != null) {
                if (detected.error != null) {
                    throw new IOException("Printer not ready (" + detected.source + "): "
                            + detected.error);
                }
                if (detected.mediaType == 0x00) {
                    throw new IOException("Printer not ready (" + detected.source
                            + "): No media loaded");
                }
                if (autoDetect) {
                    if (detected.model != null && !detected.model.equals(model)) {
                        CrashLog.writeInfo(this, "Auto-detected model via " + detected.source
                                + ": " + detected.model);
                        model = detected.model;
                    }
                    if (!detected.dieCut && detected.rollMm > 0) {
                        diecut = false;
                        rollMm = detected.rollMm;
                        spec = null;
                        CrashLog.writeInfo(this, "Auto-detected media via " + detected.source
                                + ": " + rollMm + " mm continuous roll");
                    } else if (detected.dieCut && detected.dieCutSpec != null) {
                        diecut = true;
                        spec = detected.dieCutSpec;
                        CrashLog.writeInfo(this, "Auto-detected media via " + detected.source
                                + ": Die-cut " + spec.id + " mm");
                    } else if (detected.dieCut) {
                        throw new IOException("Unsupported die-cut label loaded ("
                                + detected.widthMm + "x" + detected.lengthMm + " mm).");
                    } else {
                        throw new IOException("Unsupported continuous roll width loaded ("
                                + detected.widthMm + " mm).");
                    }
                } else {
                    if (diecut && !detected.dieCut) {
                        throw new IOException("A continuous roll (" + detected.widthMm
                                + " mm) is loaded, but Die-cut " + spec.id
                                + " is configured.");
                    }
                    if (!diecut && detected.dieCut) {
                        throw new IOException("Die-cut labels (" + detected.widthMm + "x"
                                + detected.lengthMm + " mm) are loaded, but Continuous roll is configured.");
                    }
                }
            } else {
                CrashLog.writeInfo(this, "Status query returned no response \u2013 using "
                        + (autoDetect ? "cached/fallback" : "configured") + " media.");
            }

            // Copy document to temp file (PdfRenderer requires seekable FD)
            pdf = new File(getCacheDir(), "job_" + System.currentTimeMillis() + ".pdf");
            InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            try {
                FileOutputStream out = new FileOutputStream(pdf);
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                out.close();
            } finally {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }

            List<Rasterizer.PageRaster> rendered = new ArrayList<>();
            boolean twoColor = entry.effectiveTwoColor() && !diecut && rollMm == 62;
            ParcelFileDescriptor fd = ParcelFileDescriptor.open(
                    pdf, ParcelFileDescriptor.MODE_READ_ONLY);
            PdfRenderer renderer = new PdfRenderer(fd);
            try {
                BrotherRaster.TargetGeometry geom =
                        BrotherRaster.resolveGeometry(model, diecut, spec, rollMm);
                int th = Rasterizer.thresholdPercentToByte(thresholdPct);
                int pageCount = renderer.getPageCount();

                for (int i = 0; i < pageCount; i++) {
                    updateProgressOnMain(job, 0.2f + 0.5f * (i + 1) / Math.max(1, pageCount),
                            getString(R.string.svc_rendering_page, i + 1, pageCount));
                    PdfRenderer.Page pg = renderer.openPage(i);
                    try {
                        List<Rasterizer.PageRaster> pageLabels = Rasterizer.renderPageMulti(
                                pg, geom.devicePx, geom.printablePx, geom.rightMargin, opts.targetRows,
                                geom.fixedRows, diecut, th, opts.autoLength, opts.autoCrop,
                                opts.splitMulti, opts.halftoneMode, opts.rotationMode,
                                rollMm, twoColor, diecut ? opts.fitMode : BrotherRaster.FIT_BOTH,
                                cropMarginPx, tuning, opts.cropMode, opts.printScope);
                        for (Rasterizer.PageRaster pr : pageLabels) {
                            if (pr.info != null && pr.info.length() > 0) {
                                Log.i(TAG, "Page " + (i + 1) + ": " + pr.info);
                                CrashLog.writeInfo(this, "Page " + (i + 1) + ": " + pr.info);
                            }
                            if (pr.warning != null) {
                                CrashLog.writeInfo(this, "Warning (Page " + (i + 1) + "): " + pr.warning);
                            }
                            rendered.add(pr);
                        }
                    } finally {
                        pg.close();
                    }
                }
                // Save unpacked WYSIWYG preview of Label 1 in app external cache for diagnostics
                if (!rendered.isEmpty()) {
                    File extCache = getExternalCacheDir();
                    if (extCache != null) {
                        android.graphics.Bitmap prevBmp = null;
                        try {
                            prevBmp = Rasterizer.previewBitmap(rendered.get(0),
                                    geom.devicePx, geom.printablePx, geom.rightMargin);
                            File outPng = new File(extCache, "last_printed_label.png");
                            FileOutputStream fos = new FileOutputStream(outPng);
                            try {
                                prevBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
                            } finally {
                                fos.close();
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            if (prevBmp != null && !prevBmp.isRecycled()) prevBmp.recycle();
                        }
                    }
                }
            } finally {
                renderer.close();
            }

            byte[] stream = Rasterizer.encodePages(rendered, opts.copies, model, diecut, spec,
                    rollMm, twoColor, opts.cutMode, hq, maxLenMm, allowLong);
            if (!diecut && !rendered.isEmpty()) {
                int docMm = Math.round(rendered.get(0).rows / 300f * 25.4f);
                int best = mediaLengths(allowLong)[0];
                for (int len : mediaLengths(allowLong)) {
                    if (Math.abs(len - docMm) < Math.abs(best - docMm)) best = len;
                }
                entry.lastFmtMm = best;
                PrinterStore.upsert(this, entry);
            }

            int totalLabels = rendered.size() * opts.copies;
            updateProgressOnMain(job, 0.85f, getString(R.string.svc_sending_to, model));
            Log.i(TAG, "Sending " + totalLabels + " label(s), " + rendered.get(0).rows + " rows, "
                    + (stream.length / 1024) + " kB to " + ip + ":" + port);
            String err = QlNet.send(ip, port, stream);
            if (err != null) throw new IOException(err);

            PrinterStore.saveLastJob(this, entry, totalLabels, stream);
            CrashLog.writeInfo(this, "Print job sent to " + model + " ("
                    + totalLabels + " label(s), " + (stream.length / 1024) + " kB)");
            finishOnMain(job, null);
        } catch (final Exception e) {
            Log.e(TAG, "Print failed", e);
            CrashLog.write(this, "Print job", e);
            finishOnMain(job, e.getMessage() != null ? e.getMessage()
                    : e.getClass().getSimpleName());
        } finally {
            if (pdf != null) pdf.delete();
        }
    }

    private void updateProgressOnMain(final PrintJob job, final float progress, final String status) {
        if (mainHandler == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!job.isCancelled() && job.isStarted()) {
                        job.setProgress(progress);
                        if (status != null) job.setStatus(status);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void finishOnMain(final PrintJob job, final String error) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (error == null) {
                        job.complete();
                    } else {
                        job.fail(error);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to finish print job", t);
                    CrashLog.write(QlPrintService.this, "Finish job", t);
                }
            }
        });
    }
}
