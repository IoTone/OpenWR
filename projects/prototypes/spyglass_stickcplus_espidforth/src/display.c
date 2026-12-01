/*
 * display.c — the status screen. See display.h.
 *
 * The screen is composed in 16-pixel bands: each band is drawn whole into a
 * line buffer and sent in one SPI transfer, so a redraw never flickers.
 * Text is the classic 5x7 font scaled up to the largest size that fits the
 * 135-pixel width.
 *
 * The StickC Plus powers the panel and its backlight from an AXP192 (I2C
 * 0x34, SDA 21 / SCL 22): nothing lights until LDO2/LDO3 are switched on.
 * EXTEN is switched on too; it feeds the Grove port's 5 V, which the Glass
 * runs from. A board without the AXP192 (Plus2 layout) gets its backlight
 * on GPIO27.
 *
 * Licensed under the Apache License, Version 2.0
 */
#include <string.h>
#include <stdio.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_log.h"
#include "esp_heap_caps.h"
#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "driver/i2c_master.h"

#include "glass.h"
#include "display.h"

static const char *TAG = "disp";

#define W 135
#define H 240
#define BAND 16
#define PIN_MOSI 15
#define PIN_SCLK 13
#define PIN_CS   5

/* RGB565: the glass palette of the UX spec */
#define C_BG     0x0000
#define C_FOG    0xF7BE
#define C_MOSS   0x7E54
#define C_ALP    0xF44C
#define C_GLA    0x7DBA
#define C_HEAD   0xF507
#define C_HIVIS  0xFE87
#define C_DIM    0xAD95

