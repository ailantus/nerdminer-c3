#pragma once
// WiFi başlığı hedefe göre: ESP8266 çekirdeğinde adı ESP8266WiFi.h.
#if defined(ESP8266)
#include <ESP8266WiFi.h>
#else
#include <WiFi.h>
#endif
