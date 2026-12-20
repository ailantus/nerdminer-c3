#include "stratum.h"

#include <Arduino.h>
#include <ArduinoJson.h>
#include "wifi_compat.h"
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#if defined(ESP8266)
#include "rtos_compat.h"
#else
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/semphr.h>
#endif

#include "sha256.h"

// ---------------------------------------------------------------------------
// Paylaşılan durum
// ---------------------------------------------------------------------------

static WiFiClient s_client;
static SemaphoreHandle_t s_jobMux = nullptr;
static QueueHandle_t s_shareQ = nullptr;

static MiningJob s_job;
static uint32_t s_jobSeq = 0;

static char s_en1[33];
static int s_en2Size = 4;
static uint32_t s_en2Counter = 0;

static bool s_subscribed = false;
static bool s_authorized = false;
static volatile bool s_linkUp = false;
static uint32_t s_subId = 0;
static uint32_t s_authId = 0;
static uint32_t s_msgId = 10;
static uint32_t s_lastRxMs = 0;
static uint32_t s_nextConnectMs = 0;

static portMUX_TYPE s_diffMux = portMUX_INITIALIZER_UNLOCKED;
static double s_difficulty = 1.0;

static volatile uint32_t s_shares = 0;
static volatile uint32_t s_accepts = 0;
static volatile uint32_t s_rejects = 0;
static volatile uint32_t s_blocks = 0;

struct PendingShare {
  uint32_t id;
  bool block;
};
static PendingShare s_pending[8];
static int s_pendingCount = 0;

static DynamicJsonDocument s_doc(8192);
static char s_lineBuf[2048];
static size_t s_lineLen = 0;

static void sendf(const char *fmt, ...) {
  if (!s_client.connected())
    return;
  char buf[1536];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(buf, sizeof(buf), fmt, ap);
  va_end(ap);
  if (n > 0)
    s_client.write((const uint8_t *)buf, (size_t)n);
}

static void append_str(char *dst, size_t cap, const char *src) {
  size_t l = strlen(dst);
  if (l >= cap - 1 || !src)
    return;
  strncat(dst, src, cap - 1 - l);
}

// ---------------------------------------------------------------------------
// Erişimciler
// ---------------------------------------------------------------------------

bool stratum_get_job(MiningJob *out) {
  if (!s_jobMux || !out || !s_linkUp)
    return false;
  xSemaphoreTake(s_jobMux, portMAX_DELAY);
  bool ok = s_job.valid;
  if (ok)
    *out = s_job;
  xSemaphoreGive(s_jobMux);
  return ok;
}

uint32_t stratum_job_seq() {
  if (!s_jobMux)
    return 0;
  xSemaphoreTake(s_jobMux, portMAX_DELAY);
  uint32_t v = s_jobSeq;
  xSemaphoreGive(s_jobMux);
  return v;
}

bool stratum_queue_share(const ShareResult &s) {
  if (!s_shareQ)
    return false;
  return xQueueSend(s_shareQ, &s, 0) == pdTRUE;
}

double stratum_difficulty() {
  portENTER_CRITICAL(&s_diffMux);
  double d = s_difficulty;
  portEXIT_CRITICAL(&s_diffMux);
  return d;
}

bool stratum_connected() { return s_linkUp; }
uint32_t stratum_shares_submitted() { return s_shares; }
uint32_t stratum_shares_accepted() { return s_accepts; }
uint32_t stratum_shares_rejected() { return s_rejects; }
uint32_t stratum_blocks() { return s_blocks; }

// ---------------------------------------------------------------------------
// WiFi
// ---------------------------------------------------------------------------

#if !defined(ESP8266)
static bool s_wifiEventReg = false;
#endif
static volatile bool s_wifiAttempt = false;
static volatile uint32_t s_wifiBeginMs = 0;

