package app.speaker.dictate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.hypot

/**
 * Foreground service that owns the floating mic bubble (Android's closest thing to a
 * "Dynamic Island"), the persistent notification with a Dictate action, and the dictation engine.
 *
 * Bubble: tap = start/stop dictation (AI rewrite on: stop and send the draft), drag = move,
 * long-press = quick menu (AI rewrite on/off, open VoxType).
 */
class BubbleService : Service(), DictationEngine.Listener {

    companion object {
        const val ACTION_TOGGLE = "app.speaker.dictate.TOGGLE"
        const val ACTION_QUIT = "app.speaker.dictate.QUIT"
        const val ACTION_REFRESH = "app.speaker.dictate.REFRESH"
        const val ACTION_NOTE = "app.speaker.dictate.NOTE"
        const val ACTION_NOTE_SAVE = "app.speaker.dictate.NOTE_SAVE"
        const val ACTION_NOTE_CANCEL = "app.speaker.dictate.NOTE_CANCEL"
        /** Listen for the wake word for a short while and only report what's heard (the app's Test button). */
        const val ACTION_WAKE_TEST = "app.speaker.dictate.WAKE_TEST"
        private const val WAKE_TEST_MS = 20_000L
        /** After the wake word, the note goes back to sleep if nothing is said within this time. */
        private const val WAKE_NOTE_SILENCE_MS = 6_000L
        /** Gap between one recognizer letting go of the mic and the next one starting (the speech service is shared). */
        private const val MIC_HANDOVER_MS = 600L
        /** Voice note ends by itself after this much silence (saved if it has words), or at this length. */
        private const val NOTE_SILENCE_MS = 45_000L
        private const val NOTE_MAX_MS = 15 * 60_000L
        private const val CHANNEL_ID = "dictation"
        private const val NOTIF_ID = 1
        private const val CUSTOM_QUIT = "quit"
        /** Size of the floating boy (transparent window; he stands inside it). */

        /** Re-applies bubble/island settings if the service is running. */
        fun refresh(ctx: Context) {
            if (isRunning) ctx.startService(Intent(ctx, BubbleService::class.java).setAction(ACTION_REFRESH))
        }

        /**
         * Starts a voice note. From an activity in the foreground (the Notes screen, the main screen) this also
         * starts the service, which Android 14+ only allows from the foreground for the microphone.
         */
        fun startNote(ctx: Context) {
            val intent = Intent(ctx, BubbleService::class.java).setAction(ACTION_NOTE)
            if (isRunning) ctx.startService(intent) else ctx.startForegroundService(intent)
        }

        @Volatile var isRunning = false
            private set
        @Volatile var currentState = DictationEngine.State.IDLE
            private set
        /** A voice note is being recorded. */
        @Volatile var noteActive = false
            private set
        /** The wake-word listener has the microphone right now. */
        @Volatile var wakeListening = false
            private set

        private var instance: BubbleService? = null

        /**
         * The main screen's own dictation needs the microphone: pause the wake word ([hold] = true) until it's
         * done. Main thread; returns after the microphone is free.
         */
        fun holdWake(hold: Boolean) { instance?.setWakeHold(hold) }
    }

