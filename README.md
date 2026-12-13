# ESP32-C3 SuperMini – C3 Control

Phones chat through ESP32-C3 SuperMini boards, and control them, from an Android app.

```
Phone A --(Bluetooth or Wi-Fi)--> ESP #1 --(Wi-Fi near / ESP-NOW far)--> ESP #2 --(Bluetooth or Wi-Fi)--> Phone B
```

## Download

**Releases → `latest`** (built automatically by GitHub Actions on every push):

- `C3Control.apk` – Android app (Android 8.0+)
- `C3_Control-firmware.bin` – firmware image for every board (flash at `0x0`)

## Folders

| Folder | What it is |
|---|---|
| `firmware/C3_Control` | Main firmware: Bluetooth (passkey **8989**), Wi-Fi hotspot, board-to-board link, chat |
| `firmware/C3_Antenna_Test` | Simple Wi-Fi signal (RSSI) logger for antenna tests, optional 0.91" OLED |
| `android` | Android app source (Java, no extra libraries) |

## Firmware – Arduino IDE

The **same firmware goes on every board** – each board takes its ID from its chip MAC (e.g. `2C41`).

- Boards Manager: **esp32 by Espressif 4.0.0 or newer**
- Board: **MakerGO ESP32 C3 SuperMini**, USB CDC On Boot: **Enabled**,
  Partition Scheme: **Minimal SPIFFS (1.9MB APP with OTA/128KB SPIFFS)** (needed for over-the-air updates from the app)

If upload fails: hold **BOOT**, tap **RST**, release BOOT, upload again.

### Defaults (maximum range)

| Setting | Default |
|---|---|
| Wi-Fi TX power | 20 dBm (drops to 8.5 dBm by itself after a brown-out reset) |
| Wi-Fi mode | 802.11b (longest range) |
| Bluetooth TX power | +9 dBm, Long Range (Coded PHY) requested after connecting |
| Bluetooth passkey | 8989 |
| Hotspot | `C3-<ID>` / `12345678`, channel 6, up to 10 phones |
| Network key | `c3-net-change-me` – **change it in the app** (Settings → Set on ALL boards) |
| Web page | off (turn on in the app) |

## How it works

- **Private network**: every board-to-board packet is encrypted (ChaCha20) and signed (SipHash) with the
  network key. Packets from boards with another key are dropped and shown as *Rejected* in the app.
- **Phones ↔ board**: Bluetooth (passkey pairing, up to 4 phones) or Wi-Fi on the board's hotspot
  (app logs in with the network key, up to 6 apps / 10 phones).
- **Board ↔ board**: ESP-NOW (far) or Wi-Fi (near, below −65 dBm the higher ID joins the lower ID's hotspot).
  Messages are **relayed up to 3 hops**, so a chain of boards reaches further.
- **Remote control**: from any phone you can read or change another board's settings
  (needs that board's passkey). Settings that could cut a board off (Wi-Fi off, channel, hotspot, ID)
  only work on the board itself.
- **App tabs**: Chat (route + delivery time on every message), Boards (live dashboard + remote control),
  Packets (live monitor of every packet), Settings.

All boards must use the **same channel and network key**.

## Wi-Fi radar (motion sensing)

Pick 2 or more boards in the app's **Radar** tab and press **Start radar**. The boards ping each other
(10-50 times per second) with 802.11n packets and read the Wi-Fi **CSI** (Channel State Information) of every
ping. Twice a second each board sends a small summary per link (signal, "wander" = how much the channel
shape changed, "jitter") to the board you are connected to. The app compares it to a calibrated
"still room" baseline and shows **Still / Motion / Strong motion**, a live graph and a sub-channel heat strip.

- Put the boards 2-5 m apart, with the area to watch between them, at about chest height.
- Press **Calibrate** with the room empty and still for 10 s, then set the sensitivity.
- It detects movement and presence - it cannot show what a person looks like.
- **Room map**: drag the board dots to their real places; lines glow where movement crosses them and a
  circle marks the likely spot (3+ boards give a useful map).
- **Activity**: walking / small movement / empty; **fan or machine** running is learned as steady
  background after a minute, so it does not keep the radar on MOTION. You can also ignore one link.
- **Breathing (experimental)**: when the room is still, the app looks for a slow regular wave (6-30/min).
- While the radar runs, board-to-board pings use 802.11n, so chat and files share the airtime.
- The radar switches itself off after 10 minutes unless the app keeps it alive.

Based on the ideas in [espressif/esp-csi](https://github.com/espressif/esp-csi) and
[ESPectre](https://github.com/francescopace/espectre).

## Notes

- **Long Range Bluetooth** needs a phone with *LE Coded PHY* (Settings tab shows YES/NO).
- Android apps cannot change the phone's own Bluetooth transmit power; the app changes the link settings.
- After changing the passkey or **Unpair all**, forget the board in phone Bluetooth settings and connect again.
- India allows max 4 W (36 dBm) EIRP on 2.4 GHz – 20 dBm + a 16 dBi Yagi is already at that limit.

## Commands (Bluetooth write or TCP line on port 8989)

```
AUTH <netkey>                Wi-Fi only, first line
NAME <your name>             MON 0|1   (packet monitor)
GET                          status of this board
MSG <id|0> <text>            chat (0 = everyone)
RCMD <id> <passkey> <cmd>    GET / SET key value / RESTART on another board
SET wifi wtx wmode ch ssid pass btx blelr name nick key netkey id web  <value>
SCAN   UNPAIR   RESTART
```

## Next steps

1. ~~Device ID, board-to-board link, text chat, auto-switch~~ (done)
2. ~~Private network, multi-user, relaying, remote dashboard, packet monitor~~ (done)
3. Sensors and outputs
4. Image sending
5. Push-to-talk voice
6. Experimental low-res video (near Wi-Fi link only)
