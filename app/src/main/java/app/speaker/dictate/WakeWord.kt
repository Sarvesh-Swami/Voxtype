package app.speaker.dictate

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * The wake word ("Hey Voxy", or the user's own) and how a transcript is matched against it.
 *
 * The phone's on-device recognizer writes down what it hears, so the name may come back spelled a little
 * differently ("hey foxy", "hey boxy", "a voxy"). Matching is forgiving on purpose: the greeting may be any
 * of a few similar words, and the name may differ by a letter or two after a rough phonetic clean-up.
 */
object WakePhrase {
    const val DEFAULT_NAME = "Hey Voxy"

    /** Words the recognizer writes for "hey". */
    private val GREETINGS = setOf("hey", "hi", "hay", "hei", "he", "hii", "a", "ay", "eh", "ok", "okay", "hello", "hallo")

    /** Lowercase letters, digits and apostrophes of one word ("Voxy," -> "voxy"). */
    private fun clean(word: String) = word.lowercase().filter { it.isLetterOrDigit() || it == '\'' }.trim('\'')

    /** The wake word as the user should see it: words capitalised, extra spaces and punctuation removed. */
    fun display(name: String): String =
        name.split(Regex("\\s+")).map(::clean).filter { it.isNotEmpty() }
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

    /** Words of the wake word, or empty if it has none. */
    fun words(name: String): List<String> = name.split(Regex("\\s+")).map(::clean).filter { it.isNotEmpty() }

    /** Rough sound-alike spelling, so "voxy", "foxy", "boxy" and "voxi" compare as close. */
    private fun sound(w: String): String {
        var s = w.lowercase().replace("'", "")
        s = s.replace("ph", "f").replace("ck", "k").replace("x", "ks").replace("q", "k")
            .replace(Regex("[vbwp]"), "f").replace(Regex("c(?=[eiy])"), "s").replace("c", "k")
            .replace(Regex("^([^aeiou])r"), "$1") // "proxy" ~ "foxy"
            .replace(Regex("(ie|ey|ee|ea|i)$"), "y")
        return s.replace(Regex("(.)\\1+"), "$1") // double letters
    }

    private fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    private fun similar(heard: String, wanted: String, first: Boolean): Boolean {
        if (heard == wanted) return true
        if (first && wanted in GREETINGS) return heard in GREETINGS
        val a = sound(heard); val b = sound(wanted)
        if (a == b) return true
        val allowed = when {
            b.length >= 6 -> 2
            b.length >= 4 -> 1
            else -> 0
        }
        return distance(a, b) <= allowed
    }

    // "take a note" as the recognizer sometimes writes it after the wake word ("taken out", "tekan out", "take a not").
    private val misheardNote = Regex(
        "(?i)^\\s*(?:(?:taken|tekan|takin)\\s+(?:a\\s+|an\\s+)?(?:notes?|out|not|nut|knot)|" +
            "(?:take|took|make)\\s+(?:a|an)\\s+(?:notes?|not|nut|knot)|take\\s+notes?|takeout)(?![a-z])[\\s,.:;!?-]*"
    )

    /** The note's words from what was said after the wake word, without a leading "take a note" (the wake word already means that). */
    fun noteWords(rest: String): String {
        NoteCommands.noteStart(rest)?.let { return it }
        misheardNote.find(rest)?.let { return rest.substring(it.range.last + 1).trim() }
        return rest.trim()
    }

    /** One match: [rest] = the original words after the wake word (what the user went on to say). */
    data class Match(val rest: String)

    /**
     * Finds the wake word in [text]: the typed [name] (forgiving, see [similar]), or one of the [spellings] recorded
     * by voice (how this phone actually writes the user's wake word; matched closely, as they are already real).
     */
    fun find(name: String, text: String, spellings: List<String> = emptyList()): Match? {
        val original = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val heard = original.map(::clean)
        fun at(wanted: List<String>, same: (String, String, Int) -> Boolean): Match? {
            if (wanted.isEmpty()) return null
            for (start in heard.indices) {
                if (start + wanted.size > heard.size) break
                val ok = wanted.indices.all { j -> heard[start + j].isNotEmpty() && same(heard[start + j], wanted[j], j) }
                if (ok) {
                    val rest = original.drop(start + wanted.size).joinToString(" ").trimStart(',', '.', ';', ':', '!', '?', '-', ' ')
                    return Match(rest)
                }
            }
            return null
        }
        at(words(name)) { h, w, j -> similar(h, w, j == 0) }?.let { return it }
        for (s in spellings) at(words(s)) { h, w, _ -> h == w || sound(h) == sound(w) }?.let { return it }
        return null
    }

    // Everyday words: a recorded spelling made only of these (plus very short words) would fire in normal speech.
    private val COMMON = setOf(
        "hey", "hi", "hai", "hello", "ok", "okay", "a", "an", "the", "you", "your", "yes", "no", "yeah", "please", "thanks",
        "thank", "good", "what", "this", "that", "here", "there", "is", "it", "its", "i", "me", "my", "we", "and", "so",
        "go", "stop", "come", "on", "to", "of", "in", "for", "with", "say", "said", "take", "note", "save", "cancel",
        "google", "alexa", "siri", "hay", "he", "she", "they", "be", "do", "not", "all", "one", "two", "now", "time",
    )

    /**
     * Whether [spelling] (what the phone wrote for the user's wake word) is safe to listen for: 1-5 words, with at least
     * one unusual word of 4+ letters. "a spy" or "hey you" would fire in ordinary conversation.
     */
    fun usableSpelling(spelling: String): Boolean {
        val w = words(spelling)
        if (w.isEmpty() || w.size > 5) return false
        return w.any { it.length >= 4 && it !in COMMON }
    }
}

/**
 * Listens for the wake word while the bubble is on screen, with the phone's own on-device speech recognizer
 * (nothing leaves the phone). It owns the microphone through a [MicPipe] in a continuous (segmented) session,
 * and lets go of it before anything else records: [stop] returns only after the microphone is closed.
 *
 * Needs Android 13+ (the app's own audio stream into the recognizer) and an on-device recognizer.
 * Callbacks run on the main thread.
 */
class WakeListener(private val ctx: Context, private val events: Events) {

    interface Events {
        /** The wake word was heard. [rest] = words said after it in the same breath (maybe empty). The mic is free. */
        fun onWake(rest: String)
        /** A finished phrase, whether or not it had the wake word (for the 20-second test). */
        fun onPhrase(text: String, matched: Boolean) {}
        /** Listening failed. [fatal] = it won't work on this phone (don't retry). */
        fun onWakeError(message: String, fatal: Boolean)
    }

    companion object {
        private const val TAG = "Speaker.wake"
        /** Wake word in the live words: act once they stop changing for this long (or when the phrase ends). */
        private const val SETTLE_MS = 1_200L
        /** ...but never wait longer than this after first hearing it. */
        private const val SETTLE_MAX_MS = 5_000L

        /** Whether this phone can listen for a wake word at all. */
        fun supported(ctx: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }.getOrDefault(false)
    }

    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(ctx)
    private var name = WakePhrase.DEFAULT_NAME
    private var recognizer: SpeechRecognizer? = null
    private var mic: MicPipe? = null
    private var audioPfd: android.os.ParcelFileDescriptor? = null
    private var listening = false
    private var restartPending = false
    private var errorStreak = 0
    private var restarts = 0
    private var useEnglish = false
    private var lastEventAt = 0L
    private var lastRmsAt = 0L
    private var rmsSeen = false
    private var heardAt = 0L
    private var heardText = ""
    private var startedAt = 0L

    /** Listening (or about to restart). */
    var isRunning = false
        private set

    /** Spellings of the wake word recorded by voice (see [WakePhrase.find]). */
    private var spellings: List<String> = emptyList()

    /** Starts listening for [wakeName] (and its recorded [wakeSpellings]), or just switches to them if already listening. */
    fun start(wakeName: String, wakeSpellings: List<String> = emptyList()) {
        name = wakeName
        spellings = wakeSpellings
        if (isRunning) return
        if (!supported(ctx)) {
            events.onWakeError("this phone has no on-device speech recognition (Android 13+ needed)", fatal = true)
            return
        }
        isRunning = true
        errorStreak = 0
        restarts = 0
        startedAt = SystemClock.elapsedRealtime()
        try {
            mic = MicPipe(micEvents).also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "Wake word: couldn't open the microphone: ${e.message}")
            isRunning = false
            events.onWakeError(e.message ?: "microphone unavailable", fatal = false)
            return
        }
        Log.i(TAG, "Wake word: listening for \"$name\" with the on-device recognizer")
        try {
            listen("start")
        } catch (e: Exception) {
            // Don't sit on an open microphone with nothing listening.
            Log.w(TAG, "Wake word: couldn't start listening: ${e.message}", e)
            stop("start failed")
            events.onWakeError(e.message ?: "speech recognizer unavailable", fatal = false)
            return
        }
        main.postDelayed(watchdog, 3_000)
    }

    /** Stops listening and closes the microphone before returning. */
    fun stop(why: String) {
        if (!isRunning) return
        isRunning = false
        main.removeCallbacksAndMessages(null)
        listening = false
        restartPending = false
        heardAt = 0L
        runCatching { recognizer?.destroy() }
        recognizer = null
        runCatching { audioPfd?.close() }
        audioPfd = null
        mic?.stop()
        mic = null
        Log.i(TAG, "Wake word: stopped ($why) after ${(SystemClock.elapsedRealtime() - startedAt) / 1000} s, restarts=$restarts")
    }

    private fun language(): String = when {
        useEnglish -> "en-US"
        prefs.language.isNotBlank() -> prefs.language
        else -> java.util.Locale.getDefault().toLanguageTag()
    }

    private fun listen(why: String) {
        restartPending = false
        if (!isRunning || Build.VERSION.SDK_INT < 33) return
        val pipe = mic ?: return
        val sr = recognizer ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        val pfd = pipe.attachNew()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, MicPipe.SAMPLE_RATE)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language())
        }
        listening = true
        rmsSeen = false
        lastEventAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "Wake word: startListening ($why) lang=${language()} restart #$restarts")
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            runCatching { pfd.close() } // never handed over: don't leak it
            listening = false
            throw e
        }
        runCatching { audioPfd?.close() } // the recognizer has its own copy now
        audioPfd = pfd
    }

    private fun restart(delayMs: Long, why: String, recreate: Boolean) {
        if (!isRunning || restartPending) return
        restartPending = true
        listening = false
        restarts++
        if (recreate) {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
        Log.i(TAG, "Wake word: restart in ${delayMs} ms ($why)")
        main.postDelayed({
            runCatching { listen(why) }.onFailure { e ->
                Log.w(TAG, "Wake word: restart failed (${e.message}); retrying", e)
                restartPending = false
                restart(3_000, "retry after failed restart", recreate = true)
            }
        }, delayMs)
    }

    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val now = SystemClock.elapsedRealtime()
            when {
                restartPending -> Unit
                !listening -> restart(0, "watchdog: not listening", recreate = true)
                rmsSeen && now - lastRmsAt > 6_000 -> restart(0, "watchdog: recognizer stopped hearing audio", recreate = true)
                now - lastEventAt > 90_000 -> restart(0, "watchdog: no recognizer callback for 90 s", recreate = true)
            }
            if (heardAt != 0L && now - heardAt > SETTLE_MAX_MS) wake(heardText, "the live words (waited ${SETTLE_MAX_MS / 1000} s)")
            if (isRunning) main.postDelayed(this, 3_000)
        }
    }

    // Wake word seen in the live words: act when they stop changing (the phrase's end may come later).
    private val settle = Runnable { if (heardAt != 0L) wake(heardText, "the live words") }

    private fun wake(text: String, from: String) {
        if (!isRunning) return
        val match = WakePhrase.find(name, text, spellings) ?: return
        Log.i(TAG, "Wake word HEARD in $from: ${spoken(text)}")
        stop("wake word heard")
        events.onWake(match.rest)
    }

    private val micEvents = object : MicPipe.Events {
        override fun onPipeClosedByRecognizer() {
            main.post { if (isRunning && listening) restart(100, "recognizer closed the audio stream", recreate = true) }
        }
        override fun onMicSilenced(silenced: Boolean) {
            Log.i(TAG, if (silenced) "Wake word: another app has the microphone; waiting" else "Wake word: microphone is back")
        }
        override fun onMicFailed(error: Exception) {
            main.post {
                if (!isRunning) return@post
                stop("microphone failed")
                events.onWakeError(error.message ?: "microphone failed", fatal = false)
            }
        }
    }

    private val listener = object : RecognitionListener {
        private fun event() { lastEventAt = SystemClock.elapsedRealtime() }

        override fun onReadyForSpeech(params: Bundle?) { event() }
        override fun onBeginningOfSpeech() { event() }
        override fun onEndOfSpeech() { event() }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) { event() }

        override fun onRmsChanged(rmsdB: Float) {
            lastRmsAt = SystemClock.elapsedRealtime()
            rmsSeen = true
        }

        override fun onPartialResults(partialResults: Bundle?) {
            event()
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isBlank() || WakePhrase.find(name, text, spellings) == null) return
            if (heardAt == 0L) {
                heardAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "Wake word in the live words; waiting for the rest of the phrase")
            }
            if (text != heardText) {
                heardText = text
                main.removeCallbacks(settle)
                main.postDelayed(settle, SETTLE_MS)
            }
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            event()
            errorStreak = 0
            val text = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            main.removeCallbacks(settle)
            val matched = text.isNotEmpty() && WakePhrase.find(name, text, spellings) != null
            if (text.isNotEmpty()) {
                Log.d(TAG, "Wake word: phrase ${spoken(text)} -> ${if (matched) "WAKE WORD" else "not the wake word"}")
                events.onPhrase(text, matched)
            }
            when {
                matched -> wake(text, "a finished phrase")
                heardAt != 0L -> wake(heardText, "the live words (the finished phrase lost it)")
            }
            heardAt = 0L
            heardText = ""
        }

        override fun onEndOfSegmentedSession() {
            event()
            listening = false
            restart(100, "segmented session ended", recreate = false)
        }

        override fun onResults(results: Bundle?) {
            event()
            listening = false
            restart(100, "recognizer ended the session", recreate = false)
        }

        override fun onError(error: Int) {
            event()
            listening = false
            if (!isRunning) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    restart(100, "silence ($error)", recreate = false)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    stop("no microphone permission")
                    events.onWakeError("microphone permission missing", fatal = true)
                }
                12, 13 -> { // language not supported / not downloaded
                    if (!useEnglish) {
                        useEnglish = true
                        Log.w(TAG, "Wake word: on-device language ${language()} unavailable ($error); trying en-US")
                        restart(300, "language fallback", recreate = true)
                    } else {
                        if (Build.VERSION.SDK_INT >= 33) runCatching {
                            recognizer?.triggerModelDownload(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US"))
                        }
                        stop("no on-device language model")
                        events.onWakeError("the phone's offline English speech model isn't downloaded yet", fatal = true)
                    }
                }
                else -> {
                    errorStreak++
                    val delay = minOf(500L * errorStreak, 10_000L)
                    Log.w(TAG, "Wake word: recognizer error $error (streak $errorStreak)")
                    restart(delay, "error $error", recreate = true)
                }
            }
        }
    }
}
