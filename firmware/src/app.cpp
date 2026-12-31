#include "app.h"

#include "telegram.h"
#include "wifi_compat.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#if defined(ESP8266)
#include <EEPROM.h>
#include "rtos_compat.h"
#else
#include <Preferences.h>
#include <esp_partition.h>
#include <nvs.h>
#include <nvs_flash.h>
#endif

Config g_config;
volatile bool g_runtimeMining = false;
volatile bool g_rebootRequest = false;

static portMUX_TYPE s_mux = portMUX_INITIALIZER_UNLOCKED;
static uint64_t s_hashes = 0;
static double s_bestDiff = 0.0;
static uint32_t s_shares = 0;
static uint32_t s_valids = 0;
static uint32_t s_rejects = 0;
static uint32_t s_templates = 0;
static uint32_t s_blocks = 0;
static double s_difficulty = 1.0;
static uint32_t s_bootMs = 0;

static void copy_str(char *dst, size_t cap, const char *src) {
  if (!cap)
    return;
  if (!src)
    src = "";
  strncpy(dst, src, cap - 1);
  dst[cap - 1] = 0;
}

void config_defaults() {
  memset(&g_config, 0, sizeof(g_config));
  copy_str(g_config.poolHost, sizeof(g_config.poolHost), "bch.solo.mineshop.eu");
  g_config.poolPort = 3333;
  copy_str(g_config.poolPass, sizeof(g_config.poolPass), "x");
  copy_str(g_config.btcAddress, sizeof(g_config.btcAddress),
           "bitcoincash:qp7ldgzv5j0arax4whfvsx6v54n3v4cunq0y490tqj");
  copy_str(g_config.wifiSsid, sizeof(g_config.wifiSsid), "ONAT");
  // WiFi şifresi bilinçli olarak gömülmedi (depo herkese açık); BLE/seri ile bir kez girilir.
  g_config.miningEnabled = true;
  g_runtimeMining = true;
}

#if !defined(ESP8266)
#define CFG_PART "cfg"

// "cfg" bölümü varsa onu kullan; yoksa varsayılan NVS'ye düş.
static const char *cfg_partition() {
  static const char *part = nullptr;
  static bool resolved = false;
  if (!resolved) {
    resolved = true;
    part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_NVS,
                                   CFG_PART)
               ? CFG_PART
               : nullptr;
  }
  return part;
}

static void nvs_report(const char *where) {
  const char *part = cfg_partition();
  esp_err_t e = part ? nvs_flash_init_partition(part) : nvs_flash_init();
  if (e != ESP_OK)
    Serial.printf("[cfg] nvs init(%s, %s)=%d (%s)\n", where, part ? part : "default", (int)e,
                  esp_err_to_name(e));
}
#endif // !ESP8266

#if defined(ESP8266)

// ESP8266'da Preferences/NVS yok; yapılandırma EEPROM'a (flash) ham yapı
// olarak + sihirli sayı ve CRC ile yazılır.
#define CFG_MAGIC 0x4E434D31u  // "NCM1"
#define CFG_EEPROM_SIZE 512

static uint32_t crc_of(const void *data, size_t len) {
  const uint8_t *p = reinterpret_cast<const uint8_t *>(data);
  uint32_t h = 2166136261u;  // FNV-1a
  for (size_t i = 0; i < len; i++) {
    h ^= p[i];
    h *= 16777619u;
  }
  return h;
}

static uint32_t cfg_crc(const Config &c) { return crc_of(&c, sizeof(Config)); }

// Eski (v1.3.0 ve öncesi) Config yapısı: EEPROM'daki kayıtlı ayarları
// yeni yapıya taşıyabilmek için (alanlar aynı sırada, sona Telegram eklendi).
struct ConfigV1 {
  char wifiSsid[33];
  char wifiPass[65];
  char poolHost[64];
  uint16_t poolPort;
  char btcAddress[96];
  char poolPass[32];
  bool miningEnabled;
};

void config_load() {
  config_defaults();
  EEPROM.begin(CFG_EEPROM_SIZE);
  uint32_t magic = 0, crc = 0;
  EEPROM.get(0, magic);
  EEPROM.get(4, crc);
  if (magic == CFG_MAGIC) {
    Config c;
    EEPROM.get(8, c);
    if (crc == cfg_crc(c)) {
      g_config = c;
      Serial.println("[cfg] EEPROM'dan yüklendi");
    } else {
      ConfigV1 old;
      EEPROM.get(8, old);
      if (crc == crc_of(&old, sizeof(old))) {
        memset(&c, 0, sizeof(c));
        memcpy(&c, &old, sizeof(old));
        g_config = c;
        Serial.println("[cfg] EEPROM (eski sürüm) yüklendi, yeni yapıya taşındı");
      } else {
        Serial.println("[cfg] EEPROM CRC hatası, varsayılanlar kullanılıyor");
      }
    }
  } else {
    Serial.println("[cfg] EEPROM'da kayıt yok, varsayılanlar kullanılıyor");
  }
  EEPROM.end();
  g_runtimeMining = g_config.miningEnabled;
  s_bootMs = millis();
  Serial.printf("[cfg] yüklendi: ssid='%s' pool=%s:%u addr='%s' mining=%d\n",
                g_config.wifiSsid, g_config.poolHost, g_config.poolPort,
                g_config.btcAddress, g_config.miningEnabled ? 1 : 0);
}

