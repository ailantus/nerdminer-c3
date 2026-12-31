#include "telegram.h"

#include <Arduino.h>
#include <WiFiClientSecure.h>

#include "app.h"
#include "stratum.h"
#include "wifi_compat.h"

static bool s_onlineSent = false;
static bool s_lastPoolConnected = false;
static uint32_t s_lastPeriodicMs = 0;
static uint64_t s_lastHashes = 0;
static uint32_t s_lastHashMs = 0;
static uint32_t s_lastSendMs = 0;
static uint32_t s_lastBlocks = 0;
static volatile bool s_testRequested = false;

bool telegram_enabled() {
  return g_config.tgToken[0] && g_config.tgChatId[0] && g_config.tgIntervalMin > 0;
}

void telegram_request_test() { s_testRequested = true; }

static String url_encode(const char *s) {
  String out;
  for (; s && *s; s++) {
    unsigned char c = (unsigned char)*s;
    if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
        c == '-' || c == '_' || c == '.' || c == '~') {
      out += (char)c;
    } else {
      char buf[4];
      snprintf(buf, sizeof(buf), "%%%02X", c);
      out += buf;
    }
  }
  return out;
}

bool telegram_send(const char *text) {
  if (!telegram_enabled())
    return false;
  if (WiFi.status() != WL_CONNECTED)
    return false;
  if (!text)
    text = "";

  // Telegram sınırı: aynı sohbete saniyede 1'den fazla mesaj göndermeyelim
  uint32_t since = millis() - s_lastSendMs;
  if (s_lastSendMs && since < 1100)
    delay(1100 - since);
  s_lastSendMs = millis();

  String body = "chat_id=";
  body += url_encode(g_config.tgChatId);
  body += "&text=";
  body += url_encode(text);
  String path = "/bot";
  path += g_config.tgToken;
  path += "/sendMessage";

  WiFiClientSecure client;
  client.setInsecure();
#if defined(ESP32)
  client.setHandshakeTimeout(20);
  client.setTimeout(20);
#else
  // ESP8266 BearSSL: belleği idareli kullan (16KB yerine 8KB alım tamponu)
  client.setBufferSizes(8192, 1024);
#endif
  if (!client.connect("api.telegram.org", 443)) {
    Serial.println("[tg] TLS baglantisi kurulamadi");
    return false;
  }

  client.print("POST " + path + " HTTP/1.1\r\n");
  client.print("Host: api.telegram.org\r\n");
  client.print("Content-Type: application/x-www-form-urlencoded\r\n");
  client.print("Content-Length: " + String((unsigned long)body.length()) + "\r\n");
  client.print("Connection: close\r\n\r\n");
  client.print(body);
  client.flush();

  bool gotResponse = false;
  uint32_t deadline = millis() + 20000UL;
  while ((long)(millis() - deadline) < 0) {
    while (client.available()) {
      int c = client.read();
      if (c >= 0)
        gotResponse = true;
    }
    if (!client.connected())
      break;
    delay(5);
  }
  client.stop();
  Serial.printf("[tg] mesaj gonderildi (%u karakter, yanit: %s)\n", (unsigned)strlen(text),
                gotResponse ? "var" : "yok");
  return gotResponse;
}

static String uptime_short(uint32_t sec) {
  char b[32];
  if (sec >= 86400)
    snprintf(b, sizeof(b), "%ug %usn", (unsigned)(sec / 86400), (unsigned)((sec % 86400) / 3600));
  else if (sec >= 3600)
    snprintf(b, sizeof(b), "%usa %udk", (unsigned)(sec / 3600), (unsigned)((sec % 3600) / 60));
  else
    snprintf(b, sizeof(b), "%udk %usn", (unsigned)(sec / 60), (unsigned)(sec % 60));
  return String(b);
}

