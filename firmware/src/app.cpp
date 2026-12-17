#include "app.h"

#include <Preferences.h>
#include <WiFi.h>
#include <esp_partition.h>
#include <nvs.h>
#include <nvs_flash.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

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
  copy_str(g_config.poolHost, sizeof(g_config.poolHost), "solo.homeminingitalia.org");
  g_config.poolPort = 3340;
  copy_str(g_config.poolPass, sizeof(g_config.poolPass), "x");
  g_config.miningEnabled = true;
  g_runtimeMining = true;
}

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
  p.end();

  bool ok = true;
  if (g_config.wifiSsid[0] && !r1) ok = false;
  if (g_config.wifiPass[0] && !r2) ok = false;
  if (g_config.poolHost[0] && !r3) ok = false;
  if (!r4) ok = false;
  if (g_config.btcAddress[0] && !r5) ok = false;
  if (g_config.poolPass[0] && !r6) ok = false;
  if (!r7) ok = false;

  if (!ok) {
    Serial.printf("[cfg] NVS yazma hatası! (ssid=%u pass=%u pool=%u port=%u addr=%u ppass=%u mining=%u)\n",
                  (unsigned)r1, (unsigned)r2, (unsigned)r3, (unsigned)r4, (unsigned)r5,
                  (unsigned)r6, (unsigned)r7);
    return;
  }
  Serial.printf("[cfg] kaydedildi: ssid='%s' pool=%s:%u addr='%s'\n", g_config.wifiSsid,
                g_config.poolHost, g_config.poolPort, g_config.btcAddress);
}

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
  o.temperature = temperatureRead();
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

  return APP_CMD_UNKNOWN;
}
