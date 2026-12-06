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
            List<Future<String>> futures = new ArrayList<>(254);
            for (int i = 1; i <= 254; i++) {
                final String ip = prefix + "." + i;
                futures.add(pool.submit(new Callable<String>() {
                    @Override
                    public String call() {
                        return QlNet.probe(ip, 9100, probeTimeout) ? ip : null;
                    }
                }));
            }
            List<String> openIps = new ArrayList<>();
            for (Future<String> f : futures) {
                try {
                    String hit = f.get(probeTimeout + 1500L, TimeUnit.MILLISECONDS);
                    if (hit != null) openIps.add(hit);
                } catch (Exception ignored) {
                }
            }
            for (String ip : openIps) {
                QlMdns.DiscoveredPrinter dp = QlMdns.queryUnicast(ip, 500);
                BrotherRaster.DetectedMedia det = QlNet.detectMedia(
                        ip, dp != null ? dp.rawPort : 9100,
                        dp != null ? dp.model : null, 1200, 1200);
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
        List<String> out = new ArrayList<>(preferred);
        for (String s : others) {
            if (!preferred.contains(s)) out.add(s);
        }
        return out;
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
        if (e.ip == null || e.ip.trim().isEmpty()) return false;
        BrotherRaster.DetectedMedia det = QlNet.detectMedia(e.ip, e.port, e.model, 900, 900);
        boolean reachable = det != null || QlNet.probe(e.ip, e.port, 500);
        PrinterStore.updateSensor(c, e.id, det, reachable);
        return reachable;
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
        ExecutorService pool = Executors.newFixedThreadPool(2);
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
                collectMdns(c, mdnsFut, 1500L);
                try {
                    List<FoundPrinter> found = sweepFut.get(4500L, TimeUnit.MILLISECONDS);
                    if (found != null) saveFoundPrinters(c, found);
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

            Future<List<QlMdns.DiscoveredPrinter>> mdnsFut = startMdnsTask(pool, c, 500, knownIps);
            int onlineCount = 0;
            for (PrinterStore.PrinterEntry e : initial) {
                if (refreshPrinterSensor(c, e)) onlineCount++;
            }
            collectMdns(c, mdnsFut, 1000L);
            if (onlineCount == 0) {
                for (String prefix : localSubnets()) {
                    saveFoundPrinters(c, scanSubnet(prefix, 280));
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
        int p = port > 0 ? port : 9100;
        QlMdns.DiscoveredPrinter dp = QlMdns.queryUnicast(host, 1200);
        BrotherRaster.DetectedMedia det = QlNet.detectMedia(
                host, p, dp != null ? dp.model : null);
        boolean reachable = dp != null || det != null || QlNet.probe(host, p, 900);
        PrinterStore.PrinterEntry saved;
        if (dp != null) {
            saved = PrinterStore.upsertFromMdns(c, dp);
            if (saved != null && p != saved.port) {
                saved.port = p;
                PrinterStore.upsert(c, saved);
            }
        } else {
            saved = new PrinterStore.PrinterEntry();
            saved.id = (det != null && det.uuid != null) ? det.uuid : ("manual-" + host);
            saved.ip = host;
            saved.port = p;
            saved.model = (det != null && det.model != null) ? det.model : "QL-1110NWB";
            saved.autoDetect = true;
            PrinterStore.upsert(c, saved);
        }
        return saved != null ? PrinterStore.updateSensor(c, saved.id, det, reachable) : null;
    }

    private static void saveFoundPrinters(Context c, List<FoundPrinter> found) {
        for (FoundPrinter fp : found) {
            PrinterStore.PrinterEntry saved;
            if (fp.mdns != null) {
                saved = PrinterStore.upsertFromMdns(c, fp.mdns);
            } else {
                saved = new PrinterStore.PrinterEntry();
                saved.id = (fp.media != null && fp.media.uuid != null)
                        ? fp.media.uuid : ("manual-" + fp.ip);
                saved.ip = fp.ip;
                saved.port = 9100;
                saved.model = (fp.media != null && fp.media.model != null)
                        ? fp.media.model : "QL-1110NWB";
                saved.autoDetect = true;
                PrinterStore.upsert(c, saved);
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
        BrotherRaster.DetectedMedia det = QlNet.detectMedia(cur.ip, cur.port, cur.model, tMs, tMs);
        if (det == null && !QlNet.probe(cur.ip, cur.port, Math.min(700, tMs))) {
            PrinterStore.PrinterEntry healed = healPrinter(c, cur.id);
            if (healed != null && healed.ip != null && !healed.ip.trim().isEmpty()) {
                cur = healed;
                det = QlNet.detectMedia(cur.ip, cur.port, cur.model, tMs, tMs);
            }
        }
        boolean reachable = det != null || QlNet.probe(cur.ip, cur.port, Math.min(700, tMs));
        PrinterStore.PrinterEntry updated = PrinterStore.updateSensor(c, cur.id, det, reachable);
        return new PreflightResult(updated != null ? updated : cur, det, reachable);
    }

    /**
     * Self-heals a printer whose IP may have changed via DHCP by running a full LAN sweep
     * and returning the updated {@link PrinterStore.PrinterEntry} matched by UUID.
     */
    public static PrinterStore.PrinterEntry healPrinter(Context c, String printerId) {
        discoverAndSync(c, true);
        PrinterStore.PrinterEntry healed = PrinterStore.getById(c, printerId);
        return healed != null ? healed : PrinterStore.getDefaultPrinter(c);
    }
}
