package it.tavoloverde.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Collegamento Bluetooth LE tra telefoni per Tavolo Verde.
 *
 * L'host fa da periferica: pubblica il servizio TAVOLO e apre un server GATT.
 * Gli ospiti fanno da centrale: cercano il servizio, si collegano, si iscrivono
 * alle notifiche di TX (host -> ospite) e scrivono su RX (ospite -> host).
 *
 * Ogni messaggio è una stringa JSON, inviata come [lunghezza 4 byte][UTF-8]
 * e spezzata in pezzi della dimensione massima concessa dall'MTU.
 */
@SuppressLint("MissingPermission")
@CapacitorPlugin(
    name = "TavoloBle",
    permissions = {
        @Permission(alias = "bt", strings = {
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE
        }),
        @Permission(alias = "loc", strings = { Manifest.permission.ACCESS_FINE_LOCATION })
    }
)
public class TavoloBlePlugin extends Plugin {

    static final UUID SERVICE = UUID.fromString("7a1d0001-3c5e-4b8e-9f1a-5e7a0b1e7001");
    static final UUID RX = UUID.fromString("7a1d0002-3c5e-4b8e-9f1a-5e7a0b1e7001");
    static final UUID TX = UUID.fromString("7a1d0003-3c5e-4b8e-9f1a-5e7a0b1e7001");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int MANUF_ID = 0xFFFF;
    static final int MAX_MSG = 4 * 1024 * 1024;

    static class Link {
        final String id;
        BluetoothDevice device;
        int mtu = 23;
        boolean subscribed;
        boolean busy;
        int seq;
        final ArrayDeque<byte[]> out = new ArrayDeque<>();
        final ByteArrayOutputStream in = new ByteArrayOutputStream();

        Link(String id, BluetoothDevice device) {
            this.id = id;
            this.device = device;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothManager manager;
    private BluetoothAdapter adapter;

    // host (periferica)
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic txChar;
    private AdvertiseCallback advCallback;
    private PluginCall pendingHost;
    private String hostName = "Tavolo";
    private final Map<String, Link> links = new HashMap<>();

    // ospite (centrale)
    private ScanCallback scanCallback;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic rxRemote;
    private Link hostLink;
    private PluginCall pendingConnect;
    private final Runnable connectTimeout = () -> failConnect("Il tavolo non risponde: avvicinati e riprova");

    @Override
    public void load() {
        manager = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = manager != null ? manager.getAdapter() : null;
    }

    /* ---------------- permessi ---------------- */

    private String permAlias() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? "bt" : "loc";
    }

    private boolean ready(PluginCall call) {
        if (adapter == null) {
            call.reject("Questo telefono non ha il Bluetooth", "NO_BT");
            return false;
        }
        if (getPermissionState(permAlias()) != PermissionState.GRANTED) {
            requestPermissionForAlias(permAlias(), call, "permCallback");
            return false;
        }
        if (!adapter.isEnabled()) {
            call.reject("Accendi il Bluetooth e riprova", "BT_OFF");
            return false;
        }
        return true;
    }

    @PermissionCallback
    private void permCallback(PluginCall call) {
        if (getPermissionState(permAlias()) != PermissionState.GRANTED) {
            call.reject("Serve il permesso \"Dispositivi nelle vicinanze\" per giocare via Bluetooth", "NO_PERM");
            return;
        }
        switch (call.getMethodName()) {
            case "startHost": startHost(call); break;
            case "startScan": startScan(call); break;
            case "connect": connect(call); break;
            default: call.resolve();
        }
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject o = new JSObject();
        o.put("available", adapter != null);
        o.put("enabled", adapter != null && adapter.isEnabled());
        o.put("granted", getPermissionState(permAlias()) == PermissionState.GRANTED);
        call.resolve(o);
    }

    /* ---------------- HOST ---------------- */