#if !defined(ESP8266)
static void wifi_event(WiFiEvent_t event, arduino_event_info_t info) {
  switch (event) {
    case ARDUINO_EVENT_WIFI_STA_CONNECTED:
      Serial.println("[wifi] AP'ye bağlandı (associasyon tamam)");
      break;
    case ARDUINO_EVENT_WIFI_STA_DISCONNECTED:
      // Deneme sona erdi: yeni bir begin'ye izin ver.
      s_wifiAttempt = false;
      Serial.printf("[wifi] bağlantı kesildi: reason=%d status=%d\n",
                    info.wifi_sta_disconnected.reason, (int)WiFi.status());
      break;
    case ARDUINO_EVENT_WIFI_STA_GOT_IP:
      s_wifiAttempt = false;
      Serial.printf("[wifi] IP alındı: %s\n", WiFi.localIP().toString().c_str());
      break;
    default:
      break;
  }
}
#endif // !ESP8266

static void wifi_ensure() {
#if defined(ESP8266)
  // ESP8266'da olay dinleyicisi imzası farklı olduğundan durum değişimini
  // buradan günlüğe yazıyoruz.
  static uint32_t s_lastSt = 0xFFFFFFFFu;
  uint32_t st = (uint32_t)WiFi.status();
  if (st != s_lastSt) {
    if (st == (uint32_t)WL_CONNECTED) {
      s_wifiAttempt = false;
      Serial.printf("[wifi] IP alındı: %s\n", WiFi.localIP().toString().c_str());
    } else if (s_lastSt == (uint32_t)WL_CONNECTED) {
      s_wifiAttempt = false;
      Serial.printf("[wifi] bağlantı kesildi: status=%d\n", (int)st);
    }
    s_lastSt = st;
  }
#endif

  if (WiFi.status() == WL_CONNECTED)
    return;
  if (!g_config.wifiSsid[0])
    return;

#if !defined(ESP8266)
  if (!s_wifiEventReg) {
    s_wifiEventReg = true;
    WiFi.onEvent(wifi_event);
  }
#endif

  uint32_t now = millis();
  // Devam eden bir deneme varsa onu bölme (WiFi.begin() çağrısı "sta is
  // connecting" hatası veriyor ve el sıkışmayı iptal ediyor).
  if (s_wifiAttempt && now - s_wifiBeginMs < 45000)
    return;
  if (now - s_wifiBeginMs < 4000)
    return;
  s_wifiAttempt = true;
  s_wifiBeginMs = now;

  WiFi.mode(WIFI_STA);
  // BLE ile birlikte çalışırken WiFi modem sleep zorunludur (ESP32-C3 coex).
  WiFi.setSleep(true);
  WiFi.begin(g_config.wifiSsid, g_config.wifiPass);
  Serial.printf("[wifi] '%s' ağına bağlanılıyor... (status=%d)\n", g_config.wifiSsid,
                (int)WiFi.status());
}

// ---------------------------------------------------------------------------
// Havuz bağlantısı
// ---------------------------------------------------------------------------

static void invalidate_job() {
  if (!s_jobMux)
    return;
  xSemaphoreTake(s_jobMux, portMAX_DELAY);
  s_job.valid = false;
  s_jobSeq++;
  xSemaphoreGive(s_jobMux);
}

