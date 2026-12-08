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
     * Sends an encoded raster job over the best live verified transport (Wi-Fi > Bluetooth)
     * with automatic failover to Bluetooth if Wi-Fi fails.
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
                    return null;
                }
                lastErr = err;
            } catch (java.io.IOException ioe) {
                lastErr = ioe.getMessage() != null ? ioe.getMessage() : "Wi-Fi send failed";
            }
        }

        if (entry.hasBluetooth()) {
            String err = QlBluetooth.send(ctx, entry.btAddress, stream);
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
