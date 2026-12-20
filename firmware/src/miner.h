#pragma once
#include "app.h"

void miner_start();
// ESP8266: loop() tarafından her turda çağrılır (görev yok).
void miner_tick();
