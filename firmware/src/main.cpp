#include <Arduino.h>
#include "wifi_compat.h"

#include "app.h"
#include "ble_link.h"
#include "miner.h"
#include "ota.h"
#include "sha256.h"
#include "stratum.h"
#include "telegram.h"

static char s_line[160];
static size_t s_lineLen = 0;

static uint32_t s_ledMs = 0;
static bool s_ledOn = false;
static uint32_t s_rebootAt = 0;

static bool s_btnPrev = false;
static uint32_t s_btnDownMs = 0;

static void print_serial_stats() {
  AppSnapshot s = app_snapshot();
  Serial.println("---------------- durum ----------------");
  Serial.printf("hash toplam : %llu\n", (unsigned long long)s.hashes);
  Serial.printf("hashrate    : BLE / uygulama üzerinden\n");
  Serial.printf("pay / kabul : %u / %u (%u red)\n", (unsigned)s.shares, (unsigned)s.valids,
                (unsigned)s.rejects);
  Serial.printf("blok        : %u\n", (unsigned)s.blocks);
  Serial.printf("en iyi diff : %.6g\n", s.bestDiff);
  Serial.printf("havuz zorl. : %.6g\n", s.difficulty);
  Serial.printf("şablon      : %u\n", (unsigned)s.templates);
  Serial.printf("havuz       : %s:%u (%s)\n", g_config.poolHost, g_config.poolPort,
                stratum_connected() ? "bağlı" : "bağlı değil");
  Serial.printf("cüzdan      : %s\n", g_config.btcAddress[0] ? g_config.btcAddress : "-");
  Serial.printf("wifi        : %s  rssi=%d  ip=%s  şifre=%s\n",
                s.wifiConnected ? g_config.wifiSsid : "bağlı değil", (int)s.rssi, s.ip,
                g_config.wifiPass[0] ? "kayıtlı" : "yok");
  Serial.printf("çalışma     : %s, sıcaklık: %.1f C\n",
                g_runtimeMining ? "madencilik açık" : "durdu", (double)s.temperature);
  Serial.println("---------------------------------------");
}

static void run_bench() {
  uint8_t header[80];
  for (int i = 0; i < 80; i++)
    header[i] = (uint8_t)(i * 13 + 7);

  uint32_t mid[8];
  sha256_init(mid);
  sha256_compress(mid, header);

  uint8_t blk2[64];
  memcpy(blk2, header + 64, 16);
  blk2[16] = 0x80;
  memset(blk2 + 17, 0, 47);
  blk2[62] = 0x02;
  blk2[63] = 0x80;

  uint8_t blk3[64];
  memset(blk3, 0, sizeof(blk3));
  blk3[32] = 0x80;
  blk3[62] = 0x01;
  blk3[63] = 0x00;

  uint32_t start = millis();
  uint32_t n = 0;
  volatile uint32_t sink = 0;
  while (millis() - start < 3000) {
    for (int i = 0; i < 512; i++) {
      uint32_t nonce = n++;
      memcpy(blk2 + 12, &nonce, 4);
      uint32_t s1[8];
      memcpy(s1, mid, sizeof(s1));
      sha256_compress(s1, blk2);
      for (int j = 0; j < 8; j++) {
        uint32_t v = s1[j];
        blk3[4 * j] = (uint8_t)(v >> 24);
        blk3[4 * j + 1] = (uint8_t)(v >> 16);
        blk3[4 * j + 2] = (uint8_t)(v >> 8);
        blk3[4 * j + 3] = (uint8_t)v;
      }
      uint32_t s2[8];
      sha256_init(s2);
      sha256_compress(s2, blk3);
      sink += s2[0];
    }
  }
  uint32_t ms = millis() - start;
  Serial.printf("[bench] %u hash / %u ms = %.1f kH/s (sink %u)\n", (unsigned)n,
                (unsigned)ms, (double)n / (double)ms, (unsigned)sink);
}

