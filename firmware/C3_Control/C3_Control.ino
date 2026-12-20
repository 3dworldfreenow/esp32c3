/*
 * C3 Control v3 - private peer-to-peer network for ESP32-C3 SuperMini boards
 * ---------------------------------------------------------------------------
 *  Phones  <-- Bluetooth (passkey) / Wi-Fi TCP (network key) -->  board
 *  Board   <-- ESP-NOW (far) / Wi-Fi UDP (near), relayed up to 3 hops -->  other boards
 *
 *  - Board ID comes from the chip's MAC (e.g. 2C41) - same firmware for every board
 *  - All board-to-board packets are encrypted (ChaCha20) and signed (SipHash)
 *    with the NETWORK KEY. Boards with another key are ignored.
 *  - Up to 4 Bluetooth phones + 6 Wi-Fi app connections per board
 *  - Remote status / settings of other boards (needs that board's passkey)
 *  - Packet monitor for the app
 *
 * Arduino IDE: esp32 core 3.3 or 4.x, board "MakerGO ESP32 C3 SuperMini",
 *              USB CDC On Boot: Enabled, Partition: Minimal SPIFFS (1.9MB APP with OTA)
 *
 * Phone commands (Bluetooth write or TCP line on port 8989), replies are JSON lines:
 *   AUTH <netkey>                  (Wi-Fi only, first line)
 *   NAME <your name>               MON 0|1 (packet monitor)
 *   GET                            status of this board
 *   MSG <id|0> <text>              chat (0 = everyone)
 *   RCMD <id> <passkey> <command>  run GET / SET k v / RESTART on another board
 *   SET <key> <value>              wifi wtx wmode ch ssid pass btx blelr name nick key netkey id web
 *                                  link 0 auto|1 BT long range|2 ESP-NOW|3 ESP-NOW LR   lrtx -12..20
 *   FILE <id|0> <fid> <i> <n> <data>   photo / voice / video in chunks (i=0: "type;name;bytes")
 *   RADAR on <id,id,..> <rate> | RADAR off | RADAR state     Wi-Fi radar (CSI motion sensing)
 *   SCAN  UNPAIR  RESTART
 *   NET on <ssidhex> <passhex> | NET off | NET state   this board joins a router and shares the internet
 *   WEB <rid> <auto|en|lr|bt> <url>   fetch a web page through the board that has internet
 *   WEBRE <rid> <i,i,..>              ask again for lost parts
 *   NET srv <url> <key>               online server: the internet board reports there and runs its commands
 *   RADAR keep <ids> <rate> | RADAR off   radar that stays on by itself (online radar: summaries go to the server)
 *   LIVE                              report to the server every 5 s for 3 minutes (someone is watching online)
 *   OTAURL <url> [spread]             download firmware from the internet and install it (then update the others)
 */

#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <esp_wifi.h>
#include <esp_now.h>
#include <esp_arduino_version.h>
#include <Update.h>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>
#include <base64.h>
#include <esp_netif.h>
#include <vector>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#if ESP_ARDUINO_VERSION_MAJOR >= 4
#define C3_BLE4 1
#include "host/ble_gap.h"   // ble_gap_ext_adv_active()
#include <BLE.h>            // Arduino core 4.x Bluetooth library
#else
#define C3_BLE4 0
#include <BLEDevice.h>      // Arduino core 3.x Bluetooth library
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLESecurity.h>
#include <BLE2902.h>
#endif
// ======================================================================
//  Built-in crypto (ChaCha20 + SipHash) - was c3crypto.h
// ======================================================================
// c3crypto.h - small, dependency-free crypto for board-to-board frames
//   ChaCha20 (RFC 8439) for encryption, SipHash-2-4 (64-bit) for the signature.
//   Frame: 'C' '3' 0x01 | nonce[12] | ciphertext | tag[8]
#include <stdint.h>
#include <string.h>
#include <stddef.h>

namespace c3 {

static inline uint32_t rotl32(uint32_t v, int c) { return (v << c) | (v >> (32 - c)); }
static inline uint64_t rotl64(uint64_t v, int c) { return (v << c) | (v >> (64 - c)); }
static inline uint32_t le32(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static inline uint64_t le64(const uint8_t *p) { return (uint64_t)le32(p) | ((uint64_t)le32(p + 4) << 32); }

#define C3_QR(a, b, c, d) \
  a += b; d ^= a; d = rotl32(d, 16); \
  c += d; b ^= c; b = rotl32(b, 12); \
  a += b; d ^= a; d = rotl32(d, 8);  \
  c += d; b ^= c; b = rotl32(b, 7);

inline void chachaBlock(const uint8_t key[32], uint32_t counter, const uint8_t nonce[12], uint8_t out[64]) {
  uint32_t s[16] = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};
  for (int i = 0; i < 8; i++) s[4 + i] = le32(key + 4 * i);
  s[12] = counter;
  for (int i = 0; i < 3; i++) s[13 + i] = le32(nonce + 4 * i);
  uint32_t x[16];
  memcpy(x, s, sizeof(x));
  for (int i = 0; i < 10; i++) {
    C3_QR(x[0], x[4], x[8], x[12]) C3_QR(x[1], x[5], x[9], x[13])
    C3_QR(x[2], x[6], x[10], x[14]) C3_QR(x[3], x[7], x[11], x[15])
    C3_QR(x[0], x[5], x[10], x[15]) C3_QR(x[1], x[6], x[11], x[12])
    C3_QR(x[2], x[7], x[8], x[13]) C3_QR(x[3], x[4], x[9], x[14])
  }
  for (int i = 0; i < 16; i++) {
    uint32_t v = x[i] + s[i];
    out[4 * i] = v; out[4 * i + 1] = v >> 8; out[4 * i + 2] = v >> 16; out[4 * i + 3] = v >> 24;
  }
}

// XOR data with the ChaCha20 key stream (encrypt == decrypt)
inline void chacha20(const uint8_t key[32], const uint8_t nonce[12], uint32_t counter, uint8_t *data, size_t len) {
  uint8_t ks[64];
  while (len) {
    chachaBlock(key, counter++, nonce, ks);
    size_t n = len < 64 ? len : 64;
    for (size_t i = 0; i < n; i++) data[i] ^= ks[i];
    data += n;
    len -= n;
  }
}

#define C3_SR \
  v0 += v1; v1 = rotl64(v1, 13); v1 ^= v0; v0 = rotl64(v0, 32); \
  v2 += v3; v3 = rotl64(v3, 16); v3 ^= v2;                       \
  v0 += v3; v3 = rotl64(v3, 21); v3 ^= v0;                       \
  v2 += v1; v1 = rotl64(v1, 17); v1 ^= v2; v2 = rotl64(v2, 32);

inline uint64_t siphash(const uint8_t key[16], const uint8_t *in, size_t len) {
  uint64_t k0 = le64(key), k1 = le64(key + 8);
  uint64_t v0 = 0x736f6d6570736575ULL ^ k0, v1 = 0x646f72616e646f6dULL ^ k1;
  uint64_t v2 = 0x6c7967656e657261ULL ^ k0, v3 = 0x7465646279746573ULL ^ k1;
  uint64_t b = ((uint64_t)len) << 56;
  size_t full = len & ~(size_t)7;
  for (size_t i = 0; i < full; i += 8) {
    uint64_t m = le64(in + i);
    v3 ^= m; C3_SR C3_SR v0 ^= m;
  }
  for (size_t i = full; i < len; i++) b |= ((uint64_t)in[i]) << (8 * (i - full));
  v3 ^= b; C3_SR C3_SR v0 ^= b;
  v2 ^= 0xff;
  C3_SR C3_SR C3_SR C3_SR
  return v0 ^ v1 ^ v2 ^ v3;
}

struct Keys { uint8_t enc[32]; uint8_t mac[16]; };

// Derive both keys from the network key text
inline void deriveKeys(const char *netkey, Keys &k) {
  static const uint8_t kdf[16] = {'C', '3', '-', 'n', 'e', 't', '-', 'k', 'd', 'f', '-', 'v', '1', '.', '0', '!'};
  uint8_t buf[80];
  size_t n = strlen(netkey);
  if (n > 70) n = 70;
  memcpy(buf, netkey, n);
  uint8_t outb[48];
  for (int i = 0; i < 6; i++) {
    buf[n] = (uint8_t)i;
    uint64_t h = siphash(kdf, buf, n + 1);
    for (int j = 0; j < 8; j++) outb[i * 8 + j] = h >> (8 * j);
  }
  memcpy(k.enc, outb, 32);
  memcpy(k.mac, outb + 32, 16);
}

static const size_t OVERHEAD = 3 + 12 + 8;

// Build a frame. Returns frame length, or 0 if it does not fit.
inline size_t seal(const Keys &k, const uint8_t nonce[12], const uint8_t *plain, size_t len, uint8_t *out, size_t outMax) {
  if (len + OVERHEAD > outMax) return 0;
  out[0] = 'C'; out[1] = '3'; out[2] = 1;
  memcpy(out + 3, nonce, 12);
  memcpy(out + 15, plain, len);
  chacha20(k.enc, nonce, 1, out + 15, len);
  uint64_t t = siphash(k.mac, out, 15 + len);
  for (int j = 0; j < 8; j++) out[15 + len + j] = t >> (8 * j);
  return len + OVERHEAD;
}

// Check and decrypt a frame. Returns plaintext length, or -1 if it is not a valid frame.
inline int open(const Keys &k, const uint8_t *in, size_t len, uint8_t *plain, size_t plainMax) {
  if (len < OVERHEAD || in[0] != 'C' || in[1] != '3' || in[2] != 1) return -1;
  size_t n = len - OVERHEAD;
  if (n > plainMax) return -1;
  uint64_t t = siphash(k.mac, in, 15 + n);
  uint8_t diff = 0;
  for (int j = 0; j < 8; j++) diff |= in[15 + n + j] ^ (uint8_t)(t >> (8 * j));
  if (diff) return -1;
  memcpy(plain, in + 15, n);
  chacha20(k.enc, in + 3, 1, plain, n);
  return (int)n;
}

}  // namespace c3

#define FW_VERSION "3.33"
// Built-in defaults (the app can change all of them). A private build adds c3_private.h with
// C3_DEF_GW_SSID / C3_DEF_GW_PASS (router to share) and C3_DEF_SKEY (online server key).
#if __has_include("c3_private.h")
#include "c3_private.h"
#endif
#ifndef C3_DEF_SRV
#define C3_DEF_SRV "https://iot.opirsys.com"
#endif
#ifndef C3_DEF_SKEY
#define C3_DEF_SKEY ""
#endif
#ifndef C3_DEF_GW_SSID
#define C3_DEF_GW_SSID ""
#endif
#ifndef C3_DEF_GW_PASS
#define C3_DEF_GW_PASS ""
#endif
#define LINK_PORT 4210
#define APP_PORT 8989
#define NEAR_RSSI -65
#define FAR_RSSI -80
#define NEIGH_TIMEOUT 6000
#define PEER_TIMEOUT 45000
#define MAX_TTL 3
#define MAX_BLE 4
#define MAX_TCP 6
#define MAX_USERS 10
#define DEFAULT_NETKEY "c3-net-change-me"

#define SVC_UUID_STR "c3c30001-8989-4c3c-a000-00000000c3c3"
#define RX_UUID_STR "c3c30002-8989-4c3c-a000-00000000c3c3"   // phone writes commands
#define TX_UUID_STR "c3c30003-8989-4c3c-a000-00000000c3c3"   // board sends replies
static const uint8_t BCAST[6] = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};

