#include "ota.h"

#include <Arduino.h>
#include <ArduinoOTA.h>

#if defined(ESP8266)
#include <Updater.h>
#else
#include <Update.h>
#endif

#include <WiFiClient.h>
#include <WiFiServer.h>

#include "app.h"
#include "wifi_compat.h"

#define OTA_HOSTNAME "NerdMiner-C3"
#define OTA_PASSWORD "nerdminer"
#define OTA_PORT 3232
#define OTA_BIN_PORT 3233

static bool s_started = false;
static bool s_begun = false;
static uint32_t s_lastPct = 0;

// ---------------------------------------------------------------------------
// Ham (binary) OTA sunucusu – port 3233
//   1) İstemci bağlanır ve "OTABIN <bayt>\n" satırını gönderir.
//   2) Ardından tam <bayt> kadar firmware verisi gelir.
//   3) Cihaz yanıt olarak "OK OTA tamamlandi\n" (veya "HATA ...") döner ve
//      başarıda yeniden başlar.
// ESP32 WebServer'ın multipart yüklemesi bayt bayt ilerler ve 5 sn okuma
// zaman aşımına takılabilir; bu yol büyük bloklarla okur ve hızlıdır.
// ---------------------------------------------------------------------------
static WiFiServer s_binServer(OTA_BIN_PORT);
static bool s_binStarted = false;

void ota_bin_tick() {
  if (WiFi.status() != WL_CONNECTED)
    return;
  if (!s_binStarted) {
    s_binServer.begin();
    s_binServer.setNoDelay(true);
    s_binStarted = true;
    Serial.printf("[ota] ham yükleme portu hazır: %s:%d\n", WiFi.localIP().toString().c_str(),
                  OTA_BIN_PORT);
  }

#if defined(ESP8266)
  WiFiClient cl = s_binServer.accept();
#else
  WiFiClient cl = s_binServer.available();
#endif
  if (!cl)
    return;

  Serial.println("[ota] ham bağlantı geldi");
  cl.setTimeout(10);
  String line = cl.readStringUntil('\n');
  line.trim();
  if (!line.startsWith("OTABIN ")) {
    Serial.printf("[ota] bilinmeyen istek: %s\n", line.c_str());
    cl.println("HATA protokol: OTABIN <boyut>");
    cl.stop();
    return;
  }
  long totalL = line.substring(7).toInt();
  if (totalL <= 0) {
    cl.println("HATA gecersiz boyut");
    cl.stop();
    return;
  }
  uint32_t total = (uint32_t)totalL;
  Serial.printf("[ota] ham yukleme basladi: %u bayt\n", (unsigned)total);

  if (!Update.begin(total)) {
    Update.printError(Serial);
    cl.println("HATA Update.begin");
    cl.stop();
    return;
  }

  uint8_t buf[2048];
  uint32_t remaining = total;
  uint32_t lastPct = 0;
  uint32_t lastData = millis();
  bool writeErr = false;
  while (remaining > 0) {
    int avail = cl.available();
    if (avail <= 0) {
      if (!cl.connected())
        break;
      if (millis() - lastData > 60000) {
        Serial.println("[ota] 60 sn veri gelmedi, iptal");
        break;
      }
      delay(1);
      continue;
    }
    size_t want = remaining < (uint32_t)sizeof(buf) ? remaining : (uint32_t)sizeof(buf);
    int n = cl.read(buf, want);
    if (n <= 0)
      continue;
    lastData = millis();
    if (Update.write(buf, (size_t)n) != (size_t)n) {
      Update.printError(Serial);
      writeErr = true;
      break;
    }
    remaining -= (uint32_t)n;
    uint32_t pct = (uint32_t)(((uint64_t)(total - remaining) * 100ULL) / total);
    if (pct >= lastPct + 10) {
      lastPct = pct;
      Serial.printf("[ota] %% %u\n", (unsigned)pct);
    }
  }

  if (!writeErr && remaining == 0 && Update.end(true)) {
    Serial.printf("[ota] ham yukleme tamamlandi: %u bayt\n", (unsigned)total);
    cl.println("OK OTA tamamlandi");
    cl.flush();
    delay(300);
    app_request_reboot();
  } else {
    if (remaining != 0)
      Serial.printf("[ota] eksik veri: %u bayt kaldi\n", (unsigned)remaining);
    Update.printError(Serial);
#if !defined(ESP8266)
    Update.abort();
#endif
    cl.println("HATA OTA");
  }
  cl.stop();
}

// ---------------------------------------------------------------------------
// ArduinoOTA – PlatformIO / Arduino IDE ile WiFi üzerinden yükleme
// ---------------------------------------------------------------------------
void ota_start() {
  if (s_started)
    return;
  s_started = true;

  ArduinoOTA.setHostname(OTA_HOSTNAME);
  ArduinoOTA.setPassword(OTA_PASSWORD);
  ArduinoOTA.setPort(OTA_PORT);

  ArduinoOTA.onStart([]() {
    const char *type = (ArduinoOTA.getCommand() == U_FLASH) ? "firmware" : "dosya";
    Serial.printf("[ota] başladı: %s\n", type);
    s_lastPct = 0;
  });

  ArduinoOTA.onEnd([]() {
    Serial.printf("\n[ota] tamamlandı, yeniden başlatılıyor\n");
  });

  ArduinoOTA.onProgress([](unsigned int progress, unsigned int total) {
    if (!total)
      return;
    uint32_t pct = (uint64_t)progress * 100ULL / total;
    if (pct >= s_lastPct + 10 || pct == 100) {
      s_lastPct = pct;
      Serial.printf("[ota] %u%%\n", (unsigned)pct);
    }
  });

  ArduinoOTA.onError([](ota_error_t error) {
    Serial.printf("[ota] hata[%u]: ", (unsigned)error);
    if (error == OTA_AUTH_ERROR)
      Serial.println("yetki hatası (şifre: " OTA_PASSWORD ")");
    else if (error == OTA_BEGIN_ERROR)
      Serial.println("başlatma hatası");
    else if (error == OTA_CONNECT_ERROR)
      Serial.println("bağlantı hatası");
    else if (error == OTA_RECEIVE_ERROR)
      Serial.println("alma hatası");
    else if (error == OTA_END_ERROR)
      Serial.println("bitirme hatası");
  });

  Serial.println("[ota] ArduinoOTA hazır (host: " OTA_HOSTNAME ", port: 3232, şifre: " OTA_PASSWORD ")");
}

void ota_tick() {
  if (WiFi.status() != WL_CONNECTED)
    return;
  if (!s_begun) {
    ArduinoOTA.begin();
    s_begun = true;
    Serial.printf("[ota] ArduinoOTA dinleniyor: %s:%d\n", WiFi.localIP().toString().c_str(), OTA_PORT);
  }
  ArduinoOTA.handle();
}
