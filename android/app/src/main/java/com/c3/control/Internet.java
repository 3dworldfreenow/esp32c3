package com.c3.control;

import android.app.Dialog;
import android.graphics.Color;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 🌐 Internet: one board joins a router (Jio etc.) and shares it.
 *  - Wi-Fi: phone joins that board's hotspot -> the whole phone has internet (WhatsApp, browser...)
 *  - ESP-NOW / ESP-NOW LR / Bluetooth LR: far away, the app fetches pages through the board network (inside the app)
 */
class Internet {
    final MainActivity a;
    Dialog d;
    TextView tState, tStat, tOut, tOnline;
    EditText eSsid, ePass, eUrl;
    boolean scanPending;

    // the fetch in progress
    int rid;
    boolean active;
    long t0, lastRx, tMeta;
    int n = -1, status, retries;
    long len;
    boolean trunc;
    String ct = "", gw = "", how = "";
    int hops;
    final Map<Integer, byte[]> parts = new HashMap<>();

    static final String[] VIA = {"wifi", "auto", "en", "lr", "bt"};
    static final String[] VIA_TXT = {
            "📶 Wi-Fi - whole phone (WhatsApp, browser…). Join the internet board's hotspot",
            "🔀 Through boards - best link (inside this app)",
            "📡 ESP-NOW - fast, ~1 km with antennas (inside app)",
            "📡 ESP-NOW LR - longer range, slower (inside app)",
            "🔵 Bluetooth LR - longest range, slowest (inside app)"};

    Internet(MainActivity a) { this.a = a; }

    String via() { return a.prefs.getString("inetVia", "auto"); }

    static String viaLabel(String v) {
        switch (v) {
            case "wifi": return "Wi-Fi";
            case "en": return "ESP-NOW";
            case "lr": return "ESP-NOW LR";
            case "bt": return "Bluetooth LR";
            default: return "best link";
        }
    }

    TextView title(String s) {
        TextView t = a.text(s, 15, true, MainActivity.ACC);
        t.setPadding(0, a.dp(16), 0, a.dp(4));
        return t;
    }