Preferences prefs;
WebServer web(80);
WiFiServer tcpSrv(APP_PORT);
WiFiUDP udp;
bool wifiStarted = false, espNowStarted = false;
// Over-the-air update (from the app over Wi-Fi) and fast transfers: Bluetooth listening pauses meanwhile
int otaUser = -1;
size_t otaSize = 0, otaGot = 0, otaNext = 0;
uint8_t otaHash[32];
uint32_t otaLast = 0;
// small SHA-256 (checks the firmware image arrived exactly as downloaded)
struct Sha256 {
  uint32_t h[8]; uint8_t buf[64]; uint64_t len; size_t bl;
  static uint32_t ror(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }
  void init() {
    static const uint32_t iv[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    memcpy(h, iv, sizeof(h)); len = 0; bl = 0;
  }
  void block(const uint8_t *p) {
    static const uint32_t k[64] = {
      0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,
      0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
      0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,
      0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
      0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,
      0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2};
    uint32_t w[64];
    for (int i = 0; i < 16; i++) w[i] = (uint32_t)p[i*4] << 24 | (uint32_t)p[i*4+1] << 16 | (uint32_t)p[i*4+2] << 8 | p[i*4+3];
    for (int i = 16; i < 64; i++) {
      uint32_t s0 = ror(w[i-15], 7) ^ ror(w[i-15], 18) ^ (w[i-15] >> 3), s1 = ror(w[i-2], 17) ^ ror(w[i-2], 19) ^ (w[i-2] >> 10);
      w[i] = w[i-16] + s0 + w[i-7] + s1;
    }
    uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
    for (int i = 0; i < 64; i++) {
      uint32_t t1 = hh + (ror(e, 6) ^ ror(e, 11) ^ ror(e, 25)) + ((e & f) ^ (~e & g)) + k[i] + w[i];
      uint32_t t2 = (ror(a, 2) ^ ror(a, 13) ^ ror(a, 22)) + ((a & b) ^ (a & c) ^ (b & c));
      hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
  }
  void update(const uint8_t *p, size_t n) {
    len += n;
    while (n) {
      size_t m = min(n, (size_t)64 - bl);
      memcpy(buf + bl, p, m); bl += m; p += m; n -= m;
      if (bl == 64) { block(buf); bl = 0; }
    }
  }
  void finish(uint8_t out[32]) {
    uint64_t bits = len * 8;
    uint8_t pad = 0x80;
    update(&pad, 1);
    uint8_t z = 0;
    while (bl != 56) update(&z, 1);
    uint8_t L[8];
    for (int i = 0; i < 8; i++) L[i] = (uint8_t)(bits >> (56 - 8 * i));
    update(L, 8);
    for (int i = 0; i < 8; i++) { out[i*4] = h[i] >> 24; out[i*4+1] = h[i] >> 16; out[i*4+2] = h[i] >> 8; out[i*4+3] = h[i]; }
  }
};
Sha256 otaSha;
// "Update all boards": this board sends its own running firmware to the others over Wi-Fi
volatile bool spreadBusy = false;
portMUX_TYPE spreadMux = portMUX_INITIALIZER_UNLOCKED;
char spreadMsg[200];
volatile bool spreadNew = false;
String spreadTargets;
uint32_t radioBusyUntil = 0;   // millis: until then Bluetooth Long Range listening stays paused
#define radioBusy() (otaUser >= 0 || millis() < radioBusyUntil)   // a macro: a function here would confuse the Arduino prototype generator
// Board location: from the connected phone's GPS (LOC) or saved once for a fixed board (SET loc)
float myLat = 0, myLon = 0;
bool locFixed = false;
bool gwOn = false;           // internet gateway: this board joins a router and shares it
String gwSsid, gwPass;
bool gwOnline = false, gwChecking = false, gwChecked = false, naptOn = false;
String gwErr;
String srvUrl, srvKey, srvOut, srvErr;   // online server
volatile bool srvBusy = false;
String radarKeepIds, radarKeepRate = "10";   // RADAR keep: stays on, restarts after a reboot
uint32_t radarKeepAt = 0;
uint32_t srvStart = 0;
int srvTries = 0;
bool gwAuto = false;
String defGwSsid, defGwPass;   // built-in router (private copy of the firmware)
// Settings slot: a private copy of the firmware has "router\x1Fpassword\x1Fserver key\x1Fserver url" written here.
// Public builds leave it empty. The app can change everything anyway.
volatile const char c3slot[224] = "C3SLOT1:";
uint32_t gwAutoAt = 8000;
bool srvOk = false;
String placeName;   // name of a fixed board's place ("Roof", "Farm pump"), shared with every board and phone
// Aim mode: fast beacons so a Yagi can be pointed by watching the signal
uint16_t aimWatch = 0;
uint32_t aimWatchUntil = 0, aimFastUntil = 0;
c3::Keys keys;

// ---------------- settings ----------------
struct Settings {
  uint16_t id;
  String nick;
  bool wifiOn;
  float wtx;
  int wmode;
  int ch;
  String ssid, pass;
  int btx;
  bool bleLr;
  String name;
  uint32_t key;
  String netkey;
  bool web;
  int link;      // 0 auto (all links), 1 Bluetooth Long Range, 2 ESP-NOW, 3 ESP-NOW LR
  int lrtx;      // Bluetooth Long Range power for the board link, dBm
  bool far;      // Far mode: Bluetooth Long Range only, Wi-Fi off, listen ~95% of the time
} cfg;
bool brownoutFallback = false;

// ---------------- users (phones) ----------------
struct User {
  uint8_t kind = 0;      // 0 free, 1 Bluetooth, 2 Wi-Fi, 3 online server
  uint16_t conn = 0;     // Bluetooth connection handle
  int tcp = -1;          // Wi-Fi client slot
  uint16_t mtu = 23;
  bool authed = false;
  bool mon = false;
  int refs = 0;          // Bluetooth phones sharing this user (core 3.x)
  String name;
};
User users[MAX_USERS];
WiFiClient tcpCli[MAX_TCP];
String tcpBuf[MAX_TCP];
int tcpUser[MAX_TCP];

// ---------------- other boards ----------------
struct Peer {
  uint16_t id = 0;
  String nick, ssid;
  uint32_t lastSeen = 0, neighSeen = 0, udpSeen = 0;
  int rssi = 0, hops = 0, users = 0;
  IPAddress ip;
  uint8_t mac[6] = {0};    // for ESP-NOW unicast (radio-level resend)
  uint32_t btSeen = 0;     // heard over Bluetooth Long Range
  uint32_t enSeen = 0;     // heard over ESP-NOW (not Wi-Fi/UDP)
  float lat = 0, lon = 0;  // where that board is (from its phone GPS or saved), 0 = unknown
  String pname;            // its place name (fixed boards)
  String fw;               // its firmware version
  uint32_t lkSeen[5] = {0};   // per-link probes: 1 BT LR, 2 ESP-NOW, 3 ESP-NOW LR, 4 Wi-Fi
  int lkRssi[5] = {0};
  int btRssi = 0;
  bool hasMac = false;
  String via = "lost";
  uint32_t gwSeen = 0;     // it shares internet (gateway hello)
  bool gwOk = false;
  int gwCh = 0;
  String gwSsid;
};
#define MAX_PEERS 16
Peer peers[MAX_PEERS];

// ---------------- frames ----------------
struct Frame {
  char type;          // H hello, P presence, M chat, A ack, C command, R reply
  uint16_t src, dst;
  uint16_t mid;
  uint8_t ttl;
  String path;        // "2C41>1A07"
  String body;
};
uint16_t msgCounter = 0;
uint32_t nonceCounter = 0;
struct Pending { uint16_t mid = 0; int user = -1; uint32_t t = 0; };
Pending pending[12];
int pendingPos = 0;
uint32_t seenKeys[32];
int seenPos = 0;
uint32_t relayed = 0, rejected = 0;

int nearTarget = 0;
uint32_t nearAttempt = 0, lastHello = 0, lastPresence = 0;
String deferredNetkey;
uint32_t deferredAt = 0;
bool deferredRestart = false;

// ---------------- queues from radio/BLE tasks ----------------
struct Pkt { uint8_t d[250]; int16_t len; int8_t rssi; uint8_t mac[6]; uint8_t via; };   // via 0 ESP-NOW, 1 Bluetooth LR
QueueHandle_t pktQueue;
struct Ev { uint8_t kind; uint16_t conn; uint16_t mtu; char text[220]; };   // 0 write 1 conn 2 disc 3 mtu
QueueHandle_t evQueue;

// Bluetooth helpers (implemented further down for core 3.x and 4.x)
void bleNotify(uint16_t conn, const uint8_t *p, size_t n);
uint16_t bleMtu(uint16_t conn, uint16_t cached);
int bleGetPower();
void bleSetPower(int dbm);
void bleSetPasskey(uint32_t key);
void bleDeleteBonds();
void bleDisconnect(uint16_t conn);
void bleStartAdv();
void bleRequestPhy(uint16_t conn, int phy);
void startBle();
bool btLinkReady();
bool btLinkQueue(const uint8_t *frame, size_t n);
void btLinkTask();
volatile uint32_t btSent = 0, btHeard = 0;
volatile uint32_t btAny = 0, btLr = 0, btScanFix = 0;   // scan health: any BLE seen, any Long Range seen, scan restarts
volatile bool btScanOn = false, btAdvOn = false;
volatile uint32_t btAdvFix = 0;
char btErr[48] = "";
void radarApply(const String &body);
void inetOnFrame(char type, uint16_t src, const String &body, int hops);
void inetTask();
void inetStartWifi();
String radarJson(const String &body);
void radarFeed(const String &body);
uint16_t phyConn = 0xFFFF;
uint32_t phyAt = 0;

// ======================================================================
//  Small helpers
// ======================================================================
String hexId(uint16_t id) { char b[6]; snprintf(b, sizeof(b), "%04X", id); return String(b); }
uint16_t parseId(const String &s) { return (uint16_t)strtol(s.c_str(), nullptr, 16); }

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

String q(const String &s) { return "\"" + jsonEsc(s) + "\""; }

String clean(String s, unsigned maxLen) {   // no '|' or newlines in names
  s.replace("|", "/");
  s.replace("\n", " ");
  s.trim();
  if (s.length() > maxLen) s = s.substring(0, maxLen);
  return s;
}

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

IPAddress apIP() { return IPAddress(192, 168, 10 + (cfg.id % 230), 1); }

uint16_t macId() {
  uint64_t m = ESP.getEfuseMac();   // byte 0 = first MAC byte
  uint16_t id = ((m >> 32) & 0xFF) << 8 | ((m >> 40) & 0xFF);
  return id ? id : 1;
}

String slotField(int n) {
  String all;
  for (int i = 8; i < 224 && c3slot[i]; i++) all += (char) c3slot[i];
  int start = 0;
  for (int k = 0; k < n; k++) { int p = all.indexOf('\x1F', start); if (p < 0) return ""; start = p + 1; }
  int e = all.indexOf('\x1F', start);
  return e < 0 ? all.substring(start) : all.substring(start, e);
}

void loadSettings() {
  prefs.begin("c3", false);
  cfg.id     = prefs.getUShort("id", macId());
  cfg.nick   = prefs.getString("nick", "");
  cfg.wifiOn = prefs.getBool("wifi", true);
  cfg.wtx    = prefs.getFloat("wtx", 20.0);     // max range by default
  cfg.wmode  = prefs.getInt("wmode", 0);        // 802.11b = longest range
  cfg.ch     = prefs.getInt("ch", 6);
  cfg.ssid   = prefs.getString("ssid", "");
  cfg.pass   = prefs.getString("pass", "12345678");
  cfg.btx    = prefs.getInt("btx", 9);          // BLE max
  cfg.bleLr  = prefs.getBool("blelr", true);    // ask for Coded PHY (Long Range)
  cfg.name   = prefs.getString("name", "");
  cfg.key    = prefs.getUInt("key", 8989);
  cfg.netkey = prefs.getString("netkey", DEFAULT_NETKEY);
  cfg.web    = prefs.getBool("web", false);
  cfg.link   = prefs.getInt("link", 0);         // auto: listen on every link, use the best one
  cfg.lrtx   = prefs.getInt("lrtx", 20);        // max Bluetooth power for the long-range board link
  cfg.far    = prefs.getBool("far", false);
  myLat = prefs.getFloat("lat", 0); myLon = prefs.getFloat("lon", 0);
  locFixed = myLat != 0 || myLon != 0;
  placeName = prefs.getString("pname", "");
  gwOn = prefs.getBool("gw", false);
  gwSsid = prefs.getString("gwssid", "");
  gwPass = prefs.getString("gwpass", "");
  if (!gwSsid.length()) gwOn = false;
  String sS = slotField(0), sP = slotField(1), sK = slotField(2), sU = slotField(3);
  // keep the private copy's settings, so later public updates (OTA) still know them
  if (sS.length() && !prefs.isKey("defgw")) { prefs.putString("defgw", sS); prefs.putString("defgwp", sP); }
  if (sK.length() && !prefs.isKey("skey")) prefs.putString("skey", sK);
  if (sU.length() && !prefs.isKey("srv")) prefs.putString("srv", sU);
  if (!sS.length() && prefs.isKey("defgw")) { sS = prefs.getString("defgw", ""); sP = prefs.getString("defgwp", ""); }
  defGwSsid = sS.length() ? sS : String(C3_DEF_GW_SSID);
  defGwPass = sS.length() ? sP : String(C3_DEF_GW_PASS);
  srvUrl = prefs.isKey("srv") ? prefs.getString("srv", "") : (sU.length() ? sU : String(C3_DEF_SRV));
  srvKey = prefs.isKey("skey") ? prefs.getString("skey", "") : (sK.length() ? sK : String(C3_DEF_SKEY));
  gwAuto = !prefs.isKey("gw") && defGwSsid.length() > 0;
  if (prefs.isKey("rkeep")) {
    String rk = prefs.getString("rkeep", "");
    int bar = rk.indexOf('|');
    if (bar > 0) { radarKeepIds = rk.substring(0, bar); radarKeepRate = rk.substring(bar + 1); }
  }   // never set in the app: use the built-in router if this board sees it
  if (cfg.far) { cfg.wifiOn = false; cfg.link = 1; }   // runtime only: turning Far mode off brings the saved values back
  if (!cfg.ssid.length()) cfg.ssid = "C3-" + hexId(cfg.id);
  if (!cfg.name.length()) cfg.name = "C3-" + hexId(cfg.id);
  if (!cfg.nick.length()) cfg.nick = hexId(cfg.id);
  c3::deriveKeys(cfg.netkey.c_str(), keys);
}

// ======================================================================
//  Output to phones
// ======================================================================
void sendUser(int u, const String &msg) {
  if (u < 0 || u >= MAX_USERS) return;
  User &x = users[u];
  if (x.kind == 1) {
    uint16_t m = bleMtu(x.conn, x.mtu);
    size_t chunk = m > 23 ? m - 3 : 20;
    if (chunk > 240) chunk = 240;
    const uint8_t *p = (const uint8_t *)msg.c_str();
    size_t left = msg.length();
    while (left) {
      size_t n = left < chunk ? left : chunk;
      bleNotify(x.conn, p, n);
      p += n;
      left -= n;
      delay(6);
    }
  } else if (x.kind == 2 && x.tcp >= 0 && tcpCli[x.tcp].connected()) {
    tcpCli[x.tcp].print(msg);
  } else if (x.kind == 3) {   // online server: collected and sent with the next report
    if (srvOut.length() + msg.length() < 2500 && !msg.startsWith("{\"t\":\"radar\"") && !msg.startsWith("{\"t\":\"fch\"")) srvOut += msg;
  }
}

void toAll(const String &msg, int except = -1) {
  for (int u = 0; u < MAX_USERS; u++)
    if (users[u].kind && users[u].authed && u != except) sendUser(u, msg);
}

bool anyMon() {
  for (auto &x : users) if (x.kind && x.authed && x.mon) return true;
  return false;
}

void toMon(const String &msg) {
  for (int u = 0; u < MAX_USERS; u++)
    if (users[u].kind && users[u].authed && users[u].mon) sendUser(u, msg);
}

String err(const String &e) { return "{\"t\":\"err\",\"msg\":" + q(e) + "}\n"; }
String info(const String &e) { return "{\"t\":\"msg\",\"msg\":" + q(e) + "}\n"; }

int newUser(uint8_t kind) {
  for (int u = 0; u < MAX_USERS; u++) {
    if (!users[u].kind) {
      users[u] = User();
      users[u].kind = kind;
      users[u].name = "phone" + String(u + 1);
      return u;
    }
  }
  return -1;
}

int bleUser(uint16_t conn) {
  for (int u = 0; u < MAX_USERS; u++) if (users[u].kind == 1 && users[u].conn == conn) return u;
  return -1;
}

int countKind(uint8_t k) {
  int n = 0;
  for (auto &x : users) if (x.kind == k) n++;
  return n;
}

// ======================================================================
//  Peers
// ======================================================================
Peer *findPeer(uint16_t id, bool create) {
  for (auto &p : peers) if (p.id == id) return &p;
  if (!create) return nullptr;
  Peer *oldest = &peers[0];
  for (auto &p : peers) {
    if (!p.id) { p = Peer(); p.id = id; return &p; }
    if (p.lastSeen < oldest->lastSeen) oldest = &p;
  }
  *oldest = Peer();
  oldest->id = id;
  return oldest;
}

bool wifiLinkUp(const Peer &p) { return p.udpSeen && millis() - p.udpSeen < NEIGH_TIMEOUT && p.ip != IPAddress(); }
bool isNeighbor(const Peer &p) { return p.neighSeen && millis() - p.neighSeen < NEIGH_TIMEOUT; }   // ESP-NOW
bool btNeighbor(const Peer &p) { return p.btSeen && millis() - p.btSeen < NEIGH_TIMEOUT; }      // Bluetooth LR

String peerVia(const Peer &p) {
  if (wifiLinkUp(p)) return "wifi";
  if (isNeighbor(p)) return "espnow";
  if (btNeighbor(p)) return "bt";
  if (p.lastSeen && millis() - p.lastSeen < PEER_TIMEOUT) return "relay";
  return "lost";
}

int peerRssi(const Peer &p) {
  if (wifiLinkUp(p) && nearTarget == p.id && WiFi.isConnected()) return WiFi.RSSI();
  if (isNeighbor(p)) return p.rssi;
  return btNeighbor(p) ? p.btRssi : 0;
}

// per-link probe state for the app: [BT LR, ESP-NOW, ESP-NOW LR, Wi-Fi] = dBm heard in the last 10 s, 0 = not heard
String lkJson(const Peer &p) {
  String j;
  for (int i = 1; i < 5; i++) {
    bool on = p.lkSeen[i] && millis() - p.lkSeen[i] < 10000;
    int v = on ? (p.lkRssi[i] ? p.lkRssi[i] : -1) : 0;
    if (i > 1) j += ",";
    j += String(v);
  }
  return j;
}

String peersJson() {
  String j = "[";
  bool first = true;
  for (auto &p : peers) {
    if (!p.id) continue;
    if (!first) j += ",";
    first = false;
    j += "{\"id\":" + q(hexId(p.id)) + ",\"nick\":" + q(p.nick) + ",\"via\":\"" + peerVia(p) + "\",\"rssi\":" +
         String(peerRssi(p)) + ",\"h\":" + String(p.hops) + ",\"u\":" + String(p.users) + ",\"age\":" +
         String((millis() - p.lastSeen) / 1000) +
         // per-link state: 0 = not heard in the last few seconds, else signal in dBm (wf: 1 = Wi-Fi link up)
         ",\"wf\":" + String(wifiLinkUp(p) ? 1 : 0) +
         ",\"en\":" + String(p.enSeen && millis() - p.enSeen < NEIGH_TIMEOUT ? p.rssi : 0) +
         ",\"bt\":" + String(btNeighbor(p) ? p.btRssi : 0) +
         ",\"lk\":[" + lkJson(p) + "]" +
         ((p.lat != 0 || p.lon != 0) ? ",\"la\":" + String(p.lat, 5) + ",\"lo\":" + String(p.lon, 5) : String("")) +
         (p.pname.length() ? ",\"pn\":" + q(p.pname) : String("")) +
         (p.fw.length() ? ",\"fw\":" + q(p.fw) : String("")) +
         (p.gwSeen && millis() - p.gwSeen < 35000 ? ",\"gw\":1,\"gwok\":" + String(p.gwOk ? 1 : 0) + ",\"gws\":" + q(p.gwSsid) : String("")) + "}";
  }
  return j + "]";
}

// ======================================================================
//  Radio: build, encrypt, send
// ======================================================================
String plainOf(const Frame &f) {
  return String(f.type) + "|" + hexId(f.src) + "|" + hexId(f.dst) + "|" + String(f.mid) + "|" + String(f.ttl) +
         "|" + f.path + "|" + f.body;
}

bool parseFrame(const String &s, Frame &f) {
  String p[7];
  if (splitBar(s, p, 7) != 7 || p[0].length() != 1) return false;
  f.type = p[0][0];
  f.src = parseId(p[1]);
  f.dst = parseId(p[2]);
  f.mid = p[3].toInt();
  f.ttl = p[4].toInt();
  f.path = p[5];
  f.body = p[6];
  return f.src != 0;
}

bool markSeen(uint16_t src, uint16_t mid) {   // true if already seen
  uint32_t k = ((uint32_t)src << 16) | mid;
  for (uint32_t s : seenKeys) if (s == k) return true;
  seenKeys[seenPos] = k;
  seenPos = (seenPos + 1) % 32;
  return false;
}

String monJson(const char *dir, const Frame &f, const String &via, int rssi, int len) {
  String b = f.body.length() > 70 ? f.body.substring(0, 70) + "..." : f.body;
  return "{\"t\":\"pkt\",\"d\":\"" + String(dir) + "\",\"k\":\"" + String(f.type) + "\",\"s\":" + q(hexId(f.src)) +
         ",\"to\":" + q(hexId(f.dst)) + ",\"via\":\"" + via + "\",\"r\":" + String(rssi) + ",\"n\":" + String(len) +
         ",\"ttl\":" + String(f.ttl) + ",\"p\":" + q(f.path) + ",\"b\":" + q(b) + "}\n";
}

// File chunk frames carry "fid|index|count|data"; only index 0 (meta) is shown in the monitor
bool isBulk(const Frame &f) {
  if (f.type != 'F') return false;
  int a = f.body.indexOf('|');
  return a < 0 || f.body.substring(a + 1, f.body.indexOf('|', a + 1)) != "0";
}

volatile uint32_t enSent = 0, enFail = 0, enHeard = 0;
esp_err_t lastSendErr = ESP_OK;

esp_err_t espNowSendRetry(const uint8_t *mac, const uint8_t *data, size_t n) {
  esp_err_t e = ESP_FAIL;
  for (int i = 0; i < 6; i++) {
    e = esp_now_send(mac, data, n);
    if (e != ESP_ERR_ESPNOW_NO_MEM) break;
    delay(4);   // radio queue full - wait a moment
  }
  if (e == ESP_OK) enSent++; else { enFail++; lastSendErr = e; }
  return e;
}

// Send a frame; uses the near Wi-Fi link when dst is a direct Wi-Fi neighbour,
// ESP-NOW unicast (with automatic resend) when dst is a direct ESP-NOW neighbour, else broadcast.
// Link test: force one frame over one link (1 BT LR, 2 ESP-NOW, 3 ESP-NOW LR, 4 Wi-Fi), 0 = normal choice
int forceLink = 0;
const char *LINK_CODE[5] = {"", "bt", "en", "lr", "wf"};
int linkFromCode(const String &c) { for (int i = 1; i < 5; i++) if (c == LINK_CODE[i]) return i; return 0; }

void setBcastRate(bool lr) {
  esp_now_rate_config_t rc = {};
  rc.phymode = lr ? WIFI_PHY_MODE_LR : WIFI_PHY_MODE_11B;
  rc.rate = lr ? WIFI_PHY_RATE_LORA_500K : WIFI_PHY_RATE_1M_L;
  esp_now_set_peer_rate_config(BCAST, &rc);
}

String radioSend(const Frame &f) {
  String plain = plainOf(f);
  if (plain.length() > 227) plain = plain.substring(0, 227);
  uint8_t nonce[12], out[250];
  uint32_t r1 = esp_random(), r2 = esp_random(), c = ++nonceCounter;
  memcpy(nonce, &r1, 4); memcpy(nonce + 4, &r2, 4); memcpy(nonce + 8, &c, 4);
  size_t n = c3::seal(keys, nonce, (const uint8_t *)plain.c_str(), plain.length(), out, sizeof(out));
  if (!n) return "too big";

  Peer *p = f.dst ? findPeer(f.dst, false) : nullptr;
  if (forceLink) {   // link test: exactly one link, no fallback
    String v = "off";
    if (forceLink == 1) { if (btLinkReady() && btLinkQueue(out, n)) v = "bt"; }
    else if (forceLink == 2 || forceLink == 3) {
      if (cfg.wifiOn && espNowStarted) {
        setBcastRate(forceLink == 3);
        if (esp_now_send(BCAST, out, n) == ESP_OK) { enSent++; v = forceLink == 3 ? "espnow-lr" : "espnow"; } else enFail++;
        delay(8);                         // let it leave at this rate before switching back
        setBcastRate(cfg.link == 3);
      }
    } else if (forceLink == 4) {
      if (cfg.wifiOn && p && wifiLinkUp(*p)) { udp.beginPacket(p->ip, LINK_PORT); udp.write(out, n); if (udp.endPacket()) v = "wifi"; }
    }
    return v;
  }
  if (!cfg.wifiOn) {   // Far mode / Wi-Fi off: Bluetooth Long Range only
    return (btLinkReady() && btLinkQueue(out, n)) ? "bt" : "off";
  }

  String via = "espnow";
  bool useBt = btLinkReady() && (cfg.link == 0 || cfg.link == 1);
  bool useNow = cfg.link != 1 || !btLinkReady();
  if (p && wifiLinkUp(*p)) {
    udp.beginPacket(p->ip, LINK_PORT);
    udp.write(out, n);
    if (udp.endPacket()) via = "wifi";
    else esp_now_send(BCAST, out, n);
  } else if (useBt && (!useNow || (p && !isNeighbor(*p) && btNeighbor(*p)))) {
    // Bluetooth Long Range only (mode 1), or the board is only heard over Bluetooth
    via = btLinkQueue(out, n) ? "bt" : "bt-full";
  } else if (useBt && useNow && (!p || (!isNeighbor(*p) && !btNeighbor(*p)))) {
    // auto mode, everyone / unknown route: try every link
    btLinkQueue(out, n);
    espNowSendRetry(BCAST, out, n);
    via = "espnow+bt";
  } else if (p && isNeighbor(*p) && p->hasMac) {
    if (!esp_now_is_peer_exist(p->mac)) {
      esp_now_peer_info_t pi = {};
      memcpy(pi.peer_addr, p->mac, 6);
      pi.channel = 0;
      pi.ifidx = WIFI_IF_STA;
      esp_now_add_peer(&pi);
    }
    if (espNowSendRetry(p->mac, out, n) != ESP_OK) espNowSendRetry(BCAST, out, n);
  } else {
    espNowSendRetry(BCAST, out, n);
  }
  if (f.type == 'F') delay(6);   // pace file chunks so the receiver keeps up
  if (f.type != 'H' && !isBulk(f) && anyMon()) toMon(monJson(f.src == cfg.id ? "tx" : "fwd", f, via, 0, n));
  return via;
}

uint16_t sendNew(char type, uint16_t dst, const String &body, String *viaOut = nullptr) {
  Frame f;
  f.type = type; f.src = cfg.id; f.dst = dst; f.mid = ++msgCounter; f.ttl = MAX_TTL;
  f.path = hexId(cfg.id); f.body = body;
  markSeen(cfg.id, f.mid);
  String v = radioSend(f);
  if (viaOut) *viaOut = v;
  return f.mid;
}

void addPending(uint16_t mid, int user) {
  pending[pendingPos].mid = mid;
  pending[pendingPos].user = user;
  pending[pendingPos].t = millis();
  pendingPos = (pendingPos + 1) % 12;
}

Pending *findPending(uint16_t mid) {
  for (auto &p : pending) if (p.t && p.mid == mid) return &p;
  return nullptr;
}

// ======================================================================
//  Status JSON
// ======================================================================
String usersJson() {
  String j = "[";
  bool first = true;
  for (auto &x : users) {
    if (!x.kind) continue;
    if (!first) j += ",";
    first = false;
    j += "{\"n\":" + q(x.name) + ",\"k\":\"" + String(x.kind == 1 ? "ble" : "wifi") + "\"}";
  }
  return j + "]";
}

String apClientsJson() {
  String j = "[";
  if (cfg.wifiOn) {
    wifi_sta_list_t list;
    memset(&list, 0, sizeof(list));
    if (esp_wifi_ap_get_sta_list(&list) == ESP_OK) {
      for (int i = 0; i < list.num; i++) { if (i) j += ","; j += String(list.sta[i].rssi); }
    }
  }
  return j + "]";
}

String compactStatus() {
  return "{\"id\":" + q(hexId(cfg.id)) + ",\"nick\":" + q(cfg.nick) + ",\"wifi\":" + String(cfg.wifiOn ? 1 : 0) +
         ",\"ch\":" + String(cfg.ch) + ",\"wtx\":" + String(cfg.wifiOn ? WiFi.getTxPower() / 4.0 : cfg.wtx, 1) +
         ",\"wm\":" + String(cfg.wmode) + ",\"btx\":" + String(bleGetPower()) + ",\"u\":" +
         String(countKind(1) + countKind(2)) + ",\"temp\":" + String(temperatureRead(), 1) + ",\"heap\":" +
         String(ESP.getFreeHeap() / 1024) + ",\"up\":" + String(millis() / 1000) + ",\"fw\":\"" FW_VERSION "\"" +
         ",\"bo\":" + String(brownoutFallback ? 1 : 0) + ",\"link\":" + String(cfg.link) + ",\"rst\":\"" + String(resetWhy()) + "\"}";
}

const char *resetWhy() {
  switch (esp_reset_reason()) {
    case ESP_RST_POWERON: return "power on";
    case ESP_RST_SW: return "restart";
    case ESP_RST_PANIC: return "CRASH";
    case ESP_RST_INT_WDT: case ESP_RST_TASK_WDT: case ESP_RST_WDT: return "FROZE (watchdog)";
    case ESP_RST_BROWNOUT: return "POWER DIP";
    case ESP_RST_USB: return "USB";
    case ESP_RST_EXT: return "reset button";
    default: return "other";
  }
}

String statusJson(int u) {
  String j = "{\"t\":\"st\",\"fw\":\"" FW_VERSION "\"";
  j += ",\"id\":" + q(hexId(cfg.id)) + ",\"nick\":" + q(cfg.nick);
  if (myLat != 0 || myLon != 0) j += ",\"la\":" + String(myLat, 5) + ",\"lo\":" + String(myLon, 5);
  j += ",\"lfix\":" + String(locFixed ? 1 : 0);
  if (placeName.length()) j += ",\"pn\":" + q(placeName);
  j += ",\"me\":" + q(u >= 0 ? users[u].name : String(""));
  j += ",\"wifi\":" + String(cfg.wifiOn ? 1 : 0);
  j += ",\"ssid\":" + q(cfg.ssid) + ",\"ip\":" + q(apIP().toString());
  j += ",\"open\":" + String(cfg.pass.length() >= 8 ? 0 : 1);
  uint8_t realCh = 0; wifi_second_chan_t sc2;
  if (cfg.wifiOn) esp_wifi_get_channel(&realCh, &sc2);
  j += ",\"ch\":" + String(realCh ? realCh : cfg.ch);
  j += ",\"wtx\":" + String(cfg.wifiOn ? WiFi.getTxPower() / 4.0 : cfg.wtx, 2);
  j += ",\"wmode\":" + String(cfg.wmode);
  j += ",\"cl\":" + apClientsJson();
  j += ",\"near\":" + q(WiFi.isConnected() && nearTarget ? hexId(nearTarget) : String(""));
  j += ",\"btx\":" + String(bleGetPower());
  j += ",\"blelr\":" + String(cfg.bleLr ? 1 : 0);
  j += ",\"name\":" + q(cfg.name);
  j += ",\"key\":" + String(cfg.key);
  j += ",\"netdef\":" + String(cfg.netkey == DEFAULT_NETKEY ? 1 : 0);
  j += ",\"web\":" + String(cfg.web ? 1 : 0);
  j += ",\"far\":" + String(cfg.far ? 1 : 0) + ",\"link\":" + String(cfg.link) + ",\"lrtx\":" + String(cfg.lrtx) + ",\"btlink\":" + String(btLinkReady() ? 1 : 0);
  j += ",\"bts\":" + String(btSent) + ",\"bth\":" + String(btHeard) + ",\"bscan\":" + String(btScanOn ? 1 : 0) + ",\"bany\":" + String(btAny) + ",\"blr\":" + String(btLr) + ",\"bfix\":" + String(btScanFix) + ",\"badv\":" + String(btAdvOn ? 1 : 0) + ",\"bafix\":" + String(btAdvFix) + ",\"berr\":\"" + String(btErr) + "\"";
  j += ",\"bo\":" + String(brownoutFallback ? 1 : 0) + ",\"rst\":\"" + String(resetWhy()) + "\"";
  j += ",\"relayed\":" + String(relayed) + ",\"rejected\":" + String(rejected);
  j += ",\"ens\":" + String(enSent) + ",\"enf\":" + String(enFail) + ",\"enh\":" + String(enHeard);
  j += ",\"net\":{\"on\":" + String(gwOn ? 1 : 0) + ",\"ssid\":" + q(gwSsid) + ",\"up\":" + String(gwOn && WiFi.isConnected() ? 1 : 0) +
       ",\"ok\":" + String(gwOnline ? 1 : 0) + ",\"rssi\":" + String(gwOn && WiFi.isConnected() ? WiFi.RSSI() : 0) +
       ",\"ip\":" + q(gwOn && WiFi.isConnected() ? WiFi.localIP().toString() : String("")) + ",\"nat\":" + String(naptOn ? 1 : 0) +
       ",\"err\":" + q(gwErr) + ",\"srv\":" + q(srvUrl) + ",\"srvok\":" + String(srvOk ? 1 : 0) + ",\"srverr\":" + q(srvErr) +
       ",\"srvn\":" + String(srvTries) + ",\"srvbusy\":" + String(srvBusy ? (millis() - srvStart) / 1000 : 0) +
       ",\"heap\":" + String(ESP.getFreeHeap() / 1024) + ",\"blk\":" + String(ESP.getMaxAllocHeap() / 1024) + "}";
  j += ",\"users\":" + usersJson();
  j += ",\"peers\":" + peersJson();
  j += ",\"temp\":" + String(temperatureRead(), 1);
  j += ",\"heap\":" + String(ESP.getFreeHeap() / 1024);
  j += ",\"up\":" + String(millis() / 1000);
  return j + "}\n";
}

// ======================================================================
//  Settings
// ======================================================================
void startWifi();

String applySetting(const String &key, const String &val) {
  if (key == "wifi") { cfg.wifiOn = val.toInt() != 0; prefs.putBool("wifi", cfg.wifiOn); startWifi(); }
  else if (key == "wtx") {
    float v = val.toFloat();
    if (v < 2 || v > 20) return "wtx must be 2..20";
    cfg.wtx = v; prefs.putFloat("wtx", v); brownoutFallback = false;
    if (cfg.wifiOn) WiFi.setTxPower((wifi_power_t)(int)(v * 4));
  }
  else if (key == "wmode") {
    int v = val.toInt();
    if (v < 0 || v > 2) return "wmode must be 0..2";
    cfg.wmode = v; prefs.putInt("wmode", v); startWifi();
  }
  else if (key == "ch") {
    int v = val.toInt();
    if (v < 1 || v > 13) return "ch must be 1..13";
    cfg.ch = v; prefs.putInt("ch", v); startWifi();
  }
  else if (key == "ssid") {
    if (val.length() < 1 || val.length() > 32) return "ssid must be 1..32 chars";
    cfg.ssid = clean(val, 32); prefs.putString("ssid", cfg.ssid); startWifi();
  }
  else if (key == "pass") {
    String v = (val == "-") ? String("") : val;
    if (v.length() > 0 && (v.length() < 8 || v.length() > 63)) return "pass must be 8..63 chars or -";
    cfg.pass = v; prefs.putString("pass", v); startWifi();
  }
  else if (key == "btx") {
    int v = val.toInt();
    if (v < -12 || v > 9) return "btx must be -12..9";
    cfg.btx = v; prefs.putInt("btx", v); bleSetPower(v);
  }
  else if (key == "blelr") { cfg.bleLr = val.toInt() != 0; prefs.putBool("blelr", cfg.bleLr); }
  else if (key == "name") {
    if (val.length() < 1 || val.length() > 12) return "name must be 1..12 chars";
    cfg.name = clean(val, 12); prefs.putString("name", cfg.name);
    return "Bluetooth name saved - RESTART to use it";
  }
  else if (key == "nick") {
    if (val.length() < 1) return "nick missing";
    cfg.nick = clean(val, 12); prefs.putString("nick", cfg.nick);
  }
  else if (key == "key") {
    long v = val.toInt();
    if (v < 0 || v > 999999) return "key must be 0..999999";
    cfg.key = v; prefs.putUInt("key", v); bleSetPasskey(v);
  }
  else if (key == "netkey") {
    String v = clean(val, 32);
    if (v.length() < 8) return "netkey must be 8..32 chars";
    cfg.netkey = v; prefs.putString("netkey", v);
    c3::deriveKeys(v.c_str(), keys);
    for (auto &x : users) if (x.kind == 2) x.authed = false;   // Wi-Fi apps must log in again
  }
  else if (key == "id") {
    uint16_t v = parseId(val);
    if (!v) return "id must be hex 1..FFFF";
    prefs.putUShort("id", v);
    if (cfg.ssid == "C3-" + hexId(cfg.id)) prefs.remove("ssid");
    if (cfg.name == "C3-" + hexId(cfg.id)) prefs.remove("name");
    if (cfg.nick == hexId(cfg.id)) prefs.remove("nick");
    return "ID saved - RESTART to use it";
  }
  else if (key == "phy") {   // 1=1M 2=2M 3=Long Range, for the Bluetooth phones of this board
    int v = val.toInt();
    if (v < 1 || v > 3) return "phy must be 1..3";
    for (auto &x : users) if (x.kind == 1) bleRequestPhy(x.conn, v);
  }
  else if (key == "web") { cfg.web = val.toInt() != 0; prefs.putBool("web", cfg.web); }
  else if (key == "link") {
    int v = val.toInt();
    if (v < 0 || v > 3) return "link must be 0 auto, 1 BT long range, 2 ESP-NOW, 3 ESP-NOW LR";
    cfg.link = v; prefs.putInt("link", v);
    startWifi();
  }
  else if (key == "loc") {   // "lat,lon" saves a fixed location for this board, "" clears it
    int c = val.indexOf(',');
    float la = c > 0 ? val.substring(0, c).toFloat() : 0, lo = c > 0 ? val.substring(c + 1).toFloat() : 0;
    prefs.putFloat("lat", la); prefs.putFloat("lon", lo);
    myLat = la; myLon = lo; locFixed = la != 0 || lo != 0;
  }
  else if (key == "pname") {   // place name for a fixed board, "-" clears it
    placeName = val == "-" ? String("") : clean(val, 20);
    prefs.putString("pname", placeName);
  }
  else if (key == "far") {
    bool v = val.toInt() != 0;
    prefs.putBool("far", v);
    deferredRestart = true; deferredAt = millis();   // restart so every radio setting is clean
  }
  else if (key == "lrtx") {
    int v = val.toInt();
    if (v < -12 || v > 20) return "lrtx must be -12..20";
    cfg.lrtx = v; prefs.putInt("lrtx", v);
    return "Bluetooth long-range power saved - RESTART to use it";
  }
  else return "unknown key " + key;
  return "";
}

// Commands that another board may run on this one (passkey already checked)
String remoteCommand(const String &line) {
  String cmd = line, rest;
  int sp = line.indexOf(' ');
  if (sp > 0) { cmd = line.substring(0, sp); rest = line.substring(sp + 1); }
  cmd.toUpperCase();
  if (cmd == "GET") return compactStatus();
  if (cmd == "PING") return "{\"ok\":1,\"msg\":\"pong\"}";
  if (cmd == "RESTART") { deferredRestart = true; deferredAt = millis(); return "{\"ok\":1,\"msg\":\"restarting\"}"; }
  if (cmd == "SET") {
    int sp2 = rest.indexOf(' ');
    if (sp2 < 0) return "{\"ok\":0,\"msg\":\"use SET key value\"}";
    String k = rest.substring(0, sp2), v = rest.substring(sp2 + 1);
    // settings that could cut this board off are only allowed locally
    if (k == "wifi" || k == "ch" || k == "ssid" || k == "pass" || k == "id")
      return "{\"ok\":0,\"msg\":" + q(k + " can only be changed on the board itself") + "}";
    if (k == "netkey") {   // reply first with the old key, switch afterwards
      if (clean(v, 32).length() < 8) return "{\"ok\":0,\"msg\":\"netkey must be 8..32 chars\"}";
      deferredNetkey = v; deferredAt = millis();
      return "{\"ok\":1,\"msg\":\"network key changes in 1 s\"}";
    }
    String e = applySetting(k, v);
    if (e.length()) return "{\"ok\":0,\"msg\":" + q(e) + "}";
    return "{\"ok\":1,\"msg\":" + q(k + " = " + v) + ",\"st\":" + compactStatus() + "}";
  }
  return "{\"ok\":0,\"msg\":\"unknown command\"}";
}

// ======================================================================
//  Incoming radio frames
// ======================================================================
void processRaw(const uint8_t *data, int len, const char *via, int rssi, IPAddress ip, const uint8_t *mac) {
  char plain[240];
  int n = c3::open(keys, data, len, (uint8_t *)plain, sizeof(plain) - 1);
  if (n < 0) {
    rejected++;
    if (anyMon()) {
      char who[20];
      if (mac) snprintf(who, sizeof(who), "%02X:%02X:%02X:%02X:%02X:%02X", mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
      else snprintf(who, sizeof(who), "%s", ip.toString().c_str());
      toMon("{\"t\":\"pkt\",\"d\":\"rej\",\"via\":\"" + String(via) + "\",\"r\":" + String(rssi) + ",\"n\":" +
            String(len) + ",\"from\":\"" + String(who) + "\"}\n");
    }
    return;
  }
  plain[n] = 0;
  Frame f;
  if (!parseFrame(String(plain), f) || f.src == cfg.id) return;

  bool isWifi = strcmp(via, "wifi") == 0;
  bool oneHop = f.path.indexOf('>') < 0;
  Peer *p = findPeer(f.src, true);
  p->lastSeen = millis();
  int hops = 1;
  for (unsigned i = 0; i < f.path.length(); i++) if (f.path[i] == '>') hops++;
  bool isBt = strcmp(via, "bt") == 0;
  if (oneHop && isBt) {
    p->btSeen = millis();
    p->btRssi = rssi;
    p->hops = 1;
  } else if (oneHop) {
    p->neighSeen = millis();
    p->hops = 1;
    if (isWifi) { p->ip = ip; p->udpSeen = millis(); p->lkSeen[4] = millis(); p->lkRssi[4] = 0; }
    else {
      p->rssi = rssi;
      p->enSeen = millis();
      if (mac && (mac[0] | mac[1] | mac[2] | mac[3] | mac[4] | mac[5])) { memcpy(p->mac, mac, 6); p->hasMac = true; }
    }
  } else if (!isNeighbor(*p) && !btNeighbor(*p)) {
    p->hops = hops;
  }
  if (isWifi && nearTarget == f.src && WiFi.isConnected()) rssi = WiFi.RSSI();

  if (f.type == 'H') {                       // hello: nick|ssid (one hop, not relayed)
    String b[6];
    int nb = splitBar(f.body, b, 6);
    if (nb >= 2) { p->nick = b[0]; p->ssid = b[1]; }
    if (nb >= 4) { p->lat = b[2].length() ? b[2].toFloat() : 0; p->lon = b[3].length() ? b[3].toFloat() : 0; }
    if (nb >= 5) p->pname = b[4];
    if (nb >= 6) p->fw = b[5];
    return;
  }
  if (f.type == 'Q') {                       // link test: code|kind|seq|their_rssi  (kind b beacon, p ping, o pong)
    if (!oneHop) return;
    String b[4];
    if (splitBar(f.body, b, 4) < 3) return;
    int lk = linkFromCode(b[0]);
    if (!lk) return;
    p->lkSeen[lk] = millis();
    p->lkRssi[lk] = isWifi ? 0 : rssi;
    if (f.src == aimWatch && millis() < aimWatchUntil && !isWifi)
      toAll("{\"t\":\"aim\",\"id\":" + q(hexId(f.src)) + ",\"link\":\"" + b[0] + "\",\"rssi\":" + String(rssi) + "}\n");
    if (b[1] == "a" && f.dst == cfg.id) { aimFastUntil = millis() + 60000; return; }   // someone is aiming at me: beacon fast
    if (b[1] == "p" && f.dst == cfg.id) {          // ping for me: answer over the same link
      Frame r;
      r.type = 'Q'; r.src = cfg.id; r.dst = f.src; r.mid = ++msgCounter; r.ttl = 0; r.path = hexId(cfg.id);
      r.body = b[0] + "|o|" + b[2] + "|" + String(isWifi ? 0 : rssi);
      forceLink = lk; radioSend(r); forceLink = 0;
    } else if (b[1] == "o" && f.dst == cfg.id) {   // pong
      uint32_t seq = strtoul(b[2].c_str(), nullptr, 10);
      long ms = (long)(millis() - seq);
      toAll("{\"t\":\"lping\",\"id\":" + q(hexId(f.src)) + ",\"link\":\"" + b[0] + "\",\"ms\":" + String(ms) +
            ",\"rssi\":" + String(isWifi ? 0 : rssi) + ",\"rr\":" + (b[3].length() ? b[3] : String("0")) + "}\n");
    }
    return;
  }
  if (markSeen(f.src, f.mid)) return;
  if (!isBulk(f) && anyMon()) toMon(monJson("rx", f, via, rssi, len));

  String fullPath = f.path + ">" + hexId(cfg.id);
  bool forMe = f.dst == cfg.id || f.dst == 0;

  if (forMe) {
    if (f.type == 'P') {                     // presence: nick|users
      String b[6];
      int nb = splitBar(f.body, b, 6);
      if (nb >= 2) { p->nick = b[0]; p->users = b[1].toInt(); }
      if (nb >= 4) { p->lat = b[2].length() ? b[2].toFloat() : 0; p->lon = b[3].length() ? b[3].toFloat() : 0; }
      if (nb >= 5) p->pname = b[4];
      if (nb >= 6) p->fw = b[5];
    } else if (f.type == 'M') {              // chat: user|text
      String b[2];
      if (splitBar(f.body, b, 2) == 2) {
        toAll("{\"t\":\"chat\",\"from\":" + q(hexId(f.src)) + ",\"fn\":" + q(p->nick) + ",\"u\":" + q(b[0]) +
              ",\"to\":" + q(hexId(f.dst)) + ",\"mid\":" + String(f.mid) + ",\"text\":" + q(b[1]) + ",\"via\":\"" +
              via + "\",\"rssi\":" + String(rssi) + ",\"p\":" + q(fullPath) + ",\"h\":" + String(hops) + "}\n");
        sendNew('A', f.src, String(f.mid) + "|" + fullPath);
      }
    } else if (f.type == 'A' && f.dst == cfg.id) {   // ack: mid|path
      String b[2];
      splitBar(f.body, b, 2);
      uint16_t mid = b[0].toInt();
      Pending *pd = findPending(mid);
      String j = "{\"t\":\"ack\",\"mid\":" + String(mid) + ",\"from\":" + q(hexId(f.src)) + ",\"fn\":" + q(p->nick) +
                 ",\"via\":\"" + via + "\",\"rssi\":" + String(rssi) + ",\"ms\":" +
                 String(pd ? (long)(millis() - pd->t) : -1) + ",\"p\":" + q(b[1]) + ",\"h\":" + String(hops) + "}\n";
      if (pd) sendUser(pd->user, j); else toAll(j);
    } else if (f.type == 'C' && f.dst == cfg.id) {   // command: passkey|command
      String b[2];
      splitBar(f.body, b, 2);
      String res = (b[0].toInt() == (long)cfg.key) ? remoteCommand(b[1]) : String("{\"ok\":0,\"msg\":\"wrong passkey\"}");
      sendNew('R', f.src, String(f.mid) + "|" + res);
      toAll(info("Board " + hexId(f.src) + " ran: " + b[1]));
    } else if (f.type == 'F') {              // file chunk: fid|index|count|data
      String b[4];
      if (splitBar(f.body, b, 4) == 4) {
        toAll("{\"t\":\"fch\",\"from\":" + q(hexId(f.src)) + ",\"fn\":" + q(p->nick) + ",\"to\":" + q(hexId(f.dst)) +
              ",\"fid\":" + q(b[0]) + ",\"i\":" + b[1] + ",\"n\":" + b[2] + ",\"d\":" + q(b[3]) + ",\"via\":\"" + via +
              "\",\"rssi\":" + String(rssi) + ",\"p\":" + q(fullPath) + "}\n");
      }
    } else if (f.type == 'Z') {              // radar on/off for selected boards
      radarApply(f.body);
    } else if (f.type == 'Y' && f.dst == cfg.id) {   // radar report for the board that started it
      String j = radarJson(f.body);
      if (j.length()) { toAll(j); radarFeed(f.body); }
    } else if (f.type == 'G' || f.type == 'K' || ((f.type == 'W' || f.type == 'V') && f.dst == cfg.id)) {
      inetOnFrame(f.type, f.src, f.body, hops);   // internet: gateway hello, channel move, web request / answer
    } else if (f.type == 'R' && f.dst == cfg.id) {   // reply: mid|json
      String b[2];
      splitBar(f.body, b, 2);
      Pending *pd = findPending(b[0].toInt());
      String j = "{\"t\":\"remote\",\"from\":" + q(hexId(f.src)) + ",\"fn\":" + q(p->nick) + ",\"via\":\"" + via +
                 "\",\"rssi\":" + String(rssi) + ",\"p\":" + q(fullPath) + ",\"ms\":" +
                 String(pd ? (long)(millis() - pd->t) : -1) + ",\"body\":" + (b[1].startsWith("{") ? b[1] : q(b[1])) + "}\n";
      if (pd) sendUser(pd->user, j); else toAll(j);
    }
  }

  // relay (multi-hop) when it is not only for me
  if (f.dst != cfg.id && f.ttl > 0) {
    f.ttl--;
    f.path = fullPath;
    relayed++;
    radioSend(f);
  }
}

void onEspNowRecv(const esp_now_recv_info_t *info, const uint8_t *data, int len) {
  if (len > 250) return;
  if (len == 4 && data[0] == 'R' && data[1] == 'P') return;   // radar ping (its CSI is read separately)
  Pkt k;
  memcpy(k.d, data, len);
  k.len = len;
  k.rssi = (info && info->rx_ctrl) ? info->rx_ctrl->rssi : 0;
  if (info && info->src_addr) memcpy(k.mac, info->src_addr, 6); else memset(k.mac, 0, 6);
  k.via = 0;
  enHeard++;
  xQueueSend(pktQueue, &k, 0);
}

// ======================================================================
//  Wi-Fi radar (CSI motion sensing)
//  Selected boards send small pings to each other ~20x per second. Each board
//  reads the Wi-Fi Channel State Information (CSI) of the pings it hears and
//  sends a compact summary per link every 0.5 s to the board that started the
//  radar; the app does the detection. Idea from Espressif esp-csi / ESPectre.
// ======================================================================
#define RADAR_LINKS 6
#define RADAR_SC 52           // used subcarriers of the L-LTF
struct RadarLink {
  uint16_t id = 0;
  uint8_t mac[6] = {0};
  bool hasMac = false;
  float ref[RADAR_SC];
  bool refInit = false;
  uint16_t n = 0;
  float rs = 0, rs2 = 0, ws = 0, ws2 = 0;
  float amp16[16] = {0};
};
RadarLink rlinks[RADAR_LINKS];
bool radarOn = false;
uint16_t radarCtrl = 0;
int radarRate = 20;
String radarIds;
String radarErr;
uint32_t radarUntil = 0, radarLastPing = 0, radarLastReport = 0;
uint8_t radarMacs[RADAR_LINKS][6];

// ---- online radar: 2-second summaries per link, sent with the server reports
struct RAgg { uint16_t rx = 0, tx = 0; float w = 0, j = 0, rs = 0, rssi = 0; int n = 0; };
RAgg ragg[8];
uint32_t raggAt = 0;
struct RRec { uint32_t t; uint16_t rx, tx, w, j; int16_t rs, rssi; };
#define RREC_N 240
RRec rrec[RREC_N];
int rrecHead = 0, rrecCount = 0, rrecSent = 0;
volatile int radarMacN = 0;
struct CsiItem { uint8_t mac[6]; int8_t rssi; uint8_t amp[RADAR_SC]; uint32_t t; };
QueueHandle_t csiQueue;
// Fast radar: boards join the phone's hotspot and stream every CSI measurement (52 sub-channels) to the
// phone by UDP; Bluetooth Long Range listening pauses so Wi-Fi gets the whole radio. The phone's own
// packets are measured too (the phone becomes one end of a sensing line, id FFFF).
#define FAST_PORT 4211        // board -> phone
#define FAST_PING_PORT 4212   // phone -> board (only for its CSI)
#define FAST_DEST() (fastPhoneIp != IPAddress() ? fastPhoneIp : WiFi.gatewayIP())
bool fastOn = false;
String fastSsid, fastPass;
uint32_t fastBegin = 0, fastLastHello = 0, fastLastFlush = 0, fastLastErr = 0;
WiFiUDP fastUdp;
bool fastUdpOpen = false;
uint8_t fastBuf[1400];
int fastLen = 0, fastCount = 0;
uint16_t fastSeq = 0;
uint8_t phoneMac[6];          // the access point we joined (phone hotspot or the room's router) - it sends every packet we receive
bool phoneMacOk = false;
IPAddress fastPhoneIp;         // where the app listens (router mode: the phone's own address; hotspot: the gateway)
uint32_t fastSent = 0;

void csiCallback(void *ctx, wifi_csi_info_t *info) {
  if (!radarOn || !info || !info->buf || info->len < 128) return;
  int idx = -1;
  for (int i = 0; i < radarMacN; i++) if (!memcmp(radarMacs[i], info->mac, 6)) { idx = i; break; }
  if (idx < 0) return;
  CsiItem c;
  memcpy(c.mac, info->mac, 6);
  c.rssi = info->rx_ctrl.rssi;
  c.t = millis();
  const int8_t *b = info->buf;
  int k = 0;
  for (int sc = 1; sc < 64 && k < RADAR_SC; sc++) {
    if (sc >= 27 && sc <= 37) continue;          // guard band
    float im = b[2 * sc], re = b[2 * sc + 1];
    float a = sqrtf(im * im + re * re);
    c.amp[k++] = a > 255 ? 255 : (uint8_t)a;
  }
  xQueueSend(csiQueue, &c, 0);
}

void radarSetPeerRate(const uint8_t *mac, bool fast) {
  if (!esp_now_is_peer_exist(mac)) {
    esp_now_peer_info_t pi = {};
    memcpy(pi.peer_addr, mac, 6);
    pi.channel = 0;
    pi.ifidx = WIFI_IF_STA;
    esp_now_add_peer(&pi);
  }
  esp_now_rate_config_t rc = {};
  // CSI needs OFDM packets; 1 Mbps 802.11b (the long-range default) has none
  rc.phymode = fast ? WIFI_PHY_MODE_HT20 : WIFI_PHY_MODE_11B;
  rc.rate = fast ? WIFI_PHY_RATE_MCS0_LGI : WIFI_PHY_RATE_1M_L;
  esp_now_set_peer_rate_config(mac, &rc);
}

String radarStateJson() {
  return "{\"t\":\"rstate\",\"on\":" + String(radarOn ? 1 : 0) + ",\"ids\":" + q(radarIds) + ",\"rate\":" +
         String(radarRate) + ",\"ctrl\":" + q(hexId(radarCtrl)) + ",\"err\":" + q(radarErr) + ",\"me\":" + q(hexId(cfg.id)) + ",\"fast\":" + String(fastOn ? 1 : 0) +
         ",\"joined\":" + String(fastOn && WiFi.isConnected() ? 1 : 0) + "}\n";
}

void radarStop() {
  if (radarOn) {
    esp_wifi_set_csi(false);
    for (auto &l : rlinks) if (l.hasMac) radarSetPeerRate(l.mac, false);
    uint8_t pr = cfg.wmode == 0 ? WIFI_PROTOCOL_11B : cfg.wmode == 1 ? (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G)
               : (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N);
    esp_wifi_set_protocol(WIFI_IF_STA, pr | WIFI_PROTOCOL_LR);
  }
  radarOn = false;
  radarMacN = 0;
  for (auto &l : rlinks) l = RadarLink();
  if (fastOn) {
    fastOn = false;
    phoneMacOk = false;
    if (fastUdpOpen) { fastUdp.stop(); fastUdpOpen = false; }
    WiFi.disconnect(false, true);          // leave the phone hotspot; linkTask brings our channel back
    radioBusyUntil = millis() + 500;       // Bluetooth Long Range listening resumes
    Serial.println("[radar] fast radar off - back to the long-range mesh");
  }
}

// body: on|ctrl|rate|id,id,...   or   off|ctrl
void spreadSay(const String &m) {
  portENTER_CRITICAL(&spreadMux);
  strncpy(spreadMsg, m.c_str(), sizeof(spreadMsg) - 1);
  spreadMsg[sizeof(spreadMsg) - 1] = 0;
  spreadNew = true;
  portEXIT_CRITICAL(&spreadMux);
  Serial.printf("[spread] %s\n", m.c_str());
}

/** size of the app image in a partition (header + segments + checksum padding + appended SHA) */
size_t appImageSize(const esp_partition_t *part) {
  uint8_t h[24];
  if (esp_partition_read(part, 0, h, sizeof(h)) != ESP_OK || h[0] != 0xE9) return 0;
  size_t off = 24;
  for (int i = 0; i < h[1]; i++) {
    uint8_t sh[8];
    if (esp_partition_read(part, off, sh, 8) != ESP_OK) return 0;
    uint32_t len = sh[4] | sh[5] << 8 | sh[6] << 16 | (uint32_t) sh[7] << 24;
    off += 8 + len;
    if (off > part->size) return 0;
  }
  size_t total = (off & ~(size_t) 15) + 16;
  if (h[23] == 1) total += 32;
  return total <= part->size ? total : 0;
}

String readLineFrom(WiFiClient &c, uint32_t ms) {
  String l;
  uint32_t t0 = millis();
  while (millis() - t0 < ms && c.connected()) {
    while (c.available()) { char ch = c.read(); if (ch == '\n') return l; if (l.length() < 600) l += ch; }
    delay(5);
  }
  return l;
}

/** send this board's firmware to one board (already joined to its hotspot). returns "" or an error */
String spreadOne(const esp_partition_t *part, size_t size, const String &shaHex) {
  WiFiClient c;
  if (!c.connect(WiFi.gatewayIP(), APP_PORT, 5000)) return "no answer on its app port";
  c.setNoDelay(true);
  c.print("AUTH " + cfg.netkey + "\n");
  uint32_t t0 = millis();
  bool authed = false;
  String fwLine;
  while (millis() - t0 < 4000) {
    String l = readLineFrom(c, 1000);
    if (l.indexOf("wrong network key") >= 0) return "different network key";
    if (l.indexOf("\"t\":\"st\"") >= 0) { authed = true; fwLine = l; break; }
  }
  if (!authed) return "login failed";
  if (fwLine.indexOf("\"fw\":\"" FW_VERSION "\"") >= 0) { c.stop(); return "same"; }
  c.print("OTA " + String(size) + " " + shaHex + "\n");
  t0 = millis();
  bool ready = false;
  while (millis() - t0 < 8000) {
    String l = readLineFrom(c, 1000);
    if (l.indexOf("\"st\":\"ready\"") >= 0) { ready = true; break; }
    if (l.indexOf("\"t\":\"err\"") >= 0) return "refused: " + l.substring(0, 120);
  }
  if (!ready) return "not ready (older firmware without over-the-air support? update it by USB once)";
  static uint8_t buf[1460];
  size_t sent = 0, nextSay = 131072;
  while (sent < size) {
    size_t n = min((size_t) sizeof(buf), size - sent);
    if (esp_partition_read(part, sent, buf, n) != ESP_OK) return "cannot read own firmware";
    size_t w = 0;
    uint32_t tw = millis();
    while (w < n) {
      int k = c.write(buf + w, n - w);
      if (k > 0) { w += k; tw = millis(); } else { if (!c.connected() || millis() - tw > 10000) return "connection lost"; delay(2); }
    }
    sent += n;
    while (c.available()) c.read();          // progress lines from the other board
    if (sent >= nextSay) { nextSay += 131072; spreadSay("sending " + String(sent * 100 / size) + "%"); }
  }
  t0 = millis();
  while (millis() - t0 < 30000) {
    String l = readLineFrom(c, 2000);
    if (l.indexOf("\"st\":\"done\"") >= 0) { c.stop(); return ""; }
    if (l.indexOf("\"t\":\"err\"") >= 0) { c.stop(); return l.substring(0, 140); }
    if (!c.connected()) break;
  }
  c.stop();
  return "no confirmation";
}

void spreadTask(void *) {
  const esp_partition_t *part = esp_ota_get_running_partition();
  size_t size = part ? appImageSize(part) : 0;
  if (!size) { spreadSay("✗ cannot read this board's firmware"); spreadBusy = false; vTaskDelete(nullptr); return; }
  // fingerprint of what we send (the receiver checks it)
  Sha256 sh; sh.init();
  static uint8_t buf[2048];
  for (size_t o = 0; o < size; o += sizeof(buf)) {
    size_t n = min((size_t) sizeof(buf), size - o);
    esp_partition_read(part, o, buf, n);
    sh.update(buf, n);
  }
  uint8_t hb[32]; sh.finish(hb);
  char hex[65];
  for (int i = 0; i < 32; i++) sprintf(hex + i * 2, "%02x", hb[i]);
  String shaHex = hex;
  int ok = 0, same = 0, fail = 0;
  String failed;
  // targets: listed ids or every board we hear
  std::vector<uint16_t> ids;
  if (spreadTargets == "ALL") { for (auto &p : peers) if (p.id && p.ssid.length() && !(millis() - p.lastSeen > 60000)) ids.push_back(p.id); }
  else {
    int st = 0;
    while (st < (int) spreadTargets.length()) {
      int cpos = spreadTargets.indexOf(',', st);
      String id = cpos < 0 ? spreadTargets.substring(st) : spreadTargets.substring(st, cpos);
      st = cpos < 0 ? spreadTargets.length() : cpos + 1;
      uint16_t v = parseId(id);
      if (v && v != cfg.id) ids.push_back(v);
    }
  }
  if (ids.empty()) { spreadSay("✗ no other boards heard"); spreadBusy = false; vTaskDelete(nullptr); return; }
  spreadSay("firmware " FW_VERSION ", " + String(size / 1024) + " KB -> " + String(ids.size()) + " board(s)");
  for (uint16_t id : ids) {
    Peer *p = findPeer(id, false);
    String name = hexId(id);
    if (!p || !p->ssid.length()) { fail++; failed += name + " (not heard) "; continue; }
    spreadSay(name + ": joining its Wi-Fi");
    radioBusyUntil = millis() + 120000;
    WiFi.disconnect(false, false);
    delay(200);
    WiFi.begin(p->ssid.c_str(), cfg.pass.length() >= 8 ? cfg.pass.c_str() : nullptr);
    uint32_t t0 = millis();
    while (!WiFi.isConnected() && millis() - t0 < 20000) delay(100);
    if (!WiFi.isConnected()) { fail++; failed += name + " (cannot join) "; spreadSay(name + ": ✗ cannot join its Wi-Fi"); continue; }
    spreadSay(name + ": connected, sending firmware");
    String e = spreadOne(part, size, shaHex);
    if (e == "same") { same++; spreadSay(name + ": already " FW_VERSION); }
    else if (e.length()) { fail++; failed += name + " "; spreadSay(name + ": ✗ " + e); }
    else { ok++; spreadSay(name + ": ✓ updated - restarting"); }
    WiFi.disconnect(false, true);
    delay(500);
  }
  radioBusyUntil = millis() + 500;
  spreadSay("finished: " + String(ok) + " updated, " + String(same) + " already up to date, " + String(fail) + " failed" +
            (failed.length() ? " (" + failed + ")" : ""));
  spreadBusy = false;
  vTaskDelete(nullptr);
}

String unhex(const String &h) {
  String o;
  for (int i = 0; i + 1 < (int)h.length(); i += 2) o += (char) strtoul(h.substring(i, i + 2).c_str(), nullptr, 16);
  return o;
}

// ---- network log: the last ~3 KB of internet / server messages, for the app (LOG command)
char nlogBuf[3072];
size_t nlogLen = 0;
portMUX_TYPE nlogMux = portMUX_INITIALIZER_UNLOCKED;
void nlog(const char *fmt, ...) {
  char line[240];
  int k = snprintf(line, sizeof(line), "%lus ", (unsigned long) (millis() / 1000));
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(line + k, sizeof(line) - k, fmt, ap);
  va_end(ap);
  Serial.print(line);
  size_t n = strlen(line);
  if (!n) return;
  if (line[n - 1] != '\n' && n < sizeof(line) - 1) { line[n++] = '\n'; line[n] = 0; }
  portENTER_CRITICAL(&nlogMux);
  if (nlogLen + n >= sizeof(nlogBuf)) {
    size_t drop = nlogLen + n - sizeof(nlogBuf) + 256;
    if (drop > nlogLen) drop = nlogLen;
    memmove(nlogBuf, nlogBuf + drop, nlogLen - drop);
    nlogLen -= drop;
  }
  memcpy(nlogBuf + nlogLen, line, n);
  nlogLen += n;
  portEXIT_CRITICAL(&nlogMux);
}

String nlogText();
String logLines() { String s = nlogText(); s.replace("\n", "¶"); return s; }   // JSON keeps no newlines: the app splits on ¶

String nlogText() {
  portENTER_CRITICAL(&nlogMux);
  String s;
  s.reserve(nlogLen + 1);
  for (size_t i = 0; i < nlogLen; i++) s += nlogBuf[i];
  portEXIT_CRITICAL(&nlogMux);
  return s;
}

// ======================================================================
//  Internet gateway
//   One board joins a router (NET on). Then:
//   - phones on THAT board's hotspot get the whole internet (NAT), like a normal Wi-Fi
//   - phones on any other board fetch web pages through the board network
//     (ESP-NOW / ESP-NOW LR / Bluetooth LR) inside the app: WEB / WEBRE
//   Frames: G gateway hello "ssid|ch|ok|rssi" · K channel move "ch|X"
//           W request "rid|q|i|n|link|part" or resend "rid|r|i,i,.." · V answer "rid|m|..", "rid|d|i|b64", "rid|e|msg"
// ======================================================================
uint32_t gwLastHello = 0, gwJoinAt = 0;
int deferredCh = 0;
uint32_t deferredChAt = 0;

#define WEB_CHUNK 120
#define WEB_MAX 49152
#define WEB_BITS (WEB_MAX / WEB_CHUNK / 8 + 2)
struct WebJob {
  volatile int state = 0;        // 0 free, 4 collecting the request, 1 fetching, 2 sending, 3 failed
  uint16_t rid = 0, from = 0;    // from: board that asked (0 = a phone on this board)
  int user = -1, link = 0;       // link 0 auto 1 BT LR 2 ESP-NOW 3 ESP-NOW LR
  String url, parts[4];
  int reqN = 0, reqGot = 0;
  uint8_t *buf = nullptr;
  size_t len = 0, cap = 0;
  int status = 0, n = 0, next = 0;
  bool trunc = false, metaSent = false;
  String ctype, err;
  uint8_t want[WEB_BITS];
  uint32_t lastSend = 0, doneAt = 0, t0 = 0;
};
WebJob job;

struct WebWait { uint16_t rid = 0; int user = -1; uint16_t gw = 0; int link = 0; uint32_t t = 0; };
WebWait webWait[4];

String webJ(uint16_t rid, const String &rest) { return "{\"t\":\"web\",\"rid\":" + String(rid) + "," + rest + "}\n"; }

void naptSet(bool on) {
  naptOn = on;
  esp_netif_t *ap = esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
  if (!ap) return;
  esp_err_t e = on ? esp_netif_napt_enable(ap) : esp_netif_napt_disable(ap);
  nlog("[net] sharing internet on our hotspot: %s (%s)\n", on ? "on" : "off", esp_err_to_name(e));
}

/** called at the end of startWifi: hand out a real DNS server to phones, rejoin the router */
void inetStartWifi() {
  esp_netif_t *ap = esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
  if (ap) {
    esp_netif_dns_info_t d = {};
    d.ip.type = ESP_IPADDR_TYPE_V4;
    d.ip.u_addr.ip4.addr = ESP_IP4TOADDR(8, 8, 8, 8);
    esp_netif_dhcps_stop(ap);
    esp_netif_set_dns_info(ap, ESP_NETIF_DNS_MAIN, &d);
    uint8_t opt = 1;
    esp_netif_dhcps_option(ap, ESP_NETIF_OP_SET, ESP_NETIF_DOMAIN_NAME_SERVER, &opt, sizeof(opt));
    esp_netif_dhcps_start(ap);
  }
  naptOn = false;
  gwOnline = false; gwChecked = false;
  gwJoinAt = 0;   // inetTask joins the router
}

void gwCheckTask(void *) {
  HTTPClient h;
  WiFiClient c;
  bool ok = false;
  if (h.begin(c, "http://connectivitycheck.gstatic.com/generate_204")) {
    h.setTimeout(8000);
    int code = h.GET();
    ok = code == 204 || code == 200;
    gwErr = ok ? "" : (code > 0 ? "router answered " + String(code) + " (login page?)" : "router has no internet (" + h.errorToString(code) + ")");
    h.end();
  }
  gwOnline = ok;
  gwChecking = false;
  nlog("[net] internet check: %s\n", ok ? "OK" : gwErr.c_str());
  vTaskDelete(nullptr);
}

String netJson() {
  return "{\"t\":\"net\",\"on\":" + String(gwOn ? 1 : 0) + ",\"ssid\":" + q(gwSsid) + ",\"up\":" + String(gwOn && WiFi.isConnected() ? 1 : 0) +
         ",\"ok\":" + String(gwOnline ? 1 : 0) + ",\"ch\":" + String(cfg.ch) + ",\"err\":" + q(gwErr) + "}\n";
}

void inetCommand(int u, const String &rest) {
  String a = rest, b = "", c = "";
  int s1 = rest.indexOf(' ');
  if (s1 > 0) { a = rest.substring(0, s1); b = rest.substring(s1 + 1); }
  int s2 = b.indexOf(' ');
  if (s2 > 0) { c = b.substring(s2 + 1); b = b.substring(0, s2); }
  if (a == "on") {
    if (!cfg.wifiOn) { sendUser(u, err("turn Wi-Fi on first (Far mode off)")); return; }
    String ss = unhex(b), pw = unhex(c);
    if (!ss.length()) { sendUser(u, err("use: NET on <ssidhex> <passhex>")); return; }
    if (radarOn) radarStop();
    int ch = 0, nn = WiFi.scanNetworks();
    for (int i = 0; i < nn; i++) if (WiFi.SSID(i) == ss) { ch = WiFi.channel(i); break; }
    WiFi.scanDelete();
    if (!ch) { sendUser(u, err("\"" + ss + "\" not found by this board - is it 2.4 GHz and near?")); return; }
    if (ch != cfg.ch) {   // every board moves to the router's channel, so ESP-NOW keeps working
      for (int i = 0; i < 3; i++) { sendNew('K', 0, "ch|" + String(ch)); delay(40); }
      cfg.ch = ch; prefs.putInt("ch", ch);
      sendUser(u, info("all boards move to channel " + String(ch) + " (the router's channel)"));
    }
    gwOn = true; gwSsid = ss; gwPass = pw; gwErr = "";
    prefs.putBool("gw", true); prefs.putString("gwssid", ss); prefs.putString("gwpass", pw);
    nearTarget = 0;
    WiFi.disconnect(false, false);
    gwJoinAt = 0; gwOnline = false; gwChecked = false;
    sendUser(u, netJson());
  } else if (a == "off") {
    gwOn = false; gwOnline = false; gwErr = "";
    prefs.putBool("gw", false);
    WiFi.disconnect(false, false);
    if (naptOn) naptSet(false);
    sendUser(u, netJson());
  } else if (a == "srv") {   // NET srv <url> <key>
    String url = b, key = c;
    url.trim(); key.trim();
    while (url.endsWith("/")) url.remove(url.length() - 1);
    if (url.length() && !url.startsWith("http")) url = "https://" + url;
    srvUrl = url; srvKey = key; srvErr = ""; srvOk = false;
    prefs.putString("srv", url); prefs.putString("skey", key);
    for (int i = 0; i < 2; i++) { sendNew('K', 0, "srv|" + url + "|" + key); delay(30); }
    sendUser(u, info(url.length() ? "online server set on all boards: " + url : "online server removed"));
    sendUser(u, netJson());
  } else sendUser(u, netJson());
}

// ---------------- online server: the internet board reports every minute and runs the server's commands
int srvUser = -1;
volatile bool srvDone = false;
String srvBody, srvResp;
int srvCode = 0;
uint32_t srvLast = 0, srvFastUntil = 0, srvScanAt = 0, srvSpreadAt = 0;

bool srvPlain = false;   // not enough memory for https: report over plain http

String srvReportUrl() {
  String u = srvUrl + "/api/v1/c3/report";
  if (srvPlain && u.startsWith("https://")) u = "http://" + u.substring(8);
  return u;
}

void srvWork() {
  HTTPClient h;
  WiFiClientSecure *sec = nullptr;
  WiFiClient plain;
  String url = srvReportUrl();
  bool ok;
  if (url.startsWith("https://")) { sec = new WiFiClientSecure(); sec->setInsecure(); sec->setHandshakeTimeout(20); sec->setTimeout(20); ok = h.begin(*sec, url); }
  else ok = h.begin(plain, url);
  srvCode = -1; srvResp = "";
  nlog("[srv] report %d to %s (%u bytes)\n", srvTries, url.c_str(), (unsigned) srvBody.length());
  uint32_t heap0 = ESP.getFreeHeap() / 1024, blk0 = ESP.getMaxAllocHeap() / 1024;
  if (ok) {
    h.setConnectTimeout(12000);
    h.setTimeout(15000);
    h.addHeader("Content-Type", "application/json");
    h.addHeader("X-C3-Key", srvKey);
    srvCode = h.POST(srvBody);
    if (srvCode > 0) srvResp = h.getString();
    else {
      char tls[90] = "";
      if (sec) sec->lastError(tls, sizeof(tls));
      srvResp = h.errorToString(srvCode) + (tls[0] ? String(" - ") + tls : String("")) + " (heap " + String(heap0) + " KB, block " + String(blk0) + " KB)";
    }
    h.end();
  }
  if (sec) delete sec;
  srvBody = "";
  srvDone = true;
}

void srvTask(void *) {
  srvWork();
  vTaskDelete(nullptr);
}

/** the commands in {"cmds":["GET","MSG 0 hi"]} */
int srvCmds(const String &r, String *out, int max) {
  int p = r.indexOf("\"cmds\"");
  if (p < 0) return 0;
  p = r.indexOf('[', p);
  if (p < 0) return 0;
  int n = 0;
  for (int i = p + 1; i < (int) r.length() && n < max; i++) {
    char ch = r[i];
    if (ch == ']') break;
    if (ch != '"') continue;
    String s;
    for (i++; i < (int) r.length() && r[i] != '"'; i++) {
      if (r[i] == '\\' && i + 1 < (int) r.length()) { i++; s += r[i] == 'n' ? ' ' : r[i]; }
      else s += r[i];
    }
    out[n++] = s;
  }
  return n;
}

void otaUrlTask(void *arg) {
  String *u = (String *) arg;
  String url = *u;
  delete u;
  HTTPClient h;
  WiFiClientSecure *sec = new WiFiClientSecure();
  sec->setInsecure();
  String res = "";
  if (!h.begin(*sec, url)) res = "bad address";
  else {
    h.setFollowRedirects(HTTPC_STRICT_FOLLOW_REDIRECTS);
    h.setTimeout(20000);
    int code = h.GET();
    int size = h.getSize();
    if (code != 200) res = "download failed (" + String(code) + ")";
    else if (size < 100000) res = "download has no size";
    else if (!Update.begin(size)) res = String("no room: ") + Update.errorString();
    else {
      spreadSay("⬇ downloading firmware (" + String(size / 1024) + " KB) from the internet…");
      size_t w = Update.writeStream(*h.getStreamPtr());
      if (w != (size_t) size) { Update.abort(); res = "download cut at " + String(w / 1024) + " KB"; }
      else if (!Update.end(true)) res = String("update failed: ") + Update.errorString();
    }
    h.end();
  }
  delete sec;
  if (res.length()) { spreadSay("✗ " + res); otaUser = -1; spreadBusy = false; vTaskDelete(nullptr); return; }
  spreadSay("✓ new firmware installed - restarting");
  deferredRestart = true; deferredAt = millis();
  vTaskDelete(nullptr);
}

void otaFromUrl(int u, const String &rest) {
  if (!WiFi.isConnected()) { sendUser(u, err("this board has no internet (🌐 Net)")); return; }
  if (spreadBusy || otaUser >= 0) { sendUser(u, err("busy with another update")); return; }
  String url = rest, after = "";
  int sp = rest.indexOf(' ');
  if (sp > 0) { url = rest.substring(0, sp); after = rest.substring(sp + 1); }
  if (!url.length()) url = "https://github.com/3dworldfreenow/esp32c3/releases/download/latest/C3_Control-app.bin";
  prefs.putBool("spreadAfter", after == "spread");
  if (radarOn) radarStop();
  otaUser = 99;   // radio stays quiet for the download (Bluetooth Long Range listening pauses)
  spreadBusy = true;
  xTaskCreate(otaUrlTask, "otaurl", 12288, new String(url), 1, nullptr);
  sendUser(u, info("downloading firmware from the internet" + String(after == "spread" ? ", then updating every board" : "")));
}

void srvLoop() {
  uint32_t now = millis();
  if (srvDone) {
    srvDone = false; srvBusy = false;
    srvOk = srvCode >= 200 && srvCode < 300;
    radioBusyUntil = millis();
    if (srvOk && rrecSent) { rrecCount -= min(rrecSent, rrecCount); rrecSent = 0; }   // the server has them
    nlog("[srv] report %d: %d in %lu ms - %s\n", srvTries, srvCode, (unsigned long) (now - srvStart), srvResp.substring(0, 120).c_str());
    srvErr = srvOk ? "" : (srvCode > 0 ? "server answered " + String(srvCode) : srvResp.substring(0, 150));
    if (!srvOk && srvPlain && (srvCode == 301 || srvCode == 302 || srvCode == 307 || srvCode == 308))
      srvErr = "server sends plain http to https - allow /api/v1/c3/ over http on the server (board has too little memory for https)";
    // https failed with little memory: next time use plain http
    if (!srvOk && !srvPlain && srvCode < 0 && srvUrl.startsWith("https://") && ESP.getMaxAllocHeap() < 45000) {
      srvPlain = true;
      srvErr += " - trying plain http next";
      srvLast = 0;
    }
    if (!srvOk) nlog("[srv] report failed: %s\n", srvErr.c_str());
    if (srvOk) {
      String cmds[8];
      int n = srvCmds(srvResp, cmds, 8);
      if (n) srvFastUntil = now + 120000;   // someone is using it: report every 5 s for 2 minutes
      for (int i = 0; i < n; i++) {
        nlog("[srv] command: %s\n", cmds[i].c_str());
        if (srvUser >= 0) handleCommand(srvUser, cmds[i]);
      }
    }
    srvResp = "";
  }
  // after a firmware download with "spread": give the network a minute, then update the others
  if (srvSpreadAt && (int32_t) (now - srvSpreadAt) > 0 && WiFi.isConnected() && !spreadBusy) {
    srvSpreadAt = 0;
    spreadTargets = "ALL"; spreadBusy = true; nearTarget = 0;
    xTaskCreate(spreadTask, "spread", 8192, nullptr, 1, nullptr);
  }
  if (!srvUrl.length() || !srvKey.length() || !gwOn || !WiFi.isConnected() || srvBusy || spreadBusy || otaUser >= 0) return;
  if (now - srvLast < (now < srvFastUntil ? 5000u : 60000u) && srvLast) return;
  srvLast = now;
  if (srvUser < 0 || users[srvUser].kind != 3) {
    srvUser = newUser(3);
    if (srvUser < 0) return;
    users[srvUser].authed = true;
    users[srvUser].name = "server";
  }
  String st = statusJson(srvUser);
  st.trim();
  String out = srvOut;
  srvOut = "";
  out.trim();
  out.replace("\n", ",");
  String body = "{\"board\":" + q(hexId(cfg.id)) + ",\"fw\":\"" FW_VERSION "\",\"kind\":\"st\",\"data\":" + st + ",\"out\":[" + out + "]";
  if (!srvScanAt || now - srvScanAt > 600000) {   // Wi-Fi analyser every 10 minutes
    srvScanAt = now;
    String sc = wifiScanJson();
    sc.trim();
    body += ",\"scan\":" + sc;
  }
  if (rrecCount) body += ",\"radar\":\"" + radarRecs(now) + "\"";
  body += ",\"rstate\":{\"on\":" + String(radarOn ? 1 : 0) + ",\"ids\":" + q(radarIds) + ",\"keep\":" + q(radarKeepIds) +
          ",\"rate\":" + String(radarRate) + ",\"ctrl\":" + q(hexId(radarCtrl)) + ",\"err\":" + q(radarErr) + "}";
  srvBody = body + "}";
  srvBusy = true;
  srvStart = now;
  srvTries++;
  radioBusyUntil = millis() + 20000;   // Bluetooth Long Range listening pauses: the radio is ours for the upload
  bool tls = srvReportUrl().startsWith("https://");
  if (tls && ESP.getMaxAllocHeap() < 30000) {   // no room for https at all: go plain right away
    srvPlain = true; tls = false;
    nlog("[srv] only %u KB in one block - using plain http\n", (unsigned) (ESP.getMaxAllocHeap() / 1024));
  }
  if (xTaskCreate(srvTask, "srv", tls ? 9216 : 5120, nullptr, 1, nullptr) != pdPASS) {
    nlog("[srv] no memory for a task (free %u KB, block %u KB) - sending from the main loop\n",
         (unsigned) (ESP.getFreeHeap() / 1024), (unsigned) (ESP.getMaxAllocHeap() / 1024));
    if (tls) { srvPlain = true; srvBusy = false; srvBody = ""; srvLast = 0; srvErr = "too little memory for https - trying plain http"; return; }
    srvWork();   // plain http fits the main loop's stack
  }
}

class JobStream : public Stream {
 public:
  size_t write(uint8_t c) override { return write(&c, 1); }
  size_t write(const uint8_t *b, size_t n) override {
    size_t room = job.cap - job.len, k = n < room ? n : room;
    if (k) { memcpy(job.buf + job.len, b, k); job.len += k; }
    if (k < n) job.trunc = true;
    return k;
  }
  int available() override { return 0; }
  int read() override { return -1; }
  int peek() override { return -1; }
  void flush() override { }
};

void webTask(void *) {
  HTTPClient http;
  WiFiClient plain;
  WiFiClientSecure *sec = nullptr;
  bool ok;
  if (job.url.startsWith("https://")) { sec = new WiFiClientSecure(); sec->setInsecure(); sec->setHandshakeTimeout(20); ok = http.begin(*sec, job.url); }
  else ok = http.begin(plain, job.url);
  if (!ok) job.err = "bad web address";
  else {
    http.setFollowRedirects(HTTPC_STRICT_FOLLOW_REDIRECTS);
    http.setTimeout(12000);
    http.setUserAgent("C3Control/" FW_VERSION);
    const char *hk[] = {"Content-Type"};
    http.collectHeaders(hk, 1);
    int code = http.GET();
    if (code <= 0) job.err = "fetch failed: " + http.errorToString(code);
    else {
      job.status = code;
      job.ctype = http.header("Content-Type").substring(0, 40);
      int clen = http.getSize();
      size_t cap = (clen >= 0 && clen < WEB_MAX) ? (size_t) clen : (size_t) WEB_MAX;
      size_t room = ESP.getMaxAllocHeap();
      room = room > 24576 ? room - 16384 : 4096;
      if (cap > room) cap = room;
      job.buf = (uint8_t *) malloc(cap ? cap : 1);
      job.cap = job.buf ? cap : 0;
      if (cap) {
        JobStream js;
        int r = http.writeToStream(&js);
        if (r < 0 && !job.trunc && job.len == 0) job.err = "read failed: " + http.errorToString(r);
      }
    }
    http.end();
  }
  if (sec) delete sec;
  job.n = (job.len + WEB_CHUNK - 1) / WEB_CHUNK;
  memset(job.want, 0, sizeof(job.want));
  for (int i = 0; i < job.n; i++) job.want[i >> 3] |= 1 << (i & 7);
  job.next = 0; job.metaSent = false; job.doneAt = 0;
  nlog("[net] fetched %s: %d, %u bytes in %lu ms%s\n", job.url.c_str(), job.status, (unsigned) job.len,
                (unsigned long) (millis() - job.t0), job.err.length() ? (" - " + job.err).c_str() : "");
  job.state = job.err.length() ? 3 : 2;
  vTaskDelete(nullptr);
}

void jobFree() {
  if (job.buf) free(job.buf);
  job.buf = nullptr; job.len = job.cap = 0;
  job.state = 0;
}

bool jobBusy() {
  if (job.state == 1) return true;
  if (job.state == 4) return millis() - job.t0 < 5000;
  if (job.state == 2) {   // finished sending and nobody asked again for a while -> free
    bool left = false;
    for (int i = 0; i < WEB_BITS; i++) if (job.want[i]) left = true;
    return left || millis() - job.lastSend < 3000;
  }
  return false;
}

void sendV(uint16_t dst, int link, const String &body) {
  Frame f;
  f.type = 'V'; f.src = cfg.id; f.dst = dst; f.mid = ++msgCounter; f.ttl = MAX_TTL; f.path = hexId(cfg.id); f.body = body;
  markSeen(cfg.id, f.mid);
  forceLink = link; radioSend(f); forceLink = 0;
}

void sendW(uint16_t dst, int link, const String &body) {
  Frame f;
  f.type = 'W'; f.src = cfg.id; f.dst = dst; f.mid = ++msgCounter; f.ttl = MAX_TTL; f.path = hexId(cfg.id); f.body = body;
  markSeen(cfg.id, f.mid);
  forceLink = link; radioSend(f); forceLink = 0;
}

void jobStart(uint16_t rid, uint16_t from, int user, int link, const String &url) {
  if (jobBusy()) {
    String m = "the internet board is busy with another page - try again in a moment";
    if (from) sendV(from, link, String(rid) + "|e|" + m); else sendUser(user, webJ(rid, "\"err\":" + q(m)));
    return;
  }
  jobFree();
  if (!gwOn || !WiFi.isConnected()) {
    String m = "this board lost its internet router";
    if (from) sendV(from, link, String(rid) + "|e|" + m); else sendUser(user, webJ(rid, "\"err\":" + q(m)));
    return;
  }
  job.rid = rid; job.from = from; job.user = user; job.link = link; job.url = url;
  job.status = 0; job.trunc = false; job.ctype = ""; job.err = ""; job.t0 = millis();
  job.state = 1;
  radioBusyUntil = millis() + 20000;
  if (xTaskCreate(webTask, "web", 16384, nullptr, 1, nullptr) != pdPASS) { job.err = "no memory"; job.state = 3; }
}

/** WEB <rid> <auto|en|lr|bt> <url> */
void webCommand(int u, const String &rest) {
  int s1 = rest.indexOf(' '), s2 = s1 > 0 ? rest.indexOf(' ', s1 + 1) : -1;
  if (s1 < 0 || s2 < 0) { sendUser(u, err("use: WEB <rid> <auto|en|lr|bt> <url>")); return; }
  uint16_t rid = rest.substring(0, s1).toInt();
  String code = rest.substring(s1 + 1, s2), url = rest.substring(s2 + 1);
  int lk = code == "auto" ? 0 : linkFromCode(code);
  if (lk == 4) lk = 0;
  if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
  if (gwOn && WiFi.isConnected()) {   // this board has the internet itself
    sendUser(u, webJ(rid, "\"st\":\"fetch\",\"gw\":" + q(hexId(cfg.id)) + ",\"hops\":0"));
    jobStart(rid, 0, u, 0, url);
    return;
  }
  Peer *g = nullptr;
  for (auto &p : peers) {
    if (!p.id || !p.gwSeen || millis() - p.gwSeen > 35000) continue;
    if (!g || (p.gwOk && !g->gwOk) || (p.gwOk == g->gwOk && p.hops < g->hops)) g = &p;
  }
  if (!g) { sendUser(u, webJ(rid, "\"err\":\"no board has internet - open 🌐 Internet and connect one board to a router\"")); return; }
  int slot = 0;
  for (int i = 0; i < 4; i++) if (webWait[i].t < webWait[slot].t) slot = i;
  webWait[slot] = {rid, u, g->id, lk, millis()};
  int n = (url.length() + 149) / 150;
  if (n > 4) { sendUser(u, webJ(rid, "\"err\":\"web address too long\"")); return; }
  for (int i = 0; i < n; i++) sendW(g->id, lk, String(rid) + "|q|" + String(i) + "|" + String(n) + "|" + String(lk) + "|" + url.substring(i * 150, min((int) url.length(), (i + 1) * 150)));
  sendUser(u, webJ(rid, "\"st\":\"sent\",\"gw\":" + q(hexId(g->id)) + ",\"hops\":" + String(g->hops)));
}

void markWant(const String &list) {
  int start = 0;
  while (start < (int) list.length()) {
    int c = list.indexOf(',', start);
    String s = c < 0 ? list.substring(start) : list.substring(start, c);
    start = c < 0 ? list.length() : c + 1;
    int i = s.toInt();
    if (s == "m" || i < 0) job.metaSent = false;
    else if (s.length() && i < job.n) job.want[i >> 3] |= 1 << (i & 7);
  }
  job.doneAt = 0; job.next = 0;
}

/** WEBRE <rid> <i,i,..|m> */
void webResend(int u, const String &rest) {
  int s1 = rest.indexOf(' ');
  if (s1 < 0) return;
  uint16_t rid = rest.substring(0, s1).toInt();
  String list = rest.substring(s1 + 1);
  if (job.from == 0 && job.rid == rid && job.state == 2) { markWant(list); return; }
  for (auto &w : webWait) if (w.rid == rid && w.gw) { sendW(w.gw, w.link, String(rid) + "|r|" + list); w.t = millis(); return; }
}

void inetOnFrame(char type, uint16_t src, const String &body, int hops) {
  Peer *p = findPeer(src, false);
  if (type == 'G') {   // gateway hello: ssid|ch|ok|rssi
    String b[4];
    if (splitBar(body, b, 4) < 3 || !p) return;
    p->gwSeen = millis(); p->gwSsid = b[0]; p->gwCh = b[1].toInt(); p->gwOk = b[2] == "1";
    if (!gwOn && !fastOn && !spreadBusy && p->gwCh >= 1 && p->gwCh <= 13 && p->gwCh != cfg.ch && !deferredCh) {
      deferredCh = p->gwCh; deferredChAt = millis();   // follow the internet board's channel
    }
    return;
  }
  if (type == 'K' && body.startsWith("srv|")) {   // srv|url|key: online server for whichever board has internet
    String b[3];
    if (splitBar(body, b, 3) == 3 && (b[1] != srvUrl || b[2] != srvKey)) {
      srvUrl = b[1]; srvKey = b[2];
      prefs.putString("srv", srvUrl); prefs.putString("skey", srvKey);
    }
    return;
  }
  if (type == 'K') {   // ch|X
    String b[2];
    if (splitBar(body, b, 2) == 2 && b[0] == "ch") {
      int ch = b[1].toInt();
      if (!gwOn && !fastOn && ch >= 1 && ch <= 13 && ch != cfg.ch) { deferredCh = ch; deferredChAt = millis(); }
    }
    return;
  }
  if (type == 'W') {
    String b[6];
    int nb = splitBar(body, b, 6);
    uint16_t rid = b[0].toInt();
    if (nb >= 3 && b[1] == "r") {
      if (job.from == src && job.rid == rid && job.state == 2) markWant(b[2]);
      return;
    }
    if (nb < 6 || b[1] != "q") return;
    int i = b[2].toInt(), n = b[3].toInt(), lk = b[4].toInt();
    if (n < 1 || n > 4 || i < 0 || i >= n) return;
    if (!(job.state == 4 && job.from == src && job.rid == rid)) {
      if (jobBusy()) { sendV(src, lk, String(rid) + "|e|the internet board is busy - try again in a moment"); return; }
      jobFree();
      job.state = 4; job.from = src; job.rid = rid; job.reqN = n; job.reqGot = 0; job.t0 = millis();
      for (auto &s : job.parts) s = "";
    }
    if (!job.parts[i].length()) { job.parts[i] = b[5]; job.reqGot++; }
    if (job.reqGot >= job.reqN) {
      String url;
      for (int k = 0; k < job.reqN; k++) url += job.parts[k];
      job.state = 0;
      jobStart(rid, src, -1, lk, url);
    }
    return;
  }
  if (type == 'V') {   // answer for a phone on this board
    String b[4];
    int nb = splitBar(body, b, 4);
    uint16_t rid = b[0].toInt();
    WebWait *w = nullptr;
    for (auto &x : webWait) if (x.rid == rid && x.gw == src) w = &x;
    if (!w || nb < 3) return;
    w->t = millis();
    if (b[1] == "d" && nb == 4) sendUser(w->user, webJ(rid, "\"i\":" + b[2] + ",\"d\":" + q(b[3])));
    else if (b[1] == "m") {   // rid|m|status|len,n,trunc,ctype
      String m[4];
      splitBar(nb == 4 ? b[3] : String(""), m, 4);
      sendUser(w->user, webJ(rid, "\"m\":1,\"st\":" + b[2] + ",\"len\":" + m[0] + ",\"n\":" + m[1] + ",\"tr\":" + (m[2].length() ? m[2] : String("0")) +
                                  ",\"ct\":" + q(m[3]) + ",\"gw\":" + q(hexId(src)) + ",\"hops\":" + String(hops)));
    }
    else if (b[1] == "e") sendUser(w->user, webJ(rid, "\"err\":" + q(nb == 4 ? b[2] + "|" + b[3] : b[2])));
  }
}

void inetTask() {
  uint32_t now = millis();
  srvLoop();
  // RADAR keep: (re)start and refresh the radar by ourselves - no phone needed
  if (radarKeepIds.length() && !fastOn && !spreadBusy && otaUser < 0 && (!radarOn || now - radarKeepAt > 120000) && now > 15000) {
    radarKeepAt = now;
    String body = "on|" + hexId(cfg.id) + "|" + radarKeepRate + "|" + radarKeepIds;
    sendNew('Z', 0, body);
    radarApply(body);
  }
  // built-in router: the board that can see it becomes the internet board (checked at start, then every 10 min)
  if (gwAuto && !gwOn && !fastOn && !spreadBusy && (int32_t) (now - gwAutoAt) > 0) {
    gwAutoAt = now + 600000;
    int ch = 0, best = -200, nn = WiFi.scanNetworks();
    for (int i = 0; i < nn; i++) if (WiFi.SSID(i) == defGwSsid && WiFi.RSSI(i) > best) { best = WiFi.RSSI(i); ch = WiFi.channel(i); }
    WiFi.scanDelete();
    nlog("[net] built-in router \"%s\": %s\n", defGwSsid.c_str(), ch ? ("seen, " + String(best) + " dBm").c_str() : "not seen");
    if (ch && best > -85) {
      gwAuto = false;
      gwOn = true; gwSsid = defGwSsid; gwPass = defGwPass; gwErr = "";
      prefs.putBool("gw", true); prefs.putString("gwssid", gwSsid); prefs.putString("gwpass", gwPass);
      if (ch != cfg.ch) { for (int i = 0; i < 3; i++) { sendNew('K', 0, "ch|" + String(ch)); delay(40); } cfg.ch = ch; prefs.putInt("ch", ch); }
      gwJoinAt = 0;
    }
  }
  bool up = WiFi.isConnected() && WiFi.localIP() != IPAddress();
  if (up != naptOn) naptSet(up);   // share whatever upstream we have with phones on our hotspot

  if (gwOn && !fastOn && !spreadBusy) {
    if (!WiFi.isConnected() && (gwJoinAt == 0 || now - gwJoinAt > 20000)) {
      gwJoinAt = now;
      gwOnline = false; gwChecked = false;
      nearTarget = 0;
      // a real router: allow fast 802.11n on the router side
      esp_wifi_set_protocol(WIFI_IF_STA, WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N | WIFI_PROTOCOL_LR);
      WiFi.disconnect(false, false);
      WiFi.begin(gwSsid.c_str(), gwPass.length() >= 8 ? gwPass.c_str() : nullptr);
      nlog("[net] joining router \"%s\"\n", gwSsid.c_str());
    }
    if (up) {
      if (WiFi.channel() != cfg.ch && WiFi.channel() >= 1 && WiFi.channel() <= 13) { cfg.ch = WiFi.channel(); prefs.putInt("ch", cfg.ch); }
      if (!gwChecked && !gwChecking) {
        gwChecked = true; gwChecking = true;
        if (xTaskCreate(gwCheckTask, "netchk", 4096, nullptr, 1, nullptr) != pdPASS) {   // no memory for a task: check right here
          HTTPClient hc; WiFiClient cc;
          hc.setConnectTimeout(4000); hc.setTimeout(4000);
          int code = hc.begin(cc, "http://connectivitycheck.gstatic.com/generate_204") ? hc.GET() : -1;
          hc.end();
          gwOnline = code == 204 || code == 200;
          gwErr = gwOnline ? "" : "internet check failed (" + String(code) + ")";
          gwChecking = false;
          nlog("[net] internet check (main loop): %d\n", code);
        }
      }
      if (now - gwLastHello > 10000) {
        gwLastHello = now;
        sendNew('G', 0, gwSsid + "|" + String(WiFi.channel()) + "|" + String(gwOnline ? 1 : 0) + "|" + String(WiFi.RSSI()));
      }
    }
  }

  // web answer: send meta + parts at a pace the link can carry
  if (job.state == 3) {
    if (job.from) sendV(job.from, job.link, String(job.rid) + "|e|" + job.err);
    else sendUser(job.user, webJ(job.rid, "\"err\":" + q(job.err)));
    jobFree();
  } else if (job.state == 2) {
    uint32_t gap = job.from == 0 ? (job.user >= 0 && users[job.user].kind == 2 ? 2 : 14)
                 : job.link == 1 ? 45 : job.link == 3 ? 20 : 10;
    if (now - job.lastSend >= gap) {
      job.lastSend = now;
      if (!job.metaSent) {
        job.metaSent = true;
        if (job.from) sendV(job.from, job.link, String(job.rid) + "|m|" + String(job.status) + "|" + String(job.len) + "|" + String(job.n) + "|" +
                                            String(job.trunc ? 1 : 0) + "|" + job.ctype);
        else sendUser(job.user, webJ(job.rid, "\"m\":1,\"st\":" + String(job.status) + ",\"len\":" + String(job.len) + ",\"n\":" + String(job.n) +
                                               ",\"tr\":" + String(job.trunc ? 1 : 0) + ",\"ct\":" + q(job.ctype) + ",\"gw\":" + q(hexId(cfg.id)) + ",\"hops\":0"));
      } else {
        int i = -1;
        for (int k = 0; k < job.n; k++) {
          int c = (job.next + k) % job.n;
          if (job.want[c >> 3] & (1 << (c & 7))) { i = c; break; }
        }
        if (i >= 0) {
          job.want[i >> 3] &= ~(1 << (i & 7));
          job.next = i + 1;
          size_t off = (size_t) i * WEB_CHUNK, n = min((size_t) WEB_CHUNK, job.len - off);
          String d = base64::encode(job.buf + off, n);
          if (job.from) sendV(job.from, job.link, String(job.rid) + "|d|" + String(i) + "|" + d);
          else sendUser(job.user, webJ(job.rid, "\"i\":" + String(i) + ",\"d\":" + q(d)));
        } else if (!job.doneAt) job.doneAt = now;
        else if (now - job.doneAt > 60000) jobFree();   // keep for resends a minute
      }
    }
  }

  if (deferredCh && now - deferredChAt > 3000) {
    int ch = deferredCh;
    deferredCh = 0;
    if (!gwOn && !fastOn && ch != cfg.ch) {
      nlog("[net] moving to channel %d (the internet board's router)\n", ch);
      applySetting("ch", String(ch));
    }
  }
}

void radarApply(const String &body) {
  String b[8];
  int n = splitBar(body, b, 8);
  if (b[0] != "on" || n < 4) {
    if (radarOn) { radarStop(); radarErr = ""; toAll(radarStateJson()); }
    return;
  }
  String mine = hexId(cfg.id);
  if (("," + b[3] + ",").indexOf("," + mine + ",") < 0) {   // not selected
    if (radarOn) { radarStop(); toAll(radarStateJson()); }
    return;
  }
  bool wantFast = n >= 7 && b[4] == "fast" && cfg.wifiOn;
  bool fresh = !radarOn || radarIds != b[3] || wantFast != fastOn;
  if (fresh) radarStop();
  radarCtrl = parseId(b[1]);
  radarRate = constrain(b[2].toInt(), 5, 50);
  radarIds = b[3];
  radarUntil = millis() + 10UL * 60 * 1000;   // auto off after 10 min without refresh
  if (fastOn) radioBusyUntil = radarUntil;
  if (!fresh) return;
  if (wantFast) {
    fastSsid = unhex(b[5]);
    fastPass = unhex(b[6]);
    fastPhoneIp = IPAddress();
    if (n >= 8 && b[7].length()) fastPhoneIp.fromString(b[7]);
    fastOn = true;
    radioBusyUntil = radarUntil;            // Bluetooth Long Range listening pauses
    nearTarget = 0;
    WiFi.disconnect(false, false);
    WiFi.begin(fastSsid.c_str(), fastPass.length() >= 8 ? fastPass.c_str() : nullptr);
    fastBegin = millis();
    fastLen = 0; fastCount = 0;
    Serial.printf("[radar] fast radar: joining phone hotspot \"%s\"\n", fastSsid.c_str());
  }

  int li = 0, start = 0;
  while (start < (int)b[3].length() && li < RADAR_LINKS) {
    int c = b[3].indexOf(',', start);
    String id = c < 0 ? b[3].substring(start) : b[3].substring(start, c);
    start = c < 0 ? b[3].length() : c + 1;
    uint16_t v = parseId(id);
    if (v && v != cfg.id) rlinks[li++].id = v;
  }
  // radar needs 802.11n packets on the board-to-board side
  esp_wifi_set_protocol(WIFI_IF_STA, WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N);
  wifi_csi_config_t cc = {};
  cc.lltf_en = true;
  cc.htltf_en = false;
  cc.stbc_htltf2_en = false;
  cc.ltf_merge_en = true;
  cc.channel_filter_en = false;
  cc.manu_scale = false;
  cc.shift = 0;
  esp_err_t e1 = esp_wifi_set_csi_config(&cc);
  esp_err_t e2 = esp_wifi_set_csi_rx_cb(csiCallback, nullptr);
  esp_err_t e3 = esp_wifi_set_csi(true);
  radarErr = (e1 || e2 || e3) ? String("CSI not available in this build (") + esp_err_to_name(e1 ? e1 : e2 ? e2 : e3) + ")" : String("");
  radarOn = true;
  toAll(radarStateJson());
}

String radarJson(const String &body) {   // rx|tx|n|rssi10|rstd10|w1e4|j1e4|a0,..,a15
  String b[8];
  if (splitBar(body, b, 8) != 8) return "";
  return "{\"t\":\"radar\",\"rx\":" + q(b[0]) + ",\"tx\":" + q(b[1]) + ",\"n\":" + b[2] + ",\"rssi\":" +
         String(b[3].toInt() / 10.0, 1) + ",\"rstd\":" + String(b[4].toInt() / 10.0, 1) + ",\"w\":" +
         String(b[5].toInt() / 10000.0, 4) + ",\"j\":" + String(b[6].toInt() / 10000.0, 4) + ",\"amp\":[" + b[7] + "]}\n";
}

void rrecFlush(uint32_t now) {
  for (auto &g : ragg) {
    if (!g.n) continue;
    RRec &r = rrec[rrecHead];
    r.t = now; r.rx = g.rx; r.tx = g.tx;
    r.w = (uint16_t) constrain(g.w / g.n * 10000, 0, 65000); r.j = (uint16_t) constrain(g.j / g.n * 10000, 0, 65000);
    r.rs = (int16_t) (g.rs / g.n * 10); r.rssi = (int16_t) (g.rssi / g.n * 10);
    rrecHead = (rrecHead + 1) % RREC_N;
    if (rrecCount < RREC_N) rrecCount++;
    else if (rrecSent > 0) rrecSent--;   // the oldest (maybe in flight) was overwritten
    g = RAgg();
  }
}

/** one radar line (rx|tx|n|rssi10|rstd10|w1e4|j1e4|amps) into the 2-second summaries */
void radarFeed(const String &body) {
  String b[8];
  if (splitBar(body, b, 8) < 7) return;
  uint32_t now = millis();
  if (now - raggAt >= 2000) { rrecFlush(now); raggAt = now; }
  uint16_t rx = parseId(b[0]), tx = parseId(b[1]);
  RAgg *g = nullptr;
  for (auto &x : ragg) if (x.n && x.rx == rx && x.tx == tx) g = &x;
  if (!g) for (auto &x : ragg) if (!x.n) { g = &x; break; }
  if (!g) return;
  g->rx = rx; g->tx = tx;
  g->w += b[5].toInt() / 10000.0f; g->j += b[6].toInt() / 10000.0f;
  g->rs += b[4].toInt() / 10.0f; g->rssi += b[3].toInt() / 10.0f;
  g->n++;
}

/** "age,rx,tx,w,j,rstd,rssi;..." oldest first, for the report */
String radarRecs(uint32_t now) {
  String s;
  int n = rrecCount;
  if (n > 120) n = 120;   // at most 120 per report (memory); the rest goes next time
  int start = (rrecHead - rrecCount + RREC_N) % RREC_N;
  s.reserve(n * 30);
  for (int k = 0; k < n; k++) {
    RRec &r = rrec[(start + k) % RREC_N];
    s += String((now - r.t) / 1000) + "," + hexId(r.rx) + "," + hexId(r.tx) + "," + String(r.w) + "," + String(r.j) + "," +
         String(r.rs) + "," + String(r.rssi) + ";";
  }
  rrecSent = n;
  return s;
}

void radarTask() {
  if (!radarOn) return;
  uint32_t now = millis();
  if ((int32_t)(now - radarUntil) > 0) { radarStop(); radarErr = "timed out"; toAll(radarStateJson()); return; }

  // learn MAC addresses of the selected boards (from their hellos)
  int m = 0;
  for (auto &l : rlinks) {
    if (!l.id) continue;
    if (!l.hasMac) {
      Peer *p = findPeer(l.id, false);
      if (p && p->hasMac) { memcpy(l.mac, p->mac, 6); l.hasMac = true; radarSetPeerRate(l.mac, true); }
    }
    if (l.hasMac && m < RADAR_LINKS) memcpy(radarMacs[m++], l.mac, 6);
  }
  if (fastOn && WiFi.isConnected()) {
    if (!phoneMacOk) {
      const uint8_t *bs = WiFi.BSSID();
      if (bs) { memcpy(phoneMac, bs, 6); phoneMacOk = true; }
      if (!fastUdpOpen) { fastUdp.begin(FAST_PING_PORT); fastUdpOpen = true; }
      Serial.printf("[radar] joined %s, app at %s\n", fastSsid.c_str(), FAST_DEST().toString().c_str());
      radarErr = "";
      toAll(radarStateJson());
    }
    if (phoneMacOk && m < RADAR_LINKS) memcpy(radarMacs[m++], phoneMac, 6);
  } else if (fastOn) {
    phoneMacOk = false;
    if (now - fastBegin > 15000 && now - fastLastErr > 15000) {
      fastLastErr = now;
      radarErr = "cannot join phone hotspot \"" + fastSsid + "\" - is it on, 2.4 GHz, right password?";
      toAll(radarStateJson());
      WiFi.disconnect(false, false);
      WiFi.begin(fastSsid.c_str(), fastPass.length() >= 8 ? fastPass.c_str() : nullptr);
    }
  }
  radarMacN = m;
  if (fastOn && fastUdpOpen) {          // drain the phone's pings (we only need their CSI)
    while (fastUdp.parsePacket() > 0) {   // the phone's pings: we only need their CSI, and where the phone is
      if (fastPhoneIp == IPAddress()) fastPhoneIp = fastUdp.remoteIP();
      uint8_t junk[64]; fastUdp.read(junk, sizeof(junk));
    }
    if (now - fastLastHello > 1000 && WiFi.isConnected()) {   // tell the phone who and where we are
      fastLastHello = now;
      String h = "CH" + hexId(cfg.id) + "|" + cfg.nick + "|" + String(radarRate) + "|" + String(fastSent);
      fastUdp.beginPacket(FAST_DEST(), FAST_PORT);
      fastUdp.write((const uint8_t *)h.c_str(), h.length());
      fastUdp.endPacket();
    }
  }

  // pings
  if (now - radarLastPing >= (uint32_t)(1000 / radarRate)) {
    radarLastPing = now;
    uint8_t ping[4] = {'R', 'P', (uint8_t)(cfg.id >> 8), (uint8_t)cfg.id};
    for (auto &l : rlinks) if (l.hasMac) esp_now_send(l.mac, ping, 4);
  }

  // CSI -> features
  CsiItem c;
  while (xQueueReceive(csiQueue, &c, 0) == pdTRUE) {
    RadarLink *L = nullptr;
    for (auto &l : rlinks) if (l.hasMac && !memcmp(l.mac, c.mac, 6)) L = &l;
    bool fromPhone = phoneMacOk && !memcmp(phoneMac, c.mac, 6);
    if (fastOn && fastUdpOpen && WiFi.isConnected() && (L || fromPhone)) {
      // raw record: tx(2) rx(2) seq(2) t(4) rssi(1) amp(52) = 63 bytes
      if (fastLen == 0) { fastBuf[0] = 'C'; fastBuf[1] = 'S'; fastBuf[2] = 1; fastLen = 3; }
      uint16_t tx = fromPhone ? 0xFFFF : L->id;
      uint8_t *r = fastBuf + fastLen;
      r[0] = tx >> 8; r[1] = tx; r[2] = cfg.id >> 8; r[3] = cfg.id; r[4] = fastSeq >> 8; r[5] = fastSeq; fastSeq++;
      r[6] = c.t >> 24; r[7] = c.t >> 16; r[8] = c.t >> 8; r[9] = c.t; r[10] = (uint8_t) c.rssi;
      memcpy(r + 11, c.amp, RADAR_SC);
      fastLen += 11 + RADAR_SC;
      fastCount++;
      if (fastLen + 11 + RADAR_SC > (int) sizeof(fastBuf)) {
        fastUdp.beginPacket(FAST_DEST(), FAST_PORT); fastUdp.write(fastBuf, fastLen); fastUdp.endPacket();
        fastSent += fastCount; fastLen = 0; fastCount = 0; fastLastFlush = now;
      }
    }
    if (!L) continue;
    float a[RADAR_SC], ma = 0, mr = 0;
    for (int i = 0; i < RADAR_SC; i++) { a[i] = c.amp[i]; ma += a[i]; }
    ma /= RADAR_SC;
    if (!L->refInit) { memcpy(L->ref, a, sizeof(a)); L->refInit = true; }
    for (int i = 0; i < RADAR_SC; i++) mr += L->ref[i];
    mr /= RADAR_SC;
    float sab = 0, saa = 0, sbb = 0;
    for (int i = 0; i < RADAR_SC; i++) {
      float da = a[i] - ma, db = L->ref[i] - mr;
      sab += da * db; saa += da * da; sbb += db * db;
    }
    float corr = (saa > 0 && sbb > 0) ? sab / sqrtf(saa * sbb) : 1;
    float w = constrain(1.0f - corr, 0.0f, 1.0f);   // "wander": how much the channel shape changed
    for (int i = 0; i < RADAR_SC; i++) L->ref[i] = L->ref[i] * 0.95f + a[i] * 0.05f;
    L->n++;
    L->rs += c.rssi; L->rs2 += (float)c.rssi * c.rssi;
    L->ws += w; L->ws2 += w * w;
    for (int g = 0; g < 16; g++) {
      int s0 = g * RADAR_SC / 16, s1 = (g + 1) * RADAR_SC / 16;
      float sum = 0;
      for (int i = s0; i < s1; i++) sum += a[i];
      L->amp16[g] += sum / (s1 - s0);
    }
  }

  if (fastOn && fastLen > 3 && now - fastLastFlush >= 40 && fastUdpOpen && WiFi.isConnected()) {
    fastUdp.beginPacket(FAST_DEST(), FAST_PORT); fastUdp.write(fastBuf, fastLen); fastUdp.endPacket();
    fastSent += fastCount; fastLen = 0; fastCount = 0; fastLastFlush = now;
  }

  // report every 0.5 s
  if (now - radarLastReport >= 500) {
    radarLastReport = now;
    for (auto &l : rlinks) {
      if (!l.id) continue;
      float n = l.n ? l.n : 1;
      float rm = l.rs / n, rsd = sqrtf(fmaxf(0, l.rs2 / n - rm * rm));
      float wm = l.ws / n, wsd = sqrtf(fmaxf(0, l.ws2 / n - wm * wm));
      String amps;
      for (int g = 0; g < 16; g++) { if (g) amps += ","; amps += String((int)(l.amp16[g] / n)); }
      String body = hexId(cfg.id) + "|" + hexId(l.id) + "|" + String(l.n) + "|" + String((int)(rm * 10)) + "|" +
                    String((int)(rsd * 10)) + "|" + String((int)(wm * 10000)) + "|" + String((int)(wsd * 10000)) + "|" + amps;
      if (radarCtrl == cfg.id) { toAll(radarJson(body)); radarFeed(body); }
      else sendNew('Y', radarCtrl, body);
      l.n = 0; l.rs = l.rs2 = l.ws = l.ws2 = 0;
      for (auto &v : l.amp16) v = 0;
    }
  }
}

// ======================================================================
//  Link upkeep: hello, presence, near/far, link events
// ======================================================================
String locStr() { return ((myLat != 0 || myLon != 0) ? String(myLat, 5) + "|" + String(myLon, 5) : String("|")) + "|" + placeName + "|" FW_VERSION; }

// send one link-test frame over one link; returns the link it really used ("off" if that link is down)
String sendProbe(int lk, uint16_t dst, char kind) {
  Frame f;
  f.type = 'Q'; f.src = cfg.id; f.dst = dst; f.mid = ++msgCounter; f.ttl = 0; f.path = hexId(cfg.id);
  f.body = String(LINK_CODE[lk]) + "|" + kind + "|" + String(millis()) + "|0";
  forceLink = lk;
  String v = radioSend(f);
  forceLink = 0;
  return v;
}

// every second one link sends a small beacon, so every board knows which links reach which board
void probeTask() {
  static uint32_t last = 0;
  static int next = 1;
  if (millis() - last < (millis() < aimFastUntil ? 250u : 1000u)) return;
  last = millis();
  for (int tries = 0; tries < 3; tries++) {
    int lk = next;
    next = next % 3 + 1;                 // BT LR, ESP-NOW, ESP-NOW LR (Wi-Fi is checked by its own hello)
    bool up = lk == 1 ? btLinkReady() : (cfg.wifiOn && espNowStarted);
    if (up) { sendProbe(lk, 0, 'b'); break; }
  }
}

void linkTask() {
  uint32_t now = millis();

  if (now - lastPresence > 15000) {
    lastPresence = now;
    sendNew('P', 0, cfg.nick + "|" + String(countKind(1) + countKind(2)) + "|" + locStr());
  }
  if (now - lastHello < 2000) return;
  lastHello = now;

  Frame h;
  h.type = 'H'; h.src = cfg.id; h.dst = 0; h.mid = 0; h.ttl = 0; h.path = hexId(cfg.id);
  h.body = cfg.nick + "|" + cfg.ssid + "|" + locStr();
  radioSend(h);   // ESP-NOW and/or Bluetooth LR
  if (!cfg.wifiOn) return;   // Far mode: no Wi-Fi work below
  if (fastOn) return;        // fast radar: staying on the phone's hotspot
  if (spreadBusy) return;    // sending firmware to another board

  if (nearTarget && WiFi.isConnected()) findPeer(nearTarget, true)->ip = WiFi.gatewayIP();
  // hello over the Wi-Fi link too, so both sides know it works
  String plain = plainOf(h);
  uint8_t nonce[12], out[250];
  uint32_t r1 = esp_random(), r2 = esp_random(), c = ++nonceCounter;
  memcpy(nonce, &r1, 4); memcpy(nonce + 4, &r2, 4); memcpy(nonce + 8, &c, 4);
  size_t n = c3::seal(keys, nonce, (const uint8_t *)plain.c_str(), plain.length(), out, sizeof(out));
  for (auto &p : peers) {
    if (p.id && p.ip != IPAddress() && (WiFi.isConnected() || WiFi.softAPgetStationNum() > 0) && n) {
      udp.beginPacket(p.ip, LINK_PORT);
      udp.write(out, n);
      udp.endPacket();
    }
  }

  // connected to something we did not choose (an old saved router)? leave it - it drags our channel away
  if (!gwOn && WiFi.isConnected() && !nearTarget) {
    Serial.printf("[radio] leaving unknown network %s (ch %d)\n", WiFi.SSID().c_str(), WiFi.channel());
    WiFi.disconnect(false, true);
  }
  // hotspot drifted off our channel while not linked to a board -> restart it on the right channel
  if (!gwOn && !WiFi.isConnected() && !nearTarget) {
    uint8_t ch = 0; wifi_second_chan_t sc;
    if (esp_wifi_get_channel(&ch, &sc) == ESP_OK && ch && ch != cfg.ch) {
      Serial.printf("[radio] channel %u -> back to %d\n", ch, cfg.ch);
      esp_wifi_set_channel(cfg.ch, WIFI_SECOND_CHAN_NONE);
    }
  }

  // near: the board with the higher ID joins the lower ID's hotspot (not while we use a router for internet)
  if (gwOn) { }
  else if (WiFi.isConnected()) {
    if (WiFi.RSSI() < FAR_RSSI) {
      WiFi.disconnect();
      Peer *p = findPeer(nearTarget, false);
      if (p) p->udpSeen = 0;
      nearTarget = 0;
    }
  } else {
    if (nearTarget && now - nearAttempt > 12000) { WiFi.disconnect(); nearTarget = 0; }
    if (!nearTarget && now - nearAttempt > 20000) {
      for (auto &p : peers) {
        if (p.id && p.id < cfg.id && p.ssid.length() && isNeighbor(p) && p.rssi > NEAR_RSSI) {
          nearTarget = p.id;
          nearAttempt = now;
          WiFi.begin(p.ssid.c_str(), cfg.pass.length() >= 8 ? cfg.pass.c_str() : nullptr);
          break;
        }
      }
    }
  }

  for (auto &p : peers) {
    if (!p.id) continue;
    String v = peerVia(p);
    if (v != p.via) {
      p.via = v;
      toAll("{\"t\":\"link\",\"peer\":" + q(hexId(p.id)) + ",\"fn\":" + q(p.nick) + ",\"via\":\"" + v + "\",\"rssi\":" +
            String(peerRssi(p)) + ",\"h\":" + String(p.hops) + "}\n");
    }
  }
}

// ======================================================================
//  Wi-Fi
// ======================================================================
// (wifiStarted / espNowStarted declared near the top)

void startWifi() {
  // tear down only what is really running (some cores crash on esp_now_deinit before init)
  radarStop();
  if (espNowStarted) { esp_now_deinit(); espNowStarted = false; }
  if (wifiStarted) {
    for (auto &c : tcpCli) if (c) c.stop();
    udp.stop();
    tcpSrv.end();
    WiFi.softAPdisconnect(true);
    WiFi.disconnect();
    WiFi.mode(WIFI_OFF);
    wifiStarted = false;
    delay(100);
  }
  nearTarget = 0;
  if (!cfg.wifiOn) return;
  Serial.println("[boot] starting Wi-Fi");

  WiFi.persistent(false);                 // never save router logins
  WiFi.mode(WIFI_AP_STA);
  WiFi.setAutoReconnect(false);
  WiFi.disconnect(false, true);           // forget any router remembered from older sketches
  const char *pw = cfg.pass.length() >= 8 ? cfg.pass.c_str() : nullptr;
  WiFi.softAP(cfg.ssid.c_str(), pw, cfg.ch, 0, 10);   // up to 10 phones
  WiFi.softAPConfig(apIP(), apIP(), IPAddress(255, 255, 255, 0));
  uint8_t p = cfg.wmode == 0 ? WIFI_PROTOCOL_11B
            : cfg.wmode == 1 ? (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G)
                             : (WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N);
  esp_wifi_set_protocol(WIFI_IF_AP, p);
  esp_wifi_set_protocol(WIFI_IF_STA, p | WIFI_PROTOCOL_LR);   // LR added so ESP-NOW LR packets are heard
  WiFi.setTxPower((wifi_power_t)(int)(cfg.wtx * 4));

  wifiStarted = true;
  if (esp_now_init() == ESP_OK) {
    espNowStarted = true;
    esp_now_register_recv_cb(onEspNowRecv);
    esp_now_peer_info_t peer = {};
    memcpy(peer.peer_addr, BCAST, 6);
    peer.channel = 0;
    peer.ifidx = WIFI_IF_STA;
    peer.encrypt = false;   // frames are encrypted by c3crypto
    esp_now_add_peer(&peer);
    if (cfg.link == 3) {    // ESP-NOW Long Range: slower air rate, longer reach
      esp_now_rate_config_t rc = {};
      rc.phymode = WIFI_PHY_MODE_LR;
      rc.rate = WIFI_PHY_RATE_LORA_500K;
      esp_now_set_peer_rate_config(BCAST, &rc);
    }
  }
  udp.begin(LINK_PORT);
  tcpSrv.begin();
  tcpSrv.setNoDelay(true);
  inetStartWifi();
}

String wifiScanJson() {
  if (!cfg.wifiOn) return "{\"t\":\"scan\",\"err\":\"wifi off\"}\n";
  int n = WiFi.scanNetworks();
  String j = "{\"t\":\"scan\",\"list\":[";
  for (int i = 0; i < n && i < 20; i++) {
    if (i) j += ",";
    j += "{\"s\":" + q(WiFi.SSID(i)) + ",\"r\":" + String(WiFi.RSSI(i)) + ",\"c\":" + String(WiFi.channel(i)) +
         ",\"o\":" + String(WiFi.encryptionType(i) == WIFI_AUTH_OPEN ? 1 : 0) + "}";
  }
  WiFi.scanDelete();
  return j + "]}\n";
}

// ======================================================================
//  Phone commands
// ======================================================================
void handleCommand(int u, String line) {
  line.trim();
  if (!line.length() || u < 0) return;
  User &me = users[u];
  String cmd = line, rest = "";
  int sp = line.indexOf(' ');
  if (sp > 0) { cmd = line.substring(0, sp); rest = line.substring(sp + 1); }
  cmd.toUpperCase();

  if (cmd == "AUTH") {
    if (rest == cfg.netkey) {
      me.authed = true;
      sendUser(u, info("logged in"));
      sendUser(u, statusJson(u));
    } else {
      sendUser(u, err("wrong network key"));
      if (me.kind == 2) { tcpCli[me.tcp].stop(); }
    }
    return;
  }
  if (!me.authed) { sendUser(u, err("send AUTH <network key> first")); return; }

  if (cmd == "GET") sendUser(u, statusJson(u));
  else if (cmd == "NAME") { me.name = clean(rest, 16); if (!me.name.length()) me.name = "phone"; sendUser(u, statusJson(u)); }
  else if (cmd == "MON") { me.mon = rest.toInt() != 0; sendUser(u, info(me.mon ? "monitor on" : "monitor off")); }
  else if (cmd == "MSG") {
    int sp2 = rest.indexOf(' ');
    if (sp2 < 0) { sendUser(u, err("use: MSG id text")); return; }
    uint16_t dst = parseId(rest.substring(0, sp2));
    String text = rest.substring(sp2 + 1);
    if (text.length() > 150) text = text.substring(0, 150);
    // phones on this board see it right away
    if (dst == 0 || dst == cfg.id) {
      toAll("{\"t\":\"chat\",\"from\":" + q(hexId(cfg.id)) + ",\"fn\":" + q(cfg.nick) + ",\"u\":" + q(me.name) +
            ",\"to\":" + q(hexId(dst)) + ",\"mid\":0,\"text\":" + q(text) + ",\"via\":\"local\",\"rssi\":0,\"p\":" +
            q(hexId(cfg.id)) + ",\"h\":0}\n", u);
    }
    if (dst == cfg.id) {
      sendUser(u, "{\"t\":\"sent\",\"mid\":0,\"to\":" + q(hexId(dst)) + ",\"via\":\"local\"}\n");
      return;
    }
    String via;
    uint16_t mid = sendNew('M', dst, me.name + "|" + text, &via);
    addPending(mid, u);
    sendUser(u, "{\"t\":\"sent\",\"mid\":" + String(mid) + ",\"to\":" + q(hexId(dst)) + ",\"via\":\"" + via + "\"}\n");
  }
  else if (cmd == "FILE") {   // FILE <id|0> <fid> <index> <count> <data>  (index 0 = "type;name;bytes")
    String a[5];
    String r = rest;
    for (int i = 0; i < 4; i++) {
      int sp2 = r.indexOf(' ');
      if (sp2 < 0) { sendUser(u, err("use: FILE id fid index count data")); return; }
      a[i] = r.substring(0, sp2);
      r = r.substring(sp2 + 1);
    }
    a[4] = r;
    uint16_t dst = parseId(a[0]);
    String body = a[1] + "|" + a[2] + "|" + a[3] + "|" + a[4];
    if (dst == 0 || dst == cfg.id) {   // phones on this board get it directly
      toAll("{\"t\":\"fch\",\"from\":" + q(hexId(cfg.id)) + ",\"fn\":" + q(cfg.nick) + ",\"to\":" + q(hexId(dst)) +
            ",\"fid\":" + q(a[1]) + ",\"i\":" + a[2] + ",\"n\":" + a[3] + ",\"d\":" + q(a[4]) +
            ",\"via\":\"local\",\"rssi\":0,\"p\":" + q(hexId(cfg.id)) + "}\n", u);
    }
    String via = "local";
    if (dst != cfg.id) sendNew('F', dst, body, &via);
    if (a[2] == a[3] || a[2] == "0") {
      sendUser(u, "{\"t\":\"fsent\",\"fid\":" + q(a[1]) + ",\"i\":" + a[2] + ",\"n\":" + a[3] + ",\"to\":" +
                      q(hexId(dst)) + ",\"via\":\"" + via + "\"}\n");
    }
  }
  else if (cmd == "RADAR") {   // RADAR on <id,id,...> <rate>  |  RADAR off  |  RADAR state
    String a = rest, ids, rate = "20";
    int sp2 = rest.indexOf(' ');
    if (sp2 > 0) {
      a = rest.substring(0, sp2);
      String r2 = rest.substring(sp2 + 1);
      int sp3 = r2.indexOf(' ');
      ids = sp3 > 0 ? r2.substring(0, sp3) : r2;
      if (sp3 > 0) rate = r2.substring(sp3 + 1);
    }
    ids.toUpperCase();
    if (a == "state") { sendUser(u, radarStateJson()); return; }
    if (a == "keep") {   // RADAR keep <ids> <rate>: stays on (refreshed by this board), also after a restart
      if (ids.length() < 4) { sendUser(u, err("use: RADAR keep <id,id> <rate>")); return; }
      radarKeepIds = ids; radarKeepRate = String(constrain(rate.toInt(), 5, 50));
      prefs.putString("rkeep", radarKeepIds + "|" + radarKeepRate);
      radarKeepAt = 0;
      a = "on";
      rate = radarKeepRate;
      sendUser(u, info("radar stays on: " + ids + " at " + rate + " Hz"));
    } else if (a == "off" && radarKeepIds.length()) {
      radarKeepIds = "";
      prefs.remove("rkeep");
    }
    String fastExtra;
    if (a == "fast") {   // RADAR fast <ids> <rate> <ssid hex> <pass hex>
      int s1 = rate.indexOf(' ');
      String r3 = s1 > 0 ? rate.substring(s1 + 1) : "";
      rate = s1 > 0 ? rate.substring(0, s1) : rate;
      int s2 = r3.indexOf(' ');
      String sh = s2 > 0 ? r3.substring(0, s2) : r3, ph = s2 > 0 ? r3.substring(s2 + 1) : "", ip;
      int s4 = ph.indexOf(' ');
      if (s4 > 0) { ip = ph.substring(s4 + 1); ph = ph.substring(0, s4); }
      if (sh.length() < 2) { sendUser(u, err("use: RADAR fast ids rate ssidhex passhex [phone-ip]")); return; }
      fastExtra = "|fast|" + sh + "|" + ph + "|" + ip;
      a = "on";
    }
    String body = (a == "on") ? "on|" + hexId(cfg.id) + "|" + rate + "|" + ids + fastExtra : "off|" + hexId(cfg.id);
    sendNew('Z', 0, body);     // tell the other boards
    radarApply(body);          // and this board
    if (!radarOn) sendUser(u, radarStateJson());
  }
  else if (cmd == "RCMD") {   // RCMD <id> <passkey> <command>
    String a[3];
    int p1 = rest.indexOf(' '), p2 = p1 > 0 ? rest.indexOf(' ', p1 + 1) : -1;
    if (p1 < 0 || p2 < 0) { sendUser(u, err("use: RCMD id passkey command")); return; }
    uint16_t dst = parseId(rest.substring(0, p1));
    String pk = rest.substring(p1 + 1, p2), c = rest.substring(p2 + 1);
    if (dst == cfg.id) { sendUser(u, err("that is this board - use SET")); return; }
    String via;
    uint16_t mid = sendNew('C', dst, pk + "|" + c, &via);
    addPending(mid, u);
    sendUser(u, "{\"t\":\"sent\",\"mid\":" + String(mid) + ",\"to\":" + q(hexId(dst)) + ",\"via\":\"" + via + "\",\"cmd\":" + q(c) + "}\n");
  }
  else if (cmd == "SET") {
    int sp2 = rest.indexOf(' ');
    if (sp2 < 0) { sendUser(u, err("use: SET key value")); return; }
    String e = applySetting(rest.substring(0, sp2), rest.substring(sp2 + 1));
    if (e.length()) sendUser(u, e.indexOf("saved") >= 0 ? info(e) : err(e));
    delay(150);
    if (me.authed) sendUser(u, statusJson(u));
  }
  else if (cmd == "OTA") {     // OTA <bytes> <sha256 hex>: raw firmware bytes follow on this Wi-Fi connection
    if (users[u].kind != 2) { sendUser(u, err("firmware update needs the Wi-Fi link (join this board's hotspot)")); return; }
    int sp2 = rest.indexOf(' ');
    size_t sz = sp2 > 0 ? (size_t) rest.substring(0, sp2).toInt() : 0;
    String hx = sp2 > 0 ? rest.substring(sp2 + 1) : "";
    hx.trim();
    if (sz < 100000 || hx.length() != 64) { sendUser(u, err("use: OTA bytes sha256")); return; }
    for (int i = 0; i < 32; i++) otaHash[i] = (uint8_t) strtoul(hx.substring(i * 2, i * 2 + 2).c_str(), nullptr, 16);
    if (otaUser >= 0) { Update.abort(); otaUser = -1; }
    if (!Update.begin(sz)) { sendUser(u, err(String("no room for update: ") + Update.errorString() + " - flash once by USB with the OTA layout")); return; }
    otaSha.init();
    otaUser = u; otaSize = sz; otaGot = 0; otaNext = 32768; otaLast = millis();
    radarStop();
    Serial.printf("[ota] receiving %u bytes\n", (unsigned) sz);
    sendUser(u, "{\"t\":\"ota\",\"st\":\"ready\",\"size\":" + String(sz) + "}\n");
  }
  else if (cmd == "SPREAD") {   // SPREAD all | SPREAD id,id : send this board's firmware to the other boards
    if (spreadBusy) { sendUser(u, err("already updating other boards")); return; }
    if (!cfg.wifiOn) { sendUser(u, err("needs Wi-Fi on (Far mode off)")); return; }
    if (radarOn) radarStop();
    spreadTargets = rest.length() ? rest : String("all");
    spreadTargets.toUpperCase();
    spreadBusy = true;
    nearTarget = 0;
    xTaskCreate(spreadTask, "spread", 8192, nullptr, 1, nullptr);
    sendUser(u, info("updating the other boards - progress follows"));
  }
  else if (cmd == "BLAST") {   // BLAST <KB>: send that much test data as fast as possible (speed test)
    int kb = constrain(rest.toInt(), 1, 512);
    radioBusyUntil = millis() + 20000;
    String line = "#";
    while (line.length() < 199) line += (char) ('A' + line.length() % 26);
    line += "\n";
    uint32_t t0 = millis();
    size_t sent = 0, want = (size_t) kb * 1024;
    while (sent < want && millis() - t0 < 20000) {
      sendUser(u, line);
      sent += line.length();
      if (users[u].kind == 2) yield(); else delay(1);
    }
    radioBusyUntil = millis() + 500;
    sendUser(u, "{\"t\":\"blast\",\"bytes\":" + String(sent) + ",\"ms\":" + String(millis() - t0) + "}\n");
  }
  else if (cmd == "LOC") {     // LOC lat,lon from the phone's GPS (ignored when this board has a saved location)
    int c = rest.indexOf(',');
    if (c > 0 && !locFixed) { myLat = rest.substring(0, c).toFloat(); myLon = rest.substring(c + 1).toFloat(); }
  }
  else if (cmd == "AIM") {     // AIM <board>: for 60 s both boards beacon fast and every signal reading goes to the app
    uint16_t dst = strtoul(rest.c_str(), nullptr, 16);
    if (!dst) { sendUser(u, err("use: AIM <board>")); return; }
    aimWatch = dst; aimWatchUntil = millis() + 60000; aimFastUntil = millis() + 60000;
    for (int lk = 1; lk <= 3; lk++) sendProbe(lk, dst, 'a');
  }
  else if (cmd == "LPING") {   // LPING <board> <bt|en|lr|wf>: ping one board over exactly one link
    int sp2 = rest.indexOf(' ');
    String id = sp2 > 0 ? rest.substring(0, sp2) : rest, code = sp2 > 0 ? rest.substring(sp2 + 1) : "bt";
    int lk = linkFromCode(code);
    uint16_t dst = strtoul(id.c_str(), nullptr, 16);
    if (!lk || !dst) { sendUser(u, err("use: LPING <board> bt|en|lr|wf")); return; }
    String v = sendProbe(lk, dst, 'p');
    if (v == "off") sendUser(u, "{\"t\":\"lping\",\"id\":" + q(id) + ",\"link\":\"" + code + "\",\"ms\":-1,\"err\":\"link off\"}\n");
  }
  else if (cmd == "NET") inetCommand(u, rest);
  else if (cmd == "WEB") webCommand(u, rest);
  else if (cmd == "WEBRE") webResend(u, rest);
  else if (cmd == "OTAURL") otaFromUrl(u, rest);
  else if (cmd == "LIVE") { srvFastUntil = millis() + 180000; srvLast = 0; sendUser(u, info("live: reporting every 5 s for 3 minutes")); }
  else if (cmd == "LOG") sendUser(u, "{\"t\":\"log\",\"id\":" + q(hexId(cfg.id)) + ",\"fw\":\"" FW_VERSION "\",\"heap\":" + String(ESP.getFreeHeap() / 1024) +
                                     ",\"blk\":" + String(ESP.getMaxAllocHeap() / 1024) + ",\"up\":" + String(millis() / 1000) + ",\"text\":" + q(logLines()) + "}\n");
  else if (cmd == "SCAN") sendUser(u, wifiScanJson());
  else if (cmd == "UNPAIR") { sendUser(u, info("all Bluetooth pairings removed")); delay(200); bleDeleteBonds(); }
  else if (cmd == "RESTART") { toAll(info("board restarting")); delay(500); ESP.restart(); }
  else sendUser(u, err("unknown command"));
}

// ======================================================================
//  Bluetooth
// ======================================================================
int bleRefs() {
  int n = 0;
  for (auto &x : users) if (x.kind == 1) n += x.refs;
  return n;
}

#if C3_BLE4
// ---------------- Arduino core 4.x ----------------
static const BLEUUID SVC_UUID(SVC_UUID_STR);
static const BLEUUID RX_UUID(RX_UUID_STR);
static const BLEUUID TX_UUID(TX_UUID_STR);
BLEServer bleServer;
BLECharacteristic txChr;
BLESecurity bleSec;

void bleNotify(uint16_t conn, const uint8_t *p, size_t n) { txChr.notify(conn, p, n); }
uint16_t bleMtu(uint16_t conn, uint16_t cached) { return cached; }
int bleGetPower() { return BLE.getPower(); }
void bleSetPower(int dbm) { BLE.setPower(dbm); }
void bleSetPasskey(uint32_t key) { bleSec.setStaticPassKey(key); }
void bleDeleteBonds() { bleSec.deleteAllBonds(); }
void bleDisconnect(uint16_t conn) { bleServer.disconnect(conn); }
void bleStartAdv() { BLE.startAdvertising(); }
void bleRequestPhy(uint16_t conn, int phy) { bleServer.setPhy(conn, (BLEPhy)phy, (BLEPhy)phy); }
// ---------------------------------------------------------------------------
//  Bluetooth Long Range board link (core 4.x, NimBLE, BLE 5 Coded PHY = S8)
//  Phones keep the normal advertising (reserved legacy set). Extended set 0
//  sends our encrypted frames on Coded PHY; every board scans Coded PHY.
// ---------------------------------------------------------------------------
static bool btLinkOn4 = false;
static uint32_t btLastUpdate4 = 0;
struct BtFrame4 { uint8_t d[238]; uint8_t n; };
static BtFrame4 btQ4[8];
static int btQH4 = 0, btQC4 = 0;

bool btLinkReady() { return btLinkOn4 && (cfg.link == 0 || cfg.link == 1); }

bool btLinkQueue(const uint8_t *frame, size_t n) {
  if (!btLinkOn4 || n > sizeof(BtFrame4::d) || btQC4 >= 8) return false;
  BtFrame4 &b = btQ4[(btQH4 + btQC4) % 8];
  memcpy(b.d, frame, n);
  b.n = n;
  btQC4++;
  return true;
}

bool btScanStart4() {
  BLEScan scan = BLE.getScan();
  scan.setActiveScan(false);
  scan.setFilterDuplicates(false);
  scan.setInterval(100);
  scan.setWindow(15);
  // Coded (S8) gets most of the listening time. Both windows together stay
  // below the interval so the controller accepts it and Wi-Fi keeps air time.
  // Far mode: Wi-Fi is off, so S8 listening takes ~90% of the time.
  BLEScan::ExtScanConfig coded;
  coded.phy = BLEPhy::PHY_Coded;
  coded.interval = 100;
  coded.window = cfg.far ? 90 : 60;
  BLEScan::ExtScanConfig uncoded;
  uncoded.phy = BLEPhy::PHY_1M;
  uncoded.interval = 100;
  uncoded.window = cfg.far ? 5 : 15;
  BTStatus st = scan.startExtended(0, &coded, &uncoded);
  if (!st) {
    Serial.printf("[bt] Long Range listen FAILED: %s - trying plain scan\n", st.toString());
    st = scan.startExtended(0, &coded, nullptr);
  }
  if (!st) Serial.printf("[bt] Long Range listen FAILED again: %s\n", st.toString());
  btScanOn = (bool)st;
  if (!st) snprintf(btErr, sizeof(btErr), "listen: %s", st.toString());
  return btScanOn;
}

void btLinkTask() {
  if (!btLinkOn4) return;
  uint32_t now = millis();
  // Scan watchdog: restart if it stopped, and every 60 s anyway (also frees the
  // library's list of every Bluetooth device it has seen nearby).
  static uint32_t lastChk = 0, lastFresh = 0;
  if (now - lastChk > 5000) {
    lastChk = now;
    btAdvOn = ble_gap_ext_adv_active(0);
    if (!btAdvOn) {   // Long Range sending stopped - start it again
      btAdvFix++;
      BTStatus a = BLE.getAdvertising().startExtended(0);
      btAdvOn = ble_gap_ext_adv_active(0);
      Serial.printf("[bt] Long Range sending had stopped - restart %s\n", a ? "OK" : a.toString());
      if (!a) snprintf(btErr, sizeof(btErr), "send: %s", a.toString());
    }
    BLEScan scan = BLE.getScan();
    bool running = scan.isScanning();
    if (radioBusy()) {   // fast transfer / update: give Wi-Fi the whole radio
      if (running) { scan.stop(); btScanOn = false; }
      lastFresh = now;
    } else if (!running || now - lastFresh > 60000) {
      if (!running) { btScanFix++; Serial.println("[bt] Long Range listening had stopped - restarting"); }
      btScanStart4();
      lastFresh = now;
    }
  }
  if (btQC4 && now - btLastUpdate4 >= (cfg.far ? 150u : 70u)) {   // each frame stays on air ~3 (Far mode ~6) advertising events
    BtFrame4 &b = btQ4[btQH4];
    BLEAdvertisementData d(255);   // extended payload: default is only 31 bytes
    d.setManufacturerData(0xC3C3, b.d, b.n);
    BLEAdvertising adv = BLE.getAdvertising();
    if (adv.setExtAdvertisementData(0, d)) {
      btSent++;
      btQH4 = (btQH4 + 1) % 8;
      btQC4--;
    }
    btLastUpdate4 = now;
  }
}

void btLinkStart4() {
  if (!(cfg.link == 0 || cfg.link == 1)) { Serial.println("[boot] Bluetooth: phones only (link mode without BT LR)"); return; }
  BLEAdvertising adv = BLE.getAdvertising();
  adv.setExtType(0, BLEAdvType::NonConnectable);
  adv.setExtPhy(0, BLEPhy::PHY_Coded, BLEPhy::PHY_Coded);   // Long Range, S8 on the primary channels
  adv.setExtTxPower(0, cfg.lrtx);                           // up to +20 dBm, chip picks nearest level
  adv.setExtInterval(0, 0x20, 0x30);                        // 20-30 ms
  adv.setExtSID(0, 1);
  BLEAdvertisementData d(255);
  const uint8_t idle[3] = {'C', '3', 0};
  d.setManufacturerData(0xC3C3, idle, sizeof(idle));
  adv.setExtAdvertisementData(0, d);
  BTStatus st = adv.startExtended(0);
  if (!st) {   // some chips refuse the power level - retry with the default
    Serial.printf("[boot] BT LR send at %d dBm failed: %s - retrying\n", cfg.lrtx, st.toString());
    adv.setExtTxPower(0, 127);
    adv.setExtAdvertisementData(0, d);
    st = adv.startExtended(0);
  }
  btAdvOn = ble_gap_ext_adv_active(0);
  if (!st) { snprintf(btErr, sizeof(btErr), "send: %s", st.toString()); Serial.printf("[boot] BT LR board link could not start: %s\n", st.toString()); }

  BLEScan scan = BLE.getScan();
  scan.setActiveScan(false);
  scan.setFilterDuplicates(false);
  scan.onResult([](const BLEAdvertisedDevice &dev) {
    btAny++;
    if (dev.isLegacyAdvertisement()) return;
    if (dev.getPrimaryPhy() == BLEPhy::PHY_Coded) btLr++;
    size_t len = 0;
    const uint8_t *m = dev.getManufacturerData(&len);
    // company 0xC3C3 (little endian), then our frame starting with 'C','3',1
    if (!m || len < 6 || m[0] != 0xC3 || m[1] != 0xC3 || m[2] != 'C' || m[3] != '3' || m[4] != 1) return;
    size_t n = len - 2;
    if (n > 250) return;
    Pkt k;
    memcpy(k.d, m + 2, n);
    k.len = n;
    k.rssi = dev.getRSSI();
    memset(k.mac, 0, 6);
    k.via = 1;
    btHeard++;
    xQueueSend(pktQueue, &k, 0);
  });
  btScanStart4();
  btLinkOn4 = true;
  Serial.printf("[boot] Bluetooth: phones + Long Range board link (Coded PHY, %d dBm)\n", cfg.lrtx);
}

void startBle() {
  BTStatus st = BLE.begin(cfg.name);
  if (!st) { Serial.printf("BLE init failed: %s\n", st.toString()); return; }
  BLE.setPower(cfg.btx);
  BLE.setMTU(247);

  bleSec = BLE.getSecurity();
  bleSec.setStaticPassKey(cfg.key);
  bleSec.setIOCapability(BLEIOCapability::DisplayOnly);
  bleSec.setAuthenticationMode(true, true, true);
  bleSec.onPassKeyDisplay([](const BLEConnInfo &conn, uint32_t pk) {
    Serial.printf("[ble] phone asks for passkey - type %06lu\n", (unsigned long)pk);
  });
  bleSec.onAuthenticationComplete([](const BLEConnInfo &conn, bool ok) {
    Serial.printf("[ble] pairing %s\n", ok ? "OK" : "FAILED (forget the board on the phone and try again)");
    if (ok) { Ev e = {}; e.kind = 4; e.conn = conn.getHandle(); xQueueSend(evQueue, &e, 0); }
  });

  bleServer = BLE.createServer();
  bleServer.onConnect([](BLEServer &s, const BLEConnInfo &c) {
    Ev e = {}; e.kind = 1; e.conn = c.getHandle(); e.mtu = c.getMTU(); xQueueSend(evQueue, &e, 0);
  });
  bleServer.onDisconnect([](BLEServer &s, const BLEConnInfo &c, uint8_t r) {
    Ev e = {}; e.kind = 2; e.conn = c.getHandle(); xQueueSend(evQueue, &e, 0);
  });
  bleServer.onMtuChanged([](BLEServer &s, const BLEConnInfo &c, uint16_t mtu) {
    Ev e = {}; e.kind = 3; e.conn = c.getHandle(); e.mtu = mtu; xQueueSend(evQueue, &e, 0);
  });
  bleServer.advertiseOnDisconnect(true);

  BLEService svc = bleServer.createService(SVC_UUID);
  BLECharacteristic rxChr = svc.createCharacteristic(RX_UUID, BLEProperty::Write | BLEProperty::WriteNR,
                                                     BLEPermission::WriteAuthenticated);
  txChr = svc.createCharacteristic(TX_UUID, BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadAuthenticated);
  txChr.setValue("C3");
  rxChr.onWrite([](BLECharacteristic &chr, const BLEConnInfo &c) {
    Ev e = {};
    e.kind = 0;
    e.conn = c.getHandle();
    String v = chr.getStringValue();
    strncpy(e.text, v.c_str(), sizeof(e.text) - 1);
    xQueueSend(evQueue, &e, 0);
  });
  bleServer.start();

  BLEAdvertising adv = BLE.getAdvertising();
  adv.addServiceUUID(SVC_UUID);
  adv.setScanResponse(true);
  adv.setName(cfg.name);
  adv.start();
  btLinkStart4();
}

#else
// ---------------- Arduino core 3.x ----------------
// All Bluetooth phones share one user here (core 3.x has no per-phone callbacks).
BLEServer *bleServer = nullptr;
BLECharacteristic *txChr = nullptr;

class SrvCb : public BLEServerCallbacks {
  void onConnect(BLEServer *s) override { Ev e = {}; e.kind = 1; e.conn = 0; e.mtu = 23; xQueueSend(evQueue, &e, 0); }
  void onDisconnect(BLEServer *s) override { Ev e = {}; e.kind = 2; e.conn = 0; xQueueSend(evQueue, &e, 0); }
};

class RxCb : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    Ev e = {};
    e.kind = 0;
    e.conn = 0;
    String v = c->getValue();
    strncpy(e.text, v.c_str(), sizeof(e.text) - 1);
    xQueueSend(evQueue, &e, 0);
  }
};

void bleNotify(uint16_t conn, const uint8_t *p, size_t n) {
  if (!txChr) return;
  txChr->setValue(p, n);
  txChr->notify();
}
uint16_t bleMtu(uint16_t conn, uint16_t cached) {
  uint16_t m = bleServer ? bleServer->getPeerMTU(bleServer->getConnId()) : 23;
  return m >= 23 ? m : 23;
}
int bleGetPower() { return BLEDevice::getPower(); }
void bleSetPower(int dbm) {
  esp_power_level_t l = dbm >= 9 ? ESP_PWR_LVL_P9 : dbm >= 6 ? ESP_PWR_LVL_P6 : dbm >= 3 ? ESP_PWR_LVL_P3
                      : dbm >= 0 ? ESP_PWR_LVL_N0 : dbm >= -3 ? ESP_PWR_LVL_N3 : dbm >= -6 ? ESP_PWR_LVL_N6
                      : dbm >= -9 ? ESP_PWR_LVL_N9 : ESP_PWR_LVL_N12;
  BLEDevice::setPower(l, ESP_BLE_PWR_TYPE_DEFAULT);
  BLEDevice::setPower(l, ESP_BLE_PWR_TYPE_ADV);
  BLEDevice::setPower(l, ESP_BLE_PWR_TYPE_SCAN);
}
void bleSetPasskey(uint32_t key) { BLESecurity::setPassKey(true, key); }
void bleDeleteBonds() {
#ifdef CONFIG_BLUEDROID_ENABLED
  int n = esp_ble_get_bond_device_num();
  if (n <= 0) return;
  esp_ble_bond_dev_t *list = (esp_ble_bond_dev_t *)malloc(sizeof(esp_ble_bond_dev_t) * n);
  if (!list) return;
  esp_ble_get_bond_device_list(&n, list);
  for (int i = 0; i < n; i++) esp_ble_remove_bond_device(list[i].bd_addr);
  free(list);
#endif
}
void bleDisconnect(uint16_t conn) { if (bleServer) bleServer->disconnect(bleServer->getConnId()); }
void bleRequestPhy(uint16_t conn, int phy) { }   // the phone app asks for Long Range itself

#include "soc/soc_caps.h"
#include "sdkconfig.h"
#if defined(CONFIG_BLUEDROID_ENABLED) && (defined(SOC_BLE_50_SUPPORTED) || defined(CONFIG_BT_BLE_50_FEATURES_SUPPORTED))
#define C3_BTLINK 1
#pragma message("C3 Control: Bluetooth Long Range board link is ON for this core")
// ----------------------------------------------------------------------------
//  Bluetooth Long Range board link (Coded PHY, S8)
//  Instance 0: normal connectable advertising so phones can find and pair.
//  Instance 1: Coded-PHY extended advertising that carries our encrypted frames.
//  Every board also scans Coded PHY and feeds what it hears into the same
//  packet queue as ESP-NOW. Bluetooth 5 rule: once extended advertising is used,
//  legacy advertising commands are refused, so phones are advertised here too.
// ----------------------------------------------------------------------------
static esp_ble_gap_ext_adv_t btAdvInst[2] = {{0, 0, 0}, {1, 0, 0}};
static bool btLinkOn = false;
static uint32_t btScanAt = 0, btLastUpdate = 0;
static bool btScanStarted = false;
struct BtFrame { uint8_t d[244]; uint8_t n; };
static BtFrame btQ[8];
static int btQHead = 0, btQCount = 0;

class ExtScanCb : public BLEExtAdvertisingCallbacks {
  void onResult(esp_ble_gap_ext_adv_report_t r) override {
    if (r.event_type & ESP_BLE_GAP_SET_EXT_ADV_PROP_LEGACY) return;   // only extended (board) packets
    const uint8_t *d = r.adv_data;
    int len = r.adv_data_len, i = 0;
    while (i + 1 < len) {
      int l = d[i];
      if (l == 0 || i + 1 + l > len) break;
      // manufacturer data, company 0xC3C3, then our frame starting with 'C','3'
      if (d[i + 1] == 0xFF && l >= 6 && d[i + 2] == 0xC3 && d[i + 3] == 0xC3 && d[i + 4] == 'C' && d[i + 5] == '3') {
        Pkt k;
        int n = l - 3;
        if (n > 250) return;
        memcpy(k.d, d + i + 4, n);
        k.len = n;
        k.rssi = r.rssi;
        memcpy(k.mac, r.addr, 6);
        k.via = 1;
        btHeard++;
        xQueueSend(pktQueue, &k, 0);
        return;
      }
      i += l + 1;
    }
  }
};

bool btLinkReady() { return btLinkOn && (cfg.link == 0 || cfg.link == 1); }

bool btLinkQueue(const uint8_t *frame, size_t n) {
  if (!btLinkOn || n + 4 > 244 || btQCount >= 8) return false;
  BtFrame &b = btQ[(btQHead + btQCount) % 8];
  b.d[0] = n + 3;  b.d[1] = 0xFF;  b.d[2] = 0xC3;  b.d[3] = 0xC3;   // AD: manufacturer data, company 0xC3C3
  memcpy(b.d + 4, frame, n);
  b.n = n + 4;
  btQCount++;
  return true;
}

void btLinkTask() {
  if (!btLinkOn) return;
  uint32_t now = millis();
  if (!btScanStarted && now > btScanAt) {   // scan params need a moment to settle
    btScanStarted = true;
    if (cfg.link == 0 || cfg.link == 1) BLEDevice::getScan()->startExtScan(0, 0);   // scan forever
  }
  // each frame stays on air ~3 advertising events, then the next one
  if (btQCount && now - btLastUpdate >= 70) {
    BtFrame &b = btQ[btQHead];
    if (esp_ble_gap_config_ext_adv_data_raw(1, b.n, b.d) == ESP_OK) {
      btSent++;
      btQHead = (btQHead + 1) % 8;
      btQCount--;
      btLastUpdate = now;
    }
  }
}

void btLinkStart() {
  // instance 0: connectable advertising for phones (legacy PDU, 1M)
  esp_ble_gap_ext_adv_params_t phoneAdv = {};
  phoneAdv.type = ESP_BLE_GAP_SET_EXT_ADV_PROP_LEGACY_IND;
  phoneAdv.interval_min = 0x80;
  phoneAdv.interval_max = 0xA0;
  phoneAdv.channel_map = ADV_CHNL_ALL;
  phoneAdv.own_addr_type = BLE_ADDR_TYPE_PUBLIC;
  phoneAdv.peer_addr_type = BLE_ADDR_TYPE_PUBLIC;
  phoneAdv.filter_policy = ADV_FILTER_ALLOW_SCAN_ANY_CON_ANY;
  phoneAdv.tx_power = EXT_ADV_TX_PWR_NO_PREFERENCE;
  phoneAdv.primary_phy = ESP_BLE_GAP_PHY_1M;
  phoneAdv.secondary_phy = ESP_BLE_GAP_PHY_1M;
  phoneAdv.sid = 0;
  // flags + 128-bit service UUID c3c30001-8989-4c3c-a000-00000000c3c3 (little endian)
  static uint8_t advData[] = {0x02, 0x01, 0x06, 0x11, 0x07,
                              0xc3, 0xc3, 0x00, 0x00, 0x00, 0x00, 0x00, 0xa0, 0x3c, 0x4c, 0x89, 0x89, 0x01, 0x00, 0xc3, 0xc3};
  static uint8_t rsp[31];
  size_t nl = cfg.name.length() > 29 ? 29 : cfg.name.length();
  rsp[0] = nl + 1; rsp[1] = 0x09;
  memcpy(rsp + 2, cfg.name.c_str(), nl);
  esp_ble_gap_ext_adv_set_params(0, &phoneAdv);
  delay(20);
  esp_ble_gap_config_ext_adv_data_raw(0, sizeof(advData), advData);
  delay(20);
  esp_ble_gap_config_ext_scan_rsp_data_raw(0, nl + 2, rsp);
  delay(20);

  bool boardLink = cfg.link == 0 || cfg.link == 1;
  if (boardLink) {
    // instance 1: Coded PHY (S8 on the primary channels) for the board-to-board link
    esp_ble_gap_ext_adv_params_t lr = {};
    lr.type = ESP_BLE_GAP_SET_EXT_ADV_PROP_NONCONN_NONSCANNABLE_UNDIRECTED;
    lr.interval_min = 0x20;   // 20 ms
    lr.interval_max = 0x28;
    lr.channel_map = ADV_CHNL_ALL;
    lr.own_addr_type = BLE_ADDR_TYPE_PUBLIC;
    lr.peer_addr_type = BLE_ADDR_TYPE_PUBLIC;
    lr.filter_policy = ADV_FILTER_ALLOW_SCAN_ANY_CON_ANY;
    lr.tx_power = cfg.lrtx;   // up to +20 dBm (the chip picks the nearest level it supports)
    lr.primary_phy = ESP_BLE_GAP_PHY_CODED;
    lr.secondary_phy = ESP_BLE_GAP_PHY_CODED;
    lr.sid = 1;
    esp_ble_gap_ext_adv_set_params(1, &lr);
    delay(20);
    static uint8_t first[] = {0x03, 0xFF, 0xC3, 0xC3};
    esp_ble_gap_config_ext_adv_data_raw(1, sizeof(first), first);
    delay(20);

    BLEScan *sc = BLEDevice::getScan();
    sc->setExtendedScanCallback(new ExtScanCb());
    esp_ble_ext_scan_params_t sp = {};
    sp.own_addr_type = BLE_ADDR_TYPE_PUBLIC;
    sp.filter_policy = BLE_SCAN_FILTER_ALLOW_ALL;
    sp.scan_duplicate = BLE_SCAN_DUPLICATE_DISABLE;
    sp.cfg_mask = ESP_BLE_GAP_EXT_SCAN_CFG_CODE_MASK;    // listen on Coded PHY only
    sp.coded_cfg.scan_type = BLE_SCAN_TYPE_PASSIVE;
    sp.coded_cfg.scan_interval = 0xA0;                   // 100 ms
    sp.coded_cfg.scan_window = 0x60;                     //  60 ms (leaves air time for Wi-Fi)
    sc->setExtScanParams(&sp);
    btScanAt = millis() + 1500;
  }
  esp_ble_gap_ext_adv_start(boardLink ? 2 : 1, btAdvInst);
  btLinkOn = boardLink;
  Serial.printf("[boot] Bluetooth: phones + %s\n", boardLink ? "Long Range board link (Coded PHY)" : "no board link");
}

void bleStartAdv() { esp_ble_gap_ext_adv_start(1, &btAdvInst[0]); }   // phones (instance 0)

#else
#define C3_BTLINK 0
#pragma message("C3 Control: Bluetooth Long Range board link is OFF (core needs Bluedroid + BLE 5)")
void bleStartAdv() { BLEDevice::startAdvertising(); }
bool btLinkReady() { return false; }
bool btLinkQueue(const uint8_t *frame, size_t n) { return false; }
void btLinkTask() { }
#endif

void startBle() {
  BLEDevice::init(cfg.name.c_str());
  BLEDevice::setMTU(247);
  bleSetPower(cfg.btx);

  BLESecurity *sec = new BLESecurity();
  sec->setPassKey(true, cfg.key);
  sec->setCapability(ESP_IO_CAP_OUT);
  sec->setAuthenticationMode(true, true, true);

  bleServer = BLEDevice::createServer();
  bleServer->setCallbacks(new SrvCb());
  BLEService *svc = bleServer->createService(SVC_UUID_STR);
  BLECharacteristic *rx = svc->createCharacteristic(RX_UUID_STR,
      BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR | BLECharacteristic::PROPERTY_WRITE_AUTHEN);
  txChr = svc->createCharacteristic(TX_UUID_STR,
      BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY | BLECharacteristic::PROPERTY_READ_AUTHEN);
#ifdef CONFIG_BLUEDROID_ENABLED
  rx->setAccessPermissions(ESP_GATT_PERM_WRITE_ENC_MITM);
  txChr->setAccessPermissions(ESP_GATT_PERM_READ_ENC_MITM);
#endif
  txChr->addDescriptor(new BLE2902());
  txChr->setValue("C3");
  rx->setCallbacks(new RxCb());
  svc->start();

#if C3_BTLINK
  btLinkStart();
#else
  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SVC_UUID_STR);
  adv->setScanResponse(true);
  BLEDevice::startAdvertising();
#endif
}
#endif

