#include "BleConfig.h"
#include "Settings.h"
#include "Version.h"
#include <WiFi.h>
#include <Update.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <esp_ota_ops.h>
#include <esp_random.h>
#include <esp_mac.h>
#include "mbedtls/md.h"

BleConfig bleConfig;

// The new firmware is confirmed only once Bluetooth is up (see begin()). If
// it crashes before that, the bootloader goes back to the previous one.
extern "C" bool verifyRollbackLater() {
  return true;
}

// ---- Protocol ---------------------------------------------------------------

const uint8_t PROTOCOL_VERSION = 1;

enum Op : uint8_t {
  OP_INFO = 0x01,            // -> module info, see sendInfo()
  OP_AUTH = 0x02,            // HMAC-SHA256(password, nonce + 'A')
  OP_GET_CONFIG = 0x03,      // -> car configuration (24 bytes, see SET_CONFIG)
  // [persist][welcome][features u16][brightness][colour start 3][colour end 3]
  // then optionally [LEDs x 6: doors FR FL RR RL, mirrors R L][trim % x 8], master only
  OP_SET_CONFIG = 0x04,
  OP_SET_ROLE = 0x05,        // [role], needs a reboot
  OP_SET_WIFI = 0x06,        // encrypted [ssid len][ssid][password len][password], needs a reboot
  OP_SET_PASSWORD = 0x07,    // encrypted [len][password]
  OP_REBOOT = 0x08,
  OP_IDENTIFY = 0x09,        // [seconds]
  OP_STATE = 0x0A,           // -> light state, on the master also the car state
  OP_REPLAY_WELCOME = 0x0B,  // master only
  OP_FACTORY_RESET = 0x0C,
  OP_SET_BOARD = 0x0D,       // [board type], needs a reboot
  OP_CAN_IDS = 0x0F,         // [bus][offset u16] -> [total u16] then up to 20 x [id u16][count u32]
  OP_CAN_RAW = 0x0E,         // -> master only: per watched frame [id u16][bus][len][data 8][count u32][age ms u32]
  OP_BLINK_ALL = 0x13,       // [seconds], master only: every strip of the car blinks
  OP_TEST = 0x14,            // [car state, Car::testSize bytes] or empty to stop, master only
  OP_OTA_BEGIN = 0x10,       // [size u32][md5 16 bytes] -> [window u16]
  OP_OTA_END = 0x11,
  OP_OTA_ABORT = 0x12,
  OP_OTA_ACK = 0x90          // unsolicited: [offset u32] after every window
};

enum Status : uint8_t {
  ST_OK,
  ST_UNAUTHORIZED,
  ST_BAD_ARGUMENT,
  ST_NOT_SUPPORTED,  // unknown command, or a master command sent to a door
  ST_FAILED,
  ST_BUSY
};

enum Chip : uint8_t {
  CHIP_ESP32 = 0,
  CHIP_ESP32S3 = 1,
  CHIP_ESP32C3 = 2,
  CHIP_OTHER = 255
};

// chipCode goes into the Bluetooth name, so the app knows which firmware
// image a module needs before it connects. imageChipId is what the header of
// an image for this chip carries; anything else is refused.
#if defined(CONFIG_IDF_TARGET_ESP32S3)
const uint8_t chip = CHIP_ESP32S3;
const uint16_t imageChipId = 9;
const char* chipCode = "S3";
#elif defined(CONFIG_IDF_TARGET_ESP32C3)
const uint8_t chip = CHIP_ESP32C3;
const uint16_t imageChipId = 5;
const char* chipCode = "C3";
#elif defined(CONFIG_IDF_TARGET_ESP32)
const uint8_t chip = CHIP_ESP32;
const uint16_t imageChipId = 0;
const char* chipCode = "32";
#else
const uint8_t chip = CHIP_OTHER;
const uint16_t imageChipId = 0xFFFF;
const char* chipCode = "XX";
#endif

// ---- State ------------------------------------------------------------------

struct Command {
  uint16_t len;
  uint8_t data[200];
};

static QueueHandle_t commandQueue;
static BLEServer* server;
static BLECharacteristic* responseChar;
static volatile bool connected = false;
static volatile bool restartAdvertising = false;
static volatile bool endTest = false;
static unsigned long disconnectedMs = 0;
static bool authed = false;
static uint8_t authFailures = 0;
static uint8_t nonce[16];
static unsigned long identifyStart = 0;
static unsigned long identifyMs = 0;
static unsigned long rebootAt = 0;

