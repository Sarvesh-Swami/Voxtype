package app.speaker.dictate

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * "Set by voice": a guided dialog that records how this phone writes the user's wake word. The user says it
 * [TAKES] times; each take is heard by the phone's on-device recognizer (the same one that listens for the wake word
 * later), so the saved spellings ("hey spidey", "hey spidy") are exactly what the wake listener will see.
 *
 * Steps: intro → for each take: chime, "say it now", live words and mic level, "✓ Heard …", next take
 * (a missed take is repeated) → result with a reliability rating → Use it / Record again / Cancel.
 * No audio is kept: only the text of what was heard. The bubble's wake listener is paused meanwhile.
 */
class WakeVoiceSetup(private val activity: Activity, private val onSaved: () -> Unit) {

    companion object {
        const val TAKES = 4
        private const val TAG = "Speaker.wakesetup"
        /** No speech at all within this time = a missed take. */
        private const val NO_SPEECH_MS = 7_000L
        /** A take never runs longer than this. */
        private const val MAX_TAKE_MS = 12_000L
        /** Misses in a row before the setup stops and asks the user to check the microphone. */
        private const val MAX_MISSES = 3
        /** After the wake listener lets go of the mic, the phone's speech service needs a moment. */
        private const val HANDOVER_MS = 700L
    }

    private data class Take(val best: String, val alternatives: List<String>)

    private val prefs = Prefs(activity)
    private val main = Handler(Looper.getMainLooper())
    private val d = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private var dialog: AlertDialog? = null
    private var recognizer: SpeechRecognizer? = null
    private val takes = mutableListOf<Take>()
    private var misses = 0
    private var serviceRetries = 0
    private var useEnglish = false
    private var listening = false
    private var heardSpeech = false
    private var closed = false
    private var resultName = ""
    private var resultSpellings = emptyList<String>()

    private lateinit var dots: LinearLayout
    private lateinit var step: TextView
    private lateinit var hint: TextView
    private lateinit var heard: TextView
    private lateinit var level: ProgressBar

    val isShowing get() = dialog?.isShowing == true

    fun show() {
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        dots = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        step = TextView(activity).apply {
            textSize = 18f; setTextColor(activity.getColor(R.color.text_primary))
            typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        }
        heard = TextView(activity).apply {
            textSize = 20f; setTextColor(activity.getColor(R.color.brand)); gravity = Gravity.CENTER
            minHeight = dp(34)
        }
        level = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.INVISIBLE }
        hint = TextView(activity, null, 0, R.style.Body).apply { gravity = Gravity.CENTER }
        view.addView(dots, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        view.addView(step, LinearLayout.LayoutParams(-1, -2))
        view.addView(heard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        view.addView(level, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })
        view.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Set your wake word by voice")
            .setView(view)
            .setPositiveButton("Start", null)   // click handlers set below, so a tap doesn't close the dialog
            .setNeutralButton("Record again", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnDismissListener { close() }
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { onPrimary() }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { restart() }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { dlg.dismiss() }
            showIntro()
        }
        dialog = dlg
        Log.i(TAG, "Wake word setup by voice opened")
        BubbleService.holdWake(true) // the bubble's wake listener lets go of the microphone
        dlg.show()
    }

    fun dismiss() { dialog?.dismiss() }

    // ---------------- screens ----------------

    private enum class Primary { START, NONE, RETRY, USE, AGAIN }
    private var primary = Primary.START

