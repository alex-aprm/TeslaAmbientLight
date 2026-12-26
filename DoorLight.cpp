#include <Arduino.h>
#include "DoorLight.h"

DoorLight::DoorLight() {
}

// Every init calls this first. The arrays start zeroed.
void DoorLight::_allocate() {
  if (_currentColor)
    return;
  _currentColor = new float[3][maxPixels]();
  _oldColor = new uint32_t[maxPixels]();
  _targetColor = new float[3][maxPixels]();
  _oldTargetColor = new uint32_t[maxPixels]();
}

void DoorLight::init(byte doorNum, byte ledPin, byte pocketLedPin) {
  _allocate();
  _doorNum = doorNum;
  _pocketLedPin = pocketLedPin;

  if (pocketLedAddress) {
    _pocketStrip = new Adafruit_NeoPixel(1, pocketLedPin, NEO_GRB + NEO_KHZ800);
    _pocketStrip->begin();
    _pocketStrip->setBrightness(30);
  } else {
    pinMode(_pocketLedPin, OUTPUT);
  }
  _strip = new Adafruit_NeoPixel(1, ledPin, NEO_GRB + NEO_KHZ800);
  _strip->begin();
  _strip->setBrightness(30);
  CarConfig defaults;
  _setLayout(defaults.leds);
}

// The whole side of the car is one chain: front door, pillar gap, rear door.
// Door numbers: even right, odd left; the side's front door is doorNum % 2.
void DoorLight::_setLayout(const byte* leds) {
  int front = leds[_doorNum % 2];
  int rear = leds[2 + _doorNum % 2];
  _numFront = front;
  if (_doorNum > 1)
    _resize(front + numPixelsPillar + rear, front + numPixelsPillar, front + numPixelsPillar + rear - 1);
  else
    _resize(front + numPixelsPillar + rear, 0, front - 1);
}

// Changes the LED count. Blanks the old length first, so LEDs that are no
// longer driven do not stay lit, and forces a full redraw.
void DoorLight::_resize(int numPixels, int first, int last) {
  if (numPixels == _numPixels && first == _firstPixel && last == _lastPixel)
    return;
  _strip->clear();
  _strip->show();
  _strip->updateLength(last - first + 1);
  _numPixels = numPixels;
  _firstPixel = first;
  _lastPixel = last;
  memset(_oldColor, 0xFF, maxPixels * sizeof(_oldColor[0]));
}

// Idle colour of pixel i, 0..255: a gradient along the whole side of the car.
double DoorLight::_gradient(byte c, int i) {
  return _colorStart[c] + ((double)_colorEnd[c] - _colorStart[c]) * i / _numPixels;
}

// Night light: one solid colour close to the palette that lights only one or
// two of the LED colours. The weakest component of the palette's average is
// dropped, and the middle one too when it adds little. Result is 0..1.
void DoorLight::_nightColor(double rgb[3]) {
  double c[3];
  byte lo = 0, hi = 0;
  for (byte k = 0; k < 3; k++) {
    c[k] = ((double)_colorStart[k] + _colorEnd[k]) / 2;
    if (c[k] < c[lo]) lo = k;
    if (c[k] > c[hi]) hi = k;
  }
  if (c[hi] <= 0) {
    rgb[0] = rgb[1] = 0;
    rgb[2] = 1;
    return;
  }
  if (lo == hi) lo = (hi + 1) % 3;  // all equal: still drop one
  byte mid = 3 - lo - hi;
  rgb[hi] = 1;
  rgb[lo] = 0;
  rgb[mid] = c[mid] < c[hi] / 4 ? 0 : c[mid] / c[hi];
}

void DoorLight::showSolid(byte r, byte g, byte b) {
  for (int i = 0; i < _numPixels; i++) {
    _setCurrentColor(i, r, g, b);
    _updateTargetColor(i, r, g, b);
  }
  _stripBrightness = 0x60;
  _pushColorToStrip();
  _oldBrightness = _stripBrightness;
}

