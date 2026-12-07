package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight pure-Java mDNS / DNS-SD discovery for Brother QL network printers.
 *
 * Queries {@code _ipp._tcp.local} and {@code _pdl-datastream._tcp.local} on UDP 5353
 * (multicast 224.0.0.251 + optional unicast to known printer IPs) and parses PTR,
 * SRV, TXT, and A records with DNS label-compression support.
 */
public final class QlMdns {

    private static final String MDNS_GROUP = "224.0.0.251";
    private static final int MDNS_PORT = 5353;
    private static final int MAX_NAME_JUMPS = 64;

    private QlMdns() {
    }

    /** A Brother QL printer discovered via mDNS / DNS-SD. */
    public static final class DiscoveredPrinter {
        public final String uuid;
        public final String ip;
        public final int rawPort;
        public final int ippPort;
        public final String hostname;
        public final String model;
        public final String serviceName;
        public final String note;
        public final String adminUrl;

        public DiscoveredPrinter(String uuid, String ip, int rawPort, int ippPort,
                                 String hostname, String model, String serviceName,
                                 String note, String adminUrl) {
            this.uuid = uuid;
            this.ip = ip;
            this.rawPort = rawPort > 0 ? rawPort : 9100;
            this.ippPort = ippPort > 0 ? ippPort : 631;
            this.hostname = hostname != null ? hostname : "";
            this.model = model;
            this.serviceName = serviceName != null ? serviceName : "";
            this.note = note != null ? note : "";
            this.adminUrl = (adminUrl != null && !adminUrl.isEmpty())
                    ? adminUrl : ("http://" + ip + "/");
        }

        /** Merges fields from a second packet for the same printer UUID. */
        DiscoveredPrinter merge(DiscoveredPrinter o) {
            if (o == null) return this;
            String mIp = !isEmpty(this.ip) ? this.ip : o.ip;
            int mRaw = this.rawPort != 9100 ? this.rawPort : o.rawPort;
            int mIpp = this.ippPort != 631 ? this.ippPort : o.ippPort;
            String mHost = !isEmpty(this.hostname) ? this.hostname : o.hostname;
            String mModel = !isEmpty(this.model) ? this.model : o.model;
            String mSvc = !isEmpty(this.serviceName) ? this.serviceName : o.serviceName;
            String mNote = !isEmpty(this.note) ? this.note : o.note;
            String mAdmin = !isEmpty(this.adminUrl) ? this.adminUrl : o.adminUrl;
            return new DiscoveredPrinter(this.uuid, mIp, mRaw, mIpp,
                    mHost, mModel, mSvc, mNote, mAdmin);
        }
    }

    /** Builds a DNS-SD PTR query packet (QU+IN) for _ipp._tcp.local and _pdl-datastream._tcp.local. */
    public static byte[] buildQueryPacket() {
        ByteArrayOutputStream o = new ByteArrayOutputStream(96);
        // Header: ID=0, Flags=0, QDCOUNT=2, ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
        writeBe16(o, 0);
        writeBe16(o, 0);
        writeBe16(o, 2);
        writeBe16(o, 0);
        writeBe16(o, 0);
        writeBe16(o, 0);
        // Question 1: _ipp._tcp.local PTR, QU (0x8001)
        writeDnsName(o, "_ipp._tcp.local");
        writeBe16(o, 12);
        writeBe16(o, 0x8001);
        // Question 2: _pdl-datastream._tcp.local PTR, QU (0x8001)
        writeDnsName(o, "_pdl-datastream._tcp.local");
        writeBe16(o, 12);
        writeBe16(o, 0x8001);
        return o.toByteArray();
    }

