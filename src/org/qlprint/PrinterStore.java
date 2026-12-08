package org.qlprint;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.format.DateFormat;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Persistent multi-printer registry backed by SharedPreferences ("ql") + org.json.
 * Automatically migrates legacy single-printer settings on first read.
 */
public final class PrinterStore {

    private static final String PREF_FILE = "ql";
    private static final String KEY_PRINTERS = "printers_json";
    private static final String KEY_DEFAULT_ID = "default_printer_id";

    private PrinterStore() {
    }

    /** A saved or mDNS-discovered Brother QL printer with cached live sensor telemetry. */
    public static final class PrinterEntry {
        public String id = "";
        public String nickname = "";
        public String ip = "";
        public int port = 9100;
        public String model = "QL-1110NWB";
        public String hostname = "";
        public String adminUrl = "";
        public String btAddress = "";
        public String btName = "";
        public String serial = "";
        public int activeTransport = BrotherRaster.TRANSPORT_NONE;
        public boolean autoDetect = true;
        public String mediaType = "roll";   // "roll" or "diecut"
        public int rollMm = 62;
        public String diecutId = "62x100";
        public int lastFmtMm = 100;
        public boolean twoColorRoll = false; // manual toggle for DK-22251 62mm Black/Red roll on QL-8xx

        // Cached live sensor & diagnostic telemetry
        public String detType = "";         // "roll" or "diecut"
        public int detRollMm = 62;
        public String detDiecutId = "62x100";
        public boolean detTwoColor = false;
        public String detSource = "";       // "IPP", "SNMP", "HTTP", "TCP-9100"
        public String lastError = "";
        public int lastIssueCode = BrotherRaster.ISSUE_NONE;
        public int printerState = 0;        // 3=idle, 4=printing, 5=stopped
        public String stateReasons = "";
        public int queuedJobs = -1;
        public int upTimeSec = -1;
        public String firmware = "";
        public long latencyMs = -1;
        public boolean online = false;
        public long lastSeenMs = 0L;

        public String displayTitle() {
            if (nickname != null && !nickname.trim().isEmpty()) {
                return nickname.trim() + " (" + model + ")";
            }
            return model;
        }

        public boolean effectiveIsDieCut() {
            if (autoDetect && detType != null && !detType.isEmpty()) {
                return "diecut".equals(detType);
            }
            return "diecut".equals(mediaType);
        }

        public int effectiveRollMm() {
            if (autoDetect && detType != null && !detType.isEmpty()) {
                return detRollMm;
            }
            return rollMm;
        }

        public String effectiveDieCutId() {
            if (autoDetect && detType != null && !detType.isEmpty()) {
                return detDiecutId;
            }
            return diecutId;
        }

        public boolean effectiveTwoColor() {
            return BrotherRaster.supportsTwoColor(model)
                    && !effectiveIsDieCut()
                    && effectiveRollMm() == 62
                    && (twoColorRoll || (autoDetect && detTwoColor));
        }

        /** Returns true when manual media selection disagrees with the live printer sensor or model width. */
        public boolean hasManualSensorMismatch() {
            if (autoDetect) return false;
            boolean manualDc = "diecut".equals(mediaType);
            BrotherRaster.DieCutSpec manualSpec = manualDc ? BrotherRaster.lookupDieCut(diecutId) : null;
            if (!BrotherRaster.isMediaCompatibleWithModel(model, manualDc, manualSpec, rollMm)) {
                return true;
            }
            if (!online || detType == null || detType.isEmpty()) return false;
            boolean sensorDc = "diecut".equals(detType);
            if (manualDc != sensorDc) return true;
            if (manualDc) return diecutId != null && !diecutId.equals(detDiecutId);
            return rollMm != detRollMm;
        }

        /** Classifies this printer's live telemetry into its physical Brother QL LED state & issue code. */
        public BrotherRaster.IssueInfo classifyIssue() {
            return BrotherRaster.classifyIssue(
                    online || lastSeenMs == 0L, lastIssueCode, lastError, printerState, stateReasons,
                    hasManualSensorMismatch());
        }

