#if defined(ESP8266)

// ESP8266'da Bluetooth donanımı yok: BLE arayüzü devre dışı.
// Onun yerine yerel ağ üzerinden HTTP ile takip/komut verilir:
//   GET /stats        -> BLE istatistik JSON'unun aynısı
//   GET /cmd?c=<komut>-> seri konsolla aynı komutlar (wifi/addr/pool/start/stop/...)
//   GET /             -> küçük durum sayfası
#include <Arduino.h>
#include <ESP8266WebServer.h>
#include <Updater.h>
#include <string.h>

#include "app.h"
#include "ble_link.h"
#include "stratum.h"
#include "telegram.h"
#include "wifi_compat.h"

void ble_send_stats_now() {}

static ESP8266WebServer s_server(80);
static bool s_httpStarted = false;
static uint64_t s_lastHashes = 0;
static uint32_t s_lastMs = 0;
static double s_hashrateKh = 0.0;

static void http_escape(String &dst, const char *src) {
  for (const char *p = src; *p; p++) {
    if (*p == '"' || *p == '\\')
      dst += '\\';
    dst += *p;
  }
}

static uint8_t http_miner_state() {
  if (!g_config.btcAddress[0] || !g_config.wifiSsid[0])
    return 0;
  return stratum_connected() ? 2 : 1;
}

static String http_stats_json() {
  AppSnapshot s = app_snapshot();
  char pool[96];
  snprintf(pool, sizeof(pool), "%s:%u", g_config.poolHost, g_config.poolPort);

  String ssid, addr;
  http_escape(ssid, g_config.wifiSsid);
  http_escape(addr, g_config.btcAddress);

  String mac = WiFi.macAddress();
  String json = "{\"hr\":";
  json += String(s_hashrateKh, 1);
  json += ",\"sh\":"; json += s.shares;
  json += ",\"vd\":"; json += s.valids;
  json += ",\"bd\":"; json += String(s.bestDiff, 6);
  json += ",\"tm\":"; json += s.templates;
  json += ",\"kh\":"; json += (unsigned long long)(s.hashes / 1000ULL);
  json += ",\"mh\":"; json += (unsigned long long)(s.hashes / 1000000ULL);
  json += ",\"up\":"; json += s.uptimeSec;
  json += ",\"state\":"; json += http_miner_state();
  json += ",\"pool\":\""; json += pool; json += "\"";
  json += ",\"addr\":\""; json += addr; json += "\"";
  json += ",\"ssid\":\""; json += ssid; json += "\"";
  json += ",\"rssi\":"; json += (int)s.rssi;
  json += ",\"ip\":\""; json += s.ip; json += "\"";
  json += ",\"name\":\"" DEVICE_MODEL "\"";
  json += ",\"fw\":\"" FW_VERSION "\"";
  json += ",\"chip\":\"ESP8266\"";
  json += ",\"mac\":\""; json += mac; json += "\"";
  json += ",\"mn\":"; json += (g_runtimeMining ? 1 : 0);
  json += ",\"tg\":"; json += (telegram_enabled() ? 1 : 0);
  json += ",\"pc\":"; json += (stratum_connected() ? 1 : 0);
  json += ",\"pd\":"; json += String(s.difficulty, 6);
  json += ",\"rj\":"; json += s.rejects;
  json += ",\"bl\":"; json += s.blocks;
  json += ",\"hp\":"; json += (unsigned)ESP.getFreeHeap();
  json += ",\"t\":0.0}";
  return json;
}

static void http_handle_stats() {
  s_server.send(200, "application/json", http_stats_json());
}

