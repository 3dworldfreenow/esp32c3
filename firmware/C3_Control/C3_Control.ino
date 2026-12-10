/*
 * C3 Control - ESP32-C3 SuperMini firmware
 * ----------------------------------------
 * - Bluetooth LE control service, protected by passkey pairing (default 8989)
 * - Wi-Fi hotspot with a tiny web page (http://192.168.4.1)
 * - Everything can be changed from the Android app "C3 Control"
 *
 * Arduino IDE:
 *   Board package : esp32 by Espressif, version 4.0 or newer
 *   Board         : MakerGO ESP32 C3 SuperMini
 *   USB CDC On Boot: Enabled
 *   Partition     : Huge APP (3MB No OTA/1MB SPIFFS)
 *
 * Bluetooth commands (text, one per write). Replies are JSON lines ending with '\n'.
 *   GET                 -> status
 *   SET <key> <value>   -> change a setting, replies with status
 *        wifi 0|1          hotspot off/on
 *        wtx  2..20        Wi-Fi TX power in dBm (0.25 steps)
 *        wmode 0|1|2       0=802.11b (range) 1=b/g 2=b/g/n
 *        ch   1..13        hotspot channel
 *        ssid <text>       hotspot name
 *        pass <text>       hotspot password (8+ chars, or "-" for open)
 *        btx  -12..9       Bluetooth TX power in dBm
 *        name <text>       Bluetooth name (applies after RESTART)
 *        key  0..999999    Bluetooth passkey (used for the next pairing)
 *        phy  1|2|3        ask for 1M / 2M / Coded (Long Range) on this link
 *   SCAN                -> nearby Wi-Fi networks
 *   UNPAIR              -> forget all paired phones
 *   RESTART             -> reboot the board
 */

#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <esp_wifi.h>
#include <BLE.h>

#define FW_VERSION "1.0"

static const BLEUUID SVC_UUID("c3c30001-8989-4c3c-a000-00000000c3c3");
static const BLEUUID RX_UUID("c3c30002-8989-4c3c-a000-00000000c3c3");   // phone writes commands
static const BLEUUID TX_UUID("c3c30003-8989-4c3c-a000-00000000c3c3");   // board sends replies

Preferences prefs;
WebServer web(80);

// ---------- settings ----------
struct Settings {
  bool wifiOn;
  float wtx;
  int wmode;
  int ch;
  String ssid;
  String pass;
  int btx;
  String name;
  uint32_t key;
} cfg;

// ---------- BLE state ----------
BLEServer bleServer;
BLECharacteristic txChr;
BLESecurity bleSec;
volatile uint16_t connHandle = 0xFFFF;
volatile uint16_t connMtu = 23;
QueueHandle_t cmdQueue;
struct Cmd { char text[160]; };

// ======================================================================
//  Helpers
// ======================================================================
String jsonEsc(const String &s) {
  String o;
  for (unsigned i = 0; i < s.length(); i++) {
    char c = s[i];
    if (c == '"' || c == '\\') { o += '\\'; o += c; }
    else if ((uint8_t)c < 0x20) o += ' ';
    else o += c;
  }
  return o;
}

String htmlEsc(const String &s) {
  String o;
  for (unsigned i = 0; i < s.length(); i++) {
    char c = s[i];
    if (c == '<') o += "&lt;";
    else if (c == '>') o += "&gt;";
    else if (c == '&') o += "&amp;";
    else o += c;
  }
  return o;
}

void loadSettings() {
  prefs.begin("c3", false);
  cfg.wifiOn = prefs.getBool("wifi", true);
  cfg.wtx    = prefs.getFloat("wtx", 8.5);       // 8.5 dBm = stable on SuperMini
  cfg.wmode  = prefs.getInt("wmode", 2);
  cfg.ch     = prefs.getInt("ch", 6);
  cfg.ssid   = prefs.getString("ssid", "C3-Tester");
  cfg.pass   = prefs.getString("pass", "12345678");
  cfg.btx    = prefs.getInt("btx", 9);
  cfg.name   = prefs.getString("name", "C3-Control");
  cfg.key    = prefs.getUInt("key", 8989);
}