        public String effectiveMediaSummary() {
            if (effectiveIsDieCut()) {
                return BrotherRaster.lookupDieCut(effectiveDieCutId()).id + " mm Die-Cut";
            }
            if (effectiveTwoColor()) {
                return "62 mm Black/Red Roll";
            }
            return effectiveRollMm() + " mm Roll";
        }

        public String effectiveMediaSummary(Context c) {
            if (c == null) return effectiveMediaSummary();
            boolean imp = UiHelper.isImperial(c);
            if (effectiveIsDieCut()) {
                int[] dims = BrotherRaster.dieCutDimsMm(BrotherRaster.lookupDieCut(effectiveDieCutId()));
                return BrotherRaster.formatAreaMeasure(dims[0], dims[1], imp, true);
            }
            if (effectiveTwoColor()) {
                return c.getString(R.string.media_twocolor_fmt,
                        BrotherRaster.formatMeasure(62, imp, true));
            }
            return c.getString(R.string.media_roll_fmt,
                    BrotherRaster.formatMeasure(effectiveRollMm(), imp, true));
        }

        public boolean hasWifi() {
            return ip != null && !ip.trim().isEmpty();
        }

        public boolean hasBluetooth() {
            return btAddress != null && !btAddress.trim().isEmpty();
        }

        public boolean hasAnyEndpoint() {
            return hasWifi() || hasBluetooth();
        }

        public String endpointSummary() {
            boolean w = hasWifi();
            boolean b = hasBluetooth();
            String btTag = b
                    ? ("BT: " + ((btName != null && !btName.trim().isEmpty())
                            ? btName.trim() : btAddress.trim()))
                    : "";
            if (w && b) {
                return activeTransport == BrotherRaster.TRANSPORT_BT
                        ? (btTag + " \u2022 " + ip.trim())
                        : (ip.trim() + " \u2022 " + btTag);
            }
            if (w) return ip.trim();
            if (b) {
                return (btName != null && !btName.trim().isEmpty())
                        ? (btTag + " (" + btAddress.trim() + ")")
                        : btTag;
            }
            return "";
        }

        public String effectiveWebUrl() {
            if (ip != null && !ip.trim().isEmpty()) return "http://" + ip.trim() + "/";
            return (adminUrl != null && adminUrl.startsWith("http")) ? adminUrl : "";
        }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("nickname", nickname != null ? nickname : "");
            o.put("ip", ip != null ? ip : "");
            o.put("port", port);
            o.put("model", model != null ? model : "QL-1110NWB");
            o.put("hostname", hostname != null ? hostname : "");
            o.put("adminUrl", adminUrl != null ? adminUrl : "");
            o.put("btAddress", btAddress != null ? btAddress : "");
            o.put("btName", btName != null ? btName : "");
            o.put("serial", serial != null ? serial : "");
            o.put("activeTransport", activeTransport);
            o.put("autoDetect", autoDetect);
            o.put("mediaType", mediaType != null ? mediaType : "roll");
            o.put("rollMm", rollMm);
            o.put("diecutId", diecutId != null ? diecutId : "62x100");
            o.put("lastFmtMm", lastFmtMm);
            o.put("twoColorRoll", twoColorRoll);
            o.put("detType", detType != null ? detType : "");
            o.put("detRollMm", detRollMm);
            o.put("detDiecutId", detDiecutId != null ? detDiecutId : "62x100");
            o.put("detTwoColor", detTwoColor);
            o.put("detSource", detSource != null ? detSource : "");
            o.put("lastError", lastError != null ? lastError : "");
            o.put("lastIssueCode", lastIssueCode);
            o.put("printerState", printerState);
            o.put("stateReasons", stateReasons != null ? stateReasons : "");
            o.put("queuedJobs", queuedJobs);
            o.put("upTimeSec", upTimeSec);
            o.put("firmware", firmware != null ? firmware : "");
            o.put("latencyMs", latencyMs);
            o.put("online", online);
            o.put("lastSeenMs", lastSeenMs);
            return o;
        }

