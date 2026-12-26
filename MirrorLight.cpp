#include <Arduino.h>
#include "MirrorLight.h"

MirrorLight::MirrorLight() {
}

void MirrorLight::init(byte doorNum, byte ledPin) {
  _allocate();
  _doorNum = doorNum;
  _transition = 100;
  _strip = new Adafruit_NeoPixel(1, ledPin, NEO_GRB + NEO_KHZ800);
  _strip->begin();
  CarConfig defaults;
  byte n = defaults.leds[STRIP_MIRROR_R + _doorNum % 2];
  _resize(n, 0, n - 1);
}

void MirrorLight::setColorByCarState(CarLight& carLight) {
  byte n = carLight.leds[STRIP_MIRROR_R + _doorNum % 2];
  _resize(n, 0, n - 1);
  if (carLight.blink) {
    byte v = carLight.blink == 1 ? 255 : 0;
    showSolid(v, v, v);
    return;
  }
  // The small middle segment: about a quarter of the strip, centred
  // (pixels 6..9 of 15).
  int midLen = max(2, (_numPixels + 2) / 4);
  int midStart = (_numPixels - midLen + 1) / 2;
  int midEnd = midStart + midLen;
  DoorState state = carLight.doorLightState[_doorNum];
  _brightness = carLight.brightness;
  unsigned long stateAge = millis() - carLight.doorLightMs[_doorNum];
  if (_brightness < 0x20)
    _brightness = 0x20;
  else {
    _brightness = map(_brightness, 0x20, 0xFF, 0x20, 0x60);
  }
  _brightness = carLight.trimmed(_brightness, _doorNum % 2 == 0 ? STRIP_MIRROR_R : STRIP_MIRROR_L);
  for (int i = 0; i < _numPixels; i++) {
    _setTargetColor(i, 0, 0, 0);
  }
  if (!carLight.hasFeature(FEATURE_MIRROR_LIGHTS)) {
    // switched off in the app
  } else if (isTurningBlindSpot(state)) {
    for (int i = midStart; i < midEnd; i++) {
      _setTargetColor(i, 255, 0, 0);
    }
  } else if (state == BLIND_SPOT) {

    for (int i = midStart; i < midEnd; i++) {
      _setTargetColor(i, 255, 80, 0);
    }
  } else if (state == HANDS_ON_REQUIRED) {
    for (int i = midStart; i < midEnd; i++) {
      _setTargetColor(i, 0, 0, 64);
    }
  } else if (state == HANDS_ON_WARNING) {
    for (int i = 1; i < _numPixels - 1; i++) {
      _setTargetColor(i, 0, 0, 128);
    }
  } else if (state == HANDS_ON_ALERT) {
    for (int i = 1; i < _numPixels - 1; i++) {
      if (lround(floor((stateAge + 100) / 360)) % 2 == 0)
        _setTargetColor(i, 0, 0, 255);
      else
        _setTargetColor(i, 0, 0, 0);
    }
  }
  _fadeColor();
  _fadeBrightness();
  _pushColorToStrip();
  _oldBrightness = _stripBrightness;
}