void DoorLight::setColorByCarState(CarLight& carLight) {
  _setLayout(carLight.leds);
  if (carLight.blink) {
    byte v = carLight.blink == 1 ? 255 : 0;
    showSolid(v, v, v);
    return;
  }
  DoorState state = carLight.doorLightState[_doorNum];
  _brightness = carLight.brightness;
  for (byte c = 0; c < 3; c++) {
    _colorStart[c] = carLight.colorStart[c];
    _colorEnd[c] = carLight.colorEnd[c];
  }
  unsigned long stateAge = millis() - carLight.doorLightMs[_doorNum];
  double max = 255;
  if (_brightness < 0x05) {
    max = 0;
  } else {
    max = map(_brightness, 0x05, 0xFF, 0x40, 0xFF);
  }
  bool nightLight = _brightness < 0x0A && carLight.hasFeature(FEATURE_NIGHT_LIGHT);
  double night[3];
  _nightColor(night);
  // The app's brightness setting scales the strip as a whole.
  _brightness = carLight.trimmed((unsigned int)_brightness * carLight.brightnessScale / 255, _doorNum);

  bool pocketLight = true;
  if (state == DOOR_OPEN) {
    for (int i = 0; i < _numPixels; i++) {
      _setTargetColor(i, 255, 0, 0);
    }
  } else if (state == WAIT || state == DIMMED) {
    pocketLight = false;
    for (int i = 0; i < _numPixels; i++) {
      _setTargetColor(i, 0, 0, 0);
    }
  } else if (state == DOOR_WAIT) {
    for (int i = 0; i < _numPixels; i++) {
      _setTargetColor(i, 20, 0, 0);
    }
  } else if (state == BELT_ALERT_LIGHT) {
    for (int i = 0; i < _numPixels; i++) {
      _setTargetColor(i, 255, 0, 0);
    }
  } else if (state == BELT_ALERT_DARK) {
    for (int i = 0; i < _numPixels; i++) {
      _setTargetColor(i, 0, 0, 0);
    }
  } else if (state == IDLE_INIT || state == IDLE || isTurningBlindSpot(state) || state == BLIND_SPOT || state == HANDS_ON_REQUIRED || state == HANDS_ON_WARNING || state == HANDS_ON_ALERT) {
    for (int i = 0; i < _numPixels; i++) {
      if (nightLight) {
        _setTargetColor(i, night[0] * max, night[1] * max, night[2] * max);
      } else {
        double k = max / 255;
        _setTargetColor(i, _gradient(0, i) * k, _gradient(1, i) * k, _gradient(2, i) * k);
      }
    }
  }

  pocketLight = pocketLight && carLight.hasFeature(FEATURE_POCKET_LIGHTS);
  if (pocketLedAddress) {
    _pocketStrip->clear();
    if (pocketLight)
      _pocketStrip->setPixelColor(0, Adafruit_NeoPixel::Color(255, 255, 255));
    else
      _pocketStrip->setPixelColor(0, 0);
    _pocketStrip->show();
  } else {
    if (pocketLight)
      digitalWrite(_pocketLedPin, HIGH);
    else
      digitalWrite(_pocketLedPin, LOW);
  }
  if (state == IDLE_INIT) {
    _stripBrightness = _brightness;
    for (int i = 0; i < _numPixels; i++) {
      _setTargetColor(i, _gradient(0, i), _gradient(1, i), _gradient(2, i));
    }
    if (carLight.activeWelcomeEffect != WELCOME_STOCK && carLight.activeWelcomeEffect < WELCOME_COUNT) {
      _welcome(carLight.activeWelcomeEffect, stateAge);
    } else if (stateAge < 800) {
      for (int i = 0; i < _numPixels; i++) {
        _setCurrentColor(i, 0, 0, 0);
        _setTargetColor(i, 0, 0, 0);
      }
    } else if (stateAge < 2000) {
      int pos1 = map(stateAge, 800, 2000, 0, _numPixels);

      for (int i = pos1; i < _numPixels; i++) {
        _setCurrentColor(i, 0, 0, 0);
        _updateTargetColor(i, 0, 0, 0);
      }

      for (int i = pos1; i < _numPixels && i < pos1 + 5; i++) {
        _setCurrentColor(i, 255, 255, 255);
        _updateTargetColor(i, 255, 255, 255);
      }
    }
  }

  double g = max / 5;
  double r = max;
  if (r < 200)
    r = 200;
  if (g < 60)
    g = 60;


  int border = 35;
  if (border > _numFront)
    border = _numFront;

  if (isTurning(state) && !_wasTurning)
    _turnStartMs = carLight.doorLightMs[_doorNum];
  _wasTurning = isTurning(state);

  if (isTurning(state)) {
    // The master passes the lamp phase as the state itself. Lit: the whole
    // segment comes on at once. Dark: it goes off one by one from pixel 0.
    int pos = border;
    if (stateAge < turnWipeMs)
      pos = map(stateAge, 0, turnWipeMs, 0, border);
    bool lit = isTurningLight(state);

    // The rest of the strip: the first yellow wave keeps running past the
    // turn segment at the same speed and wipes the idle light to black, all
    // the way to the end, also when the lamp phase changes meanwhile. It is
    // timed from the moment the turn signal started; later blinks find the
    // rest of the strip black already.
    unsigned long turnAge = millis() - _turnStartMs;
    long wave = _numFront;
    if (turnAge < (unsigned long)turnWipeMs * _numFront / border)
      wave = (long)turnAge * border / turnWipeMs;
    for (int i = border; i < _numFront; i++) {
      if (isTurningBlindSpot(state)) {
        _setTargetColor(i, max, 0, 0);
        _setCurrentColor(i, max, 0, 0);
      } else if (i < wave) {
        _setTargetColor(i, 0, 0, 0);
        _setCurrentColor(i, 0, 0, 0);
      }
    }
    for (int i = 0; i < border; i++) {
      if (lit || i >= pos) {
        _setTargetColor(i, r, g, 0);
        _setCurrentColor(i, r, g, 0);
      } else {
        _setTargetColor(i, 0, 0, 0);
        _setCurrentColor(i, 0, 0, 0);
      }
    }
  }

  _fadeColor();
  _fadeBrightness();
  _pushColorToStrip();
  _oldBrightness = _stripBrightness;
}

