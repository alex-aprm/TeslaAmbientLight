#include <Arduino.h>
#include "CarLight.h"

CarLight::CarLight() {
}

void CarLight::init() {
  _udp = new WiFiUDP();
  _udp->begin(_udpPort);
}

void CarLight::applyConfig(const CarConfig& config) {
  welcomeEffect = config.welcome;
  features = config.features;
  brightnessScale = config.brightnessScale;
  for (byte c = 0; c < 3; c++) {
    colorStart[c] = config.colorStart[c];
    colorEnd[c] = config.colorEnd[c];
  }
  memcpy(leds, config.leds, LED_COUNTS);
  memcpy(trim, config.trim, STRIP_COUNT);
  stateChanged = true;
}

void CarLight::blinkAll(byte seconds) {
  _blinkStart = millis();
  _blinkMs = seconds * 1000UL;
}

// Plays the welcome animation again on every door that is idle.
void CarLight::replayWelcome() {
  for (byte i = 0; i < 4; i++)
    if (doorLightState[i] == IDLE)
      _changeDoorLightState(i, IDLE_INIT);
}

void CarLight::processCarState(Car& car) {
  unsigned long now = millis();
  car.useAmbientLightSetting = hasFeature(FEATURE_CAR_AMBIENT_SETTING);
  if (!car.useAmbientLightSetting)
    car.ambientLight = true;
  car.rightHandDrive = hasFeature(FEATURE_RIGHT_HAND_DRIVE);
  bool doorOpen[4];
  for (byte i = 0; i < 4; i++)
    doorOpen[i] = car.doorOpen[i] && hasFeature(FEATURE_DOOR_OPEN);
  bool autopilotAlerts = hasFeature(FEATURE_AUTOPILOT_ALERTS);
  if (welcomeEffect != WELCOME_RANDOM)
    activeWelcomeEffect = welcomeEffect < WELCOME_COUNT ? welcomeEffect : WELCOME_STOCK;
  // Footwell: on in Park (and before the first gear frame arrives), off while
  // driving and whenever the car is asleep or ambient light is switched off.
  if (car.displayOn && car.ambientLight && car.gear <= GEAR_PARK && hasFeature(FEATURE_FOOTWELL))
    footwellLightState = FOOTWELL_ON;
  else
    footwellLightState = FOOTWELL_OFF;

  for (byte i = 0; i < 4; i++) {
    if (doorLightState[i] == IDLE_INIT && now - doorLightMs[i] > welcomeMs)
      _changeDoorLightState(i, IDLE);
  }

  someDoorOpen = false;
  for (byte i = 0; i < 4; i++) {

    if (autopilotAlerts && car.autosteerOn && car.handsOnRequired && !car.handsOn) {
      if (doorLightState[i] == IDLE)
        _changeDoorLightState(i, HANDS_ON_REQUIRED);
      if (car.handsOnAlert) {
        if (doorLightState[i] != HANDS_ON_ALERT)
          _changeDoorLightState(i, HANDS_ON_ALERT);
      } else if (car.handsOnWarning && doorLightState[i] != HANDS_ON_WARNING)
        _changeDoorLightState(i, HANDS_ON_WARNING);
    }

    if (doorLightState[i] == HANDS_ON_REQUIRED || doorLightState[i] == HANDS_ON_WARNING || doorLightState[i] == HANDS_ON_ALERT) {
      if (!autopilotAlerts || !car.autosteerOn || (car.handsOnRequired && car.handsOn))
        _changeDoorLightState(i, IDLE);
    }

    someDoorOpen = doorOpen[i] || someDoorOpen;
    if (doorOpen[i] && doorLightState[i] != DOOR_OPEN)
      _changeDoorLightState(i, DOOR_OPEN);
    if (!doorOpen[i] && doorLightState[i] == DOOR_OPEN) {
      _changeDoorLightState(i, WAIT);  // the welcome follows after welcomeDelayMs
      _doorClosedMs = now;
    }
  }

  if (someDoorOpen) {
    for (byte i = 0; i < 4; i++)
      if (!doorOpen[i] && doorLightState[i] != DOOR_WAIT)
        _changeDoorLightState(i, DOOR_WAIT);
  } else {
    for (byte i = 0; i < 4; i++)
      if (doorLightState[i] == DOOR_WAIT)
        _changeDoorLightState(i, WAIT);
  }

  if (!car.displayOn || !car.ambientLight) {
    for (byte i = 0; i < 4; i++)
      if (doorLightState[i] == IDLE || doorLightState[i] == IDLE_INIT || doorLightState[i] == DIMMED)
        _changeDoorLightState(i, WAIT);
  } else if (now - _doorClosedMs >= welcomeDelayMs) {
    for (byte i = 0; i < 4; i++)
      if (doorLightState[i] == WAIT)
        _changeDoorLightState(i, IDLE_INIT);
  }

  // Front doors: turn signal and blind spot. The lamp phase comes from the
  // car (turningXLight) and is passed on as separate LIGHT / DARK states.
  for (byte i = 0; i < 2; i++) {
    bool blindSpot = car.blindSpotRight || car.blindSpotRightAlert;
    bool turning = car.turningRight;
    bool turningLight = car.turningRightLight;
    if (i == 1) {
      blindSpot = car.blindSpotLeft || car.blindSpotLeftAlert;
      turning = car.turningLeft;
      turningLight = car.turningLeftLight;
    }
    if (!hasFeature(FEATURE_BLIND_SPOT))
      blindSpot = false;
    if (!hasFeature(FEATURE_TURN_SIGNALS)) {
      turning = false;
      turningLight = false;
    }
    DoorState state = doorLightState[i];
    bool base = state == IDLE || isBeltAlert(state);
    if (!base && !isTurning(state) && state != BLIND_SPOT)
      continue;
    unsigned long age = now - doorLightMs[i];

    DoorState target;
    if (turningLight) {
      // Always start with the lit phase, so the wipe-on comes first.
      target = blindSpot ? TURNING_BLIND_SPOT_LIGHT : TURNING_LIGHT;
    } else if (isTurningLight(state) || (isTurning(state) && (turning || age < turnWipeMs))) {
      // Lamp went dark: always pass the dark phase, and keep it at least
      // for the wipe-off, even if the turn signal is already cancelled.
      target = blindSpot ? TURNING_BLIND_SPOT_DARK : TURNING_DARK;
    } else {
      target = blindSpot ? BLIND_SPOT : IDLE;
    }

    // Do not cut a wipe-on short.
    if (isTurningLight(state) && !isTurningLight(target) && age < turnWipeMs)
      target = blindSpot ? TURNING_BLIND_SPOT_LIGHT : TURNING_LIGHT;

    if (target == IDLE) {
      if (!base)
        _changeDoorLightState(i, IDLE);
    } else if (target != state) {
      // Blind spot appearing / clearing must not restart the wipe.
      if (isTurning(state) && isTurning(target) && isTurningLight(state) == isTurningLight(target))
        _changeDoorLightSubState(i, target);
      else
        _changeDoorLightState(i, target);
    }
  }

  // Unbuckled belt in Drive: blink the corresponding door red. The phase
  // comes from one clock, so all alerting doors blink together.
  DoorState beltPhase = (now / beltBlinkMs) % 2 == 0 ? BELT_ALERT_LIGHT : BELT_ALERT_DARK;
  for (byte i = 0; i < 4; i++) {
    bool alert = hasFeature(FEATURE_BELT_ALERT) && car.gear == GEAR_DRIVE && car.beltUnbuckled[i];
    if (alert) {
      if (doorLightState[i] == IDLE || (isBeltAlert(doorLightState[i]) && doorLightState[i] != beltPhase))
        _changeDoorLightState(i, beltPhase);
    } else if (isBeltAlert(doorLightState[i])) {
      _changeDoorLightState(i, IDLE);
    }
  }

  // Reverse gear: everything goes dark. Open-door states stay.
  for (byte i = 0; i < 4; i++) {
    DoorState state = doorLightState[i];
    if (car.gear == GEAR_REAR && hasFeature(FEATURE_DARK_IN_REVERSE)) {
      if (state != WAIT && state != DOOR_OPEN && state != DOOR_WAIT && state != DIMMED)
        _changeDoorLightState(i, DIMMED);
    } else if (state == DIMMED) {
      _changeDoorLightState(i, IDLE);
    }
  }

  byte oldBlink = blink;
  blink = 0;
  if (_blinkMs && now - _blinkStart < _blinkMs)
    blink = ((now - _blinkStart) / 300) % 2 == 0 ? 1 : 2;
  stateChanged = stateChanged || blink != oldBlink;

  allWait = true;
  for (byte i = 0; i < 4; i++)
    allWait = (doorLightState[i] == WAIT) && allWait;
  allIdle = true;
  for (byte i = 0; i < 4; i++)
    allIdle = (doorLightState[i] == IDLE) && allIdle;

  byte oldBrightness = brightness;
  brightness = car.brightness;

  if (hasFeature(FEATURE_PARK_BOOST) && (someDoorOpen || car.gear <= GEAR_PARK) && brightness < 0xA0)
    brightness = 0xA0;

  // Compare after the floor is applied, otherwise a floored brightness
  // differs from the car value on every loop and floods the network.
  stateChanged = stateChanged || (oldBrightness != brightness);

  for (byte i = 0; i < 4; i++)
    doorLightAge[i] = millis() - doorLightMs[i];
}

