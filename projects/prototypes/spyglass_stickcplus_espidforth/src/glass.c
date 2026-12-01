/*
 * glass.c — the Unit Glass over I2C. See glass.h.
 *
 * Register protocol, from M5Stack's M5Unit-GLASS library and the unit's
 * internal firmware:
 *   0x00 [1]                 clear the frame memory and refresh
 *   0x10 [1]                 show: push the frame memory to the panel
 *   0x90 [lo hi byte]        one byte of the picture buffer at index lo|hi<<8;
 *                            index 0 zeroes the whole buffer first (1 088 bytes)
 *   0xB0 [x y w h mode]      draw the picture buffer into the frame memory;
 *                            mode 1 = a set bit is a lit pixel
 *   0xD0 / 0xD1              read a button
 *   0xFE                     read the firmware version
 * Clear and show are flags the STM32 handles in its main loop, one at a
 * time, so each is followed by a short wait.
 *
 * Because index 0 zeroes the buffer, only non-zero bytes need sending.
 *
 * Licensed under the Apache License, Version 2.0
 */
#include <string.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "driver/i2c_master.h"

#include "glass.h"

static const char *TAG = "glass";

#define PIN_SDA   32
#define PIN_SCL   33
#define ADDR      0x3D
#define TMO_MS    50

static i2c_master_bus_handle_t s_bus;
static i2c_master_dev_handle_t s_dev;
static bool s_ok;
static int  s_fw = -1;
static int  s_last_ms;

static bool tx(const uint8_t *b, size_t n)
{
    return i2c_master_transmit(s_dev, b, n, TMO_MS) == ESP_OK;
}

static bool probe(void)
{
    if (!s_bus) return false;
    s_ok = i2c_master_probe(s_bus, ADDR, TMO_MS) == ESP_OK;
    if (s_ok && s_fw < 0) {
        uint8_t reg = 0xFE, v = 0;
        if (i2c_master_transmit(s_dev, &reg, 1, TMO_MS) == ESP_OK &&
            i2c_master_receive(s_dev, &v, 1, TMO_MS) == ESP_OK) s_fw = v;
    }
    return s_ok;
}

bool glass_init(void)
{
    i2c_master_bus_config_t bc = {
        .i2c_port = I2C_NUM_1, .sda_io_num = PIN_SDA, .scl_io_num = PIN_SCL,
        .clk_source = I2C_CLK_SRC_DEFAULT, .glitch_ignore_cnt = 7, .flags.enable_internal_pullup = true,
    };
    if (i2c_new_master_bus(&bc, &s_bus) != ESP_OK) { s_bus = NULL; return false; }
    i2c_device_config_t dc = { .dev_addr_length = I2C_ADDR_BIT_LEN_7, .device_address = ADDR, .scl_speed_hz = 100000 };
    if (i2c_master_bus_add_device(s_bus, &dc, &s_dev) != ESP_OK) return false;
    vTaskDelay(pdMS_TO_TICKS(250));              /* the STM32 holds the panel in reset for 200 ms */
    bool ok = probe();
    ESP_LOGI(TAG, "%s (fw %d)", ok ? "found" : "not found", s_fw);
    return ok;
}

bool glass_present(void) { return s_ok || probe(); }
int  glass_fw(void) { return s_fw; }
int  glass_last_ms(void) { return s_last_ms; }

bool glass_clear(void)
{
    if (!glass_present()) return false;
    const uint8_t c[] = { 0x00, 0x01 };
    bool ok = tx(c, 2);
    vTaskDelay(pdMS_TO_TICKS(40));
    if (!ok) s_ok = false;
    return ok;
}

bool glass_show(const uint8_t *frame)
{
    if (!glass_present()) return false;
    int64_t t0 = esp_timer_get_time();
    bool ok = true;
    for (int page = 0; page < GLASS_PX_H / 8 && ok; page++)
        for (int col = 0; col < GLASS_PX_W && ok; col++) {
            uint8_t v = 0;
            for (int m = 0; m < 8; m++)
                if (frame[(page * 8 + m) * (GLASS_PX_W / 8) + (col >> 3)] & (0x80 >> (col & 7))) v |= (uint8_t)(1 << m);
            int idx = page * GLASS_PX_W + col;
            if (v == 0 && idx != 0) continue;    /* index 0 always goes: it zeroes the buffer */
            const uint8_t w[] = { 0x90, (uint8_t)(idx & 0xFF), (uint8_t)(idx >> 8), v };
            ok = tx(w, 4);
        }
    if (ok) {
        const uint8_t draw[] = { 0xB0, 0, 0, GLASS_PX_W, GLASS_PX_H, 1 };
        ok = tx(draw, 6);
        vTaskDelay(pdMS_TO_TICKS(20));
    }
    if (ok) {
        const uint8_t show[] = { 0x10, 0x01 };
        ok = tx(show, 2);
        vTaskDelay(pdMS_TO_TICKS(40));
    }
    s_last_ms = (int)((esp_timer_get_time() - t0) / 1000);
    if (!ok) { s_ok = false; ESP_LOGW(TAG, "write failed"); }
    return ok;
}

int glass_key(int which)
{
    if (!glass_present()) return -1;
    uint8_t reg = which ? 0xD1 : 0xD0, v = 0;
    if (i2c_master_transmit(s_dev, &reg, 1, TMO_MS) != ESP_OK) return -1;      /* a repeated start is not answered */
    if (i2c_master_receive(s_dev, &v, 1, TMO_MS) != ESP_OK) return -1;
    return v;
}
