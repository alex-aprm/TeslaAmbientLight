# Overview
I want ambient light in my Tesla Model 3. More, I want it to react to car controls.
## Ideas:
- Show blind spot alerts when changing lanes
- Show turn signals
- Show gear by short animation
- Indicate open doors
- Indicate seat heat
- Indicate unlatched seatbelt
- Whatever...

It should also response to day/night ambient light, don't disrupt or disturb, and look fancy.

Installation without cutting any wire.

# Demo
![image](images/overview1.jpg)
![image](images/overview2.jpg)
![image](images/overview3.jpg)
![image](images/overview4.jpg)
![image](images/overview5.jpg)

https://www.youtube.com/shorts/Xc-fdAo0e8E

# Features

What's actually implemented today:

**Door strips**
- Idle ambient gradient (blue → cyan/yellow) while the car is awake
- Welcome animation when the car wakes up or a door closes. By default a random one of ten effects plays each time; a single effect or the stock white sweep (`WELCOME_STOCK`) can be selected with `carLight.welcomeEffect` in `setup()`: `WELCOME_WIPE`, `WELCOME_BLOOM`, `WELCOME_COLLIDE`, `WELCOME_SPARKLE`, `WELCOME_RAINBOW`, `WELCOME_BREATHE`, `WELCOME_SCANNER`, `WELCOME_STACK`, `WELCOME_HEARTBEAT`, `WELCOME_METEOR`. Try them in the emulator first
- Door-open indicator (full red) on the open door, dim red on the others
- Turn signal on the front segment, side-matched to the indicator: LEDs light one by one from the start of the strip, then go dark one by one from the start (0.1 s each way), following the real lamp phase. The first wave keeps running along the rest of the strip and wipes the idle light to black; when the signal ends the idle light fades back in
- Unbuckled seatbelt alert: the door of an occupied, unbuckled seat blinks red while in Drive (all alerting doors in sync)
- Everything goes dark in Reverse
- Blind-spot warning (red front segment)
- Combined turn + blind-spot (mixed red / yellow)
- Autopilot hands-on cues: required (subtle blue), warning (stronger blue), alert (flashing blue)
- Sleeps with the car: lights off when the center display turns off

**Mirror caps**
- Blind-spot indicator (orange center)
- Turn-into-blind-spot (red, full mirror)
- Autopilot hands-on cues mirroring the door-strip alerts

**Footwell**
- Warm white when in Park, off while driving (R / N / D)
- Two hardware paths: PWM for halogen-style fixtures, or addressable RGB

**Door pocket light**
- Simple on/off, driven either as a GPIO or as a single NeoPixel

**Auto brightness**
- Tracks the car's display backlight signal so the ambient light follows day/night
- Brightness floor when a door is open or the car is in Park

**Ambient-light setting follow**
- Mirrors the car's *Ambient Light* toggle from the UI (decoded from chassis CAN `0x273`, bit 0 of byte 5). When the driver turns ambient light off in the car, the strips fade out; turning it back on restores them.
- Some RWD trims don't have the Ambient Light setting in the UI and may not transmit the bit (or transmit it as always-zero), which would leave the strips permanently off. For those cars, set `car.useAmbientLightSetting = false;` in `setup()` (next to the existing `car.openFrunkWithDoor = true;` line). The strips then stay on whenever the center display is on.

