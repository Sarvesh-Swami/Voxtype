package app.speaker.dictate

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Voice commands: "Hey Spidey, set an alarm for 6:30, go ahead". The wake-word session collects the words; when a
 * phrase ends with "go ahead", the text before it is a command. [understand] turns it into a [VoiceAction] (phone rules
 * first, then the user's AI provider for anything they don't cover); [run] carries it out with standard Android
 * intents, so it works with whatever apps are installed and never automates another app's screen.
 */
sealed class VoiceAction {
    data class Alarm(val hour: Int, val minute: Int, val label: String = "") : VoiceAction()
    data class Timer(val seconds: Int, val label: String = "") : VoiceAction()
    data class OpenApp(val app: String) : VoiceAction()
    data class Search(val query: String) : VoiceAction()
    data class Navigate(val place: String) : VoiceAction()
    data class Media(val command: String) : VoiceAction() // play, pause, next, previous
    data class Flashlight(val on: Boolean) : VoiceAction()
    data class SettingsPanel(val panel: String) : VoiceAction() // wifi, bluetooth, internet, volume
    data class Unknown(val why: String) : VoiceAction()
}

/** "go ahead" at the END of a finished phrase runs the command said before it. */
object CommandWords {
    private val goAhead = Regex(
        "(?i)(?:^|[\\s,.;:!?-])(?:(?:ok(?:ay)?|and|so|now|please|alright)[\\s,]+)?go\\s+ahead(?:\\s+(?:now|please))?[\\s.!?,]*$"
    )

    /** The words before a final "go ahead" (maybe empty), or null if [phrase] doesn't end with it. */
    fun beforeGoAhead(phrase: String): String? =
        goAhead.find(phrase)?.let { phrase.substring(0, it.range.first).trim().trimEnd(',', ';', ':', '-').trim() }
}

object VoiceCommands {
    private const val TAG = "Speaker.commands"
    private val main = Handler(Looper.getMainLooper())

    /** The outcome shown in the balloon and a toast. */
    data class Outcome(val ok: Boolean, val message: String)

    // ---------------- understanding ----------------

    /**
     * Works out what [text] asks for, off the main thread, then calls [done] on the main thread. Phone rules first
     * (offline, instant); if none fits and an AI provider is set up, the AI turns the words into an action.
     */
    fun understand(ctx: Context, text: String, done: (VoiceAction, String) -> Unit) {
        val app = ctx.applicationContext
        Thread({
            val local = runCatching { rules(text) }.getOrNull()
            val (action, how) = when {
                local != null -> local to "phone rules"
                !aiAvailable(Prefs(app)) -> VoiceAction.Unknown("I didn't understand that. Set up an AI provider in VoxType " +
                    "for free-form commands") to "no rule, no AI"
                else -> try {
                    parseAi(Transcriber(Prefs(app)).command(text, nowForAi())) to "AI"
                } catch (e: Exception) {
                    Log.w(TAG, "AI command parse failed: ${e.javaClass.simpleName}: ${e.message}")
                    VoiceAction.Unknown("I couldn't reach the AI to understand that (${e.javaClass.simpleName})") to "AI failed"
                }
            }
            Log.i(TAG, "Command ${spoken(text)} -> $action ($how)")
            main.post { done(action, how) }
        }, "voice-command").start()
    }

    private fun aiAvailable(prefs: Prefs): Boolean {
        val llm = LlmProvider.from(prefs.llmProvider)
        return prefs.apiKey(llm.vendor).isNotBlank() && prefs.llmModel(llm).isNotBlank()
    }

    private fun nowForAi(): String {
        val c = Calendar.getInstance()
        return String.format(Locale.US, "%1\$tA %1\$tY-%1\$tm-%1\$td %1\$tH:%1\$tM", c)
    }

