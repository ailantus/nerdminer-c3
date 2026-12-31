#include "ota.h"

#include <Arduino.h>
#include <ArduinoOTA.h>

#include "app.h"
#include "wifi_compat.h"

#define OTA_HOSTNAME "NerdMiner-C3"
#define OTA_PASSWORD "nerdminer"
#define OTA_PORT 3232

static bool s_started = false;
static bool s_begun = false;
static uint32_t s_lastPct = 0;

void ota_start() {
  if (s_started)
    return;
  s_started = true;

  ArduinoOTA.setHostname(OTA_HOSTNAME);
  ArduinoOTA.setPassword(OTA_PASSWORD);
#if defined(ESP8266)
  ArduinoOTA.setPort(OTA_PORT);
#else
  ArduinoOTA.setPort(OTA_PORT);
#endif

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
