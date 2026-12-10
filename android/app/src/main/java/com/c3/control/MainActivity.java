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
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * C3 Control v2
 * Phone <-> ESP32 by Bluetooth (passkey) or Wi-Fi (TCP 8989 on the ESP hotspot).
 * Chat with other boards; every message shows the route it took.
 */
@SuppressLint("MissingPermission")
public class MainActivity extends Activity {

    static final UUID SVC = UUID.fromString("c3c30001-8989-4c3c-a000-00000000c3c3");
    static final UUID RX = UUID.fromString("c3c30002-8989-4c3c-a000-00000000c3c3");
    static final UUID TX = UUID.fromString("c3c30003-8989-4c3c-a000-00000000c3c3");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int APP_PORT = 8989;

    final Handler ui = new Handler(Looper.getMainLooper());
    SharedPreferences prefs;

    // ---- Bluetooth ----
    BluetoothAdapter adapter;
    BluetoothLeScanner scanner;
    BluetoothDevice device;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic rxChr;
    boolean scanning = false;
    boolean ready = false;          // Bluetooth link ready
    boolean userDisconnect = false;
    String switchTo = null;         // address of a nearer ESP32 to move to
    int switchVotes = 0;
    int mtu = 23, rssi = 0, txPhy = 1, rxPhy = 1;
    final Map<String, int[]> seen = new HashMap<>();   // addr -> {rssi, time/1000}
    final Map<String, String> seenName = new HashMap<>();
    boolean pickScheduled = false;

    // ---- Wi-Fi ----
    final ExecutorService io = Executors.newSingleThreadExecutor();
    volatile Socket tcpSock;
    volatile OutputStream tcpOut;
    volatile boolean tcpUp = false;
    volatile String tcpHost = "";

    final StringBuilder inBuf = new StringBuilder();
    final ArrayDeque<Runnable> ops = new ArrayDeque<>();
    boolean opBusy = false;

    int myBoard = 0;

    // ---- UI ----
    LinearLayout root;
    TextView tState, tPhone, tLink, tEsp, tLog, tChat, tPeers;
    Button bConnect;
    EditText eKey, eTo, eMsg;
    CheckBox cAuto;
    final List<String> logLines = new ArrayList<>();
    final List<String> chatLines = new ArrayList<>();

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
        ui.postDelayed(wifiProbe, 1000);
        ui.postDelayed(nearestCheck, 3000);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        try { unregisterReceiver(pairRx); } catch (Exception ignored) { }
        stopScan();
        closeTcp();
        io.shutdownNow();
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
    public void onRequestPermissionsResult(int code, String[] p, int[] r) { showPhoneInfo(); }

    // ================================================================
    //  UI
    // ================================================================
    void buildUi() {
        ScrollView sv = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root);
        setContentView(sv);

        root.addView(text("C3 Control", 22, true));
        tState = text("Not connected", 16, true);
        tState.setTextColor(Color.rgb(255, 170, 0));
        root.addView(tState);

