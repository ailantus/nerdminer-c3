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

## HTTP ile takip (uygulama / tarayıcı)

ESP32, ESP32-C3 ve ESP8266 firmware'leri aynı HTTP uçlarını sunar (`http://<cihaz-ip>/`):

| Uç | Açıklama |
|---|---|
| `GET /stats` | BLE istatistik JSON'unun aynısı (`hr`, `sh`, `vd`, `bd`, `kh`, `up`, `state`, `pool`, `addr`, `ip`, `chip`, `mac`, `pc`, `pd`…) |
| `GET /cmd?c=<komut>` | Seri konsol ile aynı komutlar: `stats`, `start`, `stop`, `reboot`, `reset`, `wifi <ssid>\|<şifre>`, `pool <host>\|<port>`, `addr <btc_adresi>` |
| `GET /` | Küçük durum sayfası |

- ESP32 / ESP32-C3: BLE ve HTTP aynı anda çalışır (kart WiFi'ye bağlanınca HTTP otomatik başlar).
- ESP8266: BLE donanımı yoktur; takip yalnızca HTTP ile yapılır.
- Android uygulamasındaki **"WiFi ile takip"** kartı IP'yi elle alabilir veya **"Otomatik Bul"** ile yerel `/24` ağını tarayıp bulunan kartları listeler.

## Derlenmiş dosyalar (`firmware/bin/`)

| Dosya | Kart | Adres |
|---|---|---|
| `nerdminer-c3-firmware-v1.0.0.bin` | ESP32-C3 Super Mini | `0x10000` (önce `esp32c3-bootloader.bin` @ `0x0`, `esp32c3-partitions.bin` @ `0x8000`) |
| `nerdminer-esp32-firmware-v1.0.0.bin` | Klasik ESP32 (CP210x/CH340) | `0x10000` |
| `nerdminer-esp8266-firmware-v1.0.0.bin` | ESP8266 / NodeMCU | `0x0` |
| `nerdminer-app-v1.0.apk` | Android uygulaması | — |

Sağlama toplamları: `firmware/bin/SHA256SUMS.txt`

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
