#pragma once

// OTA (Over-The-Air) yazılım güncelleme:
//  - ArduinoOTA: PlatformIO/Arduino IDE ile WiFi üzerinden yükleme (port 3232, şifre: nerdminer)
//  - HTTP OTA: http://<kart-ip>/update sayfasındaki formdan .bin yükleme (ble_link.cpp)
void ota_start();
void ota_tick();
void ota_bin_tick();
