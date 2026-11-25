package app.speaker.dictate

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import app.speaker.dictate.CharacterBubble.Mode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Maya, the premium character, drawn from the user's own artwork with continuous motion.
 *
 * Each state uses ONE drawing (res/drawable-nodpi/maya_{idle,listen,think}.png). The drawings are aligned on her legs
 * and feet (D:\Projects\maya-frames: align.py + build_keys.py), so switching states never shifts her body. Motion comes
 * from bending the drawing on a fine mesh ([Canvas.drawBitmapMesh]) every frame, like Live2D-style animation:
 *  - breathing: torso and head rise and fall, legs stay planted;
 *  - head: slow sway (idle), small nods while typing, a thoughtful tilt (thinking), turning around the neck;
 *  - typing: the hands area presses down left and right alternately, the laptop bounces a little.
 * Every area has soft edges, so the drawing never tears; frames are as smooth as the screen. Region boxes are in
 * normalized image coordinates from work/regions.json. Mirrored on the right edge (she faces right in the art).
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

    // ------------------------------------------------------------------ drawings and regions

    /** Animated areas of one drawing (normalized 0..1): boxes are x0, y0, x1, y1; pivot is the neck. */
    private class Pose(
        val bitmap: Bitmap,
        val head: FloatArray, val pivot: FloatArray, val torso: FloatArray,
        val hands: FloatArray, val laptop: FloatArray,
    )

    private val idle = Pose(frame(R.drawable.maya_idle),
        head = floatArrayOf(0.24f, 0.0243f, 0.5643f, 0.2038f), pivot = floatArrayOf(0.4076f, 0.2099f),
        torso = floatArrayOf(0.2724f, 0.2007f, 0.6076f, 0.4258f),
        hands = floatArrayOf(0.2941f, 0.4197f, 0.5265f, 0.5505f), laptop = floatArrayOf(0.2941f, 0.4197f, 0.5265f, 0.5505f))
    private val listen = Pose(frame(R.drawable.maya_listen),
        head = floatArrayOf(0.2022f, 0.0365f, 0.5589f, 0.2099f), pivot = floatArrayOf(0.3968f, 0.219f),
        torso = floatArrayOf(0.2346f, 0.2068f, 0.5373f, 0.4258f),
        hands = floatArrayOf(0.4238f, 0.2859f, 0.6886f, 0.3601f), laptop = floatArrayOf(0.5859f, 0.222f, 0.7665f, 0.3479f))
    private val think = Pose(frame(R.drawable.maya_think),
        head = floatArrayOf(0.213f, 0.0426f, 0.5589f, 0.2129f), pivot = floatArrayOf(0.4076f, 0.2263f),
        torso = floatArrayOf(0.2346f, 0.2068f, 0.5589f, 0.4258f),
        hands = floatArrayOf(0.5049f, 0.219f, 0.7805f, 0.3437f), laptop = floatArrayOf(0.5049f, 0.219f, 0.7805f, 0.3437f))

    private fun frame(res: Int): Bitmap = cache.getOrPut(res) {
        BitmapFactory.decodeResource(resources, res, BitmapFactory.Options().apply { inScaled = false })
    }

    // ------------------------------------------------------------------ timing

    private fun now() = SystemClock.uptimeMillis()
    private val start = now()
    private var lastFrame = 0L
    private var lastActivity = now()
    private var lastNudge = 0L
    private var typeAmt = 0f
    private val tick = Runnable { invalidate() }

    private var shown: Pose? = null
    private var previous: Pose? = null
    private var transStart = 0L
    private var transMs = 0L

    /** The part that travels between poses: hands + laptop. */
    private fun moving(p: Pose) = floatArrayOf(
        min(p.hands[0], p.laptop[0]), min(p.hands[1], p.laptop[1]),
        maxOf(p.hands[2], p.laptop[2]), maxOf(p.hands[3], p.laptop[3]))

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF6B4A36.toInt() }
    private val verts = FloatArray((MESH_W + 1) * (MESH_H + 1) * 2)

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    /** 0 outside the box, 1 inside, with a soft edge of [f] (normalized units). */
    private fun weight(b: FloatArray, u: Float, v: Float, f: Float = FEATHER): Float =
        smooth(b[0] - f, b[0] + f, u) * (1 - smooth(b[2] - f, b[2] + f, u)) *
            smooth(b[1] - f, b[1] + f, v) * (1 - smooth(b[3] - f, b[3] + f, v))

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /**
     * Bends [p] for time [sec] into [verts] (view coordinates of a w x h image at left/top). Offsets are fractions of
     * the image height, so the motion is the same at any size.
     */
    private fun deform(p: Pose, sec: Float, left: Float, top: Float, w: Float, h: Float, life: Float,
                       move: FloatArray? = null, mdx: Float = 0f, mdy: Float = 0f) {
        val breath = sin(sec * 2 * PI.toFloat() / BREATH_S) * BREATH * life
        val headAngle = when {
            p === think -> (-2.2f + 0.9f * sin(sec * 2 * PI.toFloat() / 5.5f)) * life
            p === listen -> (0.5f * sin(sec * 2 * PI.toFloat() / 4.2f) + 1.1f * typeAmt * sin(sec * 2 * PI.toFloat() * 1.6f)) * life
            else -> 1.3f * sin(sec * 2 * PI.toFloat() / 4.8f) * life
        }
        val rad = Math.toRadians(headAngle.toDouble())
        val ca = cos(rad).toFloat(); val sa = sin(rad).toFloat()
        val px = p.pivot[0]; val py = p.pivot[1]
        val tap = 2 * PI.toFloat() * TAP_HZ * sec
        val handsMid = (p.hands[0] + p.hands[2]) / 2
        var i = 0
        for (row in 0..MESH_H) {
            val v = row / MESH_H.toFloat()
            for (col in 0..MESH_W) {
                val u = col / MESH_W.toFloat()
                var du = 0f; var dv = 0f
                // Breathing: everything above the waist rises a little; legs stay planted.
                val upper = 1 - smooth(0.40f, 0.52f, v)
                dv -= breath * upper
                // Head turns around the neck (soft-edged so the neck and hair bend, not tear).
                val hw = weight(p.head, u, v, 0.05f)
                if (hw > 0f) {
                    val rx = (u - px) * w; val ry = (v - py) * h
                    du += ((rx * ca - ry * sa) - rx) / w * hw
                    dv += ((rx * sa + ry * ca) - ry) / h * hw
                }
                // Typing: the hands press down left and right alternately; the laptop bounces a little.
                if (typeAmt > 0.01f && p === listen) {
                    val hand = weight(p.hands, u, v)
                    if (hand > 0f) {
                        val phase = if (u < handsMid) 0f else PI.toFloat()
                        dv += TYPE_PRESS * typeAmt * hand * (0.5f + 0.5f * sin(tap + phase))
                    }
                    val lap = weight(p.laptop, u, v)
                    if (lap > 0f) dv += TYPE_PRESS * 0.25f * typeAmt * lap * (0.5f + 0.5f * sin(tap * 2))
                }
                // Idle: the hand holding the laptop sways gently with her breathing.
                if (p === idle) {
                    val hand = weight(p.hands, u, v)
                    if (hand > 0f) du += 0.004f * life * hand * sin(sec * 2 * PI.toFloat() / 4.8f + 0.6f)
                }
                // Pose change: the hands + laptop area travels toward the other pose's (see onDraw).
                if (move != null && (mdx != 0f || mdy != 0f)) {
                    val mw = weight(move, u, v, MOVE_FEATHER)
                    du += mdx * mw; dv += mdy * mw
                }
                verts[i++] = left + (u + du) * w
                verts[i++] = top + (v + dv) * h
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        val dt = if (lastFrame == 0L) 0f else ((t - lastFrame) / 1000f).coerceAtMost(0.1f)
        lastFrame = t
        val anim = ValueAnimator.areAnimatorsEnabled()
        val sec = (t - start) / 1000f
        val typing = mode == Mode.LISTENING && (speaking || t - lastNudge < NUDGE_MS) && anim
        typeAmt += ((if (typing) 1f else 0f) - typeAmt) * min(1f, dt * if (typing) 10f else 4f)
        if (typeAmt < 0.01f) typeAmt = 0f

        val target = when (mode) { Mode.VIBING -> idle; Mode.LISTENING -> listen; Mode.THINKING -> think }
        if (target !== shown) {
            previous = if (anim) shown else null
            // The big move (laptop up from her side, or back down) takes longer than listening <-> thinking.
            transMs = if (shown === idle || target === idle) IDLE_TRANS_MS else TRANS_MS
            shown = target
            transStart = t
        }
        // Morph progress: the hands/laptop travel over the whole time (eased); the drawings swap only in the middle.
        val tp = if (previous == null) 1f else ((t - transStart) / transMs.toFloat()).coerceIn(0f, 1f)
        if (tp >= 1f) previous = null
        val travel = tp * tp * (3 - 2 * tp)
        val incoming = if (previous == null) 1f else smooth(0.40f, 0.62f, tp)
        val outgoing = if (previous == null) 0f else 1f - smooth(0.58f, 0.78f, tp)

        // Alive while something is happening; idle goes still after a while to save battery.
        val idleAlive = mode == Mode.VIBING && t - lastActivity < VIBE_MS
        val life = if (!anim || still) 0f else if (mode == Mode.VIBING && !idleAlive) 0f else 1f

        val b = target.bitmap
        val s = min(width / b.width.toFloat(), height / b.height.toFloat())
        val w = b.width * s; val h = b.height * s
        val left = (width - w) / 2f
        val top = height - h

        canvas.save()
        if (faceLeft) canvas.scale(-1f, 1f, width / 2f, 0f)
        val prev = previous
        if (prev != null) {
            // Old pose stays solid while its hands/laptop travel toward the new pose; it fades out at the end.
            val from = moving(prev); val to = moving(target)
            val dx = (to[0] + to[2] - from[0] - from[2]) / 2; val dy = (to[1] + to[3] - from[1] - from[3]) / 2
            if (outgoing > 0f) {
                deform(prev, sec, left, top, w, h, life, from, travel * dx, travel * dy)
                paint.alpha = (outgoing * 255).toInt()
                canvas.drawBitmapMesh(prev.bitmap, MESH_W, MESH_H, verts, 0, null, 0, paint)
            }
            // New pose's hands/laptop arrive from where the old ones were.
            deform(target, sec, left, top, w, h, life, to, -(1 - travel) * dx, -(1 - travel) * dy)
        } else {
            deform(target, sec, left, top, w, h, life)
        }
        paint.alpha = (incoming * 255).toInt()
        canvas.drawBitmapMesh(b, MESH_W, MESH_H, verts, 0, null, 0, paint)
        paint.alpha = 255
        if (mode == Mode.THINKING) {
            val cy = top + h * 0.035f
            for (i in 0..2) {
                val phase = sec * 2.2f - i * 0.25f
                val a = if (anim) 0.35f + 0.65f * ((sin(phase * 2 * PI.toFloat()) + 1f) / 2f) else 0.8f
                dot.alpha = (a * 255).toInt()
                canvas.drawCircle(left + w * (0.60f + i * 0.08f), cy, w * 0.026f, dot)
            }
        }
        canvas.restore()

        // Smooth frames only while she moves; nothing at rest.
        removeCallbacks(tick)
        if (!anim || !isShown || still && previous == null) return
        when {
            previous != null || typeAmt > 0f -> postInvalidateOnAnimation()
            mode == Mode.LISTENING || mode == Mode.THINKING -> postOnAnimationDelayed(tick, 33)
            idleAlive -> postOnAnimationDelayed(tick, 33)
            else -> Unit
        }
    }

    private companion object {
        const val MESH_W = 14
        const val MESH_H = 24
        const val FEATHER = 0.035f
        const val BREATH = 0.0035f     // fraction of image height (~2 px at 640)
        const val BREATH_S = 3.6f
        const val TYPE_PRESS = 0.0075f // hands press down ~5 px at 640
        const val TAP_HZ = 3.8f
        const val NUDGE_MS = 700L
        const val VIBE_MS = 30_000L
        const val IDLE_TRANS_MS = 800L // laptop comes up from her side / goes back down
        const val TRANS_MS = 450L      // listening <-> thinking
        const val MOVE_FEATHER = 0.06f
        /** Decoded once per process, shared by the bubble and the store preview. */
        val cache = HashMap<Int, Bitmap>()
    }
}