    /**
     * Parses a single mDNS/DNS-SD response packet into a {@link DiscoveredPrinter}.
     * Returns null if the packet is malformed or does not advertise a supported Brother QL model.
     */
    public static DiscoveredPrinter parsePacket(byte[] buf, int len, String fallbackIp) {
        if (buf == null || len < 12 || len > buf.length) return null;
        int qdCount = be16(buf, 4);
        int anCount = be16(buf, 6);
        int nsCount = be16(buf, 8);
        int arCount = be16(buf, 10);
        int totalRr = anCount + nsCount + arCount;
        if (totalRr <= 0 || totalRr > 256) return null;

        int[] nextOff = new int[1];
        int off = 12;

        // Skip questions
        for (int i = 0; i < qdCount; i++) {
            if (readName(buf, len, off, nextOff) == null) return null;
            off = nextOff[0];
            if (off + 4 > len) return null;
            off += 4;
        }

        String ptrService = null;
        String hostname = null;
        String ipv4 = null;
        int rawPort = 9100;
        int ippPort = 631;
        String uuid = null;
        String usbMdl = null;
        String ty = null;
        String product = null;
        String note = null;
        String adminUrl = null;

        for (int i = 0; i < totalRr && off < len; i++) {
            String owner = readName(buf, len, off, nextOff);
            if (owner == null) break;
            off = nextOff[0];
            if (off + 10 > len) break;

            int rtype = be16(buf, off);
            int rdlen = be16(buf, off + 8);
            off += 10;
            if (off + rdlen > len) break;
            int rdataStart = off;
            off += rdlen;

            String ownerLower = owner.toLowerCase(Locale.US);

            if (rtype == 12) { // PTR
                String target = readName(buf, len, rdataStart, nextOff);
                if (target != null && ptrService == null) {
                    ptrService = extractServiceInstance(target);
                }
            } else if (rtype == 33 && rdlen >= 6) { // SRV
                int port = be16(buf, rdataStart + 4);
                String target = readName(buf, len, rdataStart + 6, nextOff);
                if (target != null && !target.isEmpty()) {
                    hostname = stripTrailingDot(target);
                }
                if (port > 0) {
                    if (ownerLower.contains("_pdl-datastream")) rawPort = port;
                    else if (ownerLower.contains("_ipp")) ippPort = port;
                }
                if (ptrService == null) {
                    ptrService = extractServiceInstance(owner);
                }
            } else if (rtype == 16) { // TXT
                int p = rdataStart;
                int end = rdataStart + rdlen;
                while (p < end) {
                    int tl = buf[p++] & 0xff;
                    if (p + tl > end) break;
                    String entry = new String(buf, p, tl, StandardCharsets.UTF_8);
                    p += tl;
                    int eq = entry.indexOf('=');
                    if (eq > 0) {
                        String k = entry.substring(0, eq).trim().toLowerCase(Locale.US);
                        String v = entry.substring(eq + 1).trim();
                        if ("uuid".equals(k) && !v.isEmpty()) uuid = v;
                        else if ("usb_mdl".equals(k) && !v.isEmpty()) usbMdl = v;
                        else if ("ty".equals(k) && !v.isEmpty()) ty = v;
                        else if ("product".equals(k) && !v.isEmpty()) product = v;
                        else if ("note".equals(k) && !v.isEmpty()) note = v;
                        else if ("adminurl".equals(k) && !v.isEmpty()) adminUrl = v;
                    }
                    // Handle Brother firmware TXT strings that occasionally embed UUID= or adminurl=
                    if (uuid == null) {
                        String u = extractEmbeddedKey(entry, "UUID=");
                        if (u != null) uuid = u;
                    }
                    if (adminUrl == null) {
                        String a = extractEmbeddedKey(entry, "adminurl=");
                        if (a != null) adminUrl = a;
                    }
                }
            } else if (rtype == 1 && rdlen == 4) { // A (IPv4)
                try {
                    InetAddress ia = InetAddress.getByAddress(Arrays.copyOfRange(buf, rdataStart, rdataStart + 4));
                    if (!ia.isAnyLocalAddress() && !ia.isLoopbackAddress() && !ia.isMulticastAddress()) {
                        ipv4 = ia.getHostAddress();
                    }
                } catch (IOException ignored) {
                }
            }
        }

        String model = BrotherRaster.matchModel(usbMdl);
        if (model == null) model = BrotherRaster.matchModel(ty);
        if (model == null) model = BrotherRaster.matchModel(product);
        if (model == null) model = BrotherRaster.matchModel(ptrService);
        if (model == null) return null; // Not a supported Brother QL printer

        String resolvedIp = !isEmpty(ipv4) ? ipv4 : fallbackIp;
        if (isEmpty(resolvedIp)) return null;

        String resolvedUuid;
        if (!isEmpty(uuid)) {
            resolvedUuid = uuid.toLowerCase(Locale.US);
            if (resolvedUuid.startsWith("urn:uuid:")) {
                resolvedUuid = resolvedUuid.substring("urn:uuid:".length());
            }
        } else if (!isEmpty(hostname)) {
            resolvedUuid = hostname.toLowerCase(Locale.US);
        } else {
            resolvedUuid = "ip-" + resolvedIp;
        }

        String cleanAdmin = (adminUrl != null && adminUrl.startsWith("http"))
                ? adminUrl : ("http://" + resolvedIp + "/");
        String svc = !isEmpty(ty) ? ty : (!isEmpty(ptrService) ? ptrService : ("Brother " + model));
        return new DiscoveredPrinter(resolvedUuid, resolvedIp, rawPort, ippPort,
                hostname, model, svc, note, cleanAdmin);
    }