void config_save() {
  EEPROM.begin(CFG_EEPROM_SIZE);
  EEPROM.put(0, (uint32_t)CFG_MAGIC);
  EEPROM.put(4, cfg_crc(g_config));
  EEPROM.put(8, g_config);
  bool ok = EEPROM.commit();
  EEPROM.end();
  if (!ok) {
    Serial.println("[cfg] EEPROM yazma hatası!");
    return;
  }
  Serial.printf("[cfg] kaydedildi: ssid='%s' pool=%s:%u addr='%s'\n", g_config.wifiSsid,
                g_config.poolHost, g_config.poolPort, g_config.btcAddress);
}

#else // ESP32 / ESP32-C3

void config_load() {
  config_defaults();
  nvs_report("load");
  Preferences p;
  if (!p.begin("btclot", true, cfg_partition()))
    return;
  copy_str(g_config.wifiSsid, sizeof(g_config.wifiSsid), p.getString("ssid", "").c_str());
  copy_str(g_config.wifiPass, sizeof(g_config.wifiPass), p.getString("wifipass", "").c_str());
  copy_str(g_config.poolHost, sizeof(g_config.poolHost),
           p.getString("poolhost", g_config.poolHost).c_str());
  g_config.poolPort = p.getUShort("poolport", g_config.poolPort);
  copy_str(g_config.btcAddress, sizeof(g_config.btcAddress),
           p.getString("addr", "").c_str());
  copy_str(g_config.poolPass, sizeof(g_config.poolPass),
           p.getString("poolpass", g_config.poolPass).c_str());
  g_config.miningEnabled = p.getBool("mining", true);
  copy_str(g_config.tgToken, sizeof(g_config.tgToken), p.getString("tgtoken", "").c_str());
  copy_str(g_config.tgChatId, sizeof(g_config.tgChatId), p.getString("tgchat", "").c_str());
  g_config.tgIntervalMin = p.getUShort("tgmin", 0);
  p.end();
  g_runtimeMining = g_config.miningEnabled;
  s_bootMs = millis();
  Serial.printf("[cfg] yüklendi: ssid='%s' pool=%s:%u addr='%s' mining=%d\n",
                g_config.wifiSsid, g_config.poolHost, g_config.poolPort,
                g_config.btcAddress, g_config.miningEnabled ? 1 : 0);
}

void config_save() {
  Preferences p;
  if (!p.begin("btclot", false, cfg_partition())) {
    Serial.println("[cfg] NVS açılamadı!");
    return;
  }
  size_t r1 = p.putString("ssid", g_config.wifiSsid);
  size_t r2 = p.putString("wifipass", g_config.wifiPass);
  size_t r3 = p.putString("poolhost", g_config.poolHost);
  size_t r4 = p.putUShort("poolport", g_config.poolPort);
  size_t r5 = p.putString("addr", g_config.btcAddress);
  size_t r6 = p.putString("poolpass", g_config.poolPass);
  size_t r7 = p.putBool("mining", g_config.miningEnabled);
  size_t r8 = p.putString("tgtoken", g_config.tgToken);
  size_t r9 = p.putString("tgchat", g_config.tgChatId);
  size_t r10 = p.putUShort("tgmin", g_config.tgIntervalMin);
  p.end();

  bool ok = true;
  if (g_config.wifiSsid[0] && !r1) ok = false;
  if (g_config.wifiPass[0] && !r2) ok = false;
  if (g_config.poolHost[0] && !r3) ok = false;
  if (!r4) ok = false;
  if (g_config.btcAddress[0] && !r5) ok = false;
  if (g_config.poolPass[0] && !r6) ok = false;
  if (!r7) ok = false;
  if (g_config.tgToken[0] && !r8) ok = false;
  if (g_config.tgChatId[0] && !r9) ok = false;
  if (!r10) ok = false;

  if (!ok) {
    Serial.printf("[cfg] NVS yazma hatası! (ssid=%u pass=%u pool=%u port=%u addr=%u ppass=%u mining=%u)\n",
                  (unsigned)r1, (unsigned)r2, (unsigned)r3, (unsigned)r4, (unsigned)r5,
                  (unsigned)r6, (unsigned)r7);
    return;
  }
  Serial.printf("[cfg] kaydedildi: ssid='%s' pool=%s:%u addr='%s'\n", g_config.wifiSsid,
                g_config.poolHost, g_config.poolPort, g_config.btcAddress);
}