void handleBleEvent(const Ev &e) {
  if (e.kind == 1) {
    int u = bleUser(e.conn);
    if (u >= 0) { users[u].refs++; }
    else {
      u = newUser(1);
      if (u < 0) { bleDisconnect(e.conn); return; }
      users[u].conn = e.conn;
      users[u].mtu = e.mtu;
      users[u].refs = 1;
      users[u].authed = true;   // Bluetooth link is passkey-paired
    }
#if !C3_BLE4
    if (cfg.bleLr) { phyConn = e.conn; phyAt = millis(); }
#endif
    if (bleRefs() < MAX_BLE) bleStartAdv();   // let more phones join
  } else if (e.kind == 2) {
    int u = bleUser(e.conn);
    if (u >= 0 && --users[u].refs <= 0) users[u] = User();
    bleStartAdv();
  } else if (e.kind == 3) {
    int u = bleUser(e.conn);
    if (u >= 0) users[u].mtu = e.mtu;
  } else if (e.kind == 4) {   // paired: now it is safe to ask for Long Range
    // While the board-to-board Long Range link is running, keep phones on the
    // normal (fast, short-packet) PHY: Coded packets to the phone are 8x longer
    // and collide with the board link, which made phones drop (status 8).
    if (cfg.bleLr && !btLinkReady()) { phyConn = e.conn; phyAt = millis(); }
  } else {
    handleCommand(bleUser(e.conn), String(e.text));
  }
}

