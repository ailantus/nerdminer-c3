#if defined(ESP8266)

// ESP8266'da Bluetooth donanımı yok: BLE arayüzü tamamen devre dışı.
// Yapılandırma seri konsol üzerinden yapılır.
#include <Arduino.h>

#include "ble_link.h"

void ble_send_stats_now() {}
void ble_start() {
  Serial.println("[ble] ESP8266: BLE yok - yapılandırmayı seri konsoldan yapın");
}

#else // ESP32 / ESP32-C3

#include "ble_link.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <WiFi.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <string.h>

#include "app.h"
#include "stratum.h"

// Nordic UART Service (NUS) - NerdMinerBLE Android uygulamasıyla uyumlu.
#define NUS_SERVICE_UUID "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
#define NUS_TX_UUID "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
#define NUS_RX_UUID "6e400002-b5a3-f393-e0a9-e50e24dcca9e"

static NimBLEServer *s_server = nullptr;
static NimBLECharacteristic *s_tx = nullptr;
static NimBLEAdvertising *s_adv = nullptr;
static uint16_t s_connHandle = 0xFFFF;
static QueueHandle_t s_cmdQ = nullptr;
static TaskHandle_t s_task = nullptr;
static volatile bool s_sendNow = false;
static uint8_t s_advFlags = 0xFF;

struct BleCommand {
  char text[160];
};

static char s_rx[192];
static size_t s_rxLen = 0;

// ---------------------------------------------------------------------------
// Yardımcılar
// ---------------------------------------------------------------------------

static void notify_chunked(const char *data, size_t len) {
  if (s_connHandle == 0xFFFF || !s_tx || !s_server)
    return;
  uint16_t mtu = s_server->getPeerMTU(s_connHandle);
  if (mtu < 23)
    mtu = 23;
  size_t chunk = (size_t)mtu - 3;
  for (size_t off = 0; off < len; off += chunk) {
    size_t n = (len - off < chunk) ? (len - off) : chunk;
    s_tx->setValue((const uint8_t *)(data + off), n);
    s_tx->notify();
    vTaskDelay(pdMS_TO_TICKS(8));
  }
}

static void notify_text(const char *text) {
  notify_chunked(text, strlen(text));
}

static void enqueue_command(const char *text) {
  if (!s_cmdQ)
    return;
  BleCommand c;
  memset(&c, 0, sizeof(c));
  strncpy(c.text, text, sizeof(c.text) - 1);
  xQueueSend(s_cmdQ, &c, 0);
}

static bool is_short_command(const char *s) {
  return !strcmp(s, "stats") || !strcmp(s, "start") || !strcmp(s, "stop") ||
         !strcmp(s, "reboot") || !strcmp(s, "reset");
}

static void handle_rx_bytes(const uint8_t *data, size_t len) {
  for (size_t i = 0; i < len; i++) {
    char c = (char)data[i];
    if (c == '\n') {
      s_rx[s_rxLen] = 0;
      if (s_rxLen)
        enqueue_command(s_rx);
      s_rxLen = 0;
    } else if (c != '\r') {
      if (s_rxLen < sizeof(s_rx) - 1)
        s_rx[s_rxLen++] = c;
    }
  }
  s_rx[s_rxLen] = 0;
  // Android uygulaması satır sonu göndermeden "stats" yazar.
  if (s_rxLen && is_short_command(s_rx)) {
    enqueue_command(s_rx);
    s_rxLen = 0;
  }
}

// ---------------------------------------------------------------------------
// BLE geri çağırmaları
// ---------------------------------------------------------------------------

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer *pServer, ble_gap_conn_desc *desc) override {
    (void)pServer;
    s_connHandle = desc->conn_handle;
    Serial.printf("[ble] istemci bağlandı (handle %u)\n", s_connHandle);
    s_sendNow = true;
  }

  void onDisconnect(NimBLEServer *pServer) override {
    (void)pServer;
    s_connHandle = 0xFFFF;
    Serial.println("[ble] istemci ayrıldı, reklam yeniden başlıyor");
    NimBLEDevice::startAdvertising();
  }

  void onMTUChange(uint16_t MTU, ble_gap_conn_desc *desc) override {
    (void)desc;
    Serial.printf("[ble] MTU: %u\n", MTU);
  }
};

class RxCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic *c) override {
    NimBLEAttValue v = c->getValue();
    handle_rx_bytes(v.data(), v.size());
  }
};

// ---------------------------------------------------------------------------
// Durum JSON'u
// ---------------------------------------------------------------------------

static uint8_t miner_state() {
  if (!g_config.btcAddress[0] || !g_config.wifiSsid[0])
    return 0;
  if (stratum_connected())
    return 2;
  return 1;
}