    private lateinit var engine: DictationEngine
    private lateinit var prefs: Prefs
    private lateinit var wm: WindowManager
    private var bubble: CharacterBubble? = null
    private var bubbleCharacter = ""
    /** Size of the floating window for the character on screen (each character has its own). */
    private val bubbleWdp get() = Characters.byId(bubbleCharacter.ifEmpty { prefs.character }).widthDp
    private val bubbleHdp get() = Characters.byId(bubbleCharacter.ifEmpty { prefs.character }).heightDp
    private var params: WindowManager.LayoutParams? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private var failedToStart = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        android.util.Log.i("Speaker.bubble", "Bubble service started")
        prefs = Prefs(this)
        engine = DictationEngine(this, this, "bubble")
        // Starting a dictation with "take a note" saves it to Notes instead of typing it.
        engine.noteCommand = true
        instance = this
        // The wake-word listener gives the microphone to every dictation or note, and takes it back after.
        engine.micHook = { opening -> if (opening) stopWake("a dictation or note is opening the microphone") else updateWake() }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createChannel()
        if (prefs.islandMedia) startMediaSession()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            log("startForeground OK (microphone type)")
        } catch (e: Exception) {
            // Without foreground status Android kills the service (and the app) a few seconds later,
            // and the mic would be blocked anyway. Stop cleanly and tell the user instead.
            android.util.Log.e("Speaker.bubble", "startForeground FAILED; stopping the bubble", e)
            toast("VoxType couldn't start the bubble (${e.javaClass.simpleName}). Open VoxType and try again.")
            failedToStart = true
            stopSelf()
            return
        }
        when {
            !prefs.showBubble -> log("Floating bubble turned off in settings")
            Settings.canDrawOverlays(this) -> addBubble()
            else -> log("No overlay permission: bubble not shown")
        }
        TypeAccessibilityService.editorFocusListener = focusListener
        MicTileService.requestUpdate(this)
        registerReceiver(screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
        })
        updateWake()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        log("onTaskRemoved: app swiped away from Recents (service keeps running, state=${engine.state})")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        log("onTrimMemory level=$level (state=${engine.state})")
        super.onTrimMemory(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        log("onLowMemory: system is low on memory and may kill this service")
        @Suppress("DEPRECATION")
        super.onLowMemory()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        log("onTimeout: Android ended the foreground service (type=$fgsType)")
        super.onTimeout(startId, fgsType)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (failedToStart) return START_NOT_STICKY
        log("onStartCommand action=${intent?.action} flags=$flags startId=$startId state=${engine.state}")
        when (intent?.action) {
            ACTION_TOGGLE -> { log("Dictate/Stop via notification or tile (state=${engine.state})"); toggleDictation("Notification/tile") }
            ACTION_QUIT -> { log("Quit via notification"); stopSelf() }
            ACTION_REFRESH -> applySettings()
            ACTION_NOTE -> startNoteSession("intent")
            ACTION_NOTE_SAVE -> endNote(save = true, why = "Save from the notification or tile")
            ACTION_NOTE_CANCEL -> endNote(save = false, why = "Cancel from the notification")
            ACTION_WAKE_TEST -> startWakeTest()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        log("Bubble service stopped")
        if (noteSession) {
            // The service is going away mid-note (Quit, bubble stopped): keep what was said.
            val text = noteText.toString().trim()
            if (text.isNotEmpty() && noteEnd != NoteEnd.CANCEL) saveNote(text, "service stopped")
            noteSession = false; noteActive = false
        }
        mainHandler.removeCallbacks(noteWatch)
        mainHandler.removeCallbacks(noteStart) // a note about to open the mic must not start on a stopped service
        noteStarting = false
        hideNoteCard()
        runCatching { unregisterReceiver(screenReceiver) }
        mainHandler.removeCallbacks(wakeRetry)
        wake?.stop("service stopped"); wake = null
        wakeListening = false
        if (instance === this) instance = null
        if (TypeAccessibilityService.editorFocusListener === focusListener) TypeAccessibilityService.editorFocusListener = null
        mainHandler.removeCallbacks(stopOnBlur)
        isRunning = false
        currentState = DictationEngine.State.IDLE
        engine.release()
        stopMediaSession()
        removeBubble()
        MicTileService.requestUpdate(this)
        super.onDestroy()
    }

    // ---- DictationEngine.Listener ----

    private var copiedThisSession = false
    private var sessionChars = 0

    // ---- Auto-stop when the text field loses focus ----

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var sawFieldThisSession = false
    private val stopOnBlur = Runnable {
        if (engine.state == DictationEngine.State.RECORDING) {
            log("Text field stayed unfocused for 1.5s: stopping dictation")
            engine.stopIfActive("text field lost focus")
            toast("Dictation stopped (left the text field)")
        }
    }

    private val focusListener = TypeAccessibilityService.EditorFocusListener { focused, pkg ->
        mainHandler.post {
            log("Field focus changed: focused=$focused pkg=${appInLog(pkg)} (dictation=${engine.state}, stopOnBlur=${prefs.stopOnFocusLoss})")
            if (focused) {
                sawFieldThisSession = true
                mainHandler.removeCallbacks(stopOnBlur) // came back (or moved to another field): keep going
            } else if (!draftSession && !noteSession && prefs.stopOnFocusLoss && engine.state == DictationEngine.State.RECORDING && sawFieldThisSession) {
                // (AI drafts aren't typed live, so leaving the field, or editing the card, doesn't matter.)
                // Debounced: apps briefly drop and re-take focus, e.g. right after sending a message.
                mainHandler.postDelayed(stopOnBlur, 1500)
            }
        }
    }

    override fun onStateChanged(state: DictationEngine.State) {
        val previous = currentState
        currentState = state
        log("State: $previous -> $state")
        if (state == DictationEngine.State.RECORDING && previous == DictationEngine.State.IDLE) {
            copiedThisSession = false
            sessionChars = 0
            LiveTyper.reset()
            sawFieldThisSession = TypeAccessibilityService.instance?.editorActive() == true
            log("Session started; a text field is ${if (sawFieldThisSession) "focused" else "NOT focused yet"}")
        }
        if (state == DictationEngine.State.RECORDING && previous == DictationEngine.State.IDLE) {
            noteSession = engine.noteMode
            draftSession = engine.draftMode && !noteSession
            sendWhenIdle = false; discardWhenIdle = false; typeRawWhenIdle = false
            cardError = null
            if (draftSession) showDraftCard()
            if (noteSession) noteStarted()
        }
        if (state != DictationEngine.State.RECORDING) mainHandler.removeCallbacks(stopOnBlur)
        if (state == DictationEngine.State.IDLE && noteSession) noteFinished()
        if (state == DictationEngine.State.IDLE && draftSession) {
            cardLive?.visibility = View.GONE
            when {
                discardWhenIdle -> { discardWhenIdle = false; clearDraft(); hideCard() }
                typeRawWhenIdle -> {
                    typeRawWhenIdle = false
                    val text = draftText().trim()
                    clearDraft(); hideCard()
                    if (text.isNotEmpty()) deliver(text, ai = false)
                }
                // No card on screen (bubble hidden) means nowhere to press Send: send right away.
                sendWhenIdle || card == null -> {
                    sendWhenIdle = false
                    if (hasDraft) sendDraft("Session ended") else hideCard()
                }
                !hasDraft -> hideCard()
            }
        }
        updateCard()
        if (state == DictationEngine.State.IDLE && copiedThisSession) {
            toast("Dictation ($sessionChars chars) is on the clipboard. Long-press, then Paste")
        }
        renderBubble()
        updateMediaState()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        MicTileService.requestUpdate(this)
        if (state == DictationEngine.State.IDLE) {
            micFreedAt = android.os.SystemClock.elapsedRealtime()
            mainHandler.post { swapCharacterIfIdle() }
        }
        updateWake()
    }

    private fun applySettings() {
        log("Applying settings: showBubble=${prefs.showBubble} islandMedia=${prefs.islandMedia} " +
            "wake=${prefs.wakeEnabled} (\"${prefs.wakeName}\")")
        swapCharacterIfIdle()
        if (prefs.showBubble && bubble == null && Settings.canDrawOverlays(this)) addBubble()
        if (!prefs.showBubble) removeBubble()
        if (prefs.islandMedia && session == null) startMediaSession()
        if (!prefs.islandMedia) stopMediaSession()
        wakeUnavailable = null // settings changed: worth another try
        updateWake()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    // ---- Wake word ----
    // While the bubble is on screen (and the screen is on) and nothing else is recording, WakeListener listens with
    // the phone's on-device recognizer for the user's wake word. Hearing it works like tapping the bubble, with the
    // words said after it as the first phrase: "Hey Voxy, take a note…" becomes a note. Every session takes the
    // microphone from the listener first (engine.micHook) and gives it back when it ends (onStateChanged).

    private var wake: WakeListener? = null
    private var wakeHeld = false
    private var wakeTestUntil = 0L
    private var wakeFailures = 0
    /** Why the wake word can't work on this phone (don't keep retrying); cleared when settings change. */
    private var wakeUnavailable: String? = null
    private val wakeRetry = Runnable { updateWake() }
    /** When a recognizer last let go of the mic: the phone's speech service needs a moment before the next one. */
    private var micFreedAt = 0L

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            log("Screen: ${i?.action?.substringAfterLast('.')}")
            updateWake()
        }
    }

    private fun screenOn() = getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
    private fun locked() = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun setWakeHold(hold: Boolean) {
        if (wakeHeld == hold) return
        wakeHeld = hold
        if (!hold) micFreedAt = android.os.SystemClock.elapsedRealtime()
        log("Wake word ${if (hold) "held: the app's own dictation needs the microphone" else "released by the app"}")
        updateWake()
    }

    /** Starts or stops the wake-word listener to match the settings and what's happening right now. */
    private fun updateWake() {
        if (!::engine.isInitialized) return
        val testing = android.os.SystemClock.elapsedRealtime() < wakeTestUntil
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val why = when {
            !isRunning -> "service stopping"
            !prefs.wakeEnabled && !testing -> "turned off"
            !micOk -> "no microphone permission"
            wakeUnavailable != null -> "unavailable: $wakeUnavailable"
            bubble == null && !testing -> "the bubble isn't on screen"
            !screenOn() && !testing -> "screen off"
            locked() && !testing -> "phone locked (the bubble isn't on screen)"
            wakeHeld -> "the app's own dictation is using the microphone"
            noteSession || noteStarting -> "a note is running"
            processing -> "processing with AI"
            engine.state != DictationEngine.State.IDLE -> "a dictation is running"
            else -> null
        }
        if (why != null) { stopWake(why); return }
        val wait = MIC_HANDOVER_MS - (android.os.SystemClock.elapsedRealtime() - micFreedAt)
        if (wait > 0 && wake?.isRunning != true) {
            mainHandler.removeCallbacks(wakeRetry)
            mainHandler.postDelayed(wakeRetry, wait)
            return
        }
        val listener = wake ?: WakeListener(this, wakeEvents).also { wake = it }
        listener.start(prefs.wakeName, prefs.wakeSpellings)
        if (listener.isRunning && !wakeListening) {
            wakeListening = true
            log("Wake word: listening for \"${prefs.wakeName}\"${if (testing) " (test)" else ""}")
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    private fun stopWake(why: String) {
        mainHandler.removeCallbacks(wakeRetry)
        val l = wake
        if (l != null && l.isRunning) {
            log("Wake word paused ($why)")
            l.stop(why)
        }
        if (wakeListening) {
            wakeListening = false
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    private val wakeEvents = object : WakeListener.Events {
        override fun onWake(rest: String) {
            wakeListening = false
            wakeFailures = 0
            val testing = android.os.SystemClock.elapsedRealtime() < wakeTestUntil
            if (testing) {
                cue(NoteCue.WAKE)
                bubble?.wake()
                log("Wake word test: heard it")
                toast("✓ Heard “${prefs.wakeName}”")
                mainHandler.post { updateWake() }
                return
            }
            micFreedAt = android.os.SystemClock.elapsedRealtime()
            if (engine.state != DictationEngine.State.IDLE || noteSession || processing) { updateWake(); return }
            val commands = prefs.commandsEnabled
            // Commands on: the words decide ("take a note…" = note, "… go ahead" = command), so pass them as said.
            val words = if (commands) rest.trim() else WakePhrase.noteWords(rest)
            log("Wake word heard: ${if (commands) "listening for a note or a command" else "taking a note"} " +
                "(${words.length} chars said after it)")
            startNoteSession("wake word", words, fromWake = true)
        }

        override fun onPhrase(text: String, matched: Boolean) {
            if (!matched && android.os.SystemClock.elapsedRealtime() < wakeTestUntil) toast("Heard “${text.take(60)}”, not the wake word", logAs = "Heard ${spoken(text.take(60))}, not the wake word")
        }

        override fun onWakeError(message: String, fatal: Boolean) {
            wakeListening = false
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
            if (fatal) {
                wakeUnavailable = message
                log("Wake word unavailable: $message")
                toast("Wake word can't listen: $message")
                return
            }
            wakeFailures++
            log("Wake word listener failed ($message), attempt $wakeFailures; retrying")
            // Usually another app has the microphone (a call, a recording): try again shortly.
            mainHandler.removeCallbacks(wakeRetry)
            mainHandler.postDelayed(wakeRetry, if (wakeFailures < 5) 3_000L else 15_000L)
        }
    }

    private fun startWakeTest() {
        wakeUnavailable = null
        wakeTestUntil = android.os.SystemClock.elapsedRealtime() + WAKE_TEST_MS
        log("Wake word test for ${WAKE_TEST_MS / 1000} s")
        updateWake()
        if (wakeListening) toast("Say “${prefs.wakeName}”…")
        else toast("Can't listen right now (a dictation or note is running, or the microphone isn't allowed)")
        mainHandler.postDelayed({ updateWake() }, WAKE_TEST_MS + 100)
    }

    /** Shows the character chosen in the app, once nothing is in progress (no session, note, AI work or draft). */
    private fun swapCharacterIfIdle() {
        val want = Characters.byId(prefs.character).id
        if (bubble == null || want == bubbleCharacter) return
        if (engine.state != DictationEngine.State.IDLE || noteSession || processing || hasDraft) {
            log("Character change to $want waits until the current session ends")
            return
        }
        log("Character: $bubbleCharacter -> $want")
        removeBubble()
        if (prefs.showBubble && Settings.canDrawOverlays(this)) addBubble()
    }

    // ---- Comic speech balloon over the character's head ----

    private var balloon: SpeechBalloonView? = null
    private val hideBalloonLater = Runnable { hideBalloon() }

    /** Shows [text] in a comic balloon over the character (replacing any shown); [hideAfterMs] > 0 hides it later. */
    private fun showBalloon(text: String, hideAfterMs: Long = 0) {
        val lpChar = params ?: return
        if (bubble == null) return
        mainHandler.removeCallbacks(hideBalloonLater)
        val view = balloon ?: SpeechBalloonView(this).also { v ->
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START; x = lpChar.x; y = lpChar.y }
            v.text = text
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if (runCatching { wm.addView(v, lp) }.onFailure { e -> log("Balloon addView failed: $e") }.isFailure) return
            balloon = v
            v.scaleX = 0.3f; v.scaleY = 0.3f; v.alpha = 0f
            v.post {
                v.pivotX = if (v.tailX >= 0) v.tailX else v.width / 2f
                v.pivotY = v.height.toFloat()
                v.animate().scaleX(1f).scaleY(1f).alpha(1f).rotation(-3f).setDuration(260)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
            }
        }
        view.text = text
        moveBalloon()
        log("Balloon: $text")
        if (hideAfterMs > 0) mainHandler.postDelayed(hideBalloonLater, hideAfterMs)
    }

    /** Keeps the balloon over the character's head (after drags and text changes). */
    private fun moveBalloon() {
        val v = balloon ?: return
        val lpChar = params ?: return
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        v.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val bw = v.measuredWidth; val bh = v.measuredHeight
        val (sw, _) = screenSize()
        val headX = lpChar.x + dp(bubbleWdp) / 2
        lp.x = (headX - bw / 2).coerceIn(dp(4), (sw - bw - dp(4)).coerceAtLeast(dp(4)))
        lp.y = (lpChar.y - bh + dp(8)).coerceAtLeast(dp(24))
        v.tailX = (headX - lp.x).toFloat()
        runCatching { wm.updateViewLayout(v, lp) }
    }

    private fun hideBalloon() {
        mainHandler.removeCallbacks(hideBalloonLater)
        val v = balloon ?: return
        balloon = null
        v.animate().cancel()
        runCatching { wm.removeView(v) }
    }

    private fun removeBubble() {
        hideBalloon()
        hideCard()
        hideNoteCard()
        hideMenu()
        bubble?.let { runCatching { wm.removeView(it) }.onFailure { e -> log("removeView failed: $e") } }
        bubble = null
        updateWake() // the wake word only listens while the bubble is on screen
    }

    // ---- Island / media controls ----
    // realme (ColorOS) shows its island ("Fluid Cloud" / Live Alerts) for apps with an active media
    // session, which is what YouTube and music players use. Dictation maps onto it as
    // play = start dictating, pause = stop, so it can be started from the island.

    private var session: android.media.session.MediaSession? = null

    private fun startMediaSession() {
        val s = android.media.session.MediaSession(this, "SpeakerDictation")
        s.setCallback(object : android.media.session.MediaSession.Callback() {
            override fun onPlay() {
                log("Island/media: PLAY pressed (state=${engine.state})")
                if (engine.state == DictationEngine.State.IDLE) toggleDictation("Island play")
            }
            override fun onPause() {
                log("Island/media: PAUSE pressed (state=${engine.state})")
                engine.stopIfActive("island pause")
            }
            override fun onStop() {
                log("Island/media: STOP pressed (state=${engine.state})")
                engine.stopIfActive("island stop")
            }
            // Headphone / Bluetooth play-pause buttons go to the most recent media session. Never let
            // one of those turn the microphone on: only the on-screen island/media controls may.
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                log("Island/media: ignored a hardware media button (it must not start the microphone)")
                return true
            }

            override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                log("Island/media: custom action $action")
                if (action == CUSTOM_QUIT) stopSelf()
            }
        })
        s.setSessionActivity(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        session = s
        updateMediaState()
        s.isActive = true
        log("Island/media session started")
    }

    private fun stopMediaSession() {
        session?.let {
            runCatching { it.isActive = false; it.release() }
            log("Island/media session stopped")
        }
        session = null
    }

    private var artwork: android.graphics.Bitmap? = null

    private fun artwork(): android.graphics.Bitmap = artwork ?: run {
        val size = dp(96)
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        getDrawable(R.drawable.ic_launcher_bg)?.apply { setBounds(0, 0, size, size); draw(c) }
        // The adaptive-icon foreground is drawn on a 108dp canvas with the art in the middle 72dp.
        val pad = -size / 6
        getDrawable(R.drawable.ic_launcher_fg)?.apply { setBounds(pad, pad, size - pad, size - pad); draw(c) }
        bmp.also { artwork = it }
    }

    private fun updateMediaState() {
        val s = session ?: return
        val recording = currentState != DictationEngine.State.IDLE
        val subtitle = if (processing) "✨ Processing with AI…" else when (currentState) {
            DictationEngine.State.IDLE -> "Tap ▶ to dictate"
            DictationEngine.State.RECORDING -> "Listening… tap ⏸ to stop"
            DictationEngine.State.WORKING -> "Finishing…"
        }
        s.setMetadata(
            android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, "VoxType")
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                .putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, artwork())
                .build()
        )
        val ps = android.media.session.PlaybackState.Builder()
            .setActions(
                android.media.session.PlaybackState.ACTION_PLAY or
                    android.media.session.PlaybackState.ACTION_PAUSE or
                    android.media.session.PlaybackState.ACTION_PLAY_PAUSE or
                    android.media.session.PlaybackState.ACTION_STOP
            )
            .setState(
                if (recording) android.media.session.PlaybackState.STATE_PLAYING
                else android.media.session.PlaybackState.STATE_PAUSED,
                android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (recording) 1f else 0f
            )
            .addCustomAction(
                android.media.session.PlaybackState.CustomAction.Builder(CUSTOM_QUIT, "Quit", R.drawable.ic_clear).build()
            )
            .build()
        s.setPlaybackState(ps)
        log("Island/media state -> ${if (recording) "PLAYING" else "PAUSED"} (${currentState})")
    }

    override fun onText(text: String, isFinal: Boolean, sessionText: String) {
        bubble?.nudge()
        sessionChars = sessionText.length
        val result = LiveTyper.update(this, text, isFinal, sessionText)
        if (isFinal) log("Phrase settled: ${text.length} chars -> $result")
        if (result == LiveTyper.Result.COPIED && !copiedThisSession) {
            copiedThisSession = true
            toast("Couldn't type into this app. Keep talking; everything goes to the clipboard")
        }
    }

    override fun onError(message: String) = toast(message)

    override fun onVoice(speaking: Boolean) {
        bubble?.speaking = speaking
        if (speaking && noteSession) {
            noteLastSpeech = android.os.SystemClock.elapsedRealtime()
            // The user is talking: the wake word's 6-second "nothing said" check must not end the note, even though
            // the words themselves may only arrive later (API engines send a phrase after the pause).
            if (!noteHeard) log("Voice note: speech detected")
            noteHeard = true
        }
    }

    // ---- AI rewrite: draft card next to the bubble ----
    // With AI rewrite on, nothing is typed while you speak. Your words collect in this card, where
    // you can scroll and edit them. ✨ Send (or a tap on the bubble) sends the whole text to the AI in
    // one call; the result is typed into the focused field, or copied to the clipboard if none is.
    // The card exists only in AI rewrite mode, and never shows the AI's text.

    /** The current (or last) session collects an AI draft instead of typing. */
    private var draftSession = false
    private var processing = false
    private var sendWhenIdle = false
    private var discardWhenIdle = false
    private var typeRawWhenIdle = false
    private var cardError: String? = null
    /** Holds the draft while no card is on screen (bubble hidden), so nothing is lost. */
    private val offscreenDraft = StringBuilder()

    private var card: LinearLayout? = null
    private var cardEdit: EditText? = null
    private var cardLive: TextView? = null
    private var cardStatus: TextView? = null
    private var btnClear: TextView? = null
    private var btnMore: TextView? = null
    private var btnSend: TextView? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var cardAnim: android.animation.ObjectAnimator? = null
    private var cardEditing = false

    private fun draftText(): String = cardEdit?.text?.toString() ?: offscreenDraft.toString()
    private val hasDraft get() = draftText().isNotBlank()

    override fun onDraft(phrase: String, isFinal: Boolean) {
        if (noteSession) { onNoteWords(phrase, isFinal); return }
        if (!draftSession || discardWhenIdle) return
        bubble?.nudge()
        if (card == null) showDraftCard()
        if (!isFinal) {
            cardLive?.apply { text = "🎤 $phrase"; visibility = View.VISIBLE }
            moveCard()
            return
        }
        cardLive?.visibility = View.GONE
        val current: CharSequence = cardEdit?.text ?: offscreenDraft
        val sep = if (current.isNotEmpty() && !current.last().isWhitespace() && phrase.first() !in ".,!?;:)") " " else ""
        val ed = cardEdit
        if (ed != null) {
            ed.text.append(sep + phrase)
            if (!cardEditing) scrollDraftToEnd()
        } else {
            offscreenDraft.append(sep).append(phrase)
        }
        updateCard()
    }

    /** Main action in AI mode (bubble tap, ✨ Send): stop listening if needed, then send the draft. */
    private fun sendOrStop(why: String) {
        if (processing) { toast("Still processing with AI…"); return }
        when (engine.state) {
            DictationEngine.State.RECORDING -> {
                log("$why: stop listening, then send the draft to AI")
                sendWhenIdle = true
                engine.stopIfActive("$why: send to AI")
            }
            DictationEngine.State.WORKING -> { log("$why: will send when the last phrase is in"); sendWhenIdle = true }
            DictationEngine.State.IDLE -> sendDraft(why)
        }
    }

    private fun sendDraft(why: String) {
        finishEditing()
        val text = draftText().trim()
        if (text.isEmpty()) {
            toast("Nothing to send yet. Speak first")
            hideCard()
            return
        }
        cardError = null
        if (!prefs.polishEnabled) {
            log("$why: AI rewrite is off; typing the draft as it is (${text.length} chars)")
            clearDraft(); hideCard()
            deliver(text, ai = false)
            return
        }
        processing = true
        log("$why: sending the draft to AI (${text.length} chars)")
        statusChanged()
        engine.rewrite(text) { r ->
            processing = false
            if (r.ok) {
                RewriteHistory.add(this, text, r.text, null)
                clearDraft(); hideCard()
                deliver(r.text, ai = true)
            } else {
                RewriteHistory.add(this, text, null, r.why)
                if (card == null) {
                    // No card to retry from (bubble hidden): don't lose the words.
                    toast("AI rewrite failed: ${r.why}. Your own words are used instead")
                    clearDraft()
                    deliver(text, ai = false)
                } else {
                    cardError = "⚠ ${r.why ?: "AI rewrite failed"}. Edit or tap ✨ Send to retry"
                    toast("AI rewrite failed: ${r.why}")
                }
            }
            statusChanged()
        }
    }

    /** Types [text] into the focused field, or puts it on the clipboard when no field is focused. */
    private fun deliver(text: String, ai: Boolean) {
        // Let the app underneath get its text field back first (the card may just have had focus).
        mainHandler.postDelayed({
            val result = LiveTyper.insert(this, text)
            log("Delivered ${if (ai) "AI" else "original"} text (${text.length} chars): $result")
            if (result == LiveTyper.Result.COPIED) {
                toast(if (ai) "No text box selected: the AI text is on the clipboard. Long-press a text box, then Paste"
                else "No text box selected: your words are on the clipboard")
            }
        }, 350)
    }

    private fun clearDraft() {
        cardEdit?.setText("")
        offscreenDraft.setLength(0)
        cardLive?.visibility = View.GONE
        cardError = null
    }

    private fun discardDraft() {
        log("Draft discarded by the user (${draftText().length} chars)")
        finishEditing()
        sendWhenIdle = false
        clearDraft()
        if (engine.state != DictationEngine.State.IDLE) {
            discardWhenIdle = true
            engine.stopIfActive("draft discarded")
        }
        hideCard()
    }

    /** Bubble look, card, notification and island after processing/draft changes. */
    private fun statusChanged() {
        updateWake() // pauses while processing with AI
        renderBubble()
        updateCard()
        updateMediaState()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun showDraftCard() {
        if (bubble == null) return // the card belongs to the bubble; the draft is kept off screen meanwhile
        if (card == null && !createCard()) return
        updateCard()
    }

    /** Status line, buttons and position for the current state. */
    private fun updateCard() {
        val c = card ?: return
        val state = engine.state
        val status = when {
            processing -> "✨ Processing with AI…"
            cardError != null -> cardError
            cardEditing -> "Editing. Tap ✨ Send when ready"
            state == DictationEngine.State.RECORDING -> "Listening… tap ✨ Send or the bubble when done"
            state == DictationEngine.State.WORKING -> "Finishing…"
            hasDraft -> "Tap the text to edit it, then ✨ Send"
            else -> "Speak, then tap ✨ Send"
        }
        cardStatus?.text = status
        cardStatus?.setTextColor(if (cardError != null && !processing) 0xFFF6AE2D.toInt() else 0xFF8AB4F8.toInt())
        cardEdit?.isEnabled = !processing
        cardEdit?.alpha = if (processing) 0.6f else 1f
        val idle = state == DictationEngine.State.IDLE
        btnClear?.visibility = if (processing) View.GONE else View.VISIBLE
        btnMore?.visibility = if (!processing && idle) View.VISIBLE else View.GONE
        btnSend?.visibility = if (processing) View.GONE else View.VISIBLE
        btnSend?.text = if (cardError != null) "✨ Retry" else "✨ Send"
        cardAnim?.cancel(); cardAnim = null
        cardStatus?.alpha = 1f
        if (processing) cardStatus?.let { s ->
            cardAnim = android.animation.ObjectAnimator.ofFloat(s, View.ALPHA, 1f, 0.4f).apply {
                duration = 600
                repeatCount = android.animation.ValueAnimator.INFINITE
                repeatMode = android.animation.ValueAnimator.REVERSE
                start()
            }
        }
        c.alpha = 1f
        moveCard()
    }

    private fun cardWidth() = minOf(dp(290), screenSize().first - dp(bubbleWdp) - dp(28))

    private fun createCard(): Boolean {
        val w = cardWidth()
        val edit = EditText(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0x80FFFFFF.toInt())
            textSize = 15f
            hint = "Speak… your words appear here"
            background = null
            setPadding(0, 0, 0, 0)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 6 // set after inputType (which resets it); longer drafts scroll inside the card
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT)
            setText(offscreenDraft)
        }
        offscreenDraft.setLength(0)
        // A tap (not a scroll) on the text starts editing: the card takes focus so the keyboard opens.
        val taps = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { startEditing(); return false }
        })
        edit.setOnTouchListener { _, e -> taps.onTouchEvent(e); false }
        edit.setOnClickListener { startEditing() } // TalkBack double-taps arrive here, not as touches
        edit.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK && ev.action == KeyEvent.ACTION_UP && cardEditing) { finishEditing(); true } else false
        }
        val live = TextView(this).apply {
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 13f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.START // newest words stay visible
            maxWidth = w
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val status = TextView(this).apply {
            textSize = 12f
            maxWidth = w
            setPadding(0, dp(6), 0, 0)
        }
        fun chip(label: String, primary: Boolean, onTap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(if (primary) 0xFF202124.toInt() else 0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (primary) 0xFF8AB4F8.toInt() else 0x33FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            setOnClickListener { onTap() }
        }
        val clear = chip("✕", false) { discardDraft() }.apply { contentDescription = "Discard this text" }
        val more = chip("🎤 More", false) {
            log("Card: dictate more into the draft")
            finishEditing()
            if (engine.state == DictationEngine.State.IDLE) toggleDictation("Card 🎤 More")
        }
        val send = chip("✨ Send", true) { sendOrStop("Send button") }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
            addView(clear); addView(more); addView(send)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF0202124.toInt())
            }
            elevation = dp(4).toFloat()
            addView(edit); addView(live); addView(status); addView(row)
            // A touch anywhere else ends editing and hands the keyboard back to the app underneath.
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) finishEditing(); false }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Not focusable until the user taps the text, so the app underneath keeps its field and keyboard.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START; x = 0; y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        return runCatching { wm.addView(layout, lp) }.fold(
            onSuccess = {
                card = layout; cardEdit = edit; cardLive = live; cardStatus = status
                btnClear = clear; btnMore = more; btnSend = send; cardParams = lp
                if (edit.length() > 0) scrollDraftToEnd()
                true
            },
            onFailure = { log("Draft card could not be shown: $it"); edit.text?.let { offscreenDraft.append(it) }; false },
        )
    }

    private fun scrollDraftToEnd() {
        val ed = cardEdit ?: return
        ed.setSelection(ed.length())
        ed.post {
            val l = ed.layout ?: return@post
            ed.scrollTo(0, (l.height - (ed.height - ed.totalPaddingTop - ed.totalPaddingBottom)).coerceAtLeast(0))
        }
    }

    private fun startEditing() {
        if (cardEditing || processing) return
        val c = card ?: return
        val lp = cardParams ?: return
        cardEditing = true
        log("Draft card: editing (card takes the keyboard)")
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        // Keep the card in the top half so the keyboard doesn't cover it.
        lp.y = lp.y.coerceAtMost(screenSize().second * 45 / 100 - c.height).coerceAtLeast(dp(24))
        runCatching { wm.updateViewLayout(c, lp) }
        cardEdit?.let { ed ->
            ed.requestFocus()
            ed.postDelayed({ getSystemService(InputMethodManager::class.java).showSoftInput(ed, 0) }, 150)
        }
        updateCard()
    }

    private fun finishEditing() {
        if (!cardEditing) return
        cardEditing = false
        log("Draft card: editing done (keyboard goes back to the app)")
        cardEdit?.let { ed ->
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(ed.windowToken, 0)
            ed.clearFocus()
        }
        val c = card
        val lp = cardParams
        if (c != null && lp != null) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { wm.updateViewLayout(c, lp) }
        }
        updateCard()
    }

    /** Beside the bubble, on the side facing the middle of the screen, vertically centred on it. */
    private fun moveCard() {
        if (cardEditing) return // stays where the keyboard can't cover it
        val c = card ?: return
        val lp = cardParams ?: return
        val bp = params ?: return
        c.measure(
            View.MeasureSpec.makeMeasureSpec(screenSize().first, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.UNSPECIFIED
        )
        val bw = dp(bubbleWdp); val bh = dp(bubbleHdp)
        val (sw, sh) = screenSize()
        lp.x = if (bp.x + bw / 2 > sw / 2) bp.x - c.measuredWidth else bp.x + bw
        lp.y = (bp.y + (bh - c.measuredHeight) / 2).coerceIn(dp(24), (sh - c.measuredHeight - dp(24)).coerceAtLeast(dp(24)))
        runCatching { wm.updateViewLayout(c, lp) }
    }

    private fun hideCard() {
        finishEditing()
        cardAnim?.cancel(); cardAnim = null
        // Keep any draft text (e.g. the bubble was turned off mid-draft).
        cardEdit?.text?.let { if (it.isNotBlank()) { offscreenDraft.setLength(0); offscreenDraft.append(it) } }
        card?.let { runCatching { wm.removeView(it) } }
        card = null; cardEdit = null; cardLive = null; cardStatus = null
        btnClear = null; btnMore = null; btnSend = null; cardParams = null
    }

    // ---- Voice notes ----
    // A note is a dictation session whose words are collected here, never typed. It ends when the user says
    // "save it" (or "cancel the note") at the end of a phrase, taps Save/Cancel (note card, notification, tile,
    // bubble tap = Save), or stays quiet for NOTE_SILENCE_MS. Saved notes go to NoteStore; NoteCleaner then fixes
    // grammar and rephrases them with the user's AI provider, keeping the original words too.

    /** COMMAND: the session was a voice command ("… go ahead"); nothing is saved as a note. */
    private enum class NoteEnd { NONE, SAVE, CANCEL, COMMAND }
    private var noteSession = false
    /** Between asking for a note and its microphone opening (the wake word must not take the mic meanwhile). */
    private var noteStarting = false
    /** The pending start of the note (cancelled if the service stops before the mic opens). */
    private var noteStart = Runnable {}
    /** What a wake session turned out to be. UNDECIDED: could still be a note or a command. */
    private enum class WakeKind { NOTE, UNDECIDED }
    private var wakeKind = WakeKind.NOTE

    /** This note was started by the wake word (it goes back to sleep if nothing is said). */
    private var wakeNote = false
    private var noteHeard = false
    /** Ended because nothing was said after the wake word. */
    private var noteQuiet = false
    private val wakeNoteSilence = Runnable {
        if (noteSession && !noteHeard && !noteCardEditing && noteEnd == NoteEnd.NONE) {
            log("Wake word note: nothing said within ${WAKE_NOTE_SILENCE_MS / 1000} s; going back to sleep")
            noteQuiet = true
            noteEnd = NoteEnd.CANCEL
            engine.stopIfActive("nothing said after the wake word")
        }
    }
    private var noteEnd = NoteEnd.NONE
    private val noteText = StringBuilder()
    private var noteLastSpeech = 0L
    private var noteStartedAt = 0L
    private var noteCard: LinearLayout? = null
    private var noteCardText: EditText? = null
    private var noteCardHelp: TextView? = null
    private var noteCardGo: TextView? = null
    /** The user is typing in the note card (it has the keyboard). */
    private var noteCardEditing = false
    /** Set while the code (not the user) changes the card's text. */
    private var noteCardSyncing = false
    private var noteCardTitle: TextView? = null
    private var noteCardLive: TextView? = null
    private var noteCardParams: WindowManager.LayoutParams? = null

    /**
     * Every way of starting or stopping a dictation (bubble tap, notification, tile, island, the card's 🎤 More) goes
     * through here, so they all respect what's in progress.
     */
    private fun toggleDictation(source: String) {
        if (noteStarting) { log("$source ignored: a note is starting"); return }
        // A new session while the AI rewrites the last one would add to the draft that the result is about to clear.
        if (processing && engine.state == DictationEngine.State.IDLE) {
            log("$source ignored: still processing with AI")
            toast("Still processing with AI…")
            return
        }
        engine.toggle()
    }

    private fun startNoteSession(why: String, words: String = "", fromWake: Boolean = false) {
        hideMenu()
        when {
            noteSession || noteStarting -> { toast("Already taking a note. Say “save it” when you're done"); return }
            engine.state != DictationEngine.State.IDLE -> { toast("Finish the current dictation first"); return }
            processing -> { toast("Still processing with AI…"); return }
        }
        log("Voice note requested ($why)")
        wakeNote = fromWake
        noteStarting = true
        stopWake("a note is starting")
        cue(if (fromWake) NoteCue.WAKE else NoteCue.START)
        if (fromWake) {
            // Laptop open and the balloon right away; the mic opens once the chime is over.
            bubble?.wake()
            bubble?.mode = CharacterBubble.Mode.LISTENING
            showBalloon(if (prefs.commandsEnabled) "Listening…" else "Taking a note…")
        }
        // Start listening just after the sound, so the recognizer doesn't hear it (and, after the wake word, once
        // the phone's speech service has let go of the wake listener).
        mainHandler.removeCallbacks(noteStart)
        noteStart = Runnable {
            noteStarting = false
            if (!isRunning) return@Runnable // quit meanwhile
            if (engine.state == DictationEngine.State.IDLE && !noteSession) engine.startNote(words)
            if (!noteSession) {
                // It didn't become a note (the start failed): don't leave the balloon or the wake-note flag behind.
                log("Voice note didn't start ($why)")
                wakeNote = false; hideBalloon(); renderBubble(); updateWake()
            }
        }
        mainHandler.postDelayed(noteStart, if (fromWake) MIC_HANDOVER_MS else 350L)
    }

    private fun noteStarted() {
        noteEnd = NoteEnd.NONE
        noteText.setLength(0)
        noteStartedAt = android.os.SystemClock.elapsedRealtime()
        noteLastSpeech = noteStartedAt
        noteActive = true
        log("Voice note started: say \"save it\" to save, \"cancel the note\" to discard" +
            if (wakeNote) " (from the wake word: ends if nothing is said within ${WAKE_NOTE_SILENCE_MS / 1000} s)" else "")
        noteHeard = false
        noteQuiet = false
        // A wake session with commands on is undecided until the words say "take a note" or "… go ahead".
        wakeKind = if (wakeNote && prefs.commandsEnabled) WakeKind.UNDECIDED else WakeKind.NOTE
        showBalloon(if (wakeKind == WakeKind.UNDECIDED) "Listening…" else "Taking a note…")
        mainHandler.removeCallbacks(wakeNoteSilence)
        if (wakeNote) mainHandler.postDelayed(wakeNoteSilence, WAKE_NOTE_SILENCE_MS)
        showNoteCard()
        mainHandler.removeCallbacks(noteWatch)
        mainHandler.postDelayed(noteWatch, 5000)
        NoteTileService.requestUpdate(this)
    }

    private fun onNoteWords(phrase: String, isFinal: Boolean) {
        bubble?.nudge()
        if (phrase.isNotBlank()) noteHeard = true
        noteLastSpeech = android.os.SystemClock.elapsedRealtime()
        if (noteEnd != NoteEnd.NONE) return // the note is already ending; ignore words after the command
        if (!isFinal) {
            noteCardLive?.apply { text = "🎤 $phrase"; visibility = View.VISIBLE }
            moveNoteCard()
            return
        }
        noteCardLive?.visibility = View.GONE
        var phrase = phrase
        if (wakeKind == WakeKind.UNDECIDED) {
            // "take a note …" at the start: it's a note (the command words are dropped).
            if (noteText.isEmpty()) {
                val rest = WakePhrase.noteWords(phrase)
                if (rest != phrase.trim()) {
                    wakeKind = WakeKind.NOTE
                    log("Wake session: \"take a note\" heard; it's a note")
                    showBalloon("Taking a note…")
                    noteCardTitle?.text = "🗒 New note"
                    phrase = rest
                    if (phrase.isBlank()) { updateNoteCard(); return }
                }
            }
            // "… go ahead" at the end: run everything said so far as a command.
            if (wakeKind == WakeKind.UNDECIDED) CommandWords.beforeGoAhead(phrase)?.let { before ->
                val sep = if (noteText.isNotEmpty() && before.isNotEmpty()) " " else ""
                finishNoteEditing()
                runVoiceCommand((noteText.toString() + sep + before).trim())
                return
            }
        }
        val command = NoteCommands.find(phrase)
        val words = command?.before ?: phrase
        appendNoteWords(words)
        updateNoteCard()
        if (wakeKind == WakeKind.UNDECIDED && command == null) previewCommand()
        if (command != null) {
            log("Voice note: heard the ${command.command} command (note ${noteText.length} chars)")
            noteEnd = if (command.command == NoteCommands.Command.SAVE) NoteEnd.SAVE else NoteEnd.CANCEL
            engine.stopIfActive("voice note: ${command.command}")
        }
    }

    /**
     * "… go ahead" in a wake session: stop listening, work out the command (phone rules, else the AI) and run it.
     * Nothing is saved as a note. The balloon shows progress and the result.
     */
    private fun runVoiceCommand(text: String) {
        log("Voice command: ${spoken(text)}")
        noteEnd = NoteEnd.COMMAND
        engine.stopIfActive("voice command")
        if (text.isBlank()) {
            showBalloon("What should I do?", hideAfterMs = 2_000)
            cue(NoteCue.CANCEL)
            return
        }
        showBalloon("On it…")
        VoiceCommands.understand(this, text) { action, how ->
            if (!isRunning) return@understand
            val out = VoiceCommands.run(this, action)
            log("Voice command ${if (out.ok) "done" else "not done"} ($how): ${out.message}")
            cue(if (out.ok) NoteCue.SAVED else NoteCue.CANCEL)
            showBalloon(out.message.take(40), hideAfterMs = 2_500)
            toast(out.message)
        }
    }

    /** A tapped dictation began with "take a note": it becomes a voice note (nothing more is typed). */
    override fun onNoteCommand(rest: String) {
        log("Dictation started with \"take a note\": saving it to Notes instead of typing (${rest.length} chars after the command)")
        mainHandler.removeCallbacks(stopOnBlur) // notes don't need a text field
        // AI rewrite mode: no draft card during a note. A draft already waiting (🎤 More) is kept aside, not deleted,
        // and its card comes back when the note ends.
        if (draftSession) { draftSession = false; hideCard() }
        noteSession = true
        noteStarted()
        cue(NoteCue.START)
        toast("🗒 Taking a note. Say “save it” when you're done")
        if (rest.isNotBlank()) onNoteWords(rest, true)
        statusChanged()
    }

    private fun endNote(save: Boolean, why: String) {
        if (!noteSession) {
            log("$why: no note in progress")
            return
        }
        log("Voice note: ${if (save) "save" else "cancel"} ($why)")
        noteEnd = if (save) NoteEnd.SAVE else NoteEnd.CANCEL
        engine.stopIfActive("voice note ${if (save) "saved" else "cancelled"}")
    }

    /** Safety stop so the mic never stays open forever if the user forgets to say "save it". */
    private val noteWatch = object : Runnable {
        override fun run() {
            if (!noteSession || engine.state != DictationEngine.State.RECORDING) return
            val now = android.os.SystemClock.elapsedRealtime()
            when {
                noteCardEditing -> mainHandler.postDelayed(this, 5000) // typing: never cut off mid-edit
                now - noteLastSpeech > NOTE_SILENCE_MS -> {
                    log("Voice note: ${NOTE_SILENCE_MS / 1000} s of silence; ending it")
                    endNote(save = true, why = "long silence")
                }
                now - noteStartedAt > NOTE_MAX_MS -> {
                    log("Voice note: reached ${NOTE_MAX_MS / 60_000} minutes; saving it")
                    endNote(save = true, why = "maximum length")
                }
                else -> mainHandler.postDelayed(this, 5000)
            }
        }
    }

    /** The note session ended (engine idle): save, discard or report an empty note. */
    private fun noteFinished() {
        mainHandler.removeCallbacks(noteWatch)
        mainHandler.removeCallbacks(wakeNoteSilence)
        val text = noteText.toString().trim()
        val end = noteEnd
        val quiet = noteQuiet
        noteQuiet = false
        wakeNote = false
        noteSession = false
        noteActive = false
        noteEnd = NoteEnd.NONE
        noteText.setLength(0)
        hideNoteCard()
        when {
            end == NoteEnd.COMMAND -> log("Voice command session over (nothing saved as a note)")
            quiet -> { Chime.sleep(); showBalloon("Zzz…", hideAfterMs = 1_200) }
            end == NoteEnd.CANCEL -> {
                log("Voice note discarded (${text.length} chars)"); cue(NoteCue.CANCEL); toast("Note discarded")
                showBalloon("Scrapped!", hideAfterMs = 1_200)
            }
            text.isEmpty() -> {
                log("Voice note had no words; nothing saved"); cue(NoteCue.CANCEL); toast("Nothing to save: no words in the note")
                hideBalloon()
            }
            else -> { saveNote(text, "session ended (${end.name.lowercase()})"); showBalloon("Saved! ✓", hideAfterMs = 1_500) }
        }
        if (hasDraft && card == null) {
            log("Voice note over: showing the AI draft that was waiting (${draftText().length} chars)")
            showDraftCard()
        }
        NoteTileService.requestUpdate(this)
    }

    private fun saveNote(text: String, why: String) {
        val note = NoteStore.add(this, text)
        log("Voice note ${note.id} saved ($why): ${text.length} chars")
        cue(NoteCue.SAVED)
        if (NoteCleaner.available(prefs)) {
            toast("🗒 Note saved. Cleaning it up…")
            NoteCleaner.clean(this, note.id) { n ->
                if (n.status == Note.Status.CLEAN) toast("🗒 Note saved: ${n.title}", logAs = "🗒 Note saved: ${spoken(n.title)}")
                else toast("🗒 Note saved as you said it (${n.error ?: "cleanup skipped"}). Retry it in Notes")
            }
        } else {
            NoteCleaner.clean(this, note.id) // records that it was kept as dictated
            toast("🗒 Note saved")
        }
    }

    private enum class NoteCue { WAKE, START, SAVED, CANCEL }

    /** A short beep and vibration, so the user knows what happened with the screen off or locked. */
    private fun cue(kind: NoteCue) {
        if (kind == NoteCue.WAKE) Chime.wake() // the microphone opens after it
        else runCatching {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 80)
            val (tone, ms) = when (kind) {
                NoteCue.WAKE, NoteCue.START -> android.media.ToneGenerator.TONE_PROP_BEEP to 150
                NoteCue.SAVED -> android.media.ToneGenerator.TONE_PROP_ACK to 300
                NoteCue.CANCEL -> android.media.ToneGenerator.TONE_PROP_NACK to 300
            }
            tg.startTone(tone, ms)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 800)
        }.onFailure { log("Note cue tone failed: $it") }
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(android.os.VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION") getSystemService(android.os.Vibrator::class.java)
            }
            val effect = when (kind) {
                NoteCue.WAKE -> android.os.VibrationEffect.createOneShot(30, android.os.VibrationEffect.DEFAULT_AMPLITUDE)
                NoteCue.START -> android.os.VibrationEffect.createOneShot(40, android.os.VibrationEffect.DEFAULT_AMPLITUDE)
                NoteCue.SAVED -> android.os.VibrationEffect.createWaveform(longArrayOf(0, 40, 90, 40), -1)
                NoteCue.CANCEL -> android.os.VibrationEffect.createOneShot(160, android.os.VibrationEffect.DEFAULT_AMPLITUDE)
            }
            vib?.vibrate(effect)
        }.onFailure { log("Note cue vibration failed: $it") }
    }

    /** Dark card beside the bubble: the note so far, the live words, how to finish, Cancel and Save. */
    private fun showNoteCard() {
        if (bubble == null || noteCard != null) return
        val w = cardWidth()
        fun chip(label: String, primary: Boolean, onTap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(if (primary) 0xFF202124.toInt() else 0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (primary) 0xFFFFD23F.toInt() else 0x33FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            setOnClickListener { onTap() }
        }
        val title = TextView(this).apply {
            text = if (wakeKind == WakeKind.UNDECIDED) "🎙 Note or command…" else "🗒 New note"
            textSize = 13f
            setTextColor(0xFFFFD23F.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        // Editable, like the AI draft card: tap the text to type; spoken words keep being added at the end.
        val body = EditText(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            hint = "Speak… your words appear here"
            setHintTextColor(0x80FFFFFF.toInt())
            background = null
            setPadding(0, dp(6), 0, 0)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 6 // after inputType (which resets it); longer text scrolls inside the card
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT)
            setText(noteText)
        }
        body.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(e: android.text.Editable?) {
                if (noteCardSyncing) return
                // The user typed: the card's text is now the note / command. Typing counts as activity, so the
                // wake session's "nothing said" and long-silence stops don't fire while someone is editing.
                noteText.setLength(0); noteText.append(e?.toString().orEmpty())
                noteHeard = true
                noteLastSpeech = android.os.SystemClock.elapsedRealtime()
                if (wakeKind == WakeKind.UNDECIDED) previewCommand()
            }
        })
        val taps = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { startNoteEditing(); return false }
        })
        body.setOnTouchListener { _, e -> taps.onTouchEvent(e); false }
        body.setOnClickListener { startNoteEditing() }
        body.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK && ev.action == KeyEvent.ACTION_UP && noteCardEditing) { finishNoteEditing(); true } else false
        }
        val live = TextView(this).apply {
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 13f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.START
            maxWidth = w
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val help = TextView(this).apply {
            text = noteHelpText()
            textSize = 12f
            setTextColor(0xFF8AB4F8.toInt())
            maxWidth = w
            setPadding(0, dp(6), 0, 0)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
            addView(chip("✕ Cancel", false) { finishNoteEditing(); endNote(save = false, why = "Cancel button") })
            addView(chip("💾 Save", wakeKind != WakeKind.UNDECIDED) { finishNoteEditing(); endNote(save = true, why = "Save button") })
            // Commands: run the card's text, as edited, like saying "go ahead".
            addView(chip("▶ Go ahead", true) {
                finishNoteEditing()
                log("Card: Go ahead tapped")
                runVoiceCommand(noteText.toString().trim())
            }.also { go -> noteCardGo = go; go.visibility = if (wakeKind == WakeKind.UNDECIDED) View.VISIBLE else View.GONE })
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumWidth = w
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF0202124.toInt())
            }
            elevation = dp(4).toFloat()
            addView(title); addView(body); addView(live); addView(help); addView(row)
            // A touch anywhere else ends editing and hands the keyboard back to the app underneath.
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) finishNoteEditing(); false }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Not focusable until the text is tapped, so the app underneath keeps its keyboard.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN }
        runCatching { wm.addView(layout, lp) }
            .onSuccess {
                noteCard = layout; noteCardText = body; noteCardLive = live; noteCardParams = lp; noteCardTitle = title
                noteCardHelp = help
                updateNoteCard()
            }
            .onFailure { log("Note card could not be shown: $it") }
    }

    private fun updateNoteCard() {
        val ed = noteCardText
        if (ed != null && !noteCardEditing && ed.text.toString() != noteText.toString()) {
            noteCardSyncing = true
            ed.setText(noteText)
            ed.setSelection(ed.length())
            noteCardSyncing = false
        }
        noteCardHelp?.text = noteHelpText()
        noteCardGo?.visibility = if (wakeKind == WakeKind.UNDECIDED) View.VISIBLE else View.GONE
        moveNoteCard()
    }

    private fun noteHelpText() = if (wakeKind == WakeKind.UNDECIDED)
        "Say a command and “go ahead”, or “save it” for a note. Tap the text to edit."
    else "Say “save it” to save, or “cancel the note”. Tap the text to edit."

    /** Adds spoken [words] to the note (into the card's text if the user is editing it, at the end). */
    private fun appendNoteWords(words: String) {
        if (words.isBlank()) return
        val sep = if (noteText.isNotEmpty() && !noteText.last().isWhitespace() && words.first() !in ".,!?;:)") " " else ""
        val ed = noteCardText
        if (noteCardEditing && ed != null) {
            ed.text.append(sep + words) // the text watcher copies it into noteText
        } else {
            noteText.append(sep).append(words)
        }
    }

    /** The balloon shows what a command would do, so the user knows to finish with "go ahead". */
    private fun previewCommand() {
        VoiceCommands.rules(noteText.toString())?.let(VoiceCommands::preview)?.let { showBalloon("$it · say “go ahead”") }
    }

    private fun startNoteEditing() {
        if (noteCardEditing) return
        val c = noteCard ?: return
        val lp = noteCardParams ?: return
        noteCardEditing = true
        noteHeard = true
        noteLastSpeech = android.os.SystemClock.elapsedRealtime()
        log("Note card: editing (card takes the keyboard)")
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        lp.y = lp.y.coerceAtMost(screenSize().second * 45 / 100 - c.height).coerceAtLeast(dp(24))
        runCatching { wm.updateViewLayout(c, lp) }
        noteCardText?.let { ed ->
            ed.requestFocus()
            ed.postDelayed({ getSystemService(InputMethodManager::class.java).showSoftInput(ed, 0) }, 150)
        }
    }

    private fun finishNoteEditing() {
        if (!noteCardEditing) return
        noteCardEditing = false
        log("Note card: editing done")
        noteCardText?.let { ed ->
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(ed.windowToken, 0)
            ed.clearFocus()
        }
        val c = noteCard
        val lp = noteCardParams
        if (c != null && lp != null) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { wm.updateViewLayout(c, lp) }
        }
        updateNoteCard()
    }

    /** Beside the bubble, on the side facing the middle of the screen (same place as the AI draft card). */
    private fun moveNoteCard() {
        if (noteCardEditing) return // stays where the keyboard can't cover it
        val c = noteCard ?: return
        val lp = noteCardParams ?: return
        val bp = params ?: return
        c.measure(
            View.MeasureSpec.makeMeasureSpec(screenSize().first, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.UNSPECIFIED
        )
        val bw = dp(bubbleWdp); val bh = dp(bubbleHdp)
        val (sw, sh) = screenSize()
        lp.x = if (bp.x + bw / 2 > sw / 2) bp.x - c.measuredWidth else bp.x + bw
        lp.y = (bp.y + (bh - c.measuredHeight) / 2).coerceIn(dp(24), (sh - c.measuredHeight - dp(24)).coerceAtLeast(dp(24)))
        runCatching { wm.updateViewLayout(c, lp) }
    }

    private fun hideNoteCard() {
        if (noteCardEditing) {
            noteCardEditing = false
            noteCardText?.let { getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
        }
        noteCard?.let { runCatching { wm.removeView(it) } }
        noteCard = null; noteCardText = null; noteCardLive = null; noteCardParams = null; noteCardTitle = null
        noteCardHelp = null; noteCardGo = null
    }

    private fun openNotes() {
        log("Opening Notes")
        startActivity(Intent(this, NotesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---- Long-press quick menu ----

    private var menu: LinearLayout? = null
    private val hideMenuLater = Runnable { hideMenu() }

    private fun showQuickMenu() {
        hideMenu()
        finishEditing()
        if (params == null) return
        log("Bubble long-press: quick menu")
        bubble?.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        val aiOn = prefs.polishEnabled
        val noteItem = if (noteSession) "💾 Save the note" to { endNote(save = true, why = "Quick menu") }
        else "🗒 Take a note" to { startNoteSession("quick menu") }
        showPopup(listOf(
            noteItem,
            (if (aiOn) "✨ Turn AI rewrite off" else "✨ Turn AI rewrite on") to { setAiRewrite(!aiOn) },
            "📝 Prompt: ${Prompts.activeName(prefs)}" to { showPromptMenu() },
            "📒 My notes" to { openNotes() },
            "⚙ Open VoxType" to { openApp() },
        ))
    }

    /** Second level of the quick menu: pick a preset or one of the user's saved prompts. */
    private fun showPromptMenu() {
        val active = Prompts.activeName(prefs)
        log("Quick menu: prompt list (active \"$active\", saved=${prefs.savedPrompts.size})")
        val items = Prompts.all(prefs).map { item ->
            val mark = if (item.name == active) "✓  " else "     "
            val star = if (item.builtIn) "" else "★ "
            "$mark$star${item.name}" to { choosePrompt(item) }
        } + ("✏ Add or edit prompts in VoxType" to { openApp() })
        showPopup(items, header = "Prompt for AI rewrite", timeoutMs = 10_000)
    }

    private fun choosePrompt(item: PromptItem) {
        Prompts.use(prefs, item)
        log("Quick menu: prompt -> \"${item.name}\" (${if (item.builtIn) "preset" else "saved"}, ${item.text.length} chars, aiOn=${prefs.polishEnabled})")
        toast(if (prefs.polishEnabled) "Prompt: ${item.name}" else "Prompt: ${item.name}. Turn AI rewrite on to use it")
    }

    /** Dark rounded popup beside the bubble; scrolls when the list is long; hides itself after [timeoutMs]. */
    private fun showPopup(items: List<Pair<String, () -> Unit>>, header: String? = null, timeoutMs: Long = 6000) {
        val bp = params ?: return
        fun item(label: String, onTap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(16), dp(12), dp(20), dp(12))
            setOnClickListener { hideMenu(); onTap() }
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            if (header != null) addView(TextView(this@BubbleService).apply {
                text = header
                textSize = 12f
                setTextColor(0xFFB8BCC6.toInt())
                setPadding(dp(16), dp(10), dp(20), dp(4))
            })
            items.forEach { (label, onTap) -> addView(item(label, onTap)) }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF5202124.toInt())
            }
            elevation = dp(6).toFloat()
            addView(android.widget.ScrollView(this@BubbleService).apply { isVerticalScrollBarEnabled = true; addView(list) })
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) hideMenu(); false }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val (sw, sh) = screenSize()
        layout.measure(
            View.MeasureSpec.makeMeasureSpec(sw * 3 / 4, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.UNSPECIFIED
        )
        val maxH = minOf(dp(380), sh - dp(96))
        val h = minOf(layout.measuredHeight, maxH)
        if (layout.measuredHeight > maxH) lp.height = maxH
        val bw = dp(bubbleWdp)
        lp.x = if (bp.x + bw / 2 > sw / 2) bp.x - layout.measuredWidth else bp.x + bw
        lp.y = (bp.y + dp(20)).coerceIn(dp(24), (sh - h - dp(24)).coerceAtLeast(dp(24)))
        runCatching { wm.addView(layout, lp) }
            .onSuccess { menu = layout; mainHandler.postDelayed(hideMenuLater, timeoutMs) }
            .onFailure { log("Quick menu could not be shown: $it"); openApp() }
    }

    private fun hideMenu() {
        mainHandler.removeCallbacks(hideMenuLater)
        menu?.let { runCatching { wm.removeView(it) } }
        menu = null
    }

    private fun setAiRewrite(on: Boolean) {
        if (on) {
            val llm = LlmProvider.from(prefs.llmProvider)
            if (prefs.apiKey(llm.vendor).isBlank() || prefs.llmModel(llm).isBlank()) {
                log("Quick menu: AI rewrite can't be turned on yet (no key or model for ${llm.id})")
                toast("Set up AI rewrite in VoxType first: provider, API key and model")
                openApp()
                return
            }
            prefs.polishEnabled = true
            log("Quick menu: AI rewrite ON")
            toast(if (engine.state == DictationEngine.State.IDLE) "AI rewrite on. Speak, then tap ✨ Send or the bubble"
            else "AI rewrite on from your next dictation")
        } else {
            prefs.polishEnabled = false
            log("Quick menu: AI rewrite OFF (draft ${draftText().length} chars, state=${engine.state})")
            when {
                draftSession && engine.state != DictationEngine.State.IDLE -> {
                    typeRawWhenIdle = true
                    sendWhenIdle = false
                    engine.stopIfActive("AI rewrite turned off")
                    toast("AI rewrite off. Typing what you said so far")
                }
                hasDraft && !processing -> {
                    val text = draftText().trim()
                    clearDraft(); hideCard()
                    deliver(text, ai = false)
                    toast("AI rewrite off. Typed your words as they were")
                }
                else -> toast("AI rewrite off. Words are typed as you speak")
            }
        }
        statusChanged()
    }

    // ---- Bubble ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addBubble() {
        bubbleCharacter = Characters.byId(prefs.character).id
        val w = dp(bubbleWdp); val h = dp(bubbleHdp)
        // The boy on a transparent background (no circle behind him), standing at the screen edge.
        val view = Characters.create(this, bubbleCharacter).apply { contentDescription = "VoxType dictation" }
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Not focusable: the app underneath keeps keyboard focus, so text lands in its field.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.bubbleX
            y = prefs.bubbleY
        }
        val (sw, sh) = screenSize()
        val savedX = lp.x; val savedY = lp.y
        clampOnScreen(lp, w, h, snap = false)
        if (lp.x != savedX || lp.y != savedY) {
            log("Saved bubble position x=$savedX y=$savedY was off-screen (screen ${sw}x$sh); moved to x=${lp.x} y=${lp.y}")
            prefs.bubbleX = lp.x; prefs.bubbleY = lp.y
        }
        view.setOnTouchListener(BubbleTouch(lp))
        // Taps (and TalkBack double-taps, which never reach onTouch) arrive here.
        view.setOnClickListener {
            log("Bubble tap (state=${engine.state} draft=$draftSession hasDraft=$hasDraft processing=$processing)")
            hideMenu()
            when {
                // Voice note: the bubble is the Save button.
                noteSession -> endNote(save = true, why = "Bubble tap")
                processing -> toast("Still processing with AI…")
                // AI mode: the bubble is the Send button (stops listening first).
                draftSession && engine.state != DictationEngine.State.IDLE -> sendOrStop("Bubble tap")
                engine.state == DictationEngine.State.IDLE && hasDraft -> sendDraft("Bubble tap")
                else -> toggleDictation("Bubble tap")
            }
        }
        wm.addView(view, lp)
        log("Bubble overlay added at x=${lp.x} y=${lp.y} size=${w}x${h}px screen=${sw}x$sh")
        view.faceLeft = lp.x + w / 2 > sw / 2
        bubble = view
        params = lp
        renderBubble()
        updateWake()
    }

    private fun renderBubble() {
        val b = bubble ?: return
        b.mode = when {
            processing -> CharacterBubble.Mode.THINKING
            currentState == DictationEngine.State.RECORDING -> CharacterBubble.Mode.LISTENING
            currentState == DictationEngine.State.WORKING -> CharacterBubble.Mode.THINKING
            hasDraft -> CharacterBubble.Mode.LISTENING // draft waiting for Send: headphones stay off
            else -> CharacterBubble.Mode.VIBING
        }
        b.contentDescription = when {
            noteSession -> "Save the note"
            processing -> "Processing with AI"
            currentState == DictationEngine.State.IDLE && hasDraft -> "Send to AI"
            currentState == DictationEngine.State.IDLE -> "Start dictation"
            currentState == DictationEngine.State.RECORDING && draftSession -> "Stop and send to AI"
            currentState == DictationEngine.State.RECORDING -> "Stop dictation"
            else -> "Finishing dictation"
        }
    }

    private fun screenSize(): Pair<Int, Int> =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        }

    /**
     * Keeps the whole bubble on screen (it used to be draggable past the edge, where it was
     * mostly hidden and the system back-gesture zone swallowed taps). With [snap], it also
     * docks to the nearer side, a little away from the edge so taps aren't read as "back".
     */
    private fun clampOnScreen(lp: WindowManager.LayoutParams, w: Int, h: Int, snap: Boolean) {
        val (sw, sh) = screenSize()
        // No margin: the boy's own transparent sides keep him clear of the edge (and its back gesture).
        val minX = 0
        val maxX = (sw - w).coerceAtLeast(minX)
        val minY = dp(40)
        val maxY = (sh - h - dp(56)).coerceAtLeast(minY)
        lp.x = if (snap) { if (lp.x + w / 2 < sw / 2) minX else maxX } else lp.x.coerceIn(minX, maxX)
        lp.y = lp.y.coerceIn(minY, maxY)
        bubble?.faceLeft = lp.x + w / 2 > sw / 2
    }

    private inner class BubbleTouch(private val lp: WindowManager.LayoutParams) : View.OnTouchListener {
        // Generous threshold: a slightly shaky finger on a small floating button should still
        // count as a tap, not a drag (two taps were lost as tiny "drags" in v0.8.0).
        private val slop = ViewConfiguration.get(this@BubbleService).scaledTouchSlop * 2
        private var downTime = 0L
        private var startX = 0
        private var startY = 0
        private var downX = 0f
        private var downY = 0f
        private var dragging = false
        private var longPressed = false
        private val longPress = Runnable {
            if (!dragging) {
                longPressed = true
                showQuickMenu()
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x; startY = lp.y
                    downX = e.rawX; downY = e.rawY
                    bubble?.wake()
                    dragging = false; longPressed = false
                    downTime = e.eventTime
                    v.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        v.removeCallbacks(longPress)
                    }
                    if (dragging) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        wm.updateViewLayout(v, lp)
                        moveCard(); moveNoteCard(); moveBalloon()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    val moved = hypot(e.rawX - downX, e.rawY - downY)
                    val heldMs = e.eventTime - downTime
                    // A quick touch that barely moved is a tap, even if it crossed the drag threshold.
                    if (dragging && heldMs < 250 && moved < slop * 3) {
                        log("Short touch (${heldMs}ms, moved ${moved.toInt()}px) treated as a tap, not a drag")
                        lp.x = startX; lp.y = startY
                        wm.updateViewLayout(v, lp)
                        dragging = false
                    }
                    when {
                        dragging -> {
                            val rawX = lp.x; val rawY = lp.y
                            clampOnScreen(lp, v.width, v.height, snap = true)
                            wm.updateViewLayout(v, lp)
                            moveCard(); moveNoteCard(); moveBalloon()
                            prefs.bubbleX = lp.x; prefs.bubbleY = lp.y
                            log("Bubble dragged to x=$rawX y=$rawY -> docked at x=${lp.x} y=${lp.y} (${heldMs}ms)")
                        }
                        !longPressed -> {
                            log("Bubble touch: ${heldMs}ms, moved ${moved.toInt()}px -> click")
                            v.performClick()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    log("Bubble touch CANCELLED by the system (edge/back gesture?) at x=${lp.x} y=${lp.y}")
                }
            }
            return true
        }
    }

    private fun log(msg: String) = android.util.Log.i("Speaker.bubble", msg)

    private fun openApp() {
        log("Opening VoxType")
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---- Notification ----

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Dictation", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Keeps the dictation bubble available"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val toggle = PendingIntent.getService(
            this, 1, Intent(this, BubbleService::class.java).setAction(ACTION_TOGGLE), flags
        )
        val quit = PendingIntent.getService(
            this, 2, Intent(this, BubbleService::class.java).setAction(ACTION_QUIT), flags
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        if (noteSession) {
            val save = PendingIntent.getService(this, 4, Intent(this, BubbleService::class.java).setAction(ACTION_NOTE_SAVE), flags)
            val cancel = PendingIntent.getService(this, 5, Intent(this, BubbleService::class.java).setAction(ACTION_NOTE_CANCEL), flags)
            return Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("🗒 Taking a note…")
                .setContentText("Say “save it” when you're done, or “cancel the note”")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "💾 Save", save).build())
                .addAction(Notification.Action.Builder(null, "✕ Cancel", cancel).build())
                .build()
        }
        val note = PendingIntent.getService(this, 3, Intent(this, BubbleService::class.java).setAction(ACTION_NOTE), flags)
        val (text, action) = when (currentState) {
            DictationEngine.State.IDLE -> (if (wakeListening) "Say “${prefs.wakeName}” or tap the bubble"
                else "Ready. Tap the bubble or Dictate") to "🎤 Dictate"
            DictationEngine.State.RECORDING -> "Listening continuously. Tap Stop when done" to "⏹ Stop"
            DictationEngine.State.WORKING -> "Finishing last phrase…" to "…"
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("VoxType")
            .setContentText(when {
                processing -> "✨ Processing with AI… the text is typed when it's ready"
                draftSession && currentState == DictationEngine.State.RECORDING ->
                    "Listening (AI rewrite). Tap the bubble or ✨ Send when done"
                else -> text
            })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        val s = session
        if (s != null) {
            // Media-style notification bound to the session: this is what the island and the
            // media-controls panel pick up (same mechanism as YouTube / music apps).
            val icon = if (currentState == DictationEngine.State.IDLE) R.drawable.ic_mic else R.drawable.ic_stop
            builder
                .setLargeIcon(artwork())
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), action, toggle).build())
            if (currentState == DictationEngine.State.IDLE) {
                builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_copy), "🗒 Note", note).build())
            }
            builder
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_clear), "Quit", quit).build())
                .setStyle(Notification.MediaStyle().setMediaSession(s.sessionToken).setShowActionsInCompactView(0))
        } else {
            builder.addAction(Notification.Action.Builder(null, action, toggle).build())
            if (currentState == DictationEngine.State.IDLE) builder.addAction(Notification.Action.Builder(null, "🗒 Note", note).build())
            builder.addAction(Notification.Action.Builder(null, "Quit", quit).build())
        }
        return builder.build()
    }

    private var lastToast = ""
    private var lastToastAt = 0L

    /** Skips repeats of the same message within 5 s so errors don't stack up for minutes. */
    /** [logAs]: what goes in the log instead of [msg] when the message shows the user's own words. */
    private fun toast(msg: String, logAs: String = msg) {
        val now = System.currentTimeMillis()
        if (msg == lastToast && now - lastToastAt < 5000) return
        lastToast = msg
        lastToastAt = now
        log("Toast: $logAs")
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
