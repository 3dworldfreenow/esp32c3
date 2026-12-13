package com.c3.control;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Speed test (like fast.com) - app only, uses commands the firmware already has:
 *  - Phone ↔ board: download = many GET status replies, upload = padded commands, latency = GET round trip.
 *  - Board ↔ board: RCMD GET round trips to the other board over the mesh (real end-to-end speed
 *    through whatever link the boards use), plus a ping over each single link (BT LR / ESP-NOW / ESP-NOW LR / Wi-Fi).
 */
class SpeedTest {
    final MainActivity a;
    Dialog d;
    Gauge gauge;
    TextView tBig, tUnit, tLabel, tRes, tHist;
    Button bBoard;
    String target = "";

    static final int IDLE = 0, DOWN = 1, UP = 2, BOARD = 3, PINGS = 4, BLAST = 5;
    float blastKBs, blastBoardKBs;
    int mode = IDLE;
    long t0, bytes, rttSum;
    int rttN, outstanding, fails;
    final ArrayDeque<Long> sentAt = new ArrayDeque<>();
    float down, up, latency, boardKBs, boardMs;
    String boardVia = "";
    final StringBuilder pingRes = new StringBuilder();
    static final String PAD;

    static {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 190; i++) b.append((char) ('a' + i % 26));
        PAD = b.toString();
    }

    SpeedTest(MainActivity a) { this.a = a; }

    boolean active() { return mode != IDLE; }

    // ================================================================
    //  UI
    // ================================================================
    void open() {
        d = new Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        LinearLayout root = a.vbox();
        root.setBackgroundColor(MainActivity.BG);
        root.setPadding(a.dp(16), a.dp(20), a.dp(16), a.dp(16));
        root.addView(a.text("⚡ Speed test", 24, true, MainActivity.TXT));
        tLabel = a.text("Tap a test below", 13, false, MainActivity.DIM);
        root.addView(tLabel);

        gauge = new Gauge(a);
        root.addView(gauge, new LinearLayout.LayoutParams(-1, a.dp(190)));
        tBig = a.text("–", 56, true, MainActivity.TXT);
        tBig.setGravity(Gravity.CENTER);
        root.addView(tBig);
        tUnit = a.text("KB/s", 15, false, MainActivity.DIM);
        tUnit.setGravity(Gravity.CENTER);
        root.addView(tUnit);

        root.addView(a.row(
                a.pill("📱 Phone ↔ board", MainActivity.BLUE, Color.WHITE, v -> startPhone()),
                a.pill("📡 Board ↔ board", MainActivity.ORANGE, Color.WHITE, v -> startBoard())));
        root.addView(a.row(a.pill("🚀 Max speed (stream)", MainActivity.GREEN, Color.BLACK, v -> startBlast())));
        bBoard = a.pill("Other board: " + pickDefault() + " ▾", MainActivity.CARD2, MainActivity.TXT, v -> nextBoard());
        root.addView(a.row(bBoard, a.pill("■ Stop", MainActivity.CARD2, MainActivity.TXT, v -> finish("stopped"))));

        tRes = a.text("", 14, false, MainActivity.TXT);
        tRes.setTypeface(Typeface.MONOSPACE);
        android.widget.ScrollView sv = new android.widget.ScrollView(a);
        LinearLayout inner = a.vbox();
        inner.addView(tRes);
        tHist = a.text("", 12, false, MainActivity.DIM);
        tHist.setTypeface(Typeface.MONOSPACE);
        tHist.setPadding(0, a.dp(12), 0, 0);
        inner.addView(tHist);
        sv.addView(inner);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        root.addView(a.row(a.pill("Close", MainActivity.CARD2, MainActivity.TXT, v -> d.dismiss())));
        d.setContentView(root);
        d.setOnDismissListener(x -> { mode = IDLE; d = null; });
        d.show();
        showResults();
        showHistory();
    }

    List<String> liveBoards() {
        List<String> out = new ArrayList<>();
        JSONObject s = a.lastStatus;
        JSONArray pa = s != null ? s.optJSONArray("peers") : null;
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            JSONObject p = pa.optJSONObject(i);
            if (p != null && !"lost".equals(p.optString("via"))) out.add(p.optString("id"));
        }
        return out;
    }

    String pickDefault() {
        List<String> b = liveBoards();
        if (!b.contains(target)) target = b.isEmpty() ? "" : b.get(0);
        return target.isEmpty() ? "none" : target;
    }

    void nextBoard() {
        List<String> b = liveBoards();
        if (b.isEmpty()) { a.toast("No other board heard"); return; }
        int i = b.indexOf(target);
        target = b.get((i + 1) % b.size());
        bBoard.setText("Other board: " + target + " ▾");
    }

    // ================================================================
    //  Phone ↔ board: download, upload, latency
    // ================================================================
    void startPhone() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        if (active()) return;
        down = up = latency = 0;
        begin(DOWN);
        tLabel.setText("Phone ↔ board " + a.myBoard + " over " + (a.tcpUp ? "Wi-Fi" : "Bluetooth") + " · download…");
        tick.run();
    }

    void begin(int m) {
        mode = m;
        t0 = System.currentTimeMillis();
        bytes = 0; rttSum = 0; rttN = 0; outstanding = 0; fails = 0;
        sentAt.clear();
        gauge.peak = 0;
    }

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!active() || d == null) return;
            long el = System.currentTimeMillis() - t0;
            float kbs = el > 300 ? bytes / 1.024f / el : 0;
            if (mode == DOWN || mode == UP || mode == BOARD) show(kbs);
            if (mode == DOWN) {
                if (el > 8000) { down = kbs; latency = rttN > 0 ? rttSum / (float) rttN : 0; begin(UP);
                    tLabel.setText("Phone ↔ board " + a.myBoard + " over " + (a.tcpUp ? "Wi-Fi" : "Bluetooth") + " · upload…"); }
                else fill(3, () -> { sentAt.add(System.currentTimeMillis()); a.send("GET"); });
            } else if (mode == UP) {
                if (el > 8000) { up = kbs; finish("done"); return; }
                fill(3, () -> { sentAt.add(System.currentTimeMillis()); a.send("SPEED " + PAD); });
            } else if (mode == BOARD) {
                if (el > 15000) { boardKBs = kbs; boardMs = rttN > 0 ? rttSum / (float) rttN : 0; startPings(); return; }
                fill(2, () -> { sentAt.add(System.currentTimeMillis()); a.remote(target, "GET"); });
            }
            a.ui.postDelayed(this, 120);
        }
    };

    void fill(int max, Runnable sendOne) {
        // a lost reply must not block the test: forget requests older than 5 s
        long now = System.currentTimeMillis();
        while (!sentAt.isEmpty() && now - sentAt.peekFirst() > 5000) { sentAt.pollFirst(); outstanding--; fails++; }
        while (outstanding < max) { outstanding++; sendOne.run(); }
    }

    void reply(int n) {
        bytes += n;
        outstanding = Math.max(0, outstanding - 1);
        Long s = sentAt.pollFirst();
        if (s != null) { rttSum += System.currentTimeMillis() - s; rttN++; }
    }

    // ================================================================
    //  Max speed: the board streams test data as fast as it can (firmware 3.19+)
    // ================================================================
    void startBlast() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        if (active()) return;
        blastKBs = blastBoardKBs = 0;
        begin(BLAST);
        tLabel.setText("Board " + a.myBoard + " → phone, streaming over " + (a.tcpUp ? "Wi-Fi" : "Bluetooth") + " (Bluetooth LR listening paused)…");
        a.send("BLAST " + (a.tcpUp ? 384 : 24));
        a.ui.postDelayed(blastTick, 200);
    }

    final Runnable blastTick = new Runnable() {
        @Override public void run() {
            if (mode != BLAST || d == null) return;
            long el = System.currentTimeMillis() - t0;
            show(el > 300 ? bytes / 1.024f / el : 0);
            if (el > 30000) { blastKBs = bytes / 1.024f / el; finish(bytes == 0 ? "no data - board needs firmware 3.19" : "timeout"); return; }
            a.ui.postDelayed(this, 150);
        }
    };

    void onBlastData(int n) {
        if (mode != BLAST) return;
        if (bytes == 0) t0 = System.currentTimeMillis();   // time from the first byte
        bytes += n;
    }

    // ================================================================
    //  Board ↔ board: end-to-end speed + one ping per link
    // ================================================================
    void startBoard() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        if (active()) return;
        pickDefault();
        if (target.isEmpty()) { a.toast("No other board heard"); return; }
        boardKBs = boardMs = 0;
        boardVia = "";
        pingRes.setLength(0);
        begin(BOARD);
        tLabel.setText("Board " + a.myBoard + " ↔ board " + target + " (through the mesh, 15 s)…");
        tick.run();
    }

    final String[] codes = {"bt", "en", "lr", "wf"};
    int pingIdx;

    void startPings() {
        mode = PINGS;
        pingIdx = 0;
        tLabel.setText("Ping " + target + " over each link…");
        nextPing();
    }

    void nextPing() {
        if (mode != PINGS || d == null) return;
        if (pingIdx >= codes.length) { a.ui.postDelayed(() -> finish("done"), 3000); return; }
        a.send("LPING " + target + " " + codes[pingIdx]);
        pingIdx++;
        a.ui.postDelayed(this::nextPing, 1500);
    }

    // ================================================================
    //  Lines from the board while a test runs (return true = handled, do not show elsewhere)
    // ================================================================
    boolean onLine(JSONObject o, String line) {
        if (!active()) return false;
        String t = o.optString("t");
        if (mode == BLAST && t.equals("blast")) {
            long el = Math.max(1, System.currentTimeMillis() - t0);
            blastKBs = bytes / 1.024f / el;
            blastBoardKBs = o.optLong("ms") > 0 ? o.optLong("bytes") / 1.024f / o.optLong("ms") : 0;
            finish("done");
            return true;
        }
        if (mode == DOWN && t.equals("st")) { reply(line.length() + 1 + 4); a.lastStatus = o; return true; }
        if (mode == UP && t.equals("err") && o.optString("msg").contains("unknown")) { reply(PAD.length() + 7); return true; }
        if (mode == BOARD) {
            if (t.equals("sent")) return true;
            if (t.equals("remote") && target.equals(o.optString("from"))) {
                String body = o.has("body") ? String.valueOf(o.opt("body")) : "";
                reply(body.length() + 40);   // reply payload + the request it answered
                boardVia = MainActivity.viaName(o.optString("via")) + (o.optInt("rssi") != 0 ? " " + o.optInt("rssi") + " dBm" : "");
                return true;
            }
        }
        if (t.equals("lping") && target.equals(o.optString("id")) && mode == PINGS) {
            long ms = o.optLong("ms");
            pingRes.append(String.format(Locale.US, "  %-11s %s\n", Geo.AimView.linkName(o.optString("link")) + ":",
                    ms < 0 ? "✗ " + o.optString("err", "no answer") : "✓ " + ms + " ms" + (o.optInt("rssi") != 0 ? "  (" + o.optInt("rssi") + " dBm)" : "")));
            showResults();
            return false;   // the app also logs it in the range log
        }
        return false;
    }

    void show(float kbs) {
        tBig.setText(kbs >= 100 ? String.format(Locale.US, "%.0f", kbs) : String.format(Locale.US, "%.1f", kbs));
        tUnit.setText(String.format(Locale.US, "KB/s  ·  %.0f kbit/s", kbs * 8.192f));
        gauge.set(kbs);
    }

    void finish(String why) {
        if (mode == IDLE) return;
        int was = mode;
        mode = IDLE;
        if (d == null) return;
        tLabel.setText("Test " + why);
        String time = new SimpleDateFormat("dd-MM HH:mm", Locale.US).format(new Date());
        if (was == UP || (was == DOWN && down > 0)) {
            saveHist(time + "  phone↔" + a.myBoard + " " + (a.tcpUp ? "WiFi" : "BT") + String.format(Locale.US, "  ↓%.1f ↑%.1f KB/s  %.0f ms", down, up, latency));
            show(Math.max(down, up));
        }
        if (was == BLAST && blastKBs > 0) {
            saveHist(time + "  max " + a.myBoard + "→phone " + (a.tcpUp ? "WiFi" : "BT") + String.format(Locale.US, "  %.1f KB/s", blastKBs));
            show(blastKBs);
        }
        if (was == PINGS || was == BOARD) {
            saveHist(time + "  " + a.myBoard + "↔" + target + String.format(Locale.US, "  %.2f KB/s  %.0f ms  %s", boardKBs, boardMs, boardVia));
            show(boardKBs);
        }
        showResults();
        showHistory();
    }

    void showResults() {
        if (tRes == null) return;
        StringBuilder b = new StringBuilder();
        if (down > 0 || up > 0) {
            b.append("📱 Phone ↔ board ").append(a.myBoard).append(" (").append(a.tcpUp ? "Wi-Fi" : "Bluetooth").append(")\n");
            b.append(String.format(Locale.US, "  Download  %7.1f KB/s  (%.0f kbit/s)\n", down, down * 8.192f));
            b.append(String.format(Locale.US, "  Upload    %7.1f KB/s  (%.0f kbit/s)\n", up, up * 8.192f));
            b.append(String.format(Locale.US, "  Latency   %7.0f ms\n\n", latency));
        }
        if (blastKBs > 0) {
            b.append("🚀 Max speed board ").append(a.myBoard).append(" → phone (").append(a.tcpUp ? "Wi-Fi" : "Bluetooth").append(")\n");
            b.append(String.format(Locale.US, "  %7.1f KB/s  (%.0f kbit/s)\n\n", blastKBs, blastKBs * 8.192f));
        }
        if (boardKBs > 0 || pingRes.length() > 0) {
            b.append("📡 Board ").append(a.myBoard).append(" ↔ ").append(target).append(boardVia.isEmpty() ? "" : " via " + boardVia).append("\n");
            b.append(String.format(Locale.US, "  Real speed %6.2f KB/s  (%.1f kbit/s)\n", boardKBs, boardKBs * 8.192f));
            if (boardMs > 0) b.append(String.format(Locale.US, "  Round trip %6.0f ms\n", boardMs));
            if (fails > 0 && boardKBs > 0) b.append("  ").append(fails).append(" requests lost\n");
            if (pingRes.length() > 0) b.append("  Ping per link:\n").append(pingRes);
            b.append("\n  (Real speed = small request/answer messages, like chat and control.\n   Big files go faster because the board streams them.)\n");
        }
        if (b.length() == 0) b.append("📱 Phone ↔ board: speed of your phone's own link (Bluetooth or Wi-Fi) to its board.\n\n"
                + "📡 Board ↔ board: real speed and delay between two boards through your network, plus a ping over each link.\n"
                + "   The other board's phones see \"ran: GET\" lines while it runs.");
        tRes.setText(b.toString());
    }

    void saveHist(String line) {
        String all = a.prefs.getString("speedhist", "");
        String[] l = all.isEmpty() ? new String[0] : all.split("\n");
        StringBuilder b = new StringBuilder(line);
        for (int i = 0; i < Math.min(l.length, 29); i++) b.append("\n").append(l[i]);
        a.prefs.edit().putString("speedhist", b.toString()).apply();
    }

    void showHistory() {
        String all = a.prefs.getString("speedhist", "");
        tHist.setText(all.isEmpty() ? "" : "History (newest first):\n" + all);
    }

    // ================================================================
    //  Gauge (log scale 0.1 .. 1000 KB/s)
    // ================================================================
    static class Gauge extends View {
        float v = 0, shown = 0, peak = 0;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Gauge(Context c) { super(c); }

        void set(float val) { v = val; peak = Math.max(peak, val); invalidate(); }

        static float pos(float kbs) {   // 0..1
            double l = Math.log10(Math.max(0.1, kbs));
            return (float) Math.max(0, Math.min(1, (l + 1) / 4));   // 0.1 -> 0, 1000 -> 1
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
            float r = Math.min(w / 2 - 20 * d, h - 30 * d), cx = w / 2, cy = h - 12 * d;
            RectF box = new RectF(cx - r, cy - r, cx + r, cy + r);
            shown += (v - shown) * 0.25f;
            if (Math.abs(v - shown) > 0.01f) postInvalidateDelayed(30);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(16 * d);
            p.setColor(Color.rgb(36, 46, 58));
            c.drawArc(box, 180, 180, false, p);
            float f = pos(shown);
            p.setColor(f < 0.35f ? Color.rgb(255, 160, 80) : f < 0.6f ? Color.rgb(96, 170, 255) : Color.rgb(80, 220, 120));
            c.drawArc(box, 180, 180 * f, false, p);
            // peak marker
            float pk = pos(peak);
            p.setStrokeWidth(3 * d);
            p.setColor(Color.WHITE);
            double ang = Math.PI + Math.PI * pk;
            c.drawLine(cx + (float) Math.cos(ang) * (r - 14 * d), cy + (float) Math.sin(ang) * (r - 14 * d),
                    cx + (float) Math.cos(ang) * (r + 14 * d), cy + (float) Math.sin(ang) * (r + 14 * d), p);
            // scale labels
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(10 * d);
            p.setColor(Color.rgb(140, 154, 168));
            p.setTextAlign(Paint.Align.CENTER);
            String[] lab = {"0.1", "1", "10", "100", "1000"};
            for (int i = 0; i < 5; i++) {
                double an = Math.PI + Math.PI * i / 4;
                c.drawText(lab[i], cx + (float) Math.cos(an) * (r + 24 * d), cy + (float) Math.sin(an) * (r + 24 * d) + 4 * d, p);
            }
            c.drawText("KB/s", cx, cy - r * 0.45f, p);
            c.drawText("BT LR ~2   ·   ESP-NOW ~40   ·   Wi-Fi 100+", cx, cy, p);
        }
    }
}
