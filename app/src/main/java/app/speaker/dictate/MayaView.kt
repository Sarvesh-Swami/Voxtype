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
 * Maya, the premium character: hand-drawn poses from the user's own artwork, plus AI in-between frames (RIFE) for
 * smooth motion. All frames are transparent and cropped to one shared 9:16 box, so they line up exactly
 * (res/drawable-nodpi/maya_*.png, built by the separate D:\Projects\maya-frames project).
 *
 *  - VIBING:    idle pose (laptop at her side), gentle breathing; goes still after a while to save battery.
 *  - LISTENING: laptop open. While the user talks she types: a 16-frame loop (listening -> typing 1 -> back ->
 *               typing 2 -> back, ~16 fps); when the talking stops she finishes the stroke and settles.
 *  - THINKING:  her hand rises to her chin (3 in-betweens), with three pulsing dots; reversed when she goes back.
 * Idle <-> laptop poses crossfade (the laptop move is too big for interpolation). Mirrored on the right edge.
 */
class MayaView(context: Context) : CharacterBubble(context) {

    override var mode = Mode.VIBING
        set(v) {
            if (field == v) return
            val old = field
            field = v
            transition = when {
                old == Mode.LISTENING && v == Mode.THINKING -> thinkIn
                old == Mode.THINKING && v == Mode.LISTENING -> thinkOut
                else -> null
            }
            transitionStart = now()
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
    private val think = frame(R.drawable.maya_think)

    /** Typing loop: two strokes, each in and back out, starting and ending on the listening pose. */
    private val typing: List<Bitmap> = listOf(
        listen, frame(R.drawable.maya_lt1_1), frame(R.drawable.maya_lt1_2), frame(R.drawable.maya_lt1_3),
        frame(R.drawable.maya_type1), frame(R.drawable.maya_lt1_3), frame(R.drawable.maya_lt1_2), frame(R.drawable.maya_lt1_1),
        listen, frame(R.drawable.maya_lt2_1), frame(R.drawable.maya_lt2_2), frame(R.drawable.maya_lt2_3),
        frame(R.drawable.maya_type2), frame(R.drawable.maya_lt2_3), frame(R.drawable.maya_lt2_2), frame(R.drawable.maya_lt2_1),
    )
    private val thinkIn = listOf(frame(R.drawable.maya_lk_1), frame(R.drawable.maya_lk_2), frame(R.drawable.maya_lk_3), think)
    private val thinkOut = listOf(frame(R.drawable.maya_lk_3), frame(R.drawable.maya_lk_2), frame(R.drawable.maya_lk_1), listen)

    private var loopIndex = 0
    private var lastStep = 0L
    private var transition: List<Bitmap>? = null
    private var transitionStart = 0L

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

    /** Picks this frame's picture and says whether more frames are needed soon. */
    private fun pick(t: Long, anim: Boolean, typing: Boolean): Pair<Bitmap, Boolean> {
        transition?.let { seq ->
            val i = ((t - transitionStart) / TRANSITION_FRAME_MS).toInt()
            if (i < seq.size && anim) return seq[i] to true
            transition = null
        }
        return when (mode) {
            Mode.VIBING -> idle to false
            Mode.THINKING -> think to false
            Mode.LISTENING -> {
                if (!anim) return listen to false
                // Keep stepping while typing, and after it stops until the loop is back on the listening pose.
                val busy = typing || loopIndex % 8 != 0
                if (busy && t - lastStep >= TYPE_FRAME_MS) {
                    loopIndex = (loopIndex + 1) % this.typing.size
                    lastStep = t
                }
                this.typing[loopIndex] to (busy || loopIndex % 8 != 0)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        val anim = ValueAnimator.areAnimatorsEnabled()
        val typing = mode == Mode.LISTENING && (speaking || t - lastNudge < NUDGE_MS)
        if (mode != Mode.LISTENING) loopIndex = 0
        val (target, moving) = pick(t, anim, typing)

        // Crossfade only between the idle pose and the laptop poses; sequence frames swap directly.
        if (target !== shown) {
            val fadeIt = anim && shown != null && ((target === idle) != (shown === idle))
            previous = if (fadeIt) shown else null
            shown = target
            fadeStart = t
        }
        val fade = if (previous == null) 1f else ((t - fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f)
        if (fade >= 1f) previous = null

        // Fit the 9:16 art into the window, feet on the bottom edge.
        val s = min(width / target.width.toFloat(), height / target.height.toFloat())
        val w = target.width * s; val h = target.height * s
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
        canvas.drawBitmap(target, null, dst, paint)
        paint.alpha = 255
        if (mode == Mode.THINKING && transition == null) {
            val cy = top + h * 0.04f
            for (i in 0..2) {
                val phase = (t - start) / 1000f * 2.2f - i * 0.25f
                val a = if (anim) 0.35f + 0.65f * ((sin(phase * 2 * PI.toFloat()) + 1f) / 2f) else 0.8f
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
            transition != null || moving -> postOnAnimationDelayed(tick, 16)
            mode == Mode.THINKING -> postOnAnimationDelayed(tick, 33)
            vibing -> postOnAnimationDelayed(tick, 50)
            mode == Mode.LISTENING && t - lastNudge < NUDGE_MS + 100 -> postOnAnimationDelayed(tick, 60)
            else -> Unit
        }
    }

    private companion object {
        const val NUDGE_MS = 700L
        const val VIBE_MS = 30_000L
        const val TYPE_FRAME_MS = 60L       // ~16 fps typing loop (16 frames ≈ 1 s per two keystrokes)
        const val TRANSITION_FRAME_MS = 70L // hand to chin in ~0.28 s
        const val FADE_MS = 220L
        const val BREATH_S = 3.4f
        /** Decoded once per process (≈0.5 MB each), shared by the bubble and the store preview. */
        val cache = HashMap<Int, Bitmap>()
    }
}