static void http_handle_cmd() {
  String c = s_server.hasArg("c") ? s_server.arg("c") : "";
  if (!c.length()) {
    s_server.send(400, "text/plain", "komut yok: /cmd?c=stats");
    return;
  }
  AppCommandResult r = app_command(c.c_str());
  if (r == APP_CMD_STATS) {
    s_server.send(200, "application/json", http_stats_json());
  } else if (r == APP_CMD_OK) {
    char ack[240];
    snprintf(ack, sizeof(ack), "OK ssid=%s pool=%s:%u addr=%s\n", g_config.wifiSsid,
             g_config.poolHost, g_config.poolPort, g_config.btcAddress);
    s_server.send(200, "text/plain", ack);
  } else if (r == APP_CMD_REBOOT) {
    s_server.send(200, "text/plain", "OK, yeniden başlatılıyor\n");
  } else {
    s_server.send(404, "text/plain",
                  "bilinmeyen komut. Komutlar: stats, start, stop, reboot, reset, "
                  "wifi <ssid>|<sifre>, pool <host>|<port>, addr <btc_adresi>, pass <havuz_sifresi>\n");
  }
}

static void http_handle_root() {
  AppSnapshot s = app_snapshot();
  String html = "<!doctype html><html><head><meta charset=utf-8><title>NerdMiner-C3 (ESP8266)</title></head><body>";
  html += "<h1>NerdMiner-C3 (ESP8266)</h1><pre>";
  html += "Durum: "; html += http_miner_state() == 2 ? "Madencilik yapıyor (havuzda)" : (http_miner_state() == 1 ? "Bağlanıyor" : "Yapılandırma bekliyor");
  html += "\nHashrate: "; html += String(s_hashrateKh, 1); html += " kH/s";
  html += "\nToplam hash: "; html += (unsigned long long)s.hashes;
  html += "\nPay: "; html += s.shares; html += " / Kabul: "; html += s.valids; html += " / Red: "; html += s.rejects;
  html += "\nEn iyi zorluk: "; html += String(s.bestDiff, 6);
  html += "\nHavuz: "; html += g_config.poolHost; html += ":"; html += g_config.poolPort;
  html += "\nCüzdan: "; html += g_config.btcAddress;
  html += "\nWiFi: "; html += g_config.wifiSsid; html += "  IP: "; html += s.ip;
  html += "\nÇalışma süresi (sn): "; html += s.uptimeSec;
  html += "\n</pre><p><a href=\"/stats\">JSON istatistik (/stats)</a> · <a href=\"/update\">Firmware Güncelle (OTA)</a></p></body></html>";
  s_server.send(200, "text/html", html);
}

// ---------------------------------------------------------------------------
// HTTP OTA: GET /update formu, POST /update firmware yükleme
// ---------------------------------------------------------------------------
static void http_handle_update_page() {
  String html = "<!doctype html><html><head><meta charset=utf-8><title>NerdMiner-C3 OTA</title></head><body>";
  html += "<h1>Firmware Güncelleme (OTA)</h1>";
  html += "<p>Yeni firmware <b>.bin</b> dosyasını seçip yükleyin. Yükleme bitince cihaz yeniden başlar.</p>";
  html += "<form method=\"POST\" action=\"/update\" enctype=\"multipart/form-data\">";
  html += "<input type=\"file\" name=\"update\" accept=\".bin\" required><br><br>";
  html += "<input type=\"submit\" value=\"Yükle ve Güncelle\"></form>";
  html += "<p><a href=\"/\">Durum sayfası</a></p></body></html>";
  s_server.send(200, "text/html; charset=utf-8", html);
}

static void http_handle_update_done() {
  if (Update.hasError()) {
    s_server.send(500, "text/plain; charset=utf-8", "OTA hatasi!");
    Serial.println("[ota] HTTP yukleme hatasi");
  } else {
    s_server.send(200, "text/html; charset=utf-8",
                   "<meta charset=utf-8><h2>OTA tamamlandi! Cihaz yeniden baslatiliyor...</h2>");
    Serial.println("[ota] HTTP yukleme tamamlandi, yeniden baslatiliyor");
    app_request_reboot();
  }
}

