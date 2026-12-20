#include "miner.h"

#include <Arduino.h>
#include <math.h>
#include <string.h>

#if defined(ESP8266)
#include <esp8266_peri.h>  // RANDOM_REG32
#include "rtos_compat.h"
#else
#include <esp_random.h>
#endif

#include "sha256.h"
#include "stratum.h"

// Bitcoin header'ının ilk 64 byte'ı iş bazında sabittir (midstate).
// Her nonce için yalnızca 2 SHA-256 sıkıştırması gerekir.

static volatile uint32_t s_bestTop = 0xFFFFFFFFu;

// Hash'i Bitcoin'in gösterim sırasına (little-endian sayı) çevirmeden,
// hedefle (big-endian) karşılaştırır. -1: hash < hedef, 0: eşit, 1: büyük.
static inline int hash_le_cmp(const uint32_t h[8], const uint8_t target[32]) {
  int idx = 0;
  for (int i = 7; i >= 0; i--) {
    uint32_t w = h[i];
    for (int b = 0; b < 4; b++) {
      uint8_t byte = (uint8_t)(w >> (8 * b));
      uint8_t t = target[idx++];
      if (byte < t)
        return -1;
      if (byte > t)
        return 1;
    }
  }
  return 0;
}

// İlk 128 bit üzerinden yaklaşık zorluk: diff1_hedef / hash.
// d = hash'in en anlamlı 128 biti, hash ~= d * 2^128,
// diff1 = 0xFFFF * 2^208  =>  diff = 0xFFFF * 2^80 / d.
static double hash_difficulty(const uint32_t h[8]) {
  double d = 0.0;
  for (int i = 7; i >= 4; i--) {
    uint32_t w = h[i];
    for (int b = 0; b < 4; b++)
      d = d * 256.0 + (double)((w >> (8 * b)) & 0xff);
  }
  if (d <= 0.0)
    return 1e18;
  return (65535.0 * 1208925819614629174706176.0) / d; // 65535 * 2^80
}

static inline uint32_t rand_u32() {
#if defined(ESP8266)
  return RANDOM_REG32;
#else
  return esp_random();
#endif
}

static void queue_share(const MiningJob &job, uint32_t nonce, double diff, bool block) {
  ShareResult sr;
  memset(&sr, 0, sizeof(sr));
  sr.nonce = nonce;
  sr.difficulty = diff;
  sr.block = block;
  sr.seq = job.seq;
  sr.ntime = job.ntime;
  strncpy(sr.job_id, job.job_id, sizeof(sr.job_id) - 1);
  strncpy(sr.extranonce2, job.extranonce2, sizeof(sr.extranonce2) - 1);
  if (!stratum_queue_share(sr))
    Serial.println("[miner] pay kuyruğu dolu, pay atlandı");
}

// ---------------------------------------------------------------------------
// İş hazırlığı: midstate ve sabit bloklar (iş başına bir kez hesaplanır)
// ---------------------------------------------------------------------------

static MiningJob s_job;      // üzerinde çalışılan iş
static bool s_ready = false; // job_prepare çağrıldı mı
static uint32_t s_nonce = 0;
static uint32_t s_mid[8];
static uint8_t s_blk2[64];
static uint8_t s_blk3[64];
static uint8_t s_shareTarget[32];

static void job_prepare(const MiningJob &job) {
  uint8_t header[80];
  memcpy(header, &job.version, 4);
  memcpy(header + 4, job.prevhash, 32);
  memcpy(header + 36, job.merkle, 32);
  memcpy(header + 68, &job.ntime, 4);
  memcpy(header + 72, &job.nbits, 4);
  memset(header + 76, 0, 4);

  sha256_init(s_mid);
  sha256_compress(s_mid, header); // ilk 64 byte

  // İkinci blok: header[64..79] + padding (80 byte = 640 bit)
  memcpy(s_blk2, header + 64, 16);
  s_blk2[16] = 0x80;
  memset(s_blk2 + 17, 0, 47);
  s_blk2[62] = 0x02;
  s_blk2[63] = 0x80;

  // İkinci SHA-256'nın girdisi 32 byte: 32 + padding (256 bit)
  memset(s_blk3, 0, sizeof(s_blk3));
  s_blk3[32] = 0x80;
  s_blk3[62] = 0x01;
  s_blk3[63] = 0x00;

  target_from_difficulty(stratum_difficulty(), s_shareTarget);

  s_job = job;
  s_nonce = rand_u32();
  s_ready = true;
}