#endif // ESP8266 / ESP32

void app_request_reboot() { g_rebootRequest = true; }

void app_add_hashes(uint32_t n) {
  portENTER_CRITICAL(&s_mux);
  s_hashes += n;
  portEXIT_CRITICAL(&s_mux);
}

void app_set_best(double d) {
  portENTER_CRITICAL(&s_mux);
  if (d > s_bestDiff)
    s_bestDiff = d;
  portEXIT_CRITICAL(&s_mux);
}

void app_template() {
  portENTER_CRITICAL(&s_mux);
  s_templates++;
  portEXIT_CRITICAL(&s_mux);
}

void app_share_submitted() {
  portENTER_CRITICAL(&s_mux);
  s_shares++;
  portEXIT_CRITICAL(&s_mux);
}

void app_share_result(bool accepted, bool block) {
  portENTER_CRITICAL(&s_mux);
  if (accepted) {
    s_valids++;
    if (block)
      s_blocks++;
  } else {
    s_rejects++;
  }
  portEXIT_CRITICAL(&s_mux);
}

void app_set_difficulty(double d) {
  portENTER_CRITICAL(&s_mux);
  s_difficulty = d;
  portEXIT_CRITICAL(&s_mux);
}

AppSnapshot app_snapshot() {
  AppSnapshot o;
  memset(&o, 0, sizeof(o));
  portENTER_CRITICAL(&s_mux);
  o.hashes = s_hashes;
  o.shares = s_shares;
  o.valids = s_valids;
  o.rejects = s_rejects;
  o.templates = s_templates;
  o.blocks = s_blocks;
  o.bestDiff = s_bestDiff;
  o.difficulty = s_difficulty;
  portEXIT_CRITICAL(&s_mux);

  o.uptimeSec = (millis() - s_bootMs) / 1000;
#if defined(ESP8266)
  o.temperature = 0;  // ESP8266'da dahili sıcaklık sensörü yok
#else
  o.temperature = temperatureRead();
#endif
  o.wifiConnected = (WiFi.status() == WL_CONNECTED);
  o.rssi = o.wifiConnected ? (int8_t)WiFi.RSSI() : 0;
  if (o.wifiConnected) {
    IPAddress ip = WiFi.localIP();
    snprintf(o.ip, sizeof(o.ip), "%u.%u.%u.%u", ip[0], ip[1], ip[2], ip[3]);
  } else {
    copy_str(o.ip, sizeof(o.ip), "0.0.0.0");
  }
  return o;
}

// ---------------------------------------------------------------------------
// Hex yardımcıları
// ---------------------------------------------------------------------------

static int hexval(char c) {
  if (c >= '0' && c <= '9')
    return c - '0';
  if (c >= 'a' && c <= 'f')
    return c - 'a' + 10;
  if (c >= 'A' && c <= 'F')
    return c - 'A' + 10;
  return -1;
}

size_t hex_to_bytes(const char *hex, uint8_t *out, size_t max) {
  size_t n = 0;
  while (hex && hex[0] && hex[1] && n < max) {
    int hi = hexval(hex[0]);
    int lo = hexval(hex[1]);
    if (hi < 0 || lo < 0)
      break;
    out[n++] = (uint8_t)((hi << 4) | lo);
    hex += 2;
  }
  return n;
}

void bytes_to_hex(const uint8_t *in, size_t len, char *out) {
  static const char *h = "0123456789abcdef";
  for (size_t i = 0; i < len; i++) {
    out[2 * i] = h[in[i] >> 4];
    out[2 * i + 1] = h[in[i] & 0x0f];
  }
  out[2 * len] = 0;
}

// ---------------------------------------------------------------------------
// Ortak komut işleyici (BLE ve seri konsol)
// ---------------------------------------------------------------------------

static const char *skip_spaces(const char *p) {
  while (p && *p == ' ')
    p++;
  return p;
}

static void split_pipe(const char *arg, char *a, size_t acap, char *b, size_t bcap) {
  const char *bar = strchr(arg, '|');
  if (bar) {
    size_t n = (size_t)(bar - arg);
    if (n >= acap)
      n = acap - 1;
    memcpy(a, arg, n);
    a[n] = 0;
    copy_str(b, bcap, bar + 1);
  } else {
    copy_str(a, acap, arg);
    b[0] = 0;
  }
}