        static PrinterEntry fromJson(JSONObject o) {
            PrinterEntry e = new PrinterEntry();
            e.id = o.optString("id", "");
            e.nickname = o.optString("nickname", "");
            e.ip = o.optString("ip", "");
            e.port = o.optInt("port", 9100);
            e.model = o.optString("model", "QL-1110NWB");
            e.hostname = o.optString("hostname", "");
            e.adminUrl = o.optString("adminUrl", "");
            e.btAddress = o.optString("btAddress", "");
            e.btName = o.optString("btName", "");
            e.serial = o.optString("serial", "");
            e.activeTransport = o.optInt("activeTransport", BrotherRaster.TRANSPORT_NONE);
            e.autoDetect = o.optBoolean("autoDetect", true);
            e.mediaType = o.optString("mediaType", "roll");
            e.rollMm = o.optInt("rollMm", 62);
            e.diecutId = o.optString("diecutId", "62x100");
            e.lastFmtMm = o.optInt("lastFmtMm", 100);
            e.twoColorRoll = o.optBoolean("twoColorRoll", false);
            e.detType = o.optString("detType", "");
            e.detRollMm = o.optInt("detRollMm", 62);
            e.detDiecutId = o.optString("detDiecutId", "62x100");
            e.detTwoColor = o.optBoolean("detTwoColor", false);
            e.detSource = o.optString("detSource", "");
            e.lastError = o.optString("lastError", "");
            e.lastIssueCode = o.optInt("lastIssueCode", BrotherRaster.ISSUE_NONE);
            e.printerState = o.optInt("printerState", 0);
            e.stateReasons = o.optString("stateReasons", "");
            e.queuedJobs = o.optInt("queuedJobs", -1);
            e.upTimeSec = o.optInt("upTimeSec", -1);
            e.firmware = o.optString("firmware", "");
            e.latencyMs = o.optLong("latencyMs", -1L);
            e.online = o.optBoolean("online", false);
            e.lastSeenMs = o.optLong("lastSeenMs", 0L);
            return e;
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
    }

    public static synchronized List<PrinterEntry> loadAll(Context c) {
        SharedPreferences p = prefs(c);
        List<PrinterEntry> out = new ArrayList<>();
        String raw = p.getString(KEY_PRINTERS, null);
        if (raw == null) {
            // Migrate legacy single-printer settings if present
            String legacyIp = p.getString("ip", "");
            if (legacyIp != null && !legacyIp.trim().isEmpty()) {
                PrinterEntry e = new PrinterEntry();
                e.ip = legacyIp.trim();
                e.id = "manual-" + e.ip;
                e.port = p.getInt("port", 9100);
                e.model = p.getString("det_model", p.getString("model", "QL-1110NWB"));
                e.autoDetect = p.getBoolean("auto_detect_media", true);
                e.mediaType = p.getString("media_type", "roll");
                e.rollMm = p.getInt("roll_mm", 62);
                e.diecutId = p.getString("diecut_id", "62x100");
                e.lastFmtMm = p.getInt("last_fmt_mm", 100);
                if (p.contains("det_type")) {
                    e.detType = p.getString("det_type", "");
                    e.detRollMm = p.getInt("det_roll_mm", e.rollMm);
                    e.detDiecutId = p.getString("det_diecut_id", e.diecutId);
                }
                out.add(e);
                saveAll(c, out);
                p.edit().putString(KEY_DEFAULT_ID, e.id).apply();
            }
            return out;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    PrinterEntry e = PrinterEntry.fromJson(o);
                    if (!e.id.isEmpty() && e.hasAnyEndpoint()) out.add(e);
                }
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    public static synchronized void saveAll(Context c, List<PrinterEntry> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (PrinterEntry e : list) {
                if (e == null || e.id == null || e.id.isEmpty()) continue;
                try {
                    arr.put(e.toJson());
                } catch (JSONException ignored) {
                }
            }
        }
        prefs(c).edit().putString(KEY_PRINTERS, arr.toString()).apply();
    }

    public static synchronized PrinterEntry getById(Context c, String id) {
        if (id == null || id.isEmpty()) return null;
        for (PrinterEntry e : loadAll(c)) {
            if (id.equals(e.id)) return e;
        }
        return null;
    }

