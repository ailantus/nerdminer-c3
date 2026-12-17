# NerdMiner-C3

ESP32-C3 Super Mini üzerinde çalışan Bitcoin "lottery" (solo) madencisi ve
Android yan uygulaması. Cihazdurumunu BLE (Nordic UART Service) üzerinden
paylaşır; Android uygulaması hem BLE ile uzaktan ayar/kontrol yapar hem de
USB-OTG üzerinden seri konsol ve firmware yükleme sunar.

## Depo yapısı

```
firmware/   ESP32-C3 firmware (PlatformIO / Arduino)
android/    Android uygulaması (Kotlin / Jetpack Compose)
```

## Firmware

- Stratum v1 solo havuz istemcisi (varsayılan: `solo.homeminingitalia.org:3340`)
- SHA-256 midstate ile yazılımsal madencilik, pay ve blok adayı gönderimi
- BLE NUS ile 2 saniyede bir JSON durum: hashrate, paylar, havuz, cüzdan,
  firmware sürümü, çip, MAC, sıcaklık, IP, RSSI
- WiFi + BLE birlikte (ESP32-C3 coex)
- Kalıcı ayarlar (NVS), RGB LED ve BOOT düğmesi

Derleme:

```bash
cd firmware
pio run
pio run -t upload
```

## Android uygulaması

- **Madenci sekmesi:** BLE cihaz takibi (ON/OFF durumu, RSSI, son görülme),
  hashrate, havuz takibi, firmware/cihaz bilgisi, başlat/durdur ve
  WiFi/cüzdan/havuz ayarları
- **USB / Firmware sekmesi:** USB-OTG seri port, seri konsol, gömülü veya
  seçilen `.bin` firmware'i ESP32-C3'e yazma (esptool protokolü)
- `NerdMinerBLE` ile uyumlu NUS servisi

Derleme:

```bash
cd android
./gradlew assembleDebug
```

APK: `android/app/build/outputs/apk/debug/app-debug.apk`

## Cihaz komutları

Seri konsol veya BLE RX karakteristiğinden:

| Komut | Açıklama |
|---|---|
| `stats` | Durum JSON'u |
| `start` / `stop` | Madenciliği aç/kapat |
| `wifi <ssid>\|<şifre>` | WiFi ayarı (şifre yoksa kayıtlı şifre korunur) |
| `addr <btc_adresi>` | Ödül cüzdanı |
| `pool <host>\|<port>` | Havuz |
| `pass <şifre>` | Havuz şifresi |
| `apply` / `reboot` | Ayarları uygula, yeniden başlat |
| `reset` | Fabrika ayarları |

WiFi/cüzdan/havuz ayarları `apply` sonrası etkinleşir.

## Notlar

- Lottery madenciliğinde ESP32-C3 ile blok bulma olasılığı son derece düşüktür;
  proje eğlence/öğrenme amaçlıdır.
- Telefondan firmware yükleme için USB host (OTG) desteği gerekir.
- Kripto madenciliği bazı ülkelerde kısıtlı olabilir; yerel kurallara uyun.

## Lisans ve kaynaklar

Bu depo GPL-3.0 ile lisanslanmıştır (`LICENSE`). Üçüncü taraf bileşenler için
`NOTICE` dosyasına bakın.

- `android/esploader` modülü, [AndroidEspTools](https://github.com/xerootg/AndroidEspTools)
  projesinden (GPL-3.0) alınmış esptool protokolü portudur.
- NerdMiner BLE servis/JSON biçimiyle uyumludur.
- Firmware: Arduino-ESP32, NimBLE-Arduino ve ArduinoJson kullanır.