// Firmware update. The app sends one window of data, waits for the ack and
// sends the next one. The Bluetooth task only copies into the window buffer,
// flash is written from loop().
const uint32_t otaWindow = 8192;
static volatile bool otaOn = false;
static volatile bool otaOverflow = false;
static volatile uint32_t otaFill = 0;
static uint32_t otaExpect = 0;
static uint32_t otaSize = 0;
static uint32_t otaWritten = 0;
static uint8_t* otaBuffer = nullptr;
static volatile unsigned long otaLastMs = 0;

// ---- Helpers ----------------------------------------------------------------

static void put32(uint8_t* p, uint32_t v) {
  p[0] = v;
  p[1] = v >> 8;
  p[2] = v >> 16;
  p[3] = v >> 24;
}

static uint32_t get32(const uint8_t* p) {
  return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static void hmac(const uint8_t* msg, size_t len, uint8_t out[32]) {
  mbedtls_md_hmac(mbedtls_md_info_from_type(MBEDTLS_MD_SHA256),
                  (const uint8_t*)settings.adminPassword, strlen(settings.adminPassword), msg, len, out);
}

// Wi-Fi and module passwords travel XORed with
// HMAC(password, nonce + 'E' + op + seq + block), so they cannot be read off
// the air without knowing the current password.
static void decrypt(uint8_t op, uint8_t seq, uint8_t* data, size_t len) {
  uint8_t msg[20];
  uint8_t block[32];
  memcpy(msg, nonce, 16);
  msg[16] = 'E';
  msg[17] = op;
  msg[18] = seq;
  for (size_t i = 0; i < len; i++) {
    if (i % 32 == 0) {
      msg[19] = i / 32;
      hmac(msg, sizeof(msg), block);
    }
    data[i] ^= block[i % 32];
  }
}

static void respond(uint8_t op, uint8_t seq, uint8_t status, const uint8_t* payload = nullptr, size_t len = 0) {
  if (!connected)
    return;
  uint8_t buf[128];
  if (len > sizeof(buf) - 3)
    len = sizeof(buf) - 3;
  buf[0] = op;
  buf[1] = seq;
  buf[2] = status;
  if (len)
    memcpy(buf + 3, payload, len);
  responseChar->setValue(buf, len + 3);
  responseChar->notify();
}

static void otaStop() {
  if (otaOn) {
    otaOn = false;
    Update.abort();
  }
  if (otaBuffer) {
    free(otaBuffer);
    otaBuffer = nullptr;
  }
  otaFill = 0;
  otaExpect = 0;
}

static String deviceName() {
  static const char* roles[] = { "M", "FR", "FL", "RR", "RL" };
  uint8_t mac[6];
  esp_efuse_mac_get_default(mac);  // WiFi.macAddress() is not valid before Wi-Fi has started
  char name[32];
  snprintf(name, sizeof(name), "TAL-%s-%d.%d.%d-%s-%02X%02X", settings.roleValid() ? roles[settings.role] : "NEW",
           FW_VERSION_MAJOR, FW_VERSION_MINOR, FW_VERSION_PATCH, chipCode, mac[4], mac[5]);
  return String(name);
}

// ---- Bluetooth callbacks (Bluetooth task) -----------------------------------

class ServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* s) override {
    esp_fill_random(nonce, sizeof(nonce));
    authed = false;
    authFailures = 0;
    connected = true;
  }
  void onDisconnect(BLEServer* s) override {
    connected = false;
    authed = false;
    disconnectedMs = millis();
    restartAdvertising = true;
    endTest = true;  // test mode never outlives the app's connection
  }
};

class CommandCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    Command cmd;
    size_t len = c->getLength();
    if (len < 2 || len > sizeof(cmd.data))
      return;
    cmd.len = len;
    memcpy(cmd.data, c->getData(), len);
    xQueueSend(commandQueue, &cmd, 0);
  }
};

class DataCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    if (!otaOn || !otaBuffer)
      return;
    size_t len = c->getLength();
    uint32_t fill = otaFill;
    if (fill + len > otaExpect) {
      otaOverflow = true;
      return;
    }
    memcpy(otaBuffer + fill, c->getData(), len);
    otaFill = fill + len;
    otaLastMs = millis();
  }
};

