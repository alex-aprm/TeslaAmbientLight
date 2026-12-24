#ifndef CAR_LIGHT_H
#define CAR_LIGHT_H
#include <Arduino.h>
#include <WiFiUdp.h>
#include "Car.h"
#include "Settings.h"

enum DoorRole : byte {
  DOOR_MASTER,
  DOOR_FRONT_RIGHT,
  DOOR_FRONT_LEFT,
  DOOR_REAR_RIGHT,
  DOOR_REAR_LEFT
};

enum DoorState : byte {
  WAIT,
  DOOR_OPEN,
  DOOR_WAIT,
  IDLE_INIT,
  IDLE,
  TURNING_LIGHT,             // turn signal lamp is lit
  TURNING_DARK,              // turn signal active, lamp is dark
  BLIND_SPOT,
  TURNING_BLIND_SPOT_LIGHT,
  TURNING_BLIND_SPOT_DARK,
  HANDS_ON_REQUIRED,
  HANDS_ON_WARNING,
  HANDS_ON_ALERT,
  BELT_ALERT_LIGHT,          // unbuckled belt in Drive, red phase
  BELT_ALERT_DARK,           // unbuckled belt in Drive, dark phase
  DIMMED                     // reverse gear: everything off
};

// Welcome animation played while a door is in IDLE_INIT (car wakes up, door
// closes, ...). Set CarLight::welcomeEffect on the master; the door modules
// get the choice with every packet.
enum WelcomeEffect : byte {
  WELCOME_STOCK,      // white comet runs through the car and uncovers the light
  WELCOME_WIPE,       // light fills in from the start with a soft edge
  WELCOME_BLOOM,      // grows from the B-pillar to both ends of the car
  WELCOME_COLLIDE,    // two comets meet at the B-pillar, flash, light spreads out
  WELCOME_SPARKLE,    // random pixels flash white and settle
  WELCOME_RAINBOW,    // a moving rainbow fills the strip and melts into the idle colours
  WELCOME_BREATHE,    // two soft breaths, then on
  WELCOME_SCANNER,    // a bright bar runs there and back, uncovering on the way back
  WELCOME_STACK,      // blocks fly in from the far end and stack up
  WELCOME_HEARTBEAT,  // two quick beats, then a slow rise
  WELCOME_METEOR,     // a meteor with a fading tail, the second one leaves the light on
  WELCOME_COUNT,
  WELCOME_RANDOM = 255  // a different one of the ten fancy effects every time
};
const unsigned int welcomeMs = 2000;   // how long a door stays in IDLE_INIT
// After the last door closes the doors stay dark this long before the welcome
// starts: when someone gets out, the display often goes off right after, and
// the welcome would only flash.
const unsigned int welcomeDelayMs = 1000;

// Time for the turn signal to wipe on / off along the strip. The master holds
// each turning state at least this long, so the wipe always completes.
// The lamp phase lights the whole segment at once; only the dark phase wipes.
const unsigned int turnWipeMs = 150;
// Half period of the belt alert blink, timed by the master.
const unsigned int beltBlinkMs = 500;

inline bool isTurningLight(DoorState s) {
  return s == TURNING_LIGHT || s == TURNING_BLIND_SPOT_LIGHT;
}
inline bool isTurningDark(DoorState s) {
  return s == TURNING_DARK || s == TURNING_BLIND_SPOT_DARK;
}
inline bool isTurning(DoorState s) {
  return isTurningLight(s) || isTurningDark(s);
}
inline bool isTurningBlindSpot(DoorState s) {
  return s == TURNING_BLIND_SPOT_LIGHT || s == TURNING_BLIND_SPOT_DARK;
}
inline bool isBeltAlert(DoorState s) {
  return s == BELT_ALERT_LIGHT || s == BELT_ALERT_DARK;
}

enum FootwellState : byte {
  FOOTWELL_OFF,
  FOOTWELL_ON
};

class CarLight {
public:
  CarLight();
  void init();
  void processCarState(Car& car);
  void sendLightState();
  void receiveLightState();
  FootwellState footwellLightState = FOOTWELL_ON;
  DoorState doorLightState[4] = { WAIT, WAIT, WAIT, WAIT };
  unsigned long doorLightMs[4] = { 0, 0, 0, 0 };
  unsigned long doorLightAge[4] = { 0, 0, 0, 0 };
  byte brightness = 0;
  byte welcomeEffect = WELCOME_RANDOM;       // configuration, master only
  byte activeWelcomeEffect = WELCOME_STOCK;  // what is played and broadcast
  // Car-wide configuration: set on the master (from flash and from the app),
  // received with every packet on the door modules.
  uint16_t features = FEATURES_DEFAULT;
  byte brightnessScale = 255;
  byte colorStart[3] = { 255, 0, 255 };
  byte colorEnd[3] = { 0, 230, 255 };
  byte leds[LED_COUNTS] = { 136, 136, 100, 100, 15, 15 };
  byte trim[STRIP_COUNT] = { 100, 100, 100, 100, 100, 100, 100, 100 };
  // Blink all strips (app): 0 off, 1 lit, 2 dark. Timed by the master.
  byte blink = 0;
  void blinkAll(byte seconds);
  bool hasFeature(uint16_t feature) {
    return (features & feature) != 0;
  }
  byte trimmed(unsigned int value, byte strip) {
    unsigned int v = value * trim[strip] / 100;
    return v > 255 ? 255 : v;
  }
  void applyConfig(const CarConfig& config);
  void replayWelcome();
  // Diagnostics
  unsigned long packets = 0;       // packets sent (master) or received (door)
  unsigned long lastPacketMs = 0;  // millis() of the last one, 0 = never
  bool allWait = true;
  bool allIdle = false;
  bool someDoorOpen = false;
  bool stateChanged = false;
private:
  const char* _udpAddress = "255.255.255.255";
  const int _udpPort = 3333;
  WiFiUDP* _udp;
  unsigned long _lastUdp = 0;
  unsigned int _udpInterval = 100;
  int _stateCnt;
  unsigned long _doorClosedMs = 0;
  unsigned long _blinkStart = 0;
  unsigned long _blinkMs = 0;
  void _changeDoorLightState(byte door, DoorState state);
  void _changeDoorLightSubState(byte door, DoorState state);
};

#endif