static float clamp01(float v) {
  return v < 0 ? 0 : (v > 1 ? 1 : v);
}

// The fancy welcome effects. The rear door sits behind the front door, so an
// effect runs along the whole side of the car as one chain: p = 0 at the
// first LED of the front door, 1 at the last LED of the rear door, with the
// B-pillar as an unlit gap in between. Each module draws only its own part.
// All effects run for welcomeMs and end on the full idle gradient, so they
// hand over to IDLE the same way. Each pixel is "k × gradient colour + w × white".
void DoorLight::_welcome(byte effect, unsigned long age) {
  float u = age >= welcomeMs ? 1.0f : (float)age / welcomeMs;
  for (int i = _firstPixel; i <= _lastPixel; i++) {
    float p = (float)i / (_numPixels - 1);
    float d = fabsf(p - 0.5f) * 2;  // distance from the middle, 0..1
    float k = 0, w = 0;
    float r = _gradient(0, i);
    float g = _gradient(1, i);
    float b = _gradient(2, i);

    switch (effect) {
      case WELCOME_WIPE: {
        float head = (u - 0.1f) / 0.75f * 1.1f;
        k = clamp01((head - p) * 10);
        break;
      }
      case WELCOME_BLOOM: {
        float head = (u - 0.1f) / 0.7f * 1.15f;
        k = clamp01((head - d) * 8);
        if (head < 1.15f)
          w = clamp01(1 - fabsf(head - d) * 14) * 0.8f;
        break;
      }
      case WELCOME_COLLIDE: {
        if (u < 0.45f) {
          float a = u / 0.45f * 0.5f;
          w = (fabsf(p - a) < 0.03f || fabsf(p - (1 - a)) < 0.03f) ? 1 : 0;
        } else {
          float spread = (u - 0.45f) / 0.35f;
          k = clamp01((spread - d) * 10);
          w = k * clamp01(1 - (u - 0.45f) / 0.2f);
        }
        break;
      }
      case WELCOME_SPARKLE: {
        float h = (float)(((uint32_t)i * 2654435761u) >> 16 & 0xFFFF) / 65535.0f;
        float start = 0.08f + h * 0.62f;
        if (u > start) {
          w = clamp01(1 - (u - start) / 0.08f);
          k = clamp01((u - start) / 0.15f);
        }
        break;
      }
      case WELCOME_RAINBOW: {
        float head = u / 0.55f * 1.15f;
        if (p < head) {
          float hue = p * 1.5f - u * 2;
          hue = (hue - floorf(hue)) * 6;
          float x = 1 - fabsf(fmodf(hue, 2) - 1);
          float rr = 0, gg = 0, bb = 0;
          if (hue < 1) { rr = 1; gg = x; }
          else if (hue < 2) { rr = x; gg = 1; }
          else if (hue < 3) { gg = 1; bb = x; }
          else if (hue < 4) { gg = x; bb = 1; }
          else if (hue < 5) { rr = x; bb = 1; }
          else { rr = 1; bb = x; }
          float m = clamp01((u - 0.6f) / 0.35f);  // melt into the gradient
          r = rr * 255 * (1 - m) + r * m;
          g = gg * 255 * (1 - m) + g * m;
          b = bb * 255 * (1 - m) + b * m;
          k = clamp01((head - p) * 10);
        }
        break;
      }
      case WELCOME_BREATHE: {
        if (u < 0.3f) {
          float s = sinf(PI * u / 0.3f);
          k = 0.35f * s * s;
        } else if (u < 0.6f) {
          float s = sinf(PI * (u - 0.3f) / 0.3f);
          k = 0.6f * s * s;
        } else {
          float s = clamp01((u - 0.6f) / 0.35f);
          k = s * s * (3 - 2 * s);
        }
        break;
      }
      case WELCOME_SCANNER: {
        if (u < 0.8f) {
          float ph = u / 0.4f;
          float pos = ph < 1 ? ph : 2 - ph;
          w = clamp01(1 - fabsf(p - pos) / 0.06f);
          k = (ph > 1 && p > pos) ? 1 : 0;
        } else {
          k = 1;
        }
        break;
      }
      case WELCOME_STACK: {
        const int blocks = 8;
        for (int j = 0; j < blocks; j++) {
          float launch = 0.06f + j * 0.1f;
          if (u < launch)
            break;
          float slot = (float)j / blocks;
          float fly = clamp01((u - launch) / 0.1f);
          float start = 1 + (slot - 1) * fly;
          if (p >= start && p < start + 1.0f / blocks + 0.001f) {
            k = 1;
            w = fly < 1 ? 0.6f : 0;
          }
        }
        if (u > 0.95f)
          k = 1;
        break;
      }
      case WELCOME_HEARTBEAT: {
        float b1 = (u - 0.14f) / 0.045f;
        float b2 = (u - 0.3f) / 0.045f;
        float beat = 0.8f * expf(-b1 * b1) + expf(-b2 * b2);
        float rise = clamp01((u - 0.45f) / 0.5f);
        k = beat > rise ? beat : rise;
        k = clamp01(k);
        break;
      }
      case WELCOME_METEOR: {
        if (u < 0.5f) {
          float head = (u - 0.05f) / 0.45f * 1.3f;
          if (p < head) {
            k = clamp01(1 - (head - p) / 0.3f);
            w = head - p < 0.025f ? 1 : 0;
          }
        } else {
          float head = (u - 0.5f) / 0.42f * 1.1f;
          if (p < head) {
            k = 1;
            w = head - p < 0.025f ? 1 : 0;
          }
        }
        break;
      }
    }
    if (u >= 1) {
      k = 1;
      w = 0;
    }
    float cr = r * k + 255 * w, cg = g * k + 255 * w, cb = b * k + 255 * w;
    cr = cr > 255 ? 255 : cr;
    cg = cg > 255 ? 255 : cg;
    cb = cb > 255 ? 255 : cb;
    _setCurrentColor(i, cr, cg, cb);
    _updateTargetColor(i, cr, cg, cb);
  }
}