    private val NUMBERS = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20,
        "thirty" to 30, "forty" to 40, "forty-five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90,
    )

    private fun number(w: String): Int? = w.toIntOrNull() ?: NUMBERS[w.lowercase()]

    /** Offline understanding of the common phrasings. Null = not covered (the AI gets a go). */
    fun rules(raw: String): VoiceAction? {
        val t = raw.lowercase(Locale.US).trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
            .removePrefix("please ").removePrefix("can you ").removePrefix("could you ")

        // Alarm: "set an alarm for 6:30 am", "wake me up at 7", "alarm at 6 30 pm"
        Regex("^(?:(?:set|create|make|put)\\s+(?:an?\\s+|my\\s+)?alarm|alarm|wake me(?: up)?)\\s+(?:for|at|to)?\\s*" +
            "(\\d{1,2})(?:[:. ]?(\\d{2}))?\\s*(a\\.?\\s?m\\.?|p\\.?\\s?m\\.?)?(?:\\s+(?:tomorrow|today))?$").find(t)?.let { m ->
            var hour = m.groupValues[1].toInt()
            var minute = m.groupValues[2].ifEmpty { "0" }.toInt()
            // "630" with no separator: the recognizer sometimes writes times that way.
            if (m.groupValues[2].isEmpty() && hour > 23 && m.groupValues[1].length >= 3) {
                minute = hour % 100; hour /= 100
            }
            val ampm = m.groupValues[3].replace(Regex("[^ap]"), "")
            if (hour > 23 || minute > 59) return null
            hour = when {
                ampm == "p" && hour < 12 -> hour + 12
                ampm == "a" && hour == 12 -> 0
                ampm.isEmpty() && hour in 1..11 -> nextOccurrence(hour, minute)
                else -> hour
            }
            return VoiceAction.Alarm(hour, minute)
        }

        // Timer: "set a timer for 10 minutes", "timer 1 hour 30 minutes", "start a 5 minute timer"
        if (Regex("\\btimer\\b").containsMatchIn(t)) {
            fun unit(u: String) = when (u.first()) { 'h' -> 3600; 'm' -> 60; else -> 1 }
            val units = "(hours?|hrs?|minutes?|mins?|seconds?|secs?)"
            var seconds = 0
            // "10 minutes", "1 hour 30 minutes", "five minute"
            Regex("(\\d+|[a-z-]+)\\s*$units\\b").findAll(t).forEach { m ->
                val n = number(m.groupValues[1]) ?: return@forEach
                seconds += n * unit(m.groupValues[2])
            }
            // "one and a half hours" (the number isn't next to its unit, so it wasn't counted above)
            Regex("(\\d+|[a-z-]+)\\s+and\\s+a\\s+half\\s+$units\\b").findAll(t).forEach { m ->
                val n = number(m.groupValues[1]) ?: return@forEach
                seconds += n * unit(m.groupValues[2]) + unit(m.groupValues[2]) / 2
            }
            // "an hour and a half", "10 minutes and a half"
            Regex("$units\\s+and\\s+a\\s+half\\b").findAll(t).forEach { m -> seconds += unit(m.groupValues[1]) / 2 }
            if (seconds in 1..(24 * 3600)) return VoiceAction.Timer(seconds)
            return null
        }

        // Flashlight: "turn on the flashlight", "torch off"
        Regex("^(?:turn|switch|put)\\s+(on|off)\\s+(?:the\\s+)?(?:flash\\s?light|torch)$|" +
            "^(?:turn|switch|put)\\s+(?:the\\s+)?(?:flash\\s?light|torch)\\s+(on|off)$|^(?:flash\\s?light|torch)\\s+(on|off)$").find(t)?.let { m ->
            return VoiceAction.Flashlight((m.groupValues[1] + m.groupValues[2] + m.groupValues[3]) == "on")
        }

        // Music: "pause the music", "play", "next song", "previous track", "skip this song"
        when {
            Regex("^(?:pause|stop)(?:\\s+(?:the\\s+)?(?:music|song|video|playback|audio))?$").matches(t) -> return VoiceAction.Media("pause")
            Regex("^(?:play|resume|continue)(?:\\s+(?:the\\s+)?(?:music|song|video|playback))?$").matches(t) -> return VoiceAction.Media("play")
            Regex("^(?:next|skip)(?:\\s+(?:this\\s+)?(?:song|track|video))?$").matches(t) -> return VoiceAction.Media("next")
            Regex("^(?:previous|last|go back to the previous)(?:\\s+(?:song|track|video))?$").matches(t) -> return VoiceAction.Media("previous")
        }

        // Quick settings panels: "turn on wifi", "open bluetooth", "volume settings"
        Regex("^(?:turn|switch)\\s+(?:on|off)\\s+(?:the\\s+)?(wi-?fi|wifi|bluetooth|mobile data|internet)$|" +
            "^(?:open|show)\\s+(?:the\\s+)?(wi-?fi|wifi|bluetooth|mobile data|internet|volume)(?:\\s+settings)?$|" +
            "^(wi-?fi|wifi|bluetooth|volume)\\s+settings$").find(t)?.let { m ->
            val what = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            return VoiceAction.SettingsPanel(when {
                what.startsWith("wi") -> "wifi"
                what == "bluetooth" -> "bluetooth"
                what == "volume" -> "volume"
                else -> "internet"
            })
        }

        // Navigation: "navigate to the office", "take me to MG Road", "directions to the airport"
        Regex("^(?:navigate|drive|take me|get me|directions|show me the way)\\s+(?:to\\s+)?(?:the\\s+)?(.+)$").find(t)?.let {
            return VoiceAction.Navigate(it.groupValues[1])
        }

        // Search: "search for pizza near me", "google the weather", "look up flights to Delhi"
        Regex("^(?:search(?:\\s+(?:for|google for))?|google|look up)\\s+(.+)$").find(t)?.let {
            return VoiceAction.Search(it.groupValues[1])
        }

        // Open an app: "open YouTube", "launch Spotify", "start the camera"
        Regex("^(?:open|launch|start)\\s+(?:the\\s+)?(?:app\\s+)?(.+?)(?:\\s+app)?$").find(t)?.let {
            return VoiceAction.OpenApp(it.groupValues[1])
        }
        return null
    }

    /** 1-11 o'clock without am/pm: whichever comes first from now (6:30 at 23:00 = 06:30, at 15:00 = 18:30). */
    private fun nextOccurrence(hour12: Int, minute: Int): Int {
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val am = hour12 * 60 + minute
        val pm = am + 12 * 60
        fun ahead(m: Int) = (m - nowMin + 24 * 60) % (24 * 60)
        return if (ahead(am) <= ahead(pm)) hour12 else hour12 + 12
    }

    /** The AI's JSON reply -> an action. */
    fun parseAi(reply: String): VoiceAction {
        val json = reply.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            .let { s -> s.substring(s.indexOf('{').coerceAtLeast(0), (s.lastIndexOf('}') + 1).coerceAtLeast(0)) }
        val j = runCatching { JSONObject(json) }.getOrElse { return VoiceAction.Unknown("I didn't understand that") }
        fun str(k: String) = j.optString(k).takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        return when (str("action")) {
            "alarm" -> {
                val h = j.optInt("hour", -1); val m = j.optInt("minute", 0)
                if (h in 0..23 && m in 0..59) VoiceAction.Alarm(h, m, str("label")) else VoiceAction.Unknown("I didn't get the alarm time")
            }
            "timer" -> j.optInt("seconds", 0).let {
                if (it in 1..(24 * 3600)) VoiceAction.Timer(it, str("label")) else VoiceAction.Unknown("I didn't get how long the timer is")
            }
            "open_app" -> str("app").let { if (it.isEmpty()) VoiceAction.Unknown("Which app?") else VoiceAction.OpenApp(it) }
            "search" -> str("query").let { if (it.isEmpty()) VoiceAction.Unknown("Search for what?") else VoiceAction.Search(it) }
            "navigate" -> str("place").let { if (it.isEmpty()) VoiceAction.Unknown("Where to?") else VoiceAction.Navigate(it) }
            "media" -> str("command").let {
                if (it in setOf("play", "pause", "next", "previous")) VoiceAction.Media(it) else VoiceAction.Unknown("I didn't get that music command")
            }
            "flashlight" -> VoiceAction.Flashlight(j.optBoolean("on", true))
            "settings" -> str("panel").let {
                if (it in setOf("wifi", "bluetooth", "internet", "volume")) VoiceAction.SettingsPanel(it) else VoiceAction.Unknown("I can't open that setting")
            }
            else -> VoiceAction.Unknown(str("reason").ifEmpty { "I can't do that yet" })
        }
    }

    /** What the AI is told. Kept here, next to the actions it describes. */
    val AI_INSTRUCTIONS = """
        You turn a spoken command for a phone into ONE action, as JSON. The user message is the command (speech
        recognition, may have small mistakes). Reply with a single JSON object and nothing else.
        Actions:
        {"action":"alarm","hour":0-23,"minute":0-59,"label":""}   (pick am/pm from context; no context: the next occurrence)
        {"action":"timer","seconds":N,"label":""}
        {"action":"open_app","app":"<app name>"}
        {"action":"search","query":"<what to search the web for>"}
        {"action":"navigate","place":"<destination>"}
        {"action":"media","command":"play|pause|next|previous"}
        {"action":"flashlight","on":true|false}
        {"action":"settings","panel":"wifi|bluetooth|internet|volume"}   (apps can't switch these; this opens the panel)
        {"action":"unknown","reason":"<short reason, e.g. I can't send emails yet>"}
        Never invent an action that isn't listed. If it isn't clearly one of these, use "unknown".
    """.trimIndent()

    // ---------------- doing ----------------

    /** Carries out [action] (main thread). */
    fun run(ctx: Context, action: VoiceAction): Outcome = try {
        when (action) {
            is VoiceAction.Alarm -> {
                start(ctx, Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, action.hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, action.minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .apply { if (action.label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, action.label) })
                Outcome(true, "⏰ Alarm set for ${clock(action.hour, action.minute)}")
            }
            is VoiceAction.Timer -> {
                start(ctx, Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, action.seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .apply { if (action.label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, action.label) })
                Outcome(true, "⏱ Timer: ${duration(action.seconds)}")
            }
            is VoiceAction.OpenApp -> {
                val found = AppFinder.find(ctx, action.app)
                if (found == null) Outcome(false, "I couldn't find an app called “${action.app}”")
                else {
                    val launch = ctx.packageManager.getLaunchIntentForPackage(found.first)
                        ?: return Outcome(false, "“${found.second}” can't be opened")
                    start(ctx, launch)
                    Outcome(true, "Opening ${found.second}")
                }
            }
            is VoiceAction.Search -> {
                val web = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, action.query)
                if (!tryStart(ctx, web)) start(ctx, Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/search?q=" + Uri.encode(action.query))))
                Outcome(true, "🔎 Searching: ${action.query}")
            }
            is VoiceAction.Navigate -> {
                val maps = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(action.place)))
                    .setPackage("com.google.android.apps.maps")
                if (!tryStart(ctx, maps)) start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(action.place))))
                Outcome(true, "🧭 Directions to ${action.place}")
            }
            is VoiceAction.Media -> {
                val code = when (action.command) {
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                }
                val audio = ctx.getSystemService(AudioManager::class.java)
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                Outcome(true, when (action.command) { "pause" -> "⏸ Paused"; "play" -> "▶ Playing"; "next" -> "⏭ Next"; else -> "⏮ Previous" })
            }
            is VoiceAction.Flashlight -> {
                val cm = ctx.getSystemService(CameraManager::class.java)
                val id = cm.cameraIdList.firstOrNull {
                    cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return Outcome(false, "This phone has no flashlight")
                cm.setTorchMode(id, action.on)
                Outcome(true, if (action.on) "🔦 Flashlight on" else "🔦 Flashlight off")
            }
            is VoiceAction.SettingsPanel -> {
                val intent = when (action.panel) {
                    "wifi" -> if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)
                    "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    "volume" -> if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_VOLUME) else Intent(Settings.ACTION_SOUND_SETTINGS)
                    else -> if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIRELESS_SETTINGS)
                }
                start(ctx, intent)
                Outcome(true, "Opening ${action.panel} settings")
            }
            is VoiceAction.Unknown -> Outcome(false, action.why)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Command failed: $action", e)
        Outcome(false, "That didn't work (${e.javaClass.simpleName})")
    }

    /** A short preview for the balloon while waiting for "go ahead" (rules only, no AI). */
    fun preview(action: VoiceAction): String? = when (action) {
        is VoiceAction.Alarm -> "⏰ Alarm ${clock(action.hour, action.minute)}"
        is VoiceAction.Timer -> "⏱ Timer ${duration(action.seconds)}"
        is VoiceAction.OpenApp -> "Open ${action.app}"
        is VoiceAction.Search -> "🔎 ${action.query.take(24)}"
        is VoiceAction.Navigate -> "🧭 ${action.place.take(24)}"
        is VoiceAction.Media -> "🎵 ${action.command}"
        is VoiceAction.Flashlight -> "🔦 ${if (action.on) "on" else "off"}"
        is VoiceAction.SettingsPanel -> action.panel
        is VoiceAction.Unknown -> null
    }

    private fun start(ctx: Context, intent: Intent) {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun tryStart(ctx: Context, intent: Intent): Boolean =
        try { start(ctx, intent); true } catch (_: ActivityNotFoundException) { false }

    private fun clock(h: Int, m: Int): String {
        val h12 = if (h % 12 == 0) 12 else h % 12
        return String.format(Locale.US, "%d:%02d %s", h12, m, if (h < 12) "AM" else "PM")
    }

    private fun duration(s: Int): String = buildList {
        if (s >= 3600) add("${s / 3600} h")
        if (s % 3600 >= 60) add("${s % 3600 / 60} min")
        if (s % 60 > 0) add("${s % 60} s")
    }.joinToString(" ")
}

/** Finds an installed app by the name the user said ("YouTube", "whats app", "camera"). */
object AppFinder {
    fun find(ctx: Context, said: String): Pair<String, String>? {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0).map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != ctx.packageName }.distinctBy { it.first }
        fun norm(s: String) = s.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
        val want = norm(said)
        if (want.isEmpty()) return null
        return apps.firstOrNull { norm(it.second) == want }
            ?: apps.firstOrNull { norm(it.second).startsWith(want) }
            ?: apps.filter { norm(it.second).contains(want) }.minByOrNull { it.second.length }
            ?: apps.firstOrNull { want.length >= 5 && norm(it.second).length >= 4 && want.contains(norm(it.second)) }
    }
}