static bool pool_connect() {
  if (WiFi.status() != WL_CONNECTED)
    return false;
  if (!g_config.btcAddress[0])
    return false;
  if (millis() < s_nextConnectMs)
    return false;

  Serial.printf("[pool] %s:%u bağlanılıyor...\n", g_config.poolHost, g_config.poolPort);
#if defined(ESP8266)
  s_client.setTimeout(5000);  // ESP8266'da milisaniye
  if (!s_client.connect(g_config.poolHost, g_config.poolPort)) {
#else
  s_client.setTimeout(30);
  if (!s_client.connect(g_config.poolHost, g_config.poolPort, 8000)) {
#endif
    Serial.println("[pool] TCP bağlantısı kurulamadı");
    s_nextConnectMs = millis() + 5000;
    return false;
  }
  s_client.setNoDelay(true);

  s_subscribed = false;
  s_authorized = false;
  s_linkUp = false;
  s_en1[0] = 0;
  s_en2Size = 4;
  s_pendingCount = 0;
  invalidate_job();
  s_lastRxMs = millis();
  s_nextConnectMs = 0;

  s_subId = s_msgId++;
  sendf("{\"id\":%u,\"method\":\"mining.subscribe\",\"params\":[\"%s/%s\"]}\n",
        (unsigned)s_subId, BLE_DEVICE_NAME, FW_VERSION);
  return true;
}

// ---------------------------------------------------------------------------
// Havuz mesajları
// ---------------------------------------------------------------------------

static void handle_notify(JsonArray p) {
  if (p.size() < 8 || !s_en1[0])
    return;

  const char *jobId = p[0] | "";
  const char *prevhash = p[1] | "";
  const char *coinb1 = p[2] | "";
  const char *coinb2 = p[3] | "";
  JsonArray branches = p[4].as<JsonArray>();
  const char *version = p[5] | "";
  const char *nbits = p[6] | "";
  const char *ntime = p[7] | "";

  if (!jobId[0] || !prevhash[0] || !coinb1[0] || !version[0] || !nbits[0] || !ntime[0])
    return;

  s_en2Counter++;
  char en2[18];
  int width = s_en2Size * 2;
  if (width > 16)
    width = 16;
  snprintf(en2, sizeof(en2), "%0*x", width, (unsigned)s_en2Counter);

  static char cbHex[2048];
  cbHex[0] = 0;
  append_str(cbHex, sizeof(cbHex), coinb1);
  append_str(cbHex, sizeof(cbHex), s_en1);
  append_str(cbHex, sizeof(cbHex), en2);
  append_str(cbHex, sizeof(cbHex), coinb2);

  static uint8_t cbBin[1024];
  size_t cbLen = hex_to_bytes(cbHex, cbBin, sizeof(cbBin));
  if (!cbLen)
    return;

  uint8_t h1[32];
  uint8_t merkle[32];
  sha256_hash(cbBin, cbLen, h1);
  sha256_hash(h1, 32, merkle);

  for (JsonVariant br : branches) {
    const char *bh = br.as<const char *>();
    uint8_t bb[32];
    if (!bh || hex_to_bytes(bh, bb, 32) != 32)
      continue;
    uint8_t both[64];
    memcpy(both, merkle, 32);
    memcpy(both + 32, bb, 32);
    sha256_hash(both, 64, h1);
    sha256_hash(h1, 32, merkle);
  }

  uint8_t prev[32];
  if (hex_to_bytes(prevhash, prev, 32) != 32)
    return;
  // Stratum prevhash'i 4 byte'lık kelimeler halinde gelir; header için her
  // kelimenin byte sırası çevrilir (NerdMiner/ESP-Miner ile aynı).
  for (int i = 0; i < 32; i += 4) {
    uint8_t t = prev[i];
    prev[i] = prev[i + 3];
    prev[i + 3] = t;
    t = prev[i + 1];
    prev[i + 1] = prev[i + 2];
    prev[i + 2] = t;
  }

  MiningJob j;
  memset(&j, 0, sizeof(j));
  j.valid = true;
  strncpy(j.job_id, jobId, sizeof(j.job_id) - 1);
  j.version = strtoul(version, nullptr, 16);
  memcpy(j.prevhash, prev, 32);
  j.ntime = strtoul(ntime, nullptr, 16);
  j.nbits = strtoul(nbits, nullptr, 16);
  memcpy(j.merkle, merkle, 32);
  target_from_nbits(j.nbits, j.block_target);
  strncpy(j.extranonce2, en2, sizeof(j.extranonce2) - 1);

  xSemaphoreTake(s_jobMux, portMAX_DELAY);
  s_job = j;
  s_job.seq = ++s_jobSeq;
  xSemaphoreGive(s_jobMux);

  app_template();
  Serial.printf("[pool] yeni iş %s (zorluk %.4f)\n", j.job_id, stratum_difficulty());
}

static void handle_result(uint32_t id, JsonVariant result, JsonVariant error) {
  int idx = -1;
  for (int i = 0; i < s_pendingCount; i++) {
    if (s_pending[i].id == id) {
      idx = i;
      break;
    }
  }
  if (idx < 0)
    return;

  bool block = s_pending[idx].block;
  s_pending[idx] = s_pending[--s_pendingCount];

  if (result.as<bool>()) {
    s_accepts++;
    if (block) {
      s_blocks++;
      Serial.println("[pool] *** BLOK ADAYI KABUL EDİLDİ ***");
    } else {
      Serial.println("[pool] pay kabul edildi");
    }
    app_share_result(true, block);
  } else {
    s_rejects++;
    const char *msg = "reddedildi";
    if (error.is<JsonArray>())
      msg = error[1].as<const char *>() ?: msg;
    Serial.printf("[pool] pay reddedildi: %s\n", msg);
    app_share_result(false, false);
  }
}

static void handle_line(const char *line) {
  DeserializationError err = deserializeJson(s_doc, line);
  if (err) {
    Serial.printf("[pool] JSON hatası: %s\n", err.c_str());
    return;
  }

  JsonVariant method = s_doc["method"];
  if (method.is<const char *>()) {
    const char *m = method.as<const char *>();
    JsonArray params = s_doc["params"].as<JsonArray>();

    if (!strcmp(m, "mining.notify")) {
      handle_notify(params);
    } else if (!strcmp(m, "mining.set_difficulty")) {
      double d = params[0] | 1.0;
      if (!(d > 0.0))
        d = 1.0;
      portENTER_CRITICAL(&s_diffMux);
      s_difficulty = d;
      portEXIT_CRITICAL(&s_diffMux);
      app_set_difficulty(d);
      Serial.printf("[pool] zorluk: %.6f\n", d);
    } else if (!strcmp(m, "mining.set_extranonce")) {
      const char *e1 = params[0] | "";
      int sz = params[1] | s_en2Size;
      strncpy(s_en1, e1, sizeof(s_en1) - 1);
      s_en1[sizeof(s_en1) - 1] = 0;
      if (sz >= 1 && sz <= 8)
        s_en2Size = sz;
      invalidate_job();
      Serial.println("[pool] extranonce güncellendi, yeni iş bekleniyor");
    } else if (!strcmp(m, "mining.ping")) {
      sendf("{\"id\":null,\"method\":\"mining.pong\",\"params\":[]}\n");
    }
    return;
  }

  if (s_doc["id"].isNull())
    return;

  uint32_t id = s_doc["id"].as<uint32_t>();
  JsonVariant result = s_doc["result"];
  JsonVariant error = s_doc["error"];

  if (id == s_subId) {
    if (result.is<JsonArray>()) {
      JsonArray a = result.as<JsonArray>();
      const char *e1 = a[1] | "";
      int sz = a[2] | 4;
      strncpy(s_en1, e1, sizeof(s_en1) - 1);
      s_en1[sizeof(s_en1) - 1] = 0;
      s_en2Size = (sz >= 1 && sz <= 8) ? sz : 4;
      s_subscribed = true;
      Serial.printf("[pool] abone olundu, extranonce1=%s, en2=%d\n", s_en1, s_en2Size);

      s_authId = s_msgId++;
      sendf("{\"id\":%u,\"method\":\"mining.authorize\",\"params\":[\"%s\",\"%s\"]}\n",
            (unsigned)s_authId, g_config.btcAddress, g_config.poolPass);
      sendf("{\"id\":%u,\"method\":\"mining.suggest_difficulty\",\"params\":[0.001]}\n",
            (unsigned)s_msgId++);
    }
  } else if (id == s_authId) {
    s_authorized = result.as<bool>();
    s_linkUp = s_authorized;
    Serial.printf("[pool] yetkilendirme: %s\n", s_authorized ? "OK" : "RED");
    if (!s_authorized) {
      const char *msg = "yetkilendirme başarısız";
      if (error.is<JsonArray>())
        msg = error[1].as<const char *>() ?: msg;
      Serial.printf("[pool] %s\n", msg);
    }
  } else {
    handle_result(id, result, error);
  }
}

static void pool_poll() {
  bool gotData = false;
  while (s_client.available()) {
    int c = s_client.read();
    if (c < 0)
      break;
    gotData = true;
    if (c == '\n') {
      s_lineBuf[s_lineLen] = 0;
      if (s_lineLen)
        handle_line(s_lineBuf);
      s_lineLen = 0;
    } else if (c != '\r') {
      if (s_lineLen < sizeof(s_lineBuf) - 1)
        s_lineBuf[s_lineLen++] = (char)c;
      else
        s_lineLen = 0;
    }
  }
  if (gotData)
    s_lastRxMs = millis();
}

static void submit_share(const ShareResult &s) {
  uint32_t id = s_msgId++;
  // nonce, havuzun beklediği gibi sayısal değerin big-endian hex'i olarak
  // gönderilir (header içinde little-endian durur).
  sendf("{\"id\":%u,\"method\":\"mining.submit\",\"params\":[\"%s\",\"%s\",\"%s\",\"%08x\",\"%08x\"]}\n",
        (unsigned)id, g_config.btcAddress, s.job_id, s.extranonce2, (unsigned)s.ntime,
        (unsigned)s.nonce);
  if (s_pendingCount < (int)(sizeof(s_pending) / sizeof(s_pending[0]))) {
    s_pending[s_pendingCount].id = id;
    s_pending[s_pendingCount].block = s.block;
    s_pendingCount++;
  }
  s_shares++;
  app_share_submitted();
  Serial.printf("[pool] pay gönderildi: nonce=%08x diff=%.6f%s\n", (unsigned)s.nonce,
                s.difficulty, s.block ? " (BLOK!)" : "");
}

static void drain_shares() {
  ShareResult sr;
  while (s_shareQ && xQueueReceive(s_shareQ, &sr, 0) == pdTRUE)
    submit_share(sr);
}

// ---------------------------------------------------------------------------
// Görev
// ---------------------------------------------------------------------------

static void stratum_step() {
  wifi_ensure();

  bool wifiUp = (WiFi.status() == WL_CONNECTED);
  if (!wifiUp) {
    if (s_client.connected())
      s_client.stop();
    s_linkUp = false;
    s_authorized = false;
  } else {
    if (!s_client.connected()) {
      s_linkUp = false;
      s_authorized = false;
      pool_connect();
    }
    if (s_client.connected()) {
      pool_poll();
      drain_shares();
      if (millis() - s_lastRxMs > 180000) {
        Serial.println("[pool] 3 dakika veri yok, bağlantı yenileniyor");
        s_client.stop();
        s_linkUp = false;
        s_authorized = false;
        s_nextConnectMs = millis() + 2000;
      }
    }
  }
}

#if defined(ESP8266)
void stratum_tick() { stratum_step(); }
#else
static void stratum_task(void *) {
  for (;;) {
    stratum_step();
    vTaskDelay(pdMS_TO_TICKS(10));
  }
}
#endif

void stratum_start() {
  s_jobMux = xSemaphoreCreateMutex();
  s_shareQ = xQueueCreate(8, sizeof(ShareResult));
#if !defined(ESP8266)
  xTaskCreate(stratum_task, "stratum", 6144, nullptr, 2, nullptr);
#endif
}
