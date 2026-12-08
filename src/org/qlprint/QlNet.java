package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Network helpers: send print data, query printer status (IPP/HTTP/TCP-9100), and probe ports. */
public final class QlNet {

    private static final int MAX_HTTP_BYTES = 65536;
    private static final AtomicInteger SNMP_REQ_ID = new AtomicInteger(100);

    private QlNet() {
    }

    /**
     * Sends the print stream to the printer (raw TCP port, default 9100).
     *
     * @return null on success, or a readable error message.
     */
    public static String send(String ip, int port, byte[] payload) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), 10000);
            s.setSoTimeout(8000);
            OutputStream o = s.getOutputStream();
            o.write(payload);
            o.flush();
            try {
                s.shutdownOutput();
            } catch (IOException ignored) {
            }
            byte[] buf = new byte[32];
            boolean gotStatus = false;
            try {
                new DataInputStream(s.getInputStream()).readFully(buf);
                gotStatus = true;
            } catch (EOFException ignored) {
            } catch (IOException ignored) {
            }
            if (gotStatus && BrotherRaster.isValidStatus(buf)) {
                int code = BrotherRaster.statusIssueCode(buf);
                if (BrotherRaster.issueForCode(code).isErrorOrWarning()) {
                    String err = BrotherRaster.statusErrors(buf);
                    if (err != null) return "Printer reports: " + err;
                }
            }
            return null;
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Queries printer status (ESC i S over raw TCP) with explicit connect and read timeouts.
     * Returns the 32-byte response or null on timeout/error.
     */
    public static byte[] queryStatus(String ip, int port, String model,
                                     int connectTimeoutMs, int readTimeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), connectTimeoutMs);
            s.setSoTimeout(readTimeoutMs);
            OutputStream o = s.getOutputStream();
            o.write(BrotherRaster.statusRequestPacket(model));
            o.flush();
            byte[] buf = new byte[32];
            try {
                new DataInputStream(s.getInputStream()).readFully(buf);
            } catch (EOFException e) {
                return null;
            }
            return BrotherRaster.isValidStatus(buf) ? buf : null;
        } catch (IOException e) {
            return null;
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Result of probing key Brother QL network ports for diagnostics. */
    public static final class PortHealth {
        public final int rawPort;
        public final boolean snmpOpen;
        public final boolean rawOpen;
        public final boolean ippOpen;
        public final boolean httpOpen;

        public PortHealth(int rawPort, boolean snmpOpen, boolean rawOpen,
                          boolean ippOpen, boolean httpOpen) {
            this.rawPort = rawPort;
            this.snmpOpen = snmpOpen;
            this.rawOpen = rawOpen;
            this.ippOpen = ippOpen;
            this.httpOpen = httpOpen;
        }
    }

    /** Probes SNMP (:161), IPP (:631), HTTP (:80), and Raw TCP (rawPort) reachability. */
    public static PortHealth checkPorts(String ip, int rawPort, int timeoutMs) {
        int rp = rawPort > 0 ? rawPort : 9100;
        if (ip == null || ip.trim().isEmpty()) {
            return new PortHealth(rp, false, false, false, false);
        }
        String host = ip.trim();
        boolean snmp = querySnmpStatus(host, 161, Math.min(450, timeoutMs)) != null;
        boolean raw = probe(host, rp, timeoutMs);
        boolean ipp = probe(host, 631, timeoutMs);
        boolean http = probe(host, 80, timeoutMs);
        return new PortHealth(rp, snmp, raw, ipp, http);
    }

    /** Queries loaded media and printer state via IPP Get-Printer-Attributes (default port 631). */
    public static BrotherRaster.DetectedMedia queryIppStatus(String ip, int ippPort,
                                                             int connectMs, int readMs) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http", ip, ippPort, "/ipp/print");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/ipp");
            byte[] req = BrotherRaster.ippStatusRequest("ipp://" + ip + ":" + ippPort + "/ipp/print");
            conn.setFixedLengthStreamingMode(req.length);
            OutputStream o = conn.getOutputStream();
            o.write(req);
            o.flush();
            o.close();
            if (conn.getResponseCode() != 200) return null;
            byte[] resp = readAllLimited(conn.getInputStream(), MAX_HTTP_BYTES);
            BrotherRaster.DetectedMedia d = BrotherRaster.parseIppStatus(resp);
            return d != null ? d.withLatency(System.currentTimeMillis() - t0) : null;
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Fetches the HTTP status page HTML (returns null on error or non-200). */
    private static String fetchHttpStatusHtml(String ip, int httpPort,
                                              int connectMs, int readMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http", ip, httpPort, "/");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            if (conn.getResponseCode() != 200) return null;
            byte[] resp = readAllLimited(conn.getInputStream(), MAX_HTTP_BYTES);
            return new String(resp, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Queries loaded media and printer model from the Brother web interface (default port 80). */
    public static BrotherRaster.DetectedMedia queryHttpStatus(String ip, int httpPort,
                                                              int connectMs, int readMs) {
        long t0 = System.currentTimeMillis();
        String html = fetchHttpStatusHtml(ip, httpPort, connectMs, readMs);
        if (html == null) return null;
        BrotherRaster.DetectedMedia d = BrotherRaster.parseHttpStatus(html);
        return d != null ? d.withLatency(System.currentTimeMillis() - t0) : null;
    }

    /**
     * Queries the 32-byte Brother QL hardware status frame via a single UDP SNMPv1 GET
     * (OID 1.3.6.1.4.1.2435.3.3.9.1.6.1.0, port 161). Works in ~3 ms even when TCP :9100
     * is wedged in an active error state or P-touch Template mode.
     */
    public static BrotherRaster.DetectedMedia querySnmpStatus(String ip, int snmpPort, int timeoutMs) {
        if (ip == null || ip.trim().isEmpty()) return null;
        long t0 = System.currentTimeMillis();
        DatagramSocket sock = null;
        try {
            InetAddress addr = InetAddress.getByName(ip.trim());
            sock = new DatagramSocket();
            sock.connect(addr, snmpPort);
            int perTryMs = Math.max(200, Math.min(1000, timeoutMs / 2));
            sock.setSoTimeout(perTryMs);
            byte[] buf = new byte[512];
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    int reqId = SNMP_REQ_ID.incrementAndGet() & 0x7fffffff;
                    byte[] req = BrotherRaster.snmpStatusRequestPacket(reqId);
                    sock.send(new DatagramPacket(req, req.length));
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    sock.receive(resp);
                    byte[] data = Arrays.copyOf(buf, resp.getLength());
                    BrotherRaster.DetectedMedia d = BrotherRaster.parseSnmpStatusResponse(data);
                    if (d != null) return d.withLatency(System.currentTimeMillis() - t0);
                } catch (SocketTimeoutException retryable) {
                    if (attempt == 1) return null;
                } catch (IOException fatal) {
                    return null;
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        } finally {
            if (sock != null) sock.close();
        }
    }

    /**
     * Passive, 100% read-only Brother QL detection & telemetry (SNMP :161, IPP :631, HTTP :80).
     * NEVER connects to or writes any bytes to Raw TCP :9100, so non-Brother printers (such as
     * HP JetDirect LaserJets) on the same LAN can NEVER print blank/garbage pages during discovery.
     */
    public static BrotherRaster.DetectedMedia detectMediaPassive(String ip,
                                                                 int connectMs, int readMs) {
        return detectMediaInternal(ip, 0, null, connectMs, readMs, false);
    }

    /** Detects loaded media with default timeouts: fused IPP+SNMP -> HTTP -> verified Raw TCP. */
    public static BrotherRaster.DetectedMedia detectMedia(String ip, int rawPort, String model) {
        return detectMedia(ip, rawPort, model, 2000, 2000);
    }

    /**
     * Detects loaded media and authoritative hardware error status across all Brother QL models:
     *   1. Fast UDP SNMP (:161) 32-byte hardware status + IPP (:631) rich telemetry, merged cleanly
     *   2. HTTP (:80) status page fallback / enrichment when SNMP is unavailable during an IPP error
     *   3. Raw TCP ESC i S on {@code rawPort} fallback ONLY when {@code model} is an already-verified
     *      Brother QL model AND neither HTTP nor IPP identified a non-Brother device at this IP.
     */
    public static BrotherRaster.DetectedMedia detectMedia(String ip, int rawPort, String model,
                                                          int connectMs, int readMs) {
        return detectMediaInternal(ip, rawPort, model, connectMs, readMs, true);
    }

    private static BrotherRaster.DetectedMedia detectMediaInternal(String ip, int rawPort, String model,
                                                                   int connectMs, int readMs,
                                                                   boolean allowVerifiedRawFallback) {
        if (ip == null || ip.trim().isEmpty()) return null;
        String host = ip.trim();
        BrotherRaster.DetectedMedia snmp = querySnmpStatus(host, 161, Math.min(600, connectMs));
        BrotherRaster.DetectedMedia ipp = queryIppStatus(host, 631, connectMs, readMs);
        boolean ippProvedNonBrother = false;
        if (ipp != null && ipp.model == null && snmp == null) {
            ippProvedNonBrother = true;
            ipp = null;
        }
        if (ipp != null && snmp != null) {
            return BrotherRaster.mergeDetectedMedia(ipp, snmp);
        }
        if (ipp != null) {
            if (ipp.error == null && ipp.printerState != 5) return ipp;
            BrotherRaster.DetectedMedia http = queryHttpStatus(host, 80, connectMs, readMs);
            return http != null ? BrotherRaster.mergeDetectedMedia(ipp, http) : ipp;
        }
        if (snmp != null) {
            if (snmp.model == null) {
                BrotherRaster.DetectedMedia http = queryHttpStatus(host, 80, connectMs, readMs);
                if (http != null) return BrotherRaster.mergeDetectedMedia(http, snmp);
            }
            return snmp;
        }
        long httpT0 = System.currentTimeMillis();
        String httpHtml = fetchHttpStatusHtml(host, 80, connectMs, readMs);
        boolean httpProvedNonBrother = false;
        if (httpHtml != null) {
            BrotherRaster.DetectedMedia http = BrotherRaster.parseHttpStatus(httpHtml);
            if (http != null) return http.withLatency(System.currentTimeMillis() - httpT0);
            if (!httpHtml.trim().isEmpty()) httpProvedNonBrother = true;
        }
        if (!allowVerifiedRawFallback || rawPort <= 0
                || httpProvedNonBrother || ippProvedNonBrother
                || model == null || BrotherRaster.matchModel(model) == null) {
            return null;
        }
        long t0 = System.currentTimeMillis();
        BrotherRaster.DetectedMedia raw =
                BrotherRaster.parseStatus(queryStatus(host, rawPort, model, connectMs, readMs));
        return raw != null ? raw.withLatency(System.currentTimeMillis() - t0) : null;
    }

    private static byte[] readAllLimited(InputStream in, int maxBytes) throws IOException {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int r;
            while (total < maxBytes
                    && (r = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                o.write(buf, 0, r);
                total += r;
            }
            return o.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Checks whether a service is listening on host:port (used for LAN discovery). */
    public static boolean probe(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
