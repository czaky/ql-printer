package org.qlprint;

import java.util.List;

/**
 * Generates print data streams in Brother Raster format (ESC/P) for QL label printers.
 *
 * Protocol logic is ported from brother_ql (GPLv3, github.com/pklaus/brother_ql)
 * and thoroughly tested against it. This class is intentionally pure Java
 * (no Android dependencies) so it can be tested on the JVM against the reference.
 */
public final class BrotherRaster {

    private BrotherRaster() {
    }

    /** Supported printer models (for the settings UI). */
    public static final String[] MODELS = {
            "QL-500", "QL-550", "QL-560", "QL-570", "QL-580N", "QL-600", "QL-650TD",
            "QL-700", "QL-710W", "QL-720NW", "QL-800", "QL-810W", "QL-820NWB",
            "QL-1050", "QL-1060N", "QL-1100", "QL-1110NWB", "QL-1115NWB"
    };

    public static int[] modelParams(String model) {
        return QlProtocol.modelParams(model);
    }

    public static int modelMinRows(String model) {
        return QlProtocol.modelMinRows(model);
    }

    public static int modelMaxRows(String model) {
        return QlProtocol.modelMaxRows(model);
    }

    public static int maxMediaWidthMm(String model) {
        return QlProtocol.maxMediaWidthMm(model);
    }

    public static boolean isMediaCompatibleWithModel(String model, boolean dieCut,
                                                     DieCutSpec spec, int rollMm) {
        return QlProtocol.isMediaCompatibleWithModel(model, dieCut, spec, rollMm);
    }

    public static boolean shouldRotateToFill(float pageW, float pageH,
                                             float areaW, float areaH) {
        return QlLayout.shouldRotateToFill(pageW, pageH, areaW, areaH);
    }

    /** Result of automatic content-aware rotation and continuous aspect-restoration analysis. */
    public static final class AutoLayoutTransform {
        public final int rotDeg;
        public final boolean autoStretch;
        public final boolean detectedRotatedStretch;
        public final float aspectFix;

        public AutoLayoutTransform(int rotDeg, boolean autoStretch, boolean detectedRotatedStretch) {
            this(rotDeg, autoStretch, detectedRotatedStretch, 1.0f);
        }

        public AutoLayoutTransform(int rotDeg, boolean autoStretch,
                                   boolean detectedRotatedStretch, float aspectFix) {
            this.rotDeg = rotDeg;
            this.autoStretch = autoStretch;
            this.detectedRotatedStretch = detectedRotatedStretch;
            this.aspectFix = aspectFix;
        }
    }

    public static float estimateGeometricAspectFix(int[] lum, int w, int h) {
        return QlSymbology.estimateGeometricAspectFix(lum, w, h);
    }

    public static AutoLayoutTransform detectRotatedStretchedLabel(int[] lum, int w, int h,
                                                                  int printablePx, int targetRows,
                                                                  boolean dieCut) {
        return QlLayout.detectRotatedStretchedLabel(lum, w, h, printablePx, targetRows, dieCut);
    }

    public static AutoLayoutTransform detectDistortedLabelTransform(int[] lum, int w, int h,
                                                                    int printablePx, int targetRows,
                                                                    boolean dieCut,
                                                                    float neuralRot90Prob,
                                                                    float neuralRot180Prob,
                                                                    float neuralAspectFix) {
        return QlLayout.detectDistortedLabelTransform(lum, w, h, printablePx, targetRows, dieCut, neuralRot90Prob, neuralRot180Prob, neuralAspectFix);
    }

    public static AutoLayoutTransform resolveCustomCropTransform(int[] lum, int w, int h,
                                                                 int printablePx, int targetRows,
                                                                 boolean dieCut,
                                                                 int lockedAutoRotDeg) {
        return QlLayout.resolveCustomCropTransform(lum, w, h, printablePx, targetRows, dieCut, lockedAutoRotDeg);
    }

    public static int[] computeBlocks(long[] rowInk, int gapPx) {
        return QlLayout.computeBlocks(rowInk, gapPx);
    }

    public static int densestBlock(long[] rowInk, int[] blocks) {
        return QlLayout.densestBlock(rowInk, blocks);
    }

    public static int[] significantBlocks(long[] rowInk, int[] blocks,
                                          int minHeightPx, double minInkRatio) {
        return QlLayout.significantBlocks(rowInk, blocks, minHeightPx, minInkRatio);
    }

    public static long[] clearRunningHeadersFooters(long[] rowInk) {
        return QlLayout.clearRunningHeadersFooters(rowInk);
    }

    public static int[] stripRunningHeadersFooters(long[] rowInk, int[] blocks, int pageH) {
        return QlLayout.stripRunningHeadersFooters(rowInk, blocks, pageH);
    }

    public static List<int[]> detectFramedLabels(int[] lum, int w, int h) {
        return QlLayout.detectFramedLabels(lum, w, h);
    }

    public static boolean hasBarcode1D(int[] lum, int w, int h, int x0, int y0, int x1, int y1) {
        return QlSymbology.hasBarcode1D(lum, w, h, x0, y0, x1, y1);
    }

    public static int[] findIsolatedHorizontalCutLines(int[] lum, int w, int h) {
        return QlLayout.findIsolatedHorizontalCutLines(lum, w, h);
    }

    public static int[] splitBlocksAtCuts(int[] blocks, long[] rowInk, int[] cutYs) {
        return QlLayout.splitBlocksAtCuts(blocks, rowInk, cutYs);
    }

    public static int[] findTrailingBarcodeSlip(int[] lum, int w, int h, int afterY) {
        return QlLayout.findTrailingBarcodeSlip(lum, w, h, afterY);
    }

    public static List<int[]> detectSideBySideColumns(int[] lum, int w, int h, int y0, int y1) {
        return QlLayout.detectSideBySideColumns(lum, w, h, y0, y1);
    }

