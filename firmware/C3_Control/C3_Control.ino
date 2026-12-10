/*
 * C3 Control v2 - ESP32-C3 SuperMini firmware
 * --------------------------------------------
 * Phone  <-- Bluetooth (passkey 8989) or Wi-Fi TCP -->  this ESP32
 * ESP32  <-- Wi-Fi (near) or ESP-NOW (far) -->           other ESP32s
 *
 * Every board needs its own DEVICE_ID (1..200). Set it below before upload,
 * or later from the app (SET id N, then RESTART).
 *
 * Arduino IDE:
 *   Board package : esp32 by Espressif, version 4.0 or newer
 *   Board         : MakerGO ESP32 C3 SuperMini
 *   USB CDC On Boot: Enabled
 *   Partition     : Huge APP (3MB No OTA/1MB SPIFFS)
 *
 * All boards that should talk must use the same Wi-Fi channel and hotspot password.
 *
 * Commands (Bluetooth write, or a line over TCP port 8989). Replies are JSON lines.
 *   GET                 -> status
 *   MSG <id> <text>     -> send chat text to board <id> (0 = all boards)
 *   SET <key> <value>   -> wifi 0|1, wtx 2..20, wmode 0|1|2, ch 1..13, ssid, pass,
 *                          btx -12..9, name, key 0..999999, phy 1|2|3, id 1..200
 *   SCAN | UNPAIR | RESTART
 */

#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <esp_wifi.h>
#include <esp_now.h>
#include <BLE.h>

// ===== Change this for each board before uploading =====
#define DEVICE_ID 1
// ========================================================

#define FW_VERSION "2.0"
#define LINK_PORT 4210      // UDP between boards (near Wi-Fi link)
#define APP_PORT 8989       // TCP for the phone app over Wi-Fi
#define NEAR_RSSI -65       // join the other board's Wi-Fi when stronger than this
#define FAR_RSSI -80        // leave it again when weaker than this
#define PEER_TIMEOUT 6000   // ms without hello -> peer link lost

static const BLEUUID SVC_UUID("c3c30001-8989-4c3c-a000-00000000c3c3");
static const BLEUUID RX_UUID("c3c30002-8989-4c3c-a000-00000000c3c3");
static const BLEUUID TX_UUID("c3c30003-8989-4c3c-a000-00000000c3c3");
static const uint8_t BCAST[6] = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};

Preferences prefs;
WebServer web(80);
WiFiServer tcpSrv(APP_PORT);
WiFiClient tcpCli;
WiFiUDP udp;
String tcpLine;

// ---------- settings ----------
struct Settings {
  int id;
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

// ---------- peers (other boards) ----------
struct Peer {
  int id = 0;
  uint32_t lastSeen = 0;   // any hello
  int rssi = 0;            // ESP-NOW signal
  String ssid;
  IPAddress ip;
  uint32_t udpSeen = 0;    // hello over Wi-Fi link
  String via = "lost";     // last reported link type
};
#define MAX_PEERS 8
Peer peers[MAX_PEERS];

// ---------- messages ----------
uint16_t msgCounter = 0;
struct Pending { uint16_t mid; int dst; uint32_t t; };
Pending pending[8];
int pendingPos = 0;
uint32_t seenMsg[16];
int seenPos = 0;

int nearTarget = 0;          // board whose Wi-Fi we joined (or try to)
uint32_t nearAttempt = 0;
uint32_t lastHello = 0;

// ---------- radio packets from callbacks ----------
struct Pkt { char d[251]; int16_t len; int8_t rssi; };
QueueHandle_t pktQueue;

// ---------- BLE ----------
BLEServer bleServer;
BLECharacteristic txChr;
BLESecurity bleSec;
volatile uint16_t connHandle = 0xFFFF;
volatile uint16_t connMtu = 23;
QueueHandle_t cmdQueue;
struct Cmd { char text[200]; };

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

// split "a|b|c|rest" into at most n parts (last part keeps any '|')
int splitBar(const String &s, String *out, int n) {
  int cnt = 0, start = 0;
  while (cnt < n - 1) {
    int p = s.indexOf('|', start);
    if (p < 0) break;
    out[cnt++] = s.substring(start, p);
    start = p + 1;
  }
  out[cnt++] = s.substring(start);
  return cnt;
}

IPAddress apIP() { return IPAddress(192, 168, 10 + (cfg.id % 200), 1); }

void loadSettings() {
  prefs.begin("c3", false);
  cfg.id     = prefs.getInt("id", DEVICE_ID);
  cfg.wifiOn = prefs.getBool("wifi", true);
  cfg.wtx    = prefs.getFloat("wtx", 8.5);
  cfg.wmode  = prefs.getInt("wmode", 2);
  cfg.ch     = prefs.getInt("ch", 6);
  cfg.ssid   = prefs.getString("ssid", "");
  cfg.pass   = prefs.getString("pass", "12345678");
  cfg.btx    = prefs.getInt("btx", 9);
  cfg.name   = prefs.getString("name", "");
  cfg.key    = prefs.getUInt("key", 8989);
  if (cfg.ssid.length() == 0) cfg.ssid = "C3-" + String(cfg.id);
  if (cfg.name.length() == 0) cfg.name = "C3-" + String(cfg.id);
}

// ======================================================================
//  Output to the phone (Bluetooth + Wi-Fi TCP)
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
    delay(8);
  }
}

