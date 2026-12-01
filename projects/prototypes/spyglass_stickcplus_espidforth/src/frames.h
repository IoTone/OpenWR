/*
 * frames.h — the frames the Stick holds: the last 16, one per flash sector
 * in the `frames` partition, so the Glass can be flipped with nothing linked
 * and the latest frame comes back at power-up.
 *
 * Licensed under the Apache License, Version 2.0
 */
#ifndef FRAMES_H
#define FRAMES_H

#include <stdbool.h>
#include <stdint.h>

#define FRAMES_MAX 16

bool frames_init(void);
int  frames_count(void);
bool frames_put(int number, const uint8_t *frame);     /* replaces a held frame with the same number */
bool frames_get(int number, uint8_t *frame);
int  frames_newest(void);                              /* frame number, -1 when none are held */
int  frames_older(int number);                         /* the one before; wraps to the newest; -1 when none */
int  frames_list(int *numbers, int cap);               /* oldest first; returns how many */
void frames_clear(void);

#endif
