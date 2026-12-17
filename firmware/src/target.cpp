#include "target.h"

#include <string.h>

// Bitcoin difficulty-1 hedefi (big-endian).
static const uint32_t DIFF1[8] = {0x00000000u, 0xFFFF0000u, 0, 0, 0, 0, 0, 0};

void target_from_nbits(uint32_t nbits, uint8_t out[32]) {
  memset(out, 0, 32);
  if (nbits & 0x00800000u)
    return; // negatif hedef geçersiz
  int exp = (int)(nbits >> 24);
  uint32_t mant = nbits & 0x007fffffu;
  int shift = exp - 3;
  for (int i = 0; i < 3; i++) {
    int idx = 31 - shift - i;
    if (idx >= 0 && idx < 32)
      out[idx] = (uint8_t)(mant >> (8 * i));
  }
}

void target_from_difficulty(double diff, uint8_t out[32]) {
  if (!(diff > 0.0) || diff < 1e-9)
    diff = 1e-9;

  uint32_t t[8];
  if (diff < 1.0) {
    double numd = diff * 4294967296.0;
    if (numd < 1.0)
      numd = 1.0;
    if (numd > 4294967295.0)
      numd = 4294967295.0;
    uint32_t num = (uint32_t)numd;

    // (DIFF1 << 32) / num, ardından 256 bitlik sonucu al.
    uint32_t A[9];
    memcpy(A, DIFF1, sizeof(DIFF1));
    A[8] = 0;
    uint32_t Q[9];
    uint64_t rem = 0;
    for (int i = 0; i < 9; i++) {
      uint64_t cur = (rem << 32) | A[i];
      Q[i] = (uint32_t)(cur / num);
      rem = cur % num;
    }
    memcpy(t, &Q[1], sizeof(t));
  } else {
    uint32_t num = diff >= 4294967295.0 ? 0xFFFFFFFFu : (uint32_t)(diff + 0.5);
    if (!num)
      num = 1;
    uint64_t rem = 0;
    for (int i = 0; i < 8; i++) {
      uint64_t cur = (rem << 32) | DIFF1[i];
      t[i] = (uint32_t)(cur / num);
      rem = cur % num;
    }
  }

  for (int i = 0; i < 8; i++) {
    out[4 * i] = (uint8_t)(t[i] >> 24);
    out[4 * i + 1] = (uint8_t)(t[i] >> 16);
    out[4 * i + 2] = (uint8_t)(t[i] >> 8);
    out[4 * i + 3] = (uint8_t)t[i];
  }
}
