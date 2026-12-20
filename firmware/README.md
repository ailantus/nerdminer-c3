# NerdMiner-C3 BTC Lottery

ESP32-C3 Super Mini için Bitcoin "lottery" (solo) madencisi. BLE üzerinden
Nordic UART Service (NUS) ile cihaz ve havuz bilgilerini JSON olarak paylaşır.
`NerdMinerBLE` Android uygulamasıyla doğrudan uyumludur.

## Özellikler

- Stratum v1 üzerinden solo havuza bağlanır (varsayılan: `54.215.229.72:3333`).
- SHA-256 midstate optimizasyonu ile ESP32-C3 üzerinde yazılımsal madencilik.
- Ağ hedefini (`nbits`) ve havuz zorluğunu ayrı ayrı izler; pay (share) ve blok
  adayı bulduğunda `mining.submit` gönderir.
- BLE NUS ile 2 saniyede bir durum JSON'u yayınlar:
  `hr, sh, vd, bd, tm, kh, mh, up, state, pool, addr, ssid, rssi, ip, fw, chip,
  mac, mn, pc, pd, rj, bl, hp, t`
- BLE ve seri konsoldan yapılandırma; ayarlar NVS'de kalıcıdır.
- Dahili RGB LED (GPIO8) ve BOOT düğmesi (GPIO9) ile durum göstergesi.
- WiFi + BLE birlikte çalışır (ESP32-C3 tek radyo, coex).

## Donanım

| Parça | Değer |
|---|---|
| Kart | ESP32-C3 Super Mini (4 MB flash) |
| USB | Yerleşik USB-JTAG/Seri (`/dev/ttyACM0`) |
| RGB LED | GPIO8 (WS2812) |
| Düğme | GPIO9 (BOOT) |

### Diğer hedefler

| Ortam | Hedef | LED | Düğme | BLE |
|---|---|---|---|---|
| `esp32-c3-super-mini` | ESP32-C3 Super Mini | GPIO8 (WS2812) | GPIO9 | var |
| `esp32dev` | Klasik ESP32 (ESP32-D0WD, 4 MB) | GPIO2 (düz LED) | GPIO0 (BOOT) | var |
| `esp8266` | ESP8266 (ESP-12E / NodeMCU, 4 MB) | GPIO2 | GPIO0 | **yok** |

ESP8266'da Bluetooth donanımı olmadığı için BLE bağlantısı da yoktur: cihaz
uygulama tarafından görünmez, tüm yapılandırma seri konsol üzerinden yapılır
(`wifi`, `pool`, `addr`, `start/stop`, `apply`, `stats`, `scan`, `bench`).
Ayarlar ESP32'de NVS `cfg` bölümünde, ESP8266'da EEPROM'da (sihirli sayı + CRC)
saklanır. Görev (FreeRTOS task) yerine `loop()` içinde `stratum_tick()` /
`miner_tick()` çağrılır; madencilik her turda sınırlı sayıda hash üreterek WiFi
ve TCP işlemlerine fırsat verir.

## Derleme ve yükleme

PlatformIO ile:

```bash
cd btc-lottery-c3
pio run
pio run -t upload          # /dev/ttyACM0
```

Seri konsol (USB CDC, 115200 baud):

```bash
pio device monitor
# veya
python3 -m serial.tools.miniterm /dev/ttyACM0 115200
```

## İlk yapılandırma

Cihaz ilk açılışta yapılandırma bekler (mavi LED). USB üzerinden seri konsola
şu komutları yazın:

```
wifi MyWiFiSSID|WiFiŞifresi
addr bc1q...cüzdan_adresiniz
```

İsteğe bağlı:

```
pool solo.ckpool.org|3333
pass x
```

Komutlar NVS'ye kaydedilir. WiFi/cüzdan/havuz değişiklikleri `apply` (veya
`reboot`) komutundan sonra etkinleşir. Aynı komutlar BLE üzerinden NUS RX
karakteristiğine (6e400002-...) yazılarak da gönderilebilir.

Kısayol: `tools/configure.py` scripti komutları sırayla seri porttan gönderir:

```bash
python3 tools/configure.py --ssid EvWiFi --addr bc1q...
```

### Komutlar