void out(const String &msg) {
  bleSend(msg);
  if (tcpCli && tcpCli.connected()) tcpCli.print(msg);
}

String errJson(const String &e) { return "{\"t\":\"err\",\"msg\":\"" + jsonEsc(e) + "\"}\n"; }

// ======================================================================
//  Peers
// ======================================================================
Peer *findPeer(int id, bool create) {
  for (auto &p : peers) if (p.id == id) return &p;
  if (!create) return nullptr;
  Peer *oldest = &peers[0];
  for (auto &p : peers) {
    if (p.id == 0) { p = Peer(); p.id = id; return &p; }
    if (p.lastSeen < oldest->lastSeen) oldest = &p;
  }
  *oldest = Peer();
  oldest->id = id;
  return oldest;
}

bool wifiLinkUp(const Peer &p) { return p.udpSeen && millis() - p.udpSeen < PEER_TIMEOUT && p.ip != IPAddress(); }

String peerVia(const Peer &p) {
  if (wifiLinkUp(p)) return "wifi";
  if (p.lastSeen && millis() - p.lastSeen < PEER_TIMEOUT) return "espnow";
  return "lost";
}

int peerRssi(const Peer &p) {
  if (wifiLinkUp(p) && nearTarget == p.id && WiFi.isConnected()) return WiFi.RSSI();
  return p.rssi;
}

String peersJson() {
  String j = "[";
  bool first = true;
  for (auto &p : peers) {
    if (!p.id) continue;
    if (!first) j += ",";
    first = false;
    j += "{\"id\":" + String(p.id) + ",\"via\":\"" + peerVia(p) + "\",\"rssi\":" + String(peerRssi(p)) +
         ",\"age\":" + String((millis() - p.lastSeen) / 1000) + "}";
  }
  return j + "]";
}

// Send a raw link packet to a board. Returns the path used.
String sendPeer(int dst, const String &payload) {
  if (!cfg.wifiOn) return "off";
  if (dst != 0) {
    Peer *p = findPeer(dst, false);
    if (p && wifiLinkUp(*p)) {
      udp.beginPacket(p->ip, LINK_PORT);
      udp.print(payload);
      if (udp.endPacket()) return "wifi";
    }
  }
  int len = payload.length();
  if (len > 250) len = 250;
  esp_now_send(BCAST, (const uint8_t *)payload.c_str(), len);
  return "espnow";
}