AppCommandResult app_command(const char *line) {
  line = skip_spaces(line);
  if (!line || !*line)
    return APP_CMD_UNKNOWN;

  if (!strcmp(line, "stats"))
    return APP_CMD_STATS;

  if (!strcmp(line, "start")) {
    g_runtimeMining = true;
    g_config.miningEnabled = true;
    config_save();
    return APP_CMD_OK;
  }
  if (!strcmp(line, "stop")) {
    g_runtimeMining = false;
    g_config.miningEnabled = false;
    config_save();
    return APP_CMD_OK;
  }
  if (!strcmp(line, "reboot") || !strcmp(line, "apply")) {
    app_request_reboot();
    return APP_CMD_REBOOT;
  }
  if (!strcmp(line, "reset")) {
    config_defaults();
    config_save();
    app_request_reboot();
    return APP_CMD_REBOOT;
  }

  if (!strncmp(line, "wifi ", 5) || !strncmp(line, "wifi|", 5)) {
    const char *arg = line + 5;
    const char *bar = strchr(arg, '|');
    if (!*arg)
      return APP_CMD_UNKNOWN;
    if (bar) {
      // wifi <ssid>|<şifre> : ikisini de ayarla
      char ssid[33];
      size_t n = (size_t)(bar - arg);
      if (n >= sizeof(ssid))
        n = sizeof(ssid) - 1;
      memcpy(ssid, arg, n);
      ssid[n] = 0;
      if (!ssid[0])
        return APP_CMD_UNKNOWN;
      copy_str(g_config.wifiSsid, sizeof(g_config.wifiSsid), ssid);
      copy_str(g_config.wifiPass, sizeof(g_config.wifiPass), bar + 1);
    } else {
      // wifi <ssid> : kayıtlı şifreyi koru (açık ağ için "wifi <ssid>|")
      copy_str(g_config.wifiSsid, sizeof(g_config.wifiSsid), arg);
    }
    config_save();
    return APP_CMD_OK;
  }

  if (!strncmp(line, "pool ", 5)) {
    char host[64], port[16];
    split_pipe(line + 5, host, sizeof(host), port, sizeof(port));
    if (!host[0])
      return APP_CMD_UNKNOWN;
    long p = port[0] ? atol(port) : 3333;
    if (p < 1 || p > 65535)
      p = 3333;
    copy_str(g_config.poolHost, sizeof(g_config.poolHost), host);
    g_config.poolPort = (uint16_t)p;
    config_save();
    return APP_CMD_OK;
  }

  if (!strncmp(line, "addr ", 5)) {
    const char *a = skip_spaces(line + 5);
    if (!*a)
      return APP_CMD_UNKNOWN;
    copy_str(g_config.btcAddress, sizeof(g_config.btcAddress), a);
    config_save();
    return APP_CMD_OK;
  }

  if (!strncmp(line, "pass ", 5)) {
    const char *a = skip_spaces(line + 5);
    copy_str(g_config.poolPass, sizeof(g_config.poolPass), a);
    config_save();
    return APP_CMD_OK;
  }

  // Telegram bildirimi:
  //   tg <token>|<chat_id>            -> aç (varsayılan 30 dk özet)
  //   tg <token>|<chat_id>|<dakika>   -> aç, özet aralığı dakika
  //   tg off                            -> kapat
  //   tg test                           -> hemen test mesajı gönder
  if (!strncmp(line, "tg ", 3)) {
    const char *arg = skip_spaces(line + 3);
    if (!*arg)
      return APP_CMD_UNKNOWN;
    if (!strcmp(arg, "off") || !strcmp(arg, "kapat")) {
      g_config.tgToken[0] = 0;
      g_config.tgChatId[0] = 0;
      g_config.tgIntervalMin = 0;
      config_save();
      return APP_CMD_OK;
    }
    if (!strcmp(arg, "test")) {
      telegram_request_test();
      return APP_CMD_OK;
    }
    char tok[64], rest[32];
    split_pipe(arg, tok, sizeof(tok), rest, sizeof(rest));
    if (!tok[0] || !rest[0])
      return APP_CMD_UNKNOWN;
    char chat[32], mins[8];
    split_pipe(rest, chat, sizeof(chat), mins, sizeof(mins));
    if (!chat[0])
      return APP_CMD_UNKNOWN;
    copy_str(g_config.tgToken, sizeof(g_config.tgToken), tok);
    copy_str(g_config.tgChatId, sizeof(g_config.tgChatId), chat);
    long m = mins[0] ? atol(mins) : 30;
    if (m < 1)
      m = 1;
    if (m > 1440)
      m = 1440;
    g_config.tgIntervalMin = (uint16_t)m;
    config_save();
    return APP_CMD_OK;
  }

  return APP_CMD_UNKNOWN;
}
