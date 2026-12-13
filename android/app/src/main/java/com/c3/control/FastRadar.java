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
                "Your room in 3D: nodes, links (glow = movement) and the floor heat map where lines overlap. Drag to turn, pinch to zoom. Set the room size and node positions below."};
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

    /** simple 3D: perspective drawing of the room box, nodes, links, floor heat (radio tomography) */
    static class Room3D extends View {
        final FastRadar f;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float dn;
        float yaw = -0.6f, pitch = 0.55f, zoom = 1f;
        float lx, ly;
        final ScaleGestureDetector sg;

        Room3D(Context c, FastRadar f) {
            super(c);
            this.f = f;
            dn = c.getResources().getDisplayMetrics().density;
            sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) { zoom = Math.max(0.4f, Math.min(3f, zoom * d.getScaleFactor())); invalidate(); return true; }
            });
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            sg.onTouchEvent(e);
            if (e.getPointerCount() == 1 && !sg.isInProgress()) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { lx = e.getX(); ly = e.getY(); }
                else if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    yaw += (e.getX() - lx) * 0.008f;
                    pitch = Math.max(0.05f, Math.min(1.45f, pitch + (e.getY() - ly) * 0.006f));
                    lx = e.getX(); ly = e.getY();
                    invalidate();
                }
            }
            return true;
        }

        float cx, cy, scale, L, W, H;

        /** world (x along, y across, z up; room centred) -> screen x, y, depth */
        float[] proj(float x, float y, float z) {
            x -= L / 2; y -= W / 2; z -= H / 3;
            float cxr = (float) (x * Math.cos(yaw) - y * Math.sin(yaw)), cyr = (float) (x * Math.sin(yaw) + y * Math.cos(yaw));
            float dep = (float) (cyr * Math.cos(pitch) + z * Math.sin(pitch));
            float up = (float) (z * Math.cos(pitch) - cyr * Math.sin(pitch));
            float camD = Math.max(L, W) * 2.2f;
            float s = camD / (camD + dep);
            return new float[]{cx + cxr * scale * s, cy - up * scale * s, dep};
        }

        void line(Canvas c, float[] a, float[] b) { c.drawLine(a[0], a[1], b[0], b[1], p); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(14, 20, 27));
            c.drawRoundRect(0, 0, w, h, 12 * dn, 12 * dn, p);
            L = f.roomL(); W = f.roomW(); H = f.roomH();
            cx = w / 2; cy = h * 0.55f;
            scale = Math.min(w, h) / Math.max(L, W) * 0.85f * zoom;

            List<String> ns = f.nodes();
            Map<String, float[]> pos = new LinkedHashMap<>();
            for (int i = 0; i < ns.size(); i++) pos.put(ns.get(i), f.nodePos(ns.get(i), i, ns.size()));

            // floor heat map: every link with movement adds an ellipse around its line
            int gx = 36, gy = Math.max(10, Math.round(36 * W / L));
            float[][] heat = new float[gx][gy];
            float hmax = 0;
            List<float[]> act = new ArrayList<>();   // x1,y1,x2,y2,strength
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
            float T = f.r.limit() * 0.45f;
            for (float[] k : act) {
                float s = Math.max(0, k[4] - T);
                if (s <= 0) continue;
                float dAB = (float) Math.hypot(k[2] - k[0], k[3] - k[1]);
                for (int i = 0; i < gx; i++) for (int j = 0; j < gy; j++) {
                    float x = (i + 0.5f) * L / gx, y = (j + 0.5f) * W / gy;
                    float ex = (float) (Math.hypot(x - k[0], y - k[1]) + Math.hypot(x - k[2], y - k[3])) - dAB;   // excess path
                    heat[i][j] += s * (float) Math.exp(-ex * ex / (2 * 0.35f * 0.35f));
                }
            }
            int bi = 0, bj = 0;
            for (int i = 0; i < gx; i++) for (int j = 0; j < gy; j++) if (heat[i][j] > hmax) { hmax = heat[i][j]; bi = i; bj = j; }
            // floor cells
            for (int i = 0; i < gx; i++) for (int j = 0; j < gy; j++) {
                float t = hmax > 0 ? heat[i][j] / hmax : 0;
                float[] q0 = proj(i * L / gx, j * W / gy, 0), q1 = proj((i + 1) * L / gx, j * W / gy, 0),
                        q2 = proj((i + 1) * L / gx, (j + 1) * W / gy, 0), q3 = proj(i * L / gx, (j + 1) * W / gy, 0);
                Path cell = new Path();
                cell.moveTo(q0[0], q0[1]); cell.lineTo(q1[0], q1[1]); cell.lineTo(q2[0], q2[1]); cell.lineTo(q3[0], q3[1]); cell.close();
                p.setStyle(Paint.Style.FILL);
                p.setColor(t > 0.05f ? Color.argb((int) (60 + 170 * t), 255, (int) (200 - 140 * t), 60) : Color.rgb(24, 32, 42));
                c.drawPath(cell, p);
            }
            // room edges
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f * dn);
            p.setColor(Color.rgb(80, 96, 112));
            float[][] cr = {{0, 0, 0}, {L, 0, 0}, {L, W, 0}, {0, W, 0}, {0, 0, H}, {L, 0, H}, {L, W, H}, {0, W, H}};
            float[][] q = new float[8][];
            for (int i = 0; i < 8; i++) q[i] = proj(cr[i][0], cr[i][1], cr[i][2]);
            int[][] edges = {{0, 1}, {1, 2}, {2, 3}, {3, 0}, {4, 5}, {5, 6}, {6, 7}, {7, 4}, {0, 4}, {1, 5}, {2, 6}, {3, 7}};
            for (int[] e : edges) line(c, q[e[0]], q[e[1]]);
            // links
            for (float[] k : act) {
                float s = k[4];
                p.setColor(s >= f.r.limit() * 2.5f ? MainActivity.RED : s >= f.r.limit() ? MainActivity.ORANGE : s >= T ? Color.rgb(120, 200, 255) : MainActivity.GREEN);
                p.setStrokeWidth((s >= T ? 3 + Math.min(5, s / 2) : 2) * dn);
                line(c, proj(k[0], k[1], k[5]), proj(k[2], k[3], k[6]));
            }
            // likely person
            if (hmax > 0.5f) {
                float x = (bi + 0.5f) * L / gx, y = (bj + 0.5f) * W / gy;
                float[] b0 = proj(x, y, 0), b1 = proj(x, y, 1.65f);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(10 * dn);
                p.setColor(Color.argb(170, 255, 140, 90));
                line(c, b0, b1);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(b1[0], b1[1], 9 * dn, p);
            }
            // nodes
            p.setTextSize(11 * dn);
            for (Map.Entry<String, float[]> e : pos.entrySet()) {
                float[] v = e.getValue();
                float[] s0 = proj(v[0], v[1], 0), s1 = proj(v[0], v[1], v[2]);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1 * dn);
                p.setColor(Color.rgb(90, 110, 130));
                line(c, s0, s1);
                p.setStyle(Paint.Style.FILL);
                p.setColor(e.getKey().equals("FFFF") ? MainActivity.ORANGE : MainActivity.BLUE);
                c.drawCircle(s1[0], s1[1], 7 * dn, p);
                p.setColor(MainActivity.TXT);
                c.drawText(f.nodeName(e.getKey()), s1[0] + 9 * dn, s1[1] - 6 * dn, p);
            }
            p.setColor(Color.rgb(150, 162, 176));
            p.setTextSize(10 * dn);
            c.drawText(String.format(Locale.US, "Room %.1f × %.1f m · drag = turn · pinch = zoom", L, W), 8 * dn, h - 8 * dn, p);
            if (act.size() < 2) c.drawText("More links = better position (add the phone node or a 3rd board)", 8 * dn, 16 * dn, p);
        }
    }
}
