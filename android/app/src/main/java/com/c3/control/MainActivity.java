package com.c3.control;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * C3 Control - talks to the ESP32-C3 "C3_Control" firmware over Bluetooth LE.
 * One screen, no extra libraries.
 */
@SuppressLint("MissingPermission")
public class MainActivity extends Activity {

    // Must match the firmware
    static final UUID SVC = UUID.fromString("c3c30001-8989-4c3c-a000-00000000c3c3");
    static final UUID RX = UUID.fromString("c3c30002-8989-4c3c-a000-00000000c3c3");
    static final UUID TX = UUID.fromString("c3c30003-8989-4c3c-a000-00000000c3c3");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    final Handler ui = new Handler(Looper.getMainLooper());
    SharedPreferences prefs;

    BluetoothAdapter adapter;
    BluetoothLeScanner scanner;
    BluetoothDevice device;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic rxChr;

    boolean scanning = false;
    boolean ready = false;
    boolean userDisconnect = false;
    int mtu = 23;
    int rssi = 0;
    int txPhy = 1, rxPhy = 1;

    final StringBuilder inBuf = new StringBuilder();
    final ArrayDeque<Runnable> ops = new ArrayDeque<>();
    boolean opBusy = false;

    // UI
    LinearLayout root;
    TextView tState, tPhone, tLink, tEsp, tLog;
    Button bConnect;
    EditText eKey;
    final List<String> logLines = new ArrayList<>();