// ======================================================================
//  Web page (off by default, turn on from the app: SET web 1)
// ======================================================================
void webHome() {
  if (!cfg.web) { web.send(403, "text/plain", "Web page is off. Use the C3 Control app."); return; }
  String h = F("<!DOCTYPE html><html><head><meta name=viewport content='width=device-width'>"
               "<meta http-equiv=refresh content=3><style>body{font-family:sans-serif;margin:8px}"
               "td{padding:2px 8px}</style></head><body>");
  h += "<h3>C3 board " + hexId(cfg.id) + " (" + cfg.nick + ")</h3><table>";
  h += "<tr><td>Phones</td><td>" + String(countKind(1)) + " BLE, " + String(countKind(2)) + " Wi-Fi</td></tr>";
  h += "<tr><td>WiFi TX</td><td>" + String(WiFi.getTxPower() / 4.0, 1) + " dBm</td></tr>";
  for (auto &p : peers) {
    if (!p.id) continue;
    h += "<tr><td>" + hexId(p.id) + " " + p.nick + "</td><td>" + peerVia(p) + " " + String(peerRssi(p)) + " dBm</td></tr>";
  }
  h += "<tr><td>Free RAM</td><td>" + String(ESP.getFreeHeap() / 1024) + " KB</td></tr></table></body></html>";
  web.send(200, "text/html", h);
}