    /** Auto-crop detection modes (zero-setup, 100% offline). */
    public static final int CROP_HYBRID = 0;  // Smart Hybrid: Framed + 1D/2D Anchors + On-Device AI

    public static final int CROP_NEURAL = 1;  // Embedded On-Device INT8 Mini Neural Detector + Edge Snap

    public static final int CROP_CLASSIC = 2; // Fast Deterministic Rules + 1D/2D Anchors (no neural net)

    /** Print content scope modes ("What to print"). */
    public static final int SCOPE_SMART_AUTO = 0;      // Smart: Labels on docs/waybills, Full Photo on photos

    public static final int SCOPE_LABELS_ONLY = 1;     // Extract shipping labels & RMA slips only

    public static final int SCOPE_BARCODE_QR_ONLY = 2; // Extract tight QR code or 1D barcode only

    public static final int SCOPE_FULL_PAGE = 3;       // Print full uncropped page or photo

    public static boolean isSmallPrintMedium(int printablePx, int areaRows,
                                             boolean dieCut, boolean autoLength) {
        return QlLayout.isSmallPrintMedium(printablePx, areaRows, dieCut, autoLength);
    }

    public static boolean isQrDominantPrint(int[] lum, int w, int h, int[] candBox) {
        return QlLayout.isQrDominantPrint(lum, w, h, candBox);
    }

    public static boolean wouldHeavilyShrinkLabel(int contentW300, int contentH300,
                                                  int printablePx, int areaRows,
                                                  boolean dieCut, boolean autoLength) {
        return QlLayout.wouldHeavilyShrinkLabel(contentW300, contentH300,
                printablePx, areaRows, dieCut, autoLength);
    }

    public static int recommendSmartScope(boolean keepPhoto, boolean hasLabel,
                                          boolean hasQr, boolean smallMedium) {
        return QlLayout.recommendSmartScope(keepPhoto, hasLabel, hasQr, smallMedium);
    }

    public static int recommendSmartScope(boolean keepPhoto, boolean hasLabel,
                                          boolean hasQr, boolean smallMedium,
                                          boolean qrDominant, boolean heavyShrink) {
        return QlLayout.recommendSmartScope(keepPhoto, hasLabel, hasQr, smallMedium,
                qrDominant, heavyShrink);
    }

    /** Bitmask constants for interactive corner/edge crop handles. */
    public static final int CROP_HANDLE_NONE = 0;

    public static final int CROP_HANDLE_LEFT = 1;

    public static final int CROP_HANDLE_TOP = 2;

    public static final int CROP_HANDLE_RIGHT = 4;

    public static final int CROP_HANDLE_BOTTOM = 8;

    public static final int CROP_HANDLE_MOVE = 16;

    public static float[] cropToNormalized(int[] crop, int srcW, int srcH) {
        return QlLayout.cropToNormalized(crop, srcW, srcH);
    }

    public static int[] normalizedToCrop(float[] norm, int srcW, int srcH) {
        return QlLayout.normalizedToCrop(norm, srcW, srcH);
    }

    public static float[] rotateNormalizedCrop(float[] norm, int rotDeg) {
        return QlLayout.rotateNormalizedCrop(norm, rotDeg);
    }

    public static float[] unrotateNormalizedCrop(float[] rotNorm, int rotDeg) {
        return QlLayout.unrotateNormalizedCrop(rotNorm, rotDeg);
    }

    public static float[] applyCropHandleDelta(float[] startNorm, int rotDeg, int handleMask,
                                               float duRot, float dvRot, float minSpan) {
        return QlLayout.applyCropHandleDelta(startNorm, rotDeg, handleMask, duRot, dvRot, minSpan);
    }

    public static boolean hasMatrixCode2D(int[] lum, int w, int h, int x0, int y0, int x1, int y1) {
        return QlSymbology.hasMatrixCode2D(lum, w, h, x0, y0, x1, y1);
    }

    public static List<int[]> findMatrixCodes2D(int[] lum, int w, int h, int x0, int y0, int x1, int y1) {
        return QlSymbology.findMatrixCodes2D(lum, w, h, x0, y0, x1, y1);
    }

    public static List<int[]> findSymbologyAnchors(int[] lum, int w, int h) {
        return QlSymbology.findSymbologyAnchors(lum, w, h);
    }

    public static List<int[]> detectAnchoredLabels(int[] lum, int w, int h) {
        return QlLayout.detectAnchoredLabels(lum, w, h);
    }

    /**
     * Pure-Java provenance hints collected at ingest (camera EXIF, share referrer package,
     * display name, MIME type, screen-size match, or internal PDF/WebView/Text origin).
     * Advisory priors for the unified extraction/rendering pipeline; pixel checks remain
     * authoritative for the content inside a crop (so screenshots of photos still work).
     */
    public static final class SourceHints {
        public static final int ORIGIN_UNKNOWN = 0;
        public static final int ORIGIN_CAMERA_PHOTO = 1;
        public static final int ORIGIN_SCREENSHOT = 2;
        public static final int ORIGIN_PDF = 3;
        public static final int ORIGIN_WEBPAGE = 4;
        public static final int ORIGIN_TEXT = 5;

        public static final SourceHints UNKNOWN = new SourceHints(
                ORIGIN_UNKNOWN, false, false, null, null, null);
        public static final SourceHints PDF = new SourceHints(
                ORIGIN_PDF, false, false, null, "application/pdf", null);
        public static final SourceHints WEBPAGE = new SourceHints(
                ORIGIN_WEBPAGE, false, false, null, "text/html", null);
        public static final SourceHints TEXT = new SourceHints(
                ORIGIN_TEXT, false, false, null, "text/plain", null);

        public final int origin;
        public final boolean hasCameraExif;
        public final boolean matchesScreenSize;
        public final String referrerPkg;
        public final String mimeType;
        public final String displayName;

