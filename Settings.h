#ifndef SETTINGS_H
#define SETTINGS_H
#include <Arduino.h>

// Things that can be switched on and off from the app. Stored on the master
// and sent to the door modules with every packet.
enum Feature : uint16_t {
  FEATURE_TURN_SIGNALS = 1 << 0,       // turn signal wipe on the front doors
  FEATURE_BLIND_SPOT = 1 << 1,         // blind spot warning on the doors and mirrors
  FEATURE_AUTOPILOT_ALERTS = 1 << 2,   // "hands on the wheel" stages
  FEATURE_BELT_ALERT = 1 << 3,         // red blink for an unbuckled belt in Drive
  FEATURE_DOOR_OPEN = 1 << 4,          // open door red, the other doors dim red
  FEATURE_DARK_IN_REVERSE = 1 << 5,    // everything off in Reverse
  FEATURE_FOOTWELL = 1 << 6,           // footwell lights
  FEATURE_POCKET_LIGHTS = 1 << 7,      // door pocket lights
  FEATURE_MIRROR_LIGHTS = 1 << 8,      // mirror cap indicators
  FEATURE_NIGHT_LIGHT = 1 << 9,        // one plain colour, taken from the palette, at the lowest display brightness
  FEATURE_CAR_AMBIENT_SETTING = 1 << 10,  // follow the car's "Ambient Light" switch
  FEATURE_RIGHT_HAND_DRIVE = 1 << 11,  // driver sits on the right
  FEATURE_PARK_BOOST = 1 << 12         // brighter in Park and with a door open
};
const uint16_t FEATURES_DEFAULT = 0x1FFF & ~FEATURE_RIGHT_HAND_DRIVE;

enum BoardType : byte {
  BOARD_STANDARD,   // two MCP2515 modules
  BOARD_AUTOSPORT,  // Autosport Labs ESP32-CAN-X2: MCP2515 + built-in TWAI
  BOARD_COUNT
};

// LED counts the app can set. The arrays in DoorLight are sized for the maximum.
const byte maxPixelsFront = 200;
const byte maxPixelsRear = 200;
const byte maxPixelsMirror = 60;

// Per-strip brightness correction, in percent (100 = as is, up to 200).
enum Strip : byte {
  STRIP_DOOR_FR, STRIP_DOOR_FL, STRIP_DOOR_RR, STRIP_DOOR_RL,  // index = door number
  STRIP_MIRROR_R, STRIP_MIRROR_L,
  STRIP_FOOT_L, STRIP_FOOT_R,
  STRIP_COUNT
};
const byte maxTrim = 200;

// LED count of each door and mirror strip, indexed like Strip:
// doors FR, FL, RR, RL, then mirror R, L.
const byte LED_COUNTS = 6;
inline bool validLedCounts(const byte* leds) {
  for (byte i = 0; i < LED_COUNTS; i++)
    if (leds[i] == 0 || leds[i] > (i < 2 ? maxPixelsFront : i < 4 ? maxPixelsRear : maxPixelsMirror))
      return false;
  return true;
}

// Car-wide settings. They live on the master.
struct CarConfig {
  byte welcome = 255;  // WELCOME_RANDOM
  uint16_t features = FEATURES_DEFAULT;
  byte brightnessScale = 255;
  byte colorStart[3] = { 255, 0, 255 };  // first LED of the front door
  byte colorEnd[3] = { 0, 230, 255 };    // last LED of the rear door
  byte leds[LED_COUNTS] = { 136, 136, 100, 100, 15, 15 };
  byte trim[STRIP_COUNT] = { 100, 100, 100, 100, 100, 100, 100, 100 };
};

const byte ROLE_UNASSIGNED = 255;

class Settings {
public:
  // The arguments are the compiled-in defaults. They are written to flash on
  // the first boot, so a later update with a generic build keeps them.
  void begin(const char* defSsid, const char* defWifiPassword, const char* defAdminPassword, byte defBoard);
  byte role = ROLE_UNASSIGNED;
  bool roleValid() {
    return role <= 4;
  }
  char ssid[33] = "";
  char wifiPassword[65] = "";
  // One password for Bluetooth setup and for ArduinoOTA.
  char adminPassword[65] = "";
  bool defaultAdminPassword = true;
  byte boardType = BOARD_STANDARD;
  CarConfig car;

  void saveRole(byte value);
  void saveWifi(const char* newSsid, const char* newPassword);
  void saveAdminPassword(const char* value);
  void saveBoard(byte value);
  void saveCar();
  void factoryReset();
private:
  const char* _defAdminPassword = "";
};

extern Settings settings;
#endif
