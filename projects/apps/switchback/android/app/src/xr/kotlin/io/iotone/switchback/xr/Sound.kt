// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
package io.iotone.switchback.xr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * The cues, synthesised: no assets. Played as media, the usage that is
 * reliably audible on the headset.
 */
object Sound {
    private const val RATE = 22050

    private fun tone(freq: Double, ms: Int, gain: Double = 0.5): ShortArray {
        val n = RATE * ms / 1000
        return ShortArray(n) { i ->
            val env = exp(-3.0 * i / n) * minOf(1.0, i / 60.0)
            (sin(2 * PI * freq * i / RATE) * env * gain * Short.MAX_VALUE).toInt().toShort()
        }
    }

    private fun noise(ms: Int, gain: Double = 0.4): ShortArray {
        val n = RATE * ms / 1000
        val r = Random(7)
        return ShortArray(n) { i -> ((r.nextDouble() * 2 - 1) * exp(-6.0 * i / n) * gain * Short.MAX_VALUE).toInt().toShort() }
    }

    private val gap = ShortArray(RATE * 40 / 1000)

    fun play(name: String) {
        val pcm = when (name) {
            "shutter" -> noise(45) + gap + tone(1800.0, 30, 0.35) + noise(70, 0.3)
            "ok" -> tone(880.0, 90) + gap + tone(1320.0, 160)
            "fail" -> tone(660.0, 110) + gap + tone(440.0, 220)
            "tick" -> tone(1200.0, 25, 0.2)
            else -> return
        }
        thread(name = "spy-sound") {
            runCatching {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / RATE + 80)
                track.release()
            }
        }
    }
}