// ======================================================================
//  Wi-Fi
// ======================================================================
void applyWifiTx() {
  if (cfg.wifiOn) WiFi.setTxPower((wifi_power_t)(int)(cfg.wtx * 4));
}

void startWifi() {
  WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_OFF);
  delay(100);
  if (!cfg.wifiOn) return;

  WiFi.mode(WIFI_AP_STA);   // STA part is only used for scanning
  const char *pw = cfg.pass.length() >= 8 ? cfg.pass.c_str() : nullptr;
  WiFi.softAP(cfg.ssid.c_str(), pw, cfg.ch);
  uint8_t p = cfg.wmode == 0 ? WIFI_PROTOCOL_11B
            : cfg.wmode == 1 ? (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G)
                             : (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N);
  esp_wifi_set_protocol(WIFI_IF_AP, p);
  esp_wifi_set_protocol(WIFI_IF_STA, p);
  applyWifiTx();
}

String apClientsJson() {
  String j = "[";
  if (cfg.wifiOn) {
    wifi_sta_list_t list;
    memset(&list, 0, sizeof(list));
    if (esp_wifi_ap_get_sta_list(&list) == ESP_OK) {
      for (int i = 0; i < list.num; i++) {
        if (i) j += ",";
        j += String(list.sta[i].rssi);
      }
    }
  }
  return j + "]";
}

String wifiScanJson() {
  if (!cfg.wifiOn) return "{\"t\":\"scan\",\"err\":\"wifi off\"}\n";
  int n = WiFi.scanNetworks();
  String j = "{\"t\":\"scan\",\"list\":[";
  for (int i = 0; i < n && i < 20; i++) {
    if (i) j += ",";
    j += "{\"s\":\"" + jsonEsc(WiFi.SSID(i)) + "\",\"r\":" + String(WiFi.RSSI(i)) +
         ",\"c\":" + String(WiFi.channel(i)) + "}";
  }
  WiFi.scanDelete();
  return j + "]}\n";
}

// ======================================================================
//  Status
// ======================================================================
String statusJson() {
  String j = "{\"t\":\"st\",\"fw\":\"" FW_VERSION "\"";
  j += ",\"wifi\":" + String(cfg.wifiOn ? 1 : 0);
  j += ",\"ssid\":\"" + jsonEsc(cfg.ssid) + "\"";
  j += ",\"open\":" + String(cfg.pass.length() >= 8 ? 0 : 1);
  j += ",\"ch\":" + String(cfg.ch);
  j += ",\"wtx\":" + String(cfg.wifiOn ? WiFi.getTxPower() / 4.0 : cfg.wtx, 2);
  j += ",\"wmode\":" + String(cfg.wmode);
  j += ",\"cl\":" + apClientsJson();
  j += ",\"btx\":" + String(BLE.getPower());
  j += ",\"name\":\"" + jsonEsc(cfg.name) + "\"";
  j += ",\"key\":" + String(cfg.key);
  j += ",\"mtu\":" + String(connMtu);
  if (connHandle != 0xFFFF) {
    BLEConnInfo ci = bleServer.getConnInfo(connHandle);
    if (ci) {
      j += ",\"txphy\":" + String((int)ci.getTxPhy());
      j += ",\"rxphy\":" + String((int)ci.getRxPhy());
    }
  }
  j += ",\"temp\":" + String(temperatureRead(), 1);
  j += ",\"heap\":" + String(ESP.getFreeHeap() / 1024);
  j += ",\"up\":" + String(millis() / 1000);
  j += "}\n";
  return j;
}