    void open() {
        d = new Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        LinearLayout root = a.vbox();
        root.setBackgroundColor(MainActivity.BG);
        root.setPadding(a.dp(16), a.dp(20), a.dp(16), a.dp(24));
        root.addView(a.text("🌐 Internet", 24, true, MainActivity.TXT));
        tState = a.text("", 14, false, MainActivity.TXT);
        root.addView(tState);

        root.addView(title("1 · Give a board internet"));
        root.addView(a.text("The board you are connected to joins your router (Jio etc., 2.4 GHz) and shares it with every board. "
                + "All boards move to the router's Wi-Fi channel by themselves.", 12, false, MainActivity.DIM));
        root.addView(a.row(a.pill("🔍 Search Wi-Fi", MainActivity.BLUE, Color.WHITE, v -> {
            if (!a.connected()) { a.toast("Connect to a board first"); return; }
            scanPending = true;
            a.send("SCAN");
            a.toast("Board is scanning… (~3 s)");
        })));
        eSsid = a.edit(a.prefs.getString("gwSsid", ""), InputType.TYPE_CLASS_TEXT);
        eSsid.setHint("Router name (SSID)");
        ePass = a.edit(a.prefs.getString("gwPass", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        ePass.setHint("Router password");
        root.addView(eSsid);
        root.addView(ePass);
        root.addView(a.row(
                a.pill("✓ Connect board to internet", MainActivity.GREEN, Color.BLACK, v -> connectBoard()),
                a.pill("■ Stop", MainActivity.CARD2, MainActivity.TXT, v -> {
                    if (!a.connected()) { a.toast("Connect to a board first"); return; }
                    a.confirm("Stop sharing internet on this board?", () -> { a.send("NET off"); a.send("GET"); });
                })));

        root.addView(a.row(
                a.pill("📜 Board log", MainActivity.CARD2, MainActivity.TXT, v -> {
                    if (!a.connected()) { a.toast("Connect to a board first"); return; }
                    a.send("LOG");
                }),
                a.pill("↻ Refresh", MainActivity.CARD2, MainActivity.TXT, v -> { if (a.connected()) a.send("GET"); })));

        root.addView(title("2 · This phone uses the internet by"));
        RadioGroup rg = new RadioGroup(a);
        String cur = via();
        for (int i = 0; i < VIA.length; i++) {
            RadioButton rb = new RadioButton(a);
            rb.setText(VIA_TXT[i]);
            rb.setTextColor(MainActivity.TXT);
            rb.setId(1000 + i);
            rg.addView(rb);
            if (VIA[i].equals(cur)) rb.setChecked(true);
        }
        rg.setOnCheckedChangeListener((g, id) -> {
            a.prefs.edit().putString("inetVia", VIA[id - 1000]).apply();
            showState();
        });
        root.addView(rg);
        root.addView(a.text("Through boards works where the phone has no signal (farm, roof). Speed is a few KB/s - "
                + "good for messages, sensor data and small pages, not for video or WhatsApp.", 12, false, MainActivity.DIM));

        root.addView(title("3 · Online server (see data and update from anywhere)"));
        root.addView(a.text("The board with internet reports to your server every minute (status, all boards, Wi-Fi analyser) "
                + "and runs commands from it - including firmware updates. Set this once; every board learns it.", 12, false, MainActivity.DIM));
        EditText eSrv = a.edit(a.prefs.getString("srvUrl", "https://iot.opirsys.com"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        eSrv.setHint("https://your.domain");
        String k0 = a.prefs.getString("srvKey", "");
        if (k0.isEmpty()) {
            StringBuilder k = new StringBuilder("c3_");
            java.security.SecureRandom r = new java.security.SecureRandom();
            for (int i = 0; i < 20; i++) k.append("abcdefghijkmnpqrstuvwxyz23456789".charAt(r.nextInt(32)));
            k0 = k.toString();
            a.prefs.edit().putString("srvKey", k0).apply();
        }
        EditText eKey = a.edit(k0, InputType.TYPE_CLASS_TEXT);
        root.addView(eSrv);
        root.addView(a.text("Network key (keep it secret - the server page asks for it once):", 12, false, MainActivity.DIM));
        root.addView(eKey);
        root.addView(a.row(
                a.pill("☁ Save on all boards", MainActivity.BLUE, Color.WHITE, v -> {
                    if (!a.connected()) { a.toast("Connect to a board first"); return; }
                    String u = eSrv.getText().toString().trim().replaceAll("/+$", ""), k = eKey.getText().toString().trim();
                    if (u.isEmpty() || k.length() < 8 || u.contains(" ")) { a.toast("Type the server address and a key (8+ characters)"); return; }
                    a.prefs.edit().putString("srvUrl", u).putString("srvKey", k).apply();
                    a.send("NET srv " + u + " " + k);
                    a.ui.postDelayed(() -> { if (a.connected()) a.send("GET"); }, 3000);
                }),
                a.pill("📋 Copy key", MainActivity.CARD2, MainActivity.TXT, v -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) a.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("C3 key", eKey.getText().toString()));
                    a.toast("Key copied");
                })));

        root.addView(a.text("Online - works from anywhere, no board near you:", 12, true, MainActivity.TXT));
        root.addView(a.row(
                a.pill("📊 Boards online", MainActivity.CARD2, MainActivity.TXT, v -> online("GET", "/api/v1/c3/state", null)),
                a.pill("⬆ Update ALL online", MainActivity.GREEN, Color.BLACK, v -> a.confirm(
                        "The internet board downloads the newest firmware from GitHub, installs it, then updates every other board.\n\n"
                                + "It starts within a minute (at its next report). Takes ~5-10 min.",
                        () -> online("POST", "/api/v1/c3/command", "{\"cmd\":\"OTAURL https://github.com/3dworldfreenow/esp32c3/releases/download/latest/C3_Control-app.bin spread\"}")))));
        tOnline = a.text("", 12, false, MainActivity.TXT);
        tOnline.setTextIsSelectable(true);
        root.addView(tOnline);

        root.addView(title("4 · Try it"));
        eUrl = a.edit(a.prefs.getString("inetUrl", "http://example.com"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(eUrl);
        root.addView(a.row(
                a.pill("▶ Open page", MainActivity.BLUE, Color.WHITE, v -> {
                    String u = eUrl.getText().toString().trim();
                    a.prefs.edit().putString("inetUrl", u).apply();
                    fetch(u);
                }),
                a.pill("⚡ Speed", MainActivity.ORANGE, Color.BLACK, v -> fetch("http://speedtest.tele2.net/100KB.zip")),
                a.pill("■", MainActivity.CARD2, MainActivity.TXT, v -> done("stopped"))));
        tStat = a.text("", 13, true, MainActivity.TXT);
        root.addView(tStat);
        tOut = a.text("", 12, false, MainActivity.TXT);
        tOut.setTextIsSelectable(true);
        tOut.setBackground(a.round(MainActivity.CARD, 10));
        tOut.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
        root.addView(tOut);
        root.addView(a.row(a.pill("Close", MainActivity.CARD2, MainActivity.TXT, v -> d.dismiss())));

        ScrollView sv = new ScrollView(a);
        sv.addView(root);
        d.setContentView(sv);
        d.setOnDismissListener(x -> { d = null; });
        d.show();
        showState();
        if (a.connected()) a.send("GET");
    }

    void connectBoard() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        String s = eSsid.getText().toString().trim(), p = ePass.getText().toString();
        if (s.isEmpty()) { a.toast("Pick or type the router name"); return; }
        if (!p.isEmpty() && p.length() < 8) { a.toast("Wi-Fi passwords are 8+ characters"); return; }
        a.prefs.edit().putString("gwSsid", s).putString("gwPass", p).apply();
        String me = a.myBoard;
        a.confirm("Board " + me + " joins \"" + s + "\" and shares the internet.\n\n"
                + "All boards move to the router's channel (a few seconds). Phones on Wi-Fi to the boards reconnect by themselves.", () -> {
            a.send("NET on " + FastRadar.hex(s) + " " + FastRadar.hex(p));
            tStat.setText("Board " + me + " is joining \"" + s + "\"…");
            a.ui.postDelayed(() -> { if (a.connected()) a.send("GET"); }, 8000);
            a.ui.postDelayed(() -> { if (a.connected()) a.send("GET"); }, 16000);
        });
    }

    /** who has internet: this board and the others */
    void showState() {
        if (tState == null || d == null) return;
        JSONObject st = a.lastStatus;
        StringBuilder b = new StringBuilder();
        String wifiTip = null;
        if (st == null) b.append("Not connected to a board");
        else {
            JSONObject net = st.optJSONObject("net");
            String me = st.optString("id");
            if (net != null && net.optInt("on") == 1) {
                b.append("This board ").append(me).append(": 🌐 router \"").append(net.optString("ssid")).append("\" ");
                if (net.optInt("up") == 1) {
                    b.append(net.optInt("ok") == 1 ? "✓ online" : "joined, checking internet…");
                    b.append(" · ").append(net.optInt("rssi")).append(" dBm");
                    wifiTip = st.optString("ssid");
                } else b.append("⏳ joining…");
                if (net.optString("err").length() > 0) b.append("\n⚠ ").append(net.optString("err"));
                if (net.optString("srv").length() > 0) b.append("\n☁ Server ").append(net.optString("srv")).append(": ")
                        .append(net.optInt("srvok") == 1 ? "✓ reporting" : !net.optString("srverr").isEmpty() ? "✗ " + net.optString("srverr")
                                : net.optInt("srvbusy") > 0 ? "sending report " + net.optInt("srvn") + "… " + net.optInt("srvbusy") + " s"
                                : net.has("srvn") ? "waiting… (" + net.optInt("srvn") + " tries)" : "waiting…")
                        .append(net.has("heap") ? " · memory " + net.optInt("heap") + " KB (block " + net.optInt("blk") + ")" : "");
            } else if (net == null) b.append("This board ").append(me).append(" needs firmware 3.24+ for internet (⬆ Firmware update)");
            else b.append("This board ").append(me).append(": no router");
            JSONArray pa = st.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p == null || p.optInt("gw") != 1) continue;
                b.append("\nBoard ").append(p.optString("id")).append(": 🌐 \"").append(p.optString("gws")).append("\" ")
                        .append(p.optInt("gwok") == 1 ? "✓ online" : "checking…")
                        .append(" · reached by ").append(MainActivity.viaName(p.optString("via")));
                if (wifiTip == null) wifiTip = "C3-" + p.optString("id");
            }
        }
        if (via().equals("wifi")) {
            b.append("\n\n📶 Wi-Fi mode: in the phone's Wi-Fi settings join ")
                    .append(wifiTip != null ? "\"" + wifiTip + "\"" : "the internet board's hotspot")
                    .append(" (board Wi-Fi password). Then every app on this phone uses that internet.");
            if (wifiTip != null && st != null && wifiTip.equals(st.optString("ssid")) && a.tcpUp) b.append("\n✓ This phone is on it now.");
        }
        tState.setText(b.toString());
    }