        eKey = edit(prefs.getString("key", "8989"), InputType.TYPE_CLASS_NUMBER);
        bConnect = btn("Connect", v -> onConnectClick());
        root.addView(row(text("Passkey", 14, false), eKey, bConnect));
        cAuto = new CheckBox(this);
        cAuto.setText("Auto-switch to nearest ESP32");
        cAuto.setChecked(prefs.getBoolean("auto", true));
        cAuto.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean("auto", on).apply());
        root.addView(cAuto);

        // --- chat ---
        section("Chat between boards");
        tPeers = text("Boards: -", 14, false);
        root.addView(tPeers);
        eTo = edit(prefs.getString("to", ""), InputType.TYPE_CLASS_NUMBER);
        eTo.setHint("to #");
        eMsg = edit("", InputType.TYPE_CLASS_TEXT);
        eMsg.setHint("message");
        Button bSend = btn("Send", v -> sendChat());
        LinearLayout r = new LinearLayout(this);
        r.addView(eTo, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r.addView(eMsg, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 3f));
        r.addView(bSend, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f));
        root.addView(r);
        tChat = text("", 14, false);
        root.addView(tChat);

        // --- phone ---
        section("Phone link");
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
        root.addView(row(btn("Bluetooth settings", v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))),
                btn("Wi-Fi settings", v -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)))));

        // --- ESP Wi-Fi ---
        section("ESP32 Wi-Fi");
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

        // --- ESP Bluetooth / board ---
        section("ESP32 Bluetooth & board");
        root.addView(row(
                choice("BLE TX power", new String[]{"-12", "-9", "-6", "-3", "0", "3", "6", "9"}, null, "btx", " dBm"),
                btn("Unpair all", v -> confirm("Remove all paired phones from the ESP32? Also forget it in phone Bluetooth settings.", () -> send("UNPAIR"))),
                btn("Restart", v -> send("RESTART"))));
        EditText eId = edit("", InputType.TYPE_CLASS_NUMBER);
        eId.setHint("board ID 1-200 (restart)");
        root.addView(row(eId, btn("Set", v -> sendText("id", eId))));
        EditText eName = edit("", InputType.TYPE_CLASS_TEXT);
        eName.setHint("BLE name (restart)");
        root.addView(row(eName, btn("Set", v -> sendText("name", eName))));
        EditText eNewKey = edit("", InputType.TYPE_CLASS_NUMBER);
        eNewKey.setHint("new passkey (0-999999)");
        root.addView(row(eNewKey, btn("Set", v -> sendText("key", eNewKey))));

        section("ESP32 status");
        tEsp = text("-", 14, false);
        tEsp.setTypeface(Typeface.MONOSPACE);
        root.addView(tEsp);

        section("Log (how data travels)");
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
        if (key.equals("name") || key.equals("id")) toast("Press Restart to use it");
    }

    void confirm(String msg, Runnable r) {
        new AlertDialog.Builder(this).setMessage(msg)
                .setPositiveButton("Yes", (d, i) -> r.run())
                .setNegativeButton("No", null).show();
    }

    void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }

    void log(String s) {
        ui.post(() -> {
            logLines.add(0, s);
            while (logLines.size() > 60) logLines.remove(logLines.size() - 1);
            tLog.setText(String.join("\n", logLines));
        });
    }

    void chat(String s) {
        ui.post(() -> {
            chatLines.add(0, s);
            while (chatLines.size() > 60) chatLines.remove(chatLines.size() - 1);
            tChat.setText(String.join("\n", chatLines));
        });
    }

    void state(String s) { ui.post(() -> tState.setText(s)); }

    boolean connected() { return ready || tcpUp; }

    String phoneLink() {
        if (tcpUp && ready) return "Wi-Fi + Bluetooth";
        if (tcpUp) return "Wi-Fi";
        if (ready) return "Bluetooth";
        return "none";
    }

    void updateState() {
        if (tcpUp || ready) state("Connected to board #" + (myBoard > 0 ? myBoard : "?") + " by " + phoneLink());
    }

    void showPhoneInfo() {
        if (adapter == null) { tPhone.setText("This phone has no Bluetooth"); return; }
        tPhone.setText("Long Range (LE Coded): " + yes(adapter.isLeCodedPhySupported())
                + "\n2M speed: " + yes(adapter.isLe2MPhySupported())
                + "\nBluetooth on: " + yes(adapter.isEnabled()));
    }

    static String yes(boolean b) { return b ? "YES" : "NO"; }

    static String phyName(int p) { return p == 1 ? "1M" : p == 2 ? "2M" : p == 3 ? "LR (Coded)" : "?"; }

    static String viaName(String v) {
        switch (v) {
            case "wifi": return "Wi-Fi (near)";
            case "espnow": return "ESP-NOW (far)";
            case "lost": return "lost";
            case "off": return "radio off";
            default: return v;
        }
    }

    void showLink() {
        ui.post(() -> tLink.setText("Phone link: " + phoneLink()
                + (tcpUp ? "\nWi-Fi: " + tcpHost + ":" + APP_PORT : "")
                + (ready ? "\nBluetooth: RSSI " + rssi + " dBm | TX " + phyName(txPhy) + " | RX " + phyName(rxPhy) + " | MTU " + mtu : "")));
    }

    // ================================================================
    //  Bluetooth: scan, pick nearest, pair, connect
    // ================================================================
    void onConnectClick() {
        prefs.edit().putString("key", eKey.getText().toString().trim()).apply();
        if (gatt != null || scanning) {
            userDisconnect = true;
            switchTo = null;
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
        if (adapter == null || scanning) return;
        if (!hasPermissions()) { askPermissions(); return; }
        if (!adapter.isEnabled()) { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); return; }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;
        ScanFilter filter = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SVC)).build();
        ScanSettings set = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanning = true;
        scanner.startScan(Collections.singletonList(filter), set, scanCb);
        if (gatt == null) {
            state("Searching for ESP32...");
            ui.post(() -> bConnect.setText("Stop"));
            ui.postDelayed(scanTimeout, 15000);
        }
    }

    final Runnable scanTimeout = () -> {
        if (scanning && gatt == null) {
            stopScan();
            state(tcpUp ? "No Bluetooth ESP32 found (Wi-Fi link active)" : "ESP32 not found - is it powered?");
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
            String a = r.getDevice().getAddress();
            synchronized (seen) {
                seen.put(a, new int[]{r.getRssi(), (int) (System.currentTimeMillis() / 1000)});
                String n = r.getDevice().getName();
                if (n != null) seenName.put(a, n);
            }
            if (gatt == null && !pickScheduled) {
                pickScheduled = true;
                ui.postDelayed(pickNearest, 1500);   // collect a moment, then take the strongest
            }
        }

        @Override
        public void onScanFailed(int code) {
            scanning = false;
            log("Bluetooth scan failed (" + code + ")");
        }
    };

    /** Best (strongest) ESP32 seen in the last 5 s, except the one we use now. */
    String bestOther(int[] outRssi) {
        String best = null;
        int bestR = -999, now = (int) (System.currentTimeMillis() / 1000);
        String cur = device != null && gatt != null ? device.getAddress() : "";
        synchronized (seen) {
            for (Map.Entry<String, int[]> e : seen.entrySet()) {
                if (e.getKey().equals(cur) || now - e.getValue()[1] > 5) continue;
                if (e.getValue()[0] > bestR) { bestR = e.getValue()[0]; best = e.getKey(); }
            }
        }
        if (outRssi != null) outRssi[0] = bestR;
        return best;
    }

    final Runnable pickNearest = () -> {
        pickScheduled = false;
        if (gatt != null) return;
        int[] r = new int[1];
        String a = bestOther(r);
        if (a == null) return;
        ui.removeCallbacks(scanTimeout);
        if (!cAuto.isChecked()) stopScan();
        device = adapter.getRemoteDevice(a);
        log("Nearest ESP32: " + name(a) + " " + r[0] + " dBm");
        bondThenConnect();
    };

    String name(String addr) {
        synchronized (seen) {
            String n = seenName.get(addr);
            return n != null ? n : addr;
        }
    }

    /** While connected: move to another ESP32 if it is clearly stronger (10 dB, twice in a row). */
    final Runnable nearestCheck = new Runnable() {
        @Override
        public void run() {
            if (cAuto.isChecked() && ready && gatt != null && switchTo == null) {
                if (!scanning) startScan();
                int[] r = new int[1];
                String a = bestOther(r);
                if (a != null && r[0] > rssi + 10) {
                    if (++switchVotes >= 2) {
                        log("Switching to nearer " + name(a) + " (" + r[0] + " dBm vs " + rssi + " dBm)");
                        chat("-- moving to nearer board " + name(a));
                        switchTo = a;
                        userDisconnect = true;
                        gatt.disconnect();
                    }
                } else switchVotes = 0;
            }
            ui.postDelayed(this, 3000);
        }
    };

    void bondThenConnect() {
        if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
            connect();
        } else {
            state("Pairing (passkey " + key() + ")...");
            if (!device.createBond()) connect();
        }
    }

    void connect() {
        if (gatt != null) return;
        state("Connecting to " + name(device.getAddress()) + "...");
        gatt = device.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK);
    }

    String key() {
        String k = eKey.getText().toString().trim();
        return k.isEmpty() ? "8989" : k;
    }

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
    //  Wi-Fi: phone joined an ESP32 hotspot -> TCP to x.x.x.1:8989
    // ================================================================
    final Runnable wifiProbe = new Runnable() {
        @Override
        public void run() {
            if (!tcpUp) io.execute(() -> tryTcp());
            ui.postDelayed(this, 4000);
        }
    };

    @SuppressWarnings("deprecation")
    void tryTcp() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) continue;
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress a = la.getAddress();
                if (!(a instanceof Inet4Address)) continue;
                byte[] b = a.getAddress();
                String gw = (b[0] & 255) + "." + (b[1] & 255) + "." + (b[2] & 255) + ".1";
                try {
                    Socket s = n.getSocketFactory().createSocket();
                    s.connect(new InetSocketAddress(gw, APP_PORT), 1500);
                    s.setTcpNoDelay(true);
                    tcpSock = s;
                    tcpOut = s.getOutputStream();
                    tcpHost = gw;
                    tcpUp = true;
                    log("Wi-Fi link up: phone -> " + gw + ":" + APP_PORT);
                    showLink();
                    startTcpReader(s);
                    tcpWrite("GET");
                    return;
                } catch (Exception ignored) {
                    // not an ESP32 hotspot
                }
            }
        }
    }

    void startTcpReader(Socket s) {
        new Thread(() -> {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    final String l = line.trim();
                    if (!l.isEmpty()) ui.post(() -> handleLine(l, "Wi-Fi"));
                }
            } catch (Exception ignored) { }
            if (s == tcpSock) {
                closeTcp();
                log("Wi-Fi link down");
            }
        }).start();
    }

    void tcpWrite(String cmd) {
        try {
            OutputStream o = tcpOut;
            if (o == null) return;
            o.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            o.flush();
        } catch (Exception e) {
            closeTcp();
            log("Wi-Fi send failed");
        }
    }

    void closeTcp() {
        tcpUp = false;
        tcpOut = null;
        Socket s = tcpSock;
        tcpSock = null;
        if (s != null) try { s.close(); } catch (Exception ignored) { }
        showLink();
        updateState();
    }

    // ================================================================
    //  Sending (Wi-Fi first, else Bluetooth)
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

    void resetOps() { synchronized (ops) { ops.clear(); opBusy = false; } }

    void send(String cmd) {
        cmd = cmd.trim().replace('\n', ' ');
        if (cmd.isEmpty()) return;
        if (!connected()) { toast("Not connected"); return; }
        final String c = cmd;
        if (!c.equals("GET")) log("> " + c + "   [phone -> ESP by " + (tcpUp ? "Wi-Fi" : "Bluetooth") + "]");
        if (tcpUp) { io.execute(() -> tcpWrite(c)); return; }
        if (gatt == null || rxChr == null) return;
        final byte[] data = c.getBytes(StandardCharsets.UTF_8);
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
            if (!ok) { log("Bluetooth write failed: " + c); opDone(); }
        });
    }

    void sendChat() {
        String to = eTo.getText().toString().trim();
        String m = eMsg.getText().toString().trim();
        if (to.isEmpty()) { toast("Type the board # to send to (0 = all)"); return; }
        if (m.isEmpty()) return;
        if (!connected()) { toast("Not connected"); return; }
        prefs.edit().putString("to", to).apply();
        chat("me -> #" + to + ": " + m);
        send("MSG " + to + " " + m);
        eMsg.setText("");
    }

    void setPhy(int mask, int option, int espPhy) {
        if (gatt == null || !ready) { toast("Bluetooth not connected"); return; }
        if (mask == BluetoothDevice.PHY_LE_CODED_MASK && !adapter.isLeCodedPhySupported()) {
            toast("This phone does not support Long Range");
            return;
        }
        gatt.setPreferredPhy(mask, mask, option);
        send("SET phy " + espPhy);
        log("Asked for " + phyName(espPhy));
    }

    void priority(int p, String name) {
        if (gatt == null || !ready) { toast("Bluetooth not connected"); return; }
        log("Connection priority: " + name + (gatt.requestConnectionPriority(p) ? "" : " (refused)"));
    }

    int pollCount = 0;
    final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (ready && gatt != null) {
                enqueue(() -> { if (gatt == null || !gatt.readRemoteRssi()) opDone(); });
            }
            if (connected() && pollCount++ % 3 == 0) send("GET");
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
                log("Bluetooth disconnected, status " + status);
                if (switchTo != null) {
                    String a = switchTo;
                    switchTo = null;
                    switchVotes = 0;
                    userDisconnect = false;
                    ui.postDelayed(() -> {
                        device = adapter.getRemoteDevice(a);
                        bondThenConnect();
                    }, 500);
                    return;
                }
                String why = (status == 5 || status == 137 || status == 15)
                        ? " (security error - forget the device in phone Bluetooth settings and pair again)" : "";
                state(tcpUp ? "Bluetooth off, Wi-Fi link still on" : "Disconnected" + why);
                ui.post(() -> bConnect.setText("Connect"));
                if (!userDisconnect) {
                    ui.postDelayed(() -> { if (gatt == null && !userDisconnect) { stopScan(); startScan(); } }, 3000);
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
            log("Bluetooth link up: phone -> " + name(device.getAddress()));
            g.readPhy();
            send("GET");
            showLink();
            updateState();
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
            log("Bluetooth PHY now TX " + phyName(tx) + " / RX " + phyName(rx));
            showLink();
        }

        @Override
        public void onPhyRead(BluetoothGatt g, int tx, int rx, int status) {
            txPhy = tx; rxPhy = rx;
            showLink();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            onBleData(value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            onBleData(c.getValue());
        }
    };

    void onBleData(byte[] v) {
        if (v == null) return;
        synchronized (inBuf) {
            inBuf.append(new String(v, StandardCharsets.UTF_8));
            int nl;
            while ((nl = inBuf.indexOf("\n")) >= 0) {
                String line = inBuf.substring(0, nl).trim();
                inBuf.delete(0, nl + 1);
                // the same reply also comes over Wi-Fi when both links are up
                if (!line.isEmpty() && !tcpUp) ui.post(() -> handleLine(line, "Bluetooth"));
            }
            if (inBuf.length() > 4000) inBuf.setLength(0);
        }
    }

    // ================================================================
    //  Replies from the ESP32
    // ================================================================
    void handleLine(String line, String phoneVia) {
        try {
            JSONObject o = new JSONObject(line);
            switch (o.optString("t")) {
                case "st": showStatus(o); break;
                case "scan": showScan(o); break;
                case "err": log("ESP error: " + o.optString("msg")); toast(o.optString("msg")); break;
                case "msg": log("ESP: " + o.optString("msg")); break;
                case "chat": {
                    int from = o.optInt("from");
                    chat("#" + from + (o.optInt("to") == 0 ? " (to all)" : "") + ": " + o.optString("text"));
                    log("<- msg " + o.optInt("mid") + " from #" + from + ": board #" + from + " -> "
                            + viaName(o.optString("via")) + rssiTxt(o) + " -> board #" + myBoard
                            + " -> phone by " + phoneVia);
                    break;
                }
                case "sent": {
                    log("-> msg " + o.optInt("mid") + ": phone -> board #" + myBoard + " -> "
                            + viaName(o.optString("via")) + " -> #" + o.optInt("to") + " ... waiting");
                    break;
                }
                case "ack": {
                    String r = "delivered to #" + o.optInt("from") + " in " + o.optLong("ms") + " ms ("
                            + viaName(o.optString("via")) + rssiTxt(o) + ")";
                    chat("   ✓ " + r);
                    log("OK msg " + o.optInt("mid") + " " + r);
                    break;
                }
                case "link": {
                    String s = "Board #" + o.optInt("peer") + " link: " + viaName(o.optString("via")) + rssiTxt(o);
                    chat("-- " + s);
                    log(s);
                    break;
                }
                default: log(line);
            }
        } catch (Exception e) {
            log("? " + line);
        }
    }

    static String rssiTxt(JSONObject o) {
        int r = o.optInt("rssi", 0);
        return r != 0 ? ", " + r + " dBm" : "";
    }

    void showStatus(JSONObject o) {
        myBoard = o.optInt("id", 0);
        updateState();
        String[] modes = {"802.11b", "802.11b/g", "802.11b/g/n"};
        int wm = o.optInt("wmode", 2);
        StringBuilder s = new StringBuilder();
        boolean wifi = o.optInt("wifi") == 1;
        s.append("Board ID  : #").append(myBoard).append('\n');
        s.append("Wi-Fi     : ").append(wifi ? "ON" : "OFF").append('\n');
        if (wifi) {
            s.append("Hotspot   : ").append(o.optString("ssid")).append(o.optInt("open") == 1 ? " (open)" : "")
                    .append("  ").append(o.optString("ip")).append('\n');
            s.append("Channel   : ").append(o.optInt("ch")).append('\n');
            s.append("TX power  : ").append(o.optDouble("wtx")).append(" dBm\n");
            s.append("Mode      : ").append(wm >= 0 && wm < 3 ? modes[wm] : "?").append('\n');
            JSONArray cl = o.optJSONArray("cl");
            s.append("Phones    : ");
            if (cl == null || cl.length() == 0) s.append("none");
            else for (int i = 0; i < cl.length(); i++) s.append(cl.optInt(i)).append(" dBm  ");
            s.append('\n');
        }
        s.append("BLE name  : ").append(o.optString("name")).append('\n');
        s.append("BLE TX    : ").append(o.optInt("btx")).append(" dBm\n");
        s.append("Passkey   : ").append(o.optLong("key")).append('\n');
        s.append("Temp      : ").append(o.optDouble("temp")).append(" C\n");
        s.append("Free RAM  : ").append(o.optInt("heap")).append(" KB\n");
        s.append("Uptime    : ").append(o.optLong("up")).append(" s\n");
        s.append("Firmware  : ").append(o.optString("fw"));
        tEsp.setText(s.toString());

        // other boards
        JSONArray pa = o.optJSONArray("peers");
        StringBuilder p = new StringBuilder("This board: #" + myBoard + "\nOther boards: ");
        int firstPeer = 0;
        if (pa == null || pa.length() == 0) p.append("none seen yet");
        else {
            for (int i = 0; i < pa.length(); i++) {
                JSONObject q = pa.optJSONObject(i);
                if (q == null) continue;
                if (firstPeer == 0 && !"lost".equals(q.optString("via"))) firstPeer = q.optInt("id");
                p.append("\n  #").append(q.optInt("id")).append("  ").append(viaName(q.optString("via")));
                if (!"lost".equals(q.optString("via"))) p.append("  ").append(q.optInt("rssi")).append(" dBm");
            }
        }
        tPeers.setText(p.toString());
        if (eTo.getText().toString().trim().isEmpty() && firstPeer > 0) eTo.setText(String.valueOf(firstPeer));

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
