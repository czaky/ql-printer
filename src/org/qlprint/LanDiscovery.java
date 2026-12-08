package org.qlprint;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Zero-configuration Brother QL discovery engine combining:
 *   1. Fast mDNS multicast + known-IP unicast (QlMdns)
 *   2. Automatic concurrent /24 subnet sweep on TCP :9100 (~900 ms) verified via
 *      unicast mDNS (:5353) + IPP/HTTP sensor detection (works even across 2.4/5 GHz
 *      Wi-Fi multicast isolation!)
 *   3. Automatic DHCP IP self-healing by stable printer UUID.
 */
public final class LanDiscovery {

    private LanDiscovery() {
    }

    /** A verified Brother QL printer found on the LAN. */
    public static final class FoundPrinter {
        public final String ip;
        public final QlMdns.DiscoveredPrinter mdns;
        public final BrotherRaster.DetectedMedia media;

        public FoundPrinter(String ip, QlMdns.DiscoveredPrinter mdns,
                            BrotherRaster.DetectedMedia media) {
            this.ip = ip;
            this.mdns = mdns;
            this.media = media;
        }
    }

    /**
     * Scans a /24 subnet (e.g. "192.168.1") concurrently on TCP port 9100 and verifies
     * every responsive host via unicast mDNS (:5353) and IPP/HTTP status (:631/:80).
     * Returns only confirmed Brother QL printers.
     */
    public static List<FoundPrinter> scanSubnet(final String subnetPrefix, final int timeoutMs) {
        if (subnetPrefix == null || subnetPrefix.trim().isEmpty()) {
            return Collections.emptyList();
        }
        final String prefix = subnetPrefix.trim();
        final int probeTimeout = Math.max(150, timeoutMs);
        ExecutorService pool = Executors.newFixedThreadPool(85);
        List<FoundPrinter> results = new ArrayList<>();
        try {
            List<Callable<String>> tasks = new ArrayList<>(254);
            for (int i = 1; i <= 254; i++) {
                final String ip = prefix + "." + i;
                tasks.add(new Callable<String>() {
                    @Override
                    public String call() {
                        return QlNet.probe(ip, 9100, probeTimeout) ? ip : null;
                    }
                });
            }
            List<String> openIps = new ArrayList<>();
            try {
                List<Future<String>> futures = pool.invokeAll(
                        tasks, probeTimeout + 1500L, TimeUnit.MILLISECONDS);
                for (Future<String> f : futures) {
                    if (f.isCancelled()) continue;
                    try {
                        String hit = f.get();
                        if (hit != null) openIps.add(hit);
                    } catch (Exception ignored) {
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            for (String ip : openIps) {
                QlMdns.DiscoveredPrinter dp = QlMdns.queryUnicast(ip, 500);
                // Passive read-only verification ONLY (SNMP/IPP/HTTP) — NEVER write bytes to :9100
                // during LAN discovery so non-Brother printers (e.g. HP JetDirect) never print blank pages!
                BrotherRaster.DetectedMedia det = QlNet.detectMediaPassive(ip, 1200, 1200);
                if (dp != null || (det != null && det.model != null)) {
                    results.add(new FoundPrinter(ip, dp, det));
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return results;
    }

    /** Returns unique site-local IPv4 /24 subnet prefixes (e.g. "192.168.1") on active LAN/Wi-Fi interfaces. */
    public static List<String> localSubnets() {
        Set<String> preferred = new LinkedHashSet<>();
        Set<String> others = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                String name = ni.getName() != null ? ni.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("tun") || name.startsWith("rmnet")
                        || name.startsWith("ccmni") || name.startsWith("pdp")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()
                            && a.isSiteLocalAddress()) {
                        String host = a.getHostAddress();
                        int lastDot = host.lastIndexOf('.');
                        if (lastDot > 0) {
                            String prefix = host.substring(0, lastDot);
                            if (name.startsWith("wlan") || name.startsWith("eth")
                                    || name.startsWith("ap")) {
                                preferred.add(prefix);
                            } else {
                                others.add(prefix);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        preferred.addAll(others);
        return new ArrayList<>(preferred);
    }

    private static Future<List<QlMdns.DiscoveredPrinter>> startMdnsTask(
            ExecutorService pool, final Context c, final int timeoutMs,
            final List<String> knownIps) {
        return pool.submit(new Callable<List<QlMdns.DiscoveredPrinter>>() {
            @Override
            public List<QlMdns.DiscoveredPrinter> call() {
                WifiManager.MulticastLock lock = UiHelper.acquireMulticastLock(c);
                try {
                    return QlMdns.discover(timeoutMs, knownIps);
                } finally {
                    UiHelper.releaseMulticastLock(lock);
                }
            }
        });
    }

    private static void collectMdns(Context c, Future<List<QlMdns.DiscoveredPrinter>> fut,
                                    long waitMs) {
        try {
            List<QlMdns.DiscoveredPrinter> list = fut.get(waitMs, TimeUnit.MILLISECONDS);
            if (list != null) {
                for (QlMdns.DiscoveredPrinter dp : list) {
                    PrinterStore.upsertFromMdns(c, dp);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean refreshPrinterSensor(Context c, PrinterStore.PrinterEntry e) {
        if (e == null || !e.hasAnyEndpoint()) return false;
        QlTransport.ProbeResult pr = QlTransport.probeBestLive(c, e, 900);
        PrinterStore.updateSensor(c, e.id, pr.media, pr.reachable, pr.verifiedTransport);
        return pr.reachable;
    }

    private static void syncBluetoothPrinters(Context c, int activeScanMs) {
        List<QlBluetooth.BtPrinterInfo> btList = QlBluetooth.discoverPrinters(c, activeScanMs);
        for (QlBluetooth.BtPrinterInfo bp : btList) {
            PrinterStore.upsertFromBluetooth(c, bp, null);
        }
    }

    private static boolean anyNwbMissingBluetooth(List<PrinterStore.PrinterEntry> list) {
        if (list == null) return false;
        for (PrinterStore.PrinterEntry e : list) {
            if (e != null && e.model != null
                    && e.model.toUpperCase(Locale.US).contains("NWB")
                    && !e.hasBluetooth()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Automatically discovers Brother QL printers and syncs live sensor telemetry into {@link PrinterStore}.
     * On cold start (no saved printers) or {@code forceSubnetSweep}, runs mDNS and the /24 subnet
     * sweep concurrently to cut discovery latency nearly in half.
     * When printers are already saved, runs fast sensor verification (900 ms timeout) in parallel
     * with mDNS and only falls back to a /24 subnet sweep if no saved printer responded online.
     */
    public static List<PrinterStore.PrinterEntry> discoverAndSync(final Context c,
                                                                  boolean forceSubnetSweep) {
        final List<PrinterStore.PrinterEntry> initial = PrinterStore.loadAll(c);
        final List<String> knownIps = PrinterStore.allKnownIps(c);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            if (initial.isEmpty() || forceSubnetSweep) {
                Future<List<QlMdns.DiscoveredPrinter>> mdnsFut = startMdnsTask(pool, c, 650, knownIps);
                Future<List<FoundPrinter>> sweepFut = pool.submit(new Callable<List<FoundPrinter>>() {
                    @Override
                    public List<FoundPrinter> call() {
                        List<FoundPrinter> allFound = new ArrayList<>();
                        for (String prefix : localSubnets()) {
                            allFound.addAll(scanSubnet(prefix, 280));
                        }
                        return allFound;
                    }
                });
                Future<List<QlBluetooth.BtPrinterInfo>> btFut = pool.submit(new Callable<List<QlBluetooth.BtPrinterInfo>>() {
                    @Override
                    public List<QlBluetooth.BtPrinterInfo> call() {
                        return QlBluetooth.discoverPrinters(c, 5500);
                    }
                });
                collectMdns(c, mdnsFut, 1500L);
                try {
                    List<FoundPrinter> found = sweepFut.get(4500L, TimeUnit.MILLISECONDS);
                    if (found != null) saveFoundPrinters(c, found);
                } catch (Exception ignored) {
                }
                try {
                    List<QlBluetooth.BtPrinterInfo> btFound = btFut.get(6500L, TimeUnit.MILLISECONDS);
                    if (btFound != null) {
                        for (QlBluetooth.BtPrinterInfo bp : btFound) {
                            PrinterStore.upsertFromBluetooth(c, bp, null);
                        }
                    }
                } catch (Exception ignored) {
                }
                long freshCutoff = System.currentTimeMillis() - 4000L;
                for (PrinterStore.PrinterEntry e : PrinterStore.loadAll(c)) {
                    if (e.detSource != null && !e.detSource.isEmpty() && e.lastSeenMs >= freshCutoff) {
                        continue;
                    }
                    refreshPrinterSensor(c, e);
                }
                return PrinterStore.loadAll(c);
            }

            syncBluetoothPrinters(c, 0);
            Future<List<QlBluetooth.BtPrinterInfo>> bgBtFut = null;
            if (anyNwbMissingBluetooth(initial) && QlBluetooth.hasAllPermissions(c)
                    && QlBluetooth.isBluetoothEnabled(c)) {
                bgBtFut = pool.submit(new Callable<List<QlBluetooth.BtPrinterInfo>>() {
                    @Override
                    public List<QlBluetooth.BtPrinterInfo> call() {
                        return QlBluetooth.discoverPrinters(c, 5000);
                    }
                });
            }
            Future<List<QlMdns.DiscoveredPrinter>> mdnsFut = startMdnsTask(pool, c, 500, knownIps);
            int onlineCount = 0;
            for (PrinterStore.PrinterEntry e : PrinterStore.loadAll(c)) {
                if (refreshPrinterSensor(c, e)) onlineCount++;
            }
            collectMdns(c, mdnsFut, 1000L);
            if (bgBtFut != null) {
                try {
                    List<QlBluetooth.BtPrinterInfo> btFound = bgBtFut.get(6000L, TimeUnit.MILLISECONDS);
                    if (btFound != null) {
                        for (QlBluetooth.BtPrinterInfo bp : btFound) {
                            PrinterStore.upsertFromBluetooth(c, bp, null);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            if (onlineCount == 0) {
                for (String prefix : localSubnets()) {
                    saveFoundPrinters(c, scanSubnet(prefix, 280));
                }
                syncBluetoothPrinters(c, 3500);
                for (PrinterStore.PrinterEntry e : PrinterStore.loadAll(c)) {
                    if (!e.online) refreshPrinterSensor(c, e);
                }
            }
            return PrinterStore.loadAll(c);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Probes a manually entered IP via unicast mDNS + IPP/HTTP/TCP, saves it, and returns the entry. */
    public static PrinterStore.PrinterEntry addAndVerifyByIp(Context c, String ip, int port) {
        String host = ip != null ? ip.trim() : "";
        if (host.isEmpty()) return null;
        int p = port > 0 ? port : 9100;
        QlMdns.DiscoveredPrinter dp = QlMdns.queryUnicast(host, 1200);
        BrotherRaster.DetectedMedia det = (dp != null && dp.model != null)
                ? QlNet.detectMedia(host, p, dp.model)
                : QlNet.detectMediaPassive(host, 1800, 1800);
        boolean reachable = dp != null || det != null || QlNet.probe(host, p, 900);
        PrinterStore.PrinterEntry saved;
        if (dp != null) {
            saved = PrinterStore.upsertFromMdns(c, dp);
            if (saved != null && p != saved.port) {
                saved.port = p;
                PrinterStore.upsert(c, saved);
            }
        } else {
            saved = upsertPreservingUserPrefs(c, host, p, det);
        }
        return saved != null ? PrinterStore.updateSensor(c, saved.id, det, reachable) : null;
    }

    private static PrinterStore.PrinterEntry upsertPreservingUserPrefs(
            Context c, String host, int port, BrotherRaster.DetectedMedia det) {
        String id = (det != null && det.uuid != null) ? det.uuid : ("manual-" + host);
        PrinterStore.PrinterEntry existing = PrinterStore.getById(c, id);
        if (existing == null) {
            for (PrinterStore.PrinterEntry e : PrinterStore.loadAll(c)) {
                if (host.equals(e.ip)) {
                    existing = e;
                    break;
                }
            }
        }
        PrinterStore.PrinterEntry saved = (existing != null) ? existing : new PrinterStore.PrinterEntry();
        if (existing == null) {
            saved.id = id;
            saved.autoDetect = true;
        }
        saved.ip = host;
        saved.port = port;
        if (det != null && det.model != null) {
            saved.model = det.model;
        } else if (saved.model == null || saved.model.isEmpty()) {
            saved.model = "QL-1110NWB";
        }
        PrinterStore.upsert(c, saved);
        return saved;
    }

    private static void saveFoundPrinters(Context c, List<FoundPrinter> found) {
        for (FoundPrinter fp : found) {
            PrinterStore.PrinterEntry saved;
            if (fp.mdns != null) {
                saved = PrinterStore.upsertFromMdns(c, fp.mdns);
            } else {
                saved = upsertPreservingUserPrefs(c, fp.ip, 9100, fp.media);
            }
            if (saved != null) {
                PrinterStore.updateSensor(c, saved.id, fp.media, true);
            }
        }
    }

    /** Result of pre-flight status verification + automatic DHCP IP self-healing. */
    public static final class PreflightResult {
        public final PrinterStore.PrinterEntry entry;
        public final BrotherRaster.DetectedMedia media;
        public final boolean reachable;

        public PreflightResult(PrinterStore.PrinterEntry entry,
                               BrotherRaster.DetectedMedia media, boolean reachable) {
            this.entry = entry;
            this.media = media;
            this.reachable = reachable;
        }
    }

    /**
     * Queries live printer status before printing, automatically self-healing DHCP IP changes
     * if the printer is unreachable, and persists updated sensor telemetry to {@link PrinterStore}.
     */
    public static PreflightResult preflightAndHeal(Context c, PrinterStore.PrinterEntry initial,
                                                   int timeoutMs) {
        PrinterStore.PrinterEntry cur = initial;
        int tMs = Math.max(500, timeoutMs);
        QlTransport.ProbeResult pr = QlTransport.probeBestLive(c, cur, tMs);
        if (!pr.reachable && cur.hasWifi()) {
            PrinterStore.PrinterEntry healed = healPrinter(c, cur.id);
            String oldIp = cur.ip != null ? cur.ip.trim() : "";
            if (healed != null && healed.hasAnyEndpoint()) {
                cur = healed;
                String newIp = healed.ip != null ? healed.ip.trim() : "";
                if (!newIp.equals(oldIp) || healed.hasBluetooth()) {
                    pr = QlTransport.probeBestLive(c, cur, tMs);
                }
            }
        }
        PrinterStore.PrinterEntry updated = PrinterStore.updateSensor(
                c, cur.id, pr.media, pr.reachable, pr.verifiedTransport);
        return new PreflightResult(updated != null ? updated : cur, pr.media, pr.reachable);
    }

    /**
     * Self-heals a printer whose IP may have changed via DHCP by running a full LAN sweep
     * and returning the updated {@link PrinterStore.PrinterEntry} matched by UUID (or null if absent).
     */
    public static PrinterStore.PrinterEntry healPrinter(Context c, String printerId) {
        discoverAndSync(c, true);
        return PrinterStore.getById(c, printerId);
    }
}
