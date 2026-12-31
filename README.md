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
| `GET /stats` | BLE istatistik JSON'unun aynısı (`hr`, `sh`, `vd`, `bd`, `kh`, `up`, `state`, `pool`, `addr`, `ip`, `name`, `fw`, `chip`, `mac`, `pc`, `pd`…) |
| `GET /cmd?c=<komut>` | Seri konsol ile aynı komutlar: `stats`, `start`, `stop`, `reboot`, `reset`, `wifi <ssid>\|<şifre>`, `pool <host>\|<port>`, `addr <btc_adresi>` |
| `GET /` | Küçük durum sayfası (OTA güncelleme linkiyle) |
| `GET /update` | OTA firmware güncelleme formu (tarayıcıdan `.bin` yükleme) |
| `POST /update` | OTA firmware yükleme (multipart/form-data, alan adı: `update`) — cihaz yükleyince yeniden başlar, ayarlar korunur |

- ESP32 / ESP32-C3: BLE ve HTTP aynı anda çalışır (kart WiFi'ye bağlanınca HTTP otomatik başlar).
- ESP8266: BLE donanımı yoktur; takip yalnızca HTTP ile yapılır.
- Android uygulamasındaki **WiFi** sekmesi **"Tara"** ile yerel `/24` ağını tarayıp bulunan kartları MAC adresine göre sabit sırayla listeler; karta dokununca canlı veriler gösterilir.
- Android uygulamasındaki **Firmware** sekmesinde **"OTA ile Firmware Yükle (WiFi)"** kartı vardır: kart IP'si girilir (veya **"Ağda Ara"** ile bulunur, kartın çipi ve yazılım sürümü gösterilir), gömülü imaj veya seçilen `.bin` dosyası HTTP ile karta gönderilir.

## OTA (WiFi üzerinden güncelleme)

1. **HTTP OTA (önerilen):** tarayıcıda `http://<kart-ip>/` → "Firmware Güncelle (OTA)" → `.bin` seç → "Yükle ve Güncelle". Ya da komut satırından:
   ```bash
   curl -F "update=@firmware.bin" http://<kart-ip>/update
   ```
   Android uygulaması: **Firmware** sekmesi → "OTA ile Firmware Yükle (WiFi)".
2. **ArduinoOTA:** PlatformIO ile:
   ```bash
   pio run -e esp32-c3-super-mini-ota -t upload --upload-port <kart-ip>
   ```
   (hostname `NerdMiner-C3`, port `3232`, şifre `nerdminer`; `-e esp32dev-ota` veya `-e esp8266-ota` da var.)
3. **Ham (binary) OTA – TCP 3233 (uygulamanın kullandığı yol, önerilen):**
   - İstemci `OTABIN <bayt>\n` gönderir, ardından tam `<bayt>` kadar firmware verisi gelir.
   - Cihaz `OK OTA tamamlandi` (veya `HATA ...`) ile yanıtlar ve başarıda yeniden başlar.
   - ESP32/C3'teki WebServer multipart yüklemesinin bayt-bayt işleme ve 5 sn okuma zaman aşımı sorununu aşar; `Update` ile doğrudan büyük bloklarla yazar.

Android uygulaması **Firmware** sekmesindeki OTA kartı:
- Firmware kaynağı seçilebilir: **Otomatik** (kartın çipine göre gömülü imaj), **ESP32**, **ESP32-C3**, **ESP8266**, **GitHub** (depodaki `firmware/bin/` dosyasını indirir) veya **Dosya** (telefondan `.bin`).
- "Ağda Ara" ile yerel ağdaki kartlar listelenir; kart seçilince IP dolar ve kartın çipi + yüklü yazılım sürümü (`v1.4.0`) gösterilir.
- USB-OTG kartında da gömülü ESP32 / ESP32-C3 / ESP8266 imajları seçilebilir (offset otomatik: 0x10000 veya ESP8266 için 0x0).

OTA için ESP32/ESP32-C3 partition tablosu `partitions.csv`: `ota_0` @ 0x10000 (1.9 MB) ve `ota_1` @ 0x1F0000 (1.9 MB). ESP8266 kendi eboot düzenini kullanır. OTA sonrası NVS ayarları (WiFi/cüzdan/havuz) korunur.

## Telegram ile takip (`tools/telegram_watch.py`)

Yerel ağdaki kartları HTTP `/stats` üzerinden okuyup Telegram'a raporlar. Python 3 standart kütüphanesi dışında ek kurulum gerekmez.

```bash
python3 tools/telegram_watch.py --token <BOT_TOKEN> --chat-id <CHAT_ID>
```

Windows: `py tools\telegram_watch.py --token ... --chat-id ...`

Ortam değişkenleriyle de verilebilir: `TELEGRAM_BOT_TOKEN`, `TELEGRAM_CHAT_ID`.

| Seçenek | Varsayılan | Açıklama |
|---|---|---|
| `--interval` | `300` | Özet mesaj aralığı (sn) |
| `--scan-every` | `300` | Ağ tarama aralığı (sn) |
| `--poll` | `15` | Bilinen kartları sorgulama aralığı (sn) |
| `--subnet` | otomatik | Ağ öneki, örn. `192.168.1` |
| `--once` | — | Bir kez özet gönderip çıkar |

Özellikler:
- `/24` ağı taranır, kartlar otomatik bulunur (yeni kartlar da eklenir)
- Periyodik özet: kart başına IP, model, firmware sürümü, havuz durumu, kH/s, pay kabul/gönderilen (red), sıcaklık, RSSI, çalışma süresi
- Anında uyarı: kart çevrimdışı oldu / geri geldi, yeni kart bulundu, firmware sürümü değişti
- Telegram komutları: `/durum`, `/kartlar`, `/tara`, `/yardim`
- Bot token/chat ID koda gömülü değildir (komut satırı veya ortam değişkeni ile verilir)

## Telegram bildirimi (kart üzerinde, v1.4.0)

Kart kendi WiFi bağlantısıyla `api.telegram.org` adresine HTTPS ile mesaj gönderir; açık kalan bilgisayar/sunucu gerekmez.
Ayarlar kartın NVS (ESP32/C3) veya EEPROM (ESP8266) alanında saklanır (repo varsayılanlarında token gömülü değildir).

Komutlar (seri konsol, BLE ya da HTTP `/cmd?c=...`):

| Komut | Açıklama |
|---|---|
| `tg <token>|<chat_id>` | Telegram bildirimini aç (varsayılan 30 dk özet) |
| `tg <token>|<chat_id>|<dakika>` | Aç ve özet aralığını dakika olarak ayarla (1–1440) |
| `tg test` | Hemen test mesajı gönder |
| `tg off` | Bildirimi kapat |

Gönderilen mesajlar:
- `🟢 <model> v<fw> çevrimiçi` (IP, havuz, cüzdan) — ilk havuz bağlantısında
- `🔴 Havuz bağlantısı koptu` / `🟢 Havuz bağlantısı geldi`
- `🎉 BLOK BULUNDU!` (blok bulunursa)
- `📊` periyodik özet: IP, WiFi/RSSI, havuz/zorluk, hız (kH/s), pay kabul/gönderilen (red), en iyi zorluk, sıcaklık, çalışma süresi

`/stats` JSON'unda `"tg":1` (açık) / `"tg":0` (kapalı) alanı da bulunur.
Android uygulamasında **Havuz** sekmesindeki “Telegram Bildirimi” kartından token, chat ID ve aralık girilip bağlı karta gönderilebilir (Kaydet / Test / Bildirimi Kapat).

## BLE reklam verisi (ESP32 / ESP32-C3)

Manufacturer data (company id `0xFFFF`):

    'N','M', protokol=3, bayraklar, IP(4 bayt), fw major, fw minor, fw patch, model kodu

- bayraklar: bit0 madencilik+havuz, bit1 havuz, bit2 WiFi, bit3 cüzdan ayarlı
- IP: WiFi bağlıysa 4 bayt (örn. `192.168.1.39` = `C0 A8 01 27`), değilse `0.0.0.0`
- model kodu: 1=ESP32, 2=ESP32-C3, 3=ESP8266
- örnek: `4E 4D 03 0F C0 A8 01 B1 01 03 00 02` → ESP32-C3, v1.3.0, IP 192.168.1.177, havuz bağlı
- Android uygulaması BLE sekmesindeki kısa kartlarda model adı, IP, MAC, durum ve RSSI gösterir; karta dokununca bağlanıp canlı istatistik ekranını açar.
- `/stats` JSON'undaki `name` alanı da kart modelini verir (`ESP32`, `ESP32-C3`, `ESP8266`).
- Uygulamadaki WiFi taraması ("Tara") kart bulunsa bile arka planda sürekli devam eder; her geçişte bulunan yeni kartlar listeye eklenir.

## Derlenmiş dosyalar (`firmware/bin/`)

| Dosya | Kart | Adres |
|---|---|---|
| `nerdminer-c3-firmware-v1.4.0.bin` | ESP32-C3 Super Mini | `0x10000` (önce `esp32c3-bootloader.bin` @ `0x0`, `esp32c3-partitions.bin` @ `0x8000`) |
| `nerdminer-esp32-firmware-v1.4.0.bin` | Klasik ESP32 (CP210x/CH340) | `0x10000` |
| `nerdminer-esp8266-firmware-v1.4.0.bin` | ESP8266 / NodeMCU | `0x0` |
| `nerdminer-app-v1.4.apk` | Android uygulaması | — |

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