// ======================================================================
//  Incoming link packets
// ======================================================================
bool alreadySeen(int src, uint16_t mid) {
  uint32_t key = ((uint32_t)src << 16) | mid;
  for (uint32_t k : seenMsg) if (k == key) return true;
  seenMsg[seenPos] = key;
  seenPos = (seenPos + 1) % 16;
  return false;
}

void processPkt(const String &s, const char *via, int rssi, IPAddress from) {
  String f[5];
  int n = splitBar(s, f, 5);
  if (n < 2) return;
  int src = f[1].toInt();
  if (src <= 0 || src == cfg.id) return;
  Peer *p = findPeer(src, true);
  p->lastSeen = millis();
  bool isWifi = strcmp(via, "wifi") == 0;
  if (isWifi) { p->ip = from; p->udpSeen = millis(); }
  else p->rssi = rssi;
  if (isWifi && nearTarget == src && WiFi.isConnected()) rssi = WiFi.RSSI();

  if (f[0] == "H") {                       // H|src|ssid
    if (n >= 3) p->ssid = f[2];
  } else if (f[0] == "M" && n == 5) {      // M|src|dst|mid|text
    int dst = f[2].toInt();
    uint16_t mid = f[3].toInt();
    if (dst != 0 && dst != cfg.id) return;
    if (alreadySeen(src, mid)) return;
    out("{\"t\":\"chat\",\"from\":" + String(src) + ",\"to\":" + String(dst) + ",\"mid\":" + String(mid) +
        ",\"text\":\"" + jsonEsc(f[4]) + "\",\"via\":\"" + via + "\",\"rssi\":" + String(rssi) + "}\n");
    String ackVia = sendPeer(src, "A|" + String(cfg.id) + "|" + String(src) + "|" + String(mid));
    (void)ackVia;
  } else if (f[0] == "A" && n >= 4) {      // A|src|dst|mid
    if (f[2].toInt() != cfg.id) return;
    uint16_t mid = f[3].toInt();
    long ms = -1;
    for (auto &q : pending) if (q.mid == mid && q.t) { ms = millis() - q.t; q.t = 0; }
    out("{\"t\":\"ack\",\"mid\":" + String(mid) + ",\"from\":" + String(src) + ",\"via\":\"" + via +
        "\",\"rssi\":" + String(rssi) + ",\"ms\":" + String(ms) + "}\n");
  }
}

void onEspNowRecv(const esp_now_recv_info_t *info, const uint8_t *data, int len) {
  Pkt k;
  if (len > 250) len = 250;
  memcpy(k.d, data, len);
  k.d[len] = 0;
  k.len = len;
  k.rssi = (info && info->rx_ctrl) ? info->rx_ctrl->rssi : 0;
  xQueueSend(pktQueue, &k, 0);
}

// ======================================================================
//  Link upkeep: hello, near/far switching, link change events
// ======================================================================
void linkTask() {
  if (!cfg.wifiOn) return;
  uint32_t now = millis();
  if (now - lastHello < 2000) return;
  lastHello = now;

  String hello = "H|" + String(cfg.id) + "|" + cfg.ssid;
  esp_now_send(BCAST, (const uint8_t *)hello.c_str(), hello.length());

  // Wi-Fi link: STA side knows the other board as its gateway
  if (nearTarget && WiFi.isConnected()) {
    Peer *p = findPeer(nearTarget, true);
    p->ip = WiFi.gatewayIP();
  }
  for (auto &p : peers) {
    if (p.id && p.ip != IPAddress() && (WiFi.isConnected() || WiFi.softAPgetStationNum() > 0)) {
      udp.beginPacket(p.ip, LINK_PORT);
      udp.print(hello);
      udp.endPacket();
    }
  }

  // Near/far: the board with the higher ID joins the lower ID's hotspot
  if (WiFi.isConnected()) {
    if (WiFi.RSSI() < FAR_RSSI) {
      Serial.println("Peer too far -> back to ESP-NOW");
      WiFi.disconnect();
      Peer *p = findPeer(nearTarget, false);
      if (p) p->udpSeen = 0;
      nearTarget = 0;
    }
  } else {
    if (nearTarget && now - nearAttempt > 12000) {   // attempt timed out
      WiFi.disconnect();
      nearTarget = 0;
    }
    if (!nearTarget && now - nearAttempt > 20000) {
      for (auto &p : peers) {
        if (p.id && p.id < cfg.id && p.ssid.length() && now - p.lastSeen < PEER_TIMEOUT && p.rssi > NEAR_RSSI) {
          Serial.printf("Peer %d is near (%d dBm) -> joining %s\n", p.id, p.rssi, p.ssid.c_str());
          nearTarget = p.id;
          nearAttempt = now;
          WiFi.begin(p.ssid.c_str(), cfg.pass.length() >= 8 ? cfg.pass.c_str() : nullptr);
          break;
        }
      }
    }
  }

  // Tell the phone when a board's link changes
  for (auto &p : peers) {
    if (!p.id) continue;
    String v = peerVia(p);
    if (v != p.via) {
      p.via = v;
      out("{\"t\":\"link\",\"peer\":" + String(p.id) + ",\"via\":\"" + v + "\",\"rssi\":" + String(peerRssi(p)) + "}\n");
    }
  }
}

