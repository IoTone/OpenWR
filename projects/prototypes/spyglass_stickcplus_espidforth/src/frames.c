/*
 * frames.c — held frames in flash. See frames.h.
 *
 * Each 4 KB sector holds a 12-byte header (magic, sequence, frame number)
 * and one 1 024-byte frame. A new frame takes the sector of the lowest
 * sequence, so writes wear evenly and the newest 16 survive.
 *
 * Licensed under the Apache License, Version 2.0
 */
#include <string.h>

#include "esp_log.h"
#include "esp_partition.h"

#include "glass.h"
#include "frames.h"

static const char *TAG = "frames";

#define MAGIC   0x47595053u          /* "SPYG" */
#define SECTOR  4096

typedef struct { uint32_t magic, seq; int32_t number; } hdr_t;

static const esp_partition_t *s_part;
static hdr_t    s_hdr[FRAMES_MAX];   /* magic 0 = empty */
static uint32_t s_next_seq = 1;

bool frames_init(void)
{
    s_part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, 0x40, "frames");
    if (!s_part || s_part->size < FRAMES_MAX * SECTOR) { ESP_LOGE(TAG, "no frames partition"); s_part = NULL; return false; }
    for (int i = 0; i < FRAMES_MAX; i++) {
        hdr_t h;
        if (esp_partition_read(s_part, i * SECTOR, &h, sizeof h) != ESP_OK || h.magic != MAGIC) { s_hdr[i].magic = 0; continue; }
        s_hdr[i] = h;
        if (h.seq >= s_next_seq) s_next_seq = h.seq + 1;
    }
    ESP_LOGI(TAG, "%d held", frames_count());
    return true;
}

int frames_count(void)
{
    int n = 0;
    for (int i = 0; i < FRAMES_MAX; i++) if (s_hdr[i].magic == MAGIC) n++;
    return n;
}

static int slot_of(int number)
{
    for (int i = 0; i < FRAMES_MAX; i++) if (s_hdr[i].magic == MAGIC && s_hdr[i].number == number) return i;
    return -1;
}

bool frames_put(int number, const uint8_t *frame)
{
    if (!s_part) return false;
    int slot = slot_of(number);
    if (slot < 0) {                               /* an empty sector, else the oldest */
        uint32_t low = UINT32_MAX;
        for (int i = 0; i < FRAMES_MAX; i++) {
            if (s_hdr[i].magic != MAGIC) { slot = i; break; }
            if (s_hdr[i].seq < low) { low = s_hdr[i].seq; slot = i; }
        }
    }
    hdr_t h = { MAGIC, s_next_seq, number };
    s_hdr[slot].magic = 0;
    if (esp_partition_erase_range(s_part, slot * SECTOR, SECTOR) != ESP_OK) return false;
    if (esp_partition_write(s_part, slot * SECTOR + sizeof h, frame, FRAME_BYTES) != ESP_OK) return false;
    if (esp_partition_write(s_part, slot * SECTOR, &h, sizeof h) != ESP_OK) return false;   /* header last: a torn write stays empty */
    s_hdr[slot] = h;
    s_next_seq++;
    return true;
}

bool frames_get(int number, uint8_t *frame)
{
    int slot = slot_of(number);
    if (!s_part || slot < 0) return false;
    return esp_partition_read(s_part, slot * SECTOR + sizeof(hdr_t), frame, FRAME_BYTES) == ESP_OK;
}

int frames_newest(void)
{
    int best = -1;
    for (int i = 0; i < FRAMES_MAX; i++)
        if (s_hdr[i].magic == MAGIC && (best < 0 || s_hdr[i].seq > s_hdr[best].seq)) best = i;
    return best < 0 ? -1 : s_hdr[best].number;
}

int frames_older(int number)
{
    int cur = slot_of(number), best = -1;
    if (cur < 0) return frames_newest();
    for (int i = 0; i < FRAMES_MAX; i++)
        if (s_hdr[i].magic == MAGIC && s_hdr[i].seq < s_hdr[cur].seq && (best < 0 || s_hdr[i].seq > s_hdr[best].seq)) best = i;
    return best < 0 ? frames_newest() : s_hdr[best].number;
}

int frames_list(int *numbers, int cap)
{
    int n = 0;
    uint32_t after = 0;
    while (n < cap) {
        int best = -1;
        for (int i = 0; i < FRAMES_MAX; i++)
            if (s_hdr[i].magic == MAGIC && s_hdr[i].seq > after && (best < 0 || s_hdr[i].seq < s_hdr[best].seq)) best = i;
        if (best < 0) break;
        numbers[n++] = s_hdr[best].number;
        after = s_hdr[best].seq;
    }
    return n;
}

void frames_clear(void)
{
    if (!s_part) return;
    esp_partition_erase_range(s_part, 0, FRAMES_MAX * SECTOR);
    memset(s_hdr, 0, sizeof s_hdr);
}
