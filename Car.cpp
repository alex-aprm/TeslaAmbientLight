#include "Arduino.h"
#include "Car.h"
#include <SPI.h>
#include <mcp_can.h>
#include "driver/twai.h"

const uint16_t Car::requiredIds[Car::requiredCount] = { 0x3F5, 0x102, 0x103, 0x2E1, 0x118, 0x3A1, 0x3C2, 0x3C3, 0x273, 0x399 };

// One set of MCP2515 filters that passes every required ID, so a controller
// works on either line. The first mask is loose on purpose: ten IDs do not fit
// six exact filters. In total 36 of the 2048 IDs get through.
// Filters 0-1 use mask 0 (first receive buffer), 2-5 use mask 1 (second).
static constexpr uint16_t canMasks[2] = { 0x53E, 0x7FF };
static constexpr uint16_t canFilters[6] = { 0x118, 0x102, 0x273, 0x2E1, 0x3A1, 0x3F5 };

static constexpr bool passesFilters(uint16_t id) {
  for (int i = 0; i < 6; i++)
    if (((id ^ canFilters[i]) & canMasks[i < 2 ? 0 : 1]) == 0)
      return true;
  return false;
}
static_assert(passesFilters(0x3F5) && passesFilters(0x102) && passesFilters(0x103) && passesFilters(0x2E1) && passesFilters(0x118)
                && passesFilters(0x3A1) && passesFilters(0x3C2) && passesFilters(0x3C3) && passesFilters(0x273) && passesFilters(0x399),
              "every ID in Car::requiredIds has to pass the MCP2515 filters");

static void setFilters(MCP_CAN* can) {
  for (byte i = 0; i < 2; i++)
    can->init_Mask(i, 0, (uint32_t)canMasks[i] << 16);
  for (byte i = 0; i < 6; i++)
    can->init_Filt(i, 0, (uint32_t)canFilters[i] << 16);
}

// Are the lines swapped, given the door status frames counted on each? Keeps
// the current answer unless one line clearly has more of them.
static constexpr bool linesSwapped(uint16_t line0, uint16_t line1, bool current) {
  return line0 > 2 * line1 ? false : line1 > 2 * line0 ? true : current;
}
static_assert(!linesSwapped(20, 0, true) && linesSwapped(0, 20, false), "clear cases");
static_assert(linesSwapped(20, 15, true) && !linesSwapped(15, 20, false), "unclear: keep");

Car::Car() {
}

void Car::initAS(byte c_pin, byte v_rx_pin, byte v_tx_pin) {
  _CCAN = new MCP_CAN(c_pin);
  if (_CCAN->begin(MCP_STDEXT, CAN_500KBPS, MCP_16MHZ) == CAN_OK) {
    setFilters(_CCAN);
    _CCAN->setMode(MCP_NORMAL);
    _c_enabled = true;
    Serial.println("Chassis CAN BUS OK");
  } else
    Serial.println("Error Initializing Cassis CAN bus...");

  // Initialize configuration structures using macro initializers
  twai_general_config_t g_config = TWAI_GENERAL_CONFIG_DEFAULT((gpio_num_t)v_tx_pin, (gpio_num_t)v_rx_pin, TWAI_MODE_NORMAL);
  // The vehicle bus carries a couple of thousand frames a second and all of
  // them are accepted. With the default queue of 5, whatever arrives while
  // loop() is busy for more than a few milliseconds is lost, slow frames like
  // the belt status (0x3A1) and the ambient light switch (0x273) included.
  g_config.rx_queue_len = 128;
  twai_timing_config_t t_config = TWAI_TIMING_CONFIG_500KBITS();  //Look in the api-reference for other speed sets.
  twai_filter_config_t f_config = TWAI_FILTER_CONFIG_ACCEPT_ALL();

  // Install TWAI driver
  if (twai_driver_install(&g_config, &t_config, &f_config) == ESP_OK) {
    Serial.println("Driver installed");
  } else {
    Serial.println("Failed to install driver");
    return;
  }

  // Start TWAI driver
  if (twai_start() == ESP_OK) {
    Serial.println("Driver started");
  } else {
    Serial.println("Failed to start driver");
    return;
  }

  // Reconfigure alerts to detect frame receive, Bus-Off error and RX queue full states
  uint32_t alerts_to_enable = TWAI_ALERT_RX_DATA | TWAI_ALERT_ERR_PASS | TWAI_ALERT_BUS_ERROR | TWAI_ALERT_RX_QUEUE_FULL | TWAI_ALERT_TX_IDLE | TWAI_ALERT_TX_SUCCESS | TWAI_ALERT_TX_FAILED;
  if (twai_reconfigure_alerts(alerts_to_enable, NULL) == ESP_OK) {
    Serial.println("CAN Alerts reconfigured");
  } else {
    Serial.println("Failed to reconfigure alerts");
    return;
  }

  _v_twai_enabled = true;
}


