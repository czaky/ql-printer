package org.qlprint;

import android.content.Context;

/**
 * Unified multi-transport coordinator (Wi-Fi > Classic Bluetooth).
 * Dynamically probes configured endpoints on a single deduplicated {@link PrinterStore.PrinterEntry},
 * selects the fastest transport that verifiably responds right now, and performs
 * automatic send-time failover if the primary link drops mid-print.
 */
public final class QlTransport {

    private QlTransport() {}

    public static final class ProbeResult {
        public final int verifiedTransport;
        public final BrotherRaster.DetectedMedia media;
        public final boolean reachable;

        public ProbeResult(int verifiedTransport, BrotherRaster.DetectedMedia media, boolean reachable) {
            this.verifiedTransport = verifiedTransport;
            this.media = media;
            this.reachable = reachable;
        }
    }

    /**
     * Probes configured endpoints in strict priority order (Wi-Fi > Bluetooth)
     * and returns the first transport that verifiably responds right now.
     */
    public static ProbeResult probeBestLive(Context ctx, PrinterStore.PrinterEntry entry, int timeoutMs) {
        if (entry == null) return new ProbeResult(BrotherRaster.TRANSPORT_NONE, null, false);
        int tMs = Math.max(500, timeoutMs);

        // 1. Wi-Fi LAN (IPP + SNMP + HTTP + TCP :9100)
        boolean wifiOk = false;
        BrotherRaster.DetectedMedia wifiDet = null;
        if (entry.hasWifi()) {
            wifiDet = QlNet.detectMedia(entry.ip, entry.port, entry.model, tMs, tMs);
            wifiOk = wifiDet != null || QlNet.probe(entry.ip, entry.port, Math.min(700, tMs));
            if (wifiOk) {
                entry.activeTransport = BrotherRaster.pickBestVerifiedTransport(true, false);
                return new ProbeResult(BrotherRaster.TRANSPORT_WIFI, wifiDet, true);
            }
        }

        // 2. Classic Bluetooth RFCOMM SPP fallback (or primary for BT-only printers)
        boolean btOk = false;
        BrotherRaster.DetectedMedia btDet = null;
        if (entry.hasBluetooth()) {
            btDet = QlBluetooth.queryStatus(ctx, entry.btAddress, entry.model, Math.max(1200, tMs));
            btOk = btDet != null;
            if (btOk) {
                entry.activeTransport = BrotherRaster.pickBestVerifiedTransport(false, true);
                return new ProbeResult(BrotherRaster.TRANSPORT_BT, btDet, true);
            }
        }

        entry.activeTransport = BrotherRaster.pickBestVerifiedTransport(wifiOk, btOk);
        return new ProbeResult(BrotherRaster.TRANSPORT_NONE, null, false);
    }

    /**
     * Passive live probe (SNMP :161 + IPP :631 + HTTP :80 on Wi-Fi, NEVER writing ESC @ / ESC i S
     * to raw TCP :9100) so polling a printer with a buffered job never resets its RAM spooler.
     */
    public static ProbeResult probePassiveLive(Context ctx, PrinterStore.PrinterEntry entry, int timeoutMs) {
        if (entry == null) return new ProbeResult(BrotherRaster.TRANSPORT_NONE, null, false);
        int tMs = Math.max(400, timeoutMs);

        if (entry.hasWifi()) {
            BrotherRaster.DetectedMedia wifiDet = QlNet.detectMediaPassive(entry.ip, tMs, tMs);
            boolean wifiOk = wifiDet != null || QlNet.probe(entry.ip, entry.port, Math.min(700, tMs));
            if (wifiOk) {
                entry.activeTransport = BrotherRaster.pickBestVerifiedTransport(true, false);
                return new ProbeResult(BrotherRaster.TRANSPORT_WIFI, wifiDet, true);
            }
        }

        if (entry.hasBluetooth()) {
            BrotherRaster.DetectedMedia btDet =
                    QlBluetooth.queryStatus(ctx, entry.btAddress, entry.model, Math.max(1200, tMs));
            if (btDet != null) {
                entry.activeTransport = BrotherRaster.pickBestVerifiedTransport(false, true);
                return new ProbeResult(BrotherRaster.TRANSPORT_BT, btDet, true);
            }
        }

        entry.activeTransport = BrotherRaster.TRANSPORT_NONE;
        return new ProbeResult(BrotherRaster.TRANSPORT_NONE, null, false);
    }

    /** True when an error string indicates the job was delivered and paused on a printer hardware fault. */
    public static boolean isPrinterHardwareFaultError(String err) {
        return err != null && err.startsWith("Printer reports:");
    }

    static String describeDetectedFault(BrotherRaster.DetectedMedia det) {
        if (det == null) return "Printer error";
        if (det.error != null && !det.error.trim().isEmpty()) return det.error.trim();
        switch (det.issueCode) {
            case BrotherRaster.ISSUE_FEED_ERROR:
                return "Media cannot be fed";
            case BrotherRaster.ISSUE_NO_MEDIA:
                return "No media loaded";
            case BrotherRaster.ISSUE_END_OF_MEDIA:
                return "End of media";
            case BrotherRaster.ISSUE_CUTTER_JAM:
                return "Tape cutter jam";
            case BrotherRaster.ISSUE_COVER_OPEN:
                return "Cover open";
            case BrotherRaster.ISSUE_COOLING:
                return "Cooling down";
            case BrotherRaster.ISSUE_SIZE_MISMATCH:
                return "Wrong media loaded (replace media)";
            default:
                if (det.mediaType == 0x00) return "No media loaded";
                return "Printer error";
        }
    }

