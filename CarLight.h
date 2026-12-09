#ifndef CAR_LIGHT_H
#define CAR_LIGHT_H
#include <Arduino.h>
#include <WiFiUdp.h>
#include "Car.h"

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

// Time for the turn signal to wipe on / off along the strip. The master holds
// each turning state at least this long, so the wipe always completes.
const unsigned int turnWipeMs = 100;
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
  void _changeDoorLightState(byte door, DoorState state);
  void _changeDoorLightSubState(byte door, DoorState state);
};

#endif