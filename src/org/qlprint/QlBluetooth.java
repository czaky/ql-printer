package org.qlprint;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Classic Bluetooth RFCOMM SPP + active Classic/BLE discovery for Brother QL-820NWB / QL-1110NWB.
 * Gracefully degrades with zero crashes when BLUETOOTH_CONNECT / BLUETOOTH_SCAN are not granted.
 */
public final class QlBluetooth {

    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private QlBluetooth() {}

    /** A paired or nearby discovered Brother QL Bluetooth printer. */
    public static final class BtPrinterInfo {
        public final String address;
        public final String name;
        public final String model;
        public final boolean bonded;

        public BtPrinterInfo(String address, String name, String model) {
            this(address, name, model, true);
        }

        public BtPrinterInfo(String address, String name, String model, boolean bonded) {
            this.address = address;
            this.name = name != null ? name : "";
            this.model = model;
            this.bonded = bonded;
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

    public static boolean hasScanPermission(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission("android.permission.BLUETOOTH_SCAN")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public static boolean hasAllPermissions(Context ctx) {
        return hasConnectPermission(ctx) && hasScanPermission(ctx);
    }

    public static boolean isBluetoothEnabled(Context ctx) {
        BluetoothAdapter adapter = getAdapter(ctx);
        if (adapter == null) return false;
        try {
            return adapter.isEnabled();
        } catch (Throwable ignored) {
            return false;
        }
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

    private static String matchBrotherBtModel(String name) {
        if (name == null) return null;
        String trimmed = name.trim();
        if (trimmed.isEmpty()) return null;
        String exact = BrotherRaster.matchModel(trimmed);
        if (exact != null) return exact;
        String up = trimmed.toUpperCase(Locale.US);
        if (up.startsWith("QL-") || up.startsWith("BROTHER QL")) {
            if (up.contains("1110") || up.contains("1115") || up.contains("1100")) return "QL-1110NWB";
            if (up.contains("820") || up.contains("810") || up.contains("800")) return "QL-820NWB";
        }
        return null;
    }

    /**
     * Discovers Brother QL Bluetooth printers from bonded devices and, when {@code activeScanMs > 0}
     * and {@code BLUETOOTH_SCAN} is granted, performs a concurrent Classic BR/EDR inquiry and BLE
     * advertisement scan so unpaired nearby QL-820NWB / QL-1110NWB printers are also found.
     */
    @SuppressWarnings("deprecation")
    public static List<BtPrinterInfo> discoverPrinters(Context ctx, int activeScanMs) {
        final Map<String, BtPrinterInfo> found = new LinkedHashMap<>();
        BluetoothAdapter adapter = getAdapter(ctx);
        if (adapter == null) return new ArrayList<>();
        try {
            if (!adapter.isEnabled()) return new ArrayList<>();
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice dev : bonded) {
                    if (dev == null) continue;
                    String name = dev.getName();
                    String model = matchBrotherBtModel(name);
                    String addr = dev.getAddress();
                    if (model != null && addr != null && !addr.isEmpty()) {
                        found.put(addr.toUpperCase(Locale.US), new BtPrinterInfo(addr, name, model, true));
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (activeScanMs <= 0 || !hasScanPermission(ctx)) {
            return new ArrayList<>(found.values());
        }

        final Context appCtx = ctx.getApplicationContext();
        final CountDownLatch finishLatch = new CountDownLatch(1);
        final long startMs = System.currentTimeMillis();
        final int boundedMs = Math.min(6500, Math.max(1000, activeScanMs));

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (BluetoothDevice.ACTION_FOUND.equals(action)
                        || BluetoothDevice.ACTION_NAME_CHANGED.equals(action)) {
                    try {
                        BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                        String extraName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                        String name = (dev != null && dev.getName() != null && !dev.getName().isEmpty())
                                ? dev.getName() : extraName;
                        String model = matchBrotherBtModel(name);
                        String addr = dev != null ? dev.getAddress() : null;
                        if (model != null && addr != null && !addr.isEmpty()) {
                            boolean isBonded = dev.getBondState() == BluetoothDevice.BOND_BONDED;
                            synchronized (found) {
                                String key = addr.toUpperCase(Locale.US);
                                BtPrinterInfo prev = found.get(key);
                                if (prev == null || (!prev.bonded && isBonded)) {
                                    found.put(key, new BtPrinterInfo(addr, name, model, isBonded));
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    if (System.currentTimeMillis() - startMs >= 3500L) {
                        finishLatch.countDown();
                    }
                }
            }
        };

        BluetoothLeScanner leScanner = null;
        ScanCallback leCallback = null;
        boolean registered = false;
        boolean startedClassic = false;
        boolean startedLe = false;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, filter);
            }
            registered = true;

            try {
                leScanner = adapter.getBluetoothLeScanner();
                if (leScanner != null) {
                    leCallback = new ScanCallback() {
                        @Override
                        public void onScanResult(int callbackType, ScanResult result) {
                            if (result == null) return;
                            try {
                                BluetoothDevice dev = result.getDevice();
                                ScanRecord rec = result.getScanRecord();
                                String recName = rec != null ? rec.getDeviceName() : null;
                                String devName = dev != null ? dev.getName() : null;
                                String name = (recName != null && !recName.isEmpty()) ? recName : devName;
                                String model = matchBrotherBtModel(name);
                                String addr = dev != null ? dev.getAddress() : null;
                                if (model != null && addr != null && !addr.isEmpty()) {
                                    boolean isBonded = dev.getBondState() == BluetoothDevice.BOND_BONDED;
                                    synchronized (found) {
                                        String key = addr.toUpperCase(Locale.US);
                                        if (!found.containsKey(key)) {
                                            found.put(key, new BtPrinterInfo(addr, name, model, isBonded));
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    };
                    android.bluetooth.le.ScanSettings leSettings =
                            new android.bluetooth.le.ScanSettings.Builder()
                                    .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
                                    .build();
                    leScanner.startScan(null, leSettings, leCallback);
                    startedLe = true;
                }
            } catch (Throwable ignored) {
            }

            try {
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
                startedClassic = adapter.startDiscovery();
            } catch (Throwable ignored) {
            }

            if (startedClassic || startedLe) {
                finishLatch.await(boundedMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        } finally {
            if (startedLe && leScanner != null && leCallback != null) {
                try {
                    leScanner.stopScan(leCallback);
                } catch (Throwable ignored) {
                }
            }
            if (startedClassic) {
                try {
                    if (adapter.isDiscovering()) adapter.cancelDiscovery();
                } catch (Throwable ignored) {
                }
            }
            if (registered) {
                try {
                    appCtx.unregisterReceiver(receiver);
                } catch (Throwable ignored) {
                }
            }
        }

        synchronized (found) {
            return new ArrayList<>(found.values());
        }
    }

    /**
     * Opens an RFCOMM SPP socket with a watchdog: {@code BluetoothSocket.connect()} has no
     * timeout of its own and can block for a long time on an unreachable printer, so a daemon
     * thread closes the socket (which aborts connect) once {@code timeoutMs} elapses.
     */
    @SuppressWarnings("deprecation")
    private static BluetoothSocket connectWithTimeout(Context ctx, BluetoothAdapter adapter,
                                                      String addr, final long timeoutMs)
            throws IOException {
        try {
            if (hasScanPermission(ctx) && adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (Throwable ignored) {
            // discovery slows RFCOMM connects; failing to cancel it is not fatal
        }
        final BluetoothSocket sock = adapter.getRemoteDevice(addr.trim())
                .createRfcommSocketToServiceRecord(SPP_UUID);
        final AtomicBoolean done = new AtomicBoolean(false);
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(timeoutMs);
                } catch (InterruptedException ie) {
                    return;
                }
                if (!done.get()) closeQuietly(sock);
            }
        }, "ql-bt-connect-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            sock.connect();
            return sock;
        } catch (IOException e) {
            closeQuietly(sock);
            throw e;
        } finally {
            done.set(true);
            watchdog.interrupt();
        }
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
            sock = connectWithTimeout(ctx, adapter, btAddress, 4000L);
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

    /**
     * Sends an encoded ESC/P raster stream over RFCOMM SPP and monitors unsolicited 32-byte
     * Brother status frames on the open socket until the printer is cleanly printing (~2.4 s),
     * finishes, or reports a hardware/media fault.
     */
    public static String send(Context ctx, PrinterStore.PrinterEntry entry,
                              String btAddress, byte[] data) {
        if (btAddress == null || btAddress.trim().isEmpty()) return "Bluetooth address missing";
        if (!hasConnectPermission(ctx)) return "Bluetooth permission not granted";
        BluetoothAdapter adapter = getAdapter(ctx);
        if (adapter == null || !adapter.isEnabled()) return "Bluetooth is off";
        BluetoothSocket sock = null;
        try {
            sock = connectWithTimeout(ctx, adapter, btAddress, 8000L);
            OutputStream os = sock.getOutputStream();
            InputStream is = sock.getInputStream();
            int off = 0;
            while (off < data.length) {
                int len = Math.min(4096, data.length - off);
                os.write(data, off, len);
                off += len;
            }
            os.flush();

            long startMs = System.currentTimeMillis();
            long printingSeenAtMs = -1L;
            boolean anyByteSeen = false;
            byte[] st = new byte[32];
            int got = 0;
            while (true) {
                long now = System.currentTimeMillis();
                if (now - startMs >= 4200L) break;
                if (printingSeenAtMs > 0L && (now - printingSeenAtMs) >= 2400L) break;
                if (!anyByteSeen && (now - startMs) >= 1200L) break;

                int avail = 0;
                try {
                    avail = is.available();
                } catch (Throwable ignored) {
                }
                if (avail > 0) {
                    int n = is.read(st, got, 32 - got);
                    if (n < 0) break;
                    if (n > 0) {
                        anyByteSeen = true;
                        got += n;
                        if (got > 0 && st[0] != (byte) 0x80) {
                            int sync = -1;
                            for (int i = 1; i < got; i++) {
                                if (st[i] == (byte) 0x80) {
                                    sync = i;
                                    break;
                                }
                            }
                            if (sync < 0) {
                                got = 0;
                            } else {
                                System.arraycopy(st, sync, st, 0, got - sync);
                                got -= sync;
                            }
                        }
                        if (got == 32) {
                            if (BrotherRaster.isValidStatus(st)) {
                                BrotherRaster.DetectedMedia det =
                                        BrotherRaster.parseStatus(st, "Bluetooth");
                                int code = BrotherRaster.statusIssueCode(st);
                                if (BrotherRaster.issueForCode(code).isErrorOrWarning()
                                        || (det != null && det.error != null)) {
                                    if (ctx != null && entry != null && det != null) {
                                        PrinterStore.updateSensor(ctx, entry.id, det, true,
                                                BrotherRaster.TRANSPORT_BT);
                                    }
                                    String err = BrotherRaster.statusErrors(st);
                                    return "Printer reports: " + (err != null ? err : "Printer error");
                                }
                                int statusType = st[18] & 0xff;
                                if (statusType == 0x01) {
                                    if (ctx != null && entry != null && det != null) {
                                        PrinterStore.updateSensor(ctx, entry.id, det, true,
                                                BrotherRaster.TRANSPORT_BT);
                                    }
                                    return null;
                                }
                                if (code == BrotherRaster.ISSUE_PRINTING
                                        || (det != null && det.printerState == 4)) {
                                    if (printingSeenAtMs < 0L) {
                                        printingSeenAtMs = now;
                                        if (ctx != null && entry != null && det != null) {
                                            PrinterStore.updateSensor(ctx, entry.id, det, true,
                                                    BrotherRaster.TRANSPORT_BT);
                                        }
                                    }
                                }
                            }
                            got = 0;
                        }
                    }
                } else {
                    try {
                        Thread.sleep(30);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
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