void Car::init(byte v_pin, byte c_pin) {
  _VCAN = new MCP_CAN(v_pin);
  _CCAN = new MCP_CAN(c_pin);
  if (_CCAN->begin(MCP_STDEXT, CAN_500KBPS, MCP_8MHZ) == CAN_OK) {
    setFilters(_CCAN);
    _CCAN->setMode(MCP_NORMAL);
    _c_enabled = true;
    Serial.println("Chassis CAN BUS OK");
  } else
    Serial.println("Error Initializing Cassis CAN bus...");

  if (_VCAN->begin(MCP_STDEXT, CAN_500KBPS, MCP_8MHZ) == CAN_OK) {
    _v_enabled = true;
    setFilters(_VCAN);
    _VCAN->setMode(MCP_NORMAL);
    Serial.println("Vehicle CAN BUS OK");
  } else
    Serial.println("Error Initializing Vehicle CAN bus...");
}

void Car::_processDisplayOn(unsigned char len, unsigned char data[]) {
  //printMessage(len, data, false);
  //displayOn =  data[0] & 0x20;
  //brightness = map(data[2], 0x0B, 0xC8, 0, 0xFF);
}

void Car::_processAutopilot(unsigned char len, unsigned char data[]) {
  // A short frame (seen while the car is parked) carries no status; reading
  // it would take hands-on bits from stale buffer bytes.
  if (len < 6)
    return;
  blindSpotLeft = ((data[0] >> 4) & 0x03) > 0;
  blindSpotRight = ((data[0] >> 6) & 0x03) > 0;
  blindSpotLeftAlert = ((data[0] >> 4) & 0x03) > 1;
  blindSpotRightAlert = ((data[0] >> 6) & 0x03) > 1;

  byte ap = (data[0] & 0x0F);
  autosteerOn = ap == 3 || ap == 4 || ap == 5;

  byte ho = ((data[5] >> 2) & 0x0F);
  handsOn = ho == 1;
  handsOnRequired = ho > 0;
  handsOnWarning = ho > 2;
  handsOnAlert = ho > 3;
}

void Car::_processLights(unsigned char len, unsigned char data[]) {
  turningRightLight = (data[0] & 0x08) == 0x08;
  turningRight = (data[0] & 0x04) == 0x04;
  turningLeftLight = (data[0] & 0x02) == 0x02;
  turningLeft = (data[0] & 0x01) == 0x01;

  if (data[2] == 0x00) {
    brightness = 0;
    displayOn = false;
  } else {
    displayOn = true;
    byte v = data[2];
    if (v == 0x0B)
      brightness = 0;
    else {
      brightness = map(v, 0x0B, 0xC8, 0, 0xFF);
      if (brightness < 34)
        brightness = 34;
      brightness = map(brightness, 34, 0xFF, 0x05, 0xFF);
    }
  }
}

// Sends on the chassis bus, whichever controller it is connected to.
void Car::_sendVehicleControl(unsigned char data[]) {
  if (!_swapped) {
    _CCAN->sendMsgBuf(0x273, 8, data);
  } else if (_v_twai_enabled) {
    twai_message_t message = {};
    message.identifier = 0x273;
    message.data_length_code = 8;
    memcpy(message.data, data, 8);
    twai_transmit(&message, 0);
  } else {
    _VCAN->sendMsgBuf(0x273, 8, data);
  }
}