static void http_handle_update_upload() {
  HTTPUpload &up = s_server.upload();
  if (up.status == UPLOAD_FILE_START) {
    Serial.printf("[ota] yukleme basladi: %s\n", up.filename.c_str());
    // Varsayilan istemci okuma zaman asimi 3 sn; flash yazarken dolmasin.
    s_server.client().setTimeout(30000);
    uint32_t maxSpace = (ESP.getFreeSketchSpace() - 0x1000) & 0xFFFFF000;
    if (!Update.begin(maxSpace)) {
      Update.printError(Serial);
    }
  } else if (up.status == UPLOAD_FILE_WRITE) {
    if (Update.write(up.buf, up.currentSize) != up.currentSize) {
      Update.printError(Serial);
    }
  } else if (up.status == UPLOAD_FILE_END) {
    if (Update.end(true)) {
      Serial.printf("[ota] yuklendi: %u bayt\n", (unsigned)up.totalSize);
    } else {
      Update.printError(Serial);
    }
  } else if (up.status == UPLOAD_FILE_ABORTED) {
    Update.end();
    Serial.println("[ota] iptal edildi");
  }
}

void ble_start() {
  Serial.println("[ble] ESP8266: BLE yok - takip HTTP ile: http://<ip>/stats");

  s_server.on("/", HTTP_GET, http_handle_root);
  s_server.on("/stats", HTTP_GET, http_handle_stats);
  s_server.on("/cmd", HTTP_GET, http_handle_cmd);
  s_server.on("/update", HTTP_GET, http_handle_update_page);
  s_server.on("/update", HTTP_POST, http_handle_update_done, http_handle_update_upload);
  s_server.begin();
  s_httpStarted = true;
  s_lastHashes = 0;
  s_lastMs = millis();
}

void http_tick() {
  // Hashrate hesabı (BLE görevindekiyle aynı mantık).
  uint32_t now = millis();
  if (now - s_lastMs >= 500) {
    AppSnapshot s = app_snapshot();
    double dt = (now - s_lastMs) / 1000.0;
    s_hashrateKh = ((double)(s.hashes - s_lastHashes) / 1000.0) / dt;
    s_lastHashes = s.hashes;
    s_lastMs = now;
  }
  if (s_httpStarted)
    s_server.handleClient();
}

#else // ESP32 / ESP32-C3

#include "ble_link.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <WiFi.h>
#include <WebServer.h>
#include <Update.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <string.h>

#include "app.h"
#include "stratum.h"
#include "telegram.h"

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
      "\"name\":\"%s\",\"fw\":\"%s\",\"chip\":\"%s\",\"mac\":\"%s\",\"mn\":%d,\"tg\":%d,\"pc\":%d,\"pd\":%.6g,\"rj\":%u,\"bl\":%u,\"hp\":%u,\"t\":%.1f}\n",
      hashrateKh, (unsigned)s.shares, (unsigned)s.valids, s.bestDiff,
      (unsigned)s.templates, (unsigned long long)(s.hashes / 1000ULL),
      (unsigned long long)(s.hashes / 1000000ULL), (unsigned)s.uptimeSec,
      (unsigned)miner_state(), pool, g_config.btcAddress, g_config.wifiSsid, (int)s.rssi, s.ip,
      DEVICE_MODEL, FW_VERSION, ESP.getChipModel(), mac, g_runtimeMining ? 1 : 0,
      telegram_enabled() ? 1 : 0, stratum_connected() ? 1 : 0, s.difficulty, (unsigned)s.rejects, (unsigned)s.blocks,
      (unsigned)ESP.getFreeHeap(), (double)s.temperature);

  if (n > 0)
    notify_chunked(buf, (size_t)n);
}

// ---------------------------------------------------------------------------
// HTTP takip (BLE'ye ek olarak yerel ağdan durum + komut)
//   GET /stats        -> BLE istatistik JSON'unun aynısı
//   GET /cmd?c=<komut>-> seri/BLE ile aynı komutlar
//   GET /             -> küçük durum sayfası
// ---------------------------------------------------------------------------

static WebServer s_httpServer(80);
static bool s_httpStarted = false;
static uint64_t s_httpLastHashes = 0;
static uint32_t s_httpLastMs = 0;
static double s_httpHashrateKh = 0.0;

