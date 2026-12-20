#pragma once
#include "app.h"

void stratum_start();
// ESP8266: loop() tarafından her turda çağrılır (görev yok).
void stratum_tick();
bool stratum_connected();
double stratum_difficulty();
bool stratum_get_job(MiningJob *out);
uint32_t stratum_job_seq();
bool stratum_queue_share(const ShareResult &s);
uint32_t stratum_shares_submitted();
uint32_t stratum_shares_accepted();
uint32_t stratum_shares_rejected();
uint32_t stratum_blocks();
