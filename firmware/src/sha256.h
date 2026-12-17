#pragma once
#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

void sha256_init(uint32_t state[8]);
void sha256_compress(uint32_t state[8], const uint8_t block[64]);
void sha256_hash(const uint8_t *data, size_t len, uint8_t out[32]);

#ifdef __cplusplus
}
#endif