        public SourceHints(int origin, boolean hasCameraExif, boolean matchesScreenSize,
                           String referrerPkg, String mimeType, String displayName) {
            this.origin = origin;
            this.hasCameraExif = hasCameraExif;
            this.matchesScreenSize = matchesScreenSize;
            this.referrerPkg = referrerPkg;
            this.mimeType = mimeType;
            this.displayName = displayName;
        }

        public static SourceHints classifyImage(boolean hasCameraExif, boolean matchesScreenSize,
                                                String referrerPkg, String mimeType, String displayName) {
            int inferred = ORIGIN_UNKNOWN;
            String nameLow = displayName != null ? displayName.toLowerCase(java.util.Locale.US) : "";
            String refLow = referrerPkg != null ? referrerPkg.toLowerCase(java.util.Locale.US) : "";
            String mimeLow = mimeType != null ? mimeType.toLowerCase(java.util.Locale.US) : "";
            boolean nameScreenshot = nameLow.contains("screenshot") || nameLow.contains("screen_shot")
                    || nameLow.contains("screencap") || nameLow.contains("bildschirmfoto");
            boolean refSystemUi = refLow.contains("systemui") || refLow.contains("screenshot");
            boolean nameCamera = nameLow.startsWith("pxl_") || nameLow.startsWith("img_")
                    || nameLow.startsWith("dsc") || nameLow.startsWith("mvimg_");
            if (hasCameraExif) {
                inferred = ORIGIN_CAMERA_PHOTO;
            } else if (refSystemUi || nameScreenshot || (matchesScreenSize && mimeLow.contains("png"))) {
                inferred = ORIGIN_SCREENSHOT;
            } else if (nameCamera) {
                inferred = ORIGIN_CAMERA_PHOTO;
            }
            return new SourceHints(inferred, hasCameraExif, matchesScreenSize,
                    referrerPkg, mimeType, displayName);
        }

        /** True when the outer container is digital UI (screenshot or webpage), never a camera photo. */
        public boolean isDigitalContainer() {
            return !hasCameraExif && (origin == ORIGIN_SCREENSHOT || origin == ORIGIN_WEBPAGE);
        }

        /** True when camera EXIF or camera filename strongly indicates a physical camera photo. */
        public boolean isCameraOrigin() {
            return hasCameraExif || origin == ORIGIN_CAMERA_PHOTO;
        }

        /** True when the outer frame may contain Android system UI / floating volume-slider OSD pills. */
        public boolean mayHavePhoneOsd() {
            return !hasCameraExif && origin != ORIGIN_PDF && origin != ORIGIN_TEXT && origin != ORIGIN_CAMERA_PHOTO;
        }
    }

    public static int[] refinePredictedLabelBox(int[] lum, int w, int h,
                                                int px0, int py0, int px1, int py1) {
        return QlLayout.refinePredictedLabelBox(lum, w, h, px0, py0, px1, py1, SourceHints.UNKNOWN);
    }

    public static int[] refinePredictedLabelBox(int[] lum, int w, int h,
                                                int px0, int py0, int px1, int py1,
                                                SourceHints hints) {
        return QlLayout.refinePredictedLabelBox(lum, w, h, px0, py0, px1, py1, hints);
    }

    public static int[] enforceBarcodeQuietZoneUnion(int[] lum, int w, int h, int[] box) {
        return QlSymbology.enforceBarcodeQuietZoneUnion(lum, w, h, box);
    }

    public static List<int[]> suppressContainedBoxes(List<int[]> boxes, int pageH) {
        return QlLayout.suppressContainedBoxes(boxes, pageH);
    }

    public static float scoreNeuralCandidate(int[] lum, int w, int h, int[] refined, float rawConf) {
        return QlLayout.scoreNeuralCandidate(lum, w, h, refined, rawConf, SourceHints.UNKNOWN);
    }

    public static float scoreNeuralCandidate(int[] lum, int w, int h, int[] refined, float rawConf,
                                             SourceHints hints) {
        return QlLayout.scoreNeuralCandidate(lum, w, h, refined, rawConf, hints);
    }

    public static boolean isAxisAlignedDigitalScreen(int[] lum, int w, int h) {
        return QlLayout.isAxisAlignedDigitalScreen(lum, w, h);
    }

    public static boolean isDigitalUiFrame(int[] lum, int w, int h, SourceHints hints) {
        return QlLayout.isDigitalUiFrame(lum, w, h, hints);
    }

    public static boolean isFlatAxisAlignedContent(int[] cropLum, int cw, int ch, SourceHints hints) {
        return QlLayout.isFlatAxisAlignedContent(cropLum, cw, ch, hints);
    }

    public static float boxIou(int ax0, int ay0, int ax1, int ay1,
                               int bx0, int by0, int bx1, int by1) {
        return QlLayout.boxIou(ax0, ay0, ax1, ay1, bx0, by0, bx1, by1);
    }

    public static boolean isNativeLabelPage(int[] lum, int w, int h,
                                            float pageWidthIn, float pageHeightIn) {
        return QlLayout.isNativeLabelPage(lum, w, h, pageWidthIn, pageHeightIn);
    }

