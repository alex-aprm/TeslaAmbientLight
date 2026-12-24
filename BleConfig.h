#ifndef BLE_CONFIG_H
#define BLE_CONFIG_H
#include <Arduino.h>
#include "Car.h"
#include "CarLight.h"

// Bluetooth LE service for the Android app: discovery, setup, settings,
// diagnostics and firmware update. Every module runs it, whatever its role.
//
// One GATT service with three characteristics:
//   command  (write)                   [op][seq][payload]
//   response (notify)                  [op][seq][status][payload]
//   data     (write without response)  firmware bytes during an update
// See BleConfig.cpp for the commands. Everything except INFO needs AUTH first.

#define BLE_SERVICE_UUID "7a1e0001-5c3b-4f6a-9d2e-4b8c1f0a7e55"
#define BLE_COMMAND_UUID "7a1e0002-5c3b-4f6a-9d2e-4b8c1f0a7e55"
#define BLE_RESPONSE_UUID "7a1e0003-5c3b-4f6a-9d2e-4b8c1f0a7e55"
#define BLE_DATA_UUID "7a1e0004-5c3b-4f6a-9d2e-4b8c1f0a7e55"

class BleConfig {
public:
  // car is only used on the master, pass nullptr otherwise.
  void begin(Car* car, CarLight* carLight);
  // Call from loop(): runs the commands received since the last call.
  void loop();
  // A firmware update is being received: the sketch should do nothing else.
  bool otaActive();
  // The app asked this module to blink.
  bool identifyActive();
private:
  Car* _car = nullptr;
  CarLight* _carLight = nullptr;
};

extern BleConfig bleConfig;
#endif