    public static synchronized void upsert(Context c, PrinterEntry entry) {
        if (entry == null || entry.id == null || entry.id.isEmpty()) return;
        List<PrinterEntry> list = loadAll(c);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (entry.id.equals(list.get(i).id)) {
                list.set(i, entry);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(entry);
        saveAll(c, list);
        SharedPreferences p = prefs(c);
        if (p.getString(KEY_DEFAULT_ID, "").isEmpty()) {
            p.edit().putString(KEY_DEFAULT_ID, entry.id).apply();
        }
    }

    public static synchronized void remove(Context c, String id) {
        if (id == null) return;
        List<PrinterEntry> list = loadAll(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (id.equals(list.get(i).id)) list.remove(i);
        }
        saveAll(c, list);
        SharedPreferences p = prefs(c);
        if (id.equals(p.getString(KEY_DEFAULT_ID, ""))) {
            p.edit().putString(KEY_DEFAULT_ID, list.isEmpty() ? "" : list.get(0).id).apply();
        }
    }

    /** Inserts or updates a printer from mDNS discovery (upgrading manual entries with matching IP). */
    public static synchronized PrinterEntry upsertFromMdns(Context c, QlMdns.DiscoveredPrinter dp) {
        if (dp == null || dp.uuid == null || dp.uuid.isEmpty()) return null;
        List<PrinterEntry> list = loadAll(c);
        PrinterEntry target = null;
        String oldManualId = null;

        for (PrinterEntry e : list) {
            if (dp.uuid.equals(e.id)) {
                target = e;
                break;
            }
        }
        if (target == null) {
            for (PrinterEntry e : list) {
                if ((e.id.startsWith("manual-") && dp.ip.equals(e.ip))
                        || BrotherRaster.isSamePhysicalPrinter(
                                e.model, e.serial, e.hostname, e.btName, e.ip, e.btAddress,
                                dp.model, "", dp.hostname, "", dp.ip, "")) {
                    if (e.id.startsWith("manual-") || e.id.startsWith("bt-")) {
                        oldManualId = e.id;
                        e.id = dp.uuid;
                    }
                    target = e;
                    break;
                }
            }
        }
        if (target == null) {
            target = new PrinterEntry();
            target.id = dp.uuid;
            list.add(target);
        }
        target.ip = dp.ip;
        target.port = dp.rawPort;
        if (dp.model != null && !dp.model.isEmpty()) target.model = dp.model;
        if (dp.hostname != null && !dp.hostname.isEmpty()) {
            target.hostname = dp.hostname;
            String tok = BrotherRaster.normalizeSerialToken(dp.hostname);
            if (!tok.isEmpty() && (target.serial == null || target.serial.isEmpty())) {
                target.serial = tok;
            }
        }
        if (dp.adminUrl != null && !dp.adminUrl.isEmpty()) target.adminUrl = dp.adminUrl;
        if ((target.nickname == null || target.nickname.isEmpty())
                && dp.note != null && !dp.note.isEmpty()) {
            target.nickname = dp.note;
        }
        target.activeTransport = BrotherRaster.TRANSPORT_WIFI;
        target.online = true;
        target.lastSeenMs = System.currentTimeMillis();
        saveAll(c, list);

        SharedPreferences p = prefs(c);
        String defId = p.getString(KEY_DEFAULT_ID, "");
        if (defId.isEmpty() || (oldManualId != null && oldManualId.equals(defId))) {
            p.edit().putString(KEY_DEFAULT_ID, target.id).apply();
        }
        return target;
    }

    /** Inserts or merges a paired Classic Bluetooth Brother QL printer without duplicating Wi-Fi entries. */
    public static synchronized PrinterEntry upsertFromBluetooth(Context c,
                                                                QlBluetooth.BtPrinterInfo bp,
                                                                BrotherRaster.DetectedMedia det) {
        if (bp == null || bp.address == null || bp.address.trim().isEmpty()) return null;
        String addr = bp.address.trim();
        String btSerial = BrotherRaster.normalizeSerialToken(bp.name);
        List<PrinterEntry> list = loadAll(c);
        PrinterEntry target = null;
        for (PrinterEntry e : list) {
            if (BrotherRaster.isSamePhysicalPrinter(
                    e.model, e.serial, e.hostname, e.btName, e.ip, e.btAddress,
                    bp.model, btSerial, "", bp.name, "", addr)) {
                target = e;
                break;
            }
        }
        if (target == null) {
            target = new PrinterEntry();
            target.id = "bt-" + addr.toLowerCase(Locale.US).replace(":", "");
            target.autoDetect = true;
            list.add(target);
        }
        target.btAddress = addr;
        if (bp.name != null && !bp.name.isEmpty()) target.btName = bp.name;
        if (bp.model != null && !bp.model.isEmpty()
                && (target.model == null || target.model.isEmpty() || !target.hasWifi())) {
            target.model = bp.model;
        }
        if (!btSerial.isEmpty() && (target.serial == null || target.serial.isEmpty())) {
            target.serial = btSerial;
        }
        if (det != null) {
            if (det.model != null && target.autoDetect) target.model = det.model;
            if (det.isUsable()) {
                if (det.dieCut) {
                    target.detType = "diecut";
                    target.detDiecutId = det.dieCutSpec.id;
                    target.detTwoColor = false;
                } else {
                    target.detType = "roll";
                    target.detRollMm = det.rollMm;
                    target.detTwoColor = det.twoColor;
                }
            }
            target.online = true;
            target.activeTransport = target.hasWifi() && target.activeTransport == BrotherRaster.TRANSPORT_WIFI
                    ? BrotherRaster.TRANSPORT_WIFI : BrotherRaster.TRANSPORT_BT;
            target.lastSeenMs = System.currentTimeMillis();
        }
        saveAll(c, list);

        SharedPreferences p = prefs(c);
        if (p.getString(KEY_DEFAULT_ID, "").isEmpty()) {
            p.edit().putString(KEY_DEFAULT_ID, target.id).apply();
        }
        return target;
    }

    /** Updates cached sensor/telemetry fields for a printer ID. */
    public static synchronized PrinterEntry updateSensor(Context c, String id,
                                                         BrotherRaster.DetectedMedia d,
                                                         boolean reachable) {
        return updateSensor(c, id, d, reachable, -1);
    }

    /** Updates cached sensor/telemetry fields and verified active transport for a printer ID. */
    public static synchronized PrinterEntry updateSensor(Context c, String id,
                                                         BrotherRaster.DetectedMedia d,
                                                         boolean reachable,
                                                         int verifiedTransport) {
        List<PrinterEntry> list = loadAll(c);
        PrinterEntry target = null;
        for (PrinterEntry e : list) {
            if (id != null && id.equals(e.id)) {
                target = e;
                break;
            }
        }
        if (target == null) return null;
        target.online = reachable;
        if (verifiedTransport >= BrotherRaster.TRANSPORT_NONE) {
            target.activeTransport = verifiedTransport;
        } else if (!reachable) {
            target.activeTransport = BrotherRaster.TRANSPORT_NONE;
        }
        target.lastSeenMs = System.currentTimeMillis();
        if (d != null) {
            target.detSource = d.source != null ? d.source : "";
            boolean isPrinting = d.issueCode == BrotherRaster.ISSUE_PRINTING
                    || (d.printerState == 4 && d.error == null);
            if (isPrinting) {
                target.lastError = "";
                target.lastIssueCode = BrotherRaster.ISSUE_PRINTING;
                target.printerState = 4;
            } else {
                target.lastError = d.error != null ? d.error
                        : (d.mediaType == 0x00 ? "No media loaded"
                        : (!d.isUsable() ? d.describe() : ""));
                target.lastIssueCode = (d.mediaType == 0x00 && d.issueCode == BrotherRaster.ISSUE_NONE)
                        ? BrotherRaster.ISSUE_NO_MEDIA : d.issueCode;
                target.printerState = d.printerState;
            }
            target.stateReasons = d.stateReasons != null ? d.stateReasons : "";
            target.queuedJobs = d.queuedJobs;
            target.upTimeSec = d.upTimeSec;
            if (d.firmware != null && !d.firmware.isEmpty()) target.firmware = d.firmware;
            target.latencyMs = d.latencyMs;
            if (d.model != null && target.autoDetect) {
                target.model = d.model;
            }
            if (d.isUsable()) {
                if (d.dieCut) {
                    target.detType = "diecut";
                    target.detDiecutId = d.dieCutSpec.id;
                    target.detTwoColor = false;
                } else {
                    target.detType = "roll";
                    target.detRollMm = d.rollMm;
                    target.detTwoColor = d.twoColor;
                }
            }
        } else if (!reachable) {
            target.printerState = 0;
            target.lastError = "Offline / unreachable";
            target.lastIssueCode = BrotherRaster.ISSUE_OFFLINE;
        }
        saveAll(c, list);
        return target;
    }

    public static synchronized String getDefaultPrinterId(Context c) {
        return prefs(c).getString(KEY_DEFAULT_ID, "");
    }

    public static synchronized void setDefaultPrinterId(Context c, String id) {
        prefs(c).edit().putString(KEY_DEFAULT_ID, id != null ? id : "").apply();
    }

    public static synchronized PrinterEntry getDefaultPrinter(Context c) {
        List<PrinterEntry> list = loadAll(c);
        if (list.isEmpty()) return null;
        String defId = getDefaultPrinterId(c);
        for (PrinterEntry e : list) {
            if (e.id.equals(defId)) return e;
        }
        return list.get(0);
    }

    public static synchronized List<String> allKnownIps(Context c) {
        List<String> ips = new ArrayList<>();
        for (PrinterEntry e : loadAll(c)) {
            if (e.ip != null && !e.ip.trim().isEmpty()) ips.add(e.ip.trim());
        }
        return ips;
    }

    /** Reads default halftone mode (Auto Mixed-Content by default; migrates legacy dither=true). */
    public static int readDefaultHalftoneMode(SharedPreferences p) {
        if (p == null) return BrotherRaster.HALFTONE_AUTO;
        if (p.contains("halftone_mode")) {
            int m = p.getInt("halftone_mode", BrotherRaster.HALFTONE_AUTO);
            return (m >= 0 && m <= 2) ? m : BrotherRaster.HALFTONE_AUTO;
        }
        if (p.getBoolean("dither", false)) {
            return BrotherRaster.HALFTONE_DITHER;
        }
        return BrotherRaster.HALFTONE_AUTO;
    }

    // ---- Centralized Advanced & Print Config Preferences ----

    public static final int DEFAULT_THRESHOLD_PCT = 70;
    public static final int DEFAULT_PHOTO_GAMMA_X100 = 155;
    public static final int DEFAULT_PHOTO_SHARPEN_PCT = 25;
    public static final boolean DEFAULT_PHOTO_AUTO_CONTRAST = true;
    public static final int DEFAULT_CROP_MARGIN_MM = 2;
    public static final int DEFAULT_MAX_LEN_MM = 250;
    public static final int DEFAULT_POLL_SEC = 5;
    public static final int DEFAULT_NET_TIMEOUT_MS = 1500;

    public static int readThresholdPct(SharedPreferences p) {
        int v = p != null ? p.getInt("threshold", DEFAULT_THRESHOLD_PCT) : DEFAULT_THRESHOLD_PCT;
        return Math.max(10, Math.min(95, v));
    }

    public static int readPhotoGammaX100(SharedPreferences p) {
        int v = p != null ? p.getInt("photo_gamma_x100", DEFAULT_PHOTO_GAMMA_X100) : DEFAULT_PHOTO_GAMMA_X100;
        return Math.max(55, Math.min(260, v));
    }

    public static int readPhotoSharpenPct(SharedPreferences p) {
        int v = p != null ? p.getInt("photo_sharpen_pct", DEFAULT_PHOTO_SHARPEN_PCT) : DEFAULT_PHOTO_SHARPEN_PCT;
        return Math.max(0, Math.min(100, v));
    }

    public static boolean readPhotoAutoContrast(SharedPreferences p) {
        return p == null || p.getBoolean("photo_auto_contrast", DEFAULT_PHOTO_AUTO_CONTRAST);
    }

    public static BrotherRaster.HalftoneTuning readHalftoneTuning(SharedPreferences p, int overrideGammaX100) {
        int gx = (overrideGammaX100 >= 55 && overrideGammaX100 <= 260)
                ? overrideGammaX100 : readPhotoGammaX100(p);
        return new BrotherRaster.HalftoneTuning(
                gx / 100.0, readPhotoSharpenPct(p), readPhotoAutoContrast(p));
    }

    public static final int DEFAULT_CROP_MODE = BrotherRaster.CROP_HYBRID;
    public static final int DEFAULT_PRINT_SCOPE = BrotherRaster.SCOPE_SMART_AUTO;

    public static int readCropMode(SharedPreferences p) {
        int v = p != null ? p.getInt("crop_mode", DEFAULT_CROP_MODE) : DEFAULT_CROP_MODE;
        return (v >= BrotherRaster.CROP_HYBRID && v <= BrotherRaster.CROP_CLASSIC)
                ? v : DEFAULT_CROP_MODE;
    }

    public static int readPrintScope(SharedPreferences p) {
        int v = p != null ? p.getInt("print_scope", DEFAULT_PRINT_SCOPE) : DEFAULT_PRINT_SCOPE;
        return (v >= BrotherRaster.SCOPE_SMART_AUTO && v <= BrotherRaster.SCOPE_FULL_PAGE)
                ? v : DEFAULT_PRINT_SCOPE;
    }

    public static int readCropMarginMm(SharedPreferences p) {
        int v = p != null ? p.getInt("crop_margin_mm", DEFAULT_CROP_MARGIN_MM) : DEFAULT_CROP_MARGIN_MM;
        return Math.max(0, Math.min(10, v));
    }

    public static int readMaxLenMm(SharedPreferences p) {
        int v = p != null ? p.getInt("max_len_mm", DEFAULT_MAX_LEN_MM) : DEFAULT_MAX_LEN_MM;
        return Math.max(30, Math.min(3000, v));
    }

    public static int readPollIntervalSec(SharedPreferences p) {
        int v = p != null ? p.getInt("poll_interval_sec", DEFAULT_POLL_SEC) : DEFAULT_POLL_SEC;
        return Math.max(2, Math.min(60, v));
    }

    public static long readPollIntervalMs(SharedPreferences p) {
        return readPollIntervalSec(p) * 1000L;
    }

    public static int readNetTimeoutMs(SharedPreferences p) {
        int v = p != null ? p.getInt("net_timeout_ms", DEFAULT_NET_TIMEOUT_MS) : DEFAULT_NET_TIMEOUT_MS;
        return Math.max(500, Math.min(10000, v));
    }

    public static final boolean DEFAULT_PREVIEW_PRINT_SERVICE = true;

    public static boolean readPreviewPrintService(SharedPreferences p) {
        return p == null || p.getBoolean("preview_print_service", DEFAULT_PREVIEW_PRINT_SERVICE);
    }

    public static void resetAdvancedDefaults(SharedPreferences p) {
        if (p == null) return;
        p.edit()
                .putInt("threshold", DEFAULT_THRESHOLD_PCT)
                .putInt("photo_gamma_x100", DEFAULT_PHOTO_GAMMA_X100)
                .putInt("photo_sharpen_pct", DEFAULT_PHOTO_SHARPEN_PCT)
                .putBoolean("photo_auto_contrast", DEFAULT_PHOTO_AUTO_CONTRAST)
                .putInt("crop_margin_mm", DEFAULT_CROP_MARGIN_MM)
                .putInt("crop_mode", DEFAULT_CROP_MODE)
                .putInt("print_scope", DEFAULT_PRINT_SCOPE)
                .putInt("max_len_mm", DEFAULT_MAX_LEN_MM)
                .putBoolean("allow_long", false)
                .putInt("poll_interval_sec", DEFAULT_POLL_SEC)
                .putInt("net_timeout_ms", DEFAULT_NET_TIMEOUT_MS)
                .apply();
    }

    // ---- 1-Tap Reprint Last Label Cache ----

    private static final String LAST_JOB_FILE = "last_print_job.bin";
    private static final int MAX_LAST_JOB_BYTES = 2 * 1024 * 1024;

    public static synchronized void saveLastJob(Context c, PrinterEntry entry,
                                                int labelCount, byte[] stream) {
        if (c == null || entry == null) return;
        saveLastJob(c, entry.id, labelCount + "\u00d7 " + entry.effectiveMediaSummary(), stream);
        prefs(c).edit()
                .putInt("last_job_count", Math.max(1, labelCount))
                .putBoolean("last_job_diecut", entry.effectiveIsDieCut())
                .putInt("last_job_roll_mm", entry.effectiveRollMm())
                .putString("last_job_diecut_id", entry.effectiveDieCutId())
                .putBoolean("last_job_twocolor", entry.effectiveTwoColor())
                .apply();
    }

    /** Formats cached last-job details dynamically in the active system language. */
    public static synchronized String formatLastJobDetails(Context c) {
        if (c == null) return "";
        SharedPreferences p = prefs(c);
        long tMs = p.getLong("last_job_time_ms", 0L);
        String timeStr = tMs > 0
                ? DateFormat.getTimeFormat(c).format(new Date(tMs))
                : "";
        int count = p.getInt("last_job_count", 0);
        if (count > 0) {
            boolean imp = UiHelper.isImperial(c);
            String media;
            if (p.getBoolean("last_job_diecut", false)) {
                int[] dims = BrotherRaster.dieCutDimsMm(
                        BrotherRaster.lookupDieCut(p.getString("last_job_diecut_id", "62x100")));
                media = BrotherRaster.formatAreaMeasure(dims[0], dims[1], imp, true);
            } else if (p.getBoolean("last_job_twocolor", false)) {
                media = c.getString(R.string.media_twocolor_fmt,
                        BrotherRaster.formatMeasure(62, imp, true));
            } else {
                media = c.getString(R.string.media_roll_fmt,
                        BrotherRaster.formatMeasure(p.getInt("last_job_roll_mm", 62), imp, true));
            }
            if (count == 1) {
                return c.getString(R.string.reprint_details_one, media, timeStr);
            }
            return c.getString(R.string.reprint_details_many, count, media, timeStr);
        }
        String fallback = p.getString("last_job_summary", "");
        return timeStr.isEmpty() ? fallback : (fallback + " \u2022 " + timeStr);
    }

    public static synchronized void saveLastJob(Context c, String printerId,
                                                String summary, byte[] stream) {
        if (c == null || stream == null || stream.length == 0 || stream.length > MAX_LAST_JOB_BYTES) {
            return;
        }
        AtomicFile af = new AtomicFile(new File(c.getCacheDir(), LAST_JOB_FILE));
        FileOutputStream out = null;
        try {
            out = af.startWrite();
            out.write(stream);
            af.finishWrite(out);
            out = null;
            prefs(c).edit()
                    .putString("last_job_printer_id", printerId != null ? printerId : "")
                    .putString("last_job_summary", summary != null ? summary : "Last label")
                    .putLong("last_job_time_ms", System.currentTimeMillis())
                    .apply();
        } catch (IOException ignored) {
            if (out != null) af.failWrite(out);
        }
    }

    public static synchronized byte[] loadLastJobStream(Context c) {
        if (c == null) return null;
        AtomicFile af = new AtomicFile(new File(c.getCacheDir(), LAST_JOB_FILE));
        File f = af.getBaseFile();
        if (!f.exists() || f.length() <= 0 || f.length() > MAX_LAST_JOB_BYTES) return null;
        try {
            byte[] data = af.readFully();
            return (data.length > 0 && data.length <= MAX_LAST_JOB_BYTES) ? data : null;
        } catch (IOException e) {
            return null;
        }
    }

    public static synchronized boolean hasLastJob(Context c) {
        if (c == null) return false;
        File f = new File(c.getCacheDir(), LAST_JOB_FILE);
        return f.exists() && f.length() > 0 && f.length() <= MAX_LAST_JOB_BYTES;
    }

    public static synchronized String getLastJobPrinterId(Context c) {
        return prefs(c).getString("last_job_printer_id", "");
    }
}
