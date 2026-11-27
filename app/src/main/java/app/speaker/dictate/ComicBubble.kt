package app.speaker.dictate

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Comic-book speech balloon shown over the character's head ("Taking a note…"): white balloon, thick black ink
 * outline, a hard offset shadow and a tail pointing down at the head. [tailX] = tail position in px from the left.
 */
class SpeechBalloonView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val pad = 12 * d
    private val tailH = 12 * d
    private val shadow = 3 * d
    private val stroke = 2.5f * d

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF111111.toInt()
        textSize = 15 * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        letterSpacing = 0.02f
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF111111.toInt(); style = Paint.Style.STROKE; strokeWidth = stroke; strokeJoin = Paint.Join.ROUND
    }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF111111.toInt(); style = Paint.Style.FILL }
    private val path = Path()
    private val tail = Path()
    private val body = RectF()

    var text = ""
        set(v) { field = v; contentDescription = v; requestLayout(); invalidate() }

    var tailX = -1f
        set(v) { field = v; invalidate() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = textPaint.measureText(text) + pad * 2 + shadow + stroke * 2
        val fm = textPaint.fontMetrics
        val h = (fm.descent - fm.ascent) + pad * 1.4f + tailH + shadow + stroke * 2
        setMeasuredDimension(w.toInt() + 1, h.toInt() + 1)
    }

    override fun onDraw(canvas: Canvas) {
        val left = stroke; val top = stroke
        val right = width - shadow - stroke
        val bottom = height - tailH - shadow - stroke
        body.set(left, top, right, bottom)
        val r = minOf(body.height() / 2, 18 * d)
        val tx = (if (tailX < 0) width / 2f else tailX).coerceIn(left + r + 4 * d, right - r - 4 * d)
        path.reset()
        path.addRoundRect(body, r, r, Path.Direction.CW)
        // Tail: a sharp wedge from the balloon's bottom edge down to the head, leaning a little.
        tail.reset()
        tail.moveTo(tx - 9 * d, bottom - stroke)
        tail.lineTo(tx + 1 * d, height - shadow - stroke)
        tail.lineTo(tx + 6 * d, bottom - stroke)
        tail.close()
        path.op(tail, Path.Op.UNION)
        canvas.save(); canvas.translate(shadow, shadow); canvas.drawPath(path, shade); canvas.restore()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, ink)
        val fm = textPaint.fontMetrics
        val baseline = body.centerY() - (fm.ascent + fm.descent) / 2
        canvas.drawText(text, body.centerX() - textPaint.measureText(text) / 2, baseline, textPaint)
    }
}

/** Short synthesized sound cues (no audio files): a rising "activated" chime and a falling "going to sleep" one. */
object Chime {
    private const val RATE = 44_100
    private val main = Handler(Looper.getMainLooper())

    /** The wake word was heard: two bright notes going up. */
    fun wake() = play(listOf(988.0 to 90, 1480.0 to 170))

    /** Nothing was said after the wake word: two soft notes going down. */
    fun sleep() = play(listOf(988.0 to 90, 659.0 to 170), volume = 0.35)

    private fun play(notes: List<Pair<Double, Int>>, volume: Double = 0.5) {
        runCatching {
            val samples = ShortArray(notes.sumOf { RATE * it.second / 1000 })
            var i = 0
            for ((freq, ms) in notes) {
                val n = RATE * ms / 1000
                for (k in 0 until n) {
                    val t = k.toDouble() / RATE
                    val attack = minOf(1.0, k / (RATE * 0.004)) // 4 ms attack, no click
                    val env = attack * exp(-t * 9.0) // bell-like decay
                    val v = sin(2 * PI * freq * t) + 0.35 * sin(4 * PI * freq * t)
                    samples[i++] = (v / 1.35 * env * volume * Short.MAX_VALUE).toInt().toShort()
                }
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            main.postDelayed({ runCatching { track.release() } }, notes.sumOf { it.second } + 300L)
        }.onFailure { Log.w("Speaker.bubble", "Chime failed: $it") }
    }
}