    /** Sends a unicast mDNS query directly to ip:5353 and parses the reply (or returns null). */
    public static DiscoveredPrinter queryUnicast(String ip, int timeoutMs) {
        if (isEmpty(ip)) return null;
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(Math.max(300, timeoutMs));
            byte[] q = buildQueryPacket();
            InetAddress target = InetAddress.getByName(ip.trim());
            sock.send(new DatagramPacket(q, q.length, target, MDNS_PORT));
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + Math.max(300, timeoutMs);
            DiscoveredPrinter merged = null;
            while (System.currentTimeMillis() < deadline) {
                int rem = (int) Math.max(100, deadline - System.currentTimeMillis());
                sock.setSoTimeout(rem);
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(pkt);
                } catch (SocketTimeoutException e) {
                    break;
                }
                String senderIp = pkt.getAddress() instanceof Inet4Address
                        ? pkt.getAddress().getHostAddress() : ip.trim();
                DiscoveredPrinter dp = parsePacket(pkt.getData(), pkt.getLength(), senderIp);
                if (dp != null) {
                    merged = (merged == null) ? dp : merged.merge(dp);
                    break;
                }
            }
            return merged;
        } catch (IOException e) {
            return null;
        } finally {
            if (sock != null) sock.close();
        }
    }

    /**
     * Discovers Brother QL printers via mDNS multicast (224.0.0.251:5353) plus optional
     * unicast queries to known printer IPs. Deduplicates and merges replies by UUID.
     */
    public static List<DiscoveredPrinter> discover(int timeoutMs, List<String> knownIps) {
        Map<String, DiscoveredPrinter> found = new LinkedHashMap<>();
        DatagramSocket sock = null;
        MulticastSocket msock = null;
        InetAddress group = null;
        InetSocketAddress mcastAddr = null;
        NetworkInterface nif = null;
        boolean joined = false;
        try {
            group = InetAddress.getByName(MDNS_GROUP);
            mcastAddr = new InetSocketAddress(group, MDNS_PORT);
            nif = findSiteLocalIpv4Interface();
            try {
                msock = new MulticastSocket();
                if (nif != null) {
                    try {
                        msock.setNetworkInterface(nif);
                    } catch (IOException ignored) {
                    }
                }
                msock.setTimeToLive(255);
                try {
                    msock.joinGroup(mcastAddr, nif);
                    joined = true;
                } catch (IOException ignored) {
                }
                sock = msock;
            } catch (IOException e) {
                sock = new DatagramSocket();
            }

            byte[] q = buildQueryPacket();
            sendQueries(sock, group, q, knownIps);

            int totalMs = Math.max(500, timeoutMs);
            long start = System.currentTimeMillis();
            long deadline = start + totalMs;
            boolean resent = false;
            byte[] buf = new byte[4096];

            while (System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                if (!resent && now - start >= 250 && deadline - now > 150) {
                    resent = true;
                    sendQueries(sock, group, q, knownIps);
                }
                int waitMs = (int) Math.min(250, Math.max(50, deadline - now));
                sock.setSoTimeout(waitMs);
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(pkt);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String senderIp = (pkt.getAddress() instanceof Inet4Address)
                        ? pkt.getAddress().getHostAddress() : null;
                DiscoveredPrinter dp = parsePacket(pkt.getData(), pkt.getLength(), senderIp);
                if (dp != null) {
                    DiscoveredPrinter prev = found.get(dp.uuid);
                    found.put(dp.uuid, prev == null ? dp : prev.merge(dp));
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (msock != null && joined && mcastAddr != null) {
                try {
                    msock.leaveGroup(mcastAddr, nif);
                } catch (IOException ignored) {
                }
            }
            if (sock != null) sock.close();
        }

        List<DiscoveredPrinter> out = new ArrayList<>(found.values());
        Collections.sort(out, new Comparator<DiscoveredPrinter>() {
            @Override
            public int compare(DiscoveredPrinter a, DiscoveredPrinter b) {
                int c = a.model.compareTo(b.model);
                return c != 0 ? c : a.ip.compareTo(b.ip);
            }
        });
        return out;
    }

    private static void sendQueries(DatagramSocket sock, InetAddress group,
                                    byte[] q, List<String> knownIps) {
        try {
            sock.send(new DatagramPacket(q, q.length, group, MDNS_PORT));
        } catch (IOException ignored) {
        }
        if (knownIps != null) {
            for (String ip : knownIps) {
                if (isEmpty(ip)) continue;
                try {
                    sock.send(new DatagramPacket(q, q.length,
                            InetAddress.getByName(ip.trim()), MDNS_PORT));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static NetworkInterface findSiteLocalIpv4Interface() {
        try {
            NetworkInterface fallback = null;
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint() || !ni.supportsMulticast()) continue;
                String name = ni.getName() != null ? ni.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("tun") || name.startsWith("rmnet")
                        || name.startsWith("ccmni") || name.startsWith("pdp")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()
                            && a.isSiteLocalAddress()) {
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) {
                            return ni;
                        }
                        if (fallback == null) fallback = ni;
                        break;
                    }
                }
            }
            return fallback;
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void writeBe16(ByteArrayOutputStream o, int v) {
        o.write((v >> 8) & 0xff);
        o.write(v & 0xff);
    }

    private static int be16(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    private static void writeDnsName(ByteArrayOutputStream o, String name) {
        String[] parts = name.split("\\.");
        for (String p : parts) {
            byte[] pb = p.getBytes(StandardCharsets.UTF_8);
            o.write(pb.length & 0xff);
            o.write(pb, 0, pb.length);
        }
        o.write(0);
    }

    /** Reads a DNS domain name with compression pointer support and jump-limit protection. */
    private static String readName(byte[] buf, int len, int startOff, int[] nextOff) {
        StringBuilder sb = new StringBuilder();
        int off = startOff;
        boolean jumped = false;
        int endOff = startOff;
        int jumps = 0;

        while (off < len) {
            int l = buf[off] & 0xff;
            if (l == 0) {
                if (!jumped) endOff = off + 1;
                nextOff[0] = endOff;
                return sb.toString();
            }
            if ((l & 0xC0) == 0xC0) {
                if (off + 1 >= len) return null;
                if (++jumps > MAX_NAME_JUMPS) return null;
                if (!jumped) endOff = off + 2;
                int ptr = ((l & 0x3F) << 8) | (buf[off + 1] & 0xff);
                if (ptr >= len) return null;
                off = ptr;
                jumped = true;
            } else if ((l & 0xC0) != 0) {
                return null; // Invalid label bits
            } else {
                off++;
                if (off + l > len) return null;
                if (sb.length() > 0) sb.append('.');
                sb.append(new String(buf, off, l, StandardCharsets.UTF_8));
                off += l;
            }
        }
        return null;
    }

    private static String extractServiceInstance(String fqdn) {
        if (fqdn == null) return null;
        int idx = fqdn.indexOf("._");
        return idx > 0 ? fqdn.substring(0, idx) : stripTrailingDot(fqdn);
    }

    private static String stripTrailingDot(String s) {
        return (s != null && s.endsWith(".")) ? s.substring(0, s.length() - 1) : s;
    }

    private static String extractEmbeddedKey(String entry, String prefix) {
        int idx = entry.indexOf(prefix);
        if (idx < 0) return null;
        String val = entry.substring(idx + prefix.length()).trim();
        return val.isEmpty() ? null : val;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