    // ================================================================
    //  Lifecycle
    // ================================================================
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("c3", MODE_PRIVATE);
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;
        buildUi();
        askPermissions();

        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY - 1);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(pairRx, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(pairRx, f);

        showPhoneInfo();
        ui.postDelayed(poll, 1500);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        try { unregisterReceiver(pairRx); } catch (Exception ignored) { }
        stopScan();
        if (gatt != null) { userDisconnect = true; gatt.disconnect(); gatt.close(); gatt = null; }
    }

    void askPermissions() {
        List<String> need = new ArrayList<>();
        String[] perms = Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    boolean hasPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        showPhoneInfo();
    }

    // ================================================================
    //  UI (built in code, no XML)
    // ================================================================
    void buildUi() {
        ScrollView sv = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root);
        setContentView(sv);

        TextView title = text("C3 Control", 22, true);
        root.addView(title);

        tState = text("Not connected", 16, true);
        tState.setTextColor(Color.rgb(255, 170, 0));
        root.addView(tState);

        // --- connection ---
        eKey = edit(prefs.getString("key", "8989"), InputType.TYPE_CLASS_NUMBER);
        bConnect = btn("Connect", v -> onConnectClick());
        root.addView(row(label("Passkey"), eKey, bConnect));

        // --- phone ---
        section("Phone Bluetooth");
        tPhone = text("", 14, false);
        root.addView(tPhone);
        tLink = text("Link: -", 14, false);
        root.addView(tLink);
        root.addView(row(
                btn("1M", v -> setPhy(BluetoothDevice.PHY_LE_1M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED, 1)),
                btn("2M", v -> setPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED, 2)),
                btn("LR S2", v -> setPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S2, 3)),
                btn("LR S8", v -> setPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S8, 3))));
        root.addView(row(
                btn("Fast", v -> priority(BluetoothGatt.CONNECTION_PRIORITY_HIGH, "fast")),
                btn("Normal", v -> priority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, "normal")),
                btn("Battery", v -> priority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER, "low power"))));
        root.addView(row(btn("Phone Bluetooth settings", v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))));

        // --- ESP Wi-Fi ---
        section("ESP32 Wi-Fi hotspot");
        root.addView(row(btn("Wi-Fi ON", v -> send("SET wifi 1")), btn("Wi-Fi OFF", v -> send("SET wifi 0")),
                btn("Scan Wi-Fi", v -> send("SCAN"))));
        root.addView(row(
                choice("TX power", new String[]{"2", "5", "7", "8.5", "11", "13", "15", "17", "19.5"}, null, "wtx", " dBm"),
                choice("Mode", new String[]{"802.11b (range)", "802.11b/g", "802.11b/g/n"}, new String[]{"0", "1", "2"}, "wmode", ""),
                choice("Channel", new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"}, null, "ch", "")));
        EditText eSsid = edit("", InputType.TYPE_CLASS_TEXT);
        eSsid.setHint("hotspot name");
        root.addView(row(eSsid, btn("Set", v -> sendText("ssid", eSsid))));
        EditText ePass = edit("", InputType.TYPE_CLASS_TEXT);
        ePass.setHint("password (8+), - = open");
        root.addView(row(ePass, btn("Set", v -> sendText("pass", ePass))));

        // --- ESP Bluetooth ---
        section("ESP32 Bluetooth");
        root.addView(row(
                choice("BLE TX power", new String[]{"-12", "-9", "-6", "-3", "0", "3", "6", "9"}, null, "btx", " dBm"),
                btn("Unpair all", v -> confirm("Remove all paired phones from the ESP32? You must also forget it in phone Bluetooth settings.", () -> send("UNPAIR"))),
                btn("Restart", v -> send("RESTART"))));
        EditText eName = edit("", InputType.TYPE_CLASS_TEXT);
        eName.setHint("BLE name (restart)");
        root.addView(row(eName, btn("Set", v -> sendText("name", eName))));
        EditText eNewKey = edit("", InputType.TYPE_CLASS_NUMBER);
        eNewKey.setHint("new passkey (0-999999)");
        root.addView(row(eNewKey, btn("Set", v -> sendText("key", eNewKey))));

        // --- ESP status ---
        section("ESP32 status");
        tEsp = text("-", 14, false);
        tEsp.setTypeface(Typeface.MONOSPACE);
        root.addView(tEsp);

        // --- console ---
        section("Console");
        EditText eCmd = edit("GET", InputType.TYPE_CLASS_TEXT);
        root.addView(row(eCmd, btn("Send", v -> send(eCmd.getText().toString()))));
        tLog = text("", 12, false);
        tLog.setTypeface(Typeface.MONOSPACE);
        root.addView(tLog);
    }

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        return t;
    }

    TextView label(String s) {
        TextView t = text(s, 14, false);
        return t;
    }

    void section(String s) {
        TextView t = text(s, 17, true);
        t.setPadding(0, dp(16), 0, dp(4));
        t.setTextColor(Color.rgb(80, 180, 255));
        root.addView(t);
    }

    Button btn(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    EditText edit(String s, int type) {
        EditText e = new EditText(this);
        e.setText(s);
        e.setInputType(type);
        e.setSingleLine(true);
        return e;
    }

    LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : views) {
            float w = (v instanceof EditText) ? 2f : 1f;
            r.addView(v, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w));
        }
        return r;
    }

    /** Button that opens a list; picking an item sends "SET key value". */
    Button choice(String name, String[] shown, String[] values, String key, String unit) {
        return btn(name, v -> {
            String[] items = new String[shown.length];
            for (int i = 0; i < shown.length; i++) items[i] = shown[i] + unit;
            new AlertDialog.Builder(this).setTitle(name).setItems(items, (d, i) ->
                    send("SET " + key + " " + (values != null ? values[i] : shown[i]))).show();
        });
    }

    void sendText(String key, EditText e) {
        String v = e.getText().toString().trim();
        if (v.isEmpty()) { toast("Type a value first"); return; }
        send("SET " + key + " " + v);
        if (key.equals("name")) toast("Name is used after Restart");
    }

    void confirm(String msg, Runnable r) {
        new AlertDialog.Builder(this).setMessage(msg)
                .setPositiveButton("Yes", (d, i) -> r.run())
                .setNegativeButton("No", null).show();
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    void log(String s) {
        ui.post(() -> {
            logLines.add(0, s);
            while (logLines.size() > 40) logLines.remove(logLines.size() - 1);
            tLog.setText(String.join("\n", logLines));
        });
    }

    void state(String s) { ui.post(() -> tState.setText(s)); }

    void showPhoneInfo() {
        if (adapter == null) { tPhone.setText("This phone has no Bluetooth"); return; }
        String s = "Long Range (LE Coded): " + yes(adapter.isLeCodedPhySupported())
                + "\n2M speed: " + yes(adapter.isLe2MPhySupported())
                + "\nExtended advertising: " + yes(adapter.isLeExtendedAdvertisingSupported())
                + "\nBluetooth on: " + yes(adapter.isEnabled());
        tPhone.setText(s);
    }

    static String yes(boolean b) { return b ? "YES" : "NO"; }

    static String phyName(int p) {
        return p == 1 ? "1M" : p == 2 ? "2M" : p == 3 ? "LR (Coded)" : "?";
    }

    void showLink() {
        ui.post(() -> tLink.setText(ready
                ? "Link: RSSI " + rssi + " dBm | TX " + phyName(txPhy) + " | RX " + phyName(rxPhy) + " | MTU " + mtu
                : "Link: -"));
    }

    // ================================================================
    //  Connect / scan
    // ================================================================
    void onConnectClick() {
        prefs.edit().putString("key", eKey.getText().toString().trim()).apply();
        if (gatt != null || scanning) {
            userDisconnect = true;
            stopScan();
            if (gatt != null) gatt.disconnect();
            else state("Not connected");
            bConnect.setText("Connect");
            return;
        }
        userDisconnect = false;
        startScan();
    }

    void startScan() {
        if (adapter == null) return;
        if (!hasPermissions()) { askPermissions(); return; }
        if (!adapter.isEnabled()) {
            startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;
        ScanFilter filter = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SVC)).build();
        ScanSettings set = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanning = true;
        scanner.startScan(Collections.singletonList(filter), set, scanCb);
        state("Searching for ESP32...");
        ui.post(() -> bConnect.setText("Stop"));
        ui.postDelayed(scanTimeout, 15000);
    }

    final Runnable scanTimeout = () -> {
        if (scanning) {
            stopScan();
            state("ESP32 not found - is it powered?");
            bConnect.setText("Connect");
        }
    };

    void stopScan() {
        ui.removeCallbacks(scanTimeout);
        if (scanning && scanner != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
        }
        scanning = false;
    }

    final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            if (!scanning) return;
            stopScan();
            device = r.getDevice();
            log("Found " + device.getName() + " " + device.getAddress() + " RSSI " + r.getRssi());
            ui.post(() -> bondThenConnect());
        }

        @Override
        public void onScanFailed(int code) {
            scanning = false;
            state("Scan failed (" + code + ")");
        }
    };

    void bondThenConnect() {
        if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
            connect();
        } else {
            state("Pairing (passkey " + key() + ")...");
            if (!device.createBond()) connect();   // fall back: pairing starts on first secure access
        }
    }

    void connect() {
        if (gatt != null) return;
        state("Connecting...");
        gatt = device.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK);
    }

    String key() {
        String k = eKey.getText().toString().trim();
        return k.isEmpty() ? "8989" : k;
    }

    /** Fills in the passkey automatically when the ESP32 asks for it. */
    final BroadcastReceiver pairRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null || device == null || !d.getAddress().equals(device.getAddress())) return;

            if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(i.getAction())) {
                log("Pairing request - sending passkey " + key());
                try {
                    if (d.setPin(key().getBytes(StandardCharsets.UTF_8)) && isOrderedBroadcast()) abortBroadcast();
                } catch (Exception e) {
                    log("Auto passkey failed - type " + key() + " in the popup");
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                int s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                int prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
                if (s == BluetoothDevice.BOND_BONDED) {
                    log("Paired OK");
                    ui.postDelayed(() -> connect(), 500);
                } else if (s == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING) {
                    state("Pairing failed - check passkey");
                    log("Pairing failed. Check passkey, or forget the device in phone Bluetooth settings.");
                    ui.post(() -> bConnect.setText("Connect"));
                }
            }
        }
    };

    // ================================================================
    //  GATT operation queue (Android allows only one at a time)
    // ================================================================
    void enqueue(Runnable r) {
        synchronized (ops) { ops.add(r); }
        next();
    }

    void next() {
        Runnable r;
        synchronized (ops) {
            if (opBusy || ops.isEmpty()) return;
            opBusy = true;
            r = ops.poll();
        }
        r.run();
    }

    void opDone() {
        synchronized (ops) { opBusy = false; }
        next();
    }

    void resetOps() {
        synchronized (ops) { ops.clear(); opBusy = false; }
    }

    void send(String cmd) {
        cmd = cmd.trim();
        if (cmd.isEmpty()) return;
        if (!ready || gatt == null || rxChr == null) { toast("Not connected"); return; }
        final byte[] data = cmd.getBytes(StandardCharsets.UTF_8);
        final String shown = cmd;
        if (!cmd.equals("GET")) log("> " + shown);
        enqueue(() -> {
            boolean ok;
            if (gatt == null) { opDone(); return; }
            if (Build.VERSION.SDK_INT >= 33) {
                ok = gatt.writeCharacteristic(rxChr, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                        == BluetoothStatusCodes.SUCCESS;
            } else {
                rxChr.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                rxChr.setValue(data);
                ok = gatt.writeCharacteristic(rxChr);
            }
            if (!ok) { log("write failed: " + shown); opDone(); }
        });
    }

    void setPhy(int mask, int option, int espPhy) {
        if (gatt == null || !ready) { toast("Not connected"); return; }
        if (mask == BluetoothDevice.PHY_LE_CODED_MASK && !adapter.isLeCodedPhySupported()) {
            toast("This phone does not support Long Range");
            return;
        }
        gatt.setPreferredPhy(mask, mask, option);
        send("SET phy " + espPhy);
        log("Asked for " + phyName(espPhy) + (option == BluetoothDevice.PHY_OPTION_S8 ? " S8" : option == BluetoothDevice.PHY_OPTION_S2 ? " S2" : ""));
    }

    void priority(int p, String name) {
        if (gatt == null || !ready) { toast("Not connected"); return; }
        log("Connection priority: " + name + (gatt.requestConnectionPriority(p) ? "" : " (refused)"));
    }

    /** Every 1.5 s: read RSSI; every 4.5 s: ask ESP for status. */
    int pollCount = 0;
    final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (ready && gatt != null) {
                enqueue(() -> {
                    if (gatt == null || !gatt.readRemoteRssi()) opDone();
                });
                if (pollCount++ % 3 == 0) send("GET");
            }
            ui.postDelayed(this, 1500);
        }
    };

    // ================================================================
    //  GATT callbacks
    // ================================================================
    final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                state("Connected - setting up...");
                ui.post(() -> bConnect.setText("Disconnect"));
                g.requestMtu(247);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                ready = false;
                resetOps();
                g.close();
                if (g == gatt) gatt = null;
                rxChr = null;
                showLink();
                String why = (status == 5 || status == 137 || status == 15)
                        ? " (security error - forget the device in phone Bluetooth settings and pair again)" : "";
                state("Disconnected" + why);
                log("Disconnected, status " + status);
                ui.post(() -> bConnect.setText("Connect"));
                if (!userDisconnect) {
                    log("Reconnecting in 3 s...");
                    ui.postDelayed(() -> { if (gatt == null && !userDisconnect) startScan(); }, 3000);
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int m, int status) {
            mtu = m;
            g.discoverServices();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService s = g.getService(SVC);
            if (s == null) { state("Wrong device (service missing)"); g.disconnect(); return; }
            rxChr = s.getCharacteristic(RX);
            BluetoothGattCharacteristic tx = s.getCharacteristic(TX);
            if (rxChr == null || tx == null) { state("Wrong firmware"); g.disconnect(); return; }

            g.setCharacteristicNotification(tx, true);
            BluetoothGattDescriptor d = tx.getDescriptor(CCCD);
            if (d != null) {
                enqueue(() -> {
                    boolean ok;
                    byte[] v = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                    if (Build.VERSION.SDK_INT >= 33) ok = g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS;
                    else { d.setValue(v); ok = g.writeDescriptor(d); }
                    if (!ok) opDone();
                });
            }
            ready = true;
            state("Connected to " + device.getName());
            g.readPhy();
            send("GET");
            showLink();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) log("Notify setup failed (" + status + ")");
            opDone();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) log("Command failed (" + status + ")");
            opDone();
        }

        @Override
        public void onReadRemoteRssi(BluetoothGatt g, int r, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) { rssi = r; showLink(); }
            opDone();
        }

        @Override
        public void onPhyUpdate(BluetoothGatt g, int tx, int rx, int status) {
            txPhy = tx; rxPhy = rx;
            log("PHY now TX " + phyName(tx) + " / RX " + phyName(rx));
            showLink();
        }

        @Override
        public void onPhyRead(BluetoothGatt g, int tx, int rx, int status) {
            txPhy = tx; rxPhy = rx;
            showLink();
        }

        // Android 13+
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            onData(value);
        }

        // Android 8 - 12
        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            onData(c.getValue());
        }
    };

    // ================================================================
    //  Replies from the ESP32 (JSON lines)
    // ================================================================
    void onData(byte[] v) {
        if (v == null) return;
        synchronized (inBuf) {
            inBuf.append(new String(v, StandardCharsets.UTF_8));
            int nl;
            while ((nl = inBuf.indexOf("\n")) >= 0) {
                String line = inBuf.substring(0, nl).trim();
                inBuf.delete(0, nl + 1);
                if (!line.isEmpty()) ui.post(() -> handleLine(line));
            }
            if (inBuf.length() > 4000) inBuf.setLength(0);
        }
    }

    void handleLine(String line) {
        try {
            JSONObject o = new JSONObject(line);
            String t = o.optString("t");
            switch (t) {
                case "st": showStatus(o); break;
                case "scan": showScan(o); break;
                case "err": log("ESP error: " + o.optString("msg")); toast(o.optString("msg")); break;
                case "msg": log("ESP: " + o.optString("msg")); break;
                default: log(line);
            }
        } catch (Exception e) {
            log("? " + line);
        }
    }

    void showStatus(JSONObject o) {
        String[] modes = {"802.11b", "802.11b/g", "802.11b/g/n"};
        int wm = o.optInt("wmode", 2);
        StringBuilder s = new StringBuilder();
        boolean wifi = o.optInt("wifi") == 1;
        s.append("Wi-Fi     : ").append(wifi ? "ON" : "OFF").append('\n');
        if (wifi) {
            s.append("Hotspot   : ").append(o.optString("ssid")).append(o.optInt("open") == 1 ? " (open)" : "").append('\n');
            s.append("Channel   : ").append(o.optInt("ch")).append('\n');
            s.append("TX power  : ").append(o.optDouble("wtx")).append(" dBm\n");
            s.append("Mode      : ").append(wm >= 0 && wm < 3 ? modes[wm] : "?").append('\n');
            JSONArray cl = o.optJSONArray("cl");
            s.append("Clients   : ");
            if (cl == null || cl.length() == 0) s.append("none");
            else for (int i = 0; i < cl.length(); i++) s.append(cl.optInt(i)).append(" dBm  ");
            s.append('\n');
        }
        s.append("BLE name  : ").append(o.optString("name")).append('\n');
        s.append("BLE TX    : ").append(o.optInt("btx")).append(" dBm\n");
        s.append("Passkey   : ").append(o.optLong("key")).append('\n');
        if (o.has("txphy")) {
            s.append("ESP PHY   : TX ").append(phyName(o.optInt("txphy")))
                    .append(" / RX ").append(phyName(o.optInt("rxphy"))).append('\n');
        }
        s.append("Temp      : ").append(o.optDouble("temp")).append(" C\n");
        s.append("Free RAM  : ").append(o.optInt("heap")).append(" KB\n");
        s.append("Uptime    : ").append(o.optLong("up")).append(" s\n");
        s.append("Firmware  : ").append(o.optString("fw"));
        tEsp.setText(s.toString());

        // keep the app's passkey in sync with the board
        String k = String.valueOf(o.optLong("key", 8989));
        if (!k.equals(eKey.getText().toString().trim()) && !eKey.hasFocus()) {
            eKey.setText(k);
            prefs.edit().putString("key", k).apply();
            log("Passkey saved in app: " + k);
        }
    }

    void showScan(JSONObject o) {
        if (o.has("err")) { toast(o.optString("err")); return; }
        JSONArray a = o.optJSONArray("list");
        if (a == null || a.length() == 0) { toast("No networks found"); return; }
        String[] items = new String[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject n = a.optJSONObject(i);
            items[i] = n.optString("s") + "   " + n.optInt("r") + " dBm   ch " + n.optInt("c");
        }
        new AlertDialog.Builder(this).setTitle("Wi-Fi seen by ESP32").setItems(items, null)
                .setPositiveButton("OK", null).show();
    }
}