static const uint8_t FONT[95][5] = {
    {0x00,0x00,0x00,0x00,0x00},{0x00,0x00,0x5F,0x00,0x00},{0x00,0x07,0x00,0x07,0x00},{0x14,0x7F,0x14,0x7F,0x14},
    {0x24,0x2A,0x7F,0x2A,0x12},{0x23,0x13,0x08,0x64,0x62},{0x36,0x49,0x56,0x20,0x50},{0x00,0x08,0x07,0x03,0x00},
    {0x00,0x1C,0x22,0x41,0x00},{0x00,0x41,0x22,0x1C,0x00},{0x2A,0x1C,0x7F,0x1C,0x2A},{0x08,0x08,0x3E,0x08,0x08},
    {0x00,0x80,0x70,0x30,0x00},{0x08,0x08,0x08,0x08,0x08},{0x00,0x00,0x60,0x60,0x00},{0x20,0x10,0x08,0x04,0x02},
    {0x3E,0x51,0x49,0x45,0x3E},{0x00,0x42,0x7F,0x40,0x00},{0x72,0x49,0x49,0x49,0x46},{0x21,0x41,0x49,0x4D,0x33},
    {0x18,0x14,0x12,0x7F,0x10},{0x27,0x45,0x45,0x45,0x39},{0x3C,0x4A,0x49,0x49,0x31},{0x41,0x21,0x11,0x09,0x07},
    {0x36,0x49,0x49,0x49,0x36},{0x46,0x49,0x49,0x29,0x1E},{0x00,0x00,0x14,0x00,0x00},{0x00,0x40,0x34,0x00,0x00},
    {0x00,0x08,0x14,0x22,0x41},{0x14,0x14,0x14,0x14,0x14},{0x00,0x41,0x22,0x14,0x08},{0x02,0x01,0x59,0x09,0x06},
    {0x3E,0x41,0x5D,0x59,0x4E},{0x7C,0x12,0x11,0x12,0x7C},{0x7F,0x49,0x49,0x49,0x36},{0x3E,0x41,0x41,0x41,0x22},
    {0x7F,0x41,0x41,0x41,0x3E},{0x7F,0x49,0x49,0x49,0x41},{0x7F,0x09,0x09,0x09,0x01},{0x3E,0x41,0x41,0x51,0x73},
    {0x7F,0x08,0x08,0x08,0x7F},{0x00,0x41,0x7F,0x41,0x00},{0x20,0x40,0x41,0x3F,0x01},{0x7F,0x08,0x14,0x22,0x41},
    {0x7F,0x40,0x40,0x40,0x40},{0x7F,0x02,0x1C,0x02,0x7F},{0x7F,0x04,0x08,0x10,0x7F},{0x3E,0x41,0x41,0x41,0x3E},
    {0x7F,0x09,0x09,0x09,0x06},{0x3E,0x41,0x51,0x21,0x5E},{0x7F,0x09,0x19,0x29,0x46},{0x26,0x49,0x49,0x49,0x32},
    {0x03,0x01,0x7F,0x01,0x03},{0x3F,0x40,0x40,0x40,0x3F},{0x1F,0x20,0x40,0x20,0x1F},{0x3F,0x40,0x38,0x40,0x3F},
    {0x63,0x14,0x08,0x14,0x63},{0x03,0x04,0x78,0x04,0x03},{0x61,0x59,0x49,0x4D,0x43},{0x00,0x7F,0x41,0x41,0x41},
    {0x02,0x04,0x08,0x10,0x20},{0x00,0x41,0x41,0x41,0x7F},{0x04,0x02,0x01,0x02,0x04},{0x40,0x40,0x40,0x40,0x40},
    {0x00,0x03,0x07,0x08,0x00},{0x20,0x54,0x54,0x78,0x40},{0x7F,0x28,0x44,0x44,0x38},{0x38,0x44,0x44,0x44,0x28},
    {0x38,0x44,0x44,0x28,0x7F},{0x38,0x54,0x54,0x54,0x18},{0x00,0x08,0x7E,0x09,0x02},{0x18,0xA4,0xA4,0x9C,0x78},
    {0x7F,0x08,0x04,0x04,0x78},{0x00,0x44,0x7D,0x40,0x00},{0x20,0x40,0x40,0x3D,0x00},{0x7F,0x10,0x28,0x44,0x00},
    {0x00,0x41,0x7F,0x40,0x00},{0x7C,0x04,0x78,0x04,0x78},{0x7C,0x08,0x04,0x04,0x78},{0x38,0x44,0x44,0x44,0x38},
    {0xFC,0x18,0x24,0x24,0x18},{0x18,0x24,0x24,0x18,0xFC},{0x7C,0x08,0x04,0x04,0x08},{0x48,0x54,0x54,0x54,0x24},
    {0x04,0x04,0x3F,0x44,0x24},{0x3C,0x40,0x40,0x20,0x7C},{0x1C,0x20,0x40,0x20,0x1C},{0x3C,0x40,0x30,0x40,0x3C},
    {0x44,0x28,0x10,0x28,0x44},{0x4C,0x90,0x90,0x90,0x7C},{0x44,0x64,0x54,0x4C,0x44},{0x00,0x08,0x36,0x41,0x00},
    {0x00,0x00,0x77,0x00,0x00},{0x00,0x41,0x36,0x08,0x00},{0x02,0x01,0x02,0x04,0x02},
};

typedef enum { BL_OFF, BL_AXP, BL_GPIO } bl_t;

static spi_device_handle_t s_spi;
static i2c_master_dev_handle_t s_axp;
static int       s_dc = 23;
static bl_t      s_bl = BL_OFF;
static uint16_t *s_band;                  /* W x BAND, DMA-capable */
static int       s_y0;                    /* top of the band being composed */
static const char *s_version = "";

/* what to show; written by any task, read by display_render */
static volatile screen_t s_screen = SCR_ADV;
static volatile bool     s_dirty = true;
static volatile int      s_number, s_bytes, s_total = 1, s_rssi, s_held;
static char     s_err1[12], s_err2[12];
static uint8_t  s_preview[FRAME_BYTES];
static int      s_bat = -1;

/* ---- power ------------------------------------------------------------- */

