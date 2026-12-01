// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
package io.iotone.switchback.xr

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.lifecycleScope
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.scenecore.scene
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SwitchbackXR on Android XR: one activity holding the Flutter panel (the
 * Dart core: Spyglass link, glitch, reel) and the SceneCore scene (reticle,
 * reel, send chip). They talk over the `switchback/xr` channel:
 *
 *   to Dart:    ready | captured {path} | captureFailed {why} | select {n} | step {d} | send {n}
 *   from Dart:  capture | state {...} | cue {name} | recentre
 *
 * For the bench, with the headset on a desk:
 *   adb shell am start -n io.iotone.switchback.xr/.XrMainActivity --es cmd capture
 */
class XrMainActivity : FlutterFragmentActivity() {
    private var channel: MethodChannel? = null
    private var scene: Scene? = null
    private var busy = false
    private var lastShot = 0L

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "switchback/xr").also { ch ->
            ch.setMethodCallHandler { call, result ->
                when (call.method) {
                    "capture" -> { requestCapture("dart"); result.success(null) }
                    "state" -> {
                        @Suppress("UNCHECKED_CAST")
                        runCatching { scene?.apply(UiState.from(call.arguments as Map<String, Any?>)) }
                            .onFailure { Log.w(TAG, "[xr] bad state", it) }
                        result.success(null)
                    }
                    "cue" -> { Sound.play(call.argument<String>("name") ?: ""); result.success(null) }
                    "recentre" -> { scene?.recentreReel(); result.success(null) }
                    else -> result.notImplemented()
                }
            }
        }
    }

    private fun toDart(method: String, args: Map<String, Any?> = emptyMap()) {
        runOnUiThread { channel?.invokeMethod(method, args) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "[xr] onCreate")
        val want = arrayOf(Manifest.permission.CAMERA, HAND_TRACKING).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (want.isEmpty()) startScene() else requestPermissions(want.toTypedArray(), 7)
        handle(intent)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 7) {
            perms.forEachIndexed { i, p -> Log.i(TAG, "[xr] permission ${p.substringAfterLast('.')} ${if (results.getOrNull(i) == PackageManager.PERMISSION_GRANTED) "granted" else "DENIED"}") }
            startScene()
        }
    }

    private fun startScene() {
        if (scene != null) return
        val session = (runCatching { Session.create(this) }.onFailure { Log.w(TAG, "[xr] Session.create threw", it) }
            .getOrNull() as? SessionCreateSuccess)?.session
        if (session == null) { Log.w(TAG, "[xr] no XR session: flat panel only"); return }
        Log.i(TAG, "[xr] session ok caps=${session.scene.spatialCapabilities}")
        session.scene.addSpatialCapabilitiesChangedListener { Log.i(TAG, "[xr] caps -> $it") }
        runCatching { session.scene.requestFullSpace() }.onFailure { Log.w(TAG, "[xr] requestFullSpace threw", it) }
        val hands = checkSelfPermission(HAND_TRACKING) == PackageManager.PERMISSION_GRANTED
        lifecycleScope.launch {
            delay(1200)                                  // Full Space is granted asynchronously
            val s = Scene(this@XrMainActivity, session,
                onSelect = { toDart("select", mapOf("n" to it)) },
                onStep = { toDart("step", mapOf("d" to it)) },
                onSend = { toDart("send", mapOf("n" to it)) })
            runCatching { s.build() }.onFailure { Log.w(TAG, "[xr] scene build failed: flat panel only", it); return@launch }
            scene = s
            s.start(lifecycleScope, hands)
            toDart("ready")
            Log.i(TAG, "[xr] scene up, caps=${session.scene.spatialCapabilities}")
        }
    }

    /** Take a picture. One at a time, and not twice within 1.5 s. */
    fun requestCapture(from: String) {
        val now = SystemClock.elapsedRealtime()
        if (busy || now - lastShot < 1500) { Log.i(TAG, "[cam] capture from $from ignored (busy=$busy)"); return }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "[cam] no CAMERA permission")
            toDart("captureFailed", mapOf("why" to "NO CAMERA PERMISSION"))
            return
        }
        busy = true
        lastShot = now
        Log.i(TAG, "[cam] capture from $from")
        Sound.play("shutter")
        scene?.setBusy(true)
        lifecycleScope.launch {
            val shot = withContext(Dispatchers.IO) { runCatching { Camera.capture(this@XrMainActivity) } }
            busy = false
            scene?.setBusy(false)
            shot.onSuccess {
                scene?.showPreview(it.crop.absolutePath, it.info)
                toDart("captured", mapOf("path" to it.crop.absolutePath, "full" to it.full.absolutePath))
            }
                .onFailure {
                    Log.w(TAG, "[cam] capture failed", it)
                    Sound.play("fail")
                    toDart("captureFailed", mapOf("why" to (it.message ?: it.javaClass.simpleName).uppercase().take(18)))
                }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        when (intent?.getStringExtra("cmd")) {
            "capture" -> lifecycleScope.launch { delay(2500); requestCapture("adb") }
            "recentre" -> scene?.recentreReel()
        }
    }

    companion object {
        const val TAG = "SwitchbackXR"
        const val HAND_TRACKING = "android.permission.HAND_TRACKING"
    }
}