static void send_stats(double hashrateKh) {
  AppSnapshot s = app_snapshot();

  char pool[96];
  snprintf(pool, sizeof(pool), "%s:%u", g_config.poolHost, g_config.poolPort);

  static char mac[18] = {0};
  if (!mac[0]) {
    String m = WiFi.macAddress();
    strncpy(mac, m.c_str(), sizeof(mac) - 1);
  }

  char buf[640];
  int n = snprintf(
      buf, sizeof(buf),
      "{\"hr\":%.1f,\"sh\":%u,\"vd\":%u,\"bd\":%.6g,\"tm\":%u,\"kh\":%llu,\"mh\":%llu,"
      "\"up\":%u,\"state\":%u,\"pool\":\"%s\",\"addr\":\"%s\",\"ssid\":\"%s\",\"rssi\":%d,\"ip\":\"%s\","
      "\"fw\":\"%s\",\"chip\":\"%s\",\"mac\":\"%s\",\"mn\":%d,\"pc\":%d,\"pd\":%.6g,\"rj\":%u,\"bl\":%u,\"hp\":%u,\"t\":%.1f}\n",
      hashrateKh, (unsigned)s.shares, (unsigned)s.valids, s.bestDiff,
      (unsigned)s.templates, (unsigned long long)(s.hashes / 1000ULL),
      (unsigned long long)(s.hashes / 1000000ULL), (unsigned)s.uptimeSec,
      (unsigned)miner_state(), pool, g_config.btcAddress, g_config.wifiSsid, (int)s.rssi, s.ip,
      FW_VERSION, ESP.getChipModel(), mac, g_runtimeMining ? 1 : 0,
      stratum_connected() ? 1 : 0, s.difficulty, (unsigned)s.rejects, (unsigned)s.blocks,
      (unsigned)ESP.getFreeHeap(), (double)s.temperature);

  if (n > 0)
    notify_chunked(buf, (size_t)n);
}

// ---------------------------------------------------------------------------
// BLE komut görevi
// ---------------------------------------------------------------------------

static void execute_command(const char *cmd) {
  Serial.printf("[ble] komut: %s\n", cmd);
  AppCommandResult r = app_command(cmd);
  switch (r) {
  case APP_CMD_STATS:
    s_sendNow = true;
    break;
  case APP_CMD_OK: {
    char ack[240];
    snprintf(ack, sizeof(ack), "OK ssid=%s pool=%s:%u addr=%s\n", g_config.wifiSsid,
             g_config.poolHost, g_config.poolPort, g_config.btcAddress);
    notify_text(ack);
    break;
  }
  case APP_CMD_REBOOT:
    notify_text("OK, yeniden başlatılıyor\n");
    break;
  default:
    notify_text("HATA: bilinmeyen komut\n");
    break;
  }
}

static uint8_t current_adv_flags() {
  uint8_t f = 0;
  if (g_runtimeMining && stratum_connected())
    f |= 0x01; // madencilik aktif
  if (stratum_connected())
    f |= 0x02; // havuza bağlı
  if (WiFi.status() == WL_CONNECTED)
    f |= 0x04; // wifi bağlı
  if (g_config.btcAddress[0])
    f |= 0x08; // cüzdan ayarlı
  return f;
}

static void set_adv_flags(uint8_t flags) {
  std::string md;
  md.push_back((char)0xFF); // test company id
  md.push_back((char)0xFF);
  md.push_back('N');
  md.push_back('M');
  md.push_back((char)1); // sürüm
  md.push_back((char)flags);
  s_adv->setManufacturerData(md);
}

static void adv_refresh() {
  if (!s_adv)
    return;
  uint8_t flags = current_adv_flags();
  if (flags == s_advFlags)
    return;
  s_advFlags = flags;
  set_adv_flags(flags);
  if (s_connHandle == 0xFFFF) {
    NimBLEDevice::stopAdvertising();
    NimBLEDevice::startAdvertising();
  }
}

static void ble_task(void *) {
  uint32_t lastSample = millis();
  uint32_t lastSend = 0;
  uint64_t lastHashes = 0;
  double hashrateKh = 0.0;

  for (;;) {
    BleCommand c;
    if (s_cmdQ && xQueueReceive(s_cmdQ, &c, 0) == pdTRUE)
      execute_command(c.text);

    // Reklam verisine madencilik durumunu işle (uygulama tarama sırasında
    // ON/OFF göstergesi için okur).
    adv_refresh();

    uint32_t now = millis();
    if (now - lastSample >= 2000) {
      AppSnapshot s = app_snapshot();
      uint32_t dt = now - lastSample;
      hashrateKh = ((double)(s.hashes - lastHashes) / 1000.0) / (dt / 1000.0);
      lastHashes = s.hashes;
      lastSample = now;

      if (s_connHandle != 0xFFFF && (now - lastSend >= 2000 || s_sendNow)) {
        s_sendNow = false;
        lastSend = now;
        send_stats(hashrateKh);
      }
    }
    vTaskDelay(pdMS_TO_TICKS(20));
  }
}

void ble_send_stats_now() { s_sendNow = true; }

void ble_start() {
  s_cmdQ = xQueueCreate(8, sizeof(BleCommand));

  NimBLEDevice::init(BLE_DEVICE_NAME);
  NimBLEDevice::setMTU(185);

  s_server = NimBLEDevice::createServer();
  s_server->setCallbacks(new ServerCallbacks());

  NimBLEService *svc = s_server->createService(NUS_SERVICE_UUID);
  s_tx = svc->createCharacteristic(NUS_TX_UUID, NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic *rx =
      svc->createCharacteristic(NUS_RX_UUID, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  rx->setCallbacks(new RxCallbacks());
  svc->start();

  NimBLEAdvertising *adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(NUS_SERVICE_UUID);
  adv->setName(BLE_DEVICE_NAME);
  adv->setScanResponse(true);
  adv->setMinPreferred(0x06);
  s_adv = adv;
  s_advFlags = current_adv_flags();
  set_adv_flags(s_advFlags);
  adv->start();

  xTaskCreate(ble_task, "ble", 4096, nullptr, 1, &s_task);
  Serial.println("[ble] NUS reklamı başladı: " BLE_DEVICE_NAME);
}

#endif // ESP8266