    /** LOG reply: the board's recent internet / server messages */
    void onLog(JSONObject o) {
        String text = o.optString("text").replace("¶", "\n").trim();
        String head = "Board " + o.optString("id") + " · fw " + o.optString("fw") + " · up " + o.optInt("up") / 60 + " min · memory "
                + o.optInt("heap") + " KB (largest block " + o.optInt("blk") + " KB)\n\n";
        TextView tv = a.text(head + (text.isEmpty() ? "(nothing logged yet)" : text), 11, false, MainActivity.TXT);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
        ScrollView sv = new ScrollView(a);
        sv.addView(tv);
        sv.post(() -> sv.fullScroll(android.view.View.FOCUS_DOWN));
        final String all = head + text;
        new android.app.AlertDialog.Builder(a).setTitle("📜 Board log").setView(sv)
                .setPositiveButton("Copy", (x, i) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) a.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("board log", all));
                    a.toast("Log copied - paste it to Claude");
                })
                .setNeutralButton("Again", (x, i) -> a.send("LOG"))
                .setNegativeButton("Close", null).show();
    }

    void onNet(JSONObject o) {
        if (o.optInt("on") == 1 && tStat != null) tStat.setText("Board joining \"" + o.optString("ssid") + "\" (channel " + o.optInt("ch") + ")…");
        if (o.optInt("on") == 0 && tStat != null)
            tStat.setText("Saved. This board is not connected to a router yet - use \"Connect board to internet\" (section 1) on the board nearest your Jio.");
        a.send("GET");
    }

    /** scan result from the board: pick the router */
    boolean onScan(JSONObject o) {
        if (!scanPending || d == null) return false;
        scanPending = false;
        JSONArray l = o.optJSONArray("list");
        List<String> names = new ArrayList<>(), labels = new ArrayList<>();
        if (l != null) for (int i = 0; i < l.length(); i++) {
            JSONObject x = l.optJSONObject(i);
            if (x == null) continue;
            String s = x.optString("s");
            if (s.isEmpty() || s.startsWith("C3-") || names.contains(s)) continue;
            int rs = x.optInt("r");
            names.add(s);
            labels.add((x.optInt("o") == 1 ? "🔓 " : "🔒 ") + s + "   " + (rs >= -60 ? "▂▄▆█" : rs >= -70 ? "▂▄▆" : rs >= -80 ? "▂▄" : "▂")
                    + " " + rs + " dBm · ch " + x.optInt("c"));
        }
        if (names.isEmpty()) { a.toast(o.has("err") ? "Scan: " + o.optString("err") : "No Wi-Fi found by the board"); return true; }
        new android.app.AlertDialog.Builder(a).setTitle("Wi-Fi seen by the board (2.4 GHz)")
                .setItems(labels.toArray(new String[0]), (x, i) -> {
                    eSsid.setText(names.get(i));
                    ePass.setText("");
                    ePass.requestFocus();
                    a.toast("Now type the password of \"" + names.get(i) + "\"");
                })
                .setNegativeButton("Cancel", null).show();
        return true;
    }

    // ---------------------------------------------------------------- fetching
    void fetch(String url) {
        if (url.isEmpty()) return;
        if (!url.matches("(?i)^https?://.*")) url = "http://" + url;
        if (url.length() > 190 || url.contains(" ")) { a.toast("Web address too long or has spaces"); return; }
        tOut.setText("");
        String v = via();
        if (v.equals("wifi")) { fetchDirect(url); return; }
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        rid = 1 + (int) (Math.random() * 60000);
        active = true;
        parts.clear();
        n = -1; status = 0; len = 0; trunc = false; ct = ""; gw = ""; hops = 0; retries = 0;
        t0 = lastRx = System.currentTimeMillis();
        tMeta = 0;
        how = viaLabel(v);
        a.send("WEB " + rid + " " + v + " " + url);
        tStat.setText("⏳ Asking the internet board… (" + how + ")");
        final int my = rid;
        a.ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!active || rid != my) return;
                watch();
                a.ui.postDelayed(this, 1000);
            }
        }, 1000);
    }

    /** ask again for what got lost on the air */
    void watch() {
        long now = System.currentTimeMillis();
        long idle = now - lastRx;
        if (n < 0) {
            if (now - t0 > 45000) { done("✗ No answer from the internet board - is it on and in range?"); return; }
            if (!parts.isEmpty() && idle > 2500) { a.send("WEBRE " + rid + " m"); lastRx = now; }
            return;
        }
        if (parts.size() >= n) return;
        if (idle > (how.equals("Bluetooth LR") ? 3000 : 1500)) {
            if (++retries > 30) { done("✗ Too many lost parts - try a closer link"); return; }
            StringBuilder m = new StringBuilder();
            int c = 0;
            for (int i = 0; i < n && c < 25; i++) if (!parts.containsKey(i)) { if (c++ > 0) m.append(','); m.append(i); }
            a.send("WEBRE " + rid + " " + m);
            lastRx = now;
            progress();
        }
    }

    /** a "web" line from the board */
    void onWeb(JSONObject o) {
        if (!active || o.optInt("rid") != rid) return;
        lastRx = System.currentTimeMillis();
        if (o.has("err")) { done("✗ " + o.optString("err")); return; }
        if (o.has("st") && !o.has("m")) {
            gw = o.optString("gw"); hops = o.optInt("hops");
            tStat.setText("⏳ " + (o.optString("st").equals("fetch") ? "This board is fetching the page…"
                    : "Asked board " + gw + " (" + hops + " hop" + (hops == 1 ? "" : "s") + ", " + how + ")…"));
            return;
        }
        if (o.optInt("m") == 1) {
            n = o.optInt("n"); status = o.optInt("st"); len = o.optLong("len"); trunc = o.optInt("tr") == 1;
            ct = o.optString("ct"); gw = o.optString("gw", gw); hops = o.optInt("hops", hops);
            tMeta = lastRx;
            if (n == 0) finish();
            else progress();
            return;
        }
        if (o.has("i")) {
            int i = o.optInt("i");
            if (!parts.containsKey(i)) {
                try { parts.put(i, android.util.Base64.decode(o.optString("d"), android.util.Base64.DEFAULT)); } catch (Exception ignored) { }
            }
            if (n >= 0 && parts.size() >= n) finish();
            else if (parts.size() % 8 == 0) progress();
        }
    }

    void progress() {
        if (tStat == null) return;
        long ms = Math.max(1, System.currentTimeMillis() - t0);
        long got = 0;
        for (byte[] b : parts.values()) got += b.length;
        tStat.setText(String.format(Locale.US, "⬇ %d / %s parts · %.1f KB · %.1f KB/s · %s via board %s",
                parts.size(), n < 0 ? "?" : String.valueOf(n), got / 1024.0, got / 1.024 / ms, how, gw));
    }

    void finish() {
        long ms = Math.max(1, System.currentTimeMillis() - t0);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        for (int i = 0; i < n; i++) { byte[] b = parts.get(i); if (b != null) bo.write(b, 0, b.length); }
        byte[] all = bo.toByteArray();
        active = false;
        String s = String.format(Locale.US, "✓ %d · %.1f KB in %.1f s · %.1f KB/s · %s · internet board %s%s%s",
                status, all.length / 1024.0, ms / 1000.0, all.length / 1.024 / ms, how, gw,
                hops > 0 ? " (" + hops + " hop" + (hops == 1 ? "" : "s") + ")" : " (this board)",
                trunc ? "\n(only the first " + all.length / 1024 + " KB - bigger pages are cut)" : "");
        tStat.setText(s);
        a.log("🌐 " + s.replace('\n', ' '));
        tOut.setText(show(all, ct));
    }

    void done(String why) {
        active = false;
        if (tStat != null) tStat.setText(why);
    }

    static String show(byte[] all, String ct) {
        String c = ct.toLowerCase(Locale.US);
        boolean text = c.isEmpty() || c.contains("text") || c.contains("json") || c.contains("xml") || c.contains("javascript");
        if (!text) return "(" + all.length + " bytes of " + (ct.isEmpty() ? "data" : ct) + ")";
        String s = new String(all, StandardCharsets.UTF_8);
        if (c.contains("html")) {
            s = s.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
            s = android.text.Html.fromHtml(s, android.text.Html.FROM_HTML_MODE_LEGACY).toString();
            s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\n\\s*\\n+", "\n\n").trim();
        }
        return s.length() > 6000 ? s.substring(0, 6000) + "\n…" : s;
    }

    /** talk to the online server from the phone's own internet (mobile data) */
    void online(String method, String path, String body) {
        String base = a.prefs.getString("srvUrl", "https://iot.opirsys.com"), key = a.prefs.getString("srvKey", "");
        if (base.isEmpty()) { a.toast("Save the server address first"); return; }
        tOnline.setText("⏳ Asking the server…");
        new Thread(() -> {
            String res;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestMethod(method);
                c.setRequestProperty("X-C3-Key", key);
                if (body != null) {
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
                }
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int r;
                while (in != null && (r = in.read(buf)) > 0) bo.write(buf, 0, r);
                String txt = bo.toString("UTF-8");
                res = code == 200 ? onlineText(txt) : "✗ Server " + code + ": " + txt.substring(0, Math.min(200, txt.length()));
            } catch (Exception e) {
                res = "✗ " + e.getMessage() + " - is the phone online?";
            }
            final String r1 = res;
            a.ui.post(() -> { if (tOnline != null) tOnline.setText(r1); });
        }).start();
    }

    static String onlineText(String txt) {
        try {
            JSONObject o = new JSONObject(txt);
            if (o.has("queued")) return "✓ Sent. The internet board picks it up at its next report (within a minute).";
            JSONArray bs = o.optJSONArray("boards");
            if (bs == null) return txt;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < bs.length(); i++) {
                JSONObject x = bs.getJSONObject(i);
                b.append(x.optInt("gw") == 1 ? "🌐 " : "• ").append(x.optString("id")).append(" ").append(x.optString("nick"))
                        .append("  fw ").append(x.optString("fw", "?")).append("  ").append(x.optString("ago")).append("\n");
            }
            if (o.has("note")) b.append(o.optString("note"));
            return b.length() == 0 ? "No board has reported yet" : b.toString();
        } catch (Exception e) { return txt.substring(0, Math.min(300, txt.length())); }
    }

    /** Wi-Fi mode: the phone's own connection (through the board when the phone is on its hotspot) */
    void fetchDirect(String url) {
        tStat.setText("⏳ Opening over the phone's own Wi-Fi…");
        new Thread(() -> {
            long t = System.currentTimeMillis();
            String res, body = "";
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", "C3Control");
                int code = c.getResponseCode();
                String type = c.getContentType() == null ? "" : c.getContentType();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int r;
                while (in != null && (r = in.read(buf)) > 0 && bo.size() < 400_000) bo.write(buf, 0, r);
                c.disconnect();
                long ms = Math.max(1, System.currentTimeMillis() - t);
                byte[] all = bo.toByteArray();
                res = String.format(Locale.US, "✓ %d · %.1f KB in %.1f s · %.0f KB/s · phone's own Wi-Fi%s", code, all.length / 1024.0, ms / 1000.0,
                        all.length / 1.024 / ms, a.tcpUp ? " (via board hotspot if it has internet)" : "");
                body = show(all, type);
            } catch (Exception e) {
                res = "✗ " + e.getMessage() + "\nIs the phone on the internet board's hotspot, and does that board show ✓ online?";
            }
            final String r1 = res, b1 = body;
            a.ui.post(() -> { if (tStat != null) { tStat.setText(r1); tOut.setText(b1); } });
        }).start();
    }
}
