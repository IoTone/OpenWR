// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
package io.iotone.switchback.xr

import android.util.Log
import android.view.View
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.Hand
import androidx.xr.arcore.HandJointType
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.Config
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.HandTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.KhronosUnlitMaterial
import androidx.xr.scenecore.MeshEntity
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.scene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The spatial scene. Content that persists (the reel) is anchored in the
 * world; what you aim with or watch for a moment (reticle, send chip, the
 * simulated goggl1) is head-locked and re-posed about 30 times a second.
 *
 * The reel stands 35 degrees to the right of where you were looking when the
 * scene came up. Turning to it hides the reticle, so a pinch on the reel is
 * never also a shutter press.
 */
class Scene(
    private val act: XrMainActivity,
    private val session: Session,
    onSelect: (Int) -> Unit,
    onStep: (Int) -> Unit,
    onSend: (Int) -> Unit,
) {
    private val tag = XrMainActivity.TAG
    private val hintView = HintView(act)
    private val previewView = PreviewView(act)
    private lateinit var preview: PanelEntity
    private var previewUntil = 0L
    private val chipView = ChipView(act)
    private val goggleView = GoggleView(act)
    private val reelView = ReelView(act, onSelect, onStep, onSend)

    private lateinit var hint: PanelEntity
    private lateinit var brackets: MeshEntity
    private lateinit var ticks: MeshEntity
    private var bracketInk: KhronosUnlitMaterial? = null
    private lateinit var chip: PanelEntity
    private lateinit var goggle: PanelEntity
    private lateinit var reel: PanelEntity
    private var built = false
    private var reelCentre: Vector3? = null
    private var recentre = false
    private var placeErrors = 0
    private var previewOn = false
    @Volatile var reticleVisible = false; private set
    private var state = UiState()

    /** [widthM] is the world width; pixels are stated first and the size is reached by scale. */
    private fun panel(v: View, wPx: Int, hPx: Int, widthM: Float, name: String): PanelEntity {
        val p = PanelEntity.create(session, v, IntSize2d(wPx, hPx), name, Pose(Vector3(0f, 0f, -1f)))
        val w = p.size.width.takeIf { it > 0f } ?: (wPx * 3.9e-4f)
        runCatching { p.setScale(widthM / w) }
        runCatching { p.cornerRadius = 0f }
        p.parent = session.scene.activitySpace      // without a parent it cannot be posed in activity space
        p.setEnabled(false)
        Log.i(tag, "[scene] panel $name ${wPx}x$hPx px -> ${widthM} m (runtime width $w m)")
        return p
    }

    /**
     * The reticle, 32 x 18 degrees at 1.0 m, as strokes: corner brackets and a
     * centre cross in Fog, and Glacier ticks for the 16:7 strip the Glass gets.
     */
    private suspend fun buildReticle() {
        val hw = 0.2865f; val hh = 0.1585f; val t = 0.004f; val arm = 0.06f
        val b = Lines()
        for (sx in listOf(-1f, 1f)) for (sy in listOf(-1f, 1f)) {
            b.bar(sx * (hw - arm / 2), sy * hh, arm, t)
            b.bar(sx * hw, sy * (hh - arm / 2), t, arm)
        }
        b.bar(0f, 0f, 0.034f, 0.003f).bar(0f, 0f, 0.003f, 0.034f)
        val ink = Lines.material(session, Ink.FOG)
        bracketInk = ink
        brackets = MeshEntity.create(session, b.build(session), listOf(ink))
        val strip = hw * 2 * 7f / 16f / 2f
        val k = Lines()
        for (sx in listOf(-1f, 1f)) for (sy in listOf(-1f, 1f)) k.bar(sx * (hw - 0.0175f), sy * strip, 0.035f, 0.003f)
        ticks = MeshEntity.create(session, k.build(session), listOf(Lines.material(session, Ink.GLACIER)))
        for (e in listOf<Entity>(brackets, ticks)) { e.parent = session.scene.activitySpace; e.setEnabled(false) }
    }

    /** The system's grab bar: the wearer puts the panel where they want it. */
    private fun movable(e: Entity, name: String) {
        runCatching { e.addComponent(MovableComponent.createSystemMovable(session)) }
            .onSuccess { Log.i(tag, "[scene] $name movable=$it") }
            .onFailure { Log.w(tag, "[scene] $name not movable (${it.javaClass.simpleName})") }
    }

    suspend fun build() {
        // 2 px per millimetre at 1.0 m.
        buildReticle()
        hint = panel(hintView, HintView.W, HintView.H, HintView.W / 2000f, "hint")
        preview = panel(previewView, PreviewView.W, PreviewView.H, PreviewView.W / 2000f, "preview")
        chip = panel(chipView, ChipView.W, ChipView.H, ChipView.W / 2000f, "chip")
        goggle = panel(goggleView, GoggleView.W, GoggleView.H, GoggleView.W / 2000f, "goggl1")
        reel = panel(reelView, ReelView.W, ReelView.H, ReelView.W / 2000f, "reel")
        movable(reel, "reel")
        runCatching { movable(session.scene.mainPanelEntity, "main panel") }
        built = true
    }

    /**
     * Show the capture in the viewfinder, in full colour, for [PREVIEW_MS];
     * then it is gone and the reel holds it. A newer capture replaces it.
     */
    fun showPreview(path: String, info: List<String>) {
        if (!built) return
        val bmp = runCatching { android.graphics.BitmapFactory.decodeFile(path) }.getOrNull() ?: return
        previewView.photo = bmp
        previewView.info = info
        previewUntil = android.os.SystemClock.elapsedRealtime() + PREVIEW_MS
        Log.i(tag, "[scene] preview ${bmp.width}x${bmp.height} for $PREVIEW_MS ms")
    }

    /** The reticle turns Alpenglow while a capture is in flight. */
    fun setBusy(busy: Boolean) {
        hintView.busy = busy
        runCatching { bracketInk?.setBaseColorFactor(Lines.rgb(if (busy) Ink.ALPENGLOW else Ink.FOG)) }
    }

    fun apply(s: UiState) {
        state = s
        reelView.state = s
        chipView.state = s
        goggleView.state = s
        hintView.linked = s.linked
        if (built) runCatching { chip.setEnabled(s.chipTitle.isNotEmpty()) }
    }

    fun recentreReel() { recentre = true }

    fun start(scope: CoroutineScope, hands: Boolean) {
        scope.launch(Dispatchers.Default) {
            // One configure, the superset: Config replaces, it does not merge.
            var handsOn = false
            if (hands) runCatching {
                session.configure(Config(deviceTracking = DeviceTrackingMode.SPATIAL, handTracking = HandTrackingMode.BOTH))
                handsOn = true
            }.onFailure { Log.w(tag, "[scene] hand tracking refused (${it.javaClass.simpleName}): pinch off, the Stick's button still shoots") }
            if (!handsOn) runCatching { session.configure(Config(deviceTracking = DeviceTrackingMode.SPATIAL)) }
                .onFailure { Log.w(tag, "[scene] no device tracking (${it.javaClass.simpleName})") }
            Log.i(tag, "[scene] configured hands=$handsOn")
            if (handsOn) {
                launch { watchPinch(Hand.right(session), "right") }
                launch { watchPinch(Hand.left(session), "left") }
            }
            var settled = false
            var polls = 0
            while (isActive) {
                val p = runCatching { ArDevice.getInstance(session).state.value.devicePose }.getOrNull()
                val t = p?.translation
                if (p != null && t != null && (abs(t.x) > 1e-4f || abs(t.y) > 1e-4f || abs(t.z) > 1e-4f)) {
                    val head = runCatching { session.scene.perceptionSpace.getScenePoseFromPerceptionPose(p).poseInActivitySpace }.getOrNull()
                    if (head != null) {
                        if (!settled) { settled = true; Log.i(tag, "[scene] pose settled after $polls polls") }
                        withContext(Dispatchers.Main) {
                            runCatching { place(head) }.onFailure { if (placeErrors++ < 2) Log.w(tag, "[scene] place failed", it) }
                        }
                    }
                } else if (!settled && ++polls % 100 == 0) {
                    Log.i(tag, "[scene] waiting for a head pose ($polls polls): is the headset on?")
                }
                delay(33)
            }
        }
        scope.launch { while (isActive) { delay(20_000); goggleView.invalidate() } }
    }

    companion object { const val PREVIEW_MS = 4000L }

    private fun yawOf(q: Quaternion): Float {
        val f = q * Vector3(0f, 0f, -1f)
        return atan2(-f.x, -f.z)            // rotation about +Y that turns -Z onto the heading
    }

    private fun yawQuat(yaw: Float) = Quaternion(0f, sin(yaw / 2f), 0f, cos(yaw / 2f))

    private fun place(head: Pose) {
        if (!built) return
        val hp = head.translation
        if (reelCentre == null || recentre) {
            val yaw = yawOf(head.rotation) - Math.toRadians(if (recentre) 0.0 else 35.0).toFloat()
            val c = Vector3(hp.x - sin(yaw), hp.y - 0.04f, hp.z - cos(yaw))
            reel.setPose(Pose(c, yawQuat(yaw)), Space.ACTIVITY)
            reel.setEnabled(true)
            reelCentre = c
            recentre = false
            Log.i(tag, "[scene] reel placed at ${"%.2f %.2f %.2f".format(c.x, c.y, c.z)} yaw ${Math.toDegrees(yaw.toDouble()).toInt()}")
        }
        // Looking at the reel or the flat panel? Then the reticle goes away, so a
        // pinch on either is never also a shutter press. Both can be moved, so
        // their poses are read each time. Two thresholds: no strobing at the edge.
        val fwd = head.rotation * Vector3(0f, 0f, -1f)
        fun angleTo(c: Vector3): Double {
            val dx = c.x - hp.x; val dy = c.y - hp.y; val dz = c.z - hp.z
            val dl = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-4f)
            return Math.toDegrees(acos(((fwd.x * dx + fwd.y * dy + fwd.z * dz) / dl).coerceIn(-1f, 1f)).toDouble())
        }
        val reelAt = runCatching { reel.getPose(Space.ACTIVITY).translation }.getOrNull() ?: reelCentre!!
        val mainAt = runCatching { session.scene.mainPanelEntity.getPose(Space.ACTIVITY).translation }.getOrNull()
        val ang = minOf(angleTo(reelAt), mainAt?.let { angleTo(it) } ?: 180.0)
        val show = if (reticleVisible) ang > 24.0 else ang > 30.0
        if (show != reticleVisible) {
            reticleVisible = show
            for (e in listOf<Entity>(brackets, ticks, goggle)) e.setEnabled(show)
            hint.setEnabled(show && !previewOn)
            Log.i(tag, "[scene] reticle ${if (show) "shown" else "hidden"} (nearest panel at ${ang.toInt()} deg)")
        }
        // Head-locked, each at its own depth: coplanar panels fight.
        fun lock(e: Entity, x: Float, y: Float, z: Float) = e.setPose(head.compose(Pose(Vector3(x, y, z), Quaternion.Identity)), Space.ACTIVITY)
        if (show) {
            lock(brackets, 0f, 0f, -1f); lock(ticks, 0f, 0f, -1f)
            lock(hint, 0f, -0.215f, -1.02f)
            lock(goggle, -0.33f, -0.235f, -0.9f)
        }
        if (state.chipTitle.isNotEmpty()) lock(chip, 0.30f, 0.06f, -0.94f)
        // The fresh capture, just behind the brackets so they frame it.
        val showing = android.os.SystemClock.elapsedRealtime() < previewUntil
        // The panel is taller than the photo by its text lines: centre the photo, not the panel.
        if (showing) lock(preview, 0f, -(PreviewView.H - PreviewView.PHOTO_H) / 4000f, -1.04f)
        if (showing != previewOn) {
            previewOn = showing
            preview.setEnabled(showing)
            if (show) hint.setEnabled(!showing)      // the hint sits where the details go
            if (!showing) previewView.photo = null
        }
    }

    /** Thumb tip to index tip, as a fraction of this hand's own index finger. */
    private suspend fun watchPinch(hand: Hand, name: String) {
        var pinched = false
        var seen = false
        hand.state.collect { st ->
            if (st.trackingState != TrackingState.TRACKING) { pinched = false; return@collect }
            val j = st.handJoints
            val thumb = j[HandJointType.THUMB_TIP]?.translation ?: return@collect
            val tip = j[HandJointType.INDEX_TIP]?.translation ?: return@collect
            val bones = listOfNotNull(j[HandJointType.INDEX_PROXIMAL], j[HandJointType.INDEX_INTERMEDIATE],
                j[HandJointType.INDEX_DISTAL], j[HandJointType.INDEX_TIP]).map { it.translation }
            var len = 0f
            for (i in 1 until bones.size) len += dist(bones[i - 1], bones[i])
            if (len < 0.02f) return@collect
            if (!seen) { seen = true; Log.i(tag, "[hand] $name tracked, index ${"%.0f".format(len * 1000)} mm") }
            val f = dist(thumb, tip) / len
            if (!pinched && f < 0.22f) {
                pinched = true
                Log.i(tag, "[hand] $name pinch (reticle ${if (reticleVisible) "up" else "hidden"})")
                if (reticleVisible) withContext(Dispatchers.Main) { act.requestCapture("pinch") }
            } else if (pinched && f > 0.40f) pinched = false
        }
    }

    private fun dist(a: Vector3, b: Vector3): Float {
        val x = a.x - b.x; val y = a.y - b.y; val z = a.z - b.z
        return sqrt(x * x + y * y + z * z)
    }
}