| Komut | Açıklama |
|---|---|
| `stats` | Durumu yazdırır (BLE'de JSON gönderir) |
| `start` / `stop` | Madenciliği açar/kapatır |
| `wifi <ssid>\|<şifre>` | WiFi ayarı (şifre verilmezse kayıtlı şifre korunur) |
| `addr <btc_adresi>` | Ödül cüzdan adresi |
| `pool <host>\|<port>` | Havuz adresi |
| `pass <havuz_şifresi>` | Havuz şifresi (genelde `x`) |
| `apply` / `reboot` | Ayarları uygular, cihazı yeniden başlatır |
| `reset` | Fabrika ayarlarına döner |
| `bench` | (Yalnız seri) SHA-256 hız ölçümü |

## BLE arayüzü

- Cihaz adı: `NerdMiner-C3`
- Servis: `6e400001-b5a3-f393-e0a9-e50e24dcca9e` (NUS)
- TX (notify): `6e400003-b5a3-f393-e0a9-e50e24dcca9e`
- RX (write): `6e400002-b5a3-f393-e0a9-e50e24dcca9e`

Örnek JSON:

```json
{"hr":10.4,"sh":2,"vd":1,"bd":0.42,"tm":37,"kh":123456,"mh":3,"up":3600,
 "state":2,"pool":"54.215.229.72:3333","addr":"bc1q...",
 "ssid":"EvWiFi","rssi":-60,"ip":"192.168.1.20","fw":"1.0.0",
 "chip":"ESP32-C3","mac":"68:EE:8F:90:5A:48","mn":1,"pc":1,"pd":0.001,
 "rj":0,"bl":0,"hp":120000,"t":41.5}
```

`state`: `0` yapılandırma bekliyor, `1` bağlanıyor, `2` madencilik yapıyor.

BLE reklam verisinde ayrıca manufacturer data bulunur (company id `0xFFFF`):
`4E 4D 01 <flags>` ("NM", sürüm 1, durum bayrakları). Bayraklar:
`bit0` madencilik aktif, `bit1` havuza bağlı, `bit2` WiFi bağlı,
`bit3` cüzdan ayarlı. Android uygulaması tarama listesinde buna göre
`ON` / `OFF` göstergesi çizer.

## Android uygulaması (NerdMinerBLE)

`NerdMinerBLE` uygulaması iki sekmeden oluşur:

- **Madenci** (BLE): cihaz takibi (RSSI / son görülme, madencilik ON/OFF),
  hashrate, havuz takibi
  (bağlantı, zorluk, pay/geçerli/red, blok, en iyi zorluk), firmware/cihaz
  bilgisi, başlat/durdur ve WiFi/cüzdan/havuz ayarları. Tarama listesinde yeni
  bulunan cihazlar üstte, kalanlar MAC adresine göre sıralıdır.
- **USB / Firmware**: USB-OTG seri port seçimi, seri konsol (komut gönderme),
  gömülü firmware'i veya seçilen `.bin` dosyasını `0x10000` adresine yazma.
  Telefonda USB host (OTG) desteği gerekir.

Derlenmiş APK:

```
android/app/build/outputs/apk/debug/app-debug.apk
```

Telefon USB ile bağlıyken:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Ayarları girip "WiFi'yi kaydet" / "Cüzdanı kaydet" / "Havuzu kaydet" düğmelerini
kullanın, ardından "Uygula / Yeniden başlat" ile cihazı yeniden başlatın.

## Durum LED'i

| Renk | Anlam |
|---|---|
| Mavi yanıp sönüyor | WiFi/cüzdan ayarı yok |
| Turuncu | WiFi bağlanıyor |
| Sarı | Havuza bağlanıyor |
| Yeşil | Madencilik yapıyor |
| Kırmızı | Yeniden başlatma |

BOOT düğmesi: kısa basış madenciliği aç/kapat, 5 saniye basılı tutma
fabrika ayarlarına döndürür.

## Notlar

- Bu bir **lottery** madencisidir: bir blok bulma olasılığı hashrate'e ve ağ
  zorluğuna bağlıdır; ESP32-C3 ile bu olasılık son derece düşüktür. Amaç
  eğlence/öğrenmedir, kâr değildir.
- Havuzun ücret oranı ve solo ödeme eşiği havuz ayarlarına bağlıdır.
- Sürekli çalışmada kart ısınabilir; iyi havalandırın, güvenilir USB güç kaynağı
  kullanın.
- Kripto para madenciliği bulunduğunuz ülkede kısıtlanmış olabilir; yerel
  kurallara uyun.

## Teknik yapı

- `src/sha256.*` – optimize SHA-256 (midstate kullanılabilir sıkıştırma)
- `src/target.*` – nbits/zorluk → 256 bit hedef dönüşümü
- `src/miner.*` – midstate tabanlı nonce taraması ve pay kuyruğu
- `src/stratum.*` – WiFi + Stratum v1 istemcisi, job/merkle hesabı
- `src/ble_link.*` – NimBLE üzerinden NUS sunucusu ve JSON durum yayını
- `src/app.*` – kalıcı ayarlar, sayaçlar, ortak komut işleyici

Android uygulaması `android` altında; firmware yükleme çekirdeği
`esploader` Kotlin modülüdür. Host üzerinden gerçek cihaza yazma testi:

```bash
cd android
./gradlew :esploader:flashDevice -Pport=/dev/ttyACM0
```
