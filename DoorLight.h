#ifndef DOOR_LIGHT_H
#define DOOR_LIGHT_H
#include <Arduino.h>
#include <Adafruit_NeoPixel.h>
#include "CarLight.h"

const int numPixelsPillar = 25;  // hidden in the B-pillar: a gap in the gradient
// Array size; the real counts come from the app (CarLight::leds).
const int maxPixels = maxPixelsFront + numPixelsPillar + maxPixelsRear;
const bool pocketLedAddress = false;

class DoorLight {
public:
  DoorLight();
  void init(byte doorNum, byte ledPin, byte pocketLedPin);
  void setColorByCarState(CarLight& carLight);
  // Lights the whole strip in one colour, bypassing the state rendering.
  // Used by the app to show which module is which.
  void showSolid(byte r, byte g, byte b);
protected:
  int _numPixels = 0;
  Adafruit_NeoPixel* _strip = nullptr;
  Adafruit_NeoPixel* _pocketStrip;
  byte _doorNum;
  byte _ledPin;
  byte _pocketLedPin;
  byte _oldBrightness;
  byte _stripBrightness;
  byte _brightness;
  unsigned int _transition = 300;
  int _firstPixel = 0;
  int _lastPixel = 0;
  int _numFront = 0;
  // float, not double: halves the RAM so the larger maximum fits.
  // Allocated by init, not static: a module uses only some of the lights, and
  // the plain ESP32 has no static RAM for all of them next to Bluetooth.
  float (*_currentColor)[maxPixels] = nullptr;
  uint32_t* _oldColor = nullptr;
  float (*_targetColor)[maxPixels] = nullptr;
  uint32_t* _oldTargetColor = nullptr;
  unsigned long _colorTransitionLastMs;
  unsigned long _targetStateMs;
  byte _colorStart[3] = { 255, 0, 255 };
  byte _colorEnd[3] = { 0, 230, 255 };
  double _gradient(byte c, int i);
  void _nightColor(double rgb[3]);
  bool _wasTurning = false;
  unsigned long _turnStartMs = 0;
  void _allocate();
  void _setLayout(const byte* leds);
  void _resize(int numPixels, int first, int last);
  void _setTargetColor(int i, double r, double g, double b);
  void _setCurrentColor(int i, double r, double g, double b);
  void _updateTargetColor(int i, double r, double g, double b);
  void _welcome(byte effect, unsigned long age);
  void _fadeColor();
  void _fadeBrightness();
  void _pushColorToStrip();
};
#endif