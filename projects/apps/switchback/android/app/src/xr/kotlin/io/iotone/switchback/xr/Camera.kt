// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
package io.iotone.switchback.xr

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import kotlin.math.tan

/**
 * One still from the Aura's world camera (Camera2 id "0", 1920x1080).
 *
 * RobotARme's single-shot capture came out black 7 times in 39 because
 * exposure had nothing to settle on, so this runs a short preview stream
 * first and waits for auto-exposure to converge before the still. The JPEG
 * buffer arrives padded to its allocation, so it is cut at the end marker.
 */
object Camera {
    private const val TAG = XrMainActivity.TAG
    private const val WORLD_CAMERA_ID = "0"
    /** The reticle is 32 degrees wide; the reel keeps that part of the frame, 16:9. */
    const val RETICLE_DEG = 32.0

    /** [info] is what the preview prints under the photo: when, which camera, how it was exposed. */
    class Shot(val crop: File, val full: File, val ms: Long, val info: List<String>)

    @SuppressLint("MissingPermission")
    suspend fun capture(ctx: Context): Shot {
        val t0 = System.currentTimeMillis()
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = mgr.cameraIdList
        val id = if (WORLD_CAMERA_ID in ids) WORLD_CAMERA_ID else ids.firstOrNull() ?: error("no cameras")
        val ch = mgr.getCameraCharacteristics(id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: error("no stream map")
        val still = map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width.toLong() * it.height } ?: error("no JPEG size")
        val preview = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width >= 320 }.minByOrNull { it.width.toLong() * it.height }
            ?: Size(640, 480)

        val thread = HandlerThread("spy-camera").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(still.width, still.height, ImageFormat.JPEG, 2)
        val tex = SurfaceTexture(0).apply { setDefaultBufferSize(preview.width, preview.height) }
        val texSurface = Surface(tex)
        var device: CameraDevice? = null
        try {
            val opened = CompletableDeferred<CameraDevice>()
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { opened.complete(d) }
                override fun onDisconnected(d: CameraDevice) { opened.completeExceptionally(IllegalStateException("camera disconnected")) }
                override fun onError(d: CameraDevice, e: Int) { opened.completeExceptionally(IllegalStateException("camera error $e")) }
            }, handler)
            device = withTimeout(4000) { opened.await() }
            val dev = device

            val configured = CompletableDeferred<CameraCaptureSession>()
            dev.createCaptureSession(SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(reader.surface), OutputConfiguration(texSurface)),
                { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { configured.complete(s) }
                    override fun onConfigureFailed(s: CameraCaptureSession) { configured.completeExceptionally(IllegalStateException("session refused")) }
                },
            ))
            val session = withTimeout(4000) { configured.await() }

            // Preview until auto-exposure says it has converged, or 1.2 s.
            val settled = CompletableDeferred<Int>()
            var frames = 0
            val warm = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(texSurface) }.build()
            session.setRepeatingRequest(warm, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    frames++
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (frames >= 4 && (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED)) settled.complete(frames)
                }
            }, handler)
            val warmFrames = runCatching { withTimeout(1200) { settled.await() } }.getOrDefault(-frames)
            session.stopRepeating()

            val got = CompletableDeferred<ByteArray>()
            reader.setOnImageAvailableListener({ r ->
                r.acquireNextImage()?.use { img ->
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    got.complete(bytes)
                }
            }, handler)
            val shot = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.JPEG_QUALITY, 92.toByte())
            }.build()
            val meta = CompletableDeferred<TotalCaptureResult>()
            session.capture(shot, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) { meta.complete(result) }
            }, handler)
            val padded = withTimeout(5000) { got.await() }
            val res = runCatching { withTimeout(1000) { meta.await() } }.getOrNull()
            val jpeg = trimJpeg(padded)

            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sensorW = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
            val fx = if (focal != null && sensorW != null && sensorW > 0f) focal * still.width / sensorW else still.width * 0.75f
            val dir = File(ctx.filesDir, "reel").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            val full = File(dir, "cap_${stamp}_full.jpg").apply { writeBytes(jpeg) }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: error("still did not decode")
            var cw = (2.0 * fx * tan(Math.toRadians(RETICLE_DEG / 2))).toInt().coerceIn(160, bmp.width)
            var chh = cw * 9 / 16
            if (chh > bmp.height) { chh = bmp.height; cw = chh * 16 / 9 }
            val cropped = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - chh) / 2, cw, chh)
            val crop = File(dir, "cap_$stamp.jpg")
            FileOutputStream(crop).use { cropped.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            val ms = System.currentTimeMillis() - t0
            // Only what the camera actually reported is printed; a missing value is left out.
            val expNs = res?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = res?.get(CaptureResult.SENSOR_SENSITIVITY)
            val fnum = res?.get(CaptureResult.LENS_APERTURE)
            val exposure = listOfNotNull(
                expNs?.takeIf { it > 0 }?.let { if (it >= 500_000_000L) "%.1f s".format(it / 1e9) else "1/${Math.round(1e9 / it)} s" },
                iso?.let { "ISO $it" },
                fnum?.takeIf { it > 0f }?.let { "f/%.1f".format(it) },
                (res?.get(CaptureResult.LENS_FOCAL_LENGTH) ?: focal)?.let { "%.1f mm".format(it) },
            ).joinToString("  ")
            val info = listOf(
                java.text.SimpleDateFormat("yyyy-MM-dd  HH:mm:ss", java.util.Locale.US).format(java.util.Date(stamp)),
                "CAM $id  ${still.width}x${still.height}  JPEG ${jpeg.size / 1024} KB",
                exposure,
                "CROP ${cw}x$chh  ${RETICLE_DEG.toInt()} DEG",
            ).filter { it.isNotEmpty() }
            File(dir, "cap_$stamp.txt").writeText(info.joinToString("\n"))
            Log.i(TAG, "[cam] id=$id ${still.width}x${still.height} fx=${fx.toInt()} warm=$warmFrames jpeg=${jpeg.size} (padded ${padded.size}) crop=${cw}x$chh ${ms} ms | $exposure")
            return Shot(crop, full, ms, info)
        } finally {
            runCatching { device?.close() }
            runCatching { reader.close() }
            runCatching { texSurface.release(); tex.release() }
            delay(10)
            thread.quitSafely()
        }
    }

    /** Cut at the last end-of-image marker (FF D9); the buffer is padded with zeros. */
    private fun trimJpeg(b: ByteArray): ByteArray {
        var i = b.size - 2
        while (i > 2) {
            if (b[i] == 0xFF.toByte() && b[i + 1] == 0xD9.toByte()) return b.copyOf(i + 2)
            i--
        }
        return b
    }
}
