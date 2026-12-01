/*
 * display.h — Spyglass's status screen on the StickC Plus's 135x240 ST7789,
 * portrait. One state at a time, in large type, as the UX spec draws it:
 * advertising, linked, capture, receiving, drawing, shown, error.
 *
 * Any task may set the state; only the housekeeping task draws
 * (display_render), so the SPI bus has one user.
 *
 * Licensed under the Apache License, Version 2.0
 */
#ifndef DISPLAY_H
#define DISPLAY_H

#include <stdbool.h>
#include <stdint.h>

typedef enum { SCR_ADV, SCR_LINKED, SCR_CAPTURE, SCR_RX, SCR_DRAWING, SCR_SHOWN, SCR_ERROR } screen_t;

bool     display_init(const char *version);
void     display_render(void);                       /* draws when something changed */

void     display_screen(screen_t s);
screen_t display_current(void);
void     display_number(int n);                      /* the frame the screen is about */
void     display_progress(int bytes, int total);     /* SCR_RX */
void     display_error(const char *line1, const char *line2);   /* sets SCR_ERROR */
void     display_preview(const uint8_t *frame);      /* copied; drawn on SCR_SHOWN */
void     display_info(int rssi, int held);           /* SCR_LINKED and the footers */

int      display_battery(void);                      /* percent, -1 without the AXP192 */

#endif