    @PluginMethod
    public void startHost(PluginCall call) {
        if (!ready(call)) return;
        final String name = call.getString("name", "Tavolo");
        main.post(() -> {
            try {
                stopHostInternal();
                hostName = name;
                server = manager.openGattServer(getContext(), serverCallback);
                if (server == null) {
                    call.reject("Non riesco ad aprire il tavolo Bluetooth");
                    return;
                }
                BluetoothGattService svc = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
                BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(RX,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
                txChar = new BluetoothGattCharacteristic(TX,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ);
                txChar.addDescriptor(new BluetoothGattDescriptor(CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
                svc.addCharacteristic(rx);
                svc.addCharacteristic(txChar);
                pendingHost = call;
                if (!server.addService(svc)) {
                    pendingHost = null;
                    stopHostInternal();
                    call.reject("Non riesco ad aprire il tavolo Bluetooth");
                }
            } catch (Exception e) {
                stopHostInternal();
                call.reject("Errore Bluetooth: " + e.getMessage());
            }
        });
    }

    private static byte[] nameBytes(String name) {
        byte[] b = name.getBytes(StandardCharsets.UTF_8);
        if (b.length <= 24) return b;
        int n = 24;
        while (n > 0 && (b[n] & 0xC0) == 0x80) n--; // non spezzare un carattere UTF-8
        byte[] r = new byte[n];
        System.arraycopy(b, 0, r, 0, n);
        return r;
    }

    private void startAdvertising(PluginCall call) {
        BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
        if (adv == null) {
            if (call != null) call.reject("Questo telefono non può ospitare un tavolo via Bluetooth: crealo da un altro telefono", "NO_ADV");
            return;
        }
        stopAdvertising();
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build();
        AdvertiseData data = new AdvertiseData.Builder()
            .addServiceUuid(new ParcelUuid(SERVICE))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build();
        AdvertiseData resp = new AdvertiseData.Builder()
            .addManufacturerData(MANUF_ID, nameBytes(hostName))
            .setIncludeDeviceName(false)
            .build();
        advCallback = new AdvertiseCallback() {
            @Override
            public void onStartSuccess(AdvertiseSettings settingsInEffect) {
                if (call != null) call.resolve();
            }

            @Override
            public void onStartFailure(int errorCode) {
                advCallback = null;
                if (call != null) call.reject("Il Bluetooth non riesce a rendere visibile il tavolo (errore " + errorCode + ")", "ADV_FAIL");
            }
        };
        adv.startAdvertising(settings, data, resp, advCallback);
    }

    private void stopAdvertising() {
        if (advCallback != null && adapter != null) {
            BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
            try { if (adv != null) adv.stopAdvertising(advCallback); } catch (Exception ignored) { }
        }
        advCallback = null;
    }

    /** Mostra o nasconde il tavolo agli altri telefoni (i collegati restano). */
    @PluginMethod
    public void setVisible(PluginCall call) {
        final boolean on = Boolean.TRUE.equals(call.getBoolean("visible", true));
        main.post(() -> {
            if (server == null) { call.resolve(); return; }
            if (on) {
                if (advCallback == null) startAdvertising(call); else call.resolve();
            } else {
                stopAdvertising();
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void stopHost(PluginCall call) {
        main.post(() -> { stopHostInternal(); call.resolve(); });
    }

    private void stopHostInternal() {
        stopAdvertising();
        if (server != null) {
            for (Link l : links.values()) {
                try { server.cancelConnection(l.device); } catch (Exception ignored) { }
            }
            try { server.close(); } catch (Exception ignored) { }
        }
        server = null;
        txChar = null;
        links.clear();
        if (pendingHost != null) { pendingHost.reject("Tavolo chiuso"); pendingHost = null; }
    }

    /** L'host allontana un ospite. */
    @PluginMethod
    public void kick(PluginCall call) {
        final String id = call.getString("id", "");
        main.post(() -> {
            Link l = links.get(id);
            if (l != null && server != null) server.cancelConnection(l.device);
            call.resolve();
        });
    }

    private Link linkFor(BluetoothDevice d) {
        String id = d.getAddress();
        Link l = links.get(id);
        if (l == null) { l = new Link(id, d); links.put(id, l); }
        return l;
    }

    private final BluetoothGattServerCallback serverCallback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            main.post(() -> {
                PluginCall c = pendingHost;
                pendingHost = null;
                if (c == null) return;
                if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising(c);
                else { stopHostInternal(); c.reject("Non riesco ad aprire il tavolo Bluetooth (" + status + ")"); }
            });
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            main.post(() -> {
                if (server == null) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    linkFor(device);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Link l = links.remove(device.getAddress());
                    if (l != null && l.subscribed) emit("peerLeave", l.id, null);
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            main.post(() -> { if (server != null) linkFor(device).mtu = mtu; });
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId, BluetoothGattCharacteristic characteristic,
                                                 boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            BluetoothGattServer s = server;
            if (responseNeeded && s != null) s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
            if (!RX.equals(characteristic.getUuid()) || value == null) return;
            final byte[] v = value.clone();
            main.post(() -> { if (server != null) { Link l = linkFor(device); feed(l, v, l.id); } });
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId, BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            BluetoothGattServer s = server;
            if (responseNeeded && s != null) s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
            final boolean on = value != null && value.length > 0 && (value[0] & 1) != 0;
            main.post(() -> {
                if (server == null) return;
                Link l = linkFor(device);
                if (on && !l.subscribed) { l.subscribed = true; emit("peerJoin", l.id, null); }
            });
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset, BluetoothGattDescriptor descriptor) {
            BluetoothGattServer s = server;
            Link l = links.get(device.getAddress());
            byte[] v = (l != null && l.subscribed) ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            if (s != null) s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, v);
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            main.post(() -> {
                Link l = links.get(device.getAddress());
                if (l == null) return;
                l.busy = false;
                pumpHost(l);
            });
        }
    };

    private void pumpHost(Link l) {
        if (server == null || txChar == null || l.busy || l.out.isEmpty() || links.get(l.id) != l) return;
        byte[] chunk = l.out.peek();
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = server.notifyCharacteristicChanged(l.device, txChar, false, chunk) == BluetoothStatusCodes.SUCCESS;
        } else {
            txChar.setValue(chunk);
            ok = server.notifyCharacteristicChanged(l.device, txChar, false);
        }
        if (ok) {
            l.out.poll();
            l.busy = true;
            final int seq = ++l.seq;
            main.postDelayed(() -> { if (l.busy && l.seq == seq) { l.busy = false; pumpHost(l); } }, 1500);
        } else {
            main.postDelayed(() -> pumpHost(l), 40);
        }
    }

    /* ---------------- OSPITE ---------------- */

    @PluginMethod
    public void startScan(PluginCall call) {
        if (!ready(call)) return;
        main.post(() -> {
            stopScanInternal();
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) { call.reject("Accendi il Bluetooth e riprova", "BT_OFF"); return; }
            scanCallback = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) { found(result); }

                @Override
                public void onBatchScanResults(List<ScanResult> results) { for (ScanResult r : results) found(r); }

                @Override
                public void onScanFailed(int errorCode) {
                    JSObject o = new JSObject();
                    o.put("code", errorCode);
                    notifyListeners("scanError", o);
                }
            };
            List<ScanFilter> filters = Collections.singletonList(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SERVICE)).build());
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            try {
                scanner.startScan(filters, settings, scanCallback);
                call.resolve();
            } catch (Exception e) {
                scanCallback = null;
                call.reject("Ricerca Bluetooth non riuscita: " + e.getMessage());
            }
        });
    }