// Verilen sayıda hash üretir. İş her çağrı başında hazırlanmış olmalıdır.
static void mine_chunk(uint32_t count) {
  const MiningJob &job = s_job;

  for (uint32_t i = 0; i < count; i++) {
    uint32_t n = s_nonce++;
    memcpy(s_blk2 + 12, &n, 4);

    uint32_t s1[8];
    memcpy(s1, s_mid, sizeof(s1));
    sha256_compress(s1, s_blk2);

    for (int j = 0; j < 8; j++) {
      uint32_t v = s1[j];
      s_blk3[4 * j] = (uint8_t)(v >> 24);
      s_blk3[4 * j + 1] = (uint8_t)(v >> 16);
      s_blk3[4 * j + 2] = (uint8_t)(v >> 8);
      s_blk3[4 * j + 3] = (uint8_t)v;
    }

    uint32_t s2[8];
    sha256_init(s2);
    sha256_compress(s2, s_blk3);

    uint32_t top = __builtin_bswap32(s2[7]);
    if (top < s_bestTop) {
      s_bestTop = top;
      app_set_best(hash_difficulty(s2));
    }

    if (hash_le_cmp(s2, job.block_target) <= 0) {
      queue_share(job, n, hash_difficulty(s2), true);
    } else if (hash_le_cmp(s2, s_shareTarget) <= 0) {
      queue_share(job, n, hash_difficulty(s2), false);
    }
  }
  app_add_hashes(count);
}

#if defined(ESP8266)

// ESP8266'da görev yok: her tick'te sınırlı sayıda hash üretilir ki WiFi ve
// bekleyen TCP işlemleri aksamasın.
void miner_tick() {
  MiningJob job;
  if (!g_runtimeMining || !stratum_get_job(&job)) {
    s_ready = false;
    return;
  }
  if (!s_ready || job.seq != s_job.seq) {
    job_prepare(job);
    Serial.printf("[miner] yeni iş: %s (hedef diff: %.6f)\n", job.job_id,
                  stratum_difficulty());
  }
  if (!g_runtimeMining || !stratum_connected() || stratum_job_seq() != s_job.seq)
    return;
  mine_chunk(1024);
}

void miner_start() { /* görev yok, miner_tick() loop() tarafından çağrılır */ }

#else // ESP32 / ESP32-C3

static TaskHandle_t s_task = nullptr;

static void mine_job(const MiningJob &job) {
  job_prepare(job);
  while (g_runtimeMining && stratum_connected() && stratum_job_seq() == s_job.seq) {
    mine_chunk(1024);
    vTaskDelay(1); // BLE/WiFi ve idle görevlerine CPU ver
  }
}

static void miner_task(void *) {
  MiningJob job;
  uint32_t lastSeq = 0xFFFFFFFFu;
  for (;;) {
    if (!g_runtimeMining || !stratum_get_job(&job)) {
      vTaskDelay(pdMS_TO_TICKS(100));
      continue;
    }
    if (job.seq != lastSeq) {
      lastSeq = job.seq;
      Serial.printf("[miner] yeni iş: %s (hedef diff: %.6f)\n", job.job_id,
                    stratum_difficulty());
    }
    mine_job(job);
  }
}

void miner_start() {
  xTaskCreate(miner_task, "miner", 4096, nullptr, 1, &s_task);
}

#endif // ESP8266
