package com.c3.control;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fast radar (full screen). Boards join the phone's hotspot and stream every CSI measurement
 * (52 Wi-Fi sub-channel amplitudes per ping) to the phone by UDP; the phone does the heavy maths:
 *
 *  - per-packet normalisation (divide by the mean amplitude - removes the radio's automatic gain jumps)
 *  - PCA over the 52 sub-channels in a 3 s window; the 1st component is dropped and the next ones
 *    measure movement (as in CARM, "Understanding and Modeling of WiFi Signal Based Human Activity Recognition")
 *  - spectrogram = short-time FFT of the 2nd component (fast movement = energy at higher frequencies;
 *    a ceiling fan shows as a steady line)
 *  - breathing: band 0.1-0.6 Hz, each sub-channel scored by "breathing-to-noise ratio", best ones vote
 *  - 3D room: radio tomography - every link sees an ellipse around its line; overlapping ellipses locate movement
 */
class FastRadar {
    final MainActivity a;
    final RadarPage r;
    Dialog d;
    TextView tStatus, tInfo;
    Button bLink;
    FrameLayout content;
    final View[] tabs = new View[5];
    final TextView[] tabBtns = new TextView[5];
    int tab = 0;
    MotionView motionV;
    SpecView specV;
    SubView subV;
    BreathView breathV;
    Room3D roomV;

    volatile boolean running, listening;
    DatagramSocket sock;
    final Object lock = new Object();
    final Map<String, Lnk> links = new LinkedHashMap<>();
    final Map<String, Board> boards = new LinkedHashMap<>();
    String selKey = "";
    long startedAt, lastRefresh;
    boolean calibrating;
    long calibEnd;

    // shared time window for the zoomable views
    long span = 60_000, end = 0;
    boolean live = true;

    static final int SC = 52;
    static final int[] COLS = {Color.rgb(96, 170, 255), Color.rgb(80, 220, 120), Color.rgb(255, 190, 70), Color.rgb(230, 120, 255),
            Color.rgb(255, 120, 130), Color.rgb(120, 230, 230), Color.rgb(200, 200, 90), Color.rgb(170, 140, 255)};

    static class Board {
        String id, nick = "";
        InetAddress ip;
        long seen;
        int rate;
        long offset = Long.MIN_VALUE;   // phone time - board time (min latency)
    }

    static class Lnk {
        String key, tx, rx;
        int color;
        static final int CAP = 6000;   // 2-5 min of raw packets
        final long[] t = new long[CAP];
        final float[][] amp = new float[CAP][];
        final int[] rssi = new int[CAP];
        int n = 0, head = 0;
        static final int MCAP = 2400;   // motion values (4 per s = 10 min)
        final long[] mt = new long[MCAP];
        final float[] mv = new float[MCAP];
        int mn = 0, mh = 0;
        float base = -1, ratio = 0;
        final List<Float> calib = new ArrayList<>();
        float[] v2;        // 2nd principal direction (for the spectrogram)
        int pkts = 0;
        float pps = 0;
        long ppsAt = 0;
        long last = 0;

        int idx(int i) { return (head - n + i + CAP) % CAP; }

        void add(long time, float[] a, int r) {
            t[head] = time; amp[head] = a; rssi[head] = r;
            head = (head + 1) % CAP; n = Math.min(CAP, n + 1);
            pkts++; last = time;
        }

        int from(long t0) {
            int lo = 0, hi = n;
            while (lo < hi) { int m = (lo + hi) >>> 1; if (t[idx(m)] < t0) lo = m + 1; else hi = m; }
            return lo;
        }

        void addMotion(long time, float v) {
            mt[mh] = time; mv[mh] = v; mh = (mh + 1) % MCAP; mn = Math.min(MCAP, mn + 1);
        }

        int midx(int i) { return (mh - mn + i + MCAP) % MCAP; }
    }

    // spectrogram + breathing of the selected link
    static final int SPCAP = 2400;
    final long[] spT = new long[SPCAP];
    final float[][] spCol = new float[SPCAP][];
    int spN = 0, spH = 0;
    float spFs = 20;
    float bpm = 0, bConf = 0;
    String bNote = "";
    float[] bWave = new float[0], bSpec = new float[0];
    float bSpecFmax = 1;
    String fanNote = "";

    FastRadar(MainActivity a, RadarPage r) { this.a = a; this.r = r; }

    // ================================================================
    //  UI
    // ================================================================
    void open() {
        d = new Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        LinearLayout root = a.vbox();
        root.setBackgroundColor(MainActivity.BG);
        root.setPadding(a.dp(10), a.dp(10), a.dp(10), a.dp(8));

        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(a.text("🚀 Fast radar", 20, true, MainActivity.TXT), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = a.text("✕", 22, true, MainActivity.TXT);
        close.setPadding(a.dp(14), 0, a.dp(6), 0);
        close.setOnClickListener(v -> d.dismiss());
        head.addView(close);
        root.addView(head);
        tStatus = a.text("", 12, false, MainActivity.DIM);
        root.addView(tStatus);

        bLink = a.pill("Link ▾", MainActivity.CARD2, MainActivity.TXT, v -> nextLink());
        root.addView(a.row(
                a.pill("▶ Start", MainActivity.GREEN, Color.BLACK, v -> start()),
                a.pill("■ Stop", MainActivity.RED, Color.BLACK, v -> stop()),
                a.pill("Calibrate", MainActivity.BLUE, Color.WHITE, v -> calibrate()),
                bLink));

        LinearLayout tabRow = new LinearLayout(a);
        String[] names = {"Motion", "Spectrum", "Sub-ch", "Breath", "3D room"};
        for (int i = 0; i < 5; i++) {
            final int k = i;
            TextView t = a.text(names[i], 12, true, MainActivity.TXT);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, a.dp(7), 0, a.dp(7));
            t.setOnClickListener(v -> showTab(k));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.setMargins(a.dp(2), a.dp(6), a.dp(2), a.dp(4));
            tabRow.addView(t, lp);
            tabBtns[i] = t;
        }
        root.addView(tabRow);

        content = new FrameLayout(a);
        motionV = new MotionView(a, this);
        specV = new SpecView(a, this);
        subV = new SubView(a, this);
        breathV = new BreathView(a, this);
        roomV = new Room3D(a, this);
        tabs[0] = motionV; tabs[1] = specV; tabs[2] = subV; tabs[3] = breathV; tabs[4] = roomV;
        for (View v : tabs) content.addView(v, new FrameLayout.LayoutParams(-1, -1));
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));

        tInfo = a.text("", 11, false, MainActivity.DIM);
        root.addView(tInfo);
        root.addView(a.row(
                a.pill("⚙ Network", MainActivity.CARD2, MainActivity.TXT, v -> hotspotDialog()),
                a.pill("📐 Room & positions", MainActivity.CARD2, MainActivity.TXT, v -> roomDialog()),
                a.pill(a.prefs.getBoolean("frPhoneTx", true) ? "📡 Extra node ON" : "📡 Extra node OFF", MainActivity.CARD2, MainActivity.TXT, v -> {
                    boolean on = !a.prefs.getBoolean("frPhoneTx", true);
                    a.prefs.edit().putBoolean("frPhoneTx", on).apply();
                    ((Button) v).setText(on ? "📡 Extra node ON" : "📡 Extra node OFF");
                })));

        d.setContentView(root);
        d.setOnDismissListener(x -> { if (running) stop(); listening = false; d = null; });
        d.show();
        showTab(a.prefs.getInt("frTab", 0));
        listen();
        a.ui.post(tick);
        if (netSsid().isEmpty()) hotspotDialog();
    }

    void showTab(int k) {
        tab = k;
        a.prefs.edit().putInt("frTab", k).apply();
        for (int i = 0; i < 5; i++) {
            tabs[i].setVisibility(i == k ? View.VISIBLE : View.GONE);
            tabBtns[i].setBackground(a.round(i == k ? MainActivity.BLUE : MainActivity.CARD2, 14));
            tabBtns[i].setTextColor(i == k ? Color.WHITE : MainActivity.TXT);
        }
        String[] info = {
                "Movement per link in \"× quiet noise\" (PCA, 1st component dropped). Pinch = zoom time, drag = scroll back, double-tap = live. Orange dashed = motion limit.",
                "Spectrogram of the selected link: height = how fast something moves (Hz), colour = strength. Walking fills higher rows; a fan shows as a steady horizontal line.",
                "All 52 Wi-Fi sub-channels of the selected link over time (normalised, change from the mean). Stripes = movement; calm = still.",
                "Breathing (stay still 1-3 m from the line between two nodes): sub-channels with the clearest 0.1-0.6 Hz rhythm vote. Needs ~20 s of stillness.",
                "Your hall in 3D: walls, furniture (assumed), fan, boards, router and links. Floor glows where links see movement; the figure walks there. Dashed lines = reflections. Drag = turn, pinch = zoom, double tap = next view."};
        tInfo.setText(info[k]);
    }

    void nextLink() {
        List<String> keys;
        synchronized (lock) { keys = new ArrayList<>(links.keySet()); }
        if (keys.isEmpty()) { a.toast("No links yet"); return; }
        int i = keys.indexOf(selKey);
        selKey = keys.get((i + 1) % keys.size());
        synchronized (lock) { spN = 0; spH = 0; }
        bLink.setText("Link: " + label(selKey) + " ▾");
    }

    String nodeName(String id) { return id.equals("FFFF") ? (routerMode() ? "Router" : "Phone") : r.name(id); }

    String label(String key) {
        Lnk l = links.get(key);
        return l == null ? key : nodeName(l.tx) + "→" + nodeName(l.rx);
    }

    EditText scanTarget, scanPw;

    /** scan result from the board: let the user pick a network (only 2.4 GHz ones appear - all the board can use) */
    boolean onScan(JSONObject o) {
        if (scanTarget == null) return false;
        final EditText target = scanTarget, pw = scanPw;
        scanTarget = null;
        org.json.JSONArray l = o.optJSONArray("list");
        List<String> names = new ArrayList<>(), labels = new ArrayList<>();
        if (l != null) for (int i = 0; i < l.length(); i++) {
            JSONObject n = l.optJSONObject(i);
            if (n == null) continue;
            String s = n.optString("s");
            if (s.isEmpty() || s.startsWith("C3-") || names.contains(s)) continue;   // hidden networks and our own boards
            int rs = n.optInt("r");
            names.add(s);
            labels.add((n.optInt("o") == 1 ? "🔓 " : "🔒 ") + s + "   " + (rs >= -60 ? "▂▄▆█" : rs >= -70 ? "▂▄▆" : rs >= -80 ? "▂▄" : "▂")
                    + " " + rs + " dBm · ch " + n.optInt("c"));
        }
        if (names.isEmpty()) { a.toast(o.has("err") ? "Scan: " + o.optString("err") : "No Wi-Fi found by the board"); return true; }
        new android.app.AlertDialog.Builder(a).setTitle("Wi-Fi seen by the board (2.4 GHz)")
                .setItems(labels.toArray(new String[0]), (x, i) -> {
                    target.setText(names.get(i));
                    if (pw != null) pw.requestFocus();
                    a.toast("Now type the password of \"" + names.get(i) + "\"");
                })
                .setNegativeButton("Cancel", null).show();
        return true;
    }

    boolean routerMode() { return a.prefs.getInt("frNet", 0) == 1; }
    String netSsid() { return a.prefs.getString(routerMode() ? "rtSsid" : "hsSsid", ""); }
    String netPass() { return a.prefs.getString(routerMode() ? "rtPass" : "hsPass", ""); }

    /** this phone's Wi-Fi address (router mode: the boards send to it) */
    static String phoneWifiIp() {
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || !ni.getName().startsWith("wlan")) continue;
                for (InetAddress ad : java.util.Collections.list(ni.getInetAddresses()))
                    if (ad instanceof java.net.Inet4Address && ad.isSiteLocalAddress()) return ad.getHostAddress();
            }
        } catch (Exception ignored) { }
        return "";
    }

    String fastCmd() {
        String ss = netSsid(), pw = netPass();
        String cmd = "RADAR fast " + String.join(",", r.selected) + " " + a.prefs.getInt("radarRate", 20) + " " + hex(ss) + " " + (pw.isEmpty() ? "00" : hex(pw));
        if (routerMode()) cmd += " " + phoneWifiIp();
        return cmd;
    }

    void hotspotDialog() {
        LinearLayout box = a.vbox();
        box.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(8));
        final int[] mode = {a.prefs.getInt("frNet", 0)};
        android.widget.RadioGroup rg = new android.widget.RadioGroup(a);
        String[] opts = {"📱 This phone's hotspot (set it to 2.4 GHz)", "📶 Room Wi-Fi / router (e.g. Jio) - phone joins it too; the router becomes a radar node"};
        for (int i = 0; i < 2; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(a);
            rb.setText(opts[i]);
            rb.setTextColor(MainActivity.TXT);
            rb.setId(2000 + i);
            rg.addView(rb);
        }
        rg.check(2000 + mode[0]);
        box.addView(rg);
        EditText es = a.edit("", android.text.InputType.TYPE_CLASS_TEXT);
        EditText ep = a.edit("", android.text.InputType.TYPE_CLASS_TEXT);
        Runnable fill = () -> {
            es.setText(a.prefs.getString(mode[0] == 1 ? "rtSsid" : "hsSsid", ""));
            ep.setText(a.prefs.getString(mode[0] == 1 ? "rtPass" : "hsPass", ""));
            es.setHint(mode[0] == 1 ? "Wi-Fi name (2.4 GHz)" : "Hotspot name");
            ep.setHint(mode[0] == 1 ? "Wi-Fi password" : "Hotspot password");
        };
        fill.run();
        rg.setOnCheckedChangeListener((g, id) -> { mode[0] = id - 2000; fill.run(); });
        box.addView(a.row(a.pill("🔍 Search Wi-Fi (the board scans)", MainActivity.BLUE, Color.WHITE, v -> {
            if (!a.connected()) { a.toast("Connect to a board first"); return; }
            scanTarget = es;
            scanPw = ep;
            a.send("SCAN");
            a.toast("Board is scanning… (~3 s)");
        })));
        box.addView(es);
        box.addView(ep);
        box.addView(a.text("Router mode: connect THIS phone to the same Wi-Fi before Start. The boards use only 2.4 GHz - "
                + "if the router has separate 2.4/5 GHz names, use the 2.4 GHz one. Name and password go to the boards encrypted.", 12, false, MainActivity.DIM));
        new android.app.AlertDialog.Builder(a).setTitle("Network for fast radar").setView(box)
                .setPositiveButton("Save", (x, y) -> {
                    a.prefs.edit().putInt("frNet", mode[0])
                            .putString(mode[0] == 1 ? "rtSsid" : "hsSsid", es.getText().toString().trim())
                            .putString(mode[0] == 1 ? "rtPass" : "hsPass", ep.getText().toString()).apply();
                    if (roomV != null) roomV.invalidate();
                })
                .setNegativeButton("Cancel", null).show();
    }

    // ================================================================
    //  Start / stop / calibrate
    // ================================================================
    static String hex(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) b.append(String.format("%02x", x & 0xFF));
        return b.toString();
    }

    void start() {
        if (!a.connected()) { a.toast("Connect to a board by Bluetooth first"); return; }
        String ss = netSsid();
        if (ss.isEmpty()) { hotspotDialog(); return; }
        if (r.selected.isEmpty()) { a.toast("Pick the boards on the Radar page first"); return; }
        if (routerMode() && phoneWifiIp().isEmpty()) { a.toast("Connect this phone to \"" + ss + "\" first"); return; }
        a.send(fastCmd());
        running = true;
        startedAt = lastRefresh = System.currentTimeMillis();
        a.toast("Boards are joining \"" + ss + "\" - takes ~5-15 s");
    }

    void stop() {
        if (a.connected()) a.send("RADAR off");
        running = false;
        a.toast("Fast radar off - boards go back to the long-range mesh");
    }

    void calibrate() {
        if (links.isEmpty()) { a.toast("Start first and wait for data"); return; }
        synchronized (lock) { for (Lnk l : links.values()) l.calib.clear(); }
        calibrating = true;
        calibEnd = System.currentTimeMillis() + 15_000;
        a.toast("Calibrating 15 s - keep the room empty or completely still");
    }

    void onState(JSONObject o) {
        if (d == null) return;
        String err = o.optString("err");
        if (!err.isEmpty()) a.toast("Radar: " + err);
    }

    // ================================================================
    //  UDP: raw CSI in, phone pings out
    // ================================================================
    void listen() {
        if (listening) return;
        listening = true;
        new Thread(() -> {
            try {
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.bind(new InetSocketAddress(4211));
                sock.setSoTimeout(500);
                byte[] buf = new byte[1600];
                while (listening) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try { sock.receive(p); } catch (java.net.SocketTimeoutException e) { continue; }
                    onPacket(p.getData(), p.getLength(), p.getAddress());
                }
            } catch (Exception e) {
                a.ui.post(() -> a.toast("Fast radar receiver: " + e.getMessage()));
            } finally {
                try { if (sock != null) sock.close(); } catch (Exception ignored) { }
                listening = false;
            }
        }, "fastradar-rx").start();
        new Thread(() -> {   // phone as transmitter: small packets to every board
            try (DatagramSocket ps = new DatagramSocket()) {
                byte[] ping = {'P', 'H', 0, 0, 0, 0, 0, 0};
                while (listening) {
                    int rate = Math.max(5, a.prefs.getInt("radarRate", 20));
                    if (running && a.prefs.getBoolean("frPhoneTx", true)) {
                        List<InetAddress> ips = new ArrayList<>();
                        long now = System.currentTimeMillis();
                        synchronized (lock) { for (Board b : boards.values()) if (b.ip != null && now - b.seen < 5000) ips.add(b.ip); }
                        for (InetAddress ip : ips) {
                            try { ps.send(new DatagramPacket(ping, ping.length, ip, 4212)); } catch (Exception ignored) { }
                        }
                    }
                    Thread.sleep(1000 / rate);
                }
            } catch (Exception ignored) { }
        }, "fastradar-ping").start();
    }

    static String hex4(int v) { return String.format("%04X", v & 0xFFFF); }

    void onPacket(byte[] b, int len, InetAddress from) {
        long now = System.currentTimeMillis();
        if (len >= 4 && b[0] == 'C' && b[1] == 'H') {   // CH<id>|nick|rate|sent
            String[] f = new String(b, 2, len - 2, StandardCharsets.UTF_8).split("\\|");
            synchronized (lock) {
                Board bd = boards.get(f[0]);
                if (bd == null) { bd = new Board(); bd.id = f[0]; boards.put(f[0], bd); }
                bd.ip = from; bd.seen = now;
                if (f.length > 1) bd.nick = f[1];
                if (f.length > 2) try { bd.rate = Integer.parseInt(f[2]); } catch (Exception ignored) { }
            }
            return;
        }
        if (len < 3 || b[0] != 'C' || b[1] != 'S' || b[2] != 1) return;
        synchronized (lock) {
            for (int o = 3; o + 63 <= len; o += 63) {
                int tx = (b[o] & 255) << 8 | (b[o + 1] & 255), rx = (b[o + 2] & 255) << 8 | (b[o + 3] & 255);
                long bt = ((long) (b[o + 6] & 255) << 24) | ((b[o + 7] & 255) << 16) | ((b[o + 8] & 255) << 8) | (b[o + 9] & 255);
                int rssi = b[o + 10];
                float[] am = new float[SC];
                float m = 0;
                for (int i = 0; i < SC; i++) { am[i] = b[o + 11 + i] & 255; m += am[i]; }
                m /= SC;
                if (m <= 0) continue;
                for (int i = 0; i < SC; i++) am[i] /= m;           // per-packet normalisation (automatic gain)
                String rxId = hex4(rx), txId = hex4(tx);
                Board bd = boards.get(rxId);
                if (bd == null) { bd = new Board(); bd.id = rxId; boards.put(rxId, bd); }
                long off = now - bt;
                if (bd.offset == Long.MIN_VALUE || off < bd.offset) bd.offset = off; else bd.offset += 1;   // follow clock drift slowly
                long t = bt + bd.offset;
                String key = txId + ">" + rxId;
                Lnk l = links.get(key);
                if (l == null) {
                    l = new Lnk();
                    l.key = key; l.tx = txId; l.rx = rxId;
                    l.color = COLS[links.size() % COLS.length];
                    links.put(key, l);
                    if (selKey.isEmpty()) selKey = key;
                }
                l.add(t, am, rssi);
            }
        }
    }

    // ================================================================
    //  Processing (every 250 ms)
    // ================================================================
    long lastBreath = 0;

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (d == null) return;
            long now = System.currentTimeMillis();
            if (running && a.connected() && now - lastRefresh > 50_000) {
                lastRefresh = now;
                a.send(fastCmd());
            }
            synchronized (lock) {
                for (Lnk l : links.values()) process(l, now);
                if (calibrating && now > calibEnd) {
                    calibrating = false;
                    int c = 0;
                    for (Lnk l : links.values()) {
                        if (l.calib.size() < 10) continue;
                        float[] v = new float[l.calib.size()];
                        for (int i = 0; i < v.length; i++) v[i] = l.calib.get(i);
                        Arrays.sort(v);
                        l.base = Math.max(v[v.length / 2], 1e-6f);
                        c++;
                    }
                    final int cc = c;
                    a.ui.post(() -> a.toast("Calibrated " + cc + " links"));
                }
                Lnk s = links.get(selKey);
                if (s != null) {
                    spectrumColumn(s, now);
                    if (now - lastBreath > 1000) { lastBreath = now; breathing(s, now); }
                }
            }
            status(now);
            tabs[tab].invalidate();
            a.ui.postDelayed(this, 250);
        }
    };

    void status(long now) {
        StringBuilder sb = new StringBuilder();
        int joined = 0;
        synchronized (lock) {
            for (Board b : boards.values()) if (now - b.seen < 4000) joined++;
            for (Lnk l : links.values()) {
                if (now - l.ppsAt >= 1000) { l.pps = l.pkts * 1000f / Math.max(1, now - l.ppsAt); l.pkts = 0; l.ppsAt = now; }
            }
            int liveN = 0;
            float pps = 0;
            for (Lnk l : links.values()) if (now - l.last < 3000) { liveN++; pps += l.pps; }
            sb.append(running ? "ON" : "off").append(" · ").append(joined).append(routerMode() ? " board(s) on Wi-Fi · " : " board(s) on hotspot · ").append(liveN).append(" links · ")
                    .append(Math.round(pps)).append(" pkts/s").append(calibrating ? " · CALIBRATING…" : "");
        }
        if (running && joined == 0 && now - startedAt > 20_000) sb.append(routerMode()
                ? "\n⚠ no board joined - 2.4 GHz Wi-Fi name/password right? phone on the same Wi-Fi? (⚙ Network)"
                : "\n⚠ no board joined - hotspot on? 2.4 GHz? name/password right? (⚙ Network)");
        if (!fanNote.isEmpty()) sb.append("\n").append(fanNote);
        tStatus.setText(sb.toString());
        if (!selKey.isEmpty()) bLink.setText("Link: " + label(selKey) + " ▾");
    }

    /** PCA over the last 3 s: movement = variance in components 2-4 (1st dropped, CARM). */
    void process(Lnk l, long now) {
        int i0 = l.from(now - 3000), n = l.n - i0;
        if (n < 20 || now - l.last > 2000) return;
        double[] mean = new double[SC];
        for (int i = i0; i < l.n; i++) { float[] am = l.amp[l.idx(i)]; for (int k = 0; k < SC; k++) mean[k] += am[k]; }
        for (int k = 0; k < SC; k++) mean[k] /= n;
        double[][] C = new double[SC][SC];
        double[] x = new double[SC];
        for (int i = i0; i < l.n; i++) {
            float[] am = l.amp[l.idx(i)];
            for (int k = 0; k < SC; k++) x[k] = am[k] - mean[k];
            for (int p = 0; p < SC; p++) { double xp = x[p]; if (xp == 0) continue; double[] row = C[p]; for (int q = p; q < SC; q++) row[q] += xp * x[q]; }
        }
        for (int p = 0; p < SC; p++) for (int q = p; q < SC; q++) { C[p][q] /= n; C[q][p] = C[p][q]; }
        double[] lam = new double[4];
        double[][] vec = new double[4][];
        for (int c = 0; c < 4; c++) {
            double[] v = new double[SC];
            for (int k = 0; k < SC; k++) v[k] = Math.sin(k * (c + 1) * 0.37 + c) + 0.1;
            double lv = 0;
            for (int it = 0; it < 30; it++) {
                double[] w = new double[SC];
                for (int p = 0; p < SC; p++) { double s = 0; double[] row = C[p]; for (int q = 0; q < SC; q++) s += row[q] * v[q]; w[p] = s; }
                double nn = 0;
                for (double z : w) nn += z * z;
                nn = Math.sqrt(nn);
                if (nn < 1e-15) break;
                for (int k = 0; k < SC; k++) v[k] = w[k] / nn;
                lv = nn;
            }
            lam[c] = lv; vec[c] = v;
            for (int p = 0; p < SC; p++) for (int q = 0; q < SC; q++) C[p][q] -= lv * v[p] * v[q];   // deflate
        }
        float motion = (float) (lam[1] + lam[2] + lam[3]);
        float[] v2 = new float[SC];
        for (int k = 0; k < SC; k++) v2[k] = (float) vec[1][k];
        l.v2 = v2;
        if (calibrating) l.calib.add(motion);
        if (l.base < 0) l.base = Math.max(motion, 1e-6f);
        float ratio = motion / l.base;
        if (!calibrating && ratio < 1.5f) l.base = l.base * 0.99f + motion * 0.01f;   // follow the quiet level slowly
        l.ratio = ratio;
        l.addMotion(now, ratio);
    }

    /** one spectrogram column: FFT of the 2nd principal component over ~1.6 s */
    void spectrumColumn(Lnk l, long now) {
        if (l.v2 == null) return;
        int i0 = l.from(now - 4000), n = l.n - i0;
        if (n < 16) return;
        float fs = (n - 1) * 1000f / Math.max(1, l.t[l.idx(l.n - 1)] - l.t[l.idx(i0)]);
        spFs = fs;
        int N = 16;
        while (N * 2 <= n && N < 128 && N * 2 <= fs * 1.6f + 8) N *= 2;
        double[] re = new double[N], im = new double[N];
        double m = 0;
        for (int i = 0; i < N; i++) {
            float[] am = l.amp[l.idx(l.n - N + i)];
            double s = 0;
            for (int k = 0; k < SC; k++) s += am[k] * l.v2[k];
            re[i] = s; m += s;
        }
        m /= N;
        for (int i = 0; i < N; i++) re[i] = (re[i] - m) * (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1)));
        fft(re, im, false);
        float[] col = new float[N / 2];
        for (int k = 0; k < N / 2; k++) col[k] = (float) (10 * Math.log10(1e-12 + re[k] * re[k] + im[k] * im[k]));
        spT[spH] = now; spCol[spH] = col; spH = (spH + 1) % SPCAP; spN = Math.min(SPCAP, spN + 1);
        // fan check: one bin above 1 Hz that stays strongest for the last ~10 s
        if (spN > 40) {
            int[] votes = new int[N / 2];
            int cols = 0;
            for (int j = 0; j < 40; j++) {
                float[] c = spCol[(spH - 1 - j + SPCAP) % SPCAP];
                if (c == null || c.length != N / 2) continue;
                int best = -1;
                float bv = -999;
                for (int k = 2; k < c.length; k++) if (c[k] > bv) { bv = c[k]; best = k; }
                float freq = best * fs / N;
                if (best >= 0 && freq > 1.0f) votes[best]++;
                cols++;
            }
            int vb = 0;
            for (int k = 0; k < votes.length; k++) if (votes[k] > votes[vb]) vb = k;
            fanNote = cols > 30 && votes[vb] > cols * 0.7f ? String.format(Locale.US, "⚙ steady %.1f Hz line - fan or machine (not a person)", vb * fs / N) : "";
        }
    }

    /** breathing: 0.1-0.6 Hz; each sub-channel scored by breathing-to-noise ratio, best 8 vote */
    void breathing(Lnk l, long now) {
        int i0 = l.from(now - 40_000), n = l.n - i0;
        if (n < 100) { bpm = 0; bNote = "collecting… stay still"; return; }
        float dur = (l.t[l.idx(l.n - 1)] - l.t[l.idx(i0)]) / 1000f;
        if (dur < 20) { bpm = 0; bNote = String.format(Locale.US, "collecting… %.0f / 20 s", dur); return; }
        if (l.ratio > r.limit()) { bpm = 0; bNote = "moving - breathing needs stillness"; return; }
        float fs = (n - 1) / dur;
        // resample to ~10 Hz to keep the FFT small
        int dec = Math.max(1, Math.round(fs / 10));
        int m = n / dec;
        float fsd = fs / dec;
        int N = 512;
        while (N < m * 2 && N < 4096) N *= 2;
        double df = fsd / N;
        int b0 = (int) Math.ceil(0.1 / df), b1 = (int) Math.floor(0.6 / df), n1 = Math.min(N / 2 - 1, (int) Math.floor(Math.min(3.0, fsd / 2) / df));
        if (b1 <= b0) return;
        double[] vote = new double[b1 - b0 + 1];
        double[][] keepRe = new double[SC][], keepIm = new double[SC][];
        double[] bnr = new double[SC];
        for (int k = 0; k < SC; k++) {
            double[] re = new double[N], im = new double[N];
            double sx = 0, sy = 0, sxy = 0, sxx = 0;
            for (int j = 0; j < m; j++) {
                double v = 0;
                for (int q = 0; q < dec; q++) v += l.amp[l.idx(i0 + j * dec + q)][k];
                v /= dec;
                re[j] = v; sx += j; sy += v; sxy += j * v; sxx += (double) j * j;
            }
            double slope = (m * sxy - sx * sy) / Math.max(1e-9, m * sxx - sx * sx), icp = (sy - slope * sx) / m;
            for (int j = 0; j < m; j++) re[j] -= icp + slope * j;          // detrend
            fft(re, im, false);
            double in = 0, out = 0;
            for (int f = 1; f <= n1; f++) { double p = re[f] * re[f] + im[f] * im[f]; if (f >= b0 && f <= b1) in += p; else if (f > b1) out += p; }
            bnr[k] = in / Math.max(1e-12, out);
            keepRe[k] = re; keepIm[k] = im;
        }
        Integer[] order = new Integer[SC];
        for (int k = 0; k < SC; k++) order[k] = k;
        Arrays.sort(order, (p, q) -> Double.compare(bnr[q], bnr[p]));
        for (int j = 0; j < 8; j++) {
            int k = order[j];
            double tot = 0;
            for (int f = b0; f <= b1; f++) tot += keepRe[k][f] * keepRe[k][f] + keepIm[k][f] * keepIm[k][f];
            for (int f = b0; f <= b1; f++) vote[f - b0] += (keepRe[k][f] * keepRe[k][f] + keepIm[k][f] * keepIm[k][f]) / Math.max(1e-12, tot) * bnr[k];
        }
        int pk = 0;
        double mean = 0;
        for (int f = 0; f < vote.length; f++) { mean += vote[f]; if (vote[f] > vote[pk]) pk = f; }
        mean /= vote.length;
        float conf = (float) (vote[pk] / Math.max(1e-12, mean));
        bConf = conf;
        bSpec = new float[vote.length];
        double vmax = vote[pk];
        for (int f = 0; f < vote.length; f++) bSpec[f] = (float) (vote[f] / Math.max(1e-12, vmax));
        bSpecFmax = (float) (b1 * df);
        if (conf < 2.5f) { bpm = 0; bNote = "no clear rhythm (move closer to the line, stay still)"; }
        else { bpm = (float) ((pk + b0) * df * 60); bNote = conf > 5 ? "clear" : "weak"; }
        // waveform of the best sub-channel, band-limited
        int best = order[0];
        double[] re = keepRe[best].clone(), im = keepIm[best].clone();
        for (int f = 0; f < N; f++) {
            int ff = f <= N / 2 ? f : N - f;
            if (ff < b0 || ff > b1) { re[f] = 0; im[f] = 0; }
        }
        fft(re, im, true);
        int show = Math.min(m, (int) (30 * fsd));
        bWave = new float[show];
        for (int j = 0; j < show; j++) bWave[j] = (float) re[m - show + j];
    }

    /** in-place radix-2 FFT (inverse scales by 1/N) */
    static void fft(double[] re, double[] im, boolean inv) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) { double t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = 2 * Math.PI / len * (inv ? 1 : -1), wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    double ur = re[i + k], ui = im[i + k];
                    double vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci, vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr;
                    re[i + k] = ur + vr; im[i + k] = ui + vi;
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi;
                    double nr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr; cr = nr;
                }
            }
        }
        if (inv) for (int i = 0; i < n; i++) { re[i] /= n; im[i] /= n; }
    }

    // ================================================================
    //  Room & node positions (metres)
    // ================================================================
    float roomL() { return a.prefs.getFloat("rmL", 7.3f); }
    float roomW() { return a.prefs.getFloat("rmW", 3.35f); }
    float roomH() { return a.prefs.getFloat("rmH", 2.9f); }

    /** x along the length, y across, z up */
    float[] nodePos(String id, int idx, int total) {
        String s = a.prefs.getString("np_" + id, "");
        if (s.split(",").length == 3) {
            String[] v = s.split(",");
            try { return new float[]{Float.parseFloat(v[0]), Float.parseFloat(v[1]), Float.parseFloat(v[2])}; } catch (Exception ignored) { }
        }
        if (id.equals("FFFF")) return routerMode() ? new float[]{roomL() - 1.2f, 0.3f, 2.2f} : new float[]{roomL() / 2, roomW() - 0.5f, 0.8f};
        float L = roomL(), W = roomW();
        if (idx == 0) return new float[]{0.3f, 0.4f, 1.0f};
        if (idx == 1) return new float[]{L - 0.3f, W * 0.4f, 1.0f};
        return new float[]{L / 2, W - 0.3f, 1.0f};
    }

    List<String> nodes() {
        List<String> out = new ArrayList<>(r.selected);
        if (a.prefs.getBoolean("frPhoneTx", true)) out.add("FFFF");
        return out;
    }

    void roomDialog() {
        LinearLayout box = a.vbox();
        box.setPadding(a.dp(20), a.dp(6), a.dp(20), a.dp(6));
        box.addView(a.text("Room size in metres (24 ft = 7.3 m, 11 ft = 3.35 m). x = along the length from the entrance, "
                + "y = across from the left wall, z = height.", 12, false, MainActivity.DIM));
        EditText eL = a.edit(String.valueOf(roomL()), android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText eW = a.edit(String.valueOf(roomW()), android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText eH = a.edit(String.valueOf(roomH()), android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        box.addView(a.text("Length / width / height (m)", 12, true, MainActivity.TXT));
        LinearLayout rr = new LinearLayout(a);
        for (EditText e : new EditText[]{eL, eW, eH}) rr.addView(e, new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(rr);
        List<String> ns = nodes();
        List<EditText> pos = new ArrayList<>();
        for (int i = 0; i < ns.size(); i++) {
            float[] p = nodePos(ns.get(i), i, ns.size());
            box.addView(a.text(nodeName(ns.get(i)) + "  (x, y, z in m)", 12, true, MainActivity.TXT));
            EditText e = a.edit(String.format(Locale.US, "%.2f,%.2f,%.2f", p[0], p[1], p[2]), android.text.InputType.TYPE_CLASS_TEXT);
            box.addView(e);
            pos.add(e);
        }
        box.addView(a.text("3D view", 12, true, MainActivity.TXT));
        box.addView(a.check("Furniture (assumed: sofa, table, TV, door, window)", "rmFurn", true));
        box.addView(a.check("Ceiling fan in the middle", "rmFan", true));
        box.addView(a.check("Show reflections (wall / floor / ceiling paths)", "rmRefl", true));
        android.widget.ScrollView sv = new android.widget.ScrollView(a);
        sv.addView(box);
        new android.app.AlertDialog.Builder(a).setTitle("📐 Room & positions").setView(sv)
                .setPositiveButton("Save", (x, y) -> {
                    try {
                        a.prefs.edit().putFloat("rmL", Float.parseFloat(eL.getText().toString()))
                                .putFloat("rmW", Float.parseFloat(eW.getText().toString()))
                                .putFloat("rmH", Float.parseFloat(eH.getText().toString())).apply();
                    } catch (Exception ignored) { }
                    for (int i = 0; i < ns.size(); i++) a.prefs.edit().putString("np_" + ns.get(i), pos.get(i).getText().toString().replace(" ", "")).apply();
                    roomV.invalidate();
                })
                .setNegativeButton("Cancel", null).show();
    }

    // ================================================================
    //  Views
    // ================================================================
    /** base: shared time window, pinch = zoom, drag = scroll back, double tap = live */
    static abstract class TimeView extends View {
        final FastRadar f;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final ScaleGestureDetector sg;
        final GestureDetector gd;
        final float dn;

        TimeView(Context c, FastRadar f) {
            super(c);
            this.f = f;
            dn = c.getResources().getDisplayMetrics().density;
            sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    float s = d.getCurrentSpanX() > 10 && d.getPreviousSpanX() > 10 ? d.getPreviousSpanX() / d.getCurrentSpanX() : 1 / d.getScaleFactor();
                    f.span = (long) Math.max(5_000, Math.min(600_000, f.span * s));
                    invalidate();
                    return true;
                }
            });
            gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDoubleTap(MotionEvent e) { f.live = true; invalidate(); return true; }
                @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                    if (sg.isInProgress()) return false;
                    if (f.live) { f.live = false; f.end = System.currentTimeMillis(); }
                    f.end = Math.min(System.currentTimeMillis(), f.end + (long) (dx / Math.max(1, getWidth()) * f.span));
                    invalidate();
                    return true;
                }
            });
        }

        long tEnd() { return f.live ? System.currentTimeMillis() : f.end; }

        @Override public boolean onTouchEvent(MotionEvent e) { sg.onTouchEvent(e); gd.onTouchEvent(e); return true; }

        void frame(Canvas c, String title) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(14, 20, 27));
            c.drawRoundRect(0, 0, getWidth(), getHeight(), 12 * dn, 12 * dn, p);
            p.setColor(Color.rgb(150, 162, 176));
            p.setTextSize(11 * dn);
            p.setTextAlign(Paint.Align.LEFT);
            c.drawText(title + "  ·  window " + (f.span < 60_000 ? f.span / 1000 + " s" : String.format(Locale.US, "%.1f min", f.span / 60000f))
                    + (f.live ? "" : "  ·  ⏸ double-tap = live"), 8 * dn, 14 * dn, p);
        }

        void timeAxis(Canvas c, float left, float right, float y) {
            long te = tEnd(), ts = te - f.span;
            long step = f.span <= 20_000 ? 5_000 : f.span <= 60_000 ? 10_000 : f.span <= 180_000 ? 30_000 : 60_000;
            SimpleDateFormat tf = new SimpleDateFormat("HH:mm:ss", Locale.US);
            p.setTextSize(10 * dn);
            p.setTextAlign(Paint.Align.CENTER);
            for (long t = (ts / step + 1) * step; t < te; t += step) {
                float x = left + (right - left) * (t - ts) / (float) f.span;
                p.setColor(Color.rgb(32, 42, 54));
                c.drawLine(x, 20 * dn, x, y - 12 * dn, p);
                p.setColor(Color.rgb(130, 142, 156));
                c.drawText(tf.format(new Date(t)), x, y, p);
            }
            p.setTextAlign(Paint.Align.LEFT);
        }
    }

    static class MotionView extends TimeView {
        MotionView(Context c, FastRadar f) { super(c, f); }

        @Override protected void onDraw(Canvas c) {
            frame(c, "Movement per link (× quiet noise)");
            float w = getWidth(), h = getHeight(), left = 34 * dn, top = 24 * dn, bottom = h - 18 * dn, right = w - 6 * dn;
            long te = tEnd(), ts = te - f.span;
            float T = f.r.limit();
            float max = T * 1.6f;
            synchronized (f.lock) {
                for (Lnk l : f.links.values()) for (int i = 0; i < l.mn; i++) { int k = l.midx(i); if (l.mt[k] >= ts) max = Math.max(max, l.mv[k]); }
            }
            max *= 1.08f;
            timeAxis(c, left, right, h - 4 * dn);
            p.setTextSize(10 * dn);
            for (float v : new float[]{1, T, max / 2, max * 0.95f}) {
                float y = bottom - (bottom - top) * v / max;
                p.setColor(Color.rgb(32, 42, 54));
                c.drawLine(left, y, right, y, p);
                p.setColor(Color.rgb(130, 142, 156));
                c.drawText(v >= 10 ? String.format(Locale.US, "%.0f", v) : String.format(Locale.US, "%.1f", v), 2 * dn, y + 4 * dn, p);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f * dn);
            p.setPathEffect(new DashPathEffect(new float[]{8 * dn, 6 * dn}, 0));
            p.setColor(MainActivity.ORANGE);
            float yT = bottom - (bottom - top) * T / max;
            c.drawLine(left, yT, right, yT, p);
            p.setPathEffect(null);
            int legend = 0;
            synchronized (f.lock) {
                for (Lnk l : f.links.values()) {
                    Path path = new Path();
                    boolean first = true;
                    for (int i = 0; i < l.mn; i++) {
                        int k = l.midx(i);
                        if (l.mt[k] < ts - 1000 || l.mt[k] > te) continue;
                        float x = left + (right - left) * (l.mt[k] - ts) / (float) f.span, y = bottom - (bottom - top) * Math.min(l.mv[k], max) / max;
                        if (first) { path.moveTo(Math.max(left, x), y); first = false; } else path.lineTo(x, y);
                    }
                    p.setColor(l.color);
                    p.setStrokeWidth((l.key.equals(f.selKey) ? 2.8f : 1.6f) * dn);
                    c.save(); c.clipRect(left, 0, right, h); c.drawPath(path, p); c.restore();
                    p.setStyle(Paint.Style.FILL);
                    p.setTextSize(11 * dn);
                    c.drawText("● " + f.label(l.key) + String.format(Locale.US, " %.1f×", l.ratio), left + 6 * dn, top + (12 + 13 * legend++) * dn, p);
                    p.setStyle(Paint.Style.STROKE);
                }
            }
            p.setStyle(Paint.Style.FILL);
            if (f.links.isEmpty()) {
                p.setColor(MainActivity.DIM);
                p.setTextSize(13 * dn);
                c.drawText("No data yet - ⚙ Network, then ▶ Start", left + 8 * dn, h / 2, p);
            }
        }
    }

    static int viridis(float t) {
        t = Math.max(0, Math.min(1, t));
        int[][] c = {{20, 18, 60}, {60, 40, 140}, {40, 120, 160}, {50, 190, 120}, {250, 230, 40}};
        float x = t * 4;
        int i = Math.min(3, (int) x);
        float u = x - i;
        return Color.rgb((int) (c[i][0] + u * (c[i + 1][0] - c[i][0])), (int) (c[i][1] + u * (c[i + 1][1] - c[i][1])), (int) (c[i][2] + u * (c[i + 1][2] - c[i][2])));
    }

    static class SpecView extends TimeView {
        SpecView(Context c, FastRadar f) { super(c, f); }

        @Override protected void onDraw(Canvas c) {
            frame(c, "Spectrogram · " + f.label(f.selKey));
            float w = getWidth(), h = getHeight(), left = 34 * dn, top = 24 * dn, bottom = h - 18 * dn, right = w - 6 * dn;
            long te = tEnd(), ts = te - f.span;
            timeAxis(c, left, right, h - 4 * dn);
            synchronized (f.lock) {
                if (f.spN == 0) return;
                List<Float> all = new ArrayList<>();
                for (int i = 0; i < f.spN; i += 3) {
                    int k = (f.spH - f.spN + i + SPCAP) % SPCAP;
                    if (f.spT[k] < ts || f.spCol[k] == null) continue;
                    for (float v : f.spCol[k]) all.add(v);
                }
                if (all.isEmpty()) return;
                float[] sv = new float[all.size()];
                for (int i = 0; i < sv.length; i++) sv[i] = all.get(i);
                Arrays.sort(sv);
                float lo = sv[(int) (sv.length * 0.10f)], hi = sv[(int) (sv.length * 0.995f)];
                if (hi - lo < 6) hi = lo + 6;
                for (int i = 0; i < f.spN; i++) {
                    int k = (f.spH - f.spN + i + SPCAP) % SPCAP;
                    float[] col = f.spCol[k];
                    if (col == null || f.spT[k] < ts - 500) continue;
                    long tn = i + 1 < f.spN ? f.spT[(k + 1) % SPCAP] : f.spT[k] + 250;
                    float x1 = left + (right - left) * (f.spT[k] - ts) / (float) f.span, x2 = left + (right - left) * (tn - ts) / (float) f.span + 1;
                    float bh = (bottom - top) / col.length;
                    for (int b = 1; b < col.length; b++) {
                        p.setColor(viridis((col[b] - lo) / (hi - lo)));
                        c.drawRect(Math.max(left, x1), bottom - (b + 1) * bh, x2, bottom - b * bh + 1, p);
                    }
                }
                p.setColor(Color.rgb(150, 162, 176));
                p.setTextSize(10 * dn);
                float fmax = f.spFs / 2;
                for (float hz : new float[]{1, 2, 5, 10, 20}) {
                    if (hz > fmax) break;
                    float y = bottom - (bottom - top) * hz / fmax;
                    c.drawText(hz + "Hz", 2 * dn, y + 4 * dn, p);
                }
            }
        }
    }

    static class SubView extends TimeView {
        SubView(Context c, FastRadar f) { super(c, f); }

        @Override protected void onDraw(Canvas c) {
            frame(c, "52 sub-channels · " + f.label(f.selKey));
            float w = getWidth(), h = getHeight(), left = 34 * dn, top = 24 * dn, bottom = h - 18 * dn, right = w - 6 * dn;
            long te = tEnd(), ts = te - f.span;
            timeAxis(c, left, right, h - 4 * dn);
            synchronized (f.lock) {
                Lnk l = f.links.get(f.selKey);
                if (l == null || l.n == 0) return;
                int i0 = Math.max(0, l.from(ts) - 1);
                int cnt = l.n - i0;
                if (cnt <= 0) return;
                float[] mean = new float[SC];
                for (int i = i0; i < l.n; i++) { float[] am = l.amp[l.idx(i)]; for (int k = 0; k < SC; k++) mean[k] += am[k]; }
                for (int k = 0; k < SC; k++) mean[k] /= cnt;
                // colour scale = 95th percentile of |change|
                float[] dv = new float[Math.min(cnt, 400) * SC];
                int dn2 = 0, stepI = Math.max(1, cnt / 400);
                for (int i = i0; i < l.n && dn2 + SC <= dv.length; i += stepI) { float[] am = l.amp[l.idx(i)]; for (int k = 0; k < SC; k++) dv[dn2++] = Math.abs(am[k] - mean[k]); }
                Arrays.sort(dv, 0, dn2);
                float sc = Math.max(0.01f, dn2 > 0 ? dv[(int) (dn2 * 0.95f)] : 0.05f);
                int px = (int) (right - left);
                int step = Math.max(1, cnt / Math.max(1, px));
                float bh = (bottom - top) / SC;
                for (int i = i0; i < l.n; i += step) {
                    int k = l.idx(i);
                    long t = l.t[k];
                    float x1 = left + (right - left) * (t - ts) / (float) f.span;
                    long t2 = i + step < l.n ? l.t[l.idx(i + step)] : t + 100;
                    float x2 = left + (right - left) * (t2 - ts) / (float) f.span + 1;
                    if (x2 < left) continue;
                    float[] am = l.amp[k];
                    for (int s = 0; s < SC; s++) {
                        float v = (am[s] - mean[s]) / sc;
                        p.setColor(RadarPage.Waterfall.diverge(v));
                        c.drawRect(Math.max(left, x1), bottom - (s + 1) * bh, x2, bottom - s * bh + 1, p);
                    }
                }
                p.setColor(Color.rgb(150, 162, 176));
                p.setTextSize(10 * dn);
                c.drawText("sc 0", 2 * dn, bottom, p);
                c.drawText("sc 51", 2 * dn, top + 10 * dn, p);
            }
        }
    }

    static class BreathView extends View {
        final FastRadar f;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float dn;
        BreathView(Context c, FastRadar f) { super(c); this.f = f; dn = c.getResources().getDisplayMetrics().density; }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(14, 20, 27));
            c.drawRoundRect(0, 0, w, h, 12 * dn, 12 * dn, p);
            p.setTextAlign(Paint.Align.CENTER);
            p.setColor(f.bpm > 0 ? (f.bConf > 5 ? MainActivity.GREEN : MainActivity.ORANGE) : MainActivity.DIM);
            p.setTextSize(64 * dn);
            p.setFakeBoldText(true);
            c.drawText(f.bpm > 0 ? String.format(Locale.US, "%.0f", f.bpm) : "–", w / 2, 76 * dn, p);
            p.setFakeBoldText(false);
            p.setTextSize(14 * dn);
            p.setColor(MainActivity.TXT);
            c.drawText("breaths / min  ·  " + f.bNote + (f.bConf > 0 ? String.format(Locale.US, "  ·  clarity %.1f", f.bConf) : ""), w / 2, 100 * dn, p);
            p.setTextSize(12 * dn);
            p.setColor(MainActivity.DIM);
            c.drawText(f.label(f.selKey) + " · experimental, not medical", w / 2, 118 * dn, p);
            p.setTextAlign(Paint.Align.LEFT);
            // waveform
            float wt = 134 * dn, wb = h * 0.62f;
            p.setColor(Color.rgb(150, 162, 176));
            c.drawText("breathing wave (last 30 s, best sub-channel, 0.1-0.6 Hz)", 8 * dn, wt + 10 * dn, p);
            float[] wv = f.bWave;
            if (wv.length > 2) {
                float mx = 1e-9f;
                for (float v : wv) mx = Math.max(mx, Math.abs(v));
                Path path = new Path();
                float mid = (wt + 16 * dn + wb) / 2, amp = (wb - wt - 20 * dn) / 2;
                for (int i = 0; i < wv.length; i++) {
                    float x = 8 * dn + (w - 16 * dn) * i / (wv.length - 1), y = mid - amp * wv[i] / mx;
                    if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                }
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.5f * dn);
                p.setColor(MainActivity.ACC);
                c.drawPath(path, p);
                p.setStyle(Paint.Style.FILL);
            }
            // spectrum
            float st = wb + 18 * dn, sb = h - 22 * dn;
            p.setColor(Color.rgb(150, 162, 176));
            c.drawText("rhythm spectrum (votes of the best 8 sub-channels)", 8 * dn, st, p);
            float[] sp = f.bSpec;
            if (sp.length > 1) {
                float bw = (w - 16 * dn) / sp.length;
                for (int i = 0; i < sp.length; i++) {
                    p.setColor(viridis(sp[i]));
                    c.drawRect(8 * dn + i * bw, sb - (sb - st - 8 * dn) * sp[i], 8 * dn + (i + 1) * bw - 1, sb, p);
                }
                p.setColor(Color.rgb(150, 162, 176));
                p.setTextSize(10 * dn);
                c.drawText("6 /min", 8 * dn, h - 6 * dn, p);
                p.setTextAlign(Paint.Align.RIGHT);
                c.drawText(String.format(Locale.US, "%.0f /min", f.bSpecFmax * 60), w - 8 * dn, h - 6 * dn, p);
                p.setTextAlign(Paint.Align.LEFT);
            }
        }
    }

    /**
     * 3D model of the hall (default 24 x 11 ft): shaded walls, floor, assumed furniture, ceiling fan,
     * boards, router, radio links with their wall/floor reflections, the floor heat map (radio tomography)
     * and a person figure that walks to where the links see movement.
     * Cut-away view: the two walls nearest the camera are hidden. Drag = turn, pinch = zoom, double tap = next view.
     */
    static class Room3D extends View {
        final FastRadar f;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float dn;
        float yaw = -0.45f, elev = 0.62f, zoom = 1f;
        float lx, ly;
        int preset = 0;
        final ScaleGestureDetector sg;
        final GestureDetector gd;
        float pX = -1, pY = -1, pA = 0, pAng = 0, walk = 0, fanAng = 0;
        final java.util.ArrayDeque<float[]> trail = new java.util.ArrayDeque<>();
        long lastTrail;

        static class Poly { float[] sx, sy; float depth; int color; }
        final List<Poly> polys = new ArrayList<>();

        Room3D(Context c, FastRadar f) {
            super(c);
            this.f = f;
            dn = c.getResources().getDisplayMetrics().density;
            sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) { zoom = Math.max(0.5f, Math.min(4f, zoom * d.getScaleFactor())); invalidate(); return true; }
            });
            gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDoubleTap(MotionEvent e) {
                    preset = (preset + 1) % 4;
                    float[][] v = {{-0.45f, 0.62f}, {0f, 1.5f}, {0.45f, 0.62f}, {0f, 0.22f}};
                    yaw = v[preset][0]; elev = v[preset][1]; zoom = 1f;
                    invalidate();
                    return true;
                }
            });
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            sg.onTouchEvent(e);
            gd.onTouchEvent(e);
            if (e.getPointerCount() == 1 && !sg.isInProgress()) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { lx = e.getX(); ly = e.getY(); }
                else if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    yaw += (e.getX() - lx) * 0.008f;
                    elev = Math.max(0.1f, Math.min(1.5f, elev + (e.getY() - ly) * 0.006f));
                    lx = e.getX(); ly = e.getY();
                    invalidate();
                }
            }
            return true;
        }

        float cx, cy, scale, L, W, H, camD, cosY, sinY, cosE, sinE;

        /** world (x along the room, y across, z up) -> screen x, y, depth (bigger = farther) */
        float[] proj(float x, float y, float z) {
            x -= L / 2; y -= W / 2; z -= H * 0.3f;
            float xr = x * cosY - y * sinY, yr = x * sinY + y * cosY;
            float dep = yr * cosE - z * sinE, up = yr * sinE + z * cosE;
            float s = camD / Math.max(0.2f, camD + dep);
            return new float[]{cx + xr * scale * s, cy - up * scale * s, dep};
        }

        /** < 0: a face with this normal looks at the camera */
        float facing(float nx, float ny, float nz) { return (nx * sinY + ny * cosY) * cosE - nz * sinE; }

        static int cl(float v) { return Math.max(0, Math.min(255, Math.round(v))); }

        int shade(int col, float nx, float ny, float nz) {
            float d = nx * 0.35f - ny * 0.45f + nz * 0.82f;
            float k = 0.58f + 0.42f * Math.max(0, d);
            return Color.argb(Color.alpha(col), cl(Color.red(col) * k), cl(Color.green(col) * k), cl(Color.blue(col) * k));
        }

        void quad(float[][] pts, int col, float nx, float ny, float nz, boolean cull) {
            if (cull && facing(nx, ny, nz) >= 0) return;
            Poly q = new Poly();
            q.sx = new float[pts.length]; q.sy = new float[pts.length];
            float d = 0;
            for (int i = 0; i < pts.length; i++) {
                float[] s = proj(pts[i][0], pts[i][1], pts[i][2]);
                q.sx[i] = s[0]; q.sy[i] = s[1]; d += s[2];
            }
            q.depth = d / pts.length;
            q.color = shade(col, nx, ny, nz);
            polys.add(q);
        }

        /** box centred at (x, y), half sizes hx/hy, turned by ang (radians), from z0 to z1 */
        void rbox(float x, float y, float hx, float hy, float z0, float z1, float ang, int col) {
            float c = (float) Math.cos(ang), s = (float) Math.sin(ang);
            float[][] k = new float[4][];
            float[][] loc = {{-hx, -hy}, {hx, -hy}, {hx, hy}, {-hx, hy}};
            for (int i = 0; i < 4; i++) k[i] = new float[]{x + loc[i][0] * c - loc[i][1] * s, y + loc[i][0] * s + loc[i][1] * c};
            quad(new float[][]{{k[0][0], k[0][1], z1}, {k[1][0], k[1][1], z1}, {k[2][0], k[2][1], z1}, {k[3][0], k[3][1], z1}}, col, 0, 0, 1, true);
            quad(new float[][]{{k[0][0], k[0][1], z0}, {k[1][0], k[1][1], z0}, {k[1][0], k[1][1], z1}, {k[0][0], k[0][1], z1}}, col, s, -c, 0, true);
            quad(new float[][]{{k[1][0], k[1][1], z0}, {k[2][0], k[2][1], z0}, {k[2][0], k[2][1], z1}, {k[1][0], k[1][1], z1}}, col, c, s, 0, true);
            quad(new float[][]{{k[2][0], k[2][1], z0}, {k[3][0], k[3][1], z0}, {k[3][0], k[3][1], z1}, {k[2][0], k[2][1], z1}}, col, -s, c, 0, true);
            quad(new float[][]{{k[3][0], k[3][1], z0}, {k[0][0], k[0][1], z0}, {k[0][0], k[0][1], z1}, {k[3][0], k[3][1], z1}}, col, -c, -s, 0, true);
        }

        void box(float x0, float y0, float z0, float x1, float y1, float z1, int col) {
            rbox((x0 + x1) / 2, (y0 + y1) / 2, Math.abs(x1 - x0) / 2, Math.abs(y1 - y0) / 2, z0, z1, 0, col);
        }

        void flush(Canvas c) {
            java.util.Collections.sort(polys, (a, b) -> Float.compare(b.depth, a.depth));
            Path path = new Path();
            for (Poly q : polys) {
                path.reset();
                path.moveTo(q.sx[0], q.sy[0]);
                for (int i = 1; i < q.sx.length; i++) path.lineTo(q.sx[i], q.sy[i]);
                path.close();
                p.setStyle(Paint.Style.FILL);
                p.setColor(q.color);
                c.drawPath(path, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(0.8f * dn);
                p.setColor(Color.argb(Math.min(140, Color.alpha(q.color)), 10, 14, 20));
                c.drawPath(path, p);
            }
            polys.clear();
        }

        void line(Canvas c, float[] a, float[] b) { c.drawLine(a[0], a[1], b[0], b[1], p); }

        /** flat shape on a wall or floor, drawn right away (room shell is always behind the contents) */
        void decal(Canvas c, float[][] pts, int col) {
            Path path = new Path();
            for (int i = 0; i < pts.length; i++) {
                float[] s = proj(pts[i][0], pts[i][1], pts[i][2]);
                if (i == 0) path.moveTo(s[0], s[1]); else path.lineTo(s[0], s[1]);
            }
            path.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(col);
            c.drawPath(path, p);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setPathEffect(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(12, 17, 23));
            c.drawRoundRect(0, 0, w, h, 12 * dn, 12 * dn, p);
            L = f.roomL(); W = f.roomW(); H = f.roomH();
            cosY = (float) Math.cos(yaw); sinY = (float) Math.sin(yaw);
            cosE = (float) Math.cos(elev); sinE = (float) Math.sin(elev);
            cx = w / 2; cy = h * 0.58f;
            camD = Math.max(L, W) * 2.4f;
            scale = Math.min(w / (L * 1.15f), h / (Math.max(W, H) * 1.9f)) * zoom;
            boolean furn = f.a.prefs.getBoolean("rmFurn", true), fan = f.a.prefs.getBoolean("rmFan", true),
                    refl = f.a.prefs.getBoolean("rmRefl", true);

            List<String> ns = f.nodes();
            Map<String, float[]> pos = new LinkedHashMap<>();
            for (int i = 0; i < ns.size(); i++) pos.put(ns.get(i), f.nodePos(ns.get(i), i, ns.size()));

            // ---- links and floor heat (radio tomography: movement near a link's line raises that link)
            int gx = 40, gy = Math.max(10, Math.round(40 * W / L));
            float[][] heat = new float[gx][gy];
            List<float[]> act = new ArrayList<>();   // x1,y1,x2,y2,strength,z1,z2
            synchronized (f.lock) {
                Map<String, Float> pair = new LinkedHashMap<>();
                long now = System.currentTimeMillis();
                for (Lnk l : f.links.values()) {
                    if (now - l.last > 3000) continue;
                    String k = l.tx.compareTo(l.rx) < 0 ? l.tx + "|" + l.rx : l.rx + "|" + l.tx;
                    Float old = pair.get(k);
                    if (old == null || l.ratio > old) pair.put(k, l.ratio);
                }
                for (Map.Entry<String, Float> e : pair.entrySet()) {
                    String[] ab = e.getKey().split("\\|");
                    float[] A = pos.get(ab[0]), B = pos.get(ab[1]);
                    if (A == null || B == null) continue;
                    act.add(new float[]{A[0], A[1], B[0], B[1], e.getValue(), A[2], B[2]});
                }
            }
            float lim = f.r.limit(), T = lim * 0.45f, best = 0, hmax = 0;
            for (float[] k : act) {
                best = Math.max(best, k[4]);
                float s = Math.max(0, k[4] - T);
                if (s <= 0) continue;
                float dAB = (float) Math.hypot(k[2] - k[0], k[3] - k[1]);
                for (int i = 0; i < gx; i++) for (int j = 0; j < gy; j++) {
                    float x = (i + 0.5f) * L / gx, y = (j + 0.5f) * W / gy;
                    float ex = (float) (Math.hypot(x - k[0], y - k[1]) + Math.hypot(x - k[2], y - k[3])) - dAB;
                    heat[i][j] += s * (float) Math.exp(-ex * ex / (2 * 0.35f * 0.35f));
                }
            }
            int bi = 0, bj = 0;
            for (int i = 0; i < gx; i++) for (int j = 0; j < gy; j++) if (heat[i][j] > hmax) { hmax = heat[i][j]; bi = i; bj = j; }

            // ---- person: glide towards the hot spot, fade when quiet
            boolean moving = hmax > 0.5f;
            if (moving) {
                float tx = (bi + 0.5f) * L / gx, ty = (bj + 0.5f) * W / gy;
                if (pX < 0) { pX = tx; pY = ty; }
                float dx = tx - pX, dy = ty - pY;
                float d = (float) Math.hypot(dx, dy);
                if (d > 0.05f) pAng = (float) Math.atan2(dy, dx);
                float step = Math.min(d, 0.06f);
                if (d > 0) { pX += dx / d * step; pY += dy / d * step; }
                walk += 0.12f + Math.min(0.25f, d * 0.5f);
                pA = Math.min(1f, pA + 0.08f);
                long now = System.currentTimeMillis();
                if (now - lastTrail > 300) { trail.addLast(new float[]{pX, pY}); if (trail.size() > 40) trail.removeFirst(); lastTrail = now; }
            } else {
                pA = Math.max(0f, pA - 0.015f);
                if (pA == 0 && trail.size() > 0 && System.currentTimeMillis() - lastTrail > 1500) { trail.removeFirst(); lastTrail = System.currentTimeMillis(); }
            }

            // ---- floor: tiles
            int tiles = 0;
            for (float x = 0; x < L - 0.001f; x += 0.6f) {
                int r = 0;
                for (float y = 0; y < W - 0.001f; y += 0.6f) {
                    float x1 = Math.min(L, x + 0.6f), y1 = Math.min(W, y + 0.6f);
                    decal(c, new float[][]{{x, y, 0}, {x1, y, 0}, {x1, y1, 0}, {x, y1, 0}},
                            ((tiles + r) & 1) == 0 ? Color.rgb(46, 52, 60) : Color.rgb(52, 58, 67));
                    r++;
                }
                tiles++;
            }
            // ---- far walls (the two near walls are cut away)
            int wallC = Color.rgb(70, 78, 90);
            boolean wY0 = facing(0, 1, 0) < 0, wYW = facing(0, -1, 0) < 0, wX0 = facing(1, 0, 0) < 0, wXL = facing(-1, 0, 0) < 0;
            if (wY0) decal(c, new float[][]{{0, 0, 0}, {L, 0, 0}, {L, 0, H}, {0, 0, H}}, shade(wallC, 0, 1, 0));
            if (wYW) decal(c, new float[][]{{0, W, 0}, {L, W, 0}, {L, W, H}, {0, W, H}}, shade(wallC, 0, -1, 0));
            if (wX0) decal(c, new float[][]{{0, 0, 0}, {0, W, 0}, {0, W, H}, {0, 0, H}}, shade(wallC, 1, 0, 0));
            if (wXL) decal(c, new float[][]{{L, 0, 0}, {L, W, 0}, {L, W, H}, {L, 0, H}}, shade(wallC, -1, 0, 0));
            if (furn) {
                float sx0 = Math.min(L * 0.30f, Math.max(0.3f, L - 3f));
                if (wYW) {   // door near the entrance, tube light
                    decal(c, new float[][]{{0.25f, W, 0}, {1.15f, W, 0}, {1.15f, W, 2.1f}, {0.25f, W, 2.1f}}, Color.rgb(112, 80, 54));
                    decal(c, new float[][]{{1.0f, W, 1.0f}, {1.06f, W, 1.0f}, {1.06f, W, 1.06f}, {1.0f, W, 1.06f}}, Color.rgb(220, 190, 90));
                    decal(c, new float[][]{{L / 2 - 0.6f, W, H - 0.45f}, {L / 2 + 0.6f, W, H - 0.45f}, {L / 2 + 0.6f, W, H - 0.38f}, {L / 2 - 0.6f, W, H - 0.38f}}, Color.rgb(235, 240, 230));
                }
                if (wY0) {   // window
                    float x0 = Math.min(L * 0.66f, L - 1.4f);
                    decal(c, new float[][]{{x0, 0, 0.9f}, {x0 + 1.2f, 0, 0.9f}, {x0 + 1.2f, 0, 2.1f}, {x0, 0, 2.1f}}, Color.rgb(150, 160, 170));
                    decal(c, new float[][]{{x0 + 0.06f, 0, 0.96f}, {x0 + 1.14f, 0, 0.96f}, {x0 + 1.14f, 0, 2.04f}, {x0 + 0.06f, 0, 2.04f}}, Color.rgb(60, 110, 150));
                }
                // rug under the centre table
                float tcx = sx0 + 1.0f;
                decal(c, new float[][]{{tcx - 1.0f, W * 0.18f, 0.003f}, {tcx + 1.0f, W * 0.18f, 0.003f}, {tcx + 1.0f, W * 0.72f, 0.003f}, {tcx - 1.0f, W * 0.72f, 0.003f}}, Color.rgb(92, 58, 70));
            }
            // ---- heat on the floor
            for (int i = 0; i < gx; i++) for (int j = 0; j < gy; j++) {
                float t = hmax > 0 ? heat[i][j] / hmax : 0;
                if (t < 0.08f || hmax < 0.3f) continue;
                float x0 = i * L / gx, y0 = j * W / gy, x1 = (i + 1) * L / gx, y1 = (j + 1) * W / gy;
                decal(c, new float[][]{{x0, y0, 0.006f}, {x1, y0, 0.006f}, {x1, y1, 0.006f}, {x0, y1, 0.006f}},
                        Color.argb((int) (40 + 170 * t), 255, (int) (210 - 150 * t), 60));
            }
            // ---- footprints of recent movement
            int ti = 0;
            for (float[] q : trail) {
                float[] s = proj(q[0], q[1], 0.01f);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(30 + 150 * ti / Math.max(1, trail.size()), 255, 170, 90));
                c.drawCircle(s[0], s[1], 2.5f * dn * Math.max(0.6f, zoom), p);
                ti++;
            }

            // ---- 3D objects (depth-sorted)
            if (furn) {
                float sx0 = Math.min(L * 0.30f, Math.max(0.3f, L - 3f)), sx1 = Math.min(L - 0.2f, sx0 + 2.0f);
                int sofa = Color.rgb(120, 88, 70), wood = Color.rgb(132, 96, 60);
                box(sx0, W - 0.85f, 0, sx1, W - 0.05f, 0.42f, sofa);               // seat
                box(sx0, W - 0.25f, 0.42f, sx1, W - 0.05f, 0.85f, sofa);          // back
                box(sx0, W - 0.85f, 0.42f, sx0 + 0.16f, W - 0.25f, 0.62f, sofa);  // arms
                box(sx1 - 0.16f, W - 0.85f, 0.42f, sx1, W - 0.25f, 0.62f, sofa);
                float tcx = sx0 + 1.0f;
                box(tcx - 0.5f, W * 0.45f - 0.25f, 0.38f, tcx + 0.5f, W * 0.45f + 0.25f, 0.44f, wood);   // centre table
                box(tcx - 0.42f, W * 0.45f - 0.18f, 0, tcx + 0.42f, W * 0.45f + 0.18f, 0.38f, Color.rgb(90, 66, 44));
                box(tcx - 0.8f, 0.05f, 0, tcx + 0.8f, 0.45f, 0.5f, Color.rgb(84, 70, 60));            // TV unit
                box(tcx - 0.6f, 0.06f, 0.8f, tcx + 0.6f, 0.11f, 1.48f, Color.rgb(22, 26, 32));      // TV
            }
            if (fan) {   // ceiling fan, between the boards
                float fz = H - 0.42f;
                box(L / 2 - 0.02f, W / 2 - 0.02f, fz, L / 2 + 0.02f, W / 2 + 0.02f, H, Color.rgb(150, 150, 150));
                box(L / 2 - 0.11f, W / 2 - 0.11f, fz - 0.09f, L / 2 + 0.11f, W / 2 + 0.11f, fz, Color.rgb(190, 180, 160));
                for (int b = 0; b < 3; b++) {
                    float a = fanAng + b * 2.0944f;
                    float ca = (float) Math.cos(a), sa = (float) Math.sin(a);
                    rbox(L / 2 + ca * 0.42f, W / 2 + sa * 0.42f, 0.32f, 0.055f, fz - 0.05f, fz - 0.035f, a, Color.rgb(205, 195, 175));
                }
                fanAng += 0.5f;
            }
            for (Map.Entry<String, float[]> e : pos.entrySet()) {
                float[] v = e.getValue();
                if (e.getKey().equals("FFFF")) {
                    if (f.routerMode()) rbox(v[0], v[1], 0.14f, 0.09f, v[2] - 0.03f, v[2] + 0.03f, 0, Color.rgb(225, 228, 232));
                    else rbox(v[0], v[1], 0.04f, 0.08f, v[2], v[2] + 0.012f, 0, Color.rgb(40, 44, 52));
                } else {
                    if (v[2] > 0.2f) box(v[0] - 0.012f, v[1] - 0.012f, 0, v[0] + 0.012f, v[1] + 0.012f, v[2] - 0.03f, Color.rgb(110, 120, 130));
                    rbox(v[0], v[1], 0.07f, 0.05f, v[2] - 0.03f, v[2] + 0.01f, 0, Color.rgb(40, 110, 200));
                }
            }
            if (pA > 0.02f && pX >= 0) {   // person
                int a8 = (int) (255 * pA);
                int col = best >= lim * 2.5f ? Color.argb(a8, 235, 90, 80) : best >= lim ? Color.argb(a8, 240, 150, 80) : Color.argb(a8, 120, 180, 240);
                int skin = Color.argb(a8, 222, 180, 140);
                float sw = moving ? (float) Math.sin(walk) * 0.16f : 0;
                float ca = (float) Math.cos(pAng), sa = (float) Math.sin(pAng), px = -sa, py = ca;
                rbox(pX + px * 0.09f + ca * sw, pY + py * 0.09f + sa * sw, 0.07f, 0.06f, 0, 0.85f, pAng, Color.argb(a8, 50, 60, 90));
                rbox(pX - px * 0.09f - ca * sw, pY - py * 0.09f - sa * sw, 0.07f, 0.06f, 0, 0.85f, pAng, Color.argb(a8, 50, 60, 90));
                rbox(pX, pY, 0.11f, 0.2f, 0.85f, 1.45f, pAng, col);
                rbox(pX + px * 0.27f - ca * sw, pY + py * 0.27f - sa * sw, 0.05f, 0.05f, 0.9f, 1.42f, pAng, col);
                rbox(pX - px * 0.27f + ca * sw, pY - py * 0.27f + sa * sw, 0.05f, 0.05f, 0.9f, 1.42f, pAng, col);
                rbox(pX, pY, 0.1f, 0.1f, 1.48f, 1.7f, pAng, skin);
            }
            flush(c);

            // ---- links: direct line + reflections off walls, floor and ceiling (multipath)
            float[] strongest = null;
            for (float[] k : act) if (strongest == null || k[4] > strongest[4]) strongest = k;
            if (refl && strongest != null) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1.2f * dn);
                p.setPathEffect(new DashPathEffect(new float[]{6 * dn, 5 * dn}, 0));
                p.setColor(Color.argb(90, 120, 210, 255));
                float[] A = {strongest[0], strongest[1], strongest[5]}, B = {strongest[2], strongest[3], strongest[6]};
                float[][] planes = {{0, 0}, {0, L}, {1, 0}, {1, W}, {2, 0}, {2, H}};
                for (float[] pl : planes) {
                    int ax = (int) pl[0];
                    float v = pl[1];
                    float[] Bm = B.clone();
                    Bm[ax] = 2 * v - B[ax];
                    float den = Bm[ax] - A[ax];
                    if (Math.abs(den) < 1e-4f) continue;
                    float t = (v - A[ax]) / den;
                    if (t <= 0 || t >= 1) continue;
                    float[] R = {A[0] + t * (Bm[0] - A[0]), A[1] + t * (Bm[1] - A[1]), A[2] + t * (Bm[2] - A[2])};
                    float[] sa = proj(A[0], A[1], A[2]), sr = proj(R[0], R[1], R[2]), sb = proj(B[0], B[1], B[2]);
                    line(c, sa, sr);
                    line(c, sr, sb);
                }
                p.setPathEffect(null);
            }
            for (float[] k : act) {
                float s = k[4];
                int col = s >= lim * 2.5f ? MainActivity.RED : s >= lim ? MainActivity.ORANGE : s >= T ? Color.rgb(120, 200, 255) : MainActivity.GREEN;
                float[] a0 = proj(k[0], k[1], k[5]), b0 = proj(k[2], k[3], k[6]);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth((6 + Math.min(10, s)) * dn);
                p.setColor(Color.argb(60, Color.red(col), Color.green(col), Color.blue(col)));
                line(c, a0, b0);
                p.setStrokeWidth(2 * dn);
                p.setColor(col);
                line(c, a0, b0);
            }

            // ---- labels
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(11 * dn);
            for (Map.Entry<String, float[]> e : pos.entrySet()) {
                float[] v = e.getValue();
                float[] s1 = proj(v[0], v[1], v[2] + 0.05f);
                boolean rt = e.getKey().equals("FFFF");
                p.setColor(Color.argb(70, rt ? 255 : 80, rt ? 170 : 160, rt ? 60 : 255));
                c.drawCircle(s1[0], s1[1], 11 * dn, p);
                p.setColor(MainActivity.TXT);
                String nm = rt && f.routerMode() ? "📶 Jio router" : f.nodeName(e.getKey());
                c.drawText(nm, s1[0] + 10 * dn, s1[1] - 8 * dn, p);
            }
            if (fan) {
                float[] s = proj(L / 2, W / 2, H - 0.3f);
                p.setColor(Color.rgb(150, 162, 176));
                p.setTextSize(9.5f * dn);
                c.drawText("fan", s[0] + 34 * dn * Math.min(1.5f, zoom), s[1], p);
            }
            p.setTextSize(11 * dn);
            p.setColor(MainActivity.TXT);
            String st;
            if (act.isEmpty()) st = "No live links yet - start fast radar";
            else if (pA > 0.3f && pX >= 0) {
                st = String.format(Locale.US, "%s at %.1f m along, %.1f m across (%.0f × %.0f ft)",
                        best >= lim * 2.5f ? "🏃 Strong movement" : best >= lim ? "🚶 Movement" : "· Small movement", pX, pY, pX * 3.281f, pY * 3.281f);
                if (fan && Math.hypot(pX - L / 2, pY - W / 2) < 0.7f) st += " · near the fan: may be the fan";
            } else st = "🟢 Room quiet";
            c.drawText(st, 10 * dn, 18 * dn, p);
            p.setColor(Color.rgb(150, 162, 176));
            p.setTextSize(9.5f * dn);
            c.drawText(String.format(Locale.US, "%.1f × %.1f m · drag turn · pinch zoom · double-tap view · furniture assumed", L, W), 10 * dn, h - 9 * dn, p);
            if (act.size() < 2 && !act.isEmpty()) c.drawText("Tip: 3+ links (router / phone / 3rd board) place the person better", 10 * dn, 32 * dn, p);
            if (isShown()) postInvalidateDelayed(45);
        }
    }
}
