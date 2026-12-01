/*
 * main.c — Spyglass on an M5StickC Plus (ESP32-PICO-D4) with a Unit Glass.
 *
 * Spyglass receives 128x64 1-bit frames over BLE and shows them on the
 * transparent Glass; the Stick's own screen shows progress and status. The
 * console is on the USB-UART bridge (UART0) and over BLE (Nordic UART), the
 * same ok> prompt either way. SwitchbackXR drives it with these words:
 *
 *   cap!       ( n -- )          a capture was taken; the Stick shows CAPTURE #n
 *   img-begin  ( n -- )          start frame n
 *   img-hex!   ( c-addr u -- )   append bytes given as hex (110 a line fits)
 *   img-end    ( -- )            check, keep in flash, draw on the Glass
 *                                -> img: shown N T ms | img: short K | img: no glass N
 *   img-show   ( n -- )          put a held frame back on the Glass
 *   img.       ( -- )            img: 8 9 10 ...   held frames, oldest first
 *   img-clear  ( -- )            forget the held frames
 *   stat.      ( -- )            stat: bat B glass G fw F held H shown S v0.1.0
 *   glass-test ( -- )            a border and diagonals, to check the Glass
 *   beep       ( -- )
 *
 * A frame is 1 024 bytes, row-major, 16 bytes a row, most significant bit
 * first, 1 = lit. Button A sends `evt: shutter`; button B steps the Glass
 * back through the held frames and sends `evt: glass N`.
 *
 * Licensed under the Apache License, Version 2.0
 */

#include <stdio.h>
#include <stdarg.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "esp_log.h"
#include "driver/uart.h"
#include "driver/gpio.h"
#include "driver/ledc.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "nvs_flash.h"

#include "forth_core.h"
#include "forth_version.h"
#include "console.h"
#include "ble_console.h"
#include "display.h"
#include "glass.h"
#include "frames.h"

#define SG_VERSION      "0.1.0"
#define CONSOLE_UART    UART_NUM_0
#define CONSOLE_BAUD    115200
#define CONSOLE_RX_BUF  512
#define CONSOLE_TX_BUF  512
#define FORTH_HEAP_SIZE (16 * 1024)

#define PIN_BTN_A       GPIO_NUM_37     /* front, active low */
#define PIN_BTN_B       GPIO_NUM_39     /* side, active low */
#define PIN_HOLD        GPIO_NUM_4      /* the Plus holds its own power on when on battery */
#define PIN_BUZZ        GPIO_NUM_2

/* ----- Console: UART0 + BLE ----- */