// ---- Commands (loop task) ---------------------------------------------------

static void sendInfo(uint8_t seq, CarLight* carLight) {
  uint8_t b[62];
  memset(b, 0, sizeof(b));
  bool wifiUp = settings.role == DOOR_MASTER ? (WiFi.getMode() & WIFI_AP) != 0 : WiFi.status() == WL_CONNECTED;
  b[0] = PROTOCOL_VERSION;
  b[1] = settings.role;
  b[2] = chip;
  b[3] = (authed ? 1 : 0) | (wifiUp ? 2 : 0) | (settings.defaultAdminPassword ? 4 : 0) | (otaOn ? 8 : 0);
  b[4] = FW_VERSION_MAJOR;
  b[5] = FW_VERSION_MINOR;
  b[6] = FW_VERSION_PATCH;
  b[7] = (uint8_t)esp_reset_reason();
  put32(b + 8, millis() / 1000);
  put32(b + 12, ESP.getFreeHeap());
  put32(b + 16, ESP.getMinFreeHeap());
  if (settings.role == DOOR_MASTER) {
    b[22] = WiFi.softAPgetStationNum();
    IPAddress ip = WiFi.softAPIP();
    for (byte i = 0; i < 4; i++)
      b[24 + i] = ip[i];
  } else if (wifiUp) {
    b[20] = (int8_t)WiFi.RSSI();
    b[21] = WiFi.channel();
    IPAddress ip = WiFi.localIP();
    for (byte i = 0; i < 4; i++)
      b[24 + i] = ip[i];
  }
  b[23] = settings.boardType;
  esp_efuse_mac_get_default(b + 28);
  memcpy(b + 34, nonce, 16);
  const esp_partition_t* next = esp_ota_get_next_update_partition(NULL);
  put32(b + 50, next ? next->size : 0);
  put32(b + 54, carLight->lastPacketMs ? millis() - carLight->lastPacketMs : 0xFFFFFFFF);
  put32(b + 58, carLight->packets);
  respond(OP_INFO, seq, ST_OK, b, sizeof(b));
}

static void sendState(uint8_t seq, Car* car, CarLight* carLight) {
  uint8_t b[30 + Car::requiredCount];
  memset(b, 0, sizeof(b));
  b[0] = carLight->brightness;
  for (byte i = 0; i < 4; i++)
    b[1 + i] = carLight->doorLightState[i];
  b[5] = carLight->activeWelcomeEffect;
  b[6] = carLight->footwellLightState;
  b[7] = car ? 1 : 0;
  if (!car) {
    respond(OP_STATE, seq, ST_OK, b, 8);
    return;
  }
  uint16_t flags = (car->displayOn ? 1 : 0) | (car->ambientLight ? 2 : 0) | (car->turningLeft ? 4 : 0)
                   | (car->turningRight ? 8 : 0) | (car->blindSpotLeft || car->blindSpotLeftAlert ? 0x10 : 0)
                   | (car->blindSpotRight || car->blindSpotRightAlert ? 0x20 : 0) | (car->autosteerOn ? 0x40 : 0)
                   | (car->handsOn ? 0x80 : 0) | (car->handsOnRequired ? 0x100 : 0) | (car->frunkOpen ? 0x200 : 0)
                   | (car->vehicleBusOk() ? 0x400 : 0) | (car->chassisBusOk() ? 0x800 : 0);
  b[8] = flags;
  b[9] = flags >> 8;
  b[10] = car->gear;
  b[11] = car->brightness;
  for (byte i = 0; i < 4; i++) {
    if (car->doorOpen[i])
      b[12] |= 1 << i;
    if (car->beltUnbuckled[i])
      b[13] |= 1 << i;
  }
  put32(b + 14, car->vFrames);
  put32(b + 18, car->cFrames);
  put32(b + 22, car->vLastMs ? millis() - car->vLastMs : 0xFFFFFFFF);
  put32(b + 26, car->cLastMs ? millis() - car->cLastMs : 0xFFFFFFFF);
  // Selected input per required frame, in Car::requiredIds order.
  for (byte i = 0; i < Car::requiredCount; i++)
    b[30 + i] = car->source(i);
  respond(OP_STATE, seq, ST_OK, b, sizeof(b));
}

