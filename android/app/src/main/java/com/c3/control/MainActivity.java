package com.c3.control;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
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
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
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
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * C3 Control v4 - private peer-to-peer chat, photos, voice and video clips over ESP32-C3 boards.
 * Pages: Chat, Boards, Packets, Settings. No extra libraries.
 */
@SuppressLint("MissingPermission")
public class MainActivity extends Activity {

    static final UUID SVC = UUID.fromString("c3c30001-8989-4c3c-a000-00000000c3c3");
    static final UUID RX = UUID.fromString("c3c30002-8989-4c3c-a000-00000000c3c3");
    static final UUID TX = UUID.fromString("c3c30003-8989-4c3c-a000-00000000c3c3");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int APP_PORT = 8989;
    static final String DEFAULT_NETKEY = "c3-net-change-me";
    static final int CHUNK = 120;              // raw bytes per file part
    static final int MAX_FILE = 250_000;       // biggest file we send
    static final int REQ_PHOTO = 10, REQ_GALLERY = 11, REQ_VIDEO = 12;

    // colours
    static final int BG = Color.rgb(15, 20, 26), SURF = Color.rgb(24, 31, 40), CARD = Color.rgb(30, 39, 50);
    static final int CARD2 = Color.rgb(40, 52, 66), TXT = Color.rgb(232, 238, 244), DIM = Color.rgb(140, 154, 168);
    static final int BLUE = Color.rgb(37, 117, 252), ACC = Color.rgb(96, 170, 255), GREEN = Color.rgb(80, 220, 120);
    static final int ORANGE = Color.rgb(245, 176, 80), RED = Color.rgb(255, 99, 99);

    final Handler ui = new Handler(Looper.getMainLooper());
    final Random rnd = new Random();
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
    volatile boolean onlineUp = false;   // ☁ through the online server
    TextView bOnline;
    volatile String tcpHost = "";

    // network state
    String myBoard = "", myNick = "";
    JSONObject lastStatus;
    final Map<String, String> remoteInfo = new HashMap<>();
    final Map<String, Long> remoteInfoAt = new HashMap<>();
    String chatTo = "0";
    final ArrayDeque<TextView> waitingSent = new ArrayDeque<>();
    final Map<Integer, TextView> bubbleByMid = new HashMap<>();
    final List<JSONObject> packets = new ArrayList<>();
    String pktFilter = "all";
    boolean monOn = false;

    // files
    static class RxFile {
        String from, fn, type = "?", user = "?", via = "", path = "";
        int n, got, rssi;
        String[] parts;
        long last;
        boolean done, failed;
        TextView status;
        LinearLayout box;
    }
    final Map<String, RxFile> rxFiles = new HashMap<>();
    final Map<String, TextView> txFiles = new HashMap<>();
    MediaRecorder recorder;
    File recFile;
    long recStart;
    MediaPlayer player;