static String http_stats_json32() {
  AppSnapshot s = app_snapshot();

  char pool[96];
  snprintf(pool, sizeof(pool), "%s:%u", g_config.poolHost, g_config.poolPort);

  String mac = WiFi.macAddress();
  String json = "{\"hr\":";
  json += String(s_httpHashrateKh, 1);
  json += ",\"sh\":"; json += s.shares;
  json += ",\"vd\":"; json += s.valids;
  json += ",\"bd\":"; json += String(s.bestDiff, 6);
  json += ",\"tm\":"; json += s.templates;
  json += ",\"kh\":"; json += (unsigned long long)(s.hashes / 1000ULL);
  json += ",\"mh\":"; json += (unsigned long long)(s.hashes / 1000000ULL);
  json += ",\"up\":"; json += s.uptimeSec;
  json += ",\"state\":"; json += miner_state();
  json += ",\"pool\":\""; json += pool; json += "\"";
  json += ",\"addr\":\""; json += g_config.btcAddress; json += "\"";
  json += ",\"ssid\":\""; json += g_config.wifiSsid; json += "\"";
  json += ",\"rssi\":"; json += (int)s.rssi;
  json += ",\"ip\":\""; json += s.ip; json += "\"";
  json += ",\"name\":\"" DEVICE_MODEL "\"";
  json += ",\"fw\":\"" FW_VERSION "\"";
  json += ",\"chip\":\""; json += ESP.getChipModel(); json += "\"";
  json += ",\"mac\":\""; json += mac; json += "\"";
  json += ",\"mn\":"; json += (g_runtimeMining ? 1 : 0);
  json += ",\"tg\":"; json += (telegram_enabled() ? 1 : 0);
  json += ",\"pc\":"; json += (stratum_connected() ? 1 : 0);
  json += ",\"pd\":"; json += String(s.difficulty, 6);
  json += ",\"rj\":"; json += s.rejects;
  json += ",\"bl\":"; json += s.blocks;
  json += ",\"hp\":"; json += (unsigned)ESP.getFreeHeap();
  json += ",\"t\":"; json += String((double)s.temperature, 1); json += "}";
  return json;
}

static void http_handle_stats32() {
  s_httpServer.send(200, "application/json", http_stats_json32());
}

static void http_handle_cmd32() {
  String c = s_httpServer.hasArg("c") ? s_httpServer.arg("c") : "";
  if (!c.length()) {
    s_httpServer.send(400, "text/plain", "komut yok: /cmd?c=stats");
    return;
  }
  AppCommandResult r = app_command(c.c_str());
  if (r == APP_CMD_STATS) {
    s_httpServer.send(200, "application/json", http_stats_json32());
  } else if (r == APP_CMD_OK) {
    char ack[240];
    snprintf(ack, sizeof(ack), "OK ssid=%s pool=%s:%u addr=%s\n", g_config.wifiSsid,
             g_config.poolHost, g_config.poolPort, g_config.btcAddress);
    s_httpServer.send(200, "text/plain", ack);
  } else if (r == APP_CMD_REBOOT) {
    s_httpServer.send(200, "text/plain", "OK, yeniden başlatılıyor\n");
  } else {
    s_httpServer.send(404, "text/plain",
                      "bilinmeyen komut. Komutlar: stats, start, stop, reboot, reset, "
                      "wifi <ssid>|<sifre>, pool <host>|<port>, addr <btc_adresi>, pass <havuz_sifresi>\n");
  }
}