// ======================================================================
//  BLE send (split into MTU-sized notifications)
// ======================================================================
void bleSend(const String &msg) {
  if (connHandle == 0xFFFF) return;
  size_t chunk = connMtu > 23 ? connMtu - 3 : 20;
  if (chunk > 240) chunk = 240;
  const uint8_t *p = (const uint8_t *)msg.c_str();
  size_t left = msg.length();
  while (left) {
    size_t n = left < chunk ? left : chunk;
    txChr.notify(p, n);
    p += n;
    left -= n;
    delay(8);   // give the stack time to send
  }
}

String errJson(const String &e) { return "{\"t\":\"err\",\"msg\":\"" + jsonEsc(e) + "\"}\n"; }

// ======================================================================
//  Settings change (shared by Bluetooth and the web page)
//  returns "" on success, otherwise an error text
// ======================================================================
String applySetting(const String &key, const String &val) {
  if (key == "wifi") {
    cfg.wifiOn = val.toInt() != 0;
    prefs.putBool("wifi", cfg.wifiOn);
    startWifi();
  } else if (key == "wtx") {
    float v = val.toFloat();
    if (v < 2 || v > 20) return "wtx must be 2..20";
    cfg.wtx = v;
    prefs.putFloat("wtx", v);
    applyWifiTx();
  } else if (key == "wmode") {
    int v = val.toInt();
    if (v < 0 || v > 2) return "wmode must be 0..2";
    cfg.wmode = v;
    prefs.putInt("wmode", v);
    startWifi();
  } else if (key == "ch") {
    int v = val.toInt();
    if (v < 1 || v > 13) return "ch must be 1..13";
    cfg.ch = v;
    prefs.putInt("ch", v);
    startWifi();
  } else if (key == "ssid") {
    if (val.length() < 1 || val.length() > 32) return "ssid must be 1..32 chars";
    cfg.ssid = val;
    prefs.putString("ssid", val);
    startWifi();
  } else if (key == "pass") {
    String v = (val == "-") ? String("") : val;
    if (v.length() > 0 && (v.length() < 8 || v.length() > 63)) return "pass must be 8..63 chars or -";
    cfg.pass = v;
    prefs.putString("pass", v);
    startWifi();
  } else if (key == "btx") {
    int v = val.toInt();
    if (v < -12 || v > 9) return "btx must be -12..9";
    cfg.btx = v;
    prefs.putInt("btx", v);
    BLE.setPower(v);
  } else if (key == "name") {
    if (val.length() < 1 || val.length() > 12) return "name must be 1..12 chars";
    cfg.name = val;
    prefs.putString("name", val);   // used after restart
  } else if (key == "key") {
    long v = val.toInt();
    if (v < 0 || v > 999999) return "key must be 0..999999";
    cfg.key = v;
    prefs.putUInt("key", v);
    bleSec.setStaticPassKey(v);
  } else if (key == "phy") {
    int v = val.toInt();
    if (v < 1 || v > 3) return "phy must be 1..3";
    if (connHandle == 0xFFFF) return "not connected";
    BTStatus s = bleServer.setPhy(connHandle, (BLEPhy)v, (BLEPhy)v);
    if (!s) return String("phy failed: ") + s.toString();
  } else {
    return "unknown key " + key;
  }
  return "";
}

// ======================================================================
//  Command handling (runs in loop(), not in the BLE task)
// ======================================================================
void handleCommand(String line) {
  line.trim();
  Serial.println("CMD: " + line);
  String cmd = line, rest = "";
  int sp = line.indexOf(' ');
  if (sp > 0) { cmd = line.substring(0, sp); rest = line.substring(sp + 1); }
  cmd.toUpperCase();

  if (cmd == "GET") {
    bleSend(statusJson());
  } else if (cmd == "SET") {
    int sp2 = rest.indexOf(' ');
    if (sp2 < 0) { bleSend(errJson("use: SET key value")); return; }
    String err = applySetting(rest.substring(0, sp2), rest.substring(sp2 + 1));
    if (err.length()) bleSend(errJson(err));
    delay(200);
    bleSend(statusJson());
  } else if (cmd == "SCAN") {
    bleSend(wifiScanJson());
  } else if (cmd == "UNPAIR") {
    bleSend("{\"t\":\"msg\",\"msg\":\"all pairings removed\"}\n");
    delay(200);
    bleSec.deleteAllBonds();
  } else if (cmd == "RESTART") {
    bleSend("{\"t\":\"msg\",\"msg\":\"restarting\"}\n");
    delay(500);
    ESP.restart();
  } else {
    bleSend(errJson("unknown command"));
  }
}