static void handle_serial_line(const char *line) {
  if (!strcmp(line, "scan")) {
    Serial.println("WiFi taranıyor...");
    int n = WiFi.scanNetworks();
    for (int i = 0; i < n; i++) {
#if defined(ESP8266)
      Serial.printf("  %-32s %4d dBm  kanal %2d  %s\n", WiFi.SSID(i).c_str(), WiFi.RSSI(i),
                    WiFi.channel(i), WiFi.encryptionType(i) == ENC_TYPE_NONE ? "açık" : "şifreli");
#else
      Serial.printf("  %-32s %4d dBm  kanal %2d  %s\n", WiFi.SSID(i).c_str(), WiFi.RSSI(i),
                    WiFi.channel(i), WiFi.encryptionType(i) == WIFI_AUTH_OPEN ? "açık" : "şifreli");
#endif
    }
    if (n == 0)
      Serial.println("  ağ bulunamadı");
    WiFi.scanDelete();
    return;
  }
  if (!strcmp(line, "bench")) {
    run_bench();
    return;
  }
  AppCommandResult r = app_command(line);
  switch (r) {
  case APP_CMD_STATS:
    print_serial_stats();
    break;
  case APP_CMD_OK:
    Serial.println("OK");
    break;
  case APP_CMD_REBOOT:
    Serial.println("Kaydedildi, yeniden başlatılıyor...");
    break;
  default:
    Serial.printf("Bilinmeyen komut: %s\n", line);
    Serial.println("Komutlar: stats, start, stop, reboot, reset,");
    Serial.println("          wifi <ssid>|<şifre>, pool <host>|<port>,");
    Serial.println("          addr <btc_adresi>, pass <havuz_şifresi>");
    break;
  }
}

static void serial_console() {
  while (Serial.available()) {
    char c = (char)Serial.read();
    if (c == '\r')
      continue;
    if (c == '\n') {
      s_line[s_lineLen] = 0;
      if (s_lineLen)
        handle_serial_line(s_line);
      s_lineLen = 0;
    } else if (s_lineLen < sizeof(s_line) - 1) {
      s_line[s_lineLen++] = c;
    }
  }
}

static void led_write(uint8_t r, uint8_t g, uint8_t b) {
#if LED_IS_RGB
  neopixelWrite(LED_PIN, r, g, b);
#else
  // Düz LED: herhangi bir renk varsa yak.
  digitalWrite(LED_PIN, (r | g | b) ? HIGH : LOW);
#endif
}

static void led_update() {
  if (millis() - s_ledMs < 400)
    return;
  s_ledMs = millis();
  s_ledOn = !s_ledOn;

  uint8_t r = 0, g = 0, b = 0;
  if (g_rebootRequest) {
    r = 60;
  } else if (!g_config.btcAddress[0] || !g_config.wifiSsid[0]) {
    b = s_ledOn ? 40 : 0; // mavi: yapılandırma bekliyor
  } else if (WiFi.status() != WL_CONNECTED) {
    r = 40;
    g = 20; // turuncu: wifi
  } else if (!stratum_connected()) {
    r = 40;
    g = 15; // sarı: havuz
  } else if (g_runtimeMining) {
    g = s_ledOn ? 30 : 3; // yeşil: madencilik
  } else {
    b = 30; // mavi: durdu
  }
  led_write(r, g, b);
}

static void button_update() {
  bool pressed = (digitalRead(BUTTON_PIN) == LOW);
  uint32_t now = millis();

  if (pressed && !s_btnPrev)
    s_btnDownMs = now;

  if (!pressed && s_btnPrev) {
    uint32_t held = now - s_btnDownMs;
    if (held > 5000) {
      Serial.println("[btn] fabrika ayarlarına dönülüyor");
      config_defaults();
      config_save();
      app_request_reboot();
    } else if (held > 50) {
      g_runtimeMining = !g_runtimeMining;
      g_config.miningEnabled = g_runtimeMining;
      config_save();
      Serial.printf("[btn] madencilik: %s\n", g_runtimeMining ? "açık" : "kapalı");
    }
  }
  s_btnPrev = pressed;
}

void setup() {
  Serial.begin(115200);
  delay(300);

  config_load();
  pinMode(BUTTON_PIN, INPUT_PULLUP);
#if !LED_IS_RGB
  pinMode(LED_PIN, OUTPUT);
#endif
  led_write(0, 0, 0);

  Serial.printf("\nNerdMiner-C3 BTC Lottery v%s\n", FW_VERSION);
  Serial.printf("[sys] MAC: %s  heap: %u\n", WiFi.macAddress().c_str(), (unsigned)ESP.getFreeHeap());

  ble_start();
  ota_start();
  stratum_start();
  miner_start();
}

void loop() {
  serial_console();
  led_update();
  button_update();

#if defined(ESP8266)
  // Görev yok: stratum ve madenci her turda sırayla ilerler.
  stratum_tick();
  miner_tick();
#endif
  http_tick();
  ota_tick();
  ota_bin_tick();
  telegram_tick();

  if (g_rebootRequest) {
    if (!s_rebootAt)
      s_rebootAt = millis();
    if (millis() - s_rebootAt > 3000) {
      Serial.println("Yeniden başlatılıyor...");
      ESP.restart();
    }
  }
  delay(10);
}
