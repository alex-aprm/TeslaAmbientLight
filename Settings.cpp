#include "Settings.h"
#include <Preferences.h>
#include <EEPROM.h>

Settings settings;

static const char* NS = "tal";

void Settings::begin(const char* defSsid, const char* defWifiPassword, const char* defAdminPassword, byte defBoard) {
  _defAdminPassword = defAdminPassword;
  Preferences p;
  p.begin(NS, false);

  if (p.isKey("role")) {
    role = p.getUChar("role", ROLE_UNASSIGNED);
  } else {
    // Modules set up before the app existed keep their role in EEPROM byte 0.
    byte old = EEPROM.read(0);
    if (old <= 4) {
      role = old;
      p.putUChar("role", role);
    }
  }

  if (!p.isKey("ssid")) {
    p.putString("ssid", defSsid);
    p.putString("wpass", defWifiPassword);
  }
  if (!p.isKey("apass"))
    p.putString("apass", defAdminPassword);
  if (!p.isKey("board"))
    p.putUChar("board", defBoard);

  p.getString("ssid", ssid, sizeof(ssid));
  p.getString("wpass", wifiPassword, sizeof(wifiPassword));
  p.getString("apass", adminPassword, sizeof(adminPassword));
  defaultAdminPassword = strcmp(adminPassword, "12345678") == 0;
  boardType = p.getUChar("board", defBoard);
  if (boardType >= BOARD_COUNT)
    boardType = BOARD_STANDARD;

  car.welcome = p.getUChar("welcome", car.welcome);
  car.features = p.getUShort("feat", car.features);
  car.brightnessScale = p.getUChar("bscale", car.brightnessScale);
  if (p.getBytesLength("c0") == 3)
    p.getBytes("c0", car.colorStart, 3);
  if (p.getBytesLength("c1") == 3)
    p.getBytes("c1", car.colorEnd, 3);
  byte leds[LED_COUNTS];
  if (p.getBytesLength("leds") == LED_COUNTS && p.getBytes("leds", leds, LED_COUNTS) == LED_COUNTS && validLedCounts(leds))
    memcpy(car.leds, leds, LED_COUNTS);
  if (p.getBytesLength("trim") == STRIP_COUNT)
    p.getBytes("trim", car.trim, STRIP_COUNT);
  p.end();
}

void Settings::saveRole(byte value) {
  role = value;
  Preferences p;
  p.begin(NS, false);
  p.putUChar("role", value);
  p.end();
}

void Settings::saveWifi(const char* newSsid, const char* newPassword) {
  strlcpy(ssid, newSsid, sizeof(ssid));
  strlcpy(wifiPassword, newPassword, sizeof(wifiPassword));
  Preferences p;
  p.begin(NS, false);
  p.putString("ssid", ssid);
  p.putString("wpass", wifiPassword);
  p.end();
}

void Settings::saveAdminPassword(const char* value) {
  strlcpy(adminPassword, value, sizeof(adminPassword));
  defaultAdminPassword = strcmp(adminPassword, "12345678") == 0;
  Preferences p;
  p.begin(NS, false);
  p.putString("apass", adminPassword);
  p.end();
}

void Settings::saveBoard(byte value) {
  boardType = value;
  Preferences p;
  p.begin(NS, false);
  p.putUChar("board", value);
  p.end();
}

void Settings::saveCar() {
  Preferences p;
  p.begin(NS, false);
  p.putUChar("welcome", car.welcome);
  p.putUShort("feat", car.features);
  p.putUChar("bscale", car.brightnessScale);
  p.putBytes("c0", car.colorStart, 3);
  p.putBytes("c1", car.colorEnd, 3);
  p.putBytes("leds", car.leds, LED_COUNTS);
  p.putBytes("trim", car.trim, STRIP_COUNT);
  p.end();
}

void Settings::factoryReset() {
  Preferences p;
  p.begin(NS, false);
  p.clear();
  p.end();
  EEPROM.write(0, 0xFF);
  EEPROM.commit();
}
