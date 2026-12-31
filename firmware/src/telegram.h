#pragma once

// Telegram bildirimi: kart kendisi api.telegram.org'a HTTPS ile mesaj gonderir
// (acik kalan bilgisayar/sunucu gerekmez). Ayarlar g_config icinde:
//   tgToken, tgChatId, tgIntervalMin (0 = kapali)
// Komutlar: tg <token>|<chat_id>[|<dakika>]  ·  tg off  ·  tg test
bool telegram_enabled();
bool telegram_send(const char *text);
void telegram_request_test();
void telegram_tick();
