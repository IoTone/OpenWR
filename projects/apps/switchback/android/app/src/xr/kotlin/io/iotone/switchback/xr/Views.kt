// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
package io.iotone.switchback.xr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.LruCache
import android.view.MotionEvent
import android.view.View

/**
 * What the spatial scene shows. Everything is light on black: on the Aura's
 * additive display black is clear glass, so there are no fills behind
 * content, only strokes and type. Sizes are in panel pixels at 2 px per
 * millimetre for panels 1.0 m away, so 1 degree is 35 px: text cap height is
 * 46 px (1.3 degrees) and anything pinched is at least 105 px (3 degrees).
 */
object Ink {
    const val FOG = 0xFFF3F4F1.toInt()
    const val MOSS = 0xFF7FC8A3.toInt()
    const val GLACIER = 0xFF78B7D4.toInt()
    const val ALPENGLOW = 0xFFF08A62.toInt()
    const val HEADLAMP = 0xFFF2A33A.toInt()
    const val HIVIS = 0xFFFFD23F.toInt()
    const val TEXT_PX = 64f          // cap height about 46 px

    private var face: Typeface? = null
    fun bold(ctx: Context): Typeface = face ?: (runCatching {
        Typeface.createFromAsset(ctx.assets, "flutter_assets/assets/fonts/AtkinsonHyperlegible-Bold.ttf")
    }.getOrNull() ?: Typeface.DEFAULT_BOLD).also { face = it }

    fun text(ctx: Context, color: Int, size: Float = TEXT_PX) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; textSize = size; typeface = bold(ctx)
    }
    fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE; strokeWidth = width
    }
}

class UiFrame(val n: Int, val path: String, val clock: String, val state: String)

class UiState(
    val frames: List<UiFrame> = emptyList(),
    val selected: Int = -1,
    val onGlass: Int = -1,
    val linked: Boolean = false,
    val chipTitle: String = "",
    val chipSub: String = "",
    val chipPct: Int = -1,
    val bits: ByteArray? = null,
) {
    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(a: Map<String, Any?>): UiState = UiState(
            frames = (a["frames"] as? List<Map<String, Any?>>).orEmpty().map {
                UiFrame(it["n"] as Int, it["path"] as String, it["clock"] as String, it["state"] as String)
            },
            selected = a["selected"] as? Int ?: -1,
            onGlass = a["onGlass"] as? Int ?: -1,
            linked = a["linked"] as? Boolean ?: false,
            chipTitle = a["chipTitle"] as? String ?: "",
            chipSub = a["chipSub"] as? String ?: "",
            chipPct = a["chipPct"] as? Int ?: -1,
            bits = a["bits"] as? ByteArray,
        )
    }
}

/**
 * The line under the reticle. The reticle itself is geometry (Scene.kt):
 * this panel is only as big as its words, so its quad hides almost nothing.
 */
class HintView(ctx: Context) : View(ctx) {
    var busy = false; set(v) { if (field != v) { field = v; invalidate() } }
    var linked = false; set(v) { if (field != v) { field = v; invalidate() } }

    companion object { const val W = 640; const val H = 84 }

    init { setBackgroundColor(Color.BLACK) }

    override fun onDraw(c: Canvas) {
        val tp = Ink.text(context, if (busy) Ink.ALPENGLOW else Ink.FOG).apply { textAlign = Paint.Align.CENTER }
        c.drawText(if (busy) "CAPTURING" else if (linked) "PINCH OR PRESS A" else "PINCH TO SHOOT", W / 2f, 64f, tp)
    }
}

/**
 * The capture, shown in the viewfinder at full fidelity for a few seconds
 * right after the click. The photo fills the reticle box exactly; under it,
 * on clear glass, are the date and time and how it was taken.
 */
class PreviewView(ctx: Context) : View(ctx) {
    var photo: Bitmap? = null; set(v) { field = v; invalidate() }
    var info: List<String> = emptyList(); set(v) { field = v; invalidate() }

    companion object { const val W = 1146; const val PHOTO_H = 634; const val LINE = 78; const val H = PHOTO_H + 4 * LINE + 16 }

    init { setBackgroundColor(Color.BLACK) }

