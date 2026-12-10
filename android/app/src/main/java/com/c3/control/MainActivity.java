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
import android.graphics.drawable.GradientDrawable;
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
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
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
 * C3 Control v3 - private peer-to-peer chat and control for ESP32-C3 boards.
 * Tabs: Chat, Boards, Packets, Settings. No extra libraries.
 */
@SuppressLint("MissingPermission")
public class MainActivity extends Activity {

    static final UUID SVC = UUID.fromString("c3c30001-8989-4c3c-a000-00000000c3c3");
    static final UUID RX = UUID.fromString("c3c30002-8989-4c3c-a000-00000000c3c3");
    static final UUID TX = UUID.fromString("c3c30003-8989-4c3c-a000-00000000c3c3");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int APP_PORT = 8989;
    static final String DEFAULT_NETKEY = "c3-net-change-me";

    // colours
    static final int BG = Color.rgb(21, 27, 34), CARD = Color.rgb(28, 36, 46), TXT = Color.rgb(230, 237, 243);
    static final int DIM = Color.rgb(139, 152, 165), BLUE = Color.rgb(31, 111, 235), ACC = Color.rgb(88, 166, 255);
    static final int GREEN = Color.rgb(126, 231, 135), ORANGE = Color.rgb(240, 179, 91), RED = Color.rgb(255, 123, 114);

    final Handler ui = new Handler(Looper.getMainLooper());
    SharedPreferences prefs;

    // Bluetooth
    BluetoothAdapter adapter;
    BluetoothLeScanner scanner;
    BluetoothDevice device;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic rxChr;
    boolean scanning = false, ready = false, userDisconnect = false, pickScheduled = false;
    String switchTo = null;
    int switchVotes = 0, mtu = 23, rssi = 0, txPhy = 1, rxPhy = 1;
    final Map<String, int[]> seen = new HashMap<>();
    final Map<String, String> seenName = new HashMap<>();
    final StringBuilder inBuf = new StringBuilder();
    final ArrayDeque<Runnable> ops = new ArrayDeque<>();
    boolean opBusy = false;

    // Wi-Fi
    final ExecutorService io = Executors.newSingleThreadExecutor();
    volatile Socket tcpSock;
    volatile OutputStream tcpOut;
    volatile boolean tcpUp = false;
    volatile String tcpHost = "";

    // network state
    String myBoard = "", myNick = "";
    JSONObject lastStatus;
    final Map<String, String> remoteInfo = new HashMap<>();   // board id -> last remote reply
    String chatTo = "0";
    final ArrayDeque<TextView> waitingSent = new ArrayDeque<>();
    final Map<Integer, TextView> bubbleByMid = new HashMap<>();
    final List<JSONObject> packets = new ArrayList<>();
    String pktFilter = "all";
    boolean monOn = false;

    // UI
    LinearLayout root, chatList, boardsList, pktList, setPage;
    ScrollView chatScroll;
    View[] pages = new View[4];
    Button[] navBtns = new Button[4];
    TextView tState, tNet, tPhone, tLink, tLog;
    Button bConnect, bTo, bMon;
    EditText eKey, eMsg, eName, eNet;
    CheckBox cAuto, cLr;
    final List<String> logLines = new ArrayList<>();

    // ================================================================
    //  Lifecycle
    // ================================================================
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("c3", MODE_PRIVATE);
        chatTo = prefs.getString("to", "0");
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
        for (String p : perms) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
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
    //  UI building
    // ================================================================
    void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        setContentView(root);

        LinearLayout head = vbox();
        head.setPadding(dp(14), dp(10), dp(14), dp(8));
        head.addView(text("C3 Control", 21, true, TXT));
        tState = text("Not connected", 13, false, ORANGE);
        head.addView(tState);
        root.addView(head);

