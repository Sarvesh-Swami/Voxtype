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
 * Each state uses ONE drawing (res/drawable-nodpi/maya_{idle,listen,think}.png), aligned on her legs and feet
 * (D:\Projects\maya-frames: align.py, build_keys.py). Motion = bending the drawing on a mesh every frame
 * ([Canvas.drawBitmapMesh]): breathing, head turns around the neck, typing hands pressing alternately.
 *
 * Pose changes are morphs, not cuts: the old pose's head and torso turn/shift into the new pose's position (measured
 * per pair by match_regions.py), its hands + laptop travel to where the new pose holds them, and the new pose starts
 * from the old position and settles. The two drawings swap only in a short window mid-move, when they coincide.
 * Thinking is only shown if it lasts THINK_DELAY_MS (the short "finishing the last phrase" moment is skipped).
 * Desktop check with the same maths: maya-frames/emulate.py (frame-by-frame sheets).
 */
class MayaView(context: Context) : CharacterBubble(context) {

    override var mode = Mode.VIBING
        set(v) {
            if (field == v) return
            field = v
            if (v == Mode.THINKING) thinkSince = now()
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
    ) {
        /** The part that travels between poses: hands + laptop. */
        val moving = floatArrayOf(minOf(hands[0], laptop[0]), minOf(hands[1], laptop[1]),
            maxOf(hands[2], laptop[2]), maxOf(hands[3], laptop[3]))
    }

    /** How one body part of pose A turns (degrees, counter-clockwise on screen) and shifts to line up with pose B. */
    private class Move(val head: Boolean, val angle: Float, val dx: Float, val dy: Float) {
        fun inverse() = Move(head, -angle, -dx, -dy)
    }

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

    // Measured by match_regions.py (work/match.json).
    private val idleToListen = listOf(Move(true, -9.0f, -0.0417f, 0.0359f), Move(false, 1.4f, -0.0389f, 0.0234f))
    private val listenToThink = listOf(Move(true, -0.4f, -0.0222f, -0.0016f), Move(false, 0.8f, -0.0194f, -0.0063f))

    private fun moves(from: Pose, to: Pose): List<Move> = when {
        from === idle && to === listen -> idleToListen
        from === listen && to === idle -> idleToListen.map { it.inverse() }
        from === listen && to === think -> listenToThink
        from === think && to === listen -> listenToThink.map { it.inverse() }
        from === idle && to === think -> idleToListen.zip(listenToThink) { a, b -> Move(a.head, a.angle + b.angle, a.dx + b.dx, a.dy + b.dy) }
        from === think && to === idle -> idleToListen.zip(listenToThink) { a, b -> Move(a.head, -(a.angle + b.angle), -(a.dx + b.dx), -(a.dy + b.dy)) }
        else -> emptyList()
    }

    private fun frame(res: Int): Bitmap = cache.getOrPut(res) {
        BitmapFactory.decodeResource(resources, res, BitmapFactory.Options().apply { inScaled = false })
    }

    // ------------------------------------------------------------------ timing

    private fun now() = SystemClock.uptimeMillis()
    private val start = now()
    private var lastFrame = 0L
    private var lastActivity = now()
    private var lastNudge = 0L
    private var thinkSince = 0L
    private var typeAmt = 0f
    private val tick = Runnable { invalidate() }