    private void found(ScanResult r) {
        ScanRecord rec = r.getScanRecord();
        byte[] nb = rec != null ? rec.getManufacturerSpecificData(MANUF_ID) : null;
        JSObject o = new JSObject();
        o.put("address", r.getDevice().getAddress());
        o.put("name", nb != null && nb.length > 0 ? new String(nb, StandardCharsets.UTF_8) : "Tavolo");
        o.put("rssi", r.getRssi());
        notifyListeners("hostFound", o);
    }

    @PluginMethod
    public void stopScan(PluginCall call) {
        main.post(() -> { stopScanInternal(); call.resolve(); });
    }

    private void stopScanInternal() {
        if (scanCallback != null && adapter != null) {
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            try { if (scanner != null) scanner.stopScan(scanCallback); } catch (Exception ignored) { }
        }
        scanCallback = null;
    }

    @PluginMethod
    public void connect(PluginCall call) {
        if (!ready(call)) return;
        final String address = call.getString("address", "");
        main.post(() -> {
            stopScanInternal();
            disconnectInternal();
            BluetoothDevice d;
            try { d = adapter.getRemoteDevice(address); }
            catch (Exception e) { call.reject("Tavolo non valido"); return; }
            pendingConnect = call;
            hostLink = new Link("host", d);
            gatt = d.connectGatt(getContext(), false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) { failConnect("Connessione Bluetooth non riuscita"); return; }
            main.postDelayed(connectTimeout, 20000);
        });
    }

    private void failConnect(String msg) {
        main.removeCallbacks(connectTimeout);
        PluginCall c = pendingConnect;
        pendingConnect = null;
        disconnectInternal();
        if (c != null) c.reject(msg, "CONNECT_FAIL");
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        main.post(() -> { disconnectInternal(); call.resolve(); });
    }

