import org.qlprint.QlMdns;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Unit tests for pure-Java mDNS/DNS-SD query building and response parsing. */
public class TestMdns {
    static int fails = 0;

    static void check(String name, boolean cond) {
        System.out.println((cond ? "OK   " : "FAIL ") + name);
        if (!cond) fails++;
    }

    static void put16(ByteArrayOutputStream o, int v) {
        o.write((v >> 8) & 0xff);
        o.write(v & 0xff);
    }

    static void put32(ByteArrayOutputStream o, int v) {
        o.write((v >> 24) & 0xff);
        o.write((v >> 16) & 0xff);
        o.write((v >> 8) & 0xff);
        o.write(v & 0xff);
    }

    static void putName(ByteArrayOutputStream o, String name) {
        for (String p : name.split("\\.")) {
            byte[] b = p.getBytes(StandardCharsets.UTF_8);
            o.write(b.length);
            o.write(b, 0, b.length);
        }
        o.write(0);
    }

    static byte[] buildSyntheticReply(String serviceType, String instance, String host,
                                      int port, String[] txts, byte[] ipv4) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        put16(o, 0); put16(o, 0x8400); // response flags
        put16(o, 0); // qd
        put16(o, 1); // an (PTR)
        put16(o, 0); // ns
        put16(o, ipv4 != null ? 3 : 2); // ar (SRV, TXT, A)

        int svcTypeOff = o.size();
        putName(o, serviceType);
        put16(o, 12); put16(o, 1); put32(o, 120); // PTR
        ByteArrayOutputStream ptrData = new ByteArrayOutputStream();
        byte[] instBytes = instance.getBytes(StandardCharsets.UTF_8);
        ptrData.write(instBytes.length);
        ptrData.write(instBytes, 0, instBytes.length);
        // Compression pointer back to serviceType
        ptrData.write(0xC0 | ((svcTypeOff >> 8) & 0x3F));
        ptrData.write(svcTypeOff & 0xFF);
        int instFullOff = o.size() + 2;
        put16(o, ptrData.size());
        byte[] pd = ptrData.toByteArray();
        o.write(pd, 0, pd.length);

        // SRV (using compression pointer to instance.serviceType)
        o.write(0xC0 | ((instFullOff >> 8) & 0x3F));
        o.write(instFullOff & 0xFF);
        put16(o, 33); put16(o, 1); put32(o, 120);
        ByteArrayOutputStream srvData = new ByteArrayOutputStream();
        put16(srvData, 0); put16(srvData, 0); put16(srvData, port);
        putName(srvData, host);
        put16(o, srvData.size());
        byte[] sd = srvData.toByteArray();
        o.write(sd, 0, sd.length);

        // TXT
        o.write(0xC0 | ((instFullOff >> 8) & 0x3F));
        o.write(instFullOff & 0xFF);
        put16(o, 16); put16(o, 1); put32(o, 120);
        ByteArrayOutputStream txtData = new ByteArrayOutputStream();
        for (String t : txts) {
            byte[] tb = t.getBytes(StandardCharsets.UTF_8);
            txtData.write(tb.length);
            txtData.write(tb, 0, tb.length);
        }
        put16(o, txtData.size());
        byte[] td = txtData.toByteArray();
        o.write(td, 0, td.length);

        // A
        if (ipv4 != null) {
            putName(o, host);
            put16(o, 1); put16(o, 1); put32(o, 120);
            put16(o, 4);
            o.write(ipv4, 0, 4);
        }
        return o.toByteArray();
    }

    public static void main(String[] args) {
        byte[] q = QlMdns.buildQueryPacket();
        check("buildQueryPacket non-empty & qdcount=2",
                q != null && q.length > 30 && q[4] == 0 && q[5] == 2);

        byte[] qlPkt = buildSyntheticReply(
                "_pdl-datastream._tcp.local",
                "Brother QL-1110NWB",
                "BRW0468742EE10D.local",
                9100,
                new String[]{
                        "txtvers=1",
                        "ty=Brother QL-1110NWB",
                        "usb_MDL=QL-1110NWB",
                        "note=Shipping Desk",
                        "TBCP=T)UUID=e3248000-80ce-11db-8000-94ddf8a990d6",
                        "adminurl=http://BRW0468742EE10D.local./"
                },
                new byte[]{(byte) 192, (byte) 168, 1, (byte) 198});

        QlMdns.DiscoveredPrinter dp = QlMdns.parsePacket(qlPkt, qlPkt.length, "192.168.1.99");
        check("parsePacket extracts QL-1110NWB", dp != null && "QL-1110NWB".equals(dp.model));
        check("parsePacket extracts A-record IP", dp != null && "192.168.1.198".equals(dp.ip));
        check("parsePacket extracts embedded UUID",
                dp != null && "e3248000-80ce-11db-8000-94ddf8a990d6".equals(dp.uuid));
        check("parsePacket extracts hostname",
                dp != null && "BRW0468742EE10D.local".equals(dp.hostname));
        check("parsePacket extracts note", dp != null && "Shipping Desk".equals(dp.note));
        check("parsePacket extracts rawPort 9100", dp != null && dp.rawPort == 9100);

        // Non-Brother printer must be ignored
        byte[] hpPkt = buildSyntheticReply(
                "_ipp._tcp.local",
                "HP LaserJet Pro",
                "HP1234.local",
                631,
                new String[]{"ty=HP LaserJet Pro", "UUID=11111111-2222-3333-4444-555555555555"},
                new byte[]{(byte) 192, (byte) 168, 1, 50});
        check("parsePacket ignores non-Brother printer",
                QlMdns.parsePacket(hpPkt, hpPkt.length, "192.168.1.50") == null);

        // Malformed compression pointer loop must not hang or throw
        byte[] loopPkt = new byte[]{
                0, 0, (byte) 0x84, 0, 0, 0, 0, 1, 0, 0, 0, 0,
                (byte) 0xC0, 0x0C, 0, 12, 0, 1, 0, 0, 0, 10, 0, 2, (byte) 0xC0, 0x0C
        };
        check("parsePacket handles pointer loop safely",
                QlMdns.parsePacket(loopPkt, loopPkt.length, "192.168.1.1") == null);

        System.out.println(fails == 0 ? "TestMdns: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
