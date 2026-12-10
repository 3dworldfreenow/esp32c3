# ESP32-C3 SuperMini – C3 Control

Control an ESP32-C3 SuperMini from an Android phone over Bluetooth, plus a Wi-Fi hotspot test page.

## Download

**Releases → `latest`** has the newest builds (made automatically by GitHub Actions on every push):

- `C3Control.apk` – Android app (Android 8.0+)
- `C3_Control-firmware.bin` – ready-made firmware image (flash at address `0x0`)

## Folders

| Folder | What it is |
|---|---|
| `firmware/C3_Control` | Main firmware: Bluetooth control (passkey **8989**) + Wi-Fi hotspot web page |
| `firmware/C3_Antenna_Test` | Simple Wi-Fi signal (RSSI) logger for antenna testing, with optional 0.91" OLED |
| `android` | Android app source (Java, no extra libraries) |

## Firmware – Arduino IDE settings

- Boards Manager: **esp32 by Espressif 4.0.0 or newer** (the Bluetooth library changed in 4.0)
- Board: **MakerGO ESP32 C3 SuperMini**
- USB CDC On Boot: **Enabled**
- Partition Scheme: **Huge APP (3MB No OTA/1MB SPIFFS)**

If upload fails: hold **BOOT**, tap **RST**, release BOOT, upload again.

## Using it

1. Flash the firmware, install the app.
2. In the app, check the passkey (default `8989`) and tap **Connect**.
   The app tries to fill in the passkey by itself; if Android shows a popup, type the passkey there.
3. Control from the phone:
   - **Phone Bluetooth**: link speed 1M / 2M / Long Range (S2, S8), connection priority, live RSSI
   - **ESP32 Wi-Fi**: on/off, TX power, mode (802.11b for range), channel, hotspot name and password, Wi-Fi scan
   - **ESP32 Bluetooth**: TX power, name, passkey, unpair all, restart

The Wi-Fi hotspot (`C3-Tester`, password `12345678`) also has a tiny web page at http://192.168.4.1.

### Notes

- **Long Range** needs a phone that supports *LE Coded PHY* – the app shows YES/NO. The phone connects normally first, then switches to Long Range.
- Android apps cannot change the phone's own Bluetooth transmit power; the app changes the *link* settings instead.
- After changing the passkey or using **Unpair all**, forget `C3-Control` in the phone's Bluetooth settings and connect again.
- India allows max 4 W (36 dBm) EIRP on 2.4 GHz – keep TX power low with high-gain antennas.

## Bluetooth commands

The firmware accepts text commands on characteristic `c3c30002-8989-4c3c-a000-00000000c3c3`
and answers with JSON lines on `c3c30003-…` (service `c3c30001-…`):

```
GET
SET wifi 0|1        SET wtx 2..20       SET wmode 0|1|2     SET ch 1..13
SET ssid <name>     SET pass <8+ chars or ->
SET btx -12..9      SET name <name>     SET key 0..999999   SET phy 1|2|3
SCAN                UNPAIR              RESTART
```
