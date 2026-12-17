#pragma once
#include <Arduino.h>
#include <stdint.h>
#include <stddef.h>

#include "target.h"

#define FW_VERSION "1.0.0"
#define BLE_DEVICE_NAME "NerdMiner-C3"
#define LED_PIN 8
#define BUTTON_PIN 9
#define MAX_MERKLE_BRANCHES 16

// Bir stratum işi (job) için madencilikte gereken her şey.
struct MiningJob {
  bool valid;
  uint32_t seq;
  char job_id[48];
  uint32_t version;
  uint8_t prevhash[32];   // header byte düzeni (4 byte'lık kelimeler çevrilmiş)
  uint32_t ntime;
  uint32_t nbits;
  uint8_t merkle[32];
  uint8_t block_target[32];
  char extranonce2[17];
};

// Madenci -> stratum görevine giden bulunan pay.
struct ShareResult {
  uint32_t nonce;
  double difficulty;
  bool block;
  uint32_t seq;
  char job_id[48];
  char extranonce2[17];
  uint32_t ntime;
};

struct Config {
  char wifiSsid[33];
  char wifiPass[65];
  char poolHost[64];
  uint16_t poolPort;
  char btcAddress[96];
  char poolPass[32];
  bool miningEnabled;
};

struct AppSnapshot {
  uint64_t hashes;
  uint32_t shares;
  uint32_t valids;
  uint32_t rejects;
  uint32_t templates;
  uint32_t blocks;
  double bestDiff;
  double difficulty;
  uint32_t uptimeSec;
  float temperature;
  int8_t rssi;
  char ip[16];
  bool wifiConnected;
};

extern Config g_config;
extern volatile bool g_runtimeMining;
extern volatile bool g_rebootRequest;

enum AppCommandResult {
  APP_CMD_UNKNOWN = 0,
  APP_CMD_STATS,
  APP_CMD_OK,
  APP_CMD_REBOOT
};

// BLE ve seri konsol tarafından paylaşılan komut işleyici.
AppCommandResult app_command(const char *line);

void config_load();
void config_save();
void config_defaults();
void app_request_reboot();

void app_add_hashes(uint32_t n);
void app_set_best(double d);
void app_template();
void app_share_submitted();
void app_share_result(bool accepted, bool block);
void app_set_difficulty(double d);
AppSnapshot app_snapshot();

void target_from_difficulty(double diff, uint8_t out[32]);
size_t hex_to_bytes(const char *hex, uint8_t *out, size_t max);
void bytes_to_hex(const uint8_t *in, size_t len, char *out);