static void http_handle_root32() {
  AppSnapshot s = app_snapshot();
  String html = "<!doctype html><html><head><meta charset=utf-8><title>NerdMiner-C3</title></head><body>";
  html += "<h1>NerdMiner-C3</h1><pre>";
  html += "Durum: "; html += miner_state() == 2 ? "Madencilik yapıyor (havuzda)" : (miner_state() == 1 ? "Bağlanıyor" : "Yapılandırma bekliyor");
  html += "\nCip: "; html += ESP.getChipModel();
  html += "\nHashrate: "; html += String(s_httpHashrateKh, 1); html += " kH/s";
  html += "\nToplam hash: "; html += (unsigned long long)s.hashes;
  html += "\nPay: "; html += s.shares; html += " / Kabul: "; html += s.valids; html += " / Red: "; html += s.rejects;
  html += "\nEn iyi zorluk: "; html += String(s.bestDiff, 6);
  html += "\nHavuz: "; html += g_config.poolHost; html += ":"; html += g_config.poolPort;
  html += "\nCüzdan: "; html += g_config.btcAddress;
  html += "\nWiFi: "; html += g_config.wifiSsid; html += "  IP: "; html += s.ip;
  html += "\nÇalışma süresi (sn): "; html += s.uptimeSec;
  html += "\n</pre><p><a href=\"/stats\">JSON istatistik (/stats)</a> · <a href=\"/update\">Firmware Güncelle (OTA)</a></p></body></html>";
  s_httpServer.send(200, "text/html", html);
}


// ---------------------------------------------------------------------------
// HTTP OTA: GET /update formu, POST /update firmware yükleme (ESP32 / ESP32-C3)
// ---------------------------------------------------------------------------
static void http_handle_update_page32() {
  String html = "<!doctype html><html><head><meta charset=utf-8><title>NerdMiner-C3 OTA</title></head><body>";
  html += "<h1>Firmware Güncelleme (OTA)</h1>";
  html += "<p>Yeni firmware <b>.bin</b> dosyasını seçip yükleyin. Yükleme bitince cihaz yeniden başlar.</p>";
  html += "<form method=\"POST\" action=\"/update\" enctype=\"multipart/form-data\">";
  html += "<input type=\"file\" name=\"update\" accept=\".bin\" required><br><br>";
  html += "<input type=\"submit\" value=\"Yükle ve Güncelle\"></form>";
  html += "<p><a href=\"/\">Durum sayfası</a></p></body></html>";
  s_httpServer.send(200, "text/html; charset=utf-8", html);
}

static void http_handle_update_done32() {
  if (Update.hasError()) {
    s_httpServer.send(500, "text/plain; charset=utf-8", "OTA hatasi!");
    Serial.println("[ota] HTTP yukleme hatasi");
  } else {
    s_httpServer.send(200, "text/html; charset=utf-8",
                      "<meta charset=utf-8><h2>OTA tamamlandi! Cihaz yeniden baslatiliyor...</h2>");
    Serial.println("[ota] HTTP yukleme tamamlandi, yeniden baslatiliyor");
    app_request_reboot();
  }
}