    private void disconnectInternal() {
        main.removeCallbacks(connectTimeout);
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Exception ignored) { }
            try { gatt.close(); } catch (Exception ignored) { }
        }
        gatt = null;
        rxRemote = null;
        hostLink = null;
    }

    private void writeCccd(BluetoothGatt g, BluetoothGattDescriptor d) {
        byte[] v = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) ok = g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS;
        else { d.setValue(v); ok = g.writeDescriptor(d); }
        if (!ok) failConnect("Il tavolo non accetta il collegamento");
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            main.post(() -> {
                if (g != gatt) { if (newState == BluetoothProfile.STATE_DISCONNECTED) g.close(); return; }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                    if (!g.requestMtu(517)) g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (pendingConnect != null) failConnect("Connessione non riuscita: riprova");
                    else { disconnectInternal(); emit("disconnected", "host", null); }
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            main.post(() -> {
                if (g != gatt || hostLink == null) return;
                if (status == BluetoothGatt.GATT_SUCCESS) hostLink.mtu = mtu;
                if (pendingConnect != null && !g.discoverServices()) failConnect("Il tavolo non risponde");
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            main.post(() -> {
                if (g != gatt) return;
                BluetoothGattService svc = g.getService(SERVICE);
                if (status != BluetoothGatt.GATT_SUCCESS || svc == null) { failConnect("Questo non è un tavolo di Tavolo Verde"); return; }
                rxRemote = svc.getCharacteristic(RX);
                BluetoothGattCharacteristic tx = svc.getCharacteristic(TX);
                BluetoothGattDescriptor d = tx != null ? tx.getDescriptor(CCCD) : null;
                if (rxRemote == null || d == null) { failConnect("Questo non è un tavolo di Tavolo Verde"); return; }
                g.setCharacteristicNotification(tx, true);
                writeCccd(g, d);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            main.post(() -> {
                if (g != gatt || pendingConnect == null) return;
                if (status != BluetoothGatt.GATT_SUCCESS) { failConnect("Il tavolo non accetta il collegamento"); return; }
                main.removeCallbacks(connectTimeout);
                PluginCall c = pendingConnect;
                pendingConnect = null;
                c.resolve();
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (value == null) return;
            final byte[] v = value.clone();
            main.post(() -> { if (g == gatt && hostLink != null) feed(hostLink, v, "host"); });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (Build.VERSION.SDK_INT >= 33) return; // gestito dalla versione con value
            byte[] value = ch.getValue();
            if (value == null) return;
            final byte[] v = value.clone();
            main.post(() -> { if (g == gatt && hostLink != null) feed(hostLink, v, "host"); });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            main.post(() -> {
                if (g != gatt || hostLink == null) return;
                hostLink.busy = false;
                pumpGuest();
            });
        }
    };

    @SuppressWarnings("deprecation")
    private void pumpGuest() {
        Link l = hostLink;
        if (gatt == null || rxRemote == null || l == null || l.busy || l.out.isEmpty()) return;
        byte[] chunk = l.out.peek();
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeCharacteristic(rxRemote, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS;
        } else {
            rxRemote.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            rxRemote.setValue(chunk);
            ok = gatt.writeCharacteristic(rxRemote);
        }
        if (ok) {
            l.out.poll();
            l.busy = true;
            final int seq = ++l.seq;
            main.postDelayed(() -> { if (hostLink == l && l.busy && l.seq == seq) { l.busy = false; pumpGuest(); } }, 3000);
        } else {
            main.postDelayed(this::pumpGuest, 40);
        }
    }

    /* ---------------- messaggi ---------------- */

    /** Invia un messaggio: id "host" dall'ospite, oppure l'id dell'ospite dall'host. */
    @PluginMethod
    public void send(PluginCall call) {
        final String id = call.getString("id", "");
        final String data = call.getString("data", "");
        main.post(() -> {
            if ("host".equals(id)) {
                if (hostLink == null || gatt == null) { call.reject("Non sei collegato al tavolo"); return; }
                enqueue(hostLink, data);
                pumpGuest();
            } else {
                Link l = links.get(id);
                if (l == null || !l.subscribed) { call.reject("Giocatore non collegato"); return; }
                enqueue(l, data);
                pumpHost(l);
            }
            call.resolve();
        });
    }

    private static void enqueue(Link l, String data) {
        byte[] payload = data.getBytes(StandardCharsets.UTF_8);
        byte[] frame = ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array();
        int size = Math.max(20, Math.min(l.mtu - 3, 512));
        for (int i = 0; i < frame.length; i += size) {
            int n = Math.min(size, frame.length - i);
            byte[] c = new byte[n];
            System.arraycopy(frame, i, c, 0, n);
            l.out.add(c);
        }
    }

    private void feed(Link l, byte[] chunk, String id) {
        l.in.write(chunk, 0, chunk.length);
        while (true) {
            byte[] b = l.in.toByteArray();
            if (b.length < 4) return;
            int len = ByteBuffer.wrap(b, 0, 4).getInt();
            if (len < 0 || len > MAX_MSG) { l.in.reset(); return; }
            if (b.length < 4 + len) return;
            String msg = new String(b, 4, len, StandardCharsets.UTF_8);
            l.in.reset();
            l.in.write(b, 4 + len, b.length - 4 - len);
            emit("message", id, msg);
        }
    }

    private void emit(String event, String id, String data) {
        JSObject o = new JSObject();
        o.put("id", id);
        if (data != null) o.put("data", data);
        notifyListeners(event, o);
    }

    @Override
    protected void handleOnDestroy() {
        stopScanInternal();
        disconnectInternal();
        stopHostInternal();
        super.handleOnDestroy();
    }
}