// ======================================================================
//  Wi-Fi
// ======================================================================
void applyWifiTx() {
  if (cfg.wifiOn) WiFi.setTxPower((wifi_power_t)(int)(cfg.wtx * 4));
}

void startWifi() {
  esp_now_deinit();
  if (tcpCli) tcpCli.stop();
  udp.stop();
  WiFi.softAPdisconnect(true);
  WiFi.disconnect();
  WiFi.mode(WIFI_OFF);
  nearTarget = 0;
  delay(100);
  if (!cfg.wifiOn) return;

  WiFi.mode(WIFI_AP_STA);
  WiFi.setAutoReconnect(false);
  const char *pw = cfg.pass.length() >= 8 ? cfg.pass.c_str() : nullptr;
  WiFi.softAP(cfg.ssid.c_str(), pw, cfg.ch);
  WiFi.softAPConfig(apIP(), apIP(), IPAddress(255, 255, 255, 0));
  uint8_t p = cfg.wmode == 0 ? WIFI_PROTOCOL_11B
            : cfg.wmode == 1 ? (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G)
                             : (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N);
  esp_wifi_set_protocol(WIFI_IF_AP, p);
  esp_wifi_set_protocol(WIFI_IF_STA, p);
  applyWifiTx();

  if (esp_now_init() == ESP_OK) {
    esp_now_register_recv_cb(onEspNowRecv);
    esp_now_peer_info_t peer = {};
    memcpy(peer.peer_addr, BCAST, 6);
    peer.channel = 0;
    peer.ifidx = WIFI_IF_STA;
    peer.encrypt = false;
    esp_now_add_peer(&peer);
  } else {
    Serial.println("ESP-NOW init failed");
  }
  udp.begin(LINK_PORT);
  tcpSrv.end();
  tcpSrv.begin();
  tcpSrv.setNoDelay(true);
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
    j += "{\"s\":\"" + jsonEsc(WiFi.SSID(i)) + "\",\"r\":" + String(WiFi.RSSI(i)) + ",\"c\":" + String(WiFi.channel(i)) + "}";
  }
  WiFi.scanDelete();
  return j + "]}\n";
}

