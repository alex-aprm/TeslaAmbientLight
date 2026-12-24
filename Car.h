#ifndef CAR_H
#define CAR_H
#include <mcp_can.h>
#include <Arduino.h>
#include "driver/twai.h"

enum Gear : byte {
  GEAR_UNKNOWN,
  GEAR_PARK,
  GEAR_REAR,
  GEAR_NEUTRAL,
  GEAR_DRIVE
};

class Car {
public:
  Car();
  void init(byte v_pin, byte c_pin);
  void initAS(byte c_pin, byte v_rx_pin, byte v_tx_pin);
  void process();
  byte brightness = 10;
  // Mirrors the car's "Ambient Light" setting from chassis CAN 0x273 bit0.
  // When the user turns ambient light off in the car UI, the strips fade out.
  // RWD trims without the setting in the UI may not transmit the bit at all
  // (or transmit it as always-zero) — set useAmbientLightSetting = false in
  // setup() on those cars to keep the strips on whenever the display is on.
  bool ambientLight = true;
  bool useAmbientLightSetting = true;
  bool displayOn = false;
  bool turningLeft = false;
  bool turningLeftLight = false;
  bool turningRight = false;
  bool turningRightLight = false;
  bool openFrunkWithDoor = false;
  bool blindSpotLeft = false;
  bool blindSpotRight = false;
  bool blindSpotLeftAlert = false;
  bool blindSpotRightAlert = false;
  bool autosteerOn = false;
  bool handsOn = true;
  bool handsOnRequired = false;
  bool handsOnWarning = false;
  bool handsOnAlert = false;
  Gear gear = GEAR_UNKNOWN;
  bool doorOpen[4] = { false, false, false, false };
  bool frunkOpen = false;
  bool doorHandlePull[2] = { false, false };
  // Seat occupied and belt unbuckled (vehicle CAN 0x3A1), indexed like doorOpen:
  // 0 front right, 1 front left, 2 rear right, 3 rear left.
  // The rear centre seat lights both rear doors.
  bool beltUnbuckled[4] = { false, false, false, false };
  // Driver seat side, used to map driver/passenger belts to a door.
  bool rightHandDrive = false;
  // Test mode (app): the state below comes from the app instead of the CAN
  // buses. Only fields are set, nothing is sent to the car.
  // test: [flags: 1 display on, 2 turn left, 4 turn right, 8 blind spot left,
  //        16 blind spot right][hands-on stage 0..3][gear][brightness]
  //       [doors open, bit per door][belts unbuckled, bit per door]
  static const byte testSize = 6;
  bool testMode = false;
  byte test[testSize];
  unsigned long testTurnMs = 0;
  void applyTest();
  // Leaves test mode with everything off; the CAN buses take over again.
  void endTest();
  void openFrunk();
  void unlock();
  void unlockRemote();
  void wakeup();
  // Diagnostics: the last frame seen of the few IDs the lights depend on,
  // per bus (0 vehicle, 1 chassis), readable from the app.
  struct RawFrame {
    uint16_t id;
    uint8_t bus;
    uint8_t len;
    uint8_t data[8];
    uint32_t count;
    unsigned long lastMs;
  };
  // Every frame ID seen per bus with its count, to find where a signal lives
  // on a particular car.
  struct SeenId {
    uint16_t id;
    uint32_t count;
  };
  static const uint16_t seenIdMax = 200;
  SeenId seenIds[2][seenIdMax];
  uint16_t seenIdCount[2] = { 0, 0 };
  static const byte rawFrameCount = 6;
  RawFrame rawFrames[rawFrameCount] = {
    { 0x273, 0 }, { 0x273, 1 }, { 0x3A1, 0 }, { 0x3F5, 0 }, { 0x118, 0 }, { 0x399, 1 }
  };
  // Diagnostics: frames handled on the vehicle and chassis bus.
  unsigned long vFrames = 0;
  unsigned long cFrames = 0;
  unsigned long vLastMs = 0;
  unsigned long cLastMs = 0;
  bool vehicleBusOk() {
    return _swapped ? _c_enabled : _v_enabled || _v_twai_enabled;
  }
  bool chassisBusOk() {
    return _swapped ? _v_enabled || _v_twai_enabled : _c_enabled;
  }
private:
  bool _v_enabled = false;
  bool _c_enabled = false;
  bool _v_twai_enabled = false;
  MCP_CAN* _VCAN;
  MCP_CAN* _CCAN;
  bool _doorHandlePull = false;
  unsigned long _doorHandlePullMs;
  byte _doorHandlePullCount = 0;
  unsigned long _frunkOpenMs;
  unsigned long _doorChanged;
  unsigned char _vehicleControlFrame[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
  void _processRightDoors(unsigned char len, unsigned char data[]);
  void _processLeftDoors(unsigned char len, unsigned char data[]);
  void _processDisplayOn(unsigned char len, unsigned char data[]);
  void _processLights(unsigned char len, unsigned char data[]);
  void _processAutopilot(unsigned char len, unsigned char data[]);
  void _processVehicleControl(unsigned char len, unsigned char data[]);
  void _processVehicleStatus(unsigned char len, unsigned char data[]);
  void _processGear(unsigned char len, unsigned char data[]);
  void _processBelts(unsigned char len, unsigned char data[]);
  void _processLeftSwitches(unsigned char len, unsigned char data[]);
  void _processRightSwitches(unsigned char len, unsigned char data[]);
  void _updateBelts();
  // Unbuckled chime per seat as the car reports it, and the buckle switches
  // themselves: driver, passenger, rear left, rear centre, rear right.
  bool _beltChime[5] = { false, false, false, false, false };
  bool _buckled[5] = { false, false, false, false, false };
  bool _leftSwitchIndex0 = false;
public:
  static const byte requiredCount = 10;
  static const uint16_t requiredIds[requiredCount];
  // Selected input per required frame (255 = not decided yet), for diagnostics.
  byte source(byte i) {
    return _source[i];
  }
private:
  // Automatic source selection. Every frame the lights need is counted per
  // bus (0 vehicle, 1 chassis, after a swap of the lines is sorted out);
  // each window the input that delivered it most often (for 0x399 only
  // frames with status data) becomes its only source. Until then, and while
  // a frame is not seen at all, every input is used.
  static const unsigned long sourceWindowMs = 2000;
  uint16_t _sourceCount[requiredCount][2] = {};
  byte _source[requiredCount] = { 255, 255, 255, 255, 255, 255, 255, 255, 255, 255 };
  unsigned long _sourceWindowStart = 0;
  // Lines are the physical inputs: 0 TWAI or the vehicle MCP2515, 1 the
  // chassis MCP2515. _swapped: the car's buses are connected the other way round.
  bool _swapped = false;
  uint16_t _doorFrames[2] = { 0, 0 };
  void _detectLines(uint8_t line, long unsigned int rxId);
  void _sendVehicleControl(unsigned char data[]);
  void _dispatch(uint8_t line, long unsigned int rxId, unsigned char len, unsigned char data[]);
  void _selectSources();
  void _capture(uint8_t bus, long unsigned int rxId, unsigned char len, unsigned char data[]);
  void _monitor(long unsigned int rxId, unsigned char len, unsigned char rxBuf[]);
  void _printMessage(unsigned char len, unsigned char data[], bool out);
  void _handle_twai_rx_message(twai_message_t &message);
};
#endif