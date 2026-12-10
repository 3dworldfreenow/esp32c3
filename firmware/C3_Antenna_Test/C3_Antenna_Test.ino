// ESP32-C3 SuperMini - Wi-Fi signal (RSSI) tester
// Board: "MakerGO ESP32 C3 SuperMini"
// Shows RSSI on Serial Monitor and on a 0.91" 128x32 SSD1306 OLED (optional).
// Libraries (Library Manager): "Adafruit SSD1306" + "Adafruit GFX Library"

#include <WiFi.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>

// ---- Change these ----
const char* WIFI_SSID = "YourSSID";
const char* WIFI_PASS = "YourPassword";

// OLED wiring: SDA -> GPIO4, SCL -> GPIO5, VCC -> 3.3, GND -> G
// (Avoid GPIO8 = onboard LED and GPIO9 = BOOT button)
#define OLED_SDA 4
#define OLED_SCL 5
#define OLED_ADDR 0x3C

Adafruit_SSD1306 display(128, 32, &Wire, -1);
bool oledOK = false;

void showText(const String& line1, const String& line2 = "") {
  Serial.println(line1 + (line2.length() ? "  " + line2 : ""));
  if (!oledOK) return;
  display.clearDisplay();
  display.setTextColor(SSD1306_WHITE);
  display.setTextSize(1);
  display.setCursor(0, 0);
  display.println(line1);
  display.setTextSize(2);
  display.setCursor(0, 14);
  display.println(line2);
  display.display();
}

void connectWiFi() {
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  // Lower TX power: fixes the SuperMini "stuck on connecting" problem
  // and keeps a high-gain Yagi under the legal EIRP limit.
  WiFi.setTxPower(WIFI_POWER_8_5dBm);

  int dots = 0;
  while (WiFi.status() != WL_CONNECTED) {
    showText("Connecting...", String(dots++));
    delay(500);
    if (dots > 60) {            // ~30 s, then retry
      WiFi.disconnect();
      WiFi.begin(WIFI_SSID, WIFI_PASS);
      WiFi.setTxPower(WIFI_POWER_8_5dBm);
      dots = 0;
    }
  }
  showText("Connected", WiFi.localIP().toString());
  delay(1500);
}

void setup() {
  Serial.begin(115200);
  delay(1000);

  Wire.begin(OLED_SDA, OLED_SCL);
  oledOK = display.begin(SSD1306_SWITCHCAPVCC, OLED_ADDR);
  if (!oledOK) Serial.println("OLED not found - Serial only");

  connectWiFi();
}

void loop() {
  if (WiFi.status() != WL_CONNECTED) connectWiFi();

  // Average 10 readings for a steadier number
  long sum = 0;
  for (int i = 0; i < 10; i++) {
    sum += WiFi.RSSI();
    delay(100);
  }
  int rssi = sum / 10;

  String quality = rssi > -55 ? "Great" : rssi > -67 ? "Good"
                 : rssi > -75 ? "Fair"  : "Weak";

  showText("WiFi RSSI - " + quality, String(rssi) + " dBm");
}
