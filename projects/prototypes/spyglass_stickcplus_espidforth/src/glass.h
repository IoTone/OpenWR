/*
 * glass.h — the M5Stack Unit Glass (U158) on the StickC's Grove port.
 *
 * The Glass is a 128x64 transparent OLED behind its own STM32, reached over
 * I2C at 0x3D (SDA G32, SCL G33, 100 kHz). The host does not drive the
 * SSD1309: it fills a picture buffer on the STM32 one byte per write, then
 * asks for it to be drawn and shown.
 *
 * Frames in this firmware are row-major, 16 bytes a row, most significant
 * bit first, 1 = lit: the app's format. glass_show() repacks them into the
 * Glass's page layout (vertical 8-pixel strips, least significant bit on top).
 *
 * Licensed under the Apache License, Version 2.0
 */
#ifndef GLASS_H
#define GLASS_H

#include <stdbool.h>
#include <stdint.h>

#define GLASS_PX_W    128
#define GLASS_PX_H    64
#define FRAME_BYTES  1024

bool glass_init(void);                       /* true when the Glass answers */
bool glass_present(void);                    /* probes again when it was absent */
bool glass_show(const uint8_t *frame);       /* FRAME_BYTES, row-major; false on an I2C error */
bool glass_clear(void);
int  glass_fw(void);                         /* the STM32's firmware version, -1 if unread */
int  glass_last_ms(void);                    /* how long the last glass_show took */
int  glass_key(int which);                   /* raw level of its button 0 or 1, -1 on error */

#endif