static bool axp_init(void)
{
    i2c_master_bus_config_t bc = {
        .i2c_port = I2C_NUM_0, .sda_io_num = 21, .scl_io_num = 22,
        .clk_source = I2C_CLK_SRC_DEFAULT, .glitch_ignore_cnt = 7, .flags.enable_internal_pullup = true,
    };
    i2c_master_bus_handle_t bus;
    if (i2c_new_master_bus(&bc, &bus) != ESP_OK) return false;
    if (i2c_master_probe(bus, 0x34, 50) != ESP_OK) { i2c_del_master_bus(bus); return false; }
    i2c_device_config_t dc = { .dev_addr_length = I2C_ADDR_BIT_LEN_7, .device_address = 0x34, .scl_speed_hz = 400000 };
    if (i2c_master_bus_add_device(bus, &dc, &s_axp) != ESP_OK) return false;
    uint8_t reg = 0x12, v = 0;
    i2c_master_transmit_receive(s_axp, &reg, 1, &v, 1, 50);
    /* as M5's AXP192::begin: LDO2 (backlight) and LDO3 (panel) at 3.0 V,
     * then DCDC1, LDO2, LDO3 and EXTEN on */
    const uint8_t w1[] = { 0x28, 0xCC };
    const uint8_t w2[] = { 0x12, (uint8_t)(v | 0x4D) };
    i2c_master_transmit(s_axp, w1, 2, 50);
    i2c_master_transmit(s_axp, w2, 2, 50);
    ESP_LOGI(TAG, "AXP192: power control was 0x%02x, now 0x%02x", v, w2[1]);
    return true;
}

/* Battery percent from its voltage (12 bits, 1.1 mV a step): 3.3 V empty, 4.15 V full */
int display_battery(void)
{
    if (!s_axp) return -1;
    uint8_t reg = 0x78, b[2] = { 0, 0 };
    if (i2c_master_transmit_receive(s_axp, &reg, 1, b, 2, 50) != ESP_OK) return -1;
    int mv = ((b[0] << 4) | (b[1] & 0x0F)) * 11 / 10;
    int pct = (mv - 3300) * 100 / (4150 - 3300);
    return pct < 0 ? 0 : pct > 100 ? 100 : pct;
}

/* ---- ST7789 ------------------------------------------------------------ */

static void lcd_send(bool data, const void *buf, size_t len)
{
    if (!len) return;
    gpio_set_level(s_dc, data);
    spi_transaction_t t = { .length = len * 8, .tx_buffer = buf };
    spi_device_polling_transmit(s_spi, &t);
}

static void lcd_cmd(uint8_t c, const uint8_t *d, size_t n)
{
    lcd_send(false, &c, 1);
    if (n) lcd_send(true, d, n);
}

/* portrait: 135 wide, panel offsets 52 / 40 */
static void lcd_window(int x0, int y0, int x1, int y1)
{
    x0 += 52; x1 += 52; y0 += 40; y1 += 40;
    uint8_t ca[] = { x0 >> 8, x0 & 255, x1 >> 8, x1 & 255 };
    uint8_t ra[] = { y0 >> 8, y0 & 255, y1 >> 8, y1 & 255 };
    lcd_cmd(0x2A, ca, 4);
    lcd_cmd(0x2B, ra, 4);
    lcd_cmd(0x2C, NULL, 0);
}

/* ---- drawing into the current band ------------------------------------- */

static void rect(int x, int y, int w, int h, uint16_t c)
{
    uint16_t be = (uint16_t)(c >> 8 | c << 8);
    int ya = y < s_y0 ? s_y0 : y, yb = y + h > s_y0 + BAND ? s_y0 + BAND : y + h;
    int xa = x < 0 ? 0 : x, xb = x + w > W ? W : x + w;
    for (int yy = ya; yy < yb; yy++)
        for (int xx = xa; xx < xb; xx++) s_band[(yy - s_y0) * W + xx] = be;
}

static void text(int x, int y, int scale, uint16_t c, const char *s)
{
    if (y >= s_y0 + BAND || y + 8 * scale <= s_y0) return;
    for (; *s; s++, x += 6 * scale) {
        int ch = (unsigned char)*s;
        if (ch < 32 || ch > 126) ch = '?';
        const uint8_t *g = FONT[ch - 32];
        for (int col = 0; col < 5; col++)
            for (int bit = 0; bit < 8; bit++)
                if (g[col] >> bit & 1) rect(x + col * scale, y + bit * scale, scale, scale, c);
    }
}