    private var shownMode = Mode.VIBING
    private var shown: Pose? = null
    private var previous: Pose? = null
    private var transStart = 0L
    private var transMs = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF6B4A36.toInt() }
    private val verts = FloatArray((MESH_W + 1) * (MESH_H + 1) * 2)

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    /** 0 outside the box, 1 inside, with a soft edge of [f] (normalized units). */
    private fun weight(b: FloatArray, u: Float, v: Float, f: Float): Float =
        smooth(b[0] - f, b[0] + f, u) * (1 - smooth(b[2] - f, b[2] + f, u)) *
            smooth(b[1] - f, b[1] + f, v) * (1 - smooth(b[3] - f, b[3] + f, v))

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /**
     * Bends pose [p] for time [sec] into [verts] (a w x h image at left/top). [parts] turn/shift by [amount]
     * (1 = all the way to the other pose, negative = from it); [travel] moves the hands + laptop by (tdx, tdy).
     */
    private fun deform(p: Pose, sec: Float, left: Float, top: Float, w: Float, h: Float, life: Float,
                       parts: List<Move> = emptyList(), amount: Float = 0f, tdx: Float = 0f, tdy: Float = 0f,
                       dip: Float = 0f) {
        val breath = sin(sec * 2 * PI.toFloat() / BREATH_S) * BREATH * life
        val headAngle = when {
            p === think -> (-1.6f + 0.9f * sin(sec * 2 * PI.toFloat() / 5.5f)) * life
            p === listen -> (0.5f * sin(sec * 2 * PI.toFloat() / 4.2f) + 1.1f * typeAmt * sin(sec * 2 * PI.toFloat() * 1.6f)) * life
            else -> 1.3f * sin(sec * 2 * PI.toFloat() / 4.8f) * life
        }
        val tap = 2 * PI.toFloat() * TAP_HZ * sec
        val handsMid = (p.hands[0] + p.hands[2]) / 2
        var i = 0
        for (row in 0..MESH_H) {
            val v = row / MESH_H.toFloat()
            for (col in 0..MESH_W) {
                val u = col / MESH_W.toFloat()
                var x = u * w; var y = v * h
                // Pose change: head and torso turn/shift toward the other pose (around this pose's neck).
                for (m in parts) {
                    val box = if (m.head) p.head else p.torso
                    val wt = weight(box, u, v, if (m.head) 0.05f else 0.04f) * amount
                    if (wt == 0f) continue
                    val a = Math.toRadians((m.angle * wt).toDouble())
                    val ca = cos(a).toFloat(); val sa = sin(a).toFloat()
                    val cx = p.pivot[0] * w; val cy = p.pivot[1] * h
                    val rx = x - cx; val ry = y - cy
                    x = cx + rx * ca + ry * sa + m.dx * w * wt
                    y = cy - rx * sa + ry * ca + m.dy * h * wt
                }
                var du = 0f; var dv = 0f
                // Breathing: everything above the waist rises a little; legs stay planted.
                dv -= breath * (1 - smooth(0.40f, 0.52f, v))
                // Pose change: she dips slightly (knees give, feet planted) as the drawings swap.
                if (dip != 0f) dv += dip * (1 - v)
                // Head sways / nods around the neck.
                val hw = weight(p.head, u, v, 0.05f)
                if (hw > 0f && headAngle != 0f) {
                    val a = Math.toRadians((headAngle * hw).toDouble())
                    val rx = (u - p.pivot[0]) * w; val ry = (v - p.pivot[1]) * h
                    du += ((rx * cos(a) - ry * sin(a)).toFloat() - rx) / w
                    dv += ((rx * sin(a) + ry * cos(a)).toFloat() - ry) / h
                }
                // Typing: the hands press down left and right alternately; the laptop bounces a little.
                if (typeAmt > 0.01f && p === listen) {
                    val hand = weight(p.hands, u, v, FEATHER)
                    if (hand > 0f) dv += TYPE_PRESS * typeAmt * hand * (0.5f + 0.5f * sin(tap + if (u < handsMid) 0f else PI.toFloat()))
                    val lap = weight(p.laptop, u, v, FEATHER)
                    if (lap > 0f) dv += TYPE_PRESS * 0.25f * typeAmt * lap * (0.5f + 0.5f * sin(tap * 2))
                }
                // Idle: the hand holding the laptop sways gently.
                if (p === idle) {
                    val hand = weight(p.hands, u, v, FEATHER)
                    if (hand > 0f) du += 0.004f * life * hand * sin(sec * 2 * PI.toFloat() / 4.8f + 0.6f)
                }
                // Pose change: hands + laptop travel.
                if (tdx != 0f || tdy != 0f) {
                    val mw = weight(p.moving, u, v, MOVE_FEATHER)
                    du += tdx * mw; dv += tdy * mw
                }
                verts[i++] = left + x + du * w
                verts[i++] = top + y + dv * h
            }
        }
    }

    private fun poseFor(m: Mode) = when (m) { Mode.VIBING -> idle; Mode.LISTENING -> listen; Mode.THINKING -> think }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        val dt = if (lastFrame == 0L) 0f else ((t - lastFrame) / 1000f).coerceAtMost(0.1f)
        lastFrame = t
        val anim = ValueAnimator.areAnimatorsEnabled()
        val sec = (t - start) / 1000f

        // Short thinking moments (finishing the last phrase) keep the current pose.
        val thinkPending = mode == Mode.THINKING && t - thinkSince < THINK_DELAY_MS && shownMode != Mode.THINKING
        if (!thinkPending) shownMode = mode
        val typing = shownMode == Mode.LISTENING && (speaking || t - lastNudge < NUDGE_MS) && anim
        typeAmt += ((if (typing) 1f else 0f) - typeAmt) * min(1f, dt * if (typing) 10f else 4f)
        if (typeAmt < 0.01f) typeAmt = 0f

        val target = poseFor(shownMode)
        if (target !== shown) {
            // A new change starts from wherever the current drawing is (no snapping back mid-move).
            previous = if (anim && shown != null) shown else null
            transMs = if (shown === idle || target === idle) IDLE_TRANS_MS else TRANS_MS
            shown = target
            transStart = t
        }
        val tp = if (previous == null) 1f else ((t - transStart) / transMs.toFloat()).coerceIn(0f, 1f)
        if (tp >= 1f) previous = null
        val travel = tp * tp * (3 - 2 * tp)
        val incoming = if (previous == null) 1f else smooth(SWAP_IN_0, SWAP_IN_1, tp)
        val outgoing = if (previous == null) 0f else 1f - smooth(SWAP_OUT_0, SWAP_OUT_1, tp)

        val idleAlive = shownMode == Mode.VIBING && t - lastActivity < VIBE_MS
        val life = if (!anim || still) 0f else if (shownMode == Mode.VIBING && !idleAlive && previous == null) 0f else 1f

        val b = target.bitmap
        val s = min(width / b.width.toFloat(), height / b.height.toFloat())
        val w = b.width * s; val h = b.height * s
        val left = (width - w) / 2f
        val top = height - h

        canvas.save()
        if (faceLeft) canvas.scale(-1f, 1f, width / 2f, 0f)
        val prev = previous
        if (prev != null) {
            val parts = moves(prev, target)
            val dx = (target.moving[0] + target.moving[2] - prev.moving[0] - prev.moving[2]) / 2
            val dy = (target.moving[1] + target.moving[3] - prev.moving[1] - prev.moving[3]) / 2
            // The laptop + hands only lift part of the way in each drawing (a long drag would stretch the vest);
            // the two meet in the middle, where the drawings swap quickly.
            val reach = LAPTOP_REACH
            // The dip peaks at the swap, so the cut reads as part of one movement.
            val dip = DIP * sin(PI.toFloat() * tp).let { it * it } * life
            if (outgoing > 0f) {
                deform(prev, sec, left, top, w, h, life, parts, travel, travel * reach * dx, travel * reach * dy, dip)
                paint.alpha = (outgoing * 255).toInt()
                canvas.drawBitmapMesh(prev.bitmap, MESH_W, MESH_H, verts, 0, null, 0, paint)
            }
            deform(target, sec, left, top, w, h, life, parts.map { it.inverse() }, 1f - travel,
                -(1f - travel) * reach * dx, -(1f - travel) * reach * dy, dip)
        } else {
            deform(target, sec, left, top, w, h, life)
        }
        paint.alpha = (incoming * 255).toInt()
        canvas.drawBitmapMesh(b, MESH_W, MESH_H, verts, 0, null, 0, paint)
        paint.alpha = 255
        if (shownMode == Mode.THINKING && previous == null) {
            val cy = top + h * 0.035f
            for (k in 0..2) {
                val phase = sec * 2.2f - k * 0.25f
                val a = if (anim) 0.35f + 0.65f * ((sin(phase * 2 * PI.toFloat()) + 1f) / 2f) else 0.8f
                dot.alpha = (a * 255).toInt()
                canvas.drawCircle(left + w * (0.60f + k * 0.08f), cy, w * 0.026f, dot)
            }
        }
        canvas.restore()

        // Smooth frames only while she moves; nothing at rest.
        removeCallbacks(tick)
        if (!anim || !isShown || still && previous == null) return
        when {
            previous != null || typeAmt > 0f -> postInvalidateOnAnimation()
            thinkPending -> postOnAnimationDelayed(tick, THINK_DELAY_MS - (t - thinkSince) + 5)
            shownMode != Mode.VIBING -> postOnAnimationDelayed(tick, 33)
            idleAlive -> postOnAnimationDelayed(tick, 33)
            else -> Unit
        }
    }

    private companion object {
        const val MESH_W = 14
        const val MESH_H = 24
        const val FEATHER = 0.035f
        const val MOVE_FEATHER = 0.06f
        const val BREATH = 0.0035f      // fraction of image height (~2 px at 640)
        const val BREATH_S = 3.6f
        const val TYPE_PRESS = 0.0075f  // hands press down ~5 px at 640
        const val TAP_HZ = 3.8f
        const val NUDGE_MS = 700L
        const val VIBE_MS = 30_000L
        const val THINK_DELAY_MS = 500L // ignore thinking shorter than this (finishing the last phrase)
        const val IDLE_TRANS_MS = 900L  // laptop comes up from her side / goes back down
        const val TRANS_MS = 500L       // listening <-> thinking
        // The drawings swap in ~2 frames mid-move (a longer dissolve shows two laptops / two faces): the new drawing
        // comes in fully, then the old one goes.
        const val SWAP_IN_0 = 0.47f
        const val SWAP_IN_1 = 0.51f
        const val SWAP_OUT_0 = 0.50f
        const val SWAP_OUT_1 = 0.54f
        /** How far (fraction of the way between the poses) each drawing's laptop + hands travel (more drags the trousers). */
        const val LAPTOP_REACH = 0.3f
        /** Depth of the dip during a pose change (fraction of image height, ~8 px at 640). */
        const val DIP = 0.012f
        /** Decoded once per process, shared by the bubble and the store preview. */
        val cache = HashMap<Int, Bitmap>()
    }
}