// ======================================================================
//  Status
// ======================================================================
String statusJson() {
  String j = "{\"t\":\"st\",\"fw\":\"" FW_VERSION "\"";
  j += ",\"id\":" + String(cfg.id);
  j += ",\"wifi\":" + String(cfg.wifiOn ? 1 : 0);
  j += ",\"ssid\":\"" + jsonEsc(cfg.ssid) + "\"";
  j += ",\"ip\":\"" + apIP().toString() + "\"";
  j += ",\"open\":" + String(cfg.pass.length() >= 8 ? 0 : 1);
  j += ",\"ch\":" + String(cfg.ch);
  j += ",\"wtx\":" + String(cfg.wifiOn ? WiFi.getTxPower() / 4.0 : cfg.wtx, 2);
  j += ",\"wmode\":" + String(cfg.wmode);
  j += ",\"cl\":" + apClientsJson();
  j += ",\"near\":" + String(WiFi.isConnected() ? nearTarget : 0);
  j += ",\"peers\":" + peersJson();
  j += ",\"btx\":" + String(BLE.getPower());
  j += ",\"name\":\"" + jsonEsc(cfg.name) + "\"";
  j += ",\"key\":" + String(cfg.key);
  j += ",\"mtu\":" + String(connMtu);
  j += ",\"ble\":" + String(connHandle != 0xFFFF ? 1 : 0);
  j += ",\"tcp\":" + String(tcpCli && tcpCli.connected() ? 1 : 0);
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
  return j + "}\n";
}

// ======================================================================
//  Settings change (Bluetooth, TCP and web page)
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
    prefs.putString("name", val);
  } else if (key == "key") {
    long v = val.toInt();
    if (v < 0 || v > 999999) return "key must be 0..999999";
    cfg.key = v;
    prefs.putUInt("key", v);
    bleSec.setStaticPassKey(v);
  } else if (key == "phy") {
    int v = val.toInt();
    if (v < 1 || v > 3) return "phy must be 1..3";
    if (connHandle == 0xFFFF) return "not connected by Bluetooth";
    BTStatus s = bleServer.setPhy(connHandle, (BLEPhy)v, (BLEPhy)v);
    if (!s) return String("phy failed: ") + s.toString();
  } else if (key == "id") {
    int v = val.toInt();
    if (v < 1 || v > 200) return "id must be 1..200";
    prefs.putInt("id", v);
    // hotspot and Bluetooth names follow the new ID unless you set your own
    if (cfg.ssid == "C3-" + String(cfg.id)) prefs.remove("ssid");
    if (cfg.name == "C3-" + String(cfg.id)) prefs.remove("name");
    return "id saved - send RESTART to use it";
  } else {
    return "unknown key " + key;
  }
  return "";
}

// ======================================================================
//  Commands from the phone (run in loop())
// ======================================================================
void handleCommand(String line) {
  line.trim();
  if (!line.length()) return;
  String cmd = line, rest = "";
  int sp = line.indexOf(' ');
  if (sp > 0) { cmd = line.substring(0, sp); rest = line.substring(sp + 1); }
  cmd.toUpperCase();

  if (cmd == "GET") {
    out(statusJson());
  } else if (cmd == "MSG") {
    int sp2 = rest.indexOf(' ');
    if (sp2 < 0) { out(errJson("use: MSG id text")); return; }
    int dst = rest.substring(0, sp2).toInt();
    String text = rest.substring(sp2 + 1);
    if (text.length() > 180) text = text.substring(0, 180);
    uint16_t mid = ++msgCounter;
    String via = sendPeer(dst, "M|" + String(cfg.id) + "|" + String(dst) + "|" + String(mid) + "|" + text);
    pending[pendingPos] = {mid, dst, millis()};
    pendingPos = (pendingPos + 1) % 8;
    out("{\"t\":\"sent\",\"mid\":" + String(mid) + ",\"to\":" + String(dst) + ",\"via\":\"" + via + "\"}\n");
  } else if (cmd == "SET") {
    int sp2 = rest.indexOf(' ');
    if (sp2 < 0) { out(errJson("use: SET key value")); return; }
    String err = applySetting(rest.substring(0, sp2), rest.substring(sp2 + 1));
    if (err.length()) out(errJson(err));
    delay(200);
    out(statusJson());
  } else if (cmd == "SCAN") {
    out(wifiScanJson());
  } else if (cmd == "UNPAIR") {
    out("{\"t\":\"msg\",\"msg\":\"all pairings removed\"}\n");
    delay(200);
    bleSec.deleteAllBonds();
  } else if (cmd == "RESTART") {
    out("{\"t\":\"msg\",\"msg\":\"restarting\"}\n");
    delay(500);
    ESP.restart();
  } else {
    out(errJson("unknown command"));
  }
}

