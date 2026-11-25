package app.speaker.dictate

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import app.speaker.dictate.CharacterBubble.Mode
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Maya, the premium character: hand-drawn poses (res/drawable-nodpi/maya_*.png, made from the user's own artwork by
 * .ai-workspace/scratch/character-art/make_maya.py: transparent, all cropped to one shared 9:16 box so they line up).
 *
 *  - VIBING:    idle pose (laptop closed at her side), gentle breathing; goes still after a while to save battery.
 *  - LISTENING: laptop open. While the user talks she types: typing 1 / listening / typing 2 / listening.
 *  - THINKING:  thinking pose (hand on chin) with three pulsing dots.
 * Pose changes crossfade. Mirrored when docked on the right edge (she faces right in the art).
 */
class MayaView(context: Context) : CharacterBubble(context) {

    override var mode = Mode.VIBING
        set(v) {
            if (field == v) return
            field = v
            wake()
        }

    override var speaking = false
        set(v) { field = v; if (v) lastNudge = now(); wake() }

    override var faceLeft = false
        set(v) { if (field != v) { field = v; invalidate() } }

    override fun nudge() { lastNudge = now(); wake() }

    override fun wake() {
        lastActivity = now()
        removeCallbacks(tick)
        invalidate()
    }

    // ------------------------------------------------------------------ frames

    private fun now() = SystemClock.uptimeMillis()
    private val start = now()
    private var lastActivity = now()
    private var lastNudge = 0L
    private val tick = Runnable { invalidate() }

    private val idle = frame(R.drawable.maya_idle)
    private val listen = frame(R.drawable.maya_listen)
    private val type1 = frame(R.drawable.maya_type1)
    private val type2 = frame(R.drawable.maya_type2)
    private val think = frame(R.drawable.maya_think)

    private var shown: Bitmap? = null
    private var previous: Bitmap? = null
    private var fadeStart = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF6B4A36.toInt() }
    private val dst = RectF()

    private fun frame(res: Int): Bitmap = cache.getOrPut(res) {
        BitmapFactory.decodeResource(resources, res, BitmapFactory.Options().apply { inScaled = false })
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        val anim = ValueAnimator.areAnimatorsEnabled()
        val typing = mode == Mode.LISTENING && (speaking || t - lastNudge < NUDGE_MS)
        val target = when (mode) {
            Mode.VIBING -> idle
            Mode.THINKING -> think
            Mode.LISTENING -> if (typing && anim) {
                when (((t - start) / TYPE_FRAME_MS % 4).toInt()) { 0 -> type1; 2 -> type2; else -> listen }
            } else listen
        }
        // Crossfade between poses (not between typing frames, which swap instantly like real keystrokes).
        val typingSwap = typing && shown != null && shown !== idle && shown !== think && target !== idle && target !== think
        if (target !== shown) {
            previous = if (typingSwap || !anim) null else shown
            shown = target
            fadeStart = t
        }
        val fade = if (previous == null) 1f else ((t - fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f)
        if (fade >= 1f) previous = null

        // Fit the 9:16 art into the window, feet on the bottom edge.
        val b = target
        val s = min(width / b.width.toFloat(), height / b.height.toFloat())
        val w = b.width * s; val h = b.height * s
        val left = (width - w) / 2f
        val top = height - h
        val vibing = mode == Mode.VIBING && t - lastActivity < VIBE_MS && anim && !still
        val breath = if (vibing) 1f + 0.008f * sin((t - start) / 1000f * 2f * PI.toFloat() / BREATH_S) else 1f

        canvas.save()
        if (faceLeft) canvas.scale(-1f, 1f, width / 2f, 0f)
        canvas.scale(1f, breath, width / 2f, height.toFloat()) // breathing: a tiny rise from the feet
        dst.set(left, top, left + w, top + h)
        previous?.let { paint.alpha = ((1f - fade) * 255).toInt(); canvas.drawBitmap(it, null, dst, paint) }
        paint.alpha = (fade * 255).toInt()
        canvas.drawBitmap(b, null, dst, paint)
        paint.alpha = 255
        if (mode == Mode.THINKING) {
            // Three dots above her head, pulsing one after another.
            val cy = top + h * 0.04f
            for (i in 0..2) {
                val phase = ((t - start) / 1000f * 2.2f - i * 0.25f)
                val a = if (anim) (0.35f + 0.65f * ((sin(phase * 2 * PI.toFloat()) + 1f) / 2f)) else 0.8f
                dot.alpha = (a * 255).toInt()
                canvas.drawCircle(left + w * (0.62f + i * 0.09f), cy, w * 0.032f, dot)
            }
        }
        canvas.restore()

        // Frames only while something moves; nothing at rest.
        removeCallbacks(tick)
        if (!anim || !isShown) return
        when {
            previous != null -> postInvalidateOnAnimation()
            typing || mode == Mode.THINKING -> postOnAnimationDelayed(tick, 33)
            vibing -> postOnAnimationDelayed(tick, 50)
            mode == Mode.LISTENING && t - lastNudge < NUDGE_MS + 100 -> postOnAnimationDelayed(tick, 60)
            else -> Unit
        }
    }

    private companion object {
        const val NUDGE_MS = 700L
        const val VIBE_MS = 30_000L
        const val TYPE_FRAME_MS = 150L
        const val FADE_MS = 220L
        const val BREATH_S = 3.4f
        /** Decoded once per process (a few hundred KB each), shared by the bubble and the store preview. */
        val cache = HashMap<Int, Bitmap>()
    }
}