static void handle(Command& cmd, Car* car, CarLight* carLight) {
  uint8_t op = cmd.data[0];
  uint8_t seq = cmd.data[1];
  uint8_t* p = cmd.data + 2;
  size_t len = cmd.len - 2;

  if (op == OP_INFO) {
    sendInfo(seq, carLight);
    return;
  }

  if (op == OP_AUTH) {
    uint8_t msg[17];
    uint8_t expected[32];
    memcpy(msg, nonce, 16);
    msg[16] = 'A';
    hmac(msg, sizeof(msg), expected);
    uint8_t diff = len == 32 ? 0 : 1;
    for (size_t i = 0; i < 32 && len == 32; i++)
      diff |= p[i] ^ expected[i];
    if (diff == 0) {
      authed = true;
      respond(op, seq, ST_OK);
    } else {
      // Slow down guessing; after a few tries the phone has to reconnect.
      delay(1000);
      respond(op, seq, ST_UNAUTHORIZED);
      if (++authFailures >= 5)
        server->disconnect(server->getConnId());
    }
    return;
  }

  if (!authed) {
    respond(op, seq, ST_UNAUTHORIZED);
    return;
  }

  switch (op) {
    case OP_GET_CONFIG: {
      uint8_t b[10 + LED_COUNTS + STRIP_COUNT];
      b[0] = carLight->welcomeEffect;
      b[1] = carLight->features;
      b[2] = carLight->features >> 8;
      b[3] = carLight->brightnessScale;
      memcpy(b + 4, carLight->colorStart, 3);
      memcpy(b + 7, carLight->colorEnd, 3);
      memcpy(b + 10, carLight->leds, LED_COUNTS);
      memcpy(b + 10 + LED_COUNTS, carLight->trim, STRIP_COUNT);
      respond(op, seq, ST_OK, b, sizeof(b));
      break;
    }
    case OP_SET_CONFIG: {
      if (!car) {
        respond(op, seq, ST_NOT_SUPPORTED);
        break;
      }
      if (len < 11 || (p[1] >= WELCOME_COUNT && p[1] != WELCOME_RANDOM)) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      if (len >= 11 + LED_COUNTS + STRIP_COUNT) {
        const uint8_t* trim = p + 11 + LED_COUNTS;
        bool ok = validLedCounts(p + 11);
        for (byte i = 0; i < STRIP_COUNT; i++)
          ok = ok && trim[i] <= maxTrim;
        if (!ok) {
          respond(op, seq, ST_BAD_ARGUMENT);
          break;
        }
        memcpy(settings.car.leds, p + 11, LED_COUNTS);
        memcpy(settings.car.trim, trim, STRIP_COUNT);
      }
      settings.car.welcome = p[1];
      settings.car.features = p[2] | (p[3] << 8);
      settings.car.brightnessScale = p[4];
      memcpy(settings.car.colorStart, p + 5, 3);
      memcpy(settings.car.colorEnd, p + 8, 3);
      carLight->applyConfig(settings.car);
      if (p[0] & 1)
        settings.saveCar();
      respond(op, seq, ST_OK);
      break;
    }
    case OP_SET_ROLE: {
      if (len < 1 || p[0] > 4) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      settings.saveRole(p[0]);
      respond(op, seq, ST_OK);
      break;
    }
    case OP_SET_WIFI: {
      decrypt(op, seq, p, len);
      if (len < 2 || p[0] < 1 || p[0] > 32 || (size_t)p[0] + 2 > len) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      uint8_t ssidLen = p[0];
      uint8_t passLen = p[1 + ssidLen];
      if ((size_t)ssidLen + passLen + 2 != len || passLen < 8 || passLen > 63) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      char ssid[33];
      char pass[65];
      memcpy(ssid, p + 1, ssidLen);
      ssid[ssidLen] = 0;
      memcpy(pass, p + 2 + ssidLen, passLen);
      pass[passLen] = 0;
      settings.saveWifi(ssid, pass);
      respond(op, seq, ST_OK);
      break;
    }
    case OP_SET_PASSWORD: {
      decrypt(op, seq, p, len);
      if (len < 2 || p[0] < 8 || p[0] > 63 || (size_t)p[0] + 1 != len) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      char pass[65];
      memcpy(pass, p + 1, p[0]);
      pass[p[0]] = 0;
      // Answer first: the answer's sender still knows the old password only.
      respond(op, seq, ST_OK);
      settings.saveAdminPassword(pass);
      break;
    }
    case OP_SET_BOARD: {
      if (len < 1 || p[0] >= BOARD_COUNT) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      settings.saveBoard(p[0]);
      respond(op, seq, ST_OK);
      break;
    }
    case OP_REBOOT:
      respond(op, seq, ST_OK);
      rebootAt = millis() + 500;
      break;
    case OP_IDENTIFY:
      identifyStart = millis();
      identifyMs = (len > 0 ? p[0] : 5) * 1000UL;
      respond(op, seq, ST_OK);
      break;
    case OP_STATE:
      sendState(seq, car, carLight);
      break;
    case OP_CAN_IDS: {
      if (!car || len < 3 || p[0] > 1) {
        respond(op, seq, car ? ST_BAD_ARGUMENT : ST_NOT_SUPPORTED);
        break;
      }
      uint16_t total = car->seenIdCount[p[0]];
      uint16_t from = p[1] | (p[2] << 8);
      uint8_t b[2 + 20 * 6];
      b[0] = total;
      b[1] = total >> 8;
      size_t n = 2;
      for (uint16_t i = from; i < total && i < from + 20; i++) {
        b[n++] = car->seenIds[p[0]][i].id;
        b[n++] = car->seenIds[p[0]][i].id >> 8;
        put32(b + n, car->seenIds[p[0]][i].count);
        n += 4;
      }
      respond(op, seq, ST_OK, b, n);
      break;
    }
    case OP_CAN_RAW: {
      if (!car) {
        respond(op, seq, ST_NOT_SUPPORTED);
        break;
      }
      // Optional payload [slot][id u16][bus]: watch another frame in that slot.
      if (len >= 4 && p[0] < Car::rawFrameCount && p[3] < 2) {
        Car::RawFrame& w = car->rawFrames[p[0]];
        w.id = p[1] | (p[2] << 8);
        w.bus = p[3];
        w.count = 0;
        w.len = 0;
      }
      uint8_t b[Car::rawFrameCount * 20];
      for (byte i = 0; i < Car::rawFrameCount; i++) {
        Car::RawFrame& f = car->rawFrames[i];
        uint8_t* e = b + i * 20;
        e[0] = f.id;
        e[1] = f.id >> 8;
        e[2] = f.bus;
        e[3] = f.len;
        memcpy(e + 4, f.data, 8);
        put32(e + 12, f.count);
        put32(e + 16, f.count ? millis() - f.lastMs : 0xFFFFFFFF);
      }
      respond(op, seq, ST_OK, b, sizeof(b));
      break;
    }
    case OP_BLINK_ALL:
      if (!car) {
        respond(op, seq, ST_NOT_SUPPORTED);
        break;
      }
      carLight->blinkAll(len > 0 ? p[0] : 5);
      respond(op, seq, ST_OK);
      break;
    case OP_TEST:
      if (!car) {
        respond(op, seq, ST_NOT_SUPPORTED);
        break;
      }
      if (len >= Car::testSize) {
        // Restart the lamp phase when a turn signal is switched on.
        if ((p[0] & ~car->test[0] & 6) || !car->testMode)
          car->testTurnMs = millis();
        memcpy(car->test, p, Car::testSize);
        car->testMode = true;
      } else {
        car->endTest();
      }
      respond(op, seq, ST_OK);
      break;
    case OP_REPLAY_WELCOME:
      if (!car) {
        respond(op, seq, ST_NOT_SUPPORTED);
        break;
      }
      carLight->replayWelcome();
      respond(op, seq, ST_OK);
      break;
    case OP_FACTORY_RESET:
      settings.factoryReset();
      respond(op, seq, ST_OK);
      rebootAt = millis() + 500;
      break;
    case OP_OTA_BEGIN: {
      if (len < 20) {
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      otaStop();
      uint32_t size = get32(p);
      char md5[33];
      for (byte i = 0; i < 16; i++)
        sprintf(md5 + i * 2, "%02x", p[4 + i]);
      otaBuffer = (uint8_t*)malloc(otaWindow);
      if (!otaBuffer || size < 1024 || !Update.begin(size, U_FLASH)) {
        uint8_t err = Update.getError();
        otaStop();
        Update.abort();
        respond(op, seq, ST_FAILED, &err, 1);
        break;
      }
      Update.setMD5(md5);
      otaSize = size;
      otaWritten = 0;
      otaFill = 0;
      otaOverflow = false;
      otaExpect = size < otaWindow ? size : otaWindow;
      otaLastMs = millis();
      otaOn = true;
      uint8_t b[2] = { (uint8_t)otaWindow, (uint8_t)(otaWindow >> 8) };
      respond(op, seq, ST_OK, b, 2);
      break;
    }
    case OP_OTA_END: {
      if (!otaOn || otaWritten != otaSize) {
        otaStop();
        respond(op, seq, ST_BAD_ARGUMENT);
        break;
      }
      otaOn = false;
      bool ok = Update.end(false);
      uint8_t err = Update.getError();
      otaStop();
      if (ok) {
        respond(op, seq, ST_OK);
        rebootAt = millis() + 800;
      } else {
        respond(op, seq, ST_FAILED, &err, 1);
      }
      break;
    }
    case OP_OTA_ABORT:
      otaStop();
      respond(op, seq, ST_OK);
      break;
    default:
      respond(op, seq, ST_NOT_SUPPORTED);
  }
}

// Writes a complete window to flash and asks the app for the next one.
static void otaLoop() {
  if (!otaOn)
    return;
  uint8_t b[4];
  bool failed = otaOverflow || !connected || millis() - otaLastMs > 30000;
  if (!failed && otaExpect > 0 && otaFill == otaExpect) {
    // The first window carries the image header: refuse anything that is not
    // an ESP image for this chip before it touches the flash.
    if (otaWritten == 0 && (otaBuffer[0] != 0xE9 || (otaBuffer[12] | (otaBuffer[13] << 8)) != imageChipId)) {
      failed = true;
    } else if (Update.write(otaBuffer, otaExpect) != otaExpect) {
      failed = true;
    } else {
      otaWritten += otaExpect;
      uint32_t left = otaSize - otaWritten;
      otaExpect = left < otaWindow ? left : otaWindow;
      otaFill = 0;
      otaLastMs = millis();
      put32(b, otaWritten);
      respond(OP_OTA_ACK, 0, ST_OK, b, 4);
    }
  }
  if (failed) {
    put32(b, otaWritten);
    otaStop();
    respond(OP_OTA_ACK, 0, ST_FAILED, b, 4);
  }
}

// ---- Public -----------------------------------------------------------------

void BleConfig::begin(Car* car, CarLight* carLight) {
  _car = car;
  _carLight = carLight;
  commandQueue = xQueueCreate(4, sizeof(Command));

  BLEDevice::init(deviceName());
  BLEDevice::setMTU(517);
  server = BLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());
  BLEService* service = server->createService(BLE_SERVICE_UUID);
  BLECharacteristic* commandChar = service->createCharacteristic(BLE_COMMAND_UUID, BLECharacteristic::PROPERTY_WRITE);
  commandChar->setCallbacks(new CommandCallbacks());
  responseChar = service->createCharacteristic(BLE_RESPONSE_UUID, BLECharacteristic::PROPERTY_NOTIFY);
#if defined(CONFIG_BLUEDROID_ENABLED)
  responseChar->addDescriptor(new BLE2902());
#endif
  BLECharacteristic* dataChar = service->createCharacteristic(BLE_DATA_UUID, BLECharacteristic::PROPERTY_WRITE_NR);
  dataChar->setCallbacks(new DataCallbacks());
  service->start();

  BLEAdvertising* advertising = BLEDevice::getAdvertising();
  advertising->addServiceUUID(BLE_SERVICE_UUID);
  advertising->setScanResponse(true);
  BLEDevice::startAdvertising();

  // Bluetooth is up, so this firmware can be replaced again: keep it.
  esp_ota_mark_app_valid_cancel_rollback();
}

void BleConfig::loop() {
  // Before the commands: a test started after a reconnect must not be ended.
  if (endTest) {
    endTest = false;
    if (_car)
      _car->endTest();
  }
  Command cmd;
  while (xQueueReceive(commandQueue, &cmd, 0) == pdTRUE)
    handle(cmd, _car, _carLight);
  otaLoop();
  if (restartAdvertising && millis() - disconnectedMs > 300) {
    restartAdvertising = false;
    BLEDevice::startAdvertising();
  }
  if (rebootAt && millis() > rebootAt) {
    delay(100);
    ESP.restart();
  }
}

bool BleConfig::otaActive() {
  return otaOn;
}

bool BleConfig::identifyActive() {
  return identifyMs > 0 && millis() - identifyStart < identifyMs;
}