**Connectivity & ops**
- Master runs its own Wi-Fi AP that the door slaves join (or optionally joins an existing AP)
- UDP broadcast on port `3333`; adaptive cadence (30 ms when something is happening, 10 s when idle) keeps the channel quiet
- [Android app](#android-app) over Bluetooth LE: finds the modules by itself, sets them up, updates their firmware, changes colours / welcome animation / features and shows diagnostics — no need to pull door cards apart
- ArduinoOTA over Wi-Fi stays available as a second way in (`WIFI_OTA`)
- Role, Wi-Fi network, password and light settings are stored in flash, so one firmware binary is reused for all five nodes

**Master-only CAN-out helpers** (not bound to a UI yet, but wired in `Car`): `unlock()`, `unlockRemote()`, `openFrunk()`, `wakeup()`

# Architecture

One master ESP32 + four door slaves, all on a single Wi-Fi network that the master itself hosts.

```
                 Vehicle CAN ─┐
                              ├──► [ master ESP32 ]  ──Wi-Fi/UDP──►  4× door ESP32  ──► LED strips + mirror + pocket
                 Chassis CAN ─┘                                       (one per door)
```

**Master.** Subscribes to a small set of CAN IDs on both buses:

| Bus     | ID    | Used for                                         |
|---------|-------|--------------------------------------------------|
| V-CAN   | 0x3F5 | Turn signals, headlight state, display brightness |
| V-CAN   | 0x102 | Left-side doors (open + handle pull)              |
| V-CAN   | 0x103 | Right-side doors (open + handle pull)             |
| V-CAN   | 0x2E1 | Vehicle status (incl. frunk)                      |
| V-CAN   | 0x118 | Gear selector                                     |
| V-CAN   | 0x3A1 | Seatbelts (seat occupied and unbuckled)           |
| C-CAN   | 0x399 | Autopilot state, blind-spot detection, hands-on   |
| C-CAN   | 0x273 | Vehicle control frame (template for TX) + ambient-light bit |

Two CAN paths are supported: external MCP2515 over SPI (plain ESP32) or the native TWAI controller (Autosports ESP32 CAN board) — see [Boards](#boards). The two lines can be connected either way round: the master recognises the vehicle bus by the door frames (`0x102`, `0x103`) and swaps the inputs itself.

The master runs a per-door state machine in `CarLight::processCarState` that maps those CAN signals into one of ~10 light states per door (`IDLE`, `DOOR_OPEN`, `TURNING`, `BLIND_SPOT`, `HANDS_ON_*`, etc.) plus one footwell state.

**Wire protocol.** Master broadcasts state to `255.255.255.255:3333`. Each packet:

```
byte 0       brightness                       (1 byte)
bytes 1..20  per door, repeated 4 times:
               state            (1 byte)
               age low → high   (4 bytes, little-endian)
byte 21      welcome effect                   (1 byte)
bytes 22..23 feature switches, little-endian  (see Feature in Settings.h)
byte 24      brightness scale, 255 = 100 %
bytes 25..27 colour at the front of the car   (R, G, B)
bytes 28..30 colour at the rear of the car    (R, G, B)
```

Bytes 22..30 are the car-wide settings made in the app. They live on the master and ride along with every packet, so a door module needs no settings of its own. Older door firmware ignores them.

`age` is "milliseconds since this state was entered on the master." Slaves use it to align local animations (turn-signal wipe, hands-on flash) with the master's clock — there is no shared time synchronisation otherwise.

Blink phases are states of their own, timed by the master: `TURNING_LIGHT` / `TURNING_DARK` (and the `TURNING_BLIND_SPOT_*` pair) follow the car's turn-lamp bit, `BELT_ALERT_LIGHT` / `BELT_ALERT_DARK` alternate every 0.5 s. Door modules never derive a blink from `age`; they only animate the 0.1 s wipe inside the current state. The master always passes the dark phase after a lit one and holds each for at least the wipe time.

# Emulator

**[Open the live emulator](https://alex-aprm.github.io/TeslaAmbientLight/emulator.html)**

![Emulator: both sides of the car with the emulated strips, controls below](images/emulator.jpg)

Open `emulator.html` in a browser — no build step. It runs a JavaScript port of the firmware as five separate controllers (master + four door modules, each with its own clock and loop) connected by an emulated UDP broadcast with adjustable delay and packet loss, and draws every strip, mirror, pocket and footwell light. Virtual car controls: display, ambient setting, gear, brightness, turn signals, blind spot, autosteer / hands-on, doors, seatbelts. Slow the simulation down to inspect short animations. Keep it in sync when changing `CarLight.cpp`, `DoorLight.cpp`, `MirrorLight.cpp` or `FootLight.cpp`.

The pictures embedded in `emulator.html` are made from ["TeslaModel3-Mai2021-39"](https://commons.wikimedia.org/wiki/File:TeslaModel3-Mai2021-39.jpg) and ["TeslaModel3-Mai2021-37"](https://commons.wikimedia.org/wiki/File:TeslaModel3-Mai2021-37.jpg) by Ot, licensed [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0): cropped and joined into one picture per side (the rear doors are composed from the front right door card), then darkened and relit at runtime.

**Slaves.** Each slave joins the AP, picks up its UDP socket, and renders the state to:
- A long door-strip composed of *front + B-pillar + rear* segments (one physical strip, but the front and rear modules are addressed by different door nodes — front nodes drive `[0 .. front-1]`, rear nodes drive `[front+pillar .. end]`)
- A short mirror-cap strip (front doors only, but lit by the same node)
- A pocket light (GPIO or single NeoPixel)

Slaves never read the CAN bus and have no knowledge of Tesla's protocol — only the lighting state machine. Animation buffers are kept in floating-point and resolved per frame by `_fadeColor` / `_fadeBrightness`, then pushed to `Adafruit_NeoPixel` for addressable strips or to the LEDC PWM peripheral for halogen-style footwell channels.

**Why this split?**
- Centralising the LED strips on the master would mean long signal runs through the body — unreliable for WS2812-class addressable LEDs (electrical noise, timing drift).
- Putting an MCU in each door avoids cutting any factory wiring; the only thing that travels between doors is Wi-Fi.
- One-way UDP + adaptive cadence means slaves can drop in and out without master state being affected.

My TM3 is RWD, where the factory door-pocket light wires are inactive. I reuse those wires for low-voltage power delivery to each door slave. See "wiring" below.

# Android app

The app in [`android/`](android) talks to the modules over Bluetooth LE. Every module — master and doors — advertises itself, so the app lists them as soon as the car is on; nothing has to be paired.

<p>
  <img src="images/app-modules.png" width="24%" alt="Modules tab: firmware update and the modules in range">
  <img src="images/app-lights.png" width="24%" alt="Lights tab: colours, brightness and welcome animation">
  <img src="images/app-diagnostics.png" width="24%" alt="Diagnostics tab: state of the master module">
  <img src="images/app-test.png" width="24%" alt="Test tab: simulated car state">
</p>

- **Modules** — the modules in range with role, firmware version and signal. Blink a module to see which one it is, assign or change its role, restart it, erase its settings. *Set up for all modules* writes your own Wi-Fi network name, Wi-Fi password and module password to every module and restarts them.
- **Firmware update** — *Update all* sends the newest firmware to every module that is behind, the master last, and checks that each one comes back on the new version. The firmware comes from the images bundled with the app, from the latest [GitHub release](https://github.com/alex-aprm/TeslaAmbientLight/releases), or from a `.bin` file you pick. An image built for another chip is refused, and a firmware that fails to start is rolled back by the bootloader.
- **Lights** — colour gradient along the side of the car (presets or your own two colours), brightness, welcome animation (with a Play button), and switches for turn signals, blind spot, Autopilot alerts, belt alert, open-door warning, dark in Reverse, footwell, pocket and mirror lights, right-hand drive and more. Changes show on the car immediately.
- **Diagnostics** — per module: uptime, last restart reason, memory, Wi-Fi link, light packets; on the master also both CAN buses and everything it currently reads from the car. Common faults are spelled out ("only 3 of 4 doors connected", "no frames on the chassis bus", "last restart was a brownout").
- **Test** — make the lights show a situation you choose (gear, turn signals, blind spot, hands-on alerts and so on) instead of what the car reports. Nothing is sent to the car.

Build it with Android Studio or `cd android && ./gradlew assembleDebug`. `tools/build-firmware.sh` builds the firmware (ESP32-S3 and plain ESP32) and packs the images into the app, so it can update the car without an internet connection. Pushing a tag `vX.Y.Z` (matching `Version.h`) lets the [release workflow](.github/workflows/release.yml) build the images and the APK and attach them to the release.

To look around without a car, start the app with a simulated one: `adb shell am start -n io.github.alexaprm.tal/.MainActivity --ez demo true`.

**Security.** All settings and updates need the module password (the firmware default is `12345678`, the same value as `passwordOTA`). It is never sent over the air: the app proves it knows it (HMAC-SHA256 over a random challenge), and new Wi-Fi and module passwords travel encrypted with a key derived from the current one. Change the default — until you do, anyone within Bluetooth range can reconfigure or reflash the modules, and the master can send CAN frames. The Bluetooth link itself is not encrypted, so what the lights are doing and the diagnostics are readable by a nearby sniffer.

The protocol is documented at the top of [`BleConfig.cpp`](BleConfig.cpp); [`Protocol.kt`](android/app/src/main/java/io/github/alexaprm/tal/Protocol.kt) is the app's side of it.

# Requirements

## Tools
- Pliers
- Dupont terminals crimper (optional)
![image](images/tools-crimper.png)
- Soldering iron
- Pry tool
- Torx set
- Needle to change pins

## Components
- ESP 32 (with USB) x5
- MCP2515 x2
- DC-DC converter (1 or more)
- Tesla CAN connector. If you can`t find one with 6 wires (2 big pins for power, which have no corresponding pins in the car and 2x2 for CAN buses), buy 2 and move pins. Or take pins from the next one, there are unused ones. 
![image](images/connector-can3.png)
- Tesla Diagnostic Breakout (optional). Use to get power from central console socket without cutting wires.
![image](images/connector-power1.png)
- Insulating tape
- Soundproofing tape
- Fuse with holder

**Please, make sure you know what to do and have an experience with electricity. Disconnect both batteries before proceed.
Do this at your own risk.**

# Boards

The firmware supports a few different ESP32 variants. Pick the right one for each role and set the matching `#define` / variable in `TeslaAmbientLight.ino`.

## Master

The master is wired to both Vehicle CAN and Chassis CAN. Which line goes to which input does not matter, it is detected automatically (CAN-H and CAN-L within a line still do). Two options:

- **Plain ESP32 + 2× MCP2515.** Default build. Both CAN buses go through external MCP2515 controllers over SPI. Uses `Car::init(vCanPin, cCanPin)` with chip-select pins 5 (V-CAN) and 13 (C-CAN). Set `#define AUTOSPORT_ESP32 false`.
- **Autosports ESP32 CAN board.** Has a built-in TWAI/CAN transceiver, so Vehicle CAN runs natively on the SoC and only Chassis CAN needs an MCP2515. Uses `Car::initAS(cCanPin, vCanRxPin, vCanTxPin)`. Set `#define AUTOSPORT_ESP32 true`.

The master also brings up the Wi-Fi AP that the door slaves connect to.

## Slaves (one per door)

Any small ESP32 with enough GPIOs for `ledPin`, `pocketLedPin`, and `mirrorPin` works. The sketch ships with pin maps for three targets, selected automatically by the Arduino core's `CONFIG_IDF_TARGET_*` macros:

| Board       | `pocketLedPin` | `mirrorPin` | `ledPin` |
|-------------|----------------|-------------|----------|
| ESP32-S3    | 10             | 11          | 12       |
| ESP32-C3    | 2              | 4           | 3        |
| Plain ESP32 | 14             | 15          | 12       |

ESP32-C3 and ESP32-S3 are recommended for the doors — they're smaller, cheaper, and have native USB for OTA recovery. Plain ESP32 also works.

Each slave's role (`DOOR_FRONT_RIGHT`, `DOOR_FRONT_LEFT`, `DOOR_REAR_RIGHT`, `DOOR_REAR_LEFT`) is set per node. You can either edit `role` and reflash with `saveRoleToEEPROM = true` once per node, or hardcode it per build.

# Passwords — change before flashing

`TeslaAmbientLight.ino` ships with placeholder credentials that are public in this repository:

- `ssid = "T3LIGHT"` — the AP SSID broadcast by the master.
- `password = "12345678"` — the WPA2 password for the master AP (and the credential the door slaves use to join it).
- `passwordOTA = "12345678"` — the Arduino OTA password used by every node, master and slaves.

These are only the defaults of a module that has never been set up: on its first start a module copies them to flash, and after that they are changed from the [Android app](#android-app) (*Set up for all modules*), not by reflashing. `passwordOTA` is the **module password**: it protects Bluetooth setup and updates, and ArduinoOTA if you enable it.

**You must change all three to your own values — in the sketch before the first flash, or in the app right after.** If you don't:

- Anyone within Wi-Fi range can join your AP using the credentials in this repo.
- Once on the AP, anyone can push arbitrary firmware to any node over OTA. The master is wired to the chassis CAN bus and can transmit unlock / frunk / wakeup frames, so this is not just a lighting concern.
- The slaves and master share one Wi-Fi network with no UDP authentication, so a peer on the AP can also send fake state packets (blind-spot / hands-on alerts) to the door modules.

Pick a long, random WPA2 password and a separate OTA password. Don't reuse `12345678`. If you fork this repo, keep your real credentials out of the commit history.

# Wiring

## Master module

Pretty standard SPI wiring. Chip Select wires should correspond to `Car.init(13, 5)` call

![image](images/master-wiring-1.png)

## Door module

Test LED strip wires before connecting. Mine had black wire for 5V and red for GND. RIP, LED strip.

![image](images/door-wiring-1.png)

## Car connectors and pins

### CAN connector

Here how it looks. I used Tesla CAN connector, just plugged in to empty connector, just cut out OBD connector and soldered wires directly to my MCP2515 adapters. 
Don't forget to twist wires.
Refer to car wiring diagrams.
![image](images/connector-can1.png)
![image](images/connector-can2.png)

## Power connector
Use power from central console. Check polarity before connection, don't trust wire colors.
![image](images/connector-power2.png)
I've installed 5A fuse, put wrapped wire to under-the-glovebox area, where are a lot of space, and CAN connector located. 

## Door module power
There are 4 pins, one for each door, connected to VCLEFT and VCRIGHT, on RWD there are no voltage.
Anyway, I don't think it's a good idea to put additional load, so I've taken these pins out of the connectors and connected them to my own power source.
### Front doors
![image](images/connector-door1.png)
![image](images/connector-door2.png)
### Back doors
![image](images/connector-door3-1.png)
![image](images/connector-door4.png)

# Flashing

The same `TeslaAmbientLight.ino` runs on every node. Each node tells itself which role it plays (master / front-left door / front-right door / rear-left door / rear-right door) by reading a single byte from EEPROM at boot. Flashing happens in two phases.

## Phase 1 — burn each node's role into EEPROM (USB, once per node)

Do this once for each of the five ESP32s, before you install them in the car. You'll edit the sketch, flash, and repeat — five flashes total.

1. Open `TeslaAmbientLight.ino`.
2. Set the role for the node you're about to flash:
   ```cpp
   unsigned char role = DOOR_MASTER;        // central module
   // or DOOR_FRONT_LEFT / DOOR_FRONT_RIGHT / DOOR_REAR_LEFT / DOOR_REAR_RIGHT
   ```
3. Enable the EEPROM write:
   ```cpp
   const bool saveRoleToEEPROM = true;
   const bool readRoleFromEEPROM = true;
   ```
4. Connect the node over USB and flash from the Arduino IDE.
5. Open the serial monitor at 921600 baud and verify the `Role: N` line matches the role you set (`0` master, `1` front-right, `2` front-left, `3` rear-right, `4` rear-left).
6. Change `role` to the next node's value and repeat from step 4 for each remaining node.

Label each ESP32 (front-left / front-right / rear-left / rear-right / master) so you don't lose track when installing.

## Phase 2 — switch to read-only-from-EEPROM (used for every flash from now on)

Once every node has its role written, flip the save flag back off:

```cpp
const bool saveRoleToEEPROM = false;
const bool readRoleFromEEPROM = true;
```

Now the binary is role-agnostic — the same `.bin` runs unmodified on all five nodes. From this point on you can:

- Flash any node over USB without changing source between nodes.
- Update over Bluetooth with the [Android app](#android-app) once everything is installed in the car. The app can also assign the role, so phase 1 is only needed if you prefer to do it from the sketch.
- Or flash over ArduinoOTA as before (port `3232`, password = the module password; the slaves are at `192.168.4.11`–`.14`).

If you ever need to re-assign a node (e.g. a replacement ESP32, or you're swapping front-left ↔ front-right), just rerun phase 1 for that one node.

## Moving existing modules to the app-enabled firmware

Firmware 2.0 adds Bluetooth, and the app can only reach modules that already run it. So each module needs this version once, the way you flashed it before:

- **ESP32-S3:** the image fits the default partition scheme, so it can go over the old firmware's ArduinoOTA from the Arduino IDE, or over USB. No need to open the doors.
- **ESP32-C3 / plain ESP32:** the image is too large for the default 1.2 MB app partition. Select *Minimal SPIFFS (1.9MB APP with OTA)* and flash over USB once (a partition scheme cannot be changed over the air), or build with `#define WIFI_OTA 0` on the C3. After that the app updates a plain ESP32 with its bundled image; there is no ready-made image for the C3.

Flash it from your own copy of the sketch, with your `ssid`, `password`, `passwordOTA` and `AUTOSPORT_ESP32`: on its first start the module stores them in flash (the role is taken over from EEPROM), and from then on they are settings — later updates from the app use generic images and leave them alone. If the new firmware does not start, the bootloader returns to the previous one.

# Used resources

https://service.tesla.com/docs/Model3/ElectricalReference/prog-187/interactive/html/index.html

https://github.com/joshwardell/model3dbc

https://github.com/coryjfowler/MCP_CAN_lib

https://github.com/nmullaney/candash

# Buy me a coffee

Support me - [buymeacoffee.com/alexaprm](https://buymeacoffee.com/alexaprm)