// ======================================================================
//  Bluetooth setup
// ======================================================================
void startBle() {
  BTStatus st = BLE.begin(cfg.name);
  if (!st) {
    Serial.printf("BLE init failed: %s\n", st.toString());
    return;
  }
  BLE.setPower(cfg.btx);
  BLE.setMTU(247);

  // Passkey pairing: the phone has to type the key (default 8989)
  bleSec = BLE.getSecurity();
  bleSec.setStaticPassKey(cfg.key);
  bleSec.setIOCapability(BLEIOCapability::DisplayOnly);
  bleSec.setAuthenticationMode(true, true, true);   // bond, MITM, secure connections
  bleSec.onAuthenticationComplete([](const BLEConnInfo &conn, bool ok) {
    Serial.printf("Pairing %s\n", ok ? "OK" : "FAILED");
  });

  bleServer = BLE.createServer();
  bleServer.onConnect([](BLEServer &s, const BLEConnInfo &conn) {
    connHandle = conn.getHandle();
    connMtu = conn.getMTU();
    Serial.println("Phone connected");
  });
  bleServer.onDisconnect([](BLEServer &s, const BLEConnInfo &conn, uint8_t reason) {
    connHandle = 0xFFFF;
    connMtu = 23;
    Serial.printf("Phone disconnected (0x%02X)\n", reason);
  });
  bleServer.onMtuChanged([](BLEServer &s, const BLEConnInfo &conn, uint16_t mtu) {
    connMtu = mtu;
  });
  bleServer.advertiseOnDisconnect(true);

  BLEService svc = bleServer.createService(SVC_UUID);
  BLECharacteristic rxChr = svc.createCharacteristic(
      RX_UUID, BLEProperty::Write | BLEProperty::WriteNR, BLEPermission::WriteAuthenticated);
  txChr = svc.createCharacteristic(
      TX_UUID, BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadAuthenticated);
  txChr.setValue("C3");

  rxChr.onWrite([](BLECharacteristic &chr, const BLEConnInfo &conn) {
    Cmd c;
    String v = chr.getStringValue();
    strncpy(c.text, v.c_str(), sizeof(c.text) - 1);
    c.text[sizeof(c.text) - 1] = 0;
    xQueueSend(cmdQueue, &c, 0);
  });

  bleServer.start();

  BLEAdvertising adv = BLE.getAdvertising();
  adv.addServiceUUID(SVC_UUID);
  adv.setScanResponse(true);
  adv.setName(cfg.name);
  adv.start();
  Serial.printf("Bluetooth ready: %s  (passkey %06lu)\n", cfg.name.c_str(), (unsigned long)cfg.key);
}

// ======================================================================
//  Tiny web page (no JavaScript)
// ======================================================================
String pageHead(const char *title, int refresh) {
  String h = F("<!DOCTYPE html><html><head><meta name=viewport content='width=device-width'>");
  if (refresh) h += "<meta http-equiv=refresh content=" + String(refresh) + ">";
  h += F("<style>body{font-family:sans-serif;margin:8px}td{padding:2px 8px}</style></head><body>"
         "<a href=/>Home</a> | <a href=/wscan>WiFi scan</a> | <a href=/cfg>Settings</a><h3>");
  h += title;
  return h + "</h3>";
}

String row(const String &a, const String &b) { return "<tr><td>" + a + "</td><td><b>" + b + "</b></td></tr>"; }