// ======================================================================
void setup() {
  Serial.begin(115200);
  delay(500);
  evQueue = xQueueCreate(8, sizeof(Ev));
  pktQueue = xQueueCreate(24, sizeof(Pkt));
  csiQueue = xQueueCreate(16, sizeof(CsiItem));
  for (int i = 0; i < MAX_TCP; i++) tcpUser[i] = -1;
  Serial.println("\n[boot] C3 Control " FW_VERSION);
  loadSettings();
  Serial.printf("[boot] settings ok, board %s, last restart: %s\n", hexId(cfg.id).c_str(), resetWhy());
  if (cfg.far) Serial.println("[boot] FAR MODE: Bluetooth Long Range only, Wi-Fi off");

  // High Wi-Fi power can brown out some SuperMini boards: fall back if that happened
  if (esp_reset_reason() == ESP_RST_BROWNOUT && cfg.wtx > 8.5) {
    cfg.wtx = 8.5;
    prefs.putFloat("wtx", 8.5);
    if (cfg.lrtx > 9) { cfg.lrtx = 9; prefs.putInt("lrtx", 9); }
    brownoutFallback = true;
  }

  startWifi();
  Serial.println("[boot] Wi-Fi ok");
  if (prefs.getBool("spreadAfter", false)) { prefs.putBool("spreadAfter", false); srvSpreadAt = millis() + 90000; }
  startBle();
  Serial.println("[boot] Bluetooth ok");
  web.on("/", webHome);
  web.begin();
  Serial.printf("Board %s (%s)  hotspot %s  app port %d  BLE %s passkey %06lu\n", hexId(cfg.id).c_str(),
                cfg.nick.c_str(), cfg.ssid.c_str(), APP_PORT, cfg.name.c_str(), (unsigned long)cfg.key);
}