/* centred, at the largest scale up to max that fits the width; returns the height used */
static int fit(int y, int max, uint16_t c, const char *s)
{
    int n = (int)strlen(s), scale = max;
    if (!n) return 0;
    while (scale > 1 && n * 6 * scale - scale > W) scale--;
    text((W - (n * 6 * scale - scale)) / 2, y, scale, c, s);
    return 8 * scale;
}

static void preview(int y)
{
    uint16_t be = (uint16_t)(C_FOG >> 8 | (uint16_t)(C_FOG << 8));
    for (int yy = (y < s_y0 ? s_y0 : y); yy < y + GLASS_PX_H && yy < s_y0 + BAND; yy++) {
        const uint8_t *row = s_preview + (yy - y) * (GLASS_PX_W / 8);
        for (int x = 0; x < GLASS_PX_W; x++)
            if (row[x >> 3] & (0x80 >> (x & 7))) s_band[(yy - s_y0) * W + x + 3] = be;
    }
}

static void compose(screen_t scr)
{
    char a[24], b[32];
    snprintf(a, sizeof a, "#%d", (int)s_number);
    if (s_bat >= 0) snprintf(b, sizeof b, "BAT %d%%", s_bat); else snprintf(b, sizeof b, "USB");
    switch (scr) {
    case SCR_ADV:
        fit(10, 2, C_FOG, "SPYGLASS");
        fit(64, 2, C_HEAD, "WAITING");
        fit(86, 2, C_HEAD, "FOR AURA");
        fit(194, 2, C_DIM, b);
        snprintf(a, sizeof a, "v%s", s_version);
        fit(216, 2, C_DIM, a);
        break;
    case SCR_LINKED:
        fit(10, 3, C_MOSS, "LINKED");
        snprintf(a, sizeof a, "%d dBm", (int)s_rssi);
        text(6, 62, 2, C_FOG, a);
        text(6, 86, 2, C_FOG, b);
        snprintf(a, sizeof a, "HELD %d", (int)s_held);
        text(6, 110, 2, C_FOG, a);
        text(6, 194, 2, C_DIM, "A shutter");
        text(6, 216, 2, C_DIM, "B older");
        break;
    case SCR_CAPTURE:
        fit(10, 3, C_ALP, "CAPTURE");
        fit(70, 6, C_FOG, a);
        break;
    case SCR_RX: {
        int total = s_total > 0 ? s_total : 1, bytes = s_bytes > total ? total : s_bytes;
        snprintf(b, sizeof b, "RX %d/%d", (bytes + 109) / 110, (total + 109) / 110);
        fit(10, 3, C_ALP, b);
        snprintf(b, sizeof b, "%d%%", bytes * 100 / total);
        fit(56, 6, C_FOG, b);
        rect(10, 126, 115, 20, C_ALP);
        rect(12, 128, 111, 16, C_BG);
        rect(12, 128, 111 * bytes / total, 16, C_ALP);
        fit(170, 3, C_DIM, a);
        break;
    }
    case SCR_DRAWING:
        fit(10, 4, C_GLA, "TO");
        fit(46, 4, C_GLA, "GLASS");
        fit(104, 6, C_FOG, a);
        break;
    case SCR_SHOWN:
        fit(10, 2, C_MOSS, "ON GLASS");
        fit(40, 6, C_FOG, a);
        preview(112);
        snprintf(a, sizeof a, "HELD %d", (int)s_held);
        fit(216, 2, C_DIM, a);
        break;
    case SCR_ERROR:
        fit(10, 4, C_HIVIS, s_err1);
        fit(46, 4, C_HIVIS, s_err2);
        snprintf(a, sizeof a, "HELD %d", (int)s_held);
        text(6, 110, 2, C_FOG, a);
        text(6, 216, 2, C_DIM, "B older");
        break;
    }
}

void display_render(void)
{
    static int ticks;
    if (s_bl == BL_OFF || !s_band) return;
    if (++ticks >= 200 || s_bat < 0) {                 /* battery every ~10 s */
        ticks = 0;
        int bat = display_battery();
        if (bat != s_bat) { s_bat = bat; s_dirty = true; }
    }
    if (!s_dirty) return;
    s_dirty = false;
    screen_t scr = s_screen;
    for (s_y0 = 0; s_y0 < H; s_y0 += BAND) {
        memset(s_band, 0, W * BAND * 2);
        compose(scr);
        lcd_window(0, s_y0, W - 1, s_y0 + BAND - 1);
        lcd_send(true, s_band, W * BAND * 2);
    }
}