void webHome() {
  String h = pageHead("C3 Control", 2);
  h += F("<b>Phones on hotspot (RSSI dBm)</b><br>");
  h += apClientsJson();
  h += F("<table>");
  h += row("WiFi TX", String(WiFi.getTxPower() / 4.0, 1) + " dBm");
  h += row("WiFi mode", cfg.wmode == 0 ? "802.11b" : cfg.wmode == 1 ? "802.11b/g" : "802.11b/g/n");
  h += row("Channel", String(cfg.ch));
  h += row("BLE name", htmlEsc(cfg.name));
  h += row("BLE TX", String(BLE.getPower()) + " dBm");
  h += row("BLE phone", connHandle != 0xFFFF ? "connected" : "-");
  h += row("Temp", String(temperatureRead(), 1) + " C");
  h += row("Free RAM", String(ESP.getFreeHeap() / 1024) + " KB");
  h += row("Uptime", String(millis() / 1000) + " s");
  h += F("</table></body></html>");
  web.send(200, "text/html", h);
}

void webScan() {
  String h = pageHead("WiFi networks", 0);
  int n = WiFi.scanNetworks();
  h += F("<table><tr><td>SSID</td><td>RSSI</td><td>Ch</td></tr>");
  for (int i = 0; i < n; i++) {
    h += "<tr><td>" + htmlEsc(WiFi.SSID(i)) + "</td><td>" + String(WiFi.RSSI(i)) + "</td><td>" + String(WiFi.channel(i)) + "</td></tr>";
  }
  WiFi.scanDelete();
  web.send(200, "text/html", h + "</table></body></html>");
}

void webCfg() {
  String h = pageHead("Settings", 0);
  h += F("<form action=/set><table>");
  h += "<tr><td>WiFi TX dBm (2-20)</td><td><input name=wtx size=4 value=" + String(cfg.wtx, 1) + "></td></tr>";
  h += "<tr><td>WiFi mode 0=b 1=bg 2=bgn</td><td><input name=wmode size=2 value=" + String(cfg.wmode) + "></td></tr>";
  h += "<tr><td>Channel (1-13)</td><td><input name=ch size=2 value=" + String(cfg.ch) + "></td></tr>";
  h += "<tr><td>BLE TX dBm (-12..9)</td><td><input name=btx size=3 value=" + String(cfg.btx) + "></td></tr>";
  h += F("</table><br><input type=submit value=Save></form><p>Changing mode or channel restarts the hotspot - rejoin it.</p></body></html>");
  web.send(200, "text/html", h);
}

void webSet() {
  String err;
  // Order matters: TX/BLE first (live), then settings that restart Wi-Fi
  const char *keys[] = {"wtx", "btx", "wmode", "ch"};
  for (const char *k : keys) {
    if (!web.hasArg(k)) continue;
    String v = web.arg(k);
    bool same = (String(k) == "wmode" && v.toInt() == cfg.wmode) || (String(k) == "ch" && v.toInt() == cfg.ch);
    if (same) continue;
    String e = applySetting(k, v);
    if (e.length()) err += e + "<br>";
  }
  if (err.length()) {
    web.send(200, "text/html", pageHead("Error", 0) + err + "</body></html>");
    return;
  }
  web.sendHeader("Location", "/");
  web.send(303);
}

// ======================================================================
void setup() {
  Serial.begin(115200);
  delay(500);
  cmdQueue = xQueueCreate(6, sizeof(Cmd));
  loadSettings();
  startWifi();
  startBle();

  web.on("/", webHome);
  web.on("/wscan", webScan);
  web.on("/cfg", webCfg);
  web.on("/set", webSet);
  web.begin();
  Serial.printf("Hotspot %s  ->  http://192.168.4.1\n", cfg.ssid.c_str());
}

void loop() {
  Cmd c;
  if (xQueueReceive(cmdQueue, &c, 0) == pdTRUE) handleCommand(String(c.text));
  web.handleClient();
  delay(2);
}