    // UI
    LinearLayout root, chatList, boardsList, pktList, setPage, mapList;
    ScrollView chatScroll;
    final View[] pages = new View[6];
    final RadarPage radar = new RadarPage(this);
    final SpeedTest speed = new SpeedTest(this);
    final FwUpdate fw = new FwUpdate(this);
    final Internet inet = new Internet(this);
    final Online online = new Online(this);
    final TextView[] navItems = new TextView[6];
    TextView tTitle, tState, tNet, tPhone, tLink, tLog;
    Button bConnect, bTo, bMon, bMic;
    EditText eKey, eMsg, eName, eNet;
    CheckBox cAuto, cLr;
    final List<String> logLines = new ArrayList<>();
    static final String[] PAGE_TITLES = {"Chat", "Boards", "Packets", "Settings", "Wi-Fi Radar", "Map & Location"};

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
        startGeo();
        ui.postDelayed(poll, 1500);
        ui.postDelayed(wifiProbe, 1000);
        ui.postDelayed(nearestCheck, 3000);
        ui.postDelayed(fileWatch, 3000);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        geo.stop();
        beeper.stop();
        try { unregisterReceiver(pairRx); } catch (Exception ignored) { }
        stopVoice(false);
        if (player != null) { player.release(); player = null; }
        stopScan();
        closeTcp();
        io.shutdownNow();
        if (gatt != null) { userDisconnect = true; gatt.disconnect(); gatt.close(); gatt = null; }
    }

    void askPermissions() {
        List<String> need = new ArrayList<>();
        String[] perms = Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}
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
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        showPhoneInfo();
        startGeo();
        if (code == 2 && r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) toggleVoice();
    }

    // ================================================================
    //  UI building
    // ================================================================
    @SuppressWarnings("deprecation")
    void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        setContentView(root);
        // keep content out of the status bar, navigation bar and keyboard (Android 15 edge-to-edge)
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                top = i.top; bottom = i.bottom; left = i.left; right = i.right;
            } else {
                top = ins.getSystemWindowInsetTop(); bottom = ins.getSystemWindowInsetBottom();
                left = ins.getSystemWindowInsetLeft(); right = ins.getSystemWindowInsetRight();
            }
            v.setPadding(left, top, right, bottom);
            return ins;
        });

        // header
        LinearLayout head = vbox();
        head.setPadding(dp(18), dp(12), dp(18), dp(10));
        head.setBackgroundColor(SURF);
        tTitle = text("Chat", 24, true, TXT);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(tTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView bSpeed = text("⚡ Speed", 13, true, Color.BLACK);
        bSpeed.setPadding(dp(12), dp(6), dp(12), dp(6));
        bSpeed.setBackground(round(ORANGE, 16));
        bSpeed.setOnClickListener(v -> speed.open());
        TextView bNet = text("🌐 Net", 13, true, Color.BLACK);
        bNet.setPadding(dp(12), dp(6), dp(12), dp(6));
        bNet.setBackground(round(GREEN, 16));
        bNet.setOnClickListener(v -> inet.open());
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-2, -2);
        nlp.rightMargin = dp(8);
        titleRow.addView(bNet, nlp);
        titleRow.addView(bSpeed);
        head.addView(titleRow);
        tState = text("● Not connected", 13, false, ORANGE);
        head.addView(tState);
        root.addView(head);

        FrameLayout content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));
        pages[0] = buildChat();
        pages[1] = scrollOf(boardsList = vbox());
        pages[2] = buildPackets();
        pages[3] = scrollOf(setPage = vbox());
        pages[4] = radar.build();
        pages[5] = scrollOf(mapList = vbox());
        buildSettings();
        for (View v : pages) content.addView(v, new FrameLayout.LayoutParams(-1, -1));

        // bottom navigation
        LinearLayout nav = new LinearLayout(this);
        nav.setBackgroundColor(SURF);
        nav.setPadding(dp(6), dp(6), dp(6), dp(6));
        String[][] items = {{"💬", "Chat"}, {"📡", "Boards"}, {"🧾", "Packets"}, {"⚙", "Settings"}, {"📶", "Radar"}, {"🗺", "Map"}};
        int[] order = {0, 1, 5, 4, 2, 3};
        for (int i : order) {
            final int k = i;
            TextView t = new TextView(this);
            t.setText(items[i][0] + "\n" + items[i][1]);
            t.setGravity(Gravity.CENTER);
            t.setTextSize(11);
            t.setPadding(0, dp(6), 0, dp(6));
            t.setOnClickListener(v -> showPage(k));
            navItems[i] = t;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            nav.addView(t, lp);
        }
        root.addView(nav);
        showPage(prefs.getBoolean("setupDone", false) ? 0 : 3);
        renderBoards();
    }

    void showPage(int k) {
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == k ? View.VISIBLE : View.GONE);
            navItems[i].setTextColor(i == k ? ACC : DIM);
            navItems[i].setBackground(i == k ? round(Color.rgb(30, 48, 74), 16) : null);
        }
        tTitle.setText(PAGE_TITLES[k]);
        if (k == 5) renderMap();
    }

    View buildChat() {
        LinearLayout page = vbox();
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(12), dp(8), dp(12), dp(4));
        bTo = pill("To: everyone ▾", CARD2, TXT, v -> pickTarget());
        top.addView(bTo);
        tNet = text("", 12, false, DIM);
        tNet.setPadding(dp(10), 0, 0, 0);
        top.addView(tNet, new LinearLayout.LayoutParams(0, -2, 1f));
        page.addView(top);
        updateToButton();

        chatList = vbox();
        chatList.setPadding(dp(10), dp(4), dp(10), dp(10));
        chatScroll = scrollOf(chatList);
        page.addView(chatScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        systemNote("Messages, photos, voice and video go phone → your board → other boards. " +
                "Every message shows the route it took.");

        // input bar
        LinearLayout in = new LinearLayout(this);
        in.setGravity(Gravity.CENTER_VERTICAL);
        in.setBackgroundColor(SURF);
        in.setPadding(dp(8), dp(6), dp(8), dp(6));
        Button plus = roundIcon("＋", CARD2, v -> attachMenu());
        in.addView(plus, new LinearLayout.LayoutParams(dp(44), dp(44)));
        eMsg = edit("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        eMsg.setHint("Message");
        eMsg.setBackground(round(CARD, 22));
        eMsg.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, -2, 1f);
        elp.setMargins(dp(6), 0, dp(6), 0);
        in.addView(eMsg, elp);
        bMic = roundIcon("🎤", CARD2, v -> toggleVoice());
        in.addView(bMic, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(44), dp(44));
        slp.setMargins(dp(6), 0, 0, 0);
        in.addView(roundIcon("➤", BLUE, v -> sendChat()), slp);
        page.addView(in);
        return page;
    }

    View buildPackets() {
        LinearLayout page = vbox();
        page.setPadding(dp(10), dp(8), dp(10), 0);
        LinearLayout r = new LinearLayout(this);
        bMon = pill("▶  Start monitor", BLUE, Color.WHITE, v -> toggleMon());
        r.addView(bMon, new LinearLayout.LayoutParams(0, -2, 2f));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1f);
        clp.setMargins(dp(8), 0, 0, 0);
        r.addView(pill("Clear", CARD2, TXT, v -> { packets.clear(); renderPackets(); }), clp);
        page.addView(r);
        LinearLayout fl = new LinearLayout(this);
        fl.setPadding(0, dp(8), 0, dp(4));
        String[][] filters = {{"all", "All"}, {"M", "Chat"}, {"F", "Files"}, {"C", "Cmd"}, {"H", "Hello"}, {"rej", "Rejected"}};
        for (String[] f : filters) {
            Button b = pill(f[1], CARD, DIM, v -> { pktFilter = f[0]; renderPackets(); });
            b.setTextSize(12);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, dp(6), 0);
            fl.addView(b, lp);
        }
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(fl);
        page.addView(hs);
        pktList = vbox();
        page.addView(scrollOf(pktList), new LinearLayout.LayoutParams(-1, 0, 1f));
        return page;
    }

    void buildSettings() {
        LinearLayout s = setPage;
        s.setPadding(dp(12), dp(6), dp(12), dp(24));

        LinearLayout g = group(s, "👤  You");
        eName = edit(prefs.getString("name", "Me"), InputType.TYPE_CLASS_TEXT);
        g.addView(row(label("Your name"), eName, pill("Save", BLUE, Color.WHITE, v -> {
            prefs.edit().putString("name", eName.getText().toString().trim()).putBoolean("setupDone", true).apply();
            toast("Saved");
            if (connected()) send("NAME " + myName());
        })));

        g = group(s, "🔗  Connect");
        eKey = edit(prefs.getString("key", "8989"), InputType.TYPE_CLASS_NUMBER);
        bConnect = pill("Connect", BLUE, Color.WHITE, v -> onConnectClick());
        g.addView(row(label("Bluetooth passkey"), eKey, bConnect));
        bOnline = pill("☁ Online - use boards from anywhere", GREEN, Color.BLACK, v -> online.toggle());
        g.addView(row(bOnline));
        cAuto = check("Auto-switch to nearest board", "auto", true);
        g.addView(cAuto);
        cLr = check("Use Bluetooth Long Range (S8) when possible", "lr", true);
        g.addView(cLr);
        g.addView(text("Wi-Fi: join a board's hotspot (C3-xxxx) in phone Wi-Fi settings - the app connects by itself. " +
                "Wi-Fi is much faster for photos and video.", 12, false, DIM));

        g = group(s, "🔒  Network key (private network)");
        eNet = edit(prefs.getString("netkey", DEFAULT_NETKEY), InputType.TYPE_CLASS_TEXT);
        g.addView(row(eNet, pill("Use in app", CARD2, TXT, v -> {
            prefs.edit().putString("netkey", eNet.getText().toString().trim()).apply();
            toast("Saved. Wi-Fi link logs in with this key.");
            closeTcp();
        })));
        g.addView(row(pill("Set on this board", CARD2, TXT, v -> setNetkey(false)),
                pill("Set on ALL boards", CARD2, TXT, v -> setNetkey(true))));
        g.addView(text("All boards and Wi-Fi apps must use the same key. Boards with another key are rejected.", 12, false, DIM));

        g = group(s, "📶  Phone link");
        tPhone = text("", 13, false, TXT);
        g.addView(tPhone);
        tLink = text("Link: -", 13, false, TXT);
        g.addView(tLink);
        g.addView(row(
                pill("1M", CARD2, TXT, v -> setPhy(BluetoothDevice.PHY_LE_1M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED, 1)),
                pill("2M", CARD2, TXT, v -> setPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED, 2)),
                pill("LR S2", CARD2, TXT, v -> setPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S2, 3)),
                pill("LR S8", CARD2, TXT, v -> setPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S8, 3))));
        g.addView(row(
                pill("Fast", CARD2, TXT, v -> priority(BluetoothGatt.CONNECTION_PRIORITY_HIGH, "fast")),
                pill("Normal", CARD2, TXT, v -> priority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, "normal")),
                pill("Battery", CARD2, TXT, v -> priority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER, "low power"))));
        g.addView(row(pill("Bluetooth settings", CARD2, TXT, v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))),
                pill("Wi-Fi settings", CARD2, TXT, v -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)))));

        g = group(s, "📡  This board - Wi-Fi");
        g.addView(row(pill("Wi-Fi ON", CARD2, TXT, v -> send("SET wifi 1")),
                pill("Wi-Fi OFF", CARD2, TXT, v -> confirm("Wi-Fi off also stops the link to other boards. Continue?", () -> send("SET wifi 0"))),
                pill("Scan", CARD2, TXT, v -> send("SCAN"))));
        g.addView(row(
                choice("TX power", new String[]{"2", "5", "8.5", "11", "13", "15", "17", "19.5", "20"}, null, "wtx", " dBm"),
                choice("Mode", new String[]{"802.11b (range)", "802.11b/g", "802.11b/g/n"}, new String[]{"0", "1", "2"}, "wmode", ""),
                choice("Channel", new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"}, null, "ch", "")));
        g.addView(setRow("hotspot name", "ssid", InputType.TYPE_CLASS_TEXT));
        g.addView(setRow("hotspot password (8+), - = open", "pass", InputType.TYPE_CLASS_TEXT));

        g = group(s, "📶  Board-to-board link (all boards)");
        g.addView(text("Auto listens on every link and uses the best one: Wi-Fi near → ESP-NOW → Bluetooth Long Range (S8). "
                + "Bluetooth LR reaches furthest but is slow (text, sensors, commands; photos take long).", 12, false, DIM));
        String[] linkNames = {"Auto (all links)", "Bluetooth Long Range (S8)", "ESP-NOW", "ESP-NOW Long Range"};
        g.addView(row(
                pill("This board", CARD2, TXT, v -> new AlertDialog.Builder(this).setTitle("Link mode - this board")
                        .setItems(linkNames, (d, i) -> send("SET link " + i)).show()),
                pill("ALL boards", BLUE, Color.WHITE, v -> new AlertDialog.Builder(this).setTitle("Link mode - all boards")
                        .setItems(linkNames, (d, i) -> setOnAll("link", String.valueOf(i))).show())));
        g.addView(row(
                choice("BT LR power", new String[]{"0", "4", "9", "12", "15", "18", "20"}, null, "lrtx", " dBm"),
                pill("BT LR power ALL", CARD2, TXT, v -> new AlertDialog.Builder(this).setTitle("BT Long Range power - all boards")
                        .setItems(new String[]{"9 dBm", "15 dBm", "20 dBm (max)"}, (d, i) -> setOnAll("lrtx", new String[]{"9", "15", "20"}[i])).show())));
        g.addView(text("BT LR power above 9 dBm needs a good 5 V supply; changes apply after Restart.", 12, false, DIM));
        g.addView(text("🛰 Far mode: for the longest distance. Bluetooth Long Range only, Wi-Fi off (no ESP-NOW, hotspot or radar), "
                + "boards listen for S8 ~90% of the time and send every message ~6 times. Boards restart. Connect by Bluetooth.", 12, false, DIM));
        g.addView(row(
                pill("Far mode ON (all)", BLUE, Color.WHITE, v -> confirm("Turn on Far mode on all boards? Wi-Fi turns off and boards restart.",
                        () -> setOnAll("far", "1"))),
                pill("Far mode OFF (all)", CARD2, TXT, v -> confirm("Turn off Far mode on all boards? Boards restart with Wi-Fi back on.",
                        () -> setOnAll("far", "0")))));

        fw.addTo(s);

        g = group(s, "📍  Location");
        g.addView(text("Map, distances, saved board spots, Aim mode and the range test log are on the 🗺 Map page.", 12, false, DIM));
        g.addView(row(pill("Open Map page", CARD2, TXT, v -> showPage(5))));

        g = group(s, "🔵  This board - Bluetooth & identity");
        g.addView(row(
                choice("BLE TX", new String[]{"-12", "-9", "-6", "-3", "0", "3", "6", "9"}, null, "btx", " dBm"),
                choice("BLE Long Range", new String[]{"On", "Off"}, new String[]{"1", "0"}, "blelr", "")));
        g.addView(setRow("nickname (e.g. Gate)", "nick", InputType.TYPE_CLASS_TEXT));
        g.addView(setRow("Bluetooth name (restart)", "name", InputType.TYPE_CLASS_TEXT));
        g.addView(setRow("board ID hex (restart)", "id", InputType.TYPE_CLASS_TEXT));
        g.addView(setRow("new passkey 0-999999", "key", InputType.TYPE_CLASS_NUMBER));
        g.addView(row(choice("Web page", new String[]{"Off", "On"}, new String[]{"0", "1"}, "web", ""),
                pill("Unpair all", CARD2, TXT, v -> confirm("Remove all paired phones from this board?", () -> send("UNPAIR"))),
                pill("Restart", CARD2, RED, v -> send("RESTART"))));

        g = group(s, "🧾  Log (how data travels)");
        EditText eCmd = edit("GET", InputType.TYPE_CLASS_TEXT);
        g.addView(row(eCmd, pill("Send", CARD2, TXT, v -> send(eCmd.getText().toString()))));
        tLog = text("", 11, false, DIM);
        tLog.setTypeface(Typeface.MONOSPACE);
        g.addView(tLog);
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
        sv.setFillViewport(false);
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

    LinearLayout group(LinearLayout parent, String title) {
        TextView t = text(title, 15, true, ACC);
        t.setPadding(dp(4), dp(16), 0, dp(6));
        parent.addView(t);
        LinearLayout c = vbox();
        c.setBackground(round(CARD, 18));
        c.setPadding(dp(12), dp(10), dp(12), dp(10));
        parent.addView(c);
        return c;
    }

    Button pill(String s, int bg, int fg, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(13);
        b.setBackground(round(bg, 20));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        b.setOnClickListener(l);
        return b;
    }

    Button roundIcon(String s, int bg, View.OnClickListener l) {
        Button b = pill(s, bg, TXT, l);
        b.setTextSize(18);
        b.setPadding(0, 0, 0, 0);
        b.setBackground(round(bg, 22));
        return b;
    }

    EditText edit(String s, int type) {
        EditText e = new EditText(this);
        e.setText(s);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setTextColor(TXT);
        e.setHintTextColor(DIM);
        e.setTextSize(15);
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
        r.setPadding(0, dp(4), 0, dp(4));
        for (View v : views) {
            float w = (v instanceof EditText) ? 2f : 1f;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, w);
            lp.setMargins(dp(3), 0, dp(3), 0);
            r.addView(v, lp);
        }
        return r;
    }

    LinearLayout setRow(String hint, String key, int type) {
        EditText e = edit("", type);
        e.setHint(hint);
        return row(e, pill("Set", CARD2, TXT, v -> {
            String val = e.getText().toString().trim();
            if (val.isEmpty()) { toast("Type a value first"); return; }
            send("SET " + key + " " + val);
        }));
    }

    Button choice(String name, String[] shown, String[] values, String key, String unit) {
        return pill(name + " ▾", CARD2, TXT, v -> {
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

    void onlineChanged() {
        if (bOnline != null) bOnline.setText(online.on ? "☁ Online ✓ - tap to stop" : "☁ Online - use boards from anywhere");
        if (!online.on && !ready && !tcpUp) { lastStatus = null; state("Not connected"); }
        else updateState();
    }

    void state(String s) {
        ui.post(() -> {
            tState.setText("● " + s);
            tState.setTextColor(connected() ? GREEN : ORANGE);
        });
    }

    String myName() {
        String n = prefs.getString("name", "Me").trim().replace('|', '/').replace(';', ',');
        return n.isEmpty() ? "Me" : n;
    }

    boolean connected() { return ready || tcpUp || onlineUp; }
    boolean onlineOnly() { return onlineUp && !ready && !tcpUp; }

    String phoneLink() {
        if (tcpUp && ready) return "Wi-Fi + Bluetooth";
        if (tcpUp) return "Wi-Fi";
        if (ready) return "Bluetooth" + (txPhy == 3 ? " LR" : "");
        if (onlineUp) return "☁ Online";
        return "none";
    }

    void updateState() {
        if ((ready || tcpUp) && online.on) online.stop();   // a board is near: use it directly
        if (onlineOnly()) { state(online.label()); return; }
        if (connected()) {
            String r = ready ? " · " + rssi + " dBm" : "";
            state("Board " + boardLabel(myBoard, myNick) + " · " + phoneLink() + r);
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
            case "bt": return "BT Long Range";
            case "espnow+bt": return "ESP-NOW + BT LR";
            case "bt-full": return "BT LR (busy)";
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
    //  Chat bubbles
    // ================================================================
    LinearLayout bubbleBox(boolean out) {
        LinearLayout box = vbox();
        box.setBackground(round(out ? BLUE : CARD2, 18));
        box.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.gravity = out ? Gravity.END : Gravity.START;
        lp.setMargins(out ? dp(56) : 0, dp(4), out ? 0 : dp(56), dp(4));
        box.setLayoutParams(lp);
        return box;
    }

    void addToChat(View v) {
        ui.post(() -> {
            chatList.addView(v);
            while (chatList.getChildCount() > 200) chatList.removeViewAt(0);
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    TextView routeText(String s, boolean out) {
        TextView t = text(s, 11, false, out ? Color.rgb(205, 225, 255) : DIM);
        t.setPadding(0, dp(2), 0, 0);
        return t;
    }

    /** Text bubble; returns the TextView that holds the route lines. */
    TextView textBubble(String who, String msg, String route, boolean out) {
        LinearLayout box = bubbleBox(out);
        if (who != null) box.addView(text(who, 12, true, out ? Color.rgb(220, 235, 255) : ACC));
        TextView m = text(msg, 15, false, TXT);
        m.setPadding(0, 0, 0, 0);
        box.addView(m);
        TextView r = routeText(route == null ? "" : route, out);
        box.addView(r);
        addToChat(box);
        return r;
    }

    void systemNote(String s) {
        TextView t = text(s, 12, false, DIM);
        t.setGravity(Gravity.CENTER);
        t.setBackground(round(SURF, 12));
        t.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.setMargins(dp(24), dp(6), dp(24), dp(6));
        t.setLayoutParams(lp);
        addToChat(t);
    }

    /** kept for older call sites */
    void bubble(String main, String route, boolean out, boolean system) {
        if (system) systemNote(main);
        else textBubble(null, main, route, out);
    }

    void appendRoute(TextView t, String line) {
        ui.post(() -> t.setText(t.getText().length() == 0 ? line : t.getText() + "\n" + line));
    }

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

    void sendChat() {
        String m = eMsg.getText().toString().trim().replace('\n', ' ');
        if (m.isEmpty()) return;
        if (!connected()) { toast("Not connected - Settings → Connect, or join a board's Wi-Fi"); return; }
        if (m.startsWith("/") && m.length() > 1) {   // "/GET", "/OTAURL …": a raw board command
            send(m.substring(1));
            eMsg.setText("");
            return;
        }
        TextView r = textBubble(null, m, "sending… phone → " + phoneLink(), true);
        synchronized (waitingSent) { waitingSent.add(r); }
        send("MSG " + chatTo + " " + m);
        eMsg.setText("");
    }

    // ================================================================
    //  Photos, voice, video
    // ================================================================
    void attachMenu() {
        String[] items = {"📷  Take photo", "🖼  Photo from gallery", "🎤  Voice message", "🎬  Video clip (5 s, experimental)"};
        new AlertDialog.Builder(this).setTitle("Send").setItems(items, (d, i) -> {
            try {
                switch (i) {
                    case 0: startActivityForResult(new Intent(MediaStore.ACTION_IMAGE_CAPTURE), REQ_PHOTO); break;
                    case 1: {
                        Intent g = new Intent(Intent.ACTION_GET_CONTENT);
                        g.setType("image/*");
                        startActivityForResult(Intent.createChooser(g, "Pick a photo"), REQ_GALLERY);
                        break;
                    }
                    case 2: toggleVoice(); break;
                    case 3: {
                        Intent v = new Intent(MediaStore.ACTION_VIDEO_CAPTURE);
                        v.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 0);
                        v.putExtra(MediaStore.EXTRA_DURATION_LIMIT, 5);
                        v.putExtra(MediaStore.EXTRA_SIZE_LIMIT, (long) MAX_FILE);
                        startActivityForResult(v, REQ_VIDEO);
                        break;
                    }
                }
            } catch (ActivityNotFoundException e) {
                toast("No camera app found");
            }
        }).show();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        try {
            if (req == REQ_PHOTO) {
                Object o = data.getExtras() != null ? data.getExtras().get("data") : null;
                if (o instanceof Bitmap) sendFile("img", jpeg(scale((Bitmap) o, 360), 70));
                else if (data.getData() != null) sendFile("img", jpeg(loadScaled(data.getData(), 360), 60));
            } else if (req == REQ_GALLERY && data.getData() != null) {
                sendFile("img", jpeg(loadScaled(data.getData(), 360), 60));
            } else if (req == REQ_VIDEO && data.getData() != null) {
                byte[] v = readAll(getContentResolver().openInputStream(data.getData()));
                if (v.length > MAX_FILE) {
                    toast("Video is " + v.length / 1024 + " KB - too big (max " + MAX_FILE / 1024 + " KB). Record shorter.");
                    return;
                }
                sendFile("vid", v);
            }
        } catch (Exception e) {
            toast("Could not read the file: " + e.getMessage());
        }
    }

    Bitmap loadScaled(Uri uri, int maxSide) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= maxSide) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = getContentResolver().openInputStream(uri)) { b = BitmapFactory.decodeStream(in, null, o2); }
        if (b == null) throw new Exception("not an image");
        return scale(b, maxSide);
    }

    static Bitmap scale(Bitmap b, int maxSide) {
        int w = b.getWidth(), h = b.getHeight(), m = Math.max(w, h);
        if (m <= maxSide) return b;
        float f = maxSide / (float) m;
        return Bitmap.createScaledBitmap(b, Math.round(w * f), Math.round(h * f), true);
    }

    static byte[] jpeg(Bitmap b, int quality) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, quality, o);
        return o.toByteArray();
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            o.write(buf, 0, n);
            if (o.size() > MAX_FILE * 4) break;
        }
        in.close();
        return o.toByteArray();
    }

    void toggleVoice() {
        if (recorder != null) { stopVoice(true); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            return;
        }
        try {
            recFile = new File(getCacheDir(), "voice.amr");
            recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.AMR_NB);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB);
            recorder.setOutputFile(recFile.getAbsolutePath());
            recorder.setMaxDuration(15000);
            recorder.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) ui.post(() -> stopVoice(true));
            });
            recorder.prepare();
            recorder.start();
            recStart = System.currentTimeMillis();
            bMic.setBackground(round(RED, 22));
            ui.post(recTick);
            toast("Recording… tap 🎤 again to send (max 15 s)");
        } catch (Exception e) {
            recorder = null;
            toast("Microphone error: " + e.getMessage());
        }
    }

    final Runnable recTick = new Runnable() {
        @Override
        public void run() {
            if (recorder == null) return;
            long s = (System.currentTimeMillis() - recStart) / 1000;
            bMic.setText("■" + s);
            ui.postDelayed(this, 500);
        }
    };

    void stopVoice(boolean sendIt) {
        if (recorder == null) return;
        boolean ok = true;
        try { recorder.stop(); } catch (Exception e) { ok = false; }
        recorder.release();
        recorder = null;
        bMic.setText("🎤");
        bMic.setBackground(round(CARD2, 22));
        if (!sendIt || !ok || System.currentTimeMillis() - recStart < 700) { if (sendIt) toast("Too short"); return; }
        try { sendFile("aud", readAll(new FileInputStream(recFile))); } catch (Exception e) { toast("Voice error"); }
    }

    static String kindName(String type) {
        return type.equals("img") ? "Photo" : type.equals("aud") ? "Voice message" : type.equals("vid") ? "Video clip" : "File";
    }

    static String ext(String type) { return type.equals("img") ? ".jpg" : type.equals("aud") ? ".amr" : ".mp4"; }

    /** Split a file into parts and send them: FILE <to> <fid> <i> <n> <data>, part 0 = "type;name;bytes". */
    void sendFile(String type, byte[] data) {
        if (!connected()) { toast("Not connected"); return; }
        if (data.length == 0) return;
        if (data.length > MAX_FILE) { toast("File too big (" + data.length / 1024 + " KB)"); return; }
        String fid = Integer.toHexString(0x1000 + rnd.nextInt(0xEFFF));
        int n = (data.length + CHUNK - 1) / CHUNK;
        File f = new File(getFilesDir(), "tx_" + fid + ext(type));
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(data); } catch (Exception ignored) { }

        LinearLayout box = bubbleBox(true);
        box.addView(text(kindName(type) + " · " + data.length / 1024 + " KB · " + n + " parts", 12, true, Color.rgb(220, 235, 255)));
        box.addView(mediaView(type, f, true));
        TextView st = routeText("sending 0/" + n + " · phone → " + phoneLink(), true);
        box.addView(st);
        addToChat(box);
        txFiles.put(fid, st);

        int est = tcpUp ? Math.max(1, n / 60) : Math.max(1, n / 12);
        log("File " + fid + ": " + kindName(type) + " " + data.length + " B in " + n + " parts (~" + est + " s by " + phoneLink() + ")");
        send("FILE " + chatTo + " " + fid + " 0 " + n + " " + type + ";" + myName() + ";" + data.length);
        for (int i = 1; i <= n; i++) {
            int from = (i - 1) * CHUNK, len = Math.min(CHUNK, data.length - from);
            String b64 = Base64.encodeToString(data, from, len, Base64.NO_WRAP);
            final int k = i;
            send("FILE " + chatTo + " " + fid + " " + i + " " + n + " " + b64, () -> {
                if (k % 5 == 0 || k == n) st.setText("sending " + k + "/" + n + " · phone → " + phoneLink());
            });
        }
    }

    View mediaView(String type, File f, boolean out) {
        if (type.equals("img")) {
            ImageView iv = new ImageView(this);
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b != null) iv.setImageBitmap(b);
            iv.setAdjustViewBounds(true);
            iv.setMaxWidth(dp(230));
            iv.setMaxHeight(dp(260));
            iv.setPadding(0, dp(4), 0, dp(4));
            iv.setOnClickListener(v -> showImage(f));
            return iv;
        }
        Button b = pill(type.equals("aud") ? "▶  Play voice" : "▶  Play video", out ? Color.rgb(25, 90, 200) : CARD, TXT,
                v -> { if (type.equals("aud")) playAudio(f); else showVideo(f); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, dp(4), 0, dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    void showImage(File f) {
        Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(BitmapFactory.decodeFile(f.getAbsolutePath()));
        iv.setOnClickListener(v -> d.dismiss());
        d.setContentView(iv);
        d.show();
    }

    void playAudio(File f) {
        try {
            if (player != null) { player.release(); player = null; }
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.start();
            toast("Playing " + Math.max(1, player.getDuration() / 1000) + " s");
        } catch (Exception e) { toast("Cannot play: " + e.getMessage()); }
    }

    void showVideo(File f) {
        Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        FrameLayout fl = new FrameLayout(this);
        VideoView vv = new VideoView(this);
        fl.addView(vv, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        fl.setOnClickListener(v -> d.dismiss());
        d.setContentView(fl);
        vv.setVideoPath(f.getAbsolutePath());
        vv.setOnErrorListener((mp, w, e) -> { toast("Cannot play this video"); d.dismiss(); return true; });
        vv.setOnCompletionListener(mp -> d.dismiss());
        d.show();
        vv.start();
    }

    /** A part of a file arrived from the board. */
    void onFilePart(JSONObject o, String phoneVia) {
        String from = o.optString("from"), fid = o.optString("fid");
        String key = from + ":" + fid;
        RxFile rf = rxFiles.get(key);
        int i = o.optInt("i"), n = o.optInt("n");
        if (rf == null) {
            if (n <= 0 || n > MAX_FILE / CHUNK + 2) return;
            rf = new RxFile();
            rf.from = from;
            rf.fn = o.optString("fn");
            rf.n = n;
            rf.parts = new String[n + 1];
            rxFiles.put(key, rf);
            rf.box = bubbleBox(false);
            rf.box.addView(text("…", 12, true, ACC));
            rf.status = routeText("receiving 0/" + n, false);
            rf.box.addView(rf.status);
            addToChat(rf.box);
        }
        if (rf.done || i < 0 || i > rf.n) return;
        rf.last = System.currentTimeMillis();
        rf.via = o.optString("via");
        rf.rssi = o.optInt("rssi");
        rf.path = o.optString("p");
        if (rf.parts[i] == null) {
            rf.parts[i] = o.optString("d");
            if (i > 0) rf.got++;
        }
        if (i == 0) {
            String[] m = rf.parts[0].split(";");
            if (m.length >= 2) { rf.type = m[0]; rf.user = m[1]; }
        }
        final RxFile r = rf;
        ((TextView) rf.box.getChildAt(0)).setText(kindName(r.type) + " from " + r.user + " @ " + boardLabel(r.from, r.fn));
        if (rf.got == rf.n) finishFile(rf, phoneVia);
        else if (rf.got % 5 == 0 || i == 0) rf.status.setText("receiving " + rf.got + "/" + rf.n + " · " + viaName(rf.via) + rssiTxt(o));
    }

    void finishFile(RxFile rf, String phoneVia) {
        rf.done = true;
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        try {
            for (int i = 1; i <= rf.n; i++) all.write(Base64.decode(rf.parts[i], Base64.NO_WRAP));
        } catch (Exception e) {
            rf.status.setText("✗ damaged file");
            return;
        }
        if (rf.type.equals("?")) rf.type = "img";
        File f = new File(getFilesDir(), "rx_" + rf.from + "_" + System.currentTimeMillis() + ext(rf.type));
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(all.toByteArray()); } catch (Exception ignored) { }
        rf.parts = null;
        rf.box.addView(mediaView(rf.type, f, false), 1);
        String route = "✓ " + all.size() / 1024 + " KB · " + (rf.via.equals("local") ? "same board" :
                pathTxt(rf.path) + " · " + viaName(rf.via) + (rf.rssi != 0 ? " " + rf.rssi + " dBm" : "")) + " → phone by " + phoneVia;
        rf.status.setText(route);
        log("File from " + rf.from + " complete: " + route);
    }

    /** Mark files that stopped arriving. */
    final Runnable fileWatch = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            for (RxFile rf : rxFiles.values()) {
                if (!rf.done && !rf.failed && now - rf.last > 25000) {
                    rf.failed = true;
                    rf.status.setText("✗ incomplete: " + rf.got + "/" + rf.n + " parts arrived (signal too weak?)");
                }
            }
            ui.postDelayed(this, 3000);
        }
    };

    // ================================================================
    //  Boards page
    // ================================================================
    void renderBoards() {
        boardsList.removeAllViews();
        boardsList.setPadding(dp(12), dp(8), dp(12), dp(24));
        if (lastStatus == null) {
            LinearLayout c = card("Not connected", ORANGE, "Go to Settings → Connect, or join a board's Wi-Fi hotspot.", null);
            boardsList.addView(c);
            return;
        }
        JSONObject s = lastStatus;
        StringBuilder me = new StringBuilder();
        me.append("Wi-Fi ").append(s.optInt("wifi") == 1 ? s.optDouble("wtx") + " dBm · ch " + s.optInt("ch") : "OFF")
                .append(" · BLE ").append(s.optInt("btx")).append(" dBm").append(s.optInt("blelr") == 1 ? " LR" : "")
                .append("\nTemp ").append(s.optDouble("temp")).append(" °C · RAM ").append(s.optInt("heap"))
                .append(" KB · up ").append(s.optLong("up") / 60).append(" min · fw ").append(s.optString("fw"))
                .append(s.has("rst") ? "\nLast restart: " + s.optString("rst") : "")
                .append("\nRelayed ").append(s.optLong("relayed")).append(" · rejected ").append(s.optLong("rejected"))
                .append("\nLink mode: ").append(s.optInt("far") == 1 ? "🛰 FAR MODE (BT LR only, Wi-Fi off)" : new String[]{"Auto", "BT Long Range", "ESP-NOW", "ESP-NOW LR"}[Math.max(0, Math.min(3, s.optInt("link")))])
                .append(s.optInt("btlink") == 1 ? " · BT LR " + s.optInt("lrtx") + " dBm: sent " + s.optLong("bts") + " heard " + s.optLong("bth")
                        + (s.has("bscan") ? "\nBT send " + (s.optInt("badv") == 1 ? "on" : "OFF") + " · listen " + (s.optInt("bscan") == 1 ? "on" : "OFF") + " · any BLE " + s.optLong("bany") + " · LR " + s.optLong("blr") + (s.optString("berr").isEmpty() ? "" : " · " + s.optString("berr")) : "") : " · BT LR off")
                .append("\nESP-NOW radio: sent ").append(s.optLong("ens")).append(" · failed ").append(s.optLong("enf"))
                .append(" · heard ").append(s.optLong("enh"))
                .append(s.has("ens") && s.optLong("enh") == 0 && s.optLong("up") > 20 ? "  ⚠ hearing no other board" : "");
        JSONArray us = s.optJSONArray("users");
        me.append("\nPhones: ");
        if (us == null || us.length() == 0) me.append("-");
        else for (int i = 0; i < us.length(); i++) {
            JSONObject u = us.optJSONObject(i);
            me.append(u.optString("n")).append(" (").append(u.optString("k").equals("ble") ? "BT" : "Wi-Fi").append(")  ");
        }
        if (s.optInt("bo") == 1) me.append("\n⚠ Power dip reset - Wi-Fi TX lowered to 8.5 dBm");
        if (s.optInt("netdef") == 1) me.append("\n⚠ Default network key - change it in Settings");
        boolean far = s.optInt("far") == 1, wifiOn = s.optInt("wifi") == 1 && !far;
        int lm = s.optInt("link");
        me.insert(0, "Radios: " + linkDot("BT LR", 0, s.optInt("btlink") == 1) + "   "
                + linkDot("ESP-NOW", 0, wifiOn && lm != 1) + "   " + linkDot("Wi-Fi", 0, wifiOn) + "\n");
        boardsList.addView(card("● " + boardLabel(myBoard, myNick) + "   your board", GREEN, me.toString(), null));

        JSONArray pa = s.optJSONArray("peers");
        if (pa == null || pa.length() == 0) {
            boardsList.addView(text("No other boards seen yet. They need the same channel and network key.", 13, false, DIM));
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
            if (p.has("pn")) d.append("\n📌 ").append(p.optString("pn"));
            if (p.has("la") && s.has("la")) {
                double dm = Geo.dist(s.optDouble("la"), s.optDouble("lo"), p.optDouble("la"), p.optDouble("lo"));
                double br = Geo.bearing(s.optDouble("la"), s.optDouble("lo"), p.optDouble("la"), p.optDouble("lo"));
                d.append("\n📍 ").append(Geo.fmtDist(dm)).append(" · ").append(Math.round(br)).append("° ").append(Geo.compass(br));
            }
            JSONArray lk = p.optJSONArray("lk");
            if (lk == null && p.has("bt")) {   // older firmware: simple lights
                d.append("\n").append(linkDot("BT LR", p.optInt("bt"), p.optInt("bt") != 0))
                        .append("   ").append(linkDot("ESP-NOW", p.optInt("en"), p.optInt("en") != 0))
                        .append("   ").append(linkDot("Wi-Fi", 0, p.optInt("wf") == 1));
            }
            String extra = remoteInfo.get(id);
            Long at = remoteInfoAt.get(id);
            if (extra != null && at != null) {
                long ago = (System.currentTimeMillis() - at) / 1000;
                if (ago > 300) { remoteInfo.remove(id); remoteInfoAt.remove(id); }   // too old - tap Details again
                else d.append("\nDetails from ").append(ago < 60 ? ago + " s" : ago / 60 + " min").append(" ago:\n").append(extra);
            }
            LinearLayout btns = row(
                    pill("Ping", CARD2, GREEN, v -> { toast("Ping " + id + " ..."); remote(id, "PING"); }),
                    pill("Info", CARD2, TXT, v -> remote(id, "GET")),
                    pill("Control", CARD2, TXT, v -> remoteControl(id, p.optString("nick"))),
                    pill("Chat", BLUE, Color.WHITE, v -> { chatTo = id; prefs.edit().putString("to", id).apply(); updateToButton(); showPage(0); }));
            LinearLayout cardV = card("● " + boardLabel(id, p.optString("nick")), dot, d.toString(), btns);
            if (lk != null) cardV.addView(linkPanel(id, lk), 2);   // per-link status + ping, above the buttons
            boardsList.addView(cardV);
        }
    }

    static final String[] LK_CODE = {"bt", "en", "lr", "wf"};
    static final String[] LK_NAME = {"BT Long Range", "ESP-NOW", "ESP-NOW LR", "Wi-Fi"};
    final Map<String, String> lpingRes = new HashMap<>();

    // one row per link: live state from the boards' beacons + last ping result over exactly that link
    LinearLayout linkPanel(String id, JSONArray lk) {
        LinearLayout box = vbox();
        box.setBackground(round(CARD2, 12));
        box.setPadding(dp(10), dp(6), dp(6), dp(6));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.setMargins(0, dp(8), 0, dp(4));
        box.setLayoutParams(blp);
        for (int i = 0; i < 4; i++) {
            int v = lk.optInt(i);
            boolean on = v != 0;
            String state = on ? (v == -1 || i == 3 ? "on" : v + " dBm") : "not heard";
            String res = lpingRes.get(id + "|" + LK_CODE[i]);
            TextView tv = text((on ? "🟢 " : "⚪ ") + LK_NAME[i] + " · " + state + (res != null ? "\n    ping: " + res : ""),
                    13, false, on ? TXT : DIM);
            final String code = LK_CODE[i];
            Button b = pill("Ping", on ? BLUE : CARD, on ? Color.WHITE : DIM, v2 -> {
                if (!connected()) { toast("Not connected"); return; }
                String key = id + "|" + code;
                lpingRes.put(key, "…");
                send("LPING " + id + " " + code);
                renderBoardsAgain();
                ui.postDelayed(() -> { if ("…".equals(lpingRes.get(key))) { lpingRes.put(key, "✗ no answer in 6 s"); renderBoardsAgain(); } }, 6000);
            });
            LinearLayout r = row(tv, b);
            ((LinearLayout.LayoutParams) tv.getLayoutParams()).weight = 3f;
            box.addView(r);
        }
        box.addView(row(
                pill("🎯 Aim", ORANGE, Color.WHITE, v -> openAim(id)),
                pill("🗺 Google Maps", CARD, TXT, v -> openMaps(id))));
        return box;
    }

    void renderBoardsAgain() { renderBoards(); }

    // ================= location, map, aim, range log =================
    final Geo geo = new Geo();
    final Geo.Beeper beeper = new Geo.Beeper();
    Geo.MapView mapView;
    Geo.AimView aimView;
    boolean geoOn;
    long lastMapRender;

    void startGeo() {
        if (geoOn) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        geo.onChange = () -> {
            long now = System.currentTimeMillis();
            if (now - lastMapRender > 5000 && pages[5].getVisibility() == View.VISIBLE) { lastMapRender = now; renderMap(); }
        };
        geo.start(this);
        geoOn = true;
    }

    JSONObject peerById(String id) {
        JSONArray pa = lastStatus != null ? lastStatus.optJSONArray("peers") : null;
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            JSONObject p = pa.optJSONObject(i);
            if (p != null && id.equals(p.optString("id"))) return p;
        }
        return null;
    }

    static int bestRssi(JSONObject p) {
        int best = 0;
        JSONArray lk = p.optJSONArray("lk");
        if (lk != null) for (int i = 0; i < 3; i++) { int v = lk.optInt(i); if (v < -1 && (best == 0 || v > best)) best = v; }
        if (best == 0) best = p.optInt("rssi");
        return best;
    }

    boolean mapNorthUp;

    // ================= Map & Location page =================
    void renderMap() {
        if (mapList == null) return;
        mapList.removeAllViews();
        mapList.setPadding(dp(12), dp(8), dp(12), dp(24));
        JSONObject s = lastStatus;

        // --- status line: phone GPS, compass, where this board's position comes from
        boolean permOk = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        String gps = !permOk ? "❌ Location permission off - tap Allow below"
                : geo.fix ? (geo.acc <= 20 ? "🟢" : "🟠") + " Phone location ±" + Math.round(geo.acc) + " m (" + geo.source + ")"
                : "⚪ Phone location: searching… (turn on Location, go outside, wait ~30 s)"
                + (geoOn ? "\nSources: " + (geo.providers.isEmpty() ? "none available" : geo.providers) : "\nLocation not started");
        String comp = geo.hasCompass ? " · 🧭 compass " + Math.round(geo.heading) + "° " + Geo.compass(geo.heading) : " · no compass";
        String src = s == null ? "Not connected to a board"
                : "Board " + s.optString("id") + ": " + (s.optInt("lfix") == 1 || s.has("pn") ? "📌 " + (s.has("pn") ? s.optString("pn") : "saved spot")
                : s.has("la") ? "📱 from your phone GPS" : "no location yet");
        LinearLayout st = card("📍 " + src, s != null && s.has("la") ? GREEN : ORANGE, gps + comp, null);
        boolean precise = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!permOk) st.addView(row(pill("Allow location", BLUE, Color.WHITE, v -> askPermissions())));
        else if (!precise) {
            st.addView(text("⚠ Only approximate location allowed - distances will be rough. Allow \"Precise\" for this app.", 12, false, ORANGE));
            st.addView(row(pill("Allow precise location", BLUE, Color.WHITE, v -> askPermissions())));
        }
        if (permOk && !geoOn) startGeo();
        mapList.addView(st);

        // --- the map
        if (mapView == null) { mapView = new Geo.MapView(this); mapView.geo = geo; }
        mapView.rotate = !mapNorthUp;
        mapView.pts.clear();
        mapView.meKnown = false;
        List<JSONObject> boards = new ArrayList<>();
        if (s != null) {
            mapView.meId = s.optString("id");
            mapView.meKnown = s.has("la") || geo.fix;
            mapView.meLat = s.has("la") ? s.optDouble("la") : geo.lat;
            mapView.meLon = s.has("la") ? s.optDouble("lo") : geo.lon;
            JSONArray pa = s.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p == null) continue;
                boards.add(p);
                if (p.has("la") && !"lost".equals(p.optString("via")))
                    mapView.pts.add(new Geo.Pt(p.optString("id") + (p.optString("pn").isEmpty() ? "" : " " + p.optString("pn")),
                            p.optDouble("la"), p.optDouble("lo"), bestRssi(p)));
            }
        }
        if (mapView.getParent() != null) ((ViewGroup) mapView.getParent()).removeView(mapView);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, dp(340));
        mlp.setMargins(0, dp(6), 0, dp(4));
        mapList.addView(mapView, mlp);
        mapList.addView(text("Dots: 🟢 strong (≥ -85) · 🟠 OK (≥ -97) · 🔴 weak · rings show distance", 11, false, DIM));
        mapList.addView(row(
                pill(mapNorthUp ? "🧭 Follow compass" : "⬆ North up", CARD2, TXT, v -> { mapNorthUp = !mapNorthUp; renderMap(); }),
                pill("🗺 Google Maps", CARD2, TXT, v -> openMaps(null))));

        // --- one row per board
        TextView h = text("Boards", 15, true, ACC);
        h.setPadding(dp(4), dp(14), 0, dp(4));
        mapList.addView(h);
        if (boards.isEmpty()) mapList.addView(text(s == null ? "Connect to a board first." : "No other boards heard yet.", 13, false, DIM));
        for (JSONObject p : boards) {
            String id = p.optString("id");
            boolean lost = "lost".equals(p.optString("via"));
            int r = bestRssi(p);
            String link = linkSummary(p);
            StringBuilder b = new StringBuilder();
            if (p.has("la") && s != null && (s.has("la") || geo.fix)) {
                double la0 = s.has("la") ? s.optDouble("la") : geo.lat, lo0 = s.has("la") ? s.optDouble("lo") : geo.lon;
                double dm = Geo.dist(la0, lo0, p.optDouble("la"), p.optDouble("lo"));
                double br = Geo.bearing(la0, lo0, p.optDouble("la"), p.optDouble("lo"));
                b.append("📏 ").append(Geo.fmtDist(dm)).append("   🧭 ").append(Math.round(br)).append("° ").append(Geo.compass(br));
            } else b.append(p.has("la") ? "📏 waiting for this board's location" : "📏 no location from " + id + " yet");
            b.append("\n📶 ").append(lost ? "lost" : link).append(" · seen ").append(p.optInt("age")).append(" s ago");
            String pn = p.optString("pn");
            LinearLayout c = card("● " + boardLabel(id, p.optString("nick")) + (pn.isEmpty() ? "" : "  📌 " + pn),
                    lost ? RED : Geo.rssiColor(r), b.toString(), null);
            c.addView(row(
                    pill("🎯 Aim", ORANGE, Color.WHITE, v -> openAim(id)),
                    pill("📶 Ping", CARD2, TXT, v -> quickPing(id, p)),
                    pill("🗺 Route", CARD2, TXT, v -> openMaps(id))));
            c.addView(row(pill(pn.isEmpty() ? "📌 Save place" : "📌 Edit place", CARD2, TXT, v -> placeDialog(id))));
            String res = lastPingText(id);
            if (res != null) c.addView(text("Last ping: " + res, 12, false, DIM));
            mapList.addView(c);
        }

        // --- places (fixed boards: location + name, kept on the board and in the app)
        TextView h2 = text("📌 Places of fixed boards", 15, true, ACC);
        h2.setPadding(dp(4), dp(14), 0, dp(4));
        mapList.addView(h2);
        mapList.addView(text("For a board that stays in one place (roof, farm), stand next to it and save its place with a name. "
                + "It is stored on the board, so every phone that connects gets it, and kept in this app (survives app updates and "
                + "is put back on the board after re-flashing).", 12, false, DIM));
        if (s != null) {
            String me = s.optString("id");
            JSONObject pl = places().optJSONObject(me);
            mapList.addView(card("This board " + boardLabel(me, s.optString("nick")), pl != null ? GREEN : DIM,
                    pl != null ? "📌 " + pl.optString("n") + String.format(java.util.Locale.US, " · %.5f, %.5f", pl.optDouble("la"), pl.optDouble("lo"))
                            : "No saved place - it uses your phone's GPS while connected", null));
            ((LinearLayout) mapList.getChildAt(mapList.getChildCount() - 1)).addView(row(
                    pill("📌 Save place", BLUE, Color.WHITE, v -> placeDialog(me))),
                    -1);
        }
        {
            JSONObject all = places();
            java.util.Iterator<String> it = all.keys();
            List<String> others = new ArrayList<>();
            while (it.hasNext()) { String k = it.next(); if (s == null || !k.equals(s.optString("id"))) others.add(k); }
            if (!others.isEmpty()) {
                StringBuilder ob = new StringBuilder();
                for (String k : others) {
                    JSONObject pl = all.optJSONObject(k);
                    if (pl != null) ob.append("📌 ").append(k).append(" · ").append(pl.optString("n"))
                            .append(String.format(java.util.Locale.US, " · %.5f, %.5f", pl.optDouble("la"), pl.optDouble("lo"))).append("\n");
                }
                TextView tv = text("Saved in this app:\n" + ob.toString().trim(), 12, false, TXT);
                mapList.addView(tv);
            }
            mapList.addView(row(
                    pill("Export places", CARD2, TXT, v -> exportPlaces()),
                    pill("Import places", CARD2, TXT, v -> importPlaces())));
        }
        mapList.addView(check("Share my phone's location with my board (moving boards)", "shareloc", true));

        // --- range log preview
        TextView h3 = text("Range test log", 15, true, ACC);
        h3.setPadding(dp(4), dp(14), 0, dp(4));
        mapList.addView(h3);
        String all = prefs.getString("rlog", "");
        String[] lines = all.isEmpty() ? new String[0] : all.split("\n");
        StringBuilder rl = new StringBuilder();
        for (int i = lines.length - 1; i >= 0 && i >= lines.length - 5; i--) rl.append(niceLogLine(lines[i])).append("\n");
        TextView lt = text(lines.length == 0 ? "Every ping is saved here with distance and signal. Use 📶 Ping or the link Ping buttons."
                : rl.toString().trim(), 12, false, TXT);
        lt.setTypeface(Typeface.MONOSPACE);
        mapList.addView(lt);
        mapList.addView(row(pill("📋 Full log / share CSV", CARD2, TXT, v -> showRangeLog())));
    }

    // ================= places (fixed boards) =================
    JSONObject placesCache;
    final Map<String, Long> placePushed = new HashMap<>();

    JSONObject places() {
        if (placesCache == null) {
            try { placesCache = new JSONObject(prefs.getString("places", "{}")); } catch (Exception e) { placesCache = new JSONObject(); }
        }
        return placesCache;
    }

    void savePlaces() { prefs.edit().putString("places", places().toString()).apply(); }

    void putPlace(String id, double la, double lo, String name) {
        try {
            JSONObject pl = new JSONObject();
            pl.put("la", la); pl.put("lo", lo); pl.put("n", name);
            places().put(id, pl);
        } catch (Exception ignored) { }
        savePlaces();
    }

    /** write the place to the board itself (this board directly, others by remote command) */
    void pushPlace(String id, double la, double lo, String name) {
        String a = String.format(java.util.Locale.US, "SET loc %.5f,%.5f", la, lo), b = "SET pname " + (name.isEmpty() ? "-" : name);
        if (id.equals(myBoard)) { send(a); send(b); }
        else { remote(id, a); ui.postDelayed(() -> remote(id, b), 1500); }
        placePushed.put(id, System.currentTimeMillis());
    }

    /**
     * Places sync: a board that has a place is the truth - copy it into the app (so other phones'
     * places arrive here too). A board that lost it (re-flashed) gets it back from the app.
     * Boards without a place but known in the app are shown with the app's copy.
     */
    void syncPlaces(JSONObject st) {
        if (st.has("id")) myBoard = st.optString("id");
        try {
            List<JSONObject> all = new ArrayList<>();
            all.add(st);
            JSONArray pa = st.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) if (pa.optJSONObject(i) != null) all.add(pa.optJSONObject(i));
            boolean changed = false;
            for (JSONObject b : all) {
                String id = b.optString("id");
                if (id.isEmpty()) continue;
                boolean self = b == st;
                JSONObject pl = places().optJSONObject(id);
                boolean boardHas = b.has("pn") && b.has("la");
                if (boardHas) {
                    double la = b.optDouble("la"), lo = b.optDouble("lo");
                    String n = b.optString("pn");
                    if (pl == null || Math.abs(pl.optDouble("la") - la) > 1e-5 || Math.abs(pl.optDouble("lo") - lo) > 1e-5 || !n.equals(pl.optString("n"))) {
                        JSONObject np = new JSONObject();
                        np.put("la", la); np.put("lo", lo); np.put("n", n);
                        places().put(id, np);
                        changed = true;
                    }
                } else if (pl != null) {
                    // show the app's copy, and put it back on the board (at most every 5 min)
                    b.put("la", pl.optDouble("la"));
                    b.put("lo", pl.optDouble("lo"));
                    b.put("pn", pl.optString("n"));
                    if (self) b.put("lfix", 1);
                    Long last = placePushed.get(id);
                    boolean live = self || !"lost".equals(b.optString("via"));
                    if (connected() && live && (last == null || System.currentTimeMillis() - last > 300_000)) {
                        log("📌 Restoring place \"" + pl.optString("n") + "\" to board " + id);
                        pushPlace(id, pl.optDouble("la"), pl.optDouble("lo"), pl.optString("n"));
                    }
                }
            }
            if (changed) savePlaces();
        } catch (Exception ignored) { }
    }

    void placeDialog(String id) {
        JSONObject pl = places().optJSONObject(id);
        JSONObject b = id.equals(myBoard) ? lastStatus : peerById(id);
        LinearLayout box = vbox();
        box.setPadding(dp(20), dp(8), dp(20), dp(8));
        box.addView(text("Name of this place", 13, false, DIM));
        EditText en = edit(pl != null ? pl.optString("n") : (b != null && b.has("pn") ? b.optString("pn") : ""), android.text.InputType.TYPE_CLASS_TEXT);
        en.setHint("e.g. Roof, Farm pump, Shop");
        box.addView(en);
        String gps = geo.fix ? String.format(java.util.Locale.US, "📱 My phone's GPS now (±%d m) - stand next to the board", Math.round(geo.acc))
                : "📱 My phone's GPS - no fix yet (go outside)";
        String[] opts = b != null && b.has("la")
                ? new String[]{gps, String.format(java.util.Locale.US, "📡 Keep the board's current location (%.5f, %.5f)", b.optDouble("la"), b.optDouble("lo"))}
                : new String[]{gps};
        final int[] choice = {0};
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        for (int i = 0; i < opts.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setText(opts[i]);
            rb.setTextColor(TXT);
            rb.setId(1000 + i);
            rg.addView(rb);
        }
        rg.check(1000);
        rg.setOnCheckedChangeListener((g, cid) -> choice[0] = cid - 1000);
        box.addView(rg);
        box.addView(text("Saved on the board (shared with all phones) and in this app.", 12, false, DIM));
        AlertDialog.Builder db = new AlertDialog.Builder(this).setTitle("📌 Place for board " + id).setView(box)
                .setPositiveButton("Save", (x, y) -> {
                    String name = en.getText().toString().replace("|", "/").trim();
                    if (name.length() > 20) name = name.substring(0, 20);
                    double la, lo;
                    if (choice[0] == 0) {
                        if (!geo.fix) { toast("No GPS fix yet - go outside and wait a moment"); return; }
                        la = geo.lat; lo = geo.lon;
                    } else { la = b.optDouble("la"); lo = b.optDouble("lo"); }
                    if (name.isEmpty()) name = "Place " + id;
                    putPlace(id, la, lo, name);
                    if (connected()) pushPlace(id, la, lo, name);
                    else toast("Saved in the app - it goes to the board when you connect");
                    renderMap();
                })
                .setNegativeButton("Cancel", null);
        if (pl != null || (b != null && b.has("pn")))
            db.setNeutralButton("Remove place", (x, y) -> confirm("Remove the saved place of board " + id + "?", () -> {
                places().remove(id);
                savePlaces();
                if (connected()) {
                    if (id.equals(myBoard)) { send("SET loc 0,0"); send("SET pname -"); }
                    else { remote(id, "SET loc 0,0"); ui.postDelayed(() -> remote(id, "SET pname -"), 1500); }
                }
                renderMap();
            }));
        db.show();
    }

    void exportPlaces() {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, "C3 board places");
        i.putExtra(Intent.EXTRA_TEXT, "C3PLACES " + places().toString());
        startActivity(Intent.createChooser(i, "Export places"));
    }

    void importPlaces() {
        EditText e = edit("", android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        e.setHint("Paste the exported text here");
        e.setSingleLine(false);
        e.setMinLines(3);
        new AlertDialog.Builder(this).setTitle("Import places").setView(e)
                .setPositiveButton("Import", (x, y) -> {
                    try {
                        String s = e.getText().toString().trim();
                        s = s.substring(s.indexOf('{'));
                        JSONObject in = new JSONObject(s);
                        java.util.Iterator<String> it = in.keys();
                        int n = 0;
                        while (it.hasNext()) { String k = it.next(); places().put(k, in.getJSONObject(k)); n++; }
                        savePlaces();
                        toast("Imported " + n + " places");
                        renderMap();
                    } catch (Exception ex) { toast("Could not read that text"); }
                })
                .setNegativeButton("Cancel", null).show();
    }

    // best working link of a board, for the map page
    String linkSummary(JSONObject p) {
        JSONArray lk = p.optJSONArray("lk");
        String[] nm = {"BT LR", "ESP-NOW", "ESP-NOW LR"};
        StringBuilder b = new StringBuilder();
        if (lk != null) for (int i = 0; i < 3; i++) {
            int v = lk.optInt(i);
            if (v != 0) b.append(b.length() > 0 ? " · " : "").append(nm[i]).append(v < -1 ? " " + v : "");
        }
        if (lk != null && lk.optInt(3) != 0) b.append(b.length() > 0 ? " · " : "").append("Wi-Fi");
        return b.length() > 0 ? b.toString() : viaName(p.optString("via")) + (p.optInt("rssi") != 0 ? " " + p.optInt("rssi") + " dBm" : "");
    }

    // ping over the best live link (BT LR first - it is the long-range one)
    void quickPing(String id, JSONObject p) {
        if (!connected()) { toast("Not connected"); return; }
        JSONArray lk = p.optJSONArray("lk");
        String code = "bt";
        if (lk != null && lk.optInt(0) == 0) code = lk.optInt(2) != 0 ? "lr" : lk.optInt(1) != 0 ? "en" : lk.optInt(3) != 0 ? "wf" : "bt";
        String key = id + "|" + code;
        lpingRes.put(key, "…");
        send("LPING " + id + " " + code);
        toast("Ping " + id + " over " + Geo.AimView.linkName(code) + " …");
        ui.postDelayed(() -> { if ("…".equals(lpingRes.get(key))) { lpingRes.put(key, "✗ no answer in 6 s"); renderMap(); } }, 6000);
    }

    String lastPingText(String id) {
        for (String c : LK_CODE) {
            String r = lpingRes.get(id + "|" + c);
            if (r != null) return Geo.AimView.linkName(c) + ": " + r;
        }
        return null;
    }

    static String niceLogLine(String line) {
        String[] c = line.split(",", -1);
        if (c.length < 9) return line;
        return c[0].substring(Math.max(0, c[0].length() - 8)) + " " + c[2] + " " + c[3] + " " + c[4]
                + (c[5].isEmpty() ? "" : " " + c[5] + "ms") + (c[6].isEmpty() ? "" : " " + c[6] + "/" + c[7])
                + (c[8].isEmpty() ? "" : " " + Geo.fmtDist(Double.parseDouble(c[8])));
    }

    void openMaps(String id) {
        JSONObject s = lastStatus;
        if (s == null) return;
        double la0 = s.has("la") ? s.optDouble("la") : geo.lat, lo0 = s.has("la") ? s.optDouble("lo") : geo.lon;
        boolean meOk = s.has("la") || geo.fix;
        String url;
        if (id != null) {
            JSONObject p = peerById(id);
            if (p == null || !p.has("la")) { toast("Board " + id + " has no location yet"); return; }
            url = meOk ? String.format(java.util.Locale.US, "https://www.google.com/maps/dir/?api=1&origin=%.5f,%.5f&destination=%.5f,%.5f&travelmode=walking",
                    la0, lo0, p.optDouble("la"), p.optDouble("lo"))
                    : String.format(java.util.Locale.US, "https://www.google.com/maps/search/?api=1&query=%.5f,%.5f", p.optDouble("la"), p.optDouble("lo"));
        } else {
            StringBuilder wp = new StringBuilder();
            String last = null;
            JSONArray pa = s.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p == null || !p.has("la")) continue;
                String pt = String.format(java.util.Locale.US, "%.5f,%.5f", p.optDouble("la"), p.optDouble("lo"));
                if (last != null) wp.append(wp.length() > 0 ? "%7C" : "").append(last);
                last = pt;
            }
            if (last == null && !meOk) { toast("No locations yet"); return; }
            if (last == null) url = String.format(java.util.Locale.US, "https://www.google.com/maps/search/?api=1&query=%.5f,%.5f", la0, lo0);
            else url = String.format(java.util.Locale.US, "https://www.google.com/maps/dir/?api=1&origin=%.5f,%.5f&destination=%s&travelmode=walking", la0, lo0, last)
                    + (wp.length() > 0 ? "&waypoints=" + wp : "");
        }
        try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); }
        catch (Exception e) { toast("No maps app or browser"); }
    }

    void openAim(String id) {
        if (!connected()) { toast("Not connected"); return; }
        Dialog d = new Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        LinearLayout root = vbox();
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(24), dp(16), dp(16));
        root.addView(text("🎯 Aim at " + id, 22, true, TXT));
        root.addView(text("Point the Yagi, turn slowly, stop where the number is highest. The other board sends fast signals for 60 s "
                + "(renewed while this is open). Same reading works for both ends.", 12, false, DIM));
        aimView = new Geo.AimView(this);
        aimView.geo = geo;
        aimView.target = id;
        root.addView(aimView, new LinearLayout.LayoutParams(-1, 0, 1f));
        final boolean[] beep = {prefs.getBoolean("aimbeep", true)};
        Button bb = pill(beep[0] ? "🔊 Beep ON" : "🔇 Beep OFF", CARD2, TXT, null);
        bb.setOnClickListener(v -> {
            beep[0] = !beep[0];
            prefs.edit().putBoolean("aimbeep", beep[0]).apply();
            bb.setText(beep[0] ? "🔊 Beep ON" : "🔇 Beep OFF");
            if (beep[0]) beeper.start(); else beeper.stop();
        });
        root.addView(row(bb,
                pill("Reset best", CARD2, TXT, v -> { aimView.best = -200; aimView.bestHeading = -1; }),
                pill("Close", BLUE, Color.WHITE, v -> d.dismiss())));
        d.setContentView(root);
        final Runnable[] keep = new Runnable[1];
        keep[0] = () -> {
            if (aimView == null) return;
            send("AIM " + id);
            ui.postDelayed(keep[0], 45000);
        };
        final Runnable[] where = new Runnable[1];
        where[0] = () -> {   // keep the arrow up to date as you move
            if (aimView == null) return;
            JSONObject p = peerById(id);
            JSONObject s = lastStatus;
            boolean haveMe = geo.fix || (s != null && s.has("la"));
            if (p != null && p.has("la") && haveMe) {
                double la0 = geo.fix ? geo.lat : s.optDouble("la"), lo0 = geo.fix ? geo.lon : s.optDouble("lo");
                aimView.targetBearing = Geo.bearing(la0, lo0, p.optDouble("la"), p.optDouble("lo"));
                aimView.targetDist = Geo.dist(la0, lo0, p.optDouble("la"), p.optDouble("lo"));
            }
            ui.postDelayed(where[0], 1000);
        };
        d.setOnDismissListener(x -> {
            aimView = null;
            beeper.stop();
            ui.removeCallbacks(keep[0]);
            ui.removeCallbacks(where[0]);
        });
        d.show();
        keep[0].run();
        where[0].run();
        if (beep[0]) beeper.start();
    }

    void logRange(String id, String code, long ms, int here, int there) {
        JSONObject p = peerById(id);
        JSONObject s = lastStatus;
        String dist = "";
        if (p != null && p.has("la") && s != null && (s.has("la") || geo.fix)) {
            double la0 = s.has("la") ? s.optDouble("la") : geo.lat, lo0 = s.has("la") ? s.optDouble("lo") : geo.lon;
            dist = String.valueOf(Math.round(Geo.dist(la0, lo0, p.optDouble("la"), p.optDouble("lo"))));
        }
        String time = new java.text.SimpleDateFormat("dd-MM HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
        String line = time + "," + myBoard + "," + id + "," + Geo.AimView.linkName(code) + "," + (ms < 0 ? "FAIL" : "OK") + ","
                + (ms < 0 ? "" : ms) + "," + (here != 0 ? here : "") + "," + (there != 0 ? there : "") + "," + dist
                + (geo.fix ? String.format(java.util.Locale.US, ",%.5f,%.5f", geo.lat, geo.lon) : ",,");
        String all = prefs.getString("rlog", "");
        String[] lines = all.isEmpty() ? new String[0] : all.split("\n");
        StringBuilder b = new StringBuilder();
        for (int i = Math.max(0, lines.length - 399); i < lines.length; i++) b.append(lines[i]).append("\n");
        b.append(line);
        prefs.edit().putString("rlog", b.toString()).apply();
    }

    void showRangeLog() {
        String all = prefs.getString("rlog", "");
        String head = "time,from,to,link,result,ms,dBm_here,dBm_there,distance_m,phone_lat,phone_lon";
        StringBuilder nice = new StringBuilder();
        String[] lines = all.isEmpty() ? new String[0] : all.split("\n");
        for (int i = lines.length - 1; i >= 0 && i >= lines.length - 60; i--) {
            String[] c = lines[i].split(",", -1);
            if (c.length < 9) continue;
            nice.append(c[0]).append("  ").append(c[2]).append(" ").append(c[3]).append(": ").append(c[4])
                    .append(c[5].isEmpty() ? "" : " " + c[5] + " ms").append(c[6].isEmpty() ? "" : " · " + c[6] + "/" + c[7] + " dBm")
                    .append(c[8].isEmpty() ? "" : " · " + Geo.fmtDist(Double.parseDouble(c[8]))).append("\n");
        }
        TextView tv = text(lines.length == 0 ? "No pings yet. Use the Ping buttons on a board card - every result is saved here with distance and signal."
                : lines.length + " results (newest first):\n\n" + nice, 12, false, TXT);
        tv.setTypeface(Typeface.MONOSPACE);
        ScrollView sv = new ScrollView(this);
        sv.setPadding(dp(16), dp(8), dp(16), dp(8));
        sv.addView(tv);
        new AlertDialog.Builder(this).setTitle("📋 Range test log").setView(sv)
                .setPositiveButton("Share CSV", (x, y) -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("text/plain");
                    i.putExtra(Intent.EXTRA_SUBJECT, "C3 range test log");
                    i.putExtra(Intent.EXTRA_TEXT, head + "\n" + all);
                    startActivity(Intent.createChooser(i, "Share range log"));
                })
                .setNeutralButton("Clear", (x, y) -> confirm("Delete the whole range log?", () -> prefs.edit().remove("rlog").apply()))
                .setNegativeButton("Close", null).show();
    }

    String linkDot(String name, int rssi, boolean on) {
        return (on ? "🟢 " : "⚪ ") + name + (on && rssi != 0 ? " " + rssi : on ? " on" : " off");
    }

    LinearLayout card(String title, int dotColor, String body, View extra) {
        LinearLayout c = vbox();
        c.setBackground(round(CARD, 18));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(6), 0, dp(6));
        c.setLayoutParams(lp);
        c.addView(text(title, 16, true, dotColor));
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
                "Restart board", "Passkey for this board (saved in app)", "Board link mode", "BT LR power"};
        new AlertDialog.Builder(this).setTitle("Control " + boardLabel(id, nick)).setItems(items, (d, i) -> {
            switch (i) {
                case 0: pickRemote(id, "wtx", new String[]{"2", "5", "8.5", "11", "13", "15", "17", "19.5", "20"}); break;
                case 1: pickRemote(id, "btx", new String[]{"-12", "-6", "0", "3", "6", "9"}); break;
                case 2: pickRemote(id, "wmode", new String[]{"0", "1", "2"}); break;
                case 3: pickRemote(id, "blelr", new String[]{"1", "0"}); break;
                case 4: askText("Nickname for " + id, nick, v -> remote(id, "SET nick " + v)); break;
                case 5: confirm("Restart board " + id + "?", () -> remote(id, "RESTART")); break;
                case 6: askText("Passkey of board " + id, boardKey(id), v -> prefs.edit().putString("pk_" + id, v).apply()); break;
                case 7: pickRemote(id, "link", new String[]{"0", "1", "2", "3"}); break;
                case 8: pickRemote(id, "lrtx", new String[]{"9", "15", "20"}); break;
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

    /** Change one setting on every board we can reach, then on this board. */
    void setOnAll(String key, String value) {
        if (!connected()) { toast("Not connected"); return; }
        int n = 0;
        if (lastStatus != null) {
            JSONArray pa = lastStatus.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p != null && !"lost".equals(p.optString("via"))) { remote(p.optString("id"), "SET " + key + " " + value); n++; }
            }
        }
        ui.postDelayed(() -> send("SET " + key + " " + value), n > 0 ? 2500 : 0);
        toast("Setting " + key + " = " + value + " on " + (n + 1) + " boards");
        log("SET " + key + " " + value + " on this board and " + n + " other boards");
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
    //  Packets page
    // ================================================================
    void toggleMon() {
        if (!connected()) { toast("Not connected"); return; }
        monOn = !monOn;
        send("MON " + (monOn ? 1 : 0));
        bMon.setText(monOn ? "■  Stop monitor" : "▶  Start monitor");
        bMon.setBackground(round(monOn ? RED : BLUE, 20));
    }

    boolean pktMatch(JSONObject o) {
        return pktFilter.equals("all") || pktFilter.equals(o.optString("k")) || pktFilter.equals(o.optString("d"));
    }

    void addPacket(JSONObject o) {
        packets.add(0, o);
        while (packets.size() > 150) packets.remove(packets.size() - 1);
        if (pktMatch(o)) pktList.addView(pktView(o), 0);
        while (pktList.getChildCount() > 150) pktList.removeViewAt(pktList.getChildCount() - 1);
    }

    void renderPackets() {
        pktList.removeAllViews();
        for (JSONObject o : packets) if (pktMatch(o)) pktList.addView(pktView(o));
        if (packets.isEmpty()) {
            TextView t = text(monOn ? "Waiting for packets…" : "Tap Start monitor to see every packet that passes your board.", 13, false, DIM);
            t.setPadding(dp(4), dp(12), dp(4), 0);
            pktList.addView(t);
        }
    }

    View pktView(JSONObject o) {
        String d = o.optString("d");
        TextView t = text("", 11, false, TXT);
        t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(3), 0, dp(3));
        t.setLayoutParams(lp);
        if (d.equals("rej")) {
            t.setBackground(round(Color.rgb(64, 28, 30), 12));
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
            case "F": kind = "FILE"; break;
            default: kind = o.optString("k");
        }
        String dir = d.equals("tx") ? "SENT" : d.equals("fwd") ? "RELAY" : "RECV";
        String to = o.optString("to").equals("0000") ? "all" : o.optString("to");
        t.setBackground(round(CARD, 12));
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

    String lastBoard = null;

    final Runnable pickNearest = () -> {
        pickScheduled = false;
        if (gatt != null) return;
        int[] r = new int[1];
        String a = bestOther(r);
        // After a drop, go back to the board we were on unless another one is clearly closer
        if (lastBoard != null && switchTo == null) {
            int[] lv = null;
            synchronized (seen) { lv = seen.get(lastBoard); }
            int now = (int) (System.currentTimeMillis() / 1000);
            if (lv != null && now - lv[1] <= 30 && (a == null || r[0] < lv[0] + 10)) { a = lastBoard; r[0] = lv[0]; }
        }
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
                if (a != null && r[0] > rssi + 10 && !fw.busy) {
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
                int variant = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
                boolean auto = prefs.getBoolean("autoPin", true);
                // Only the classic PIN request (variant 0) can be answered with setPin().
                // Bluetooth LE passkey entry must go through Android's own popup, so leave it visible.
                if (auto && variant == BluetoothDevice.PAIRING_VARIANT_PIN) {
                    log("Pairing request (PIN) - sending passkey " + key());
                    try { d.setPin(key().getBytes(StandardCharsets.UTF_8)); }
                    catch (Exception e) { log("Auto passkey failed - type " + key() + " in the popup"); }
                } else {
                    log("Pairing request (type " + variant + ") - type " + key() + " in the Android popup");
                    toast("Type passkey " + key() + " in the pairing popup");
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                int s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                int prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
                if (s == BluetoothDevice.BOND_BONDED) { log("Paired OK"); ui.postDelayed(() -> connect(), 500); }
                else if (s == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING) {
                    prefs.edit().putBoolean("autoPin", false).apply();   // next time just show Android's popup
                    state("Pairing failed - check passkey, then Connect again");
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

    void send(String cmd) { send(cmd, null); }

    /** Send a command; onSent runs when it has left the phone (used for file progress). */
    void send(String cmd, Runnable onSent) {
        cmd = cmd.trim().replace('\n', ' ');
        if (cmd.isEmpty()) return;
        if (!connected()) { toast("Not connected"); return; }
        if (fw.busy && tcpUp) return;   // firmware bytes are on the Wi-Fi link right now
        final String c = cmd;
        if (onlineOnly()) {   // through the server: the board runs it at its next report
            if (c.equals("GET")) { online.poll(); return; }
            if (c.startsWith("LOC ") || c.startsWith("AIM ") || c.startsWith("SPEED ") || c.startsWith("WEB") || c.startsWith("FILE ")
                    || c.startsWith("BLAST") || c.startsWith("RADAR") || c.startsWith("OTA ")) {
                toast("Not available online - connect to a board for this");
                return;
            }
            log("> " + c.replaceAll("^(RCMD \\S+ )\\S+", "$1****") + "   [phone → server → board]");
            online.command(c);
            if (onSent != null) ui.post(onSent);
            return;
        }
        boolean quiet = c.equals("GET") || c.startsWith("LOC ") || c.startsWith("AIM ") || c.startsWith("SPEED ")
                || c.startsWith("WEBRE ") || (speed.active() && c.startsWith("RCMD ")) || (c.startsWith("FILE ") && !c.matches("^FILE \\S+ \\S+ 0 .*"));
        if (!quiet) log("> " + c.replaceAll("^(RCMD \\S+ )\\S+", "$1****") + "   [phone → board by " + (tcpUp ? "Wi-Fi" : "Bluetooth") + "]");
        if (tcpUp) {
            io.execute(() -> { tcpWrite(c); if (onSent != null) ui.post(onSent); });
            return;
        }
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
            if (!ok) { log("Bluetooth write failed: " + (quiet ? "file part" : c)); opDone(); }
            else if (onSent != null) ui.post(onSent);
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
            if (connected() && pollCount % 4 == 0 && geo.fix && prefs.getBoolean("shareloc", true))
                send(String.format(java.util.Locale.US, "LOC %.5f,%.5f", geo.lat, geo.lon));
            radar.tick();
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
            lastBoard = device.getAddress();
            // Phone Long Range only when the phone is far from its board. Near the
            // board the normal PHY is faster and does not clash with the boards'
            // own Long Range link.
            if (cLr.isChecked() && adapter.isLeCodedPhySupported()) {
                ui.postDelayed(() -> { if (gatt != null && rssi < -80) gatt.setPreferredPhy(BluetoothDevice.PHY_LE_CODED_MASK,
                        BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_OPTION_S8); }, 4000);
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
        if (line.startsWith("#")) { speed.onBlastData(line.length() + 1); return; }   // speed-test filler
        try {
            JSONObject o = new JSONObject(line);
            if (fw.onLine(o)) return;
            if (speed.onLine(o, line)) return;
            switch (o.optString("t")) {
                case "st": showStatus(o); radar.updateBoards(o); break;
                case "radar": radar.onData(o); break;
                case "rstate": radar.onState(o); break;
                case "web": inet.onWeb(o); break;
                case "net": inet.onNet(o); break;
                case "log": inet.onLog(o); break;
                case "scan":
                    if (inet.onScan(o)) break;
                    if (radar.fast != null && radar.fast.onScan(o)) break;
                    showScan(o);
                    break;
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
                    textBubble(who, o.optString("text"), route, false);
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
                        b.setText(r);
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
                case "aim": {
                    if (aimView != null && o.optString("id").equals(aimView.target)) {
                        aimView.reading(o.optString("link"), o.optInt("rssi"));
                        beeper.rssi = o.optInt("rssi");
                        beeper.lastAt = System.currentTimeMillis();
                    }
                    break;
                }
                case "lping": {
                    String id = o.optString("id"), code = o.optString("link");
                    long ms = o.optLong("ms");
                    String r = ms < 0 ? "✗ " + o.optString("err", "no answer")
                            : "✓ " + ms + " ms" + (o.optInt("rssi") != 0 ? " · here " + o.optInt("rssi") + " / there " + o.optInt("rr") + " dBm" : "");
                    lpingRes.put(id + "|" + code, r);
                    log("Ping " + id + " over " + code + ": " + r);
                    logRange(id, code, ms, o.optInt("rssi"), o.optInt("rr"));
                    if (pages[5].getVisibility() == View.VISIBLE) renderMap();
                    renderBoardsAgain();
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
                    remoteInfoAt.put(id, System.currentTimeMillis());
                    log("reply from " + id + ": " + txt.replace('\n', ' '));
                    renderBoards();
                    break;
                }
                case "pkt": addPacket(o); break;
                case "fch": onFilePart(o, phoneVia); break;
                case "fsent": {
                    TextView st = txFiles.get(o.optString("fid"));
                    String r = "phone → " + boardLabel(myBoard, myNick) + " → " + viaName(o.optString("via"))
                            + (o.optString("to").equals("0000") ? " → everyone" : " → " + o.optString("to"));
                    if (st != null && o.optInt("i") == o.optInt("n")) st.setText("✓ all " + o.optInt("n") + " parts sent · " + r);
                    if (o.optInt("i") == 0) log("File " + o.optString("fid") + " started: " + r);
                    else log("File " + o.optString("fid") + " sent: " + r);
                    break;
                }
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
                + (s.has("rst") ? " · last restart: " + s.optString("rst") : "")
                + (s.optInt("bo") == 1 ? "\n⚠ power dip - TX lowered" : "");
    }

    void showStatus(JSONObject o) {
        syncPlaces(o);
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
        tNet.setText((o.optInt("netdef") == 1 ? "⚠ default key" : "🔒 private") + " · " + live + " boards · "
                + (us != null ? us.length() : 0) + " phones");
        renderBoards();
        fw.showInfo();
        inet.showState();
        if (pages[5] != null && pages[5].getVisibility() == View.VISIBLE) renderMap();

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
