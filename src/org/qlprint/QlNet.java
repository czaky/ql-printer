package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Network helpers: send print data, query printer status (IPP/HTTP/TCP-9100), and probe ports. */
public final class QlNet {

    private static final int MAX_HTTP_BYTES = 65536;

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
            int off = 0;
            try {
                InputStream in = s.getInputStream();
                while (off < 32) {
                    int r = in.read(buf, off, 32 - off);
                    if (r < 0) break;
                    off += r;
                }
            } catch (IOException ignored) {
            }
            if (off == 32 && BrotherRaster.isValidStatus(buf)) {
                String err = BrotherRaster.statusErrors(buf);
                if (err != null) return "Printer reports: " + err;
            }
            return null;
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Queries printer status (ESC i S over raw TCP) using default timeouts. */
    public static byte[] queryStatus(String ip, int port) {
        return queryStatus(ip, port, null, 4000, 2500);
    }

    /** Queries printer status (ESC i S over raw TCP) with model-specific preamble. */
    public static byte[] queryStatus(String ip, int port, String model) {
        return queryStatus(ip, port, model, 4000, 2500);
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
            int off = 0;
            InputStream in = s.getInputStream();
            while (off < 32) {
                int r = in.read(buf, off, 32 - off);
                if (r < 0) break;
                off += r;
            }
            return (off == 32 && BrotherRaster.isValidStatus(buf)) ? buf : null;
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
        public final boolean rawOpen;
        public final boolean ippOpen;
        public final boolean httpOpen;

        public PortHealth(int rawPort, boolean rawOpen, boolean ippOpen, boolean httpOpen) {
            this.rawPort = rawPort;
            this.rawOpen = rawOpen;
            this.ippOpen = ippOpen;
            this.httpOpen = httpOpen;
        }
    }

    /** Probes Raw TCP (rawPort), IPP (:631), and HTTP (:80) reachability. */
    public static PortHealth checkPorts(String ip, int rawPort, int timeoutMs) {
        if (ip == null || ip.trim().isEmpty()) {
            return new PortHealth(rawPort, false, false, false);
        }
        String host = ip.trim();
        boolean raw = probe(host, rawPort > 0 ? rawPort : 9100, timeoutMs);
        boolean ipp = probe(host, 631, timeoutMs);
        boolean http = probe(host, 80, timeoutMs);
        return new PortHealth(rawPort > 0 ? rawPort : 9100, raw, ipp, http);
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

    /** Queries loaded media and printer model from the Brother web interface (default port 80). */
    public static BrotherRaster.DetectedMedia queryHttpStatus(String ip, int httpPort,
                                                              int connectMs, int readMs) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http", ip, httpPort, "/");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            if (conn.getResponseCode() != 200) return null;
            byte[] resp = readAllLimited(conn.getInputStream(), MAX_HTTP_BYTES);
            BrotherRaster.DetectedMedia d =
                    BrotherRaster.parseHttpStatus(new String(resp, StandardCharsets.UTF_8));
            return d != null ? d.withLatency(System.currentTimeMillis() - t0) : null;
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Detects loaded media with default timeouts: IPP (:631) -> HTTP (:80) -> Raw TCP (rawPort). */
    public static BrotherRaster.DetectedMedia detectMedia(String ip, int rawPort, String model) {
        return detectMedia(ip, rawPort, model, 3000, 2500);
    }

    /**
     * Detects loaded media using a triple fallback:
     *   1. IPP Get-Printer-Attributes on port 631
     *   2. Embedded HTTP status page on port 80
     *   3. Raw TCP ESC i S on {@code rawPort}
     */
    public static BrotherRaster.DetectedMedia detectMedia(String ip, int rawPort, String model,
                                                          int connectMs, int readMs) {
        if (ip == null || ip.trim().isEmpty()) return null;
        String host = ip.trim();
        BrotherRaster.DetectedMedia d = queryIppStatus(host, 631, connectMs, readMs);
        if (d != null) return d;
        d = queryHttpStatus(host, 80, connectMs, readMs);
        if (d != null) return d;
        long t0 = System.currentTimeMillis();
        d = BrotherRaster.parseStatus(queryStatus(host, rawPort, model, connectMs, readMs));
        return d != null ? d.withLatency(System.currentTimeMillis() - t0) : null;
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

    /** Decodes error bits from status bytes (null = no error). */
    public static String statusErrors(byte[] st) {
        return BrotherRaster.statusErrors(st);
    }

    /** Media type from status: 0x00 = none, 0x0A = continuous roll, 0x0B = die-cut, -1 = unknown. */
    public static int statusMediaType(byte[] st) {
        return BrotherRaster.isValidStatus(st) ? (st[11] & 0xff) : -1;
    }

    /** Media width in mm from status (-1 = unknown). */
    public static int statusMediaWidthMm(byte[] st) {
        return BrotherRaster.isValidStatus(st) ? (st[10] & 0xff) : -1;
    }

    /** Media length in mm from status (-1 = unknown; 0 for continuous rolls). */
    public static int statusMediaLengthMm(byte[] st) {
        return BrotherRaster.isValidStatus(st) ? (st[17] & 0xff) : -1;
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