void radioReport() {
  static uint32_t last = 0;
  if (millis() - last < 10000) return;
  last = millis();
  uint8_t ch = 0; wifi_second_chan_t sc;
  esp_wifi_get_channel(&ch, &sc);
  int peersSeen = 0;
  for (auto &p : peers) if (p.id && peerVia(p) != "lost") peersSeen++;
  Serial.printf("[radio] BT send %s (restarts %lu) %s\n", btAdvOn ? "on" : "OFF", (unsigned long)btAdvFix, btErr);
  Serial.printf("[radio] BT listen %s | any BLE seen %lu | Long Range seen %lu | listen restarts %lu\n",
                btScanOn ? "on" : "OFF", (unsigned long)btAny, (unsigned long)btLr, (unsigned long)btScanFix);
  Serial.printf("[radio] board %s ch %u link %d | BT-LR sent %lu heard %lu | ESP-NOW sent %lu failed %lu (%s) heard %lu | rejected %lu | boards seen %d | phones %d BT %d Wi-Fi | heap %u KB\n",
                hexId(cfg.id).c_str(), ch, cfg.link, (unsigned long)btSent, (unsigned long)btHeard, (unsigned long)enSent, (unsigned long)enFail,
                enFail ? esp_err_to_name(lastSendErr) : "ok", (unsigned long)enHeard, (unsigned long)rejected,
                peersSeen, countKind(1), countKind(2), ESP.getFreeHeap() / 1024);
}