    override fun onDraw(c: Canvas) {
        photo?.let { c.drawBitmap(it, null, RectF(0f, 0f, W.toFloat(), PHOTO_H.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG)) }
        info.take(4).forEachIndexed { i, line ->
            val p = Ink.text(context, if (i == 0) Ink.FOG else Ink.MOSS)
            while (p.measureText(line) > W - 8 && p.textSize > 44f) p.textSize -= 2f
            c.drawText(line, 4f, PHOTO_H + 66f + i * LINE, p)
        }
    }
}

/** The head-locked send chip: a step, a bar and a percentage. */
class ChipView(ctx: Context) : View(ctx) {
    var state = UiState(); set(v) { field = v; invalidate() }

    companion object { const val W = 400; const val H = 250 }

    init { setBackgroundColor(Color.BLACK) }

    override fun onDraw(c: Canvas) {
        val s = state
        if (s.chipTitle.isEmpty()) return
        val col = when (s.chipTitle) { "ON GLASS" -> Ink.MOSS; "SENDING" -> Ink.ALPENGLOW; else -> Ink.HIVIS }
        val title = Ink.text(context, col)
        while (title.measureText(s.chipTitle) > W - 8 && title.textSize > 40f) title.textSize -= 2f
        c.drawText(s.chipTitle, 4f, 66f, title)
        if (s.chipPct >= 0) {
            c.drawRect(4f, 92f, W - 4f, 116f, Ink.stroke(col, 4f))
            c.drawRect(4f, 92f, 4f + (W - 8f) * s.chipPct / 100f, 116f, Paint().apply { color = col })
        }
        val sub = Ink.text(context, Ink.FOG)
        val line = if (s.chipPct >= 0) "${s.chipPct}%  ${s.chipSub}" else s.chipSub
        while (sub.measureText(line) > W - 8 && sub.textSize > 40f) sub.textSize -= 2f
        c.drawText(line, 4f, 196f, sub)
    }
}

/** The simulated goggl1: a small head-locked card with the time and the shot count. */
class GoggleView(ctx: Context) : View(ctx) {
    var state = UiState(); set(v) { field = v; invalidate() }

    companion object { const val W = 300; const val H = 150 }

    init { setBackgroundColor(Color.BLACK) }

    override fun onDraw(c: Canvas) {
        c.drawRect(3f, 3f, W - 3f, H - 3f, Ink.stroke(Ink.FOG, 4f))
        val now = java.util.Calendar.getInstance()
        val mono = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.FOG; textSize = 64f; typeface = Typeface.MONOSPACE }
        c.drawText(String.format("%02d:%02d", now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE)), 18f, 70f, mono)
        mono.textSize = 40f; mono.color = if (state.linked) Ink.MOSS else Ink.HEADLAMP
        c.drawText("${state.frames.size} shots", 18f, 124f, mono)
    }
}

/**
 * The reel: the selected capture in colour, what the Glass has or will get
 * beside it, and a strip of five to step through. World-anchored 1.0 m away.
 */