void telegram_tick() {
  if (!telegram_enabled())
    return;
  if (WiFi.status() != WL_CONNECTED)
    return;

  uint32_t now = millis();

  if (s_testRequested) {
    s_testRequested = false;
    AppSnapshot st = app_snapshot();
    char msg[240];
    snprintf(msg, sizeof(msg), "🧪 Test: %s v%s · IP %s · havuz %s:%u · pay %u/%u",
             DEVICE_MODEL, FW_VERSION, st.ip, g_config.poolHost, g_config.poolPort,
             (unsigned)st.valids, (unsigned)st.shares);
    telegram_send(msg);
    return;
  }

  bool poolUp = stratum_connected();

  // İlk kez havuza bağlanınca "çevrimiçi" bildirimi
  if (!s_onlineSent) {
    if (!poolUp)
      return;
    s_onlineSent = true;
    s_lastPoolConnected = true;
    s_lastPeriodicMs = now;
    AppSnapshot st0 = app_snapshot();
    s_lastHashes = st0.hashes;
    s_lastHashMs = now;
    s_lastBlocks = st0.blocks;
    char msg[360];
    snprintf(msg, sizeof(msg),
             "🟢 %s v%s çevrimiçi\nIP: %s · Havuz: %s:%u\nCüzdan: %s",
             DEVICE_MODEL, FW_VERSION, st0.ip, g_config.poolHost, g_config.poolPort,
             g_config.btcAddress);
    telegram_send(msg);
    return;
  }

  // Blok bulunduysa
  AppSnapshot st = app_snapshot();
  if (st.blocks > s_lastBlocks) {
    s_lastBlocks = st.blocks;
    char msg[200];
    snprintf(msg, sizeof(msg), "🎉 BLOK BULUNDU! %s · IP %s · blok %u", DEVICE_MODEL, st.ip,
             (unsigned)st.blocks);
    telegram_send(msg);
    return;
  }

  // Havuz bağlantısı kopup geldiyse
  if (poolUp != s_lastPoolConnected) {
    s_lastPoolConnected = poolUp;
    char msg[260];
    if (poolUp)
      snprintf(msg, sizeof(msg), "🟢 Havuz bağlantısı geldi: %s · %s:%u · IP %s", DEVICE_MODEL,
               g_config.poolHost, g_config.poolPort, st.ip);
    else
      snprintf(msg, sizeof(msg), "🔴 Havuz bağlantısı koptu: %s · %s:%u (WiFi: %s)", DEVICE_MODEL,
               g_config.poolHost, g_config.poolPort,
               WiFi.status() == WL_CONNECTED ? "bağlı" : "kesik");
    telegram_send(msg);
    return;
  }

  // Periyodik özet
  if (now - s_lastPeriodicMs >= (uint32_t)g_config.tgIntervalMin * 60000UL) {
    s_lastPeriodicMs = now;
    double dt = (now - s_lastHashMs) / 1000.0;
    double kH = dt > 0 ? ((double)(st.hashes - s_lastHashes) / 1000.0) / dt : 0.0;
    s_lastHashes = st.hashes;
    s_lastHashMs = now;

    char msg[480];
    snprintf(msg, sizeof(msg),
             "📊 %s v%s\n"
             "IP: %s · WiFi: %s (%d dBm)\n"
             "Havuz: %s:%u %s · Zorluk: %.4g\n"
             "Hız: %.1f kH/s · Pay: %u/%u (red %u) · En iyi: %.6g\n"
             "Sıcaklık: %.1f°C · Süre: %s",
             DEVICE_MODEL, FW_VERSION, st.ip, g_config.wifiSsid, (int)st.rssi,
             g_config.poolHost, g_config.poolPort, poolUp ? "(bağlı)" : "(kopuk)",
             st.difficulty, kH, (unsigned)st.valids, (unsigned)st.shares, (unsigned)st.rejects,
             st.bestDiff, (double)st.temperature, uptime_short(st.uptimeSec).c_str());
    telegram_send(msg);
    return;
  }
}