static void http_handle_update_upload32() {
  HTTPUpload &up = s_httpServer.upload();
  if (up.status == UPLOAD_FILE_START) {
    Serial.printf("[ota] yukleme basladi: %s\n", up.filename.c_str());
    // Varsayilan istemci okuma zaman asimi 3 sn; flash yazarken dolmasin.
    s_httpServer.client().setTimeout(30000);
    if (!Update.begin(UPDATE_SIZE_UNKNOWN)) {
      Update.printError(Serial);
    }
  } else if (up.status == UPLOAD_FILE_WRITE) {
    if (Update.write(up.buf, up.currentSize) != up.currentSize) {
      Update.printError(Serial);
    }
  } else if (up.status == UPLOAD_FILE_END) {
    if (Update.end(true)) {
      Serial.printf("[ota] yuklendi: %u bayt\n", (unsigned)up.totalSize);
    } else {
      Update.printError(Serial);
    }
  } else if (up.status == UPLOAD_FILE_ABORTED) {
    Update.end();
    Serial.println("[ota] iptal edildi");
  }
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

static uint32_t s_advIp = 0;

static uint32_t current_adv_ip() {
  if (WiFi.status() != WL_CONNECTED)
    return 0;
  IPAddress ip = WiFi.localIP();
  return ((uint32_t)ip[0] << 24) | ((uint32_t)ip[1] << 16) | ((uint32_t)ip[2] << 8) |
         (uint32_t)ip[3];
}

static void set_adv_flags(uint8_t flags, uint32_t ip) {
  // Reklam verisi (manufacturer data, company id 0xFFFF):
  //   'N','M', protokol=3, bayraklar, IP(4 bayt), fw major, minor, patch, model kodu
  // model kodu: 1=ESP32, 2=ESP32-C3, 3=ESP8266
  uint8_t fwMajor = 0, fwMinor = 0, fwPatch = 0;
  sscanf(FW_VERSION, "%hhu.%hhu.%hhu", &fwMajor, &fwMinor, &fwPatch);

  std::string md;
  md.push_back((char)0xFF); // test company id
  md.push_back((char)0xFF);
  md.push_back('N');
  md.push_back('M');
  md.push_back((char)3); // protokol sürümü
  md.push_back((char)flags);
  md.push_back((char)((ip >> 24) & 0xFF));
  md.push_back((char)((ip >> 16) & 0xFF));
  md.push_back((char)((ip >> 8) & 0xFF));
  md.push_back((char)(ip & 0xFF));
  md.push_back((char)fwMajor);
  md.push_back((char)fwMinor);
  md.push_back((char)fwPatch);
  md.push_back((char)DEVICE_MODEL_CODE);
  s_adv->setManufacturerData(md);
}

static void adv_refresh() {
  if (!s_adv)
    return;
  uint8_t flags = current_adv_flags();
  uint32_t ip = current_adv_ip();
  if (flags == s_advFlags && ip == s_advIp)
    return;
  s_advFlags = flags;
  s_advIp = ip;
  set_adv_flags(flags, ip);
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

// HTTP takip: BLE'ye ek olarak yerel ağdan /stats + /cmd.
// Hashrate, BLE görevindekiyle aynı mantıkla burada da hesaplanır.
void http_tick() {
  uint32_t now = millis();
  if (now - s_httpLastMs >= 500) {
    AppSnapshot s = app_snapshot();
    double dt = (now - s_httpLastMs) / 1000.0;
    s_httpHashrateKh = ((double)(s.hashes - s_httpLastHashes) / 1000.0) / dt;
    s_httpLastHashes = s.hashes;
    s_httpLastMs = now;
  }
  if (!s_httpStarted && WiFi.status() == WL_CONNECTED) {
    s_httpServer.begin();
    s_httpStarted = true;
    Serial.printf("[http] takip: http://%s/stats\n", WiFi.localIP().toString().c_str());
  }
  if (s_httpStarted)
    s_httpServer.handleClient();
}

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
  // NOT: 128-bit NUS servis UUID'si reklam paketine eklenmez; reklam 31 bayt
  // ile sinirlidir ve IP + firmware surumu sigmaz. Uygulama servisi baglandiktan
  // sonra GATT kesfiyle bulur (ad "NerdMiner" oneki ile filtrelenir).
  adv->setName(BLE_DEVICE_NAME);
  adv->setScanResponse(true);
  adv->setMinPreferred(0x06);
  s_adv = adv;
  s_advFlags = current_adv_flags();
  s_advIp = current_adv_ip();
  set_adv_flags(s_advFlags, s_advIp);
  adv->start();

  // HTTP takip (uygulama/BLE'ye alternatif yerel ağ yolu)
  // ÖNEMLİ: WebServer.begin() WiFi/lwIP hazır olmadan çağrılırsa
  // "tcpip_send_msg_wait_sem (Invalid mbox)" assert ile döngüye girer.
  // Bu yüzden begin() http_tick içinde, WiFi bağlanınca yapılır.
  s_httpServer.on("/", HTTP_GET, http_handle_root32);
  s_httpServer.on("/stats", HTTP_GET, http_handle_stats32);
  s_httpServer.on("/cmd", HTTP_GET, http_handle_cmd32);
  s_httpServer.on("/update", HTTP_GET, http_handle_update_page32);
  s_httpServer.on("/update", HTTP_POST, http_handle_update_done32, http_handle_update_upload32);
  s_httpStarted = false;
  s_httpLastHashes = 0;
  s_httpLastMs = millis();

  xTaskCreate(ble_task, "ble", 4096, nullptr, 1, &s_task);
  Serial.println("[ble] NUS reklamı başladı: " BLE_DEVICE_NAME);
}

#endif // ESP8266