    public static float estimateFineSkewDeg(int[] lum, int w, int h,
                                            int x0, int y0, int x1, int y1) {
        return QlLayout.estimateFineSkewDeg(lum, w, h, x0, y0, x1, y1);
    }

    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h, int[] candidateLabel) {
        return QlLayout.shouldKeepFullPhotoInSmartAuto(lum, w, h, candidateLabel);
    }

    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h,
                                                         int[] candidateLabel, float neuralConf) {
        return QlLayout.shouldKeepFullPhotoInSmartAuto(lum, w, h, candidateLabel, neuralConf, SourceHints.UNKNOWN);
    }

    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h,
                                                         int[] candidateLabel, float neuralConf,
                                                         SourceHints hints) {
        return QlLayout.shouldKeepFullPhotoInSmartAuto(lum, w, h, candidateLabel, neuralConf, hints);
    }

    public static int[] detectSymbologyOnlyCrop(int[] lum, int w, int h, boolean prefer2D) {
        return QlSymbology.detectSymbologyOnlyCrop(lum, w, h, prefer2D);
    }

    public static boolean supportsTwoColor(String model) {
        return QlProtocol.supportsTwoColor(model);
    }

    public static String dotsToMm(int dots) {
        return QlProtocol.dotsToMm(dots);
    }

    public static int[] dieCutDimsMm(DieCutSpec spec) {
        return QlProtocol.dieCutDimsMm(spec);
    }

    public static float continuousPaperLengthMm(int rasterRows) {
        return QlProtocol.continuousPaperLengthMm(rasterRows);
    }

    public static String formatInches(double mm) {
        return QlProtocol.formatInches(mm);
    }

    public static String formatMetric(double mm) {
        return QlProtocol.formatMetric(mm);
    }

    public static String formatMeasure(double mm, boolean imperial, boolean dualMetric) {
        return QlProtocol.formatMeasure(mm, imperial, dualMetric);
    }

    public static String formatAreaMeasure(double wMm, double hMm, boolean imperial, boolean dualMetric) {
        return QlProtocol.formatAreaMeasure(wMm, hMm, imperial, dualMetric);
    }

    public static String formatAxisLabel(double mm, boolean imperial, boolean withUnit) {
        return QlProtocol.formatAxisLabel(mm, imperial, withUnit);
    }

    public static int[] rollParams(int mm) {
        return QlProtocol.rollParams(mm);
    }

    // ------------------------------------------------------------------ //
    // Die-cut labels. Values match brother_ql (DK catalog).
    // ------------------------------------------------------------------ //

    /** A DK die-cut label specification. */
    public static final class DieCutSpec {
        public final String id;          // Display ID, e.g. "62x100"
        public final int tapeMm;         // Media width (ESC i z, byte mwidth)
        public final int lenMm;          // Label length (ESC i z, byte mlength)
        public final int printablePx;    // Printable width @300 dpi
        public final int rows;           // Printable raster rows @300 dpi
        public final int rightOffset;    // Right offset (dots)
        public final int feedMargin;     // Feed margin (dots: 0 standard die-cut, 35 for 12x12 round)

        DieCutSpec(String id, int tapeMm, int lenMm, int printablePx, int rows, int rightOffset) {
            this(id, tapeMm, lenMm, printablePx, rows, rightOffset, 0);
        }

        DieCutSpec(String id, int tapeMm, int lenMm, int printablePx, int rows,
                   int rightOffset, int feedMargin) {
            this.id = id;
            this.tapeMm = tapeMm;
            this.lenMm = lenMm;
            this.printablePx = printablePx;
            this.rows = rows;
            this.rightOffset = rightOffset;
            this.feedMargin = feedMargin;
        }

        /** Total right margin including the printer model's hardware offset. */
        public int rightMargin(int modelOffset) {
            return rightOffset + modelOffset;
        }
    }

    /** DK die-cut label formats (100% parity with brother_ql DK catalog). */
    public static final DieCutSpec[] DIE_CUTS = {
            new DieCutSpec("17x54",   17,  54,  165,  566,  0),
            new DieCutSpec("17x87",   17,  87,  165,  956,  0),
            new DieCutSpec("23x23",   23,  23,  202,  202, 42),
            new DieCutSpec("29x42",   29,  42,  306,  425,  6),
            new DieCutSpec("29x90",   29,  90,  306,  991,  6),
            new DieCutSpec("38x90",   38,  90,  413,  991, 12),
            new DieCutSpec("39x48",   39,  48,  425,  495,  6),
            new DieCutSpec("52x29",   52,  29,  578,  271,  0),
            new DieCutSpec("60x86",   60,  87,  672,  954, 18),
            new DieCutSpec("62x29",   62,  29,  696,  271, 12),
            new DieCutSpec("62x100",  62, 100,  696, 1109, 12),
            new DieCutSpec("102x51", 102,  51, 1164,  526, 12),
            new DieCutSpec("102x152", 102, 153, 1164, 1660, 12),
            new DieCutSpec("103x164", 104, 164, 1200, 1822, 12),
            new DieCutSpec("12x12",   12,  12,   94,   94, 113, 35),
            new DieCutSpec("24x24",   24,  24,  236,  236, 42),
            new DieCutSpec("58x58",   58,  58,  618,  618, 51),
    };

    public static DieCutSpec lookupDieCut(String id) {
        return QlProtocol.lookupDieCut(id);
    }

    public static int matchRollWidth(int sensorWidthMm) {
        return QlProtocol.matchRollWidth(sensorWidthMm);
    }

    public static DieCutSpec matchDieCut(int widthMm, int lengthMm) {
        return QlProtocol.matchDieCut(widthMm, lengthMm);
    }

    public static DieCutSpec matchDieCutAnyOrder(int aMm, int bMm) {
        return QlProtocol.matchDieCutAnyOrder(aMm, bMm);
    }

    public static String matchModel(String text) {
        return QlProtocol.matchModel(text);
    }

    public static byte[] statusRequestPacket(String model) {
        return QlTelemetry.statusRequestPacket(model);
    }

    public static boolean isValidStatus(byte[] st) {
        return QlTelemetry.isValidStatus(st);
    }

    public static String decodeModelFromStatus(byte[] st) {
        return QlTelemetry.decodeModelFromStatus(st);
    }

    public static String statusErrors(byte[] st) {
        return QlTelemetry.statusErrors(st);
    }

    public static int statusIssueCode(byte[] st) {
        return QlTelemetry.statusIssueCode(st);
    }

    /** Parsed media, model, error, and diagnostic telemetry from printer sensors (IPP / HTTP / TCP-9100). */
    public static final class DetectedMedia {
        public final int mediaType;         // 0x00 none, 0x0A continuous, 0x0B die-cut
        public final boolean dieCut;
        public final int widthMm;
        public final int lengthMm;
        public final int rollMm;            // matched roll width or -1
        public final DieCutSpec dieCutSpec; // matched die-cut spec or null
        public final String error;          // decoded error text or null
        public final String model;          // detected printer model or null
        public final String source;         // "IPP", "HTTP", or "TCP-9100"
        public final int printerState;      // 3=idle, 4=printing, 5=stopped, 0=unknown
        public final String stateReasons;   // raw IPP reasons or HTTP device status
        public final int queuedJobs;        // queued job count or -1
        public final Boolean acceptingJobs; // null if unknown
        public final int upTimeSec;         // printer uptime in seconds or -1
        public final String firmware;       // firmware version string or null
        public final String uuid;           // normalized UUID or null
        public final long latencyMs;        // query round-trip ms or -1
        public final boolean twoColor;      // true if DK-22251 62mm Black/Red roll detected
        public final int issueCode;         // language-independent ISSUE_* code

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    0, null, -1, null, -1, null, null, -1L, false,
                    classifyIssue(true, error, 0, null, false).code);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    printerState, stateReasons, queuedJobs, acceptingJobs, upTimeSec,
                    firmware, uuid, latencyMs, false,
                    classifyIssue(true, error, printerState, stateReasons, false).code);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs, boolean twoColor) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    printerState, stateReasons, queuedJobs, acceptingJobs, upTimeSec,
                    firmware, uuid, latencyMs, twoColor,
                    classifyIssue(true, error, printerState, stateReasons, false).code);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs, boolean twoColor,
                      int issueCode) {
            this.mediaType = mediaType;
            this.dieCut = dieCut;
            this.widthMm = widthMm;
            this.lengthMm = lengthMm;
            this.rollMm = rollMm;
            this.dieCutSpec = dieCutSpec;
            this.error = error;
            this.model = model;
            this.source = source;
            this.printerState = printerState;
            this.stateReasons = stateReasons;
            this.queuedJobs = queuedJobs;
            this.acceptingJobs = acceptingJobs;
            this.upTimeSec = upTimeSec;
            this.firmware = firmware;
            this.uuid = uuid;
            this.latencyMs = latencyMs;
            this.twoColor = twoColor;
            this.issueCode = issueCode;
        }

        public DetectedMedia withLatency(long ms) {
            return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec,
                    error, model, source, printerState, stateReasons, queuedJobs, acceptingJobs,
                    upTimeSec, firmware, uuid, ms, twoColor, issueCode);
        }

        public boolean isUsable() {
            return error == null
                    && ((mediaType == 0x0A && rollMm > 0)
                    || (mediaType == 0x0B && dieCutSpec != null));
        }

        public String stateLabel() {
            if (error != null) return "ATTENTION";
            if (mediaType == 0x00) return "NO MEDIA";
            if (printerState == 4) return "PRINTING";
            if (printerState == 5) return "STOPPED";
            if (printerState == 3) return "READY (Idle)";
            return "ONLINE";
        }

        public static String formatUptime(int sec) {
            if (sec < 0) return "";
            int days = sec / 86400;
            int hours = (sec % 86400) / 3600;
            int mins = (sec % 3600) / 60;
            if (days > 0) return days + "d " + hours + "h " + mins + "m";
            if (hours > 0) return hours + "h " + mins + "m";
            return mins + "m";
        }

        public String describe() {
            if (mediaType == 0x00) {
                return error != null ? error : "No media loaded";
            }
            if (mediaType == 0x0A) {
                if (twoColor && rollMm == 62) return "62 mm Black/Red roll (DK-22251)";
                if (rollMm > 0) return rollMm + " mm continuous roll";
                return "Unsupported continuous roll (" + widthMm + " mm)";
            }
            if (mediaType == 0x0B) {
                if (dieCutSpec != null) return "Die-cut " + dieCutSpec.id + " mm";
                return "Unsupported die-cut (" + widthMm + "x" + lengthMm + " mm)";
            }
            return "Unknown media (type 0x" + Integer.toHexString(mediaType)
                    + ", " + widthMm + "x" + lengthMm + " mm)";
        }
    }

    public static DetectedMedia parseStatus(byte[] st) {
        return QlTelemetry.parseStatus(st);
    }

    public static DetectedMedia parseStatus(byte[] st, String source) {
        return QlTelemetry.parseStatus(st, source);
    }

    /** Brother private SNMP OID for the 32-byte ESC/P hardware status packet: 1.3.6.1.4.1.2435.3.3.9.1.6.1.0 */
    static final int[] BROTHER_SNMP_STATUS_OID = {1, 3, 6, 1, 4, 1, 2435, 3, 3, 9, 1, 6, 1, 0};

    public static byte[] snmpStatusRequestPacket(int requestId) {
        return QlTelemetry.snmpStatusRequestPacket(requestId);
    }

    public static DetectedMedia parseSnmpStatusResponse(byte[] packet) {
        return QlTelemetry.parseSnmpStatusResponse(packet);
    }

    public static DetectedMedia mergeDetectedMedia(DetectedMedia primary, DetectedMedia hw) {
        return QlTelemetry.mergeDetectedMedia(primary, hw);
    }

    public static byte[] ippStatusRequest(String printerUri) {
        return QlTelemetry.ippStatusRequest(printerUri);
    }

    public static DetectedMedia parseIppStatus(byte[] ipp) {
        return QlTelemetry.parseIppStatus(ipp);
    }

    public static DetectedMedia parseHttpStatus(String html) {
        return QlTelemetry.parseHttpStatus(html);
    }

    // ------------------------------------------------------------------ //
    // Canonical Brother QL Hardware LED & Issue Classifier (pure Java)
    // ------------------------------------------------------------------ //

    public static final int LED_GREEN = 0;

    public static final int LED_ORANGE = 1;

    public static final int LED_RED = 2;

    public static final int LED_BLUE = 3;

    public static final int BLINK_STEADY = 0;

    public static final int BLINK_SLOW = 1; // ~1000 ms smooth pulse (size mismatch / feed / cooling / printing)

    public static final int BLINK_FAST = 2; // ~300 ms rapid blink (fan / hardware fault)

    public static final int ISSUE_NONE = 0;

    public static final int ISSUE_PRINTING = 1;

    public static final int ISSUE_SCANNING = 2;

    public static final int ISSUE_COVER_OPEN = 3;

    public static final int ISSUE_COOLING = 4;

    public static final int ISSUE_OFFLINE = 5;

    public static final int ISSUE_SIZE_MISMATCH = 6;

    public static final int ISSUE_NO_MEDIA = 7;

    public static final int ISSUE_END_OF_MEDIA = 8;

    public static final int ISSUE_FEED_ERROR = 9;

    public static final int ISSUE_CUTTER_JAM = 10;

    public static final int ISSUE_PAPER_JAM = 11;

    public static final int ISSUE_COMM_BUFFER = 12;

    public static final int ISSUE_PRINTER_ERROR = 13;

    public static final int ISSUE_SYSTEM_FAULT = 14;

    /** Maps a printer state / error to its physical Brother QL LED color, blink cadence, and issue code. */
    public static final class IssueInfo {
        public final int code;
        public final int ledColor;
        public final int blinkMode;

        public IssueInfo(int code, int ledColor, int blinkMode) {
            this.code = code;
            this.ledColor = ledColor;
            this.blinkMode = blinkMode;
        }

        public boolean isErrorOrWarning() {
            return code != ISSUE_NONE && code != ISSUE_PRINTING && code != ISSUE_SCANNING;
        }
    }

    public static IssueInfo issueForCode(int code) {
        return QlTelemetry.issueForCode(code);
    }

    public static IssueInfo classifyIssue(boolean online, int issueCode, String rawErr,
                                          int printerState, String stateReasons,
                                          boolean mediaMismatch) {
        return QlTelemetry.classifyIssue(online, issueCode, rawErr, printerState, stateReasons, mediaMismatch);
    }

    public static IssueInfo classifyIssue(boolean online, String rawErr, int printerState,
                                          String stateReasons, boolean mediaMismatch) {
        return QlTelemetry.classifyIssue(online, rawErr, printerState, stateReasons, mediaMismatch);
    }

    /** Resolved 300-dpi print head and printable-area geometry for a model + media combination. */
    public static final class TargetGeometry {
        public final int devicePx;
        public final int printablePx;
        public final int rightMargin;
        public final int fixedRows;
        public final boolean dieCut;
        public final int rollMm;
        public final DieCutSpec spec;

        TargetGeometry(int devicePx, int printablePx, int rightMargin, int fixedRows,
                       boolean dieCut, int rollMm, DieCutSpec spec) {
            this.devicePx = devicePx;
            this.printablePx = printablePx;
            this.rightMargin = rightMargin;
            this.fixedRows = fixedRows;
            this.dieCut = dieCut;
            this.rollMm = rollMm;
            this.spec = spec;
        }
    }

    public static TargetGeometry resolveGeometry(String model, boolean dieCut,
                                                 DieCutSpec spec, int rollMm) {
        return QlProtocol.resolveGeometry(model, dieCut, spec, rollMm);
    }

    // ------------------------------------------------------------------ //
    // Cut modes, adaptive halftoning, 2-color & WYSIWYG unpack (pure Java)
    // ------------------------------------------------------------------ //

    public static final int CUT_EACH = 0;

    public static final int CUT_END = 1;

    public static final int CUT_NONE = 2;

    public static final int HALFTONE_AUTO = 0;   // Smart region B/W + photo dither

    public static final int HALFTONE_SHARP = 1;  // Crisp binary threshold everywhere

    public static final int HALFTONE_DITHER = 2; // Full photo error-diffusion everywhere

    public static final int FIT_BOTH = 0;    // Fit inside both width & height (keep aspect, no crop)

    public static final int FIT_WIDTH = 1;   // Fill width proportionally (center-crop top/bottom)

    public static final int FIT_HEIGHT = 2;  // Fill height proportionally (center-crop left/right)

    public static final int FIT_STRETCH = 3; // Stretch X & Y independently to fill 100% of width & height

    public static float[] computeFixedFitScales(float wDim, float hDim,
                                                int printablePx, int targetRows, int fitMode) {
        return QlProtocol.computeFixedFitScales(wDim, hDim, printablePx, targetRows, fitMode);
    }

    public static int[] autoLevelPaper(int[] lum, int w, int h) {
        return QlHalftone.autoLevelPaper(lum, w, h);
    }

    public static int[] normalizeShadowSauvola(int[] lum, int w, int h) {
        return QlHalftone.normalizeShadowSauvola(lum, w, h);
    }

    static int percentileFromHist(int[] hist, long total, int pct) {
        return QlHalftone.percentileFromHist(hist, total, pct);
    }

    public static int[] restoreLabelLuminance(int[] lum, int w, int h,
                                              float illuminationNeed, float sharpenNeed) {
        return QlHalftone.restoreLabelLuminance(lum, w, h, illuminationNeed, sharpenNeed);
    }

    public static int detectOptimalHalftone(int[] lum, int w, int h) {
        return QlHalftone.detectOptimalHalftone(lum, w, h);
    }

    public static boolean isPredominantlyPhoto(int[] lum, int w, int h) {
        return QlHalftone.isPredominantlyPhoto(lum, w, h);
    }

    public static boolean isPredominantlySharp(int[] lum, int w, int h) {
        return QlHalftone.isPredominantlySharp(lum, w, h);
    }

    /** Immutable, thread-safe photo dithering tuning parameters (gamma, sharpening, auto-contrast). */
    public static final class HalftoneTuning {
        public static final double DEFAULT_GAMMA = 1.55;
        public static final int DEFAULT_SHARPEN_PCT = 25;
        public static final boolean DEFAULT_AUTO_CONTRAST = true;
        public static final HalftoneTuning DEFAULT =
                new HalftoneTuning(DEFAULT_GAMMA, DEFAULT_SHARPEN_PCT, DEFAULT_AUTO_CONTRAST);

        public final double gamma;
        public final int sharpenPct;
        public final boolean autoContrast;
        final int[] gammaLut;

        public HalftoneTuning(double gamma, int sharpenPct, boolean autoContrast) {
            this.gamma = Math.max(0.55, Math.min(2.60, gamma));
            this.sharpenPct = Math.max(0, Math.min(100, sharpenPct));
            this.autoContrast = autoContrast;
            this.gammaLut = new int[256];
            double inv = 1.0 / this.gamma;
            double relExp = Math.pow(DEFAULT_GAMMA / this.gamma, 1.35) * 0.78;
            final double f0 = 0.27;
            final double p = 1.70;
            final double k = 0.60;
            this.gammaLut[0] = 0;
            this.gammaLut[255] = 255;
            for (int i = 1; i < 255; i++) {
                double x = i / 255.0;
                double yTgt = Math.pow(x, relExp);
                double fwInv;
                if (yTgt <= 0.0) {
                    fwInv = 0.0;
                } else if (yTgt >= 1.0) {
                    fwInv = 1.0;
                } else {
                    double r = Math.pow(yTgt / (1.0 - yTgt), 1.0 / p);
                    double u = (k * r) / (1.0 + k * r);
                    fwInv = f0 + (1.0 - f0) * u;
                    if (yTgt < 0.025) fwInv *= (yTgt / 0.025);
                }
                double fwPow = Math.pow(x, inv);
                double hiW = 0.22 + 0.38 * (x * x);
                if (this.gamma < DEFAULT_GAMMA) {
                    double dp = Math.min(1.0, (DEFAULT_GAMMA - this.gamma) / 1.00);
                    hiW = Math.max(hiW, 0.45 * dp);
                }
                double fw = (1.0 - hiW) * fwInv + hiW * fwPow;
                this.gammaLut[i] = Math.min(254, Math.max(1, (int) Math.round(255.0 * fw)));
            }
        }
    }

    public static byte[] packPhotoDither(int[] lum, int w, int h, int thresholdByte) {
        return QlHalftone.packPhotoDither(lum, w, h, thresholdByte);
    }

    public static byte[] packPhotoDither(int[] lum, int w, int h, int thresholdByte,
                                         HalftoneTuning tuning) {
        return QlHalftone.packPhotoDither(lum, w, h, thresholdByte, tuning);
    }

    public static byte[] packAdaptive(int[] lum, int w, int h, int thresholdByte) {
        return QlHalftone.packAdaptive(lum, w, h, thresholdByte);
    }

    public static byte[] packAdaptive(int[] lum, int w, int h, int thresholdByte,
                                      HalftoneTuning tuning) {
        return QlHalftone.packAdaptive(lum, w, h, thresholdByte, tuning);
    }

    public static byte[] packHalftone(int[] lum, int w, int h, int thresholdByte, int halftoneMode) {
        return QlHalftone.packHalftone(lum, w, h, thresholdByte, halftoneMode);
    }

    public static byte[] packHalftone(int[] lum, int w, int h, int thresholdByte,
                                      int halftoneMode, HalftoneTuning tuning) {
        return QlHalftone.packHalftone(lum, w, h, thresholdByte, halftoneMode, tuning);
    }

    public static String describeHalftoneRegions(int[] lum, int w, int h) {
        return QlHalftone.describeHalftoneRegions(lum, w, h);
    }

    public static boolean isRedPixel(int r, int g, int b) {
        return QlHalftone.isRedPixel(r, g, b);
    }

    public static byte[][] packTwoColor(int[] argb, int w, int h,
                                        int thresholdByte, int halftoneMode) {
        return QlHalftone.packTwoColor(argb, w, h, thresholdByte, halftoneMode);
    }

    public static byte[][] packTwoColor(int[] argb, int w, int h,
                                        int thresholdByte, int halftoneMode,
                                        HalftoneTuning tuning) {
        return QlHalftone.packTwoColor(argb, w, h, thresholdByte, halftoneMode, tuning);
    }

    public static int[] unpackTwoColorPixels(byte[] blackPacked, byte[] redPacked,
                                             int devicePx, int printablePx,
                                             int rightMargin, int rows) {
        return QlHalftone.unpackTwoColorPixels(blackPacked, redPacked, devicePx, printablePx, rightMargin, rows);
    }

    public static byte[] packLuminance(int[] lum, int w, int h, int thresholdByte, boolean dither) {
        return QlHalftone.packLuminance(lum, w, h, thresholdByte, dither);
    }

    public static int[] unpackPrintablePixels(byte[] packed, int devicePx,
                                              int printablePx, int rightMargin, int rows) {
        return QlHalftone.unpackPrintablePixels(packed, devicePx, printablePx, rightMargin, rows);
    }

    public static int[] downsamplePreviewArgb(int[] srcArgb, int srcW, int srcH,
                                              int dstW, int dstH) {
        return QlHalftone.downsamplePreviewArgb(srcArgb, srcW, srcH, dstW, dstH);
    }

    public static int thermalPreviewTone(int v) {
        return QlHalftone.thermalPreviewTone(v);
    }

    public static int computeShrinkPercent(float contentW, float contentH, float scale,
                                           int rollMm, boolean dieCut) {
        return QlProtocol.computeShrinkPercent(contentW, contentH, scale, rollMm, dieCut);
    }

    public static String checkShrinkWarning(float contentW, float contentH, float scale,
                                            int rollMm, boolean dieCut) {
        return QlProtocol.checkShrinkWarning(contentW, contentH, scale, rollMm, dieCut);
    }

    public static boolean recommendDither(int[] lum, int w, int h) {
        return QlHalftone.recommendDither(lum, w, h);
    }

    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, boolean cut, boolean hq) {
        return QlProtocol.encode(pages, rows, model, rollMm, cut, hq);
    }

    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, boolean cut, boolean hq, int maxRows) {
        return QlProtocol.encode(pages, rows, model, rollMm, cut, hq, maxRows);
    }

    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, int cutMode, boolean hq, int maxRows) {
        return QlProtocol.encode(pages, rows, model, rollMm, cutMode, hq, maxRows);
    }

    public static byte[] encodeDieCut(List<byte[]> pages, int[] rows, String model,
                                      DieCutSpec spec, boolean cut, boolean hq) {
        return QlProtocol.encodeDieCut(pages, rows, model, spec, cut, hq);
    }

    public static byte[] encodeDieCut(List<byte[]> pages, int[] rows, String model,
                                      DieCutSpec spec, int cutMode, boolean hq) {
        return QlProtocol.encodeDieCut(pages, rows, model, spec, cutMode, hq);
    }

    public static byte[] encodeTwoColor(List<byte[]> blackPages, List<byte[]> redPages,
                                        int[] rows, String model, int cutMode,
                                        boolean hq, int maxRows) {
        return QlProtocol.encodeTwoColor(blackPages, redPages, rows, model, cutMode, hq, maxRows);
    }

    public static double[] solveHomography3x3(float[] srcQuad8, float dstW, float dstH) {
        return QlLayout.solveHomography3x3(srcQuad8, dstW, dstH);
    }

    public static boolean isPerspectiveQuadNeeded(float[] quad8, int x0, int y0, int x1, int y1) {
        return QlLayout.isPerspectiveQuadNeeded(quad8, x0, y0, x1, y1);
    }

    public static int[] warpPerspectiveLuminance(int[] lum, int w, int h,
                                                 float[] quad8, int outW, int outH) {
        return QlLayout.warpPerspectiveLuminance(lum, w, h, quad8, outW, outH);
    }

    public static int[] warpMeshLuminance(int[] lum, int w, int h,
                                          float[] meshXY162, int outW, int outH) {
        return QlLayout.warpMeshLuminance(lum, w, h, meshXY162, outW, outH);
    }

    public static int[] warpMeshArgb(int[] argb, int w, int h,
                                     float[] meshXY162, int outW, int outH) {
        return QlLayout.warpMeshArgb(argb, w, h, meshXY162, outW, outH);
    }

    public static float[] intrinsicQuadDims(float[] quad8) {
        return QlLayout.intrinsicQuadDims(quad8);
    }

    public static float[] expandQuadIfDarkBackdrop(int[] lum, int w, int h, float[] quad8, float factor) {
        return QlLayout.expandQuadIfDarkBackdrop(lum, w, h, quad8, factor);
    }

    public static float[] expandMeshIfDarkBackdrop(int[] lum, int w, int h, float[] mesh162, float factor) {
        return QlLayout.expandMeshIfDarkBackdrop(lum, w, h, mesh162, factor);
    }

    public static float estimateResidualStickerSkewDeg(int[] lum, int w, int h) {
        return QlLayout.estimateResidualStickerSkewDeg(lum, w, h);
    }

    public static int[] cleanExteriorBackdropOnArgb(int[] argb, int w, int h) {
        return QlLayout.cleanExteriorBackdropOnArgb(argb, w, h);
    }

    // ------------------------------------------------------------------ //
    // Multi-transport constants & deduplication facade (Wi-Fi > Bluetooth)
    // ------------------------------------------------------------------ //

    public static final int TRANSPORT_NONE = 0;
    public static final int TRANSPORT_WIFI = 1;
    public static final int TRANSPORT_BT = 2;

    public static String normalizeSerialToken(String raw) {
        return QlProtocol.normalizeSerialToken(raw);
    }

    public static boolean isSamePhysicalPrinter(String modelA, String serialA, String hostA,
                                                String btNameA, String ipA, String btAddrA,
                                                String modelB, String serialB, String hostB,
                                                String btNameB, String ipB, String btAddrB) {
        return QlProtocol.isSamePhysicalPrinter(modelA, serialA, hostA, btNameA, ipA, btAddrA,
                modelB, serialB, hostB, btNameB, ipB, btAddrB);
    }

    public static int pickBestVerifiedTransport(boolean wifiVerifiedOk, boolean btVerifiedOk) {
        return QlProtocol.pickBestVerifiedTransport(wifiVerifiedOk, btVerifiedOk);
    }

    public static String transportLabel(int transport) {
        return QlProtocol.transportLabel(transport);
    }

    public static final int RECOVERY_KEEP_WAITING = 0;
    public static final int RECOVERY_PRINT_COMMENCED = 1;
    public static final int RECOVERY_PRINT_COMPLETED_OK = 2;
    public static final int RECOVERY_CANCELLED_OR_LOST = 3;

    public static int evaluateBufferedPrintRecovery(boolean reachable, boolean hasFault,
                                                    boolean isPrinting, long printingElapsedMs,
                                                    int idleClearPolls) {
        return QlProtocol.evaluateBufferedPrintRecovery(
                reachable, hasFault, isPrinting, printingElapsedMs, idleClearPolls);
    }
}