void Car::unlockRemote() {
  if (_vehicleControlFrame[0] > 0) {
    unsigned char snd[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
    for (byte i = 0; i < 8; i++)
      snd[i] = _vehicleControlFrame[i];
    snd[2] = snd[2] | 0x6;
    _sendVehicleControl(snd);
  }
}

void Car::unlock() {
  if (_vehicleControlFrame[0] > 0) {
    unsigned char snd[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
    for (byte i = 0; i < 8; i++)
      snd[i] = _vehicleControlFrame[i];
    snd[2] = snd[2] | 0x4;
    _sendVehicleControl(snd);
  }
}

void Car::openFrunk() {
  if (_vehicleControlFrame[0] > 0 && !frunkOpen) {
    unsigned char snd[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
    for (byte i = 0; i < 8; i++)
      snd[i] = _vehicleControlFrame[i];
    snd[0] = snd[0] | 0x20;
    _sendVehicleControl(snd);
  }
}


void Car::wakeup() {
  if (_vehicleControlFrame[0] > 0 && !frunkOpen) {
    unsigned char snd[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
    for (byte i = 0; i < 8; i++)
      snd[i] = _vehicleControlFrame[i];
    snd[0] = snd[0] | 0x01;
    _sendVehicleControl(snd);
  }
}


void Car::_printMessage(unsigned char len, unsigned char data[], bool out) {
  char msgString[128];
  for (byte i = 0; i < len; i++) {
    sprintf(msgString, " 0x%.2X", data[i]);
    Serial.print(msgString);
  }
  if (out) {
    Serial.print(" OUT");
  }
  Serial.println();
}

void Car::_monitor(long unsigned int rxId, unsigned char len, unsigned char rxBuf[]) {
  Serial.write(0x55);
  Serial.write(0x55);
  Serial.write(0x55);
  Serial.write(0x55);
  Serial.write(0x55);
  Serial.write(0x55);
  Serial.write(0x55);
  Serial.write(0x55);
  byte buf[4];
  buf[0] = rxId & 255;
  buf[1] = (rxId >> 8) & 255;
  buf[2] = (rxId >> 16) & 255;
  buf[3] = (rxId >> 24) & 255;

  Serial.write(buf, sizeof(buf));
  Serial.write(len);
  for (byte i = 0; i < len; i++)
    Serial.write(rxBuf[i]);
}

void Car::_processRightDoors(unsigned char len, unsigned char data[]) {
  doorOpen[0] = data[0] & 0x01;
  doorOpen[2] = data[0] & 0x10;
  doorHandlePull[0] = data[1] & 0x04;
  //Serial.println();
  //_printMessage(len, data, false);
}

void Car::_processLeftDoors(unsigned char len, unsigned char data[]) {
  doorOpen[1] = data[0] & 0x01;
  doorOpen[3] = data[0] & 0x10;
  doorHandlePull[1] = data[1] & 0x04;
  //_printMessage(len, data, false);
}

void Car::_processGear(unsigned char len, unsigned char data[]) {
  gear = (Gear)((data[2] >> 5) & 0x07);
  if (gear == 0x07)
    gear = (Gear)GEAR_UNKNOWN;
}

// 0x3A1 VCFRONT_vehicleStatus: 2-bit "unbuckled" chimes,
// 1 = seat occupied and belt unbuckled.
void Car::_processBelts(unsigned char len, unsigned char data[]) {
  if (len < 6)
    return;
  _beltChime[0] = (data[4] & 0x03) == 1;
  _beltChime[1] = ((data[4] >> 2) & 0x03) == 1;
  _beltChime[2] = ((data[4] >> 4) & 0x03) == 1;
  _beltChime[3] = ((data[4] >> 6) & 0x03) == 1;
  _beltChime[4] = (data[5] & 0x03) == 1;
  // VCFRONT_driverBuckleStatus, in the same frame as the driver's chime.
  if (data[3] & 0x40)
    _beltChime[0] = false;
  _updateBelts();
}

// 0x3C2 VCLEFT_switchStatus and 0x3C3 VCRIGHT_switchStatus: the buckle
// switches, 2 = closed. The left controller has the left front and left rear
// seats, the right one the right front, rear centre and rear right.
// Both are multiplexed on the low two bits of byte 0. The DBC puts the left
// buckles in index 0; a 2024 car never sends index 0 and has them in index 2,
// so index 2 is used until an index 0 frame shows up. The right frame is
// 7 bytes and not multiplexed in the DBC, 8 bytes with index 0 on newer cars.
void Car::_processLeftSwitches(unsigned char len, unsigned char data[]) {
  if (len < 8)
    return;
  byte index = data[0] & 0x03;
  if (index == 0)
    _leftSwitchIndex0 = true;
  if (index != (_leftSwitchIndex0 ? 0 : 2))
    return;
  _buckled[rightHandDrive ? 1 : 0] = (data[6] & 0x03) == 2;
  _buckled[2] = ((data[6] >> 4) & 0x03) == 2;
  _updateBelts();
}

void Car::_processRightSwitches(unsigned char len, unsigned char data[]) {
  if (len < 6 || (len >= 8 && (data[0] & 0x03) != 0))
    return;
  _buckled[rightHandDrive ? 0 : 1] = (data[5] & 0x03) == 2;
  _buckled[3] = ((data[5] >> 4) & 0x03) == 2;
  _buckled[4] = ((data[5] >> 6) & 0x03) == 2;
  _updateBelts();
}

// A closed buckle always wins: the chime bits can come on for a moment when
// the seat sensor changes (someone shifting or getting up), and a buckled
// belt must never blink.
void Car::_updateBelts() {
  bool u[5];
  for (byte i = 0; i < 5; i++)
    u[i] = _beltChime[i] && !_buckled[i];
  beltUnbuckled[0] = rightHandDrive ? u[0] : u[1];
  beltUnbuckled[1] = rightHandDrive ? u[1] : u[0];
  beltUnbuckled[2] = u[4] || u[3];
  beltUnbuckled[3] = u[2] || u[3];
}

void Car::_processVehicleStatus(unsigned char len, unsigned char data[]) {
  if ((data[0] & 0x07) != 0)
    return;
  frunkOpen = ((data[0] >> 3) & 0x0F) != 2;
}


void Car::_processVehicleControl(unsigned char len, unsigned char data[]) {
  //_printMessage(len, data, false);
  if (useAmbientLightSetting)
    ambientLight = (data[5] & 0x01) == 0x01;
  for (byte i = 0; i < len; i++)
    _vehicleControlFrame[i] = data[i];
}

void Car::_capture(uint8_t bus, long unsigned int rxId, unsigned char len, unsigned char data[]) {
  uint16_t k = 0;
  for (; k < seenIdCount[bus]; k++)
    if (seenIds[bus][k].id == rxId) {
      seenIds[bus][k].count++;
      break;
    }
  if (k == seenIdCount[bus] && k < seenIdMax) {
    seenIds[bus][k].id = rxId;
    seenIds[bus][k].count = 1;
    seenIdCount[bus]++;
  }
  for (byte i = 0; i < rawFrameCount; i++) {
    RawFrame& f = rawFrames[i];
    if (f.id == rxId && f.bus == bus) {
      f.len = len > 8 ? 8 : len;
      memcpy(f.data, data, f.len);
      f.count++;
      f.lastMs = millis();
    }
  }
}

void Car::applyTest() {
  if (!testMode)
    return;
  const byte f = test[0];
  // Emulated indicator lamp: 380 ms on, 380 ms off, from when it was switched on.
  bool lamp = ((millis() - testTurnMs) / 380) % 2 == 0;
  displayOn = f & 1;
  ambientLight = true;
  turningLeft = f & 2;
  turningRight = f & 4;
  turningLeftLight = turningLeft && lamp;
  turningRightLight = turningRight && lamp;
  blindSpotLeft = f & 8;
  blindSpotRight = f & 16;
  blindSpotLeftAlert = false;
  blindSpotRightAlert = false;
  byte hands = test[1];
  autosteerOn = hands > 0;
  handsOnRequired = hands > 0;
  handsOn = hands == 0;
  handsOnWarning = hands >= 2;
  handsOnAlert = hands >= 3;
  gear = test[2] <= GEAR_DRIVE ? (Gear)test[2] : GEAR_UNKNOWN;
  brightness = displayOn ? test[3] : 0;
  for (byte i = 0; i < 4; i++) {
    doorOpen[i] = test[4] & (1 << i);
    beltUnbuckled[i] = test[5] & (1 << i);
  }
}

void Car::endTest() {
  if (!testMode)
    return;
  memset(test, 0, sizeof(test));
  applyTest();
  testMode = false;
}

void Car::process() {
  if (_v_enabled && _VCAN->checkReceive()) {
    long unsigned int rxId;
    unsigned char len = 0;
    unsigned char rxBuf[8];
    _VCAN->readMsgBuf(&rxId, &len, rxBuf);
    _dispatch(0, rxId, len, rxBuf);
  }

  if (_v_twai_enabled) {
    // Check if alert happened
    uint32_t alerts_triggered;
    twai_read_alerts(&alerts_triggered, pdMS_TO_TICKS(10));
    twai_status_info_t twaistatus;
    twai_get_status_info(&twaistatus);

    if (alerts_triggered & TWAI_ALERT_BUS_ERROR) {
      Serial.println("Alert: A (Bit, Stuff, CRC, Form, ACK) error has occurred on the bus.");
      Serial.printf("Bus error count: %lu\n", twaistatus.bus_error_count);
    }
    if (alerts_triggered & TWAI_ALERT_TX_FAILED) {
      Serial.println("Alert: The Transmission failed.");
      Serial.printf("TX buffered: %lu\t", twaistatus.msgs_to_tx);
      Serial.printf("TX error: %lu\t", twaistatus.tx_error_counter);
      Serial.printf("TX failed: %lu\n", twaistatus.tx_failed_count);
    }
    if (alerts_triggered & TWAI_ALERT_TX_SUCCESS) {
      //Serial.println("Alert: The Transmission was successful.");
      // Serial.printf("TX buffered: %lu\t", twaistatus.msgs_to_tx);
    }

    // Handle alerts
    if (alerts_triggered & TWAI_ALERT_ERR_PASS) {
      Serial.println("Alert: TWAI controller has become error passive.");
    }
    if (alerts_triggered & TWAI_ALERT_BUS_ERROR) {
      Serial.println("Alert: A (Bit, Stuff, CRC, Form, ACK) error has occurred on the bus.");
      Serial.printf("Bus error count: %lu\n", twaistatus.bus_error_count);
    }
    // if (alerts_triggered & TWAI_ALERT_RX_QUEUE_FULL) {
    //   Serial.println("Alert: The RX queue is full causing a received frame to be lost.");
    //   Serial.printf("RX buffered: %lu\t", twaistatus.msgs_to_rx);
    //   Serial.printf("RX missed: %lu\t", twaistatus.rx_missed_count);
    //   Serial.printf("RX overrun %lu\n", twaistatus.rx_overrun_count);
    // }

    // Check if message is received
    if (alerts_triggered & TWAI_ALERT_RX_DATA) {
      // One or more messages received. Handle all.
      twai_message_t message;
      while (twai_receive(&message, 0) == ESP_OK) {
        _handle_twai_rx_message(message);
      }
    }
  }

  if (_c_enabled && _CCAN->checkReceive()) {
    long unsigned int rxId;
    unsigned char len = 0;
    unsigned char rxBuf[8];
    _CCAN->readMsgBuf(&rxId, &len, rxBuf);  // Read data: len = data length, buf = data byte(s)
    _dispatch(1, rxId, len, rxBuf);
  }
  _selectSources();
}

// The door controllers (0x102, 0x103) talk on the vehicle bus: the line that
// carries their frames is the vehicle bus. Checked all the time, so it does
// not matter whether the car is awake when the master starts.
void Car::_detectLines(uint8_t line, long unsigned int rxId) {
  if (rxId != 0x102 && rxId != 0x103)
    return;
  if (++_doorFrames[line] < 20)
    return;
  bool swapped = linesSwapped(_doorFrames[0], _doorFrames[1], _swapped);
  _doorFrames[0] = _doorFrames[1] = 0;
  if (swapped == _swapped)
    return;
  _swapped = swapped;
  Serial.printf("CAN lines %s\n", swapped ? "swapped: vehicle bus is on the chassis input" : "not swapped");
  // Everything counted so far was counted for the wrong bus.
  std::swap(vFrames, cFrames);
  std::swap(vLastMs, cLastMs);
  seenIdCount[0] = seenIdCount[1] = 0;
  for (RawFrame& f : rawFrames)
    f.len = f.count = 0;
  memset(_sourceCount, 0, sizeof(_sourceCount));
  memset(_source, 255, sizeof(_source));
}

// Every input goes through here: the same frame is handled the same way
// whichever input it came in on, but only from its selected input.
void Car::_dispatch(uint8_t line, long unsigned int rxId, unsigned char len, unsigned char data[]) {
  _detectLines(line, rxId);
  uint8_t bus = _swapped ? 1 - line : line;
  if (bus == 0) {
    vFrames++;
    vLastMs = millis();
  } else {
    cFrames++;
    cLastMs = millis();
  }
  _capture(bus, rxId, len, data);
  byte k = 0;
  while (k < requiredCount && requiredIds[k] != rxId)
    k++;
  if (k == requiredCount)
    return;
  // DAS_status counts only with its status bytes: short frames carry none.
  if (rxId != 0x399 || len >= 6)
    _sourceCount[k][bus]++;
  if (_source[k] != 255 && _source[k] != bus)
    return;
  switch (rxId) {
    case 0x3F5: _processLights(len, data); break;
    case 0x102: _processLeftDoors(len, data); break;
    case 0x103: _processRightDoors(len, data); break;
    case 0x2E1: _processVehicleStatus(len, data); break;
    case 0x118: _processGear(len, data); break;
    case 0x3A1: _processBelts(len, data); break;
    case 0x3C2: _processLeftSwitches(len, data); break;
    case 0x3C3: _processRightSwitches(len, data); break;
    // UI_vehicleControl with the ambient light switch; on some cars only on the chassis bus.
    case 0x273: _processVehicleControl(len, data); break;
    case 0x399: _processAutopilot(len, data); break;
  }
}

void Car::_selectSources() {
  unsigned long now = millis();
  if (now - _sourceWindowStart < sourceWindowMs)
    return;
  _sourceWindowStart = now;
  for (byte k = 0; k < requiredCount; k++) {
    uint16_t* n = _sourceCount[k];
    byte cur = _source[k];
    byte pick = cur;
    if (n[0] == 0 && n[1] == 0) {
      // Not seen anywhere (car asleep, or not on this car): keep the choice.
    } else if (cur == 255) {
      pick = n[0] >= n[1] ? 0 : 1;
    } else if (n[1 - cur] > 2 * n[cur]) {
      // Clearly better on the other input; the margin keeps it from flapping.
      pick = 1 - cur;
    }
    if (pick != cur) {
      _source[k] = pick;
      Serial.printf("CAN 0x%03X from %s (%u vs %u frames)\n", requiredIds[k], pick == 0 ? "vehicle" : "chassis", n[pick], n[1 - pick]);
    }
    n[0] = n[1] = 0;
  }
}

void Car::_handle_twai_rx_message(twai_message_t &message) {

  long unsigned int rxId = message.identifier;
  unsigned char len = message.data_length_code;
  unsigned char rxBuf[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
  
  if (!(message.rtr)) {
    for (int i = 0; i < message.data_length_code; i++) {
      rxBuf[i] = message.data[i];
    }
    _dispatch(0, rxId, len, rxBuf);
  }
}
