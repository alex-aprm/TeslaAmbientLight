#include <EEPROM.h>
#include <WiFi.h>

#include "Car.h"
#include "CarLight.h"
#include "DoorLight.h"
#include "FootLight.h"
#include "MirrorLight.h"
#include "Settings.h"
#include "BleConfig.h"

// Firmware updates go through the Android app over Bluetooth. Updates from
// the Arduino IDE / espota over Wi-Fi (ArduinoOTA) stay available as a second
// way in. Set WIFI_OTA to 0 to leave that out and save about 65 KB of flash.
#ifndef WIFI_OTA
#define WIFI_OTA 1
#endif
#if WIFI_OTA
#include <ESPmDNS.h>
#include <ArduinoOTA.h>
#endif

#define AUTOSPORT_ESP32 false

#ifdef CONFIG_IDF_TARGET_ESP32S3
const int pocketLedPin = 10;
const int mirrorPin = 11;
const int ledPin = 12;
#else
#ifdef CONFIG_IDF_TARGET_ESP32C3
const int pocketLedPin = 2;
const int mirrorPin = 4;
const int ledPin = 3;
#else
const int pocketLedPin = 14;
const int mirrorPin = 15;
const int ledPin = 12;
#endif
#endif


const bool externalWifi = false;
const char* ssid = "T3LIGHT";
const char* password = "12345678";
const char* passwordOTA = "12345678";

// Master board pinouts. Which one is used is a setting (the app can change
// it); AUTOSPORT_ESP32 above is only the default for a module that has never
// been set up.
struct MasterPins {
  bool asBoard;
  int vCanPin, cCanPin, vCanRxPin, vCanTxPin;
  int leftFootwellPin, rightFootwellPin, leftFootwellHLPin, rightFootwellHLPin;
};
const MasterPins standardPins = { false, 5, 13, 0, 0, 26, 27, 32, 33 };
const MasterPins autosportPins = { true, 0, 10, 6, 7, 4, 5, 8, 9 };

unsigned char role = DOOR_MASTER;  // DOOR_FRONT_RIGHT, DOOR_FRON_LEFT, DOOR_REAR_RIGHT, DOOR_REAR_LEFT
const bool saveRoleToEEPROM = false;
const bool readRoleFromEEPROM = true;

Car car;
CarLight carLight;

FootLight leftFootLight;
FootLight rightFootLight;

DoorLight doorLight;
MirrorLight mirrorLight;

// ssid, password and passwordOTA above are the defaults of a module that has
// never been set up. They are stored in flash on the first boot and can be
// changed from the Android app, together with the role and all the settings.
unsigned long wifiRetryMs = 0;

void setup() {
  car.openFrunkWithDoor = true;

  Serial.begin(921600);
  Serial.println();

  EEPROM.begin(8);
  settings.begin(ssid, password, passwordOTA, AUTOSPORT_ESP32 ? BOARD_AUTOSPORT : BOARD_STANDARD);
  if (saveRoleToEEPROM)
    settings.saveRole(role);
  if (readRoleFromEEPROM)
    role = settings.role;
  else
    settings.role = role;

  Serial.print("Role: ");
  Serial.println(role);

  // Bluetooth first: it has to work even when Wi-Fi is not set up yet.
  bleConfig.begin(role == DOOR_MASTER ? &car : nullptr, &carLight);

  if (role == DOOR_MASTER) {
    const MasterPins& pins = settings.boardType == BOARD_AUTOSPORT ? autosportPins : standardPins;
    // Welcome animation, colours and features: defaults in Settings.h, changed from the app.
    carLight.applyConfig(settings.car);
    if (pins.asBoard)
      car.initAS(pins.cCanPin, pins.vCanRxPin, pins.vCanTxPin);
    else
      car.init(pins.vCanPin, pins.cCanPin);
    leftFootLight.initHL(1, pins.leftFootwellHLPin);
    rightFootLight.initHL(2, pins.rightFootwellHLPin);
    leftFootLight.initRGB(1, pins.leftFootwellPin);
    rightFootLight.initRGB(2, pins.rightFootwellPin);
    if (externalWifi) {
      WiFi.mode(WIFI_STA);
      WiFi.begin(settings.ssid, settings.wifiPassword);
      while (WiFi.waitForConnectResult() != WL_CONNECTED) {
        Serial.println("Connection Failed! Rebooting...");
        delay(1000);
        ESP.restart();
      }
      Serial.println("Connected");
    } else {
      IPAddress local_IP(192, 168, 4, 10);
      IPAddress subnet(255, 255, 255, 0);
      IPAddress gateway(192, 168, 4, 1);
      if (!WiFi.config(local_IP, gateway, subnet)) {
        Serial.println("Configuration Failed!");
      }
      Serial.println("Starting WIFI");
      // Channel 1, visible, up to 8 clients: the default of 4 is used up by the
      // four doors, and a phone or PC could then not join for an update.
      WiFi.softAP(settings.ssid, settings.wifiPassword, 1, 0, 8);
      Serial.println("WIFI started");
    }
  } else if (role <= DOOR_REAR_LEFT) {
    IPAddress local_IP(192, 168, 4, 10 + role);
    IPAddress subnet(255, 255, 255, 0);
    IPAddress gateway(192, 168, 4, 1);
    if (!WiFi.config(local_IP, gateway, subnet)) {
      Serial.println("Configuration Failed!");
    }
    doorLight.init(role - 1, ledPin, pocketLedPin);
    mirrorLight.init(role - 1, mirrorPin);
    WiFi.mode(WIFI_STA);
    WiFi.setAutoReconnect(true);
    WiFi.begin(settings.ssid, settings.wifiPassword, 1);
    // Do not block for ever and do not reboot: with wrong Wi-Fi settings the
    // module must stay reachable over Bluetooth. loop() keeps trying.
    unsigned long start = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - start < 10000) {
      bleConfig.loop();
      delay(50);
    }
    Serial.println(WiFi.status() == WL_CONNECTED ? "Connected" : "No Wi-Fi yet");
    wifiRetryMs = millis();
  } else {
    // No role yet: wait for the app. The strip is only used to blink on request.
    Serial.println("No role assigned, waiting for setup over Bluetooth");
    doorLight.init(0, ledPin, pocketLedPin);
    WiFi.mode(WIFI_STA);
    return;
  }

  carLight.init();