void loop() {
  radioReport();
  if (spreadNew) {
    char m[200];
    portENTER_CRITICAL(&spreadMux);
    memcpy(m, spreadMsg, sizeof(m));
    spreadNew = false;
    portEXIT_CRITICAL(&spreadMux);
    toAll("{\"t\":\"spread\",\"msg\":" + q(String(m)) + ",\"busy\":" + String(spreadBusy ? 1 : 0) + "}\n");
  }
  // Bluetooth events and commands
  Ev e;
  while (xQueueReceive(evQueue, &e, 0) == pdTRUE) handleBleEvent(e);

  // ask the newest Bluetooth phone for Long Range (Coded PHY) after pairing settles
  if (phyConn != 0xFFFF && millis() - phyAt > 1500) {
    bleRequestPhy(phyConn, 3);
    phyConn = 0xFFFF;
  }

  if (cfg.wifiOn) {
    // Wi-Fi app connections
    WiFiClient nc = tcpSrv.accept();
    if (nc) {
      int slot = -1;
      for (int i = 0; i < MAX_TCP; i++) if (!tcpCli[i] || !tcpCli[i].connected()) { slot = i; break; }
      int u = slot >= 0 ? newUser(2) : -1;
      if (u < 0) { nc.print(err("board full")); nc.stop(); }
      else {
        if (tcpUser[slot] >= 0 && users[tcpUser[slot]].kind == 2) users[tcpUser[slot]] = User();
        tcpCli[slot] = nc;
        tcpCli[slot].setNoDelay(true);
        tcpBuf[slot] = "";
        tcpUser[slot] = u;
        users[u].tcp = slot;
      }
    }
    for (int i = 0; i < MAX_TCP; i++) {
      int u = tcpUser[i];
      if (u < 0) continue;
      if (!tcpCli[i].connected()) {
        if (otaUser == u) { Update.abort(); otaUser = -1; Serial.println("[ota] phone left - update cancelled"); }
        users[u] = User(); tcpUser[i] = -1; continue;
      }
      if (otaUser == u) {   // firmware bytes, not commands
        uint8_t buf[1460];
        while (tcpCli[i].available() && otaGot < otaSize) {
          int want = (int) min((size_t) sizeof(buf), otaSize - otaGot);
          int n = tcpCli[i].read(buf, want);
          if (n <= 0) break;
          if (Update.write(buf, n) != (size_t) n) {
            sendUser(u, err(String("update write failed: ") + Update.errorString()));
            Update.abort(); otaUser = -1; break;
          }
          otaSha.update(buf, n);
          otaGot += n; otaLast = millis();
          if (otaGot >= otaNext) {
            otaNext += 32768;
            sendUser(u, "{\"t\":\"ota\",\"st\":\"prog\",\"got\":" + String(otaGot) + ",\"size\":" + String(otaSize) + "}\n");
          }
        }
        if (otaUser == u && otaGot >= otaSize) {
          uint8_t h[32];
          otaSha.finish(h);
          otaUser = -1;
          if (memcmp(h, otaHash, 32) != 0) { Update.abort(); sendUser(u, err("update damaged in transfer (checksum) - nothing changed, try again")); }
          else if (!Update.end(true)) sendUser(u, err(String("update failed: ") + Update.errorString()));
          else {
            Serial.println("[ota] update OK - restarting");
            sendUser(u, "{\"t\":\"ota\",\"st\":\"done\"}\n");
            deferredRestart = true; deferredAt = millis();
          }
        } else if (otaUser == u && millis() - otaLast > 20000) {
          Update.abort(); otaUser = -1;
          sendUser(u, err("update stopped - no data for 20 s"));
        }
        continue;
      }
      while (tcpCli[i].available()) {
        char ch = tcpCli[i].read();
        if (ch == '\n') { handleCommand(u, tcpBuf[i]); tcpBuf[i] = ""; }
        else if (tcpBuf[i].length() < 220) tcpBuf[i] += ch;
      }
    }

    int n = udp.parsePacket();
    while (n > 0) {
      uint8_t buf[250];
      int len = udp.read(buf, sizeof(buf));
      if (len > 0) processRaw(buf, len, "wifi", 0, udp.remoteIP(), nullptr);
      n = udp.parsePacket();
    }
    radarTask();
    inetTask();
  }

  // other boards - also when Wi-Fi is off (Far mode uses Bluetooth Long Range only)
  Pkt k;
  while (xQueueReceive(pktQueue, &k, 0) == pdTRUE) processRaw(k.d, k.len, k.via ? "bt" : "espnow", k.rssi, IPAddress(), k.mac);
  linkTask();
  probeTask();
  btLinkTask();

  // delayed actions (after replying to the other board)
  if (deferredNetkey.length() && millis() - deferredAt > 1000) {
    applySetting("netkey", deferredNetkey);
    deferredNetkey = "";
  }
  if (deferredRestart && millis() - deferredAt > 1000) ESP.restart();

  web.handleClient();
  delay(2);
}