void     display_screen(screen_t s) { if (s_screen != s) { s_screen = s; s_dirty = true; } }
screen_t display_current(void) { return s_screen; }
void     display_number(int n) { if (s_number != n) { s_number = n; s_dirty = true; } }
void     display_progress(int bytes, int total) { s_bytes = bytes; s_total = total; s_dirty = true; }

void display_info(int rssi, int held)
{
    if (rssi != s_rssi || held != s_held) { s_rssi = rssi; s_held = held; s_dirty = true; }
}

void display_error(const char *line1, const char *line2)
{
    strncpy(s_err1, line1, sizeof s_err1 - 1);
    strncpy(s_err2, line2, sizeof s_err2 - 1);
    s_screen = SCR_ERROR;
    s_dirty = true;
}

void display_preview(const uint8_t *frame)
{
    memcpy(s_preview, frame, FRAME_BYTES);
    s_dirty = true;
}

bool display_init(const char *version)
{
    s_version = version;
    if (axp_init()) {
        s_bl = BL_AXP;
        s_dc = 23;                                   /* StickC Plus: DC 23, RST 18 */
        gpio_set_direction(18, GPIO_MODE_OUTPUT);
        gpio_set_level(18, 0); vTaskDelay(pdMS_TO_TICKS(10)); gpio_set_level(18, 1);
    } else {
        s_bl = BL_GPIO;
        s_dc = 14;                                   /* Plus2 layout: DC 14, RST 12, backlight 27 */
        gpio_set_direction(12, GPIO_MODE_OUTPUT);
        gpio_set_level(12, 0); vTaskDelay(pdMS_TO_TICKS(10)); gpio_set_level(12, 1);
    }
    vTaskDelay(pdMS_TO_TICKS(20));
    gpio_set_direction(s_dc, GPIO_MODE_OUTPUT);

    spi_bus_config_t bus = { .mosi_io_num = PIN_MOSI, .miso_io_num = -1, .sclk_io_num = PIN_SCLK,
                             .quadwp_io_num = -1, .quadhd_io_num = -1, .max_transfer_sz = W * BAND * 2 + 16 };
    if (spi_bus_initialize(SPI2_HOST, &bus, SPI_DMA_CH_AUTO) != ESP_OK) { s_bl = BL_OFF; return false; }
    spi_device_interface_config_t dev = { .clock_speed_hz = 26 * 1000 * 1000, .mode = 0, .spics_io_num = PIN_CS, .queue_size = 1 };
    if (spi_bus_add_device(SPI2_HOST, &dev, &s_spi) != ESP_OK) { s_bl = BL_OFF; return false; }
    s_band = heap_caps_malloc(W * BAND * 2, MALLOC_CAP_DMA);
    if (!s_band) { s_bl = BL_OFF; return false; }

    lcd_cmd(0x01, NULL, 0); vTaskDelay(pdMS_TO_TICKS(150));      /* software reset */
    lcd_cmd(0x11, NULL, 0); vTaskDelay(pdMS_TO_TICKS(120));      /* sleep out */
    const uint8_t colmod = 0x55, madctl = 0x00;                  /* RGB565; portrait */
    lcd_cmd(0x3A, &colmod, 1);
    lcd_cmd(0x36, &madctl, 1);
    lcd_cmd(0x21, NULL, 0);                                      /* the panel wants inversion on */
    lcd_cmd(0x13, NULL, 0);
    s_dirty = true;
    display_render();
    lcd_cmd(0x29, NULL, 0);                                      /* display on */

    if (s_bl == BL_GPIO) { gpio_set_direction(27, GPIO_MODE_OUTPUT); gpio_set_level(27, 1); }
    ESP_LOGI(TAG, "screen up (%s)", s_bl == BL_AXP ? "AXP192" : "GPIO27 backlight");
    return true;
}