    private fun buttons(primaryText: String?, primaryAction: Primary, showAgain: Boolean) {
        val dlg = dialog ?: return
        primary = primaryAction
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            visibility = if (primaryText == null) View.GONE else View.VISIBLE
            if (primaryText != null) text = primaryText
        }
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).visibility = if (showAgain) View.VISIBLE else View.GONE
    }

    private fun drawDots(done: Int, current: Int) {
        dots.removeAllViews()
        for (i in 0 until TAKES) {
            dots.addView(TextView(activity).apply {
                text = if (i < done) "●" else if (i == current) "◉" else "○"
                textSize = 18f
                setTextColor(activity.getColor(if (i < done) R.color.success else if (i == current) R.color.brand else R.color.text_secondary))
                setPadding(dp(6), 0, dp(6), 0)
            })
        }
    }

    private fun showIntro() {
        drawDots(0, -1)
        step.text = "You'll say your wake word $TAKES times"
        heard.text = if (prefs.wakeName.isNotBlank()) "e.g. “${prefs.wakeName}”" else "e.g. “Hey Spidey”"
        hint.text = "After each chime, say it the way you normally would, then pause. VoxType learns how your phone " +
            "hears it, so it wakes up more reliably.\n\nTip: pick a name that isn't an everyday word (Hey Spidey, Hey Voxy)."
        level.visibility = View.INVISIBLE
        buttons("Start", Primary.START, showAgain = false)
    }

    private fun onPrimary() {
        when (primary) {
            Primary.START -> { Log.i(TAG, "Setup started"); main.postDelayed({ nextTake() }, HANDOVER_MS) ; buttons(null, Primary.NONE, false) }
            Primary.RETRY -> { misses = 0; buttons(null, Primary.NONE, false); nextTake() }
            Primary.USE -> save()
            Primary.AGAIN -> restart()
            Primary.NONE -> Unit
        }
    }

    private fun restart() {
        Log.i(TAG, "Recording again")
        stopListening()
        takes.clear(); misses = 0
        buttons(null, Primary.NONE, false)
        nextTake()
    }

    /** Prompts for the next take (or shows the result after the last one). */
    private fun nextTake() {
        if (closed) return
        if (takes.size >= TAKES) { showResult(); return }
        val n = takes.size + 1
        drawDots(takes.size, takes.size)
        step.text = if (n == 1) "Say your wake word now" else "Great! Now say it again ($n of $TAKES)"
        heard.text = ""
        heard.setTextColor(activity.getColor(R.color.brand))
        hint.text = "Get ready…"
        level.progress = 0
        level.visibility = View.VISIBLE
        Chime.wake()
        // Start listening once the chime is over, so it isn't heard as speech.
        main.postDelayed({ listen() }, 450)
    }

    // ---------------- listening ----------------

    private fun language(): String = when {
        useEnglish -> "en-US"
        prefs.language.isNotBlank() -> prefs.language
        else -> java.util.Locale.getDefault().toLanguageTag()
    }

    private fun listen() {
        if (closed) return
        if (android.os.Build.VERSION.SDK_INT < 31) { fail("This phone has no on-device speech recognition."); return }
        val sr = recognizer ?: runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(activity) }.getOrNull()
            ?.also { it.setRecognitionListener(listener); recognizer = it }
        if (sr == null) { fail("This phone's speech recognition isn't available."); return }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language())
        }
        listening = true
        heardSpeech = false
        hint.text = "🎙 Listening… say it now"
        Log.i(TAG, "Take ${takes.size + 1}: listening (lang=${language()})")
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startListening failed: ${e.message}", e)
            listening = false
            retryService("couldn't start")
            return
        }
        main.removeCallbacks(noSpeech); main.removeCallbacks(tooLong)
        main.postDelayed(noSpeech, NO_SPEECH_MS)
        main.postDelayed(tooLong, MAX_TAKE_MS)
    }

    private val noSpeech = Runnable {
        if (listening && !heardSpeech) { stopListening(); miss("I didn't hear anything. Say it again after the chime.") }
    }
    private val tooLong = Runnable { if (listening) recognizer?.stopListening() }

    private fun stopListening() {
        main.removeCallbacks(noSpeech); main.removeCallbacks(tooLong)
        if (listening) runCatching { recognizer?.cancel() }
        listening = false
    }

    private fun miss(message: String) {
        if (closed) return
        misses++
        level.visibility = View.INVISIBLE
        Log.i(TAG, "Take ${takes.size + 1} missed ($misses in a row): $message")
        if (misses >= MAX_MISSES) {
            step.text = "I couldn't hear you"
            heard.text = ""
            hint.text = "Make sure no other app is using the microphone (a call, a voice recorder) and speak a little louder, " +
                "then tap Try again."
            buttons("Try again", Primary.RETRY, showAgain = false)
            return
        }
        hint.text = message
        main.postDelayed({ nextTake() }, 1_600)
    }

    /** The phone's speech service was busy (still closing the wake listener's recognizer): try the same take again. */
    private fun retryService(why: String) {
        serviceRetries++
        runCatching { recognizer?.destroy() }
        recognizer = null
        if (serviceRetries > 4) { fail("The phone's speech recognition isn't responding ($why). Try again in a moment."); return }
        Log.i(TAG, "Speech service $why; retrying (#$serviceRetries)")
        main.postDelayed({ listen() }, 600L * serviceRetries)
    }

    private fun fail(message: String) {
        Log.w(TAG, "Setup can't continue: $message")
        stopListening()
        level.visibility = View.INVISIBLE
        step.text = "Can't record right now"
        heard.text = ""
        hint.text = message
        buttons("Try again", Primary.RETRY, showAgain = false)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { serviceRetries = 0 }
        override fun onBeginningOfSpeech() {
            heardSpeech = true
            hint.text = "Hearing you…"
        }
        override fun onRmsChanged(rmsdB: Float) {
            level.progress = (((rmsdB + 2f) / 12f) * 100f).toInt().coerceIn(0, 100)
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() { hint.text = "Got it, one moment…" }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            if (t.isNotEmpty()) { heardSpeech = true; heard.text = "“$t”" }
        }

        override fun onResults(results: Bundle?) {
            main.removeCallbacks(noSpeech); main.removeCallbacks(tooLong)
            listening = false
            val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            took(all)
        }

        override fun onError(error: Int) {
            main.removeCallbacks(noSpeech); main.removeCallbacks(tooLong)
            val wasListening = listening
            listening = false
            if (closed || !wasListening) return
            Log.i(TAG, "Recognizer error $error")
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    miss("I didn't catch that. Say it again after the chime.")
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT ->
                    retryService("busy (error $error)")
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> fail("VoxType needs the microphone permission.")
                12, 13 -> if (!useEnglish) {
                    useEnglish = true
                    retryService("language ${language()} unavailable")
                } else fail("Your phone's offline English speech model isn't downloaded yet. Connect to Wi-Fi and try again later.")
                else -> miss("Something went wrong (error $error). Let's try that again.")
            }
        }
    }

    /** One take heard: [all] = the recognizer's best guess first, then its alternatives. */
    private fun took(all: List<String>) {
        if (closed) return
        val best = all.firstOrNull().orEmpty()
        level.visibility = View.INVISIBLE
        when {
            best.isEmpty() -> { miss("I didn't catch that. Say it again after the chime."); return }
            WakePhrase.words(best).size > 5 -> {
                heard.text = "“$best”"
                miss("That sounded like a sentence. Just say the wake word on its own.")
                return
            }
        }
        misses = 0
        takes += Take(best, all.drop(1).take(2))
        Log.i(TAG, "Take ${takes.size} heard: ${spoken(best)} (+${all.size - 1} alternatives)")
        heard.text = "✓ “$best”"
        drawDots(takes.size, -1)
        hint.text = if (takes.size < TAKES) "Got it!" else "That's all of them!"
        main.postDelayed({ nextTake() }, 1_100)
    }

    // ---------------- result ----------------

    private fun key(s: String) = WakePhrase.words(s).joinToString(" ")

    private fun showResult() {
        level.visibility = View.INVISIBLE
        drawDots(TAKES, -1)
        val bestKeys = takes.map { key(it.best) }
        val counts = bestKeys.groupingBy { it }.eachCount()
        val (topKey, topCount) = counts.maxByOrNull { it.value }!!.toPair()
        val topOriginal = takes.first { key(it.best) == topKey }.best
        // What the wake listener will accept: everything the phone wrote (best guesses first, then its alternatives),
        // minus spellings made of everyday words, which would fire in normal conversation.
        val all = (takes.map { it.best } + takes.flatMap { it.alternatives }).map(::key).distinct()
        val usable = all.filter(WakePhrase::usableSpelling).take(8)
        Log.i(TAG, "Result: top ${spoken(topKey)} $topCount/$TAKES, ${counts.size} different, ${usable.size} usable of ${all.size}")

        if (usable.isEmpty() || !WakePhrase.usableSpelling(topKey)) {
            step.text = "Try a more unusual name"
            heard.text = "“$topOriginal”"
            hint.text = "These are everyday words, so they'd wake VoxType in normal conversation. Pick a name like " +
                "“Hey Spidey” or “Hey Voxy” and record again."
            resultSpellings = emptyList()
            buttons("Record again", Primary.AGAIN, showAgain = false)
            return
        }
        resultName = WakePhrase.display(topOriginal)
        resultSpellings = usable
        step.text = "Your wake word: “$resultName”"
        heard.text = when {
            topCount == TAKES -> "✓ Very reliable"
            topCount * 2 >= TAKES -> "✓ Reliable"
            else -> "⚠ Not very reliable"
        }
        heard.setTextColor(activity.getColor(if (topCount * 2 >= TAKES) R.color.success else R.color.warning))
        val how = when {
            topCount == TAKES -> "Your phone heard it the same way all $TAKES times."
            topCount * 2 >= TAKES -> "Your phone heard it the same way $topCount of $TAKES times; the other ways are saved too."
            else -> "Your phone heard it ${counts.size} different ways. It will still work, but a clearer or more unusual " +
                "name would be more reliable."
        }
        hint.text = how + "\n\nVoxType will listen for: " + usable.joinToString(", ") { "“$it”" }
        buttons("Use it", Primary.USE, showAgain = true)
    }

    private fun save() {
        prefs.wakeName = resultName
        prefs.wakeSpellings = resultSpellings
        Log.i(TAG, "Saved: wake word ${spoken(resultName)} with ${resultSpellings.size} recorded spelling(s)")
        android.widget.Toast.makeText(activity, "Wake word saved: “$resultName”", android.widget.Toast.LENGTH_SHORT).show()
        onSaved()
        dialog?.dismiss()
    }

    private fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        listening = false
        runCatching { recognizer?.destroy() }
        recognizer = null
        BubbleService.holdWake(false) // the wake listener may take the microphone back
        Log.i(TAG, "Wake word setup closed")
    }
}