class ReelView(
    ctx: Context,
    private val onSelect: (Int) -> Unit,
    private val onStep: (Int) -> Unit,
    private val onSend: (Int) -> Unit,
) : View(ctx) {
    var state = UiState(); set(v) { field = v; invalidate() }

    companion object { const val W = 1360; const val H = 760 }

    private val cache = object : LruCache<String, Bitmap>(12) {}
    private val hits = ArrayList<Pair<RectF, () -> Unit>>()
    private var hover: RectF? = null
    private var glitch: Bitmap? = null
    private var glitchOf: ByteArray? = null

    init { setBackgroundColor(Color.BLACK) }

    private fun bitmap(path: String, wide: Int): Bitmap? {
        val key = "$path@$wide"
        cache.get(key)?.let { return it }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, Integer.highestOneBit(maxOf(1, o.outWidth / wide))) }
        return BitmapFactory.decodeFile(path, opts)?.also { cache.put(key, it) }
    }

    private fun glitchBitmap(bits: ByteArray): Bitmap {
        if (glitchOf === bits) glitch?.let { return it }
        val px = IntArray(128 * 64) { i -> if (bits[i shr 3].toInt() and (0x80 shr (i and 7)) != 0) Ink.FOG else Color.BLACK }
        // i indexes pixels row-major; the byte is (y*16 + x/8) == i shr 3.
        return Bitmap.createBitmap(px, 128, 64, Bitmap.Config.ARGB_8888).also { glitch = it; glitchOf = bits }
    }

    override fun onDraw(c: Canvas) {
        hits.clear()
        val s = state
        val centre = Ink.text(context, Ink.FOG).apply { textAlign = Paint.Align.CENTER }
        val sel = s.frames.firstOrNull { it.n == s.selected }
        if (sel == null) {
            c.drawText("NO CAPTURES YET", W / 2f, H / 2f - 20f, centre)
            c.drawText("PINCH TO SHOOT", W / 2f, H / 2f + 70f, centre.apply { color = Ink.ALPENGLOW })
            return
        }
        val sharp = Paint().apply { isFilterBitmap = false }
        val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
        val isGlass = sel.n == s.onGlass

        // What the Glass has, or will get.
        val card = RectF(225f, 110f, 540f, 110f + 157.5f)
        val cardCol = if (isGlass) Ink.MOSS else Ink.ALPENGLOW
        val label = Ink.text(context, cardCol)
        val word = if (isGlass) "ON GLASS" else when (sel.state) { "sending" -> "SENDING"; "notSent" -> "NOT SENT"; else -> "GLITCH" }
        while (label.measureText(word) > 315f && label.textSize > 40f) label.textSize -= 2f
        c.drawText(word, card.left, 84f, label)
        s.bits?.takeIf { it.size == 1024 }?.let { c.drawBitmap(glitchBitmap(it), null, card, sharp) }
        c.drawRect(card, Ink.stroke(cardCol, 4f))

        // The selected capture, in colour.
        val frame = RectF(575f, 20f, 1135f, 335f)
        bitmap(sel.path, 560)?.let { c.drawBitmap(it, null, frame, smooth) }
        c.drawRect(frame, Ink.stroke(Ink.FOG, 4f))
        c.drawText("#${sel.n}", frame.left, 408f, Ink.text(context, Ink.FOG))
        c.drawText(sel.clock, frame.right, 408f, Ink.text(context, Ink.FOG).apply { textAlign = Paint.Align.RIGHT })

        // Send: only for a frame that is not the one on the Glass.
        if (!isGlass && sel.state != "sending" && s.bits != null) {
            val btn = RectF(575f, 436f, 1135f, 546f)
            c.drawRoundRect(btn, 55f, 55f, Ink.stroke(Ink.ALPENGLOW, if (hover == btn) 12f else 6f))
            c.drawText(if (sel.state == "notSent") "RETRY SEND" else "SEND TO GLASS", btn.centerX(), btn.centerY() + 23f, centre)
            hits += btn to { onSend(sel.n) }
        }

        // The strip: five around the selection, newest on the right.
        val i = s.frames.indexOfFirst { it.n == s.selected }
        val first = (i - 2).coerceIn(0, maxOf(0, s.frames.size - 5))
        val shown = s.frames.subList(first, minOf(s.frames.size, first + 5))
        var x = 172f + (5 - shown.size) * 105f
        for (f in shown) {
            val r = RectF(x, 600f, x + 175f, 698f)
            bitmap(f.path, 175)?.let { c.drawBitmap(it, null, r, smooth) }
            val col = if (f.n == s.onGlass) Ink.MOSS else Ink.FOG
            c.drawRect(r, Ink.stroke(col, if (f.n == s.selected || hover == r) 10f else 2f))
            hits += r to { onSelect(f.n) }
            x += 210f
        }
        if (i > 0) chevron(c, RectF(40f, 597f, 145f, 702f), -1)
        if (i < s.frames.size - 1) chevron(c, RectF(1215f, 597f, 1320f, 702f), 1)
    }

    private fun chevron(c: Canvas, r: RectF, d: Int) {
        val p = Ink.stroke(Ink.FOG, if (hover == r) 14f else 8f).apply { strokeCap = Paint.Cap.ROUND }
        val tip = r.centerX() + d * 22f; val back = r.centerX() - d * 22f
        c.drawLine(back, r.top + 18f, tip, r.centerY(), p)
        c.drawLine(tip, r.centerY(), back, r.bottom - 18f, p)
        hits += r to { onStep(d) }
    }

    private fun hit(x: Float, y: Float) = hits.firstOrNull { it.first.contains(x, y) }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) hit(e.x, e.y)?.let { Sound.play("tick"); it.second() }
        return true
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        val h = if (e.actionMasked == MotionEvent.ACTION_HOVER_EXIT) null else hit(e.x, e.y)?.first
        if (h != hover) { hover = h; invalidate() }
        return true
    }
}