void CarLight::sendLightState() {
  unsigned long doorLightMinAge = doorLightAge[0];
  for (byte i = 1; i < 4; i++)
    if (doorLightAge[i] < doorLightMinAge)
      doorLightMinAge = doorLightAge[i];
  if ((allWait || allIdle) && doorLightMinAge > 15000 && !blink) {
    _udpInterval = 10000;
  } else
    _udpInterval = 30;
  if (stateChanged || ((millis() - _lastUdp) > _udpInterval)) {
    _udp->beginPacket(_udpAddress, _udpPort);
    _udp->write(brightness);
    for (byte i = 0; i < 4; i++) {
      _udp->write(doorLightState[i]);
      _udp->write((byte)doorLightAge[i]);
      _udp->write((byte)(doorLightAge[i] >> 8));
      _udp->write((byte)(doorLightAge[i] >> 16));
      _udp->write((byte)(doorLightAge[i] >> 24));
    }
    _udp->write(activeWelcomeEffect);
    _udp->write((byte)features);
    _udp->write((byte)(features >> 8));
    _udp->write(brightnessScale);
    _udp->write(colorStart, 3);
    _udp->write(colorEnd, 3);
    _udp->write(blink);
    _udp->write(leds, LED_COUNTS);
    _udp->write(trim, STRIP_COUNT);
    _udp->endPacket();
    _udp->flush();
    _lastUdp = millis();
    lastPacketMs = _lastUdp;
    packets++;
    stateChanged = false;
  }
}


