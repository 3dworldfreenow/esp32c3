package com.c3.control;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** ☁ Online radar: the radar's motion levels from the online server - works anywhere */
class OnlineRadar {
    final MainActivity a;
    Dialog d;
    TextView tLevel, tInfo, tLinks;
    ChartView chart;
    int minutes = 10;
    long liveUntil;
    Runnable timer;
    String ids = "";

    static final int[] COLORS = {0xFF4C8DFF, 0xFF3DDC84, 0xFFFFB74D, 0xFFFF6B6B, 0xFFB388FF, 0xFF4DD0E1};

    OnlineRadar(MainActivity a) { this.a = a; }

    void open() {
        if (a.online.key().isEmpty()) { a.toast("Set the server and key first: 🌐 Net → 3 · Online server"); return; }
        d = new Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        LinearLayout root = a.vbox();
        root.setBackgroundColor(MainActivity.BG);
        root.setPadding(a.dp(14), a.dp(18), a.dp(14), a.dp(24));
        root.addView(a.text("☁ Online radar", 22, true, MainActivity.TXT));
        tLevel = a.text("…", 30, true, MainActivity.TXT);
        tLevel.setPadding(0, a.dp(6), 0, 0);
        root.addView(tLevel);
        tInfo = a.text("", 12, false, MainActivity.DIM);
        root.addView(tInfo);
        chart = new ChartView(a);
        root.addView(chart, new LinearLayout.LayoutParams(-1, a.dp(260)));
        tLinks = a.text("", 13, false, MainActivity.TXT);
        root.addView(tLinks);
        root.addView(a.row(
                a.pill("10 min", MainActivity.CARD2, MainActivity.TXT, v -> span(10)),
                a.pill("1 h", MainActivity.CARD2, MainActivity.TXT, v -> span(60)),
                a.pill("24 h", MainActivity.CARD2, MainActivity.TXT, v -> span(1440))));
        root.addView(a.row(
                a.pill("🔴 Live (5 s)", MainActivity.ORANGE, Color.BLACK, v -> {
                    liveUntil = System.currentTimeMillis() + 180000;
                    cmd("LIVE");
                }),
                a.pill("▶ Start (stays on)", MainActivity.GREEN, Color.BLACK, v -> start()),
                a.pill("■ Stop", MainActivity.RED, Color.BLACK, v -> a.confirm("Stop the radar on all boards?", () -> cmd("RADAR off")))));
        root.addView(a.text("Score = how much the Wi-Fi channel between two boards changes, against its own quiet level. "
                + "Above 3 tiny movement · 6 movement · 12 strong. Boards report every minute; Live makes it every 5 s for 3 minutes. "
                + "Commands reach the board at its next report (≤ 1 min).", 11, false, MainActivity.DIM));
        root.addView(a.row(a.pill("Close", MainActivity.CARD2, MainActivity.TXT, v -> d.dismiss())));
        ScrollView sv = new ScrollView(a);
        sv.addView(root);
        d.setContentView(sv);
        d.setOnDismissListener(x -> { if (timer != null) a.ui.removeCallbacks(timer); d = null; });
        d.show();
        timer = new Runnable() {
            @Override public void run() {
                if (d == null) return;
                load();
                a.ui.postDelayed(this, System.currentTimeMillis() < liveUntil ? 5000 : 15000);
            }
        };
        a.ui.post(timer);
    }

    void span(int m) { minutes = m; load(); }

    /** a command for the internet board: directly when a board is near, else through the server */
    void cmd(String c) {
        if (a.ready || a.tcpUp) a.send(c);
        else a.online.command(c);
    }

