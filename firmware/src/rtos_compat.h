#pragma once
//
// ESP8266 için ESP32/FreeRTOS API'sinin küçük bir taklidi.
//
// ESP8266 Arduino çekirdeği tek işlevli (cooperative) çalıştığı için kilitler
// büyük ölçüde anlamsızdır; paylaşılan kuyruk ise basit bir halka tamponla
// karşılanır. Görev oluşturma (xTaskCreate) BİLEREK tanımlanmaz: ESP8266'da
// stratum_tick()/miner_tick() loop() tarafından çağrılır, unutulan bir
// xTaskCreate derleme hatası versin diye.
//
// Yalnızca ESP8266 hedefinde dahil edilmelidir.

#if defined(ESP8266)

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// --- kritik bölge / mutex --------------------------------------------------

using portMUX_TYPE = int;
#define portMUX_INITIALIZER_UNLOCKED 0
#define portENTER_CRITICAL(m) ((void)(m))
#define portEXIT_CRITICAL(m) ((void)(m))

using SemaphoreHandle_t = void *;
#define portMAX_DELAY 0xFFFFFFFFu

inline SemaphoreHandle_t xSemaphoreCreateMutex() { return (void *)1; }
inline int xSemaphoreTake(SemaphoreHandle_t, uint32_t) { return 1; }
inline int xSemaphoreGive(SemaphoreHandle_t) { return 1; }

// --- halka tampon kuyruk ---------------------------------------------------

#ifndef pdTRUE
#define pdTRUE 1
#endif
#ifndef pdFALSE
#define pdFALSE 0
#endif

struct RtQueue {
  size_t itemSize;
  size_t capacity;
  size_t count;
  size_t head;
  size_t tail;
  uint8_t *data;
};

using QueueHandle_t = RtQueue *;

inline QueueHandle_t xQueueCreate(size_t len, size_t itemSize) {
  if (!len || !itemSize)
    return nullptr;
  RtQueue *q = (RtQueue *)calloc(1, sizeof(RtQueue));
  if (!q)
    return nullptr;
  q->data = (uint8_t *)calloc(len, itemSize);
  if (!q->data) {
    free(q);
    return nullptr;
  }
  q->itemSize = itemSize;
  q->capacity = len;
  return q;
}

inline int xQueueSend(QueueHandle_t q, const void *item, uint32_t) {
  if (!q || !item || q->count >= q->capacity)
    return pdFALSE;
  memcpy(q->data + q->tail * q->itemSize, item, q->itemSize);
  q->tail = (q->tail + 1) % q->capacity;
  q->count++;
  return pdTRUE;
}

inline int xQueueReceive(QueueHandle_t q, void *out, uint32_t) {
  if (!q || !out || !q->count)
    return pdFALSE;
  memcpy(out, q->data + q->head * q->itemSize, q->itemSize);
  q->head = (q->head + 1) % q->capacity;
  q->count--;
  return pdTRUE;
}

#endif // ESP8266
