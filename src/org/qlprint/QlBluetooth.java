package org.qlprint;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Classic Bluetooth RFCOMM SPP transport for Brother QL-820NWB / QL-1110NWB printers.
 * Gracefully degrades with zero crashes when BLUETOOTH_CONNECT permission is not granted.
 */
public final class QlBluetooth {

    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private QlBluetooth() {}

    /** A paired Brother QL Bluetooth Classic printer. */
    public static final class BtPrinterInfo {
        public final String address;
        public final String name;
        public final String model;

        public BtPrinterInfo(String address, String name, String model) {
            this.address = address;
            this.name = name != null ? name : "";
            this.model = model;
        }
    }

    public static boolean hasConnectPermission(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private static BluetoothAdapter getAdapter(Context ctx) {
        if (ctx == null || !hasConnectPermission(ctx)) return null;
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getApplicationContext()
                    .getSystemService(Context.BLUETOOTH_SERVICE);
            return bm != null ? bm.getAdapter() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Enumerates paired (bonded) Brother QL printers without needing Bluetooth scan/location. */
    public static List<BtPrinterInfo> discoverBondedPrinters(Context ctx) {
        List<BtPrinterInfo> out = new ArrayList<>();
        BluetoothAdapter adapter = getAdapter(ctx);
        if (adapter == null) return out;
        try {
            if (!adapter.isEnabled()) return out;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return out;
            for (BluetoothDevice dev : bonded) {
                if (dev == null) continue;
                String name = dev.getName();
                String model = BrotherRaster.matchModel(name);
                if (model != null && dev.getAddress() != null && !dev.getAddress().isEmpty()) {
                    out.add(new BtPrinterInfo(dev.getAddress(), name, model));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** Queries live 32-byte Brother ESC i S status over RFCOMM SPP; returns null if unreachable. */
    public static BrotherRaster.DetectedMedia queryStatus(Context ctx, String btAddress,
                                                          String modelHint, int timeoutMs) {
        if (btAddress == null || btAddress.trim().isEmpty()) return null;
        BluetoothAdapter adapter = getAdapter(ctx);
        if (adapter == null) return null;
        BluetoothSocket sock = null;
        try {
            if (!adapter.isEnabled()) return null;
            BluetoothDevice dev = adapter.getRemoteDevice(btAddress.trim());
            sock = dev.createRfcommSocketToServiceRecord(SPP_UUID);
            sock.connect();
            OutputStream os = sock.getOutputStream();
            InputStream is = sock.getInputStream();
            byte[] req = BrotherRaster.statusRequestPacket(modelHint);
            os.write(req);
            os.flush();

            long deadline = System.currentTimeMillis() + Math.max(800, timeoutMs);
            byte[] st = new byte[32];
            int got = 0;
            while (got < 32 && System.currentTimeMillis() < deadline) {
                if (is.available() > 0) {
                    int n = is.read(st, got, 32 - got);
                    if (n < 0) break;
                    got += n;
                } else {
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (got >= 32 && BrotherRaster.isValidStatus(st)) {
                return BrotherRaster.parseStatus(st, "Bluetooth");
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeQuietly(sock);
        }
    }

    /** Sends an encoded ESC/P raster stream over RFCOMM SPP. Returns null on success or error string. */
    public static String send(Context ctx, String btAddress, byte[] data) {
        if (btAddress == null || btAddress.trim().isEmpty()) return "Bluetooth address missing";
        if (!hasConnectPermission(ctx)) return "Bluetooth permission not granted";
        BluetoothAdapter adapter = getAdapter(ctx);
        if (adapter == null || !adapter.isEnabled()) return "Bluetooth is off";
        BluetoothSocket sock = null;
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(btAddress.trim());
            sock = dev.createRfcommSocketToServiceRecord(SPP_UUID);
            sock.connect();
            OutputStream os = sock.getOutputStream();
            int off = 0;
            while (off < data.length) {
                int len = Math.min(4096, data.length - off);
                os.write(data, off, len);
                off += len;
            }
            os.flush();
            return null;
        } catch (Throwable t) {
            return "Bluetooth error: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        } finally {
            closeQuietly(sock);
        }
    }

    private static void closeQuietly(BluetoothSocket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