void CarLight::receiveLightState() {
  //if (millis() - lastUdpMs > 10000)
  //  ESP.restart();

  //byte doorNum = role - 1;
  char packetBuffer[255];
  // Drain everything that is pending, so the module never lags behind.
  while (_udp->parsePacket()) {
    int len = _udp->read(packetBuffer, 255);
    if (len > 0) {
      _lastUdp = millis();
      lastPacketMs = _lastUdp;
      packets++;
      brightness = packetBuffer[0];
      byte doorLen = 5;
      if (len > 1 + 4 * doorLen)
        activeWelcomeEffect = (byte)packetBuffer[1 + 4 * doorLen];
      // Car-wide configuration, sent by masters with app support.
      if (len >= 2 + 4 * doorLen + 9) {
        const uint8_t* c = (const uint8_t*)packetBuffer + 2 + 4 * doorLen;
        features = c[0] | (c[1] << 8);
        brightnessScale = c[2];
        for (byte i = 0; i < 3; i++) {
          colorStart[i] = c[3 + i];
          colorEnd[i] = c[6 + i];
        }
        // Blink, LED counts and strip corrections, from masters since 2.1.
        if (len >= 2 + 4 * doorLen + 9 + 1 + LED_COUNTS + STRIP_COUNT) {
          blink = c[9];
          if (validLedCounts(c + 10))
            memcpy(leds, c + 10, LED_COUNTS);
          memcpy(trim, c + 10 + LED_COUNTS, STRIP_COUNT);
        }
      }

      for (byte doorNum = 0; doorNum < 4; doorNum++) {
        byte lastState = doorLightState[doorNum];
        unsigned long stateMs = doorLightMs[doorNum];

        byte state = (byte)packetBuffer[1 + doorNum * doorLen];
        unsigned long age = 0;
        for (byte i = 0; i < 4; i++)
          age |= (unsigned long)(uint8_t)packetBuffer[2 + i + doorNum * doorLen] << (i * 8);

        unsigned long stateNewMs = millis() - age;
        if (state == lastState) {
          int d = stateNewMs > stateMs ? stateNewMs - stateMs : -(stateMs - stateNewMs);

          stateMs = stateMs + round(d / ++_stateCnt);
        } else {
          _stateCnt = 1;
          stateMs = stateNewMs;
          lastState = state;
        }
        doorLightState[doorNum] = (DoorState)lastState;
        doorLightMs[doorNum] = stateMs;
        doorLightAge[doorNum] = age;
      }
    }
  }
}

void CarLight::_changeDoorLightState(byte door, DoorState state) {
  // Random welcome: pick a new effect when a welcome starts, but keep it the
  // same for doors that join while it is still playing.
  if (state == IDLE_INIT && welcomeEffect == WELCOME_RANDOM) {
    bool playing = false;
    for (byte i = 0; i < 4; i++)
      playing = playing || doorLightState[i] == IDLE_INIT;
    if (!playing)
      activeWelcomeEffect = random(WELCOME_STOCK + 1, WELCOME_COUNT);
  }
  doorLightState[door] = state;
  doorLightMs[door] = millis();
  stateChanged = true;
  Serial.print("Door ");
  Serial.print(door);
  Serial.print(" changed to ");
  Serial.println(state);
}

void CarLight::_changeDoorLightSubState(byte door, DoorState state) {
  doorLightState[door] = state;
  stateChanged = true;
  Serial.print("Door ");
  Serial.print(door);
  Serial.print(" changed to ");
  Serial.println(state);
}