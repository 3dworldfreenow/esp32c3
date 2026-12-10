# ESP32-C3 SuperMini – C3 Control

Phones chat through ESP32-C3 SuperMini boards, and control them, from an Android app.

```
Phone A --(Bluetooth or Wi-Fi)--> ESP #1 --(Wi-Fi near / ESP-NOW far)--> ESP #2 --(Bluetooth or Wi-Fi)--> Phone B
```

## Download

**Releases → `latest`** (built automatically by GitHub Actions on every push):

- `C3Control.apk` – Android app (Android 8.0+)
- `C3_Control-firmware.bin` – firmware image with **ID 1** (flash at `0x0`; change the ID later from the app)

## Folders

| Folder | What it is |
|---|---|
| `firmware/C3_Control` | Main firmware: Bluetooth (passkey **8989**), Wi-Fi hotspot, board-to-board link, chat |
| `firmware/C3_Antenna_Test` | Simple Wi-Fi signal (RSSI) logger for antenna tests, optional 0.91" OLED |
| `android` | Android app source (Java, no extra libraries) |

## Firmware – Arduino IDE

1. Set a different `DEVICE_ID` at the top of `C3_Control.ino` for each board (1, 2, 3 …).
2. Boards Manager: **esp32 by Espressif 4.0.0 or newer**
3. Board: **MakerGO ESP32 C3 SuperMini**, USB CDC On Boot: **Enabled**,
   Partition Scheme: **Huge APP (3MB No OTA/1MB SPIFFS)**

If upload fails: hold **BOOT**, tap **RST**, release BOOT, upload again.

Each board then has:

| | Board #1 | Board #2 |
|---|---|---|
| Bluetooth name | `C3-1` | `C3-2` |
| Hotspot | `C3-1` / `12345678` | `C3-2` / `12345678` |
| Web page / app Wi-Fi | http://192.168.11.1 | http://192.168.12.1 |

## How the links work

- **Phone ↔ its board**: Bluetooth (long range, passkey) or Wi-Fi (join the board's hotspot – faster).
  The app uses Wi-Fi automatically when the phone is on a board's hotspot, otherwise Bluetooth.
- **Board ↔ board**:
  - **ESP-NOW** (far): always on, every board says hello every 2 s.
  - **Wi-Fi (near)**: when another board is stronger than −65 dBm, the board with the higher ID joins the
    lower ID's hotspot; it drops back to ESP-NOW below −80 dBm.
  - All boards must use the **same channel and hotspot password**.
- **Auto-switch**: with "Auto-switch to nearest ESP32" on, the app moves its Bluetooth link to a board that is
  10 dB stronger than the current one.

The app's **Log** shows each message's route, e.g.

```
-> msg 5: phone -> board #1 -> ESP-NOW (far) -> #2 ... waiting
OK msg 5 delivered to #2 in 38 ms (ESP-NOW (far), -71 dBm)
<- msg 3 from #2: board #2 -> Wi-Fi (near), -48 dBm -> board #1 -> phone by Bluetooth
```

## Notes

- **Long Range Bluetooth** needs a phone with *LE Coded PHY* (the app shows YES/NO).
- Android apps cannot change the phone's own Bluetooth transmit power; the app changes the link settings.
- After changing the passkey or **Unpair all**, forget the board in phone Bluetooth settings and connect again.
- India allows max 4 W (36 dBm) EIRP on 2.4 GHz – keep TX power low with high-gain antennas.

## Commands (Bluetooth write or TCP line on port 8989)

```
GET                       status (JSON)
MSG <id> <text>           chat to board <id>, 0 = all
SET wifi 0|1  wtx 2..20  wmode 0|1|2  ch 1..13  ssid <name>  pass <8+ or ->
SET btx -12..9  name <name>  key 0..999999  phy 1|2|3  id 1..200
SCAN   UNPAIR   RESTART
```

Replies are JSON lines: `st` status, `chat`, `sent`, `ack`, `link`, `scan`, `msg`, `err`.

## Next steps

1. ~~Device ID, board-to-board link, text chat, auto-switch~~ (done)
2. Image sending
3. Push-to-talk voice
4. Experimental low-res video (near Wi-Fi link only)