void DoorLight::_updateTargetColor(int i, double r, double g, double b) {
  uint32_t color = Adafruit_NeoPixel::Color(round(r), round(g), round(b));
  _oldTargetColor[i] = color;
  _targetColor[0][i] = r;
  _targetColor[1][i] = g;
  _targetColor[2][i] = b;
}

void DoorLight::_setTargetColor(int i, double r, double g, double b) {
  uint32_t color = Adafruit_NeoPixel::Color(round(r), round(g), round(b));
  if (_oldTargetColor[i] != color) {
    _oldTargetColor[i] = color;
    _targetColor[0][i] = r;
    _targetColor[1][i] = g;
    _targetColor[2][i] = b;
    _targetStateMs = millis();
  }
}

void DoorLight::_setCurrentColor(int i, double r, double g, double b) {
  _currentColor[0][i] = r;
  _currentColor[1][i] = g;
  _currentColor[2][i] = b;
}

void DoorLight::_fadeBrightness() {
  if (_brightness > _stripBrightness)
    _stripBrightness++;
  if (_brightness < _stripBrightness)
    _stripBrightness--;
}

void DoorLight::_fadeColor() {
  unsigned long end = _targetStateMs + _transition;

  int left = end - _colorTransitionLastMs;
  if (left < 0)
    left = 0;

  int step = millis() - _colorTransitionLastMs;
  for (int i = 0; i < _numPixels; i++) {
    for (byte c = 0; c < 3; c++) {
      if (_currentColor[c][i] == _targetColor[c][i])
        continue;
      if (left == 0) {
        _currentColor[c][i] = _targetColor[c][i];
        continue;
      }
      double delta = _targetColor[c][i] - _currentColor[c][i];

      double needToChange = delta * step / left;
      if (abs(needToChange) > abs(_currentColor[c][i] - _targetColor[c][i]))
        _currentColor[c][i] = _targetColor[c][i];
      else
        _currentColor[c][i] += needToChange;
    }
  }
  _colorTransitionLastMs = millis();
}

void DoorLight::_pushColorToStrip() {
  bool changed = false;
  _strip->setBrightness(_stripBrightness);
  for (int i = _firstPixel; i <= _lastPixel; i++) {
    uint32_t color = Adafruit_NeoPixel::Color(round(_currentColor[0][i]), round(_currentColor[1][i]), round(_currentColor[2][i]));
    if (_oldColor[i] != color) {
      changed = true;
      _oldColor[i] = color;
    }
  }
  if (changed || _oldBrightness != _stripBrightness) {
    _strip->clear();
    for (int i = _firstPixel; i <= _lastPixel; i++)
      _strip->setPixelColor(i - _firstPixel, _oldColor[i]);
    _strip->show();
  }
}