    static boolean hasDetectedFault(BrotherRaster.DetectedMedia det) {
        if (det == null) return false;
        return det.error != null
                || det.printerState == 5
                || det.mediaType == 0x00
                || BrotherRaster.issueForCode(det.issueCode).isErrorOrWarning();
    }

    /**
     * Passively polls SNMP (:161) / IPP (:631) / HTTP (:80) after a Wi-Fi raw TCP :9100 send
     * (never writing to :9100) to confirm the printer accepted the job and is cleanly printing
     * (~2.4 s into active feed) or finished cleanly, surfacing Feed/Media/Cutter faults immediately.
     */
    private static String verifyWifiPrintProgress(Context ctx, PrinterStore.PrinterEntry entry) {
        if (entry == null || !entry.hasWifi()) return null;
        final long startMs = System.currentTimeMillis();
        long printingSeenAtMs = -1L;
        int nullPolls = 0;
        int idlePolls = 0;

        try {
            Thread.sleep(280);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }

        while (System.currentTimeMillis() - startMs < 5000L) {
            BrotherRaster.DetectedMedia det = QlNet.detectMediaPassive(entry.ip, 650, 650);
            long now = System.currentTimeMillis();
            if (det == null) {
                nullPolls++;
                if (nullPolls >= 2) return null;
            } else {
                nullPolls = 0;
                if (hasDetectedFault(det)) {
                    PrinterStore.updateSensor(ctx, entry.id, det, true, BrotherRaster.TRANSPORT_WIFI);
                    return "Printer reports: " + describeDetectedFault(det);
                }
                boolean isPrinting = det.issueCode == BrotherRaster.ISSUE_PRINTING
                        || det.printerState == 4
                        || det.queuedJobs > 0;
                if (isPrinting) {
                    idlePolls = 0;
                    if (printingSeenAtMs < 0L) {
                        printingSeenAtMs = now;
                        PrinterStore.updateSensor(ctx, entry.id, det, true, BrotherRaster.TRANSPORT_WIFI);
                    } else if (now - printingSeenAtMs >= 2400L) {
                        PrinterStore.updateSensor(ctx, entry.id, det, true, BrotherRaster.TRANSPORT_WIFI);
                        return null;
                    }
                } else if (printingSeenAtMs >= 0L) {
                    // Transitioned PRINTING -> IDLE: brief post-cut confirmation poll to catch cutter jam
                    try {
                        Thread.sleep(280);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        PrinterStore.updateSensor(ctx, entry.id, det, true, BrotherRaster.TRANSPORT_WIFI);
                        return null;
                    }
                    BrotherRaster.DetectedMedia finalDet = QlNet.detectMediaPassive(entry.ip, 650, 650);
                    BrotherRaster.DetectedMedia reportDet = finalDet != null ? finalDet : det;
                    PrinterStore.updateSensor(ctx, entry.id, reportDet, true, BrotherRaster.TRANSPORT_WIFI);
                    if (hasDetectedFault(reportDet)) {
                        return "Printer reports: " + describeDetectedFault(reportDet);
                    }
                    return null;
                } else {
                    idlePolls++;
                    if (idlePolls >= 5) {
                        PrinterStore.updateSensor(ctx, entry.id, det, true, BrotherRaster.TRANSPORT_WIFI);
                        return null;
                    }
                }
            }
            try {
                Thread.sleep(320);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * Sends an encoded raster job over the best live verified transport (Wi-Fi > Bluetooth)
     * with automatic failover to Bluetooth if Wi-Fi fails, and verifies print acceptance/progress.
     */
    public static String sendWithFailover(Context ctx, PrinterStore.PrinterEntry entry,
                                          byte[] stream, int timeoutMs) {
        if (entry == null || !entry.hasAnyEndpoint()) return "No printer endpoint configured";
        String lastErr = null;

        boolean preferBtFirst = (entry.activeTransport == BrotherRaster.TRANSPORT_BT && !entry.hasWifi());
        if (!preferBtFirst && entry.hasWifi()) {
            try {
                String err = QlNet.send(entry.ip, entry.port, stream);
                if (err == null) {
                    entry.activeTransport = BrotherRaster.TRANSPORT_WIFI;
                    PrinterStore.upsert(ctx, entry);
                    return verifyWifiPrintProgress(ctx, entry);
                }
                if (err.startsWith("Printer reports:")) {
                    return err;
                }
                lastErr = err;
            } catch (java.io.IOException ioe) {
                lastErr = ioe.getMessage() != null ? ioe.getMessage() : "Wi-Fi send failed";
            }
        }

        if (entry.hasBluetooth()) {
            String err = QlBluetooth.send(ctx, entry, entry.btAddress, stream);
            if (err == null) {
                entry.activeTransport = BrotherRaster.TRANSPORT_BT;
                PrinterStore.upsert(ctx, entry);
                return null;
            }
            lastErr = err;
        }

        return lastErr != null ? lastErr : "Printer unreachable on all transports";
    }
}
