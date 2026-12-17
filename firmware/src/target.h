#pragma once
#include <stdint.h>

void target_from_nbits(uint32_t nbits, uint8_t out[32]);
void target_from_difficulty(double diff, uint8_t out[32]);