        FrameLayout content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));
        pages[0] = buildChat();
        pages[1] = scrollOf(boardsList = vbox());
        pages[2] = buildPackets();
        pages[3] = scrollOf(setPage = vbox());
        buildSettings();
        for (View v : pages) content.addView(v, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout nav = new LinearLayout(this);
        nav.setBackgroundColor(Color.rgb(17, 22, 28));
        String[] names = {"💬 Chat", "📡 Boards", "🧾 Packets", "⚙ Settings"};
        for (int i = 0; i < 4; i++) {
            final int k = i;
            Button b = flatBtn(names[i], v -> showPage(k));
            navBtns[i] = b;
            nav.addView(b, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        root.addView(nav);
        showPage(prefs.getString("netkey", "").isEmpty() ? 3 : 0);
        renderBoards();
    }

    void showPage(int k) {
        for (int i = 0; i < 4; i++) {
            pages[i].setVisibility(i == k ? View.VISIBLE : View.GONE);
            navBtns[i].setTextColor(i == k ? ACC : DIM);
        }
    }

    View buildChat() {
        LinearLayout page = vbox();
        page.setPadding(dp(10), 0, dp(10), 0);
        tNet = text("Network: -", 12, false, DIM);
        tNet.setGravity(Gravity.CENTER);
        page.addView(tNet);
        bTo = btn("To: everyone ▾", v -> pickTarget());
        page.addView(bTo);
        updateToButton();
        chatList = vbox();
        chatScroll = scrollOf(chatList);
        page.addView(chatScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        LinearLayout in = new LinearLayout(this);
        eMsg = edit("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        eMsg.setHint("Message…");
        in.addView(eMsg, new LinearLayout.LayoutParams(0, -2, 3f));
        in.addView(btn("Send", v -> sendChat()), new LinearLayout.LayoutParams(0, -2, 1.2f));
        page.addView(in);
        return page;
    }

    View buildPackets() {
        LinearLayout page = vbox();
        page.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout r = new LinearLayout(this);
        bMon = btn("▶ Start monitor", v -> toggleMon());
        r.addView(bMon, new LinearLayout.LayoutParams(0, -2, 2f));
        r.addView(btn("Clear", v -> { packets.clear(); renderPackets(); }), new LinearLayout.LayoutParams(0, -2, 1f));
        page.addView(r);
        LinearLayout fl = new LinearLayout(this);
        String[][] filters = {{"all", "All"}, {"M", "Chat"}, {"C", "Cmd"}, {"H", "Hello"}, {"rej", "Rejected"}};
        for (String[] f : filters) {
            fl.addView(flatBtn(f[1], v -> { pktFilter = f[0]; renderPackets(); }), new LinearLayout.LayoutParams(0, -2, 1f));
        }
        page.addView(fl);
        pktList = vbox();
        page.addView(scrollOf(pktList), new LinearLayout.LayoutParams(-1, 0, 1f));
        return page;
    }

    void buildSettings() {
        LinearLayout s = setPage;
        s.setPadding(dp(12), 0, dp(12), dp(20));

        section(s, "You");
        eName = edit(prefs.getString("name", "Me"), InputType.TYPE_CLASS_TEXT);
        s.addView(row(label("Your name"), eName, btn("Save", v -> {
            prefs.edit().putString("name", eName.getText().toString().trim()).apply();
            if (connected()) send("NAME " + myName());
        })));

        section(s, "Connect");
        eKey = edit(prefs.getString("key", "8989"), InputType.TYPE_CLASS_NUMBER);
        bConnect = btn("Connect", v -> onConnectClick());
        s.addView(row(label("Bluetooth passkey"), eKey, bConnect));
        cAuto = check("Auto-switch to nearest board", "auto", true);
        s.addView(cAuto);
        cLr = check("Use Bluetooth Long Range (S8) when possible", "lr", true);
        s.addView(cLr);
        s.addView(text("Wi-Fi: join a board's hotspot (C3-xxxx) in phone Wi-Fi settings - the app connects by itself.", 12, false, DIM));

        section(s, "Network key (private network)");
        eNet = edit(prefs.getString("netkey", DEFAULT_NETKEY), InputType.TYPE_CLASS_TEXT);
        s.addView(row(eNet, btn("Use in app", v -> {
            prefs.edit().putString("netkey", eNet.getText().toString().trim()).apply();
            toast("Saved. Wi-Fi link will log in with this key.");
            closeTcp();
        })));
        s.addView(row(btn("Set on this board", v -> setNetkey(false)), btn("Set on ALL boards", v -> setNetkey(true))));
        s.addView(text("All boards and Wi-Fi apps must use the same key. Boards with another key are rejected.", 12, false, DIM));

        section(s, "Phone link");
        tPhone = text("", 13, false, TXT);
        s.addView(tPhone);
        tLink = text("Link: -", 13, false, TXT);
        s.addView(tLink);
        s.addView(row(
                btn("1M", v -> setPhy(BluetoothDevice.PHY_LE_1M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED, 1)),
                btn("2M", v -> setPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED, 2)),
                btn("LR S2", v -> setPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S2, 3)),
                btn("LR S8", v -> setPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S8, 3))));
        s.addView(row(
                btn("Fast", v -> priority(BluetoothGatt.CONNECTION_PRIORITY_HIGH, "fast")),
                btn("Normal", v -> priority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, "normal")),
                btn("Battery", v -> priority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER, "low power"))));
        s.addView(row(btn("Bluetooth settings", v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))),
                btn("Wi-Fi settings", v -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)))));

        section(s, "This board - Wi-Fi");
        s.addView(row(btn("Wi-Fi ON", v -> send("SET wifi 1")), btn("Wi-Fi OFF", v -> confirm(
                "Wi-Fi off also stops the link to other boards. Continue?", () -> send("SET wifi 0"))),
                btn("Scan", v -> send("SCAN"))));
        s.addView(row(
                choice("TX power", new String[]{"2", "5", "8.5", "11", "13", "15", "17", "19.5", "20"}, null, "wtx", " dBm"),
                choice("Mode", new String[]{"802.11b (range)", "802.11b/g", "802.11b/g/n"}, new String[]{"0", "1", "2"}, "wmode", ""),
                choice("Channel", new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"}, null, "ch", "")));
        s.addView(setRow("hotspot name", "ssid", InputType.TYPE_CLASS_TEXT));
        s.addView(setRow("hotspot password (8+), - = open", "pass", InputType.TYPE_CLASS_TEXT));

        section(s, "This board - Bluetooth & identity");
        s.addView(row(
                choice("BLE TX", new String[]{"-12", "-9", "-6", "-3", "0", "3", "6", "9"}, null, "btx", " dBm"),
                choice("BLE Long Range", new String[]{"On", "Off"}, new String[]{"1", "0"}, "blelr", "")));
        s.addView(setRow("nickname (e.g. Gate)", "nick", InputType.TYPE_CLASS_TEXT));
        s.addView(setRow("Bluetooth name (restart)", "name", InputType.TYPE_CLASS_TEXT));
        s.addView(setRow("board ID hex (restart)", "id", InputType.TYPE_CLASS_TEXT));
        s.addView(setRow("new passkey 0-999999", "key", InputType.TYPE_CLASS_NUMBER));
        s.addView(row(choice("Web page", new String[]{"Off", "On"}, new String[]{"0", "1"}, "web", ""),
                btn("Unpair all", v -> confirm("Remove all paired phones from this board?", () -> send("UNPAIR"))),
                btn("Restart", v -> send("RESTART"))));

        section(s, "Log (how data travels)");
        EditText eCmd = edit("GET", InputType.TYPE_CLASS_TEXT);
        s.addView(row(eCmd, btn("Send", v -> send(eCmd.getText().toString()))));
        tLog = text("", 11, false, DIM);
        tLog.setTypeface(Typeface.MONOSPACE);
        s.addView(tLog);
    }

    // ---- small UI helpers ----
    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    ScrollView scrollOf(View v) {
        ScrollView sv = new ScrollView(this);
        sv.addView(v);
        return sv;
    }

    TextView text(String s, int sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(3), 0, dp(3));
        return t;
    }

    TextView label(String s) { return text(s, 13, false, DIM); }

    void section(LinearLayout parent, String s) {
        TextView t = text(s, 16, true, ACC);
        t.setPadding(0, dp(16), 0, dp(4));
        parent.addView(t);
    }

    Button btn(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    Button flatBtn(String s, View.OnClickListener l) {
        Button b = btn(s, l);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setTextColor(DIM);
        b.setTextSize(12);
        return b;
    }

    EditText edit(String s, int type) {
        EditText e = new EditText(this);
        e.setText(s);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setTextColor(TXT);
        e.setHintTextColor(DIM);
        return e;
    }

    CheckBox check(String s, String key, boolean def) {
        CheckBox c = new CheckBox(this);
        c.setText(s);
        c.setTextColor(TXT);
        c.setChecked(prefs.getBoolean(key, def));
        c.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean(key, on).apply());
        return c;
    }

    LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        for (View v : views) {
            float w = (v instanceof EditText) ? 2f : 1f;
            r.addView(v, new LinearLayout.LayoutParams(0, -2, w));
        }
        return r;
    }

    LinearLayout setRow(String hint, String key, int type) {
        EditText e = edit("", type);
        e.setHint(hint);
        return row(e, btn("Set", v -> {
            String val = e.getText().toString().trim();
            if (val.isEmpty()) { toast("Type a value first"); return; }
            send("SET " + key + " " + val);
        }));
    }

    Button choice(String name, String[] shown, String[] values, String key, String unit) {
        return btn(name, v -> {
            String[] items = new String[shown.length];
            for (int i = 0; i < shown.length; i++) items[i] = shown[i] + unit;
            new AlertDialog.Builder(this).setTitle(name).setItems(items, (d, i) ->
                    send("SET " + key + " " + (values != null ? values[i] : shown[i]))).show();
        });
    }

    GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    void confirm(String msg, Runnable r) {
        new AlertDialog.Builder(this).setMessage(msg)
                .setPositiveButton("Yes", (d, i) -> r.run()).setNegativeButton("No", null).show();
    }

    void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }

    void log(String s) {
        ui.post(() -> {
            logLines.add(0, s);
            while (logLines.size() > 80) logLines.remove(logLines.size() - 1);
            tLog.setText(String.join("\n", logLines));
        });
    }

    void state(String s) { ui.post(() -> tState.setText(s)); }

    String myName() {
        String n = prefs.getString("name", "Me").trim().replace('|', '/');
        return n.isEmpty() ? "Me" : n;
    }

    boolean connected() { return ready || tcpUp; }

    String phoneLink() {
        if (tcpUp && ready) return "Wi-Fi + Bluetooth";
        if (tcpUp) return "Wi-Fi";
        if (ready) return "Bluetooth" + (txPhy == 3 ? " LR" : "");
        return "none";
    }

    void updateState() {
        if (connected()) {
            String r = ready ? " · " + rssi + " dBm" : "";
            state("Phone → board " + boardLabel(myBoard, myNick) + " by " + phoneLink() + r);
        }
    }

    static String boardLabel(String id, String nick) {
        if (id == null || id.isEmpty()) return "?";
        return (nick != null && !nick.isEmpty() && !nick.equals(id)) ? nick + " (" + id + ")" : id;
    }

    void showPhoneInfo() {
        if (adapter == null) { tPhone.setText("This phone has no Bluetooth"); return; }
        tPhone.setText("Long Range (LE Coded): " + yes(adapter.isLeCodedPhySupported())
                + "   2M: " + yes(adapter.isLe2MPhySupported())
                + "   Bluetooth on: " + yes(adapter.isEnabled()));
    }

    static String yes(boolean b) { return b ? "YES" : "NO"; }

    static String phyName(int p) { return p == 1 ? "1M" : p == 2 ? "2M" : p == 3 ? "LR (Coded)" : "?"; }

    static String viaName(String v) {
        switch (v) {
            case "wifi": return "Wi-Fi near";
            case "espnow": return "ESP-NOW";
            case "relay": return "relayed";
            case "local": return "same board";
            case "lost": return "lost";
            case "off": return "radio off";
            default: return v;
        }
    }

    static String rssiTxt(JSONObject o) {
        int r = o.optInt("rssi", 0);
        return r != 0 ? " " + r + " dBm" : "";
    }

    static String pathTxt(String p) { return p == null ? "" : p.replace(">", " → "); }

    void showLink() {
        ui.post(() -> {
            tLink.setText("Phone link: " + phoneLink()
                    + (tcpUp ? "\nWi-Fi: " + tcpHost + ":" + APP_PORT : "")
                    + (ready ? "\nBluetooth: " + rssi + " dBm | TX " + phyName(txPhy) + " | RX " + phyName(rxPhy) + " | MTU " + mtu : ""));
            updateState();
        });
    }

    // ================================================================
    //  Chat
    // ================================================================
    void pickTarget() {
        List<String> labels = new ArrayList<>(), ids = new ArrayList<>();
        labels.add("Everyone (all boards)"); ids.add("0");
        if (!myBoard.isEmpty()) { labels.add("Only phones on my board " + boardLabel(myBoard, myNick)); ids.add(myBoard); }
        JSONArray pa = lastStatus != null ? lastStatus.optJSONArray("peers") : null;
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            JSONObject p = pa.optJSONObject(i);
            if (p == null) continue;
            labels.add("Board " + boardLabel(p.optString("id"), p.optString("nick")) + " · " + viaName(p.optString("via")));
            ids.add(p.optString("id"));
        }
        new AlertDialog.Builder(this).setTitle("Send to").setItems(labels.toArray(new String[0]), (d, i) -> {
            chatTo = ids.get(i);
            prefs.edit().putString("to", chatTo).apply();
            updateToButton();
        }).show();
    }

    void updateToButton() { bTo.setText("To: " + (chatTo.equals("0") ? "everyone" : "board " + chatTo) + " ▾"); }

    TextView bubble(String main, String route, boolean out, boolean system) {
        TextView t = new TextView(this);
        t.setTextSize(system ? 12 : 15);
        t.setTextColor(system ? DIM : TXT);
        t.setPadding(dp(11), dp(7), dp(11), dp(7));
        t.setText(route == null || route.isEmpty() ? main : main + "\n" + route);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(out ? dp(50) : 0, dp(4), out ? 0 : dp(50), dp(4));
        if (system) {
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.setMargins(dp(20), dp(4), dp(20), dp(4));
        } else {
            lp.gravity = out ? Gravity.END : Gravity.START;
            t.setBackground(round(out ? BLUE : Color.rgb(38, 49, 61), 14));
        }
        t.setLayoutParams(lp);
        ui.post(() -> {
            chatList.addView(t);
            while (chatList.getChildCount() > 150) chatList.removeViewAt(0);
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        });
        return t;
    }

    void appendRoute(TextView t, String line) {
        ui.post(() -> t.setText(t.getText() + "\n" + line));
    }

    void sendChat() {
        String m = eMsg.getText().toString().trim().replace('\n', ' ');
        if (m.isEmpty()) return;
        if (!connected()) { toast("Not connected"); return; }
        TextView b = bubble(m, "sending… phone → " + phoneLink(), true, false);
        synchronized (waitingSent) { waitingSent.add(b); }
        send("MSG " + chatTo + " " + m);
        eMsg.setText("");
    }

    // ================================================================
    //  Boards tab
    // ================================================================
    void renderBoards() {
        boardsList.removeAllViews();
        boardsList.setPadding(dp(10), dp(6), dp(10), dp(20));
        if (lastStatus == null) {
            boardsList.addView(text("Connect to a board first (Settings → Connect, or join its Wi-Fi).", 14, false, DIM));
            return;
        }
        JSONObject s = lastStatus;
        StringBuilder me = new StringBuilder();
        me.append("Wi-Fi ").append(s.optInt("wifi") == 1 ? s.optDouble("wtx") + " dBm · ch " + s.optInt("ch") : "OFF")
                .append(" · BLE ").append(s.optInt("btx")).append(" dBm").append(s.optInt("blelr") == 1 ? " LR" : "")
                .append("\nTemp ").append(s.optDouble("temp")).append(" °C · RAM ").append(s.optInt("heap"))
                .append(" KB · up ").append(s.optLong("up") / 60).append(" min")
                .append("\nRelayed ").append(s.optLong("relayed")).append(" · rejected ").append(s.optLong("rejected"));
        JSONArray us = s.optJSONArray("users");
        me.append("\nPhones: ");
        if (us == null || us.length() == 0) me.append("-");
        else for (int i = 0; i < us.length(); i++) {
            JSONObject u = us.optJSONObject(i);
            me.append(u.optString("n")).append(" (").append(u.optString("k").equals("ble") ? "BT" : "Wi-Fi").append(")  ");
        }
        if (s.optInt("bo") == 1) me.append("\n⚠ Power dip reset - Wi-Fi TX lowered to 8.5 dBm");
        if (s.optInt("netdef") == 1) me.append("\n⚠ Default network key - change it in Settings");
        boardsList.addView(card("● " + boardLabel(myBoard, myNick) + "  · your board", GREEN, me.toString(), null));

        JSONArray pa = s.optJSONArray("peers");
        if (pa == null || pa.length() == 0) {
            boardsList.addView(text("No other boards seen yet. Same channel + same network key needed.", 13, false, DIM));
            return;
        }
        for (int i = 0; i < pa.length(); i++) {
            JSONObject p = pa.optJSONObject(i);
            if (p == null) continue;
            String id = p.optString("id"), via = p.optString("via");
            int dot = via.equals("lost") ? RED : via.equals("relay") ? ORANGE : GREEN;
            StringBuilder d = new StringBuilder(viaName(via));
            if (!via.equals("lost") && p.optInt("rssi") != 0) d.append(" ").append(p.optInt("rssi")).append(" dBm");
            d.append(" · ").append(p.optInt("h")).append(p.optInt("h") == 1 ? " hop" : " hops")
                    .append(" · ").append(p.optInt("u")).append(" phones · seen ").append(p.optInt("age")).append(" s ago");
            String extra = remoteInfo.get(id);
            if (extra != null) d.append("\n").append(extra);
            LinearLayout btns = row(
                    btn("Details", v -> remote(id, "GET")),
                    btn("Control", v -> remoteControl(id, p.optString("nick"))),
                    btn("Chat", v -> { chatTo = id; prefs.edit().putString("to", id).apply(); updateToButton(); showPage(0); }));
            boardsList.addView(card("● " + boardLabel(id, p.optString("nick")), dot, d.toString(), btns));
        }
    }

    LinearLayout card(String title, int dotColor, String body, View extra) {
        LinearLayout c = vbox();
        c.setBackground(round(CARD, 14));
        c.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(5), 0, dp(5));
        c.setLayoutParams(lp);
        c.addView(text(title, 15, true, dotColor));
        c.addView(text(body, 13, false, TXT));
        if (extra != null) c.addView(extra);
        return c;
    }

    String boardKey(String id) { return prefs.getString("pk_" + id, eKey.getText().toString().trim()); }

    void remote(String id, String command) {
        if (!connected()) { toast("Not connected"); return; }
        send("RCMD " + id + " " + boardKey(id) + " " + command);
    }

    void remoteControl(String id, String nick) {
        String[] items = {"Wi-Fi TX power", "Bluetooth TX power", "Wi-Fi mode", "Bluetooth Long Range", "Nickname",
                "Restart board", "Passkey for this board (saved in app)"};
        new AlertDialog.Builder(this).setTitle("Control " + boardLabel(id, nick)).setItems(items, (d, i) -> {
            switch (i) {
                case 0: pickRemote(id, "wtx", new String[]{"2", "5", "8.5", "11", "13", "15", "17", "19.5", "20"}); break;
                case 1: pickRemote(id, "btx", new String[]{"-12", "-6", "0", "3", "6", "9"}); break;
                case 2: pickRemote(id, "wmode", new String[]{"0", "1", "2"}); break;
                case 3: pickRemote(id, "blelr", new String[]{"1", "0"}); break;
                case 4: askText("Nickname for " + id, nick, v -> remote(id, "SET nick " + v)); break;
                case 5: confirm("Restart board " + id + "?", () -> remote(id, "RESTART")); break;
                case 6: askText("Passkey of board " + id, boardKey(id), v -> prefs.edit().putString("pk_" + id, v).apply()); break;
            }
        }).show();
    }

    void pickRemote(String id, String key, String[] values) {
        new AlertDialog.Builder(this).setTitle(key + " on " + id).setItems(values,
                (d, i) -> remote(id, "SET " + key + " " + values[i])).show();
    }

    interface TextCb { void on(String v); }

    void askText(String title, String def, TextCb cb) {
        EditText e = edit(def, InputType.TYPE_CLASS_TEXT);
        e.setTextColor(Color.BLACK);
        new AlertDialog.Builder(this).setTitle(title).setView(e)
                .setPositiveButton("OK", (d, i) -> { String v = e.getText().toString().trim(); if (!v.isEmpty()) cb.on(v); })
                .setNegativeButton("Cancel", null).show();
    }

    void setNetkey(boolean all) {
        String k = eNet.getText().toString().trim();
        if (k.length() < 8 || k.contains("|")) { toast("Key must be 8-32 characters, no |"); return; }
        if (!connected()) { toast("Not connected"); return; }
        if (all && lastStatus != null) {
            JSONArray pa = lastStatus.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p != null && !"lost".equals(p.optString("via"))) remote(p.optString("id"), "SET netkey " + k);
            }
        }
        prefs.edit().putString("netkey", k).apply();
        ui.postDelayed(() -> send("SET netkey " + k), all ? 2500 : 0);
        log("Network key set" + (all ? " on all boards" : " on this board"));
    }

    // ================================================================
    //  Packets tab
    // ================================================================
    void toggleMon() {
        if (!connected()) { toast("Not connected"); return; }
        monOn = !monOn;
        send("MON " + (monOn ? 1 : 0));
        bMon.setText(monOn ? "■ Stop monitor" : "▶ Start monitor");
    }

    void addPacket(JSONObject o) {
        packets.add(0, o);
        while (packets.size() > 150) packets.remove(packets.size() - 1);
        if (pktFilter.equals("all") || pktFilter.equals(o.optString("k")) || pktFilter.equals(o.optString("d")))
            pktList.addView(pktView(o), 0);
        while (pktList.getChildCount() > 150) pktList.removeViewAt(pktList.getChildCount() - 1);
    }

    void renderPackets() {
        pktList.removeAllViews();
        for (JSONObject o : packets) {
            if (pktFilter.equals("all") || pktFilter.equals(o.optString("k")) || pktFilter.equals(o.optString("d")))
                pktList.addView(pktView(o));
        }
    }

    View pktView(JSONObject o) {
        String d = o.optString("d");
        TextView t = text("", 11, false, TXT);
        t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(dp(9), dp(6), dp(9), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(3), 0, dp(3));
        t.setLayoutParams(lp);
        if (d.equals("rej")) {
            t.setBackground(round(Color.rgb(60, 28, 28), 10));
            t.setText("REJECTED from " + o.optString("from") + "  [" + viaName(o.optString("via")) + " " + o.optInt("r")
                    + " dBm]\nnot our network key · " + o.optInt("n") + " B · dropped");
            return t;
        }
        String kind;
        switch (o.optString("k")) {
            case "M": kind = "CHAT"; break;
            case "A": kind = "ACK"; break;
            case "C": kind = "CMD"; break;
            case "R": kind = "REPLY"; break;
            case "P": kind = "PRESENCE"; break;
            case "H": kind = "HELLO"; break;
            default: kind = o.optString("k");
        }
        String dir = d.equals("tx") ? "SENT" : d.equals("fwd") ? "RELAY" : "RECV";
        String to = o.optString("to").equals("0000") ? "all" : o.optString("to");
        t.setBackground(round(CARD, 10));
        t.setText(dir + " " + kind + "  " + o.optString("s") + " → " + to + "   [" + viaName(o.optString("via"))
                + (o.optInt("r") != 0 ? " " + o.optInt("r") + " dBm" : "") + "]\n"
                + o.optString("b") + "\npath " + pathTxt(o.optString("p")) + " · ttl " + o.optInt("ttl") + " · "
                + o.optInt("n") + " B · signature OK");
        return t;
    }

    // ================================================================
    //  Bluetooth: scan, nearest, pair, connect
    // ================================================================
    void onConnectClick() {
        prefs.edit().putString("key", eKey.getText().toString().trim()).apply();
        if (gatt != null || scanning) {
            userDisconnect = true;
            switchTo = null;
            stopScan();
            if (gatt != null) gatt.disconnect();
            else state(tcpUp ? "Bluetooth stopped (Wi-Fi still on)" : "Not connected");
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
            state("Searching for boards…");
            ui.post(() -> bConnect.setText("Stop"));
            ui.postDelayed(scanTimeout, 15000);
        }
    }

    final Runnable scanTimeout = () -> {
        if (scanning && gatt == null) {
            stopScan();
            state(tcpUp ? "No Bluetooth board found (Wi-Fi link on)" : "No board found - powered on?");
            bConnect.setText("Connect");
        }
    };

    void stopScan() {
        ui.removeCallbacks(scanTimeout);
        if (scanning && scanner != null) try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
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
                ui.postDelayed(pickNearest, 1500);
            }
        }

        @Override
        public void onScanFailed(int code) { scanning = false; log("Bluetooth scan failed (" + code + ")"); }
    };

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
        log("Nearest board: " + name(a) + " " + r[0] + " dBm");
        bondThenConnect();
    };

    String name(String addr) {
        synchronized (seen) { String n = seenName.get(addr); return n != null ? n : addr; }
    }

    final Runnable nearestCheck = new Runnable() {
        @Override
        public void run() {
            if (cAuto.isChecked() && ready && gatt != null && switchTo == null) {
                if (!scanning) startScan();
                int[] r = new int[1];
                String a = bestOther(r);
                if (a != null && r[0] > rssi + 10) {
                    if (++switchVotes >= 2) {
                        log("Switching to nearer " + name(a) + " (" + r[0] + " vs " + rssi + " dBm)");
                        bubble("moving to nearer board " + name(a), null, false, true);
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
        if (device.getBondState() == BluetoothDevice.BOND_BONDED) connect();
        else {
            state("Pairing (passkey " + key() + ")…");
            if (!device.createBond()) connect();
        }
    }

    void connect() {
        if (gatt != null) return;
        state("Connecting to " + name(device.getAddress()) + "…");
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
                } catch (Exception e) { log("Auto passkey failed - type " + key() + " in the popup"); }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                int s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                int prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
                if (s == BluetoothDevice.BOND_BONDED) { log("Paired OK"); ui.postDelayed(() -> connect(), 500); }
                else if (s == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING) {
                    state("Pairing failed - check passkey");
                    log("Pairing failed. Check passkey, or forget the board in phone Bluetooth settings.");
                    ui.post(() -> bConnect.setText("Connect"));
                }
            }
        }
    };

    // ================================================================
    //  Wi-Fi link (phone on a board hotspot -> TCP x.x.x.1:8989)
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
                    log("Wi-Fi link up: phone → " + gw + ":" + APP_PORT);
                    startTcpReader(s);
                    tcpWrite("AUTH " + prefs.getString("netkey", DEFAULT_NETKEY));
                    tcpWrite("NAME " + myName());
                    tcpWrite("GET");
                    showLink();
                    return;
                } catch (Exception ignored) { }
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
            if (s == tcpSock) { closeTcp(); log("Wi-Fi link down"); }
        }).start();
    }

    void tcpWrite(String cmd) {
        try {
            OutputStream o = tcpOut;
            if (o == null) return;
            o.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            o.flush();
        } catch (Exception e) { closeTcp(); log("Wi-Fi send failed"); }
    }

    void closeTcp() {
        tcpUp = false;
        tcpOut = null;
        Socket s = tcpSock;
        tcpSock = null;
        if (s != null) try { s.close(); } catch (Exception ignored) { }
        showLink();
    }

    // ================================================================
    //  Sending (Wi-Fi first, else Bluetooth)
    // ================================================================
    void enqueue(Runnable r) { synchronized (ops) { ops.add(r); } next(); }

    void next() {
        Runnable r;
        synchronized (ops) {
            if (opBusy || ops.isEmpty()) return;
            opBusy = true;
            r = ops.poll();
        }
        r.run();
    }

    void opDone() { synchronized (ops) { opBusy = false; } next(); }

    void resetOps() { synchronized (ops) { ops.clear(); opBusy = false; } }

    void send(String cmd) {
        cmd = cmd.trim().replace('\n', ' ');
        if (cmd.isEmpty()) return;
        if (!connected()) { toast("Not connected"); return; }
        final String c = cmd;
        if (!c.equals("GET")) log("> " + c.replaceAll("^(RCMD \\S+ )\\S+", "$1****") + "   [phone → board by " + (tcpUp ? "Wi-Fi" : "Bluetooth") + "]");
        if (tcpUp) { io.execute(() -> tcpWrite(c)); return; }
        if (gatt == null || rxChr == null) return;
        final byte[] data = c.getBytes(StandardCharsets.UTF_8);
        enqueue(() -> {
            boolean ok;
            if (gatt == null) { opDone(); return; }
            if (Build.VERSION.SDK_INT >= 33) {
                ok = gatt.writeCharacteristic(rxChr, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS;
            } else {
                rxChr.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                rxChr.setValue(data);
                ok = gatt.writeCharacteristic(rxChr);
            }
            if (!ok) { log("Bluetooth write failed: " + c); opDone(); }
        });
    }

    void setPhy(int mask, int option, int espPhy) {
        if (gatt == null || !ready) { toast("Bluetooth not connected"); return; }
        if (mask == BluetoothDevice.PHY_LE_CODED_MASK && !adapter.isLeCodedPhySupported()) {
            toast("This phone does not support Long Range");
            return;
        }
        gatt.setPreferredPhy(mask, mask, option);
        send("SET phy " + espPhy);
        log("Asked for " + phyName(espPhy) + (option == BluetoothDevice.PHY_OPTION_S8 ? " S8" : option == BluetoothDevice.PHY_OPTION_S2 ? " S2" : ""));
    }

    void priority(int p, String n) {
        if (gatt == null || !ready) { toast("Bluetooth not connected"); return; }
        log("Connection priority: " + n + (gatt.requestConnectionPriority(p) ? "" : " (refused)"));
    }

    int pollCount = 0;
    final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (ready && gatt != null) enqueue(() -> { if (gatt == null || !gatt.readRemoteRssi()) opDone(); });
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
                state("Connected - setting up…");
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
                    ui.postDelayed(() -> { device = adapter.getRemoteDevice(a); bondThenConnect(); }, 500);
                    return;
                }
                String why = (status == 5 || status == 137 || status == 15)
                        ? " (security error - forget the board in phone Bluetooth settings and pair again)" : "";
                if (!tcpUp) state("Disconnected" + why);
                ui.post(() -> bConnect.setText("Connect"));
                if (!userDisconnect) ui.postDelayed(() -> { if (gatt == null && !userDisconnect) { stopScan(); startScan(); } }, 3000);
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int m, int status) { mtu = m; g.discoverServices(); }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService s = g.getService(SVC);
            if (s == null) { state("Wrong device"); g.disconnect(); return; }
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
            log("Bluetooth link up: phone → " + name(device.getAddress()));
            g.readPhy();
            send("NAME " + myName());
            send("GET");
            if (cLr.isChecked() && adapter.isLeCodedPhySupported()) {
                ui.postDelayed(() -> { if (gatt != null) gatt.setPreferredPhy(BluetoothDevice.PHY_LE_CODED_MASK,
                        BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S8); }, 1500);
            }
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
            log("Bluetooth PHY now TX " + phyName(tx) + " / RX " + phyName(rx));
            showLink();
        }

        @Override
        public void onPhyRead(BluetoothGatt g, int tx, int rx, int status) { txPhy = tx; rxPhy = rx; showLink(); }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) { onBleData(value); }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) { onBleData(c.getValue()); }
    };

    void onBleData(byte[] v) {
        if (v == null) return;
        synchronized (inBuf) {
            inBuf.append(new String(v, StandardCharsets.UTF_8));
            int nl;
            while ((nl = inBuf.indexOf("\n")) >= 0) {
                String line = inBuf.substring(0, nl).trim();
                inBuf.delete(0, nl + 1);
                if (!line.isEmpty() && !tcpUp) ui.post(() -> handleLine(line, "Bluetooth"));
            }
            if (inBuf.length() > 6000) inBuf.setLength(0);
        }
    }

    // ================================================================
    //  Messages from the board
    // ================================================================
    void handleLine(String line, String phoneVia) {
        try {
            JSONObject o = new JSONObject(line);
            switch (o.optString("t")) {
                case "st": showStatus(o); break;
                case "scan": showScan(o); break;
                case "err":
                    log("Board error: " + o.optString("msg"));
                    toast(o.optString("msg"));
                    if (o.optString("msg").contains("network key")) bubble("Wi-Fi login failed: wrong network key (Settings)", null, false, true);
                    break;
                case "msg": log("Board: " + o.optString("msg")); break;
                case "chat": {
                    String from = boardLabel(o.optString("from"), o.optString("fn"));
                    String to = o.optString("to");
                    String who = o.optString("u") + " @ " + from + (to.equals("0000") ? " (to all)" : "");
                    String route = o.optString("via").equals("local") ? "same board → phone by " + phoneVia
                            : pathTxt(o.optString("p")) + " · " + viaName(o.optString("via")) + rssiTxt(o) + " → phone by " + phoneVia;
                    bubble(who + "\n" + o.optString("text"), route, false, false);
                    log("← chat mid " + o.optInt("mid") + ": " + route);
                    break;
                }
                case "sent": {
                    TextView b;
                    synchronized (waitingSent) { b = o.has("cmd") ? null : waitingSent.poll(); }
                    String r = "phone → " + boardLabel(myBoard, myNick) + " → " + viaName(o.optString("via"))
                            + (o.optString("to").equals("0000") ? " → everyone" : " → " + o.optString("to"));
                    if (b != null) {
                        bubbleByMid.put(o.optInt("mid"), b);
                        ui.post(() -> b.setText(b.getText().toString().replaceAll("\nsending….*$", "") + "\n" + r));
                    }
                    log("→ " + (o.has("cmd") ? "command \"" + o.optString("cmd") + "\"" : "msg " + o.optInt("mid")) + ": " + r);
                    break;
                }
                case "ack": {
                    String r = "✓ " + boardLabel(o.optString("from"), o.optString("fn")) + " got it in " + o.optLong("ms")
                            + " ms · " + pathTxt(o.optString("p"));
                    TextView b = bubbleByMid.get(o.optInt("mid"));
                    if (b != null) appendRoute(b, r);
                    log("ack mid " + o.optInt("mid") + ": " + r + " (reply via " + viaName(o.optString("via")) + rssiTxt(o) + ")");
                    break;
                }
                case "link": {
                    String s = "Board " + boardLabel(o.optString("peer"), o.optString("fn")) + ": " + viaName(o.optString("via")) + rssiTxt(o);
                    bubble(s, null, false, true);
                    log(s);
                    break;
                }
                case "remote": {
                    String id = o.optString("from");
                    Object body = o.opt("body");
                    String txt;
                    if (body instanceof JSONObject) {
                        JSONObject bj = (JSONObject) body;
                        if (bj.has("ok")) {
                            txt = (bj.optInt("ok") == 1 ? "✓ " : "✗ ") + bj.optString("msg");
                            JSONObject st = bj.optJSONObject("st");
                            if (st != null) txt += "\n" + remoteSummary(st);
                            toast(id + ": " + bj.optString("msg"));
                        } else txt = remoteSummary(bj);
                    } else txt = String.valueOf(body);
                    txt += "\n(" + o.optLong("ms") + " ms · " + pathTxt(o.optString("p")) + " · " + viaName(o.optString("via")) + rssiTxt(o) + ")";
                    remoteInfo.put(id, txt);
                    log("reply from " + id + ": " + txt.replace('\n', ' '));
                    renderBoards();
                    break;
                }
                case "pkt": addPacket(o); break;
                default: log(line);
            }
        } catch (Exception e) {
            log("? " + line);
        }
    }

    static String remoteSummary(JSONObject s) {
        String[] modes = {"b", "b/g", "b/g/n"};
        int wm = s.optInt("wm", 0);
        return "Wi-Fi " + (s.optInt("wifi") == 1 ? s.optDouble("wtx") + " dBm 802.11" + (wm >= 0 && wm < 3 ? modes[wm] : "?") + " ch " + s.optInt("ch") : "OFF")
                + " · BLE " + s.optInt("btx") + " dBm\n" + s.optInt("u") + " phones · " + s.optDouble("temp") + " °C · RAM "
                + s.optInt("heap") + " KB · up " + s.optLong("up") / 60 + " min · fw " + s.optString("fw")
                + (s.optInt("bo") == 1 ? "\n⚠ power dip - TX lowered" : "");
    }

    void showStatus(JSONObject o) {
        lastStatus = o;
        myBoard = o.optString("id");
        myNick = o.optString("nick");
        updateState();
        JSONArray pa = o.optJSONArray("peers");
        int live = 0;
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            JSONObject p = pa.optJSONObject(i);
            if (p != null && !"lost".equals(p.optString("via"))) live++;
        }
        JSONArray us = o.optJSONArray("users");
        tNet.setText("🔒 " + (o.optInt("netdef") == 1 ? "default key!" : "private") + " · my board " + boardLabel(myBoard, myNick)
                + " · " + live + " other boards · " + (us != null ? us.length() : 0) + " phones here");
        renderBoards();

        String k = String.valueOf(o.optLong("key", 8989));
        if (!k.equals(eKey.getText().toString().trim()) && !eKey.hasFocus()) {
            eKey.setText(k);
            prefs.edit().putString("key", k).apply();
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
        new AlertDialog.Builder(this).setTitle("Wi-Fi seen by the board").setItems(items, null).setPositiveButton("OK", null).show();
    }
}