#if WIFI_OTA
  ArduinoOTA.onStart([]() {
    String type;
    if (ArduinoOTA.getCommand() == U_FLASH)
      type = "sketch";
    else
      type = "filesystem";
    Serial.println("Start updating " + type);
  });
  ArduinoOTA.onEnd([]() {
    Serial.println("\nEnd");
  });
  ArduinoOTA.onProgress([](unsigned int progress, unsigned int total) {
    Serial.printf("Progress: %u%%\r", (progress / (total / 100)));
  });
  ArduinoOTA.onError([](ota_error_t error) {
    Serial.printf("Error[%u]: ", error);
    if (error == OTA_AUTH_ERROR) Serial.println("Auth Failed");
    else if (error == OTA_BEGIN_ERROR) Serial.println("Begin Failed");
    else if (error == OTA_CONNECT_ERROR) Serial.println("Connect Failed");
    else if (error == OTA_RECEIVE_ERROR) Serial.println("Receive Failed");
    else if (error == OTA_END_ERROR) Serial.println("End Failed");
  });
  ArduinoOTA.setPassword(settings.adminPassword);
  ArduinoOTA.begin();
#endif
}

void loop() {
  bleConfig.loop();
  if (bleConfig.otaActive()) {
    // A firmware update is coming in over Bluetooth: nothing else runs.
    delay(1);
    return;
  }
  bool identify = bleConfig.identifyActive();
  bool blink = (millis() / 300) % 2 == 0;
  if (role > DOOR_REAR_LEFT) {
    doorLight.showSolid(identify && blink ? 255 : 0, identify && blink ? 255 : 0, identify && blink ? 255 : 0);
    delay(10);
    return;
  }
#if WIFI_OTA
  ArduinoOTA.handle();
#endif
  if (role == DOOR_MASTER) {
    car.process();
    car.applyTest();
    if (!car.displayOn)
      delay(10);
    else
      delay(1);
    carLight.processCarState(car);
    carLight.sendLightState();
    if (identify) {
      leftFootLight.showSolid(blink);
      rightFootLight.showSolid(blink);
    } else {
      leftFootLight.setColorByCarState(carLight);
      rightFootLight.setColorByCarState(carLight);
    }
  } else {
    delay(10);
    if (WiFi.status() == WL_CONNECTED) {
      wifiRetryMs = millis();
    } else if (millis() - wifiRetryMs > 15000) {
      wifiRetryMs = millis();
      WiFi.disconnect();
      WiFi.begin(settings.ssid, settings.wifiPassword, 1);
    }
    carLight.receiveLightState();
    if (identify) {
      doorLight.showSolid(blink ? 255 : 0, blink ? 255 : 0, blink ? 255 : 0);
    } else {
      doorLight.setColorByCarState(carLight);
      mirrorLight.setColorByCarState(carLight);
    }
  }
}