    void start() {
        List<String> all = new ArrayList<>();
        JSONObject st = a.lastStatus;
        if (st != null) {
            all.add(st.optString("id"));
            JSONArray pa = st.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p != null && !"lost".equals(p.optString("via"))) all.add(p.optString("id"));
            }
        }
        if (all.size() < 2 && ids.length() > 0) { all.clear(); for (String s : ids.split(",")) all.add(s); }
        if (all.size() < 2) { a.toast("Need 2 or more boards - connect (or ☁ Online) first"); return; }
        String list = String.join(",", all);
        a.confirm("Start the radar on " + list + " and keep it on (also after restarts)?\n\nIts data goes to the server with every report.",
                () -> { cmd("RADAR keep " + list + " 10"); liveUntil = System.currentTimeMillis() + 180000; cmd("LIVE"); });
    }

    void load() {
        a.online.ex.execute(() -> {
            try {
                JSONObject r = new JSONObject(a.online.http("GET", "/api/v1/c3/radar?minutes=" + minutes, null));
                a.ui.post(() -> { if (d != null) show(r); });
            } catch (Exception e) {
                a.ui.post(() -> { if (tInfo != null) tInfo.setText("✗ " + e.getMessage()); });
            }
        });
    }

    void show(JSONObject r) {
        JSONObject room = r.optJSONObject("room");
        String lv = room != null ? room.optString("level") : "?";
        tLevel.setText((lv.equals("STILL") ? "🟢 " : lv.equals("TINY") ? "🔵 " : lv.equals("MOTION") ? "🟠 " : lv.equals("STRONG") ? "🔴 " : "⚪ ") + lv
                + (room != null && room.optDouble("score") > 0 ? String.format(Locale.US, "  %.1f", room.optDouble("score")) : ""));
        tLevel.setTextColor(lv.equals("STRONG") ? MainActivity.RED : lv.equals("MOTION") ? MainActivity.ORANGE : lv.equals("TINY") ? MainActivity.BLUE
                : lv.equals("STILL") ? MainActivity.GREEN : MainActivity.DIM);
        JSONObject st = r.optJSONObject("state");
        if (st != null) ids = st.optString("keep", st.optString("ids"));
        tInfo.setText((st != null && st.optInt("on") == 1 ? "Radar on · " + st.optString("ids") + " · " + st.optInt("rate") + " Hz"
                + (st.optString("keep").isEmpty() ? "" : " · stays on") : "Radar off")
                + (r.isNull("last") ? " · no data yet" : " · last data " + r.optString("last_ago"))
                + (System.currentTimeMillis() < liveUntil ? " · 🔴 live" : "")
                + (st != null && !st.optString("err").isEmpty() ? "\n⚠ " + st.optString("err") : ""));
        JSONObject links = r.optJSONObject("links");
        chart.serverMs = r.optLong("server_ms");
        chart.set(links, minutes);
        StringBuilder b = new StringBuilder();
        int i = 0;
        if (links != null) for (Iterator<String> it = links.keys(); it.hasNext(); i++) {
            String k = it.next();
            JSONObject l = links.optJSONObject(k);
            b.append("● ").append(k.replace(">", " → ")).append(": ").append(l.optString("level"))
                    .append(String.format(Locale.US, " (%.1f)", l.optDouble("now"))).append("\n");
        }
        tLinks.setText(b.length() == 0 ? "No radar data yet - tap ▶ Start" : b.toString().trim());
    }

    /** motion score per link over time, with the 3 / 6 / 12 levels */
    static class ChartView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float dn;
        JSONObject links;
        int minutes = 10;
        long serverMs;

        ChartView(Context c) { super(c); dn = c.getResources().getDisplayMetrics().density; }

        void set(JSONObject l, int m) { links = l; minutes = m; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), L = 30 * dn, B = 20 * dn, T = 8 * dn, R = 6 * dn;
            p.setStyle(Paint.Style.FILL);
            p.setColor(MainActivity.CARD);
            c.drawRoundRect(0, 0, w, h, 12 * dn, 12 * dn, p);
            long now = serverMs > 0 ? serverMs : System.currentTimeMillis(), t0 = now - minutes * 60000L;
            float ymax = 15;
            if (links != null) for (Iterator<String> it = links.keys(); it.hasNext(); ) {
                JSONArray s = links.optJSONObject(it.next()).optJSONArray("score");
                for (int i = 0; s != null && i < s.length(); i++) ymax = Math.max(ymax, (float) Math.min(40, s.optDouble(i)));
            }
            p.setTextSize(10 * dn);
            for (int v : new int[]{3, 6, 12}) {
                if (v > ymax) continue;
                float y = h - B - v / ymax * (h - B - T);
                p.setColor(0x33FFFFFF);
                p.setStrokeWidth(1);
                c.drawLine(L, y, w - R, y, p);
                p.setColor(MainActivity.DIM);
                c.drawText(String.valueOf(v), 6 * dn, y + 4 * dn, p);
            }
            SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
            for (int k = 0; k <= 4; k++) {
                float x = L + k * (w - L - R) / 4;
                c.drawText(hm.format(new Date(t0 + k * (now - t0) / 4)), x - 14 * dn, h - 5 * dn, p);
            }
            if (links == null || links.length() == 0) {
                p.setColor(MainActivity.DIM);
                p.setTextSize(13 * dn);
                c.drawText("No radar data yet", w / 2 - 55 * dn, h / 2, p);
                return;
            }
            int i = 0;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2 * dn);
            for (Iterator<String> it = links.keys(); it.hasNext(); i++) {
                JSONObject l = links.optJSONObject(it.next());
                JSONArray ts = l.optJSONArray("t"), sc = l.optJSONArray("score");
                if (ts == null || sc == null) continue;
                Path path = new Path();
                boolean first = true;
                for (int k = 0; k < ts.length(); k++) {
                    long t = ts.optLong(k);
                    float x = L + (t - t0) / (float) (now - t0) * (w - L - R);
                    float y = h - B - (float) Math.min(sc.optDouble(k), ymax) / ymax * (h - B - T);
                    if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
                }
                p.setColor(COLORS[i % COLORS.length]);
                c.drawPath(path, p);
            }
            p.setStyle(Paint.Style.FILL);
        }
    }
}