// ======================================================================
//  Bluetooth
// ======================================================================
void startBle() {
  BTStatus st = BLE.begin(cfg.name);
  if (!st) {
    Serial.printf("BLE init failed: %s\n", st.toString());
    return;
  }
  BLE.setPower(cfg.btx);
  BLE.setMTU(247);

  bleSec = BLE.getSecurity();
  bleSec.setStaticPassKey(cfg.key);
  bleSec.setIOCapability(BLEIOCapability::DisplayOnly);
  bleSec.setAuthenticationMode(true, true, true);

  bleServer = BLE.createServer();
  bleServer.onConnect([](BLEServer &s, const BLEConnInfo &conn) {
    connHandle = conn.getHandle();
    connMtu = conn.getMTU();
  });
  bleServer.onDisconnect([](BLEServer &s, const BLEConnInfo &conn, uint8_t reason) {
    connHandle = 0xFFFF;
    connMtu = 23;
  });
  bleServer.onMtuChanged([](BLEServer &s, const BLEConnInfo &conn, uint16_t mtu) { connMtu = mtu; });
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
}

// ======================================================================
//  Tiny web page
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
  String h = pageHead(("C3 board #" + String(cfg.id)).c_str(), 2);
  h += F("<table>");
  h += row("Phones on hotspot (dBm)", apClientsJson());
  h += row("WiFi TX", String(WiFi.getTxPower() / 4.0, 1) + " dBm");
  h += row("Channel", String(cfg.ch));
  h += row("BLE TX", String(BLE.getPower()) + " dBm");
  h += row("BLE phone", connHandle != 0xFFFF ? "connected" : "-");
  h += F("</table><br><b>Other boards</b><table>");
  for (auto &p : peers) {
    if (!p.id) continue;
    h += row("#" + String(p.id), peerVia(p) + " " + String(peerRssi(p)) + " dBm");
  }
  h += F("</table><br><table>");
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
  pktQueue = xQueueCreate(10, sizeof(Pkt));
  loadSettings();
  startWifi();
  startBle();

  web.on("/", webHome);
  web.on("/wscan", webScan);
  web.on("/cfg", webCfg);
  web.on("/set", webSet);
  web.begin();
  Serial.printf("Board #%d  hotspot %s  http://%s  BLE %s (passkey %06lu)\n", cfg.id, cfg.ssid.c_str(),
                apIP().toString().c_str(), cfg.name.c_str(), (unsigned long)cfg.key);
}

void loop() {
  // phone commands over Bluetooth
  Cmd c;
  if (xQueueReceive(cmdQueue, &c, 0) == pdTRUE) handleCommand(String(c.text));

  // phone commands over Wi-Fi (TCP, one line per command)
  if (cfg.wifiOn) {
    if (!tcpCli || !tcpCli.connected()) {
      WiFiClient n = tcpSrv.accept();
      if (n) { tcpCli = n; tcpCli.setNoDelay(true); tcpLine = ""; }
    }
    while (tcpCli && tcpCli.connected() && tcpCli.available()) {
      char ch = tcpCli.read();
      if (ch == '\n') { handleCommand(tcpLine); tcpLine = ""; }
      else if (tcpLine.length() < 200) tcpLine += ch;
    }

    // other boards: ESP-NOW (from callback) and near Wi-Fi (UDP)
    Pkt k;
    while (xQueueReceive(pktQueue, &k, 0) == pdTRUE) processPkt(String(k.d), "espnow", k.rssi, IPAddress());
    int n = udp.parsePacket();
    while (n > 0) {
      char buf[251];
      int len = udp.read((uint8_t *)buf, 250);
      if (len > 0) {
        buf[len] = 0;
        processPkt(String(buf), "wifi", 0, udp.remoteIP());
      }
      n = udp.parsePacket();
    }
    linkTask();
  }

  web.handleClient();
  delay(2);
}