static void console_install(void)
{
    const uart_config_t cfg = {
        .baud_rate  = CONSOLE_BAUD,
        .data_bits  = UART_DATA_8_BITS,
        .parity     = UART_PARITY_DISABLE,
        .stop_bits  = UART_STOP_BITS_1,
        .flow_ctrl  = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    uart_driver_install(CONSOLE_UART, CONSOLE_RX_BUF, CONSOLE_TX_BUF, 0, NULL, 0);
    uart_param_config(CONSOLE_UART, &cfg);
}

static void console_print(const char *s) { uart_write_bytes(CONSOLE_UART, s, strlen(s)); }

static bool s_ble;

static int console_getchar(void)
{
    int c = s_ble ? ble_console_getchar() : -1;
    if (c >= 0) return c;
    uint8_t b;
    int n = uart_read_bytes(CONSOLE_UART, &b, 1, pdMS_TO_TICKS(10));
    return n > 0 ? b : -1;
}

static void console_putchar(int c)
{
    char ch = (char)c;
    uart_write_bytes(CONSOLE_UART, &ch, 1);
    if (s_ble) ble_console_putchar(c);
}

void con_printf(const char *fmt, ...)
{
    char buf[256];
    va_list args;
    va_start(args, fmt);
    int n = vsnprintf(buf, sizeof buf, fmt, args);
    va_end(args);
    if (n < 0) return;
    if (n > (int)sizeof buf - 1) n = sizeof buf - 1;
    for (int i = 0; i < n; i++) {
        if (buf[i] == '\n') console_putchar('\r');
        console_putchar(buf[i]);
    }
}

/* ----- the buzzer: short beeps, timed by the housekeeping task ----- */

static volatile int s_beeps;            /* beeps still to sound */

static void buzz_init(void)
{
    ledc_timer_config_t t = { .speed_mode = LEDC_LOW_SPEED_MODE, .timer_num = LEDC_TIMER_0,
                              .duty_resolution = LEDC_TIMER_10_BIT, .freq_hz = 4000, .clk_cfg = LEDC_AUTO_CLK };
    ledc_timer_config(&t);
    ledc_channel_config_t c = { .gpio_num = PIN_BUZZ, .speed_mode = LEDC_LOW_SPEED_MODE, .channel = LEDC_CHANNEL_0,
                                .timer_sel = LEDC_TIMER_0, .duty = 0 };
    ledc_channel_config(&c);
}

static void buzz(bool on)
{
    ledc_set_duty(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_0, on ? 512 : 0);
    ledc_update_duty(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_0);
}

/* ----- frames: the one being received, and what the Glass shows ----- */

static uint8_t  s_rx[FRAME_BYTES];
static int      s_rx_n = -1;            /* frame number being received, -1 = none */
static int      s_rx_len;
static int64_t  s_rx_at;                /* when the last bytes arrived */
static int      s_shown = -1;           /* frame number on the Glass */
static int64_t  s_error_at;             /* when an error screen went up; 0 = none */
static SemaphoreHandle_t s_glass_lock;  /* the REPL task and the B button both draw */

static void fail(const char *l1, const char *l2)
{
    display_error(l1, l2);
    s_error_at = esp_timer_get_time();
}

/* Draw a frame on the Glass and settle the Stick's screen. */
static bool show(int number, const uint8_t *frame)
{
    xSemaphoreTake(s_glass_lock, portMAX_DELAY);
    display_number(number);
    display_screen(SCR_DRAWING);
    bool ok = glass_show(frame);
    xSemaphoreGive(s_glass_lock);
    if (!ok) { fail("GLASS", "NOT FOUND"); return false; }
    s_shown = number;
    s_error_at = 0;
    display_preview(frame);
    display_screen(SCR_SHOWN);
    return true;
}

static void w_cap(void)
{
    int n = (int)forth_pop();
    display_number(n);
    display_screen(SCR_CAPTURE);
    s_error_at = 0;
    s_beeps = 1;
}

static void w_img_begin(void)
{
    s_rx_n = (int)forth_pop();
    s_rx_len = 0;
    s_rx_at = esp_timer_get_time();
    memset(s_rx, 0, sizeof s_rx);
    s_error_at = 0;
    display_number(s_rx_n);
    display_progress(0, FRAME_BYTES);
    display_screen(SCR_RX);
}

static int hexval(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    c |= 0x20;
    return c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
}

static void w_img_hex(void)
{
    int n = (int)forth_pop(); const char *p = (const char *)forth_pop();
    if (s_rx_n < 0) { con_printf("img: no begin\n"); return; }
    for (int i = 0; p && i + 1 < n; i += 2) {
        int hi = hexval(p[i]), lo = hexval(p[i + 1]);
        if (hi < 0 || lo < 0) { con_printf("img: bad hex\n"); return; }
        if (s_rx_len < FRAME_BYTES) s_rx[s_rx_len] = (uint8_t)(hi << 4 | lo);
        s_rx_len++;                              /* counted past the end too, so img-end can say so */
    }
    s_rx_at = esp_timer_get_time();
    display_progress(s_rx_len, FRAME_BYTES);
}

static void w_img_end(void)
{
    int n = s_rx_n;
    if (n < 0) { con_printf("img: no begin\n"); return; }
    s_rx_n = -1;
    if (s_rx_len != FRAME_BYTES) {
        fail("BAD", "FRAME");
        con_printf("img: short %d\n", s_rx_len);
        return;
    }
    bool kept = frames_put(n, s_rx);
    display_info(ble_console_rssi(), frames_count());
    if (show(n, s_rx)) {
        s_beeps = 2;
        con_printf("img: shown %d %d ms%s\n", n, glass_last_ms(), kept ? "" : " (not kept)");
    } else con_printf("img: no glass %d\n", n);
}

static void w_img_show(void)
{
    static uint8_t f[FRAME_BYTES];
    int n = (int)forth_pop();
    if (!frames_get(n, f)) { con_printf("img: none %d\n", n); return; }
    if (show(n, f)) con_printf("img: shown %d %d ms\n", n, glass_last_ms());
    else con_printf("img: no glass %d\n", n);
}

static void w_img_list(void)
{
    int nums[FRAMES_MAX], k = frames_list(nums, FRAMES_MAX);
    con_printf("img:");
    for (int i = 0; i < k; i++) con_printf(" %d", nums[i]);
    con_printf("\n");
}

static void w_img_clear(void)
{
    frames_clear();
    display_info(ble_console_rssi(), 0);
    con_printf("img: cleared\n");
}

static void w_stat(void)
{
    con_printf("stat: bat %d glass %d fw %d held %d shown %d v%s\n", display_battery(), glass_present() ? 1 : 0,
               glass_fw(), frames_count(), s_shown, SG_VERSION);
}

static void w_glass_test(void)
{
    static uint8_t f[FRAME_BYTES];
    memset(f, 0, sizeof f);
    for (int y = 0; y < GLASS_PX_H; y++)
        for (int x = 0; x < GLASS_PX_W; x++)
            if (x == 0 || y == 0 || x == GLASS_PX_W - 1 || y == GLASS_PX_H - 1 || x == y * 2 || x == GLASS_PX_W - 1 - y * 2)
                f[y * 16 + (x >> 3)] |= (uint8_t)(0x80 >> (x & 7));
    xSemaphoreTake(s_glass_lock, portMAX_DELAY);
    bool ok = glass_show(f);
    xSemaphoreGive(s_glass_lock);
    con_printf(ok ? "glass: test %d ms\n" : "glass: not found\n", glass_last_ms());
}

static void w_glass_keys(void) { con_printf("glass: keys %d %d\n", glass_key(0), glass_key(1)); }
static void w_beep(void) { s_beeps = 1; }
static void w_reboot(void) { esp_restart(); }

/* ----- housekeeping: BLE flush, buttons, the screen ----- */

static void button_b(void)
{
    static uint8_t f[FRAME_BYTES];
    int n = frames_older(s_shown);
    if (n < 0 || !frames_get(n, f)) { s_beeps = 1; return; }
    if (show(n, f)) con_printf("evt: glass %d\n", n);
}

static void spy_task(void *arg)
{
    bool a_was = false, b_was = false;
    int link_was = 0, phase = 0;
    for (uint32_t t = 0;; t++) {
        vTaskDelay(pdMS_TO_TICKS(50));
        if (s_ble) ble_console_flush();

        /* beeps: 50 ms on, 50 ms off */
        if (phase == 0 && s_beeps > 0) { buzz(true); phase = 1; }
        else if (phase == 1) { buzz(false); phase = 2; s_beeps--; }
        else if (phase == 2) phase = 0;

        bool a = gpio_get_level(PIN_BTN_A) == 0, b = gpio_get_level(PIN_BTN_B) == 0;
        if (a && !a_was) { con_printf("evt: shutter\n"); s_beeps = 1; }
        if (b && !b_was) button_b();
        a_was = a; b_was = b;

        int link = s_ble ? ble_console_state() : 0;
        int64_t now = esp_timer_get_time();
        screen_t scr = display_current();
        if (link_was == 2 && link != 2) { s_rx_n = -1; fail("LINK", "LOST"); }
        else if (link == 2 && link_was != 2 && scr != SCR_SHOWN) { s_error_at = 0; display_screen(SCR_LINKED); }
        link_was = link;

        /* a transfer that stops arriving, and screens that should not stay */
        if (scr == SCR_RX && s_rx_n >= 0 && now - s_rx_at > 8000000) { s_rx_n = -1; fail("SEND", "STALLED"); }
        if (scr == SCR_ERROR && s_error_at && now - s_error_at > 5000000) {
            s_error_at = 0;
            display_screen(link == 2 ? SCR_LINKED : SCR_ADV);
        }
        if (scr == SCR_LINKED && link != 2) display_screen(SCR_ADV);
        if (scr == SCR_ADV && link == 2) display_screen(SCR_LINKED);

        if (t % 20 == 0) {                           /* once a second */
            if (s_ble) {
                ble_console_poll();
                if (link == 0) ble_pair_window(600); /* no bonding, no pairing gesture: always findable */
            }
            display_info(ble_console_rssi(), frames_count());
        }
        display_render();
    }
}

void app_main(void)
{
    gpio_set_direction(PIN_HOLD, GPIO_MODE_OUTPUT);
    gpio_set_level(PIN_HOLD, 1);
    gpio_set_direction(PIN_BTN_A, GPIO_MODE_INPUT);
    gpio_set_direction(PIN_BTN_B, GPIO_MODE_INPUT);

    console_install();
    vTaskDelay(pdMS_TO_TICKS(300));
    console_print("\r\n\r\n============================================\r\n");
    console_print("  spyglass_stickcplus_espidforth (OpenWR) v" SG_VERSION "\r\n");
    console_print("  ESPIDFORTH v" ESPIDFORTH_VERSION_STRING "  build " ESPIDFORTH_BUILD_DATE " " ESPIDFORTH_BUILD_TIME "\r\n");
    console_print("  Spyglass: M5StickC Plus + Unit Glass\r\n");
    console_print("============================================\r\n");

    esp_err_t nv = nvs_flash_init();
    if (nv == ESP_ERR_NVS_NO_FREE_PAGES || nv == ESP_ERR_NVS_NEW_VERSION_FOUND) { nvs_flash_erase(); nvs_flash_init(); }

    s_glass_lock = xSemaphoreCreateMutex();
    if (!display_init(SG_VERSION)) console_print("display: not found\r\n");   /* first: the AXP192 powers the Grove port */
    buzz_init();
    frames_init();
    if (!glass_init()) console_print("glass: not found\r\n");

    int rc = forth_init(FORTH_HEAP_SIZE);
    if (rc != 0) { console_print("forth_init failed\r\n"); return; }
    forth_register_word("cap!", w_cap);
    forth_register_word("img-begin", w_img_begin);
    forth_register_word("img-hex!", w_img_hex);
    forth_register_word("img-end", w_img_end);
    forth_register_word("img-show", w_img_show);
    forth_register_word("img.", w_img_list);
    forth_register_word("img-clear", w_img_clear);
    forth_register_word("stat.", w_stat);
    forth_register_word("glass-test", w_glass_test);
    forth_register_word("glass-keys", w_glass_keys);
    forth_register_word("beep", w_beep);
    forth_register_word("reboot", w_reboot);

    s_ble = ble_console_init("Spyglass") == ESP_OK;
    if (s_ble) { ble_console_register_words(); ble_pair_window(600); }
    else console_print("ble: failed to start\r\n");

    /* the newest held frame comes back on the Glass at power-up */
    static uint8_t f[FRAME_BYTES];
    int newest = frames_newest();
    display_info(0, frames_count());
    if (newest >= 0 && frames_get(newest, f) && glass_show(f)) s_shown = newest;

    xTaskCreate(spy_task, "spy", 4096, NULL, tskIDLE_PRIORITY + 1, NULL);

    console_print("Words: cap! img-begin img-hex! img-end img-show img. img-clear stat. glass-test beep\r\n");
    forth_repl(console_getchar, console_putchar);
    forth_deinit();
}
