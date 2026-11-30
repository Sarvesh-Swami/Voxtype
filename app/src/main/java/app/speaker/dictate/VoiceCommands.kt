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
    /** Opens the dialer with the number; the user taps Call. */
    data class Call(val contact: String) : VoiceAction()
    /** Opens the WhatsApp chat with the message typed in; the user taps Send. */
    data class WhatsApp(val contact: String, val message: String) : VoiceAction()
    /**
     * Replies to a recent message notification from [contact] (null = the latest one) through its reply box, with no
     * tap. No such notification: falls back to opening WhatsApp with the reply typed in.
     */
    data class Reply(val contact: String?, val message: String) : VoiceAction()
    /** WhatsApp auto-reply while busy ([AutoReply]); [minutes] null = until "I'm back" (at most 12 h). */
    data class AutoReplyOn(val reason: String, val minutes: Int?) : VoiceAction()
    data object AutoReplyOff : VoiceAction()
    /** Roast mode on/off, and who is on the roast list (see [AutoReply]). */
    data class RoastMode(val on: Boolean) : VoiceAction()
    data class RoastListAdd(val names: List<String>) : VoiceAction()
    data class RoastListRemove(val names: List<String>) : VoiceAction()
    data object RoastListClear : VoiceAction()
    data object RoastListShow : VoiceAction()
    /** Opens the calendar app with the event filled in; the user taps Save. [start] = epoch millis. */
    data class CalendarEvent(val title: String, val start: Long, val minutes: Int = 60, val allDay: Boolean = false) : VoiceAction()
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
        // Roast mode: "roast mode on", "turn off roast mode", "add Rahul and Anshu to the roast list"
        Regex("^(?:turn\\s+(on|off)\\s+(?:the\\s+)?roast\\s+mode|(?:switch|put)\\s+(on|off)\\s+(?:the\\s+)?roast\\s+mode|roast\\s+mode\\s+(on|off))$").find(t)?.let { m ->
            return VoiceAction.RoastMode((m.groupValues[1] + m.groupValues[2] + m.groupValues[3]) == "on")
        }
        Regex("^(?:add|put)\\s+(.+?)\\s+(?:to|on|in)\\s+(?:the\\s+|my\\s+)?roast\\s?list$").find(t)?.let {
            return VoiceAction.RoastListAdd(names(it.groupValues[1]))
        }
        Regex("^(?:remove|take|delete)\\s+(.+?)\\s+(?:from|off)\\s+(?:the\\s+|my\\s+)?roast\\s?list$").find(t)?.let {
            return VoiceAction.RoastListRemove(names(it.groupValues[1]))
        }
        if (Regex("^(?:clear|empty|reset)\\s+(?:the\\s+|my\\s+)?roast\\s?list$").matches(t)) return VoiceAction.RoastListClear
        if (Regex("^(?:who(?:'s| is)\\s+on|show(?:\\s+me)?|read)\\s+(?:the\\s+|my\\s+)?roast\\s?list$").matches(t)) return VoiceAction.RoastListShow

        // Auto-reply off: "stop auto reply", "I'm back"
        if (Regex("^(?:(?:stop|turn off|switch off|end|cancel|disable)\\s+(?:the\\s+|my\\s+)?auto[- ]?repl(?:y|ies)|i'?m back|i am back|i'?m free now|i am free now)$").matches(t)) {
            return VoiceAction.AutoReplyOff
        }
        // Auto-reply on: "I'm studying for the next 2 hours, auto reply", "I'm busy in a meeting until 5 pm, turn on auto reply"
        if (Regex("\\bauto[- ]?repl(?:y|ies)\\b").containsMatchIn(t) || Regex("^(?:i'?m|i am) busy\\b").containsMatchIn(t)) {
            autoReplyRule(t)?.let { return it }
        }

        if (Regex("\\btimer\\b").containsMatchIn(t)) {
            val seconds = durationSeconds(t)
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

        // Reply: "reply to Rahul saying I'll call you later", "reply to Mom: on my way", "reply saying ok"
        // (Not "that": "reply to Rahul I think that works" has no clear end to the name; the AI decides those.)
        Regex("^(?:reply|respond|answer)\\s+(?:to\\s+)?(.+?)\\s*(?:,|:|\\bsaying\\b)\\s*(.+)$").find(t)
            ?.takeIf { !it.groupValues[1].startsWith("saying") && isName(it.groupValues[1]) }
            ?.let { return VoiceAction.Reply(it.groupValues[1].trim(), messageOf(raw, it.groupValues[2])) }
        Regex("^(?:reply|respond)\\s*(?:,|:|\\bsaying\\b|\\bwith\\b)\\s*(.+)$").find(t)
            ?.let { return VoiceAction.Reply(null, messageOf(raw, it.groupValues[1])) }

        // Calendar: "add a meeting with Rahul tomorrow at 3", "schedule a dentist appointment on Friday at 10:30 am"
        calendarRule(t)?.let { return it }

        // WhatsApp: "send a WhatsApp to Mom saying I'm on my way", "tell Rahul on WhatsApp that I'm late",
        // "WhatsApp Mom I'll be late", "message Priya on WhatsApp saying hi"
        val wa = "(?:whats\\s?app|whatsapp)"
        Regex("^(?:send\\s+)?(?:an?\\s+)?$wa(?:\\s+message)?\\s+to\\s+(.+?)\\s*(?:,|:|\\bsaying\\b|\\bthat says\\b|\\bthat\\b)\\s*(.+)$").find(t)
            ?.takeIf { isName(it.groupValues[1]) }?.let { return VoiceAction.WhatsApp(it.groupValues[1].trim(), messageOf(raw, it.groupValues[2])) }
        Regex("^(?:tell|message|text|send|ask)\\s+(.+?)\\s+(?:on|via|through|in)\\s+$wa\\s*(?:,|:|\\bsaying\\b|\\bthat\\b)?\\s*(.+)$").find(t)
            ?.takeIf { isName(it.groupValues[1]) }?.let { return VoiceAction.WhatsApp(it.groupValues[1].trim(), messageOf(raw, it.groupValues[2])) }
        Regex("^$wa\\s+(.+?)\\s*(?:,|:|\\bsaying\\b|\\bthat\\b)\\s*(.+)$").find(t)
            ?.takeIf { isName(it.groupValues[1]) }?.let { return VoiceAction.WhatsApp(it.groupValues[1].trim(), messageOf(raw, it.groupValues[2])) }

        // Call: "call Mom", "phone Rahul", "dial 98765 43210"
        Regex("^(?:call|phone|ring|dial)\\s+(.+?)(?:\\s+(?:now|please|on (?:his|her|their|the) (?:mobile|phone|cell)))?$").find(t)
            ?.let { return VoiceAction.Call(it.groupValues[1].trim()) }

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

    /** "10 minutes", "1 hour 30 minutes", "an hour and a half", "one and a half hours" -> seconds (0 = none). */
    fun durationSeconds(t: String): Int {
        fun unit(u: String) = when (u.first()) { 'h' -> 3600; 'm' -> 60; else -> 1 }
        val units = "(hours?|hrs?|minutes?|mins?|seconds?|secs?)"
        var seconds = 0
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
        return seconds
    }

    /** Minutes from now until "until 5 pm" / "till 6:30" in [t] (the next such time), or null if none. */
    private fun minutesUntil(t: String): Int? {
        val m = Regex("\\b(?:until|till|til)\\s+(\\d{1,2})(?:[:. ](\\d{2}))?\\s*(a\\.?\\s?m\\.?|p\\.?\\s?m\\.?)?").find(t) ?: return null
        var hour = m.groupValues[1].toInt()
        val minute = m.groupValues[2].ifEmpty { "0" }.toInt()
        val ampm = m.groupValues[3].replace(Regex("[^ap]"), "")
        if (hour > 23 || minute > 59) return null
        hour = when {
            ampm == "p" && hour < 12 -> hour + 12
            ampm == "a" && hour == 12 -> 0
            ampm.isEmpty() && hour in 1..11 -> nextOccurrence(hour, minute)
            else -> hour
        }
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return ((hour * 60 + minute - nowMin) + 24 * 60) % (24 * 60)
    }

    /** "I'm <reason> [for <duration> | until <time>] [, turn on] auto reply" -> on, with the reason in the user's words. */
    private fun autoReplyRule(t: String): VoiceAction? {
        val core = t.replace(Regex("[,.]?\\s*(?:so\\s+|and\\s+)?(?:please\\s+)?(?:turn on|switch on|set|start|enable|put on|activate|send)?\\s*(?:an?\\s+|the\\s+)?auto[- ]?repl(?:y|ies)(?:\\s+(?:on|mode))?"), " ")
            .replace(Regex("\\s+"), " ").trim().trimEnd(',', '.')
        val seconds = durationSeconds(core)
        val minutes = if (seconds >= 60) seconds / 60 else minutesUntil(core)?.takeIf { it > 0 }
        val reason = Regex("^(?:i'?m|i am|i will be|i'll be|im)\\s+(?:busy\\s+)?(.+?)(?=\\s+(?:for|until|till|til)\\b|$)").find(core)
            ?.groupValues?.get(1)?.trim()?.trimEnd(',', '.')?.removePrefix("busy")?.trim().orEmpty()
        return VoiceAction.AutoReplyOn(reason, minutes)
    }

    /** "Rahul and Anshu", "Rahul, Anshu and Priya" -> names, each with capitals. */
    fun names(said: String): List<String> = said.split(Regex("\\s*(?:,|\\band\\b|&)\\s*"))
        .map { n -> n.trim().split(Regex("\\s+")).joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } } }
        .filter { it.isNotBlank() }

    /** Who a message is for: a name of at most 3 words ("Mom", "Rahul Sharma"). Longer = the split was a guess. */
    private fun isName(s: String) = s.trim().split(Regex("\\s+")).size in 1..3

    private val WEEKDAYS = listOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")

    /**
     * "add/create/schedule/put/book [a] <what> [with <who>] [today|tomorrow|on <weekday>] at <time>" (any order of day
     * and time). Needs a time; without one, or with anything fancier, the AI works it out.
     */
    private fun calendarRule(t: String): VoiceAction? {
        val head = Regex("^(?:add|create|schedule|put|book|set up|make)\\s+(?:a\\s+|an\\s+|my\\s+)?" +
            "(.+?)\\s+(?=(?:with|today|tomorrow|on|this|next|at)\\b)").find(t) ?: return null
        val what = head.groupValues[1].trim()
        if (!Regex("\\b(?:meeting|event|appointment|call|lunch|dinner|breakfast|interview|class|session|party|visit|reminder)$").containsMatchIn(what)) return null
        val rest = t.substring(head.range.last + 1)
        val time = Regex("\\bat\\s+(\\d{1,2})(?:[:. ](\\d{2}))?\\s*(a\\.?\\s?m\\.?|p\\.?\\s?m\\.?)?").find(rest) ?: return null
        var hour = time.groupValues[1].toInt()
        val minute = time.groupValues[2].ifEmpty { "0" }.toInt()
        val ampm = time.groupValues[3].replace(Regex("[^ap]"), "")
        if (hour > 23 || minute > 59) return null
        hour = when {
            ampm == "p" && hour < 12 -> hour + 12
            ampm == "a" && hour == 12 -> 0
            ampm.isEmpty() && hour in 1..7 -> hour + 12 // "at 3" for a meeting is the afternoon
            else -> hour
        }
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val day = Regex("\\b(today|tomorrow|(?:on\\s+|this\\s+|next\\s+)?(sunday|monday|tuesday|wednesday|thursday|friday|saturday))\\b").find(rest)
        when {
            day == null || day.groupValues[1] == "today" -> Unit
            day.groupValues[1] == "tomorrow" -> cal.add(Calendar.DAY_OF_YEAR, 1)
            else -> {
                val want = WEEKDAYS.indexOf(day.groupValues[2]) + 1 // Calendar.SUNDAY = 1
                var ahead = (want - cal.get(Calendar.DAY_OF_WEEK) + 7) % 7
                if (ahead == 0) ahead = 7 // "on Monday" said on a Monday = next week
                if (day.groupValues[1].startsWith("next") && ahead < 7) ahead += 7
                cal.add(Calendar.DAY_OF_YEAR, ahead)
            }
        }
        val with = Regex("\\bwith\\s+(.+?)(?=\\s+(?:today|tomorrow|on|this|next|at)\\b|$)").find(rest)?.groupValues?.get(1)
        val title = (what.replaceFirstChar { it.uppercase() } + (with?.let { " with " + it.split(" ").joinToString(" ") { w -> if (w == "and") w else w.replaceFirstChar { c -> c.uppercase() } } } ?: ""))
        return VoiceAction.CalendarEvent(title, cal.timeInMillis)
    }

    /**
     * The message as the user said it (original capitals), found in [raw] from where the lowercase [lowerMessage]
     * starts. Falls back to the lowercase text with a capital first letter.
     */
    private fun messageOf(raw: String, lowerMessage: String): String {
        val m = lowerMessage.trim()
        val i = raw.lowercase(Locale.US).lastIndexOf(m)
        val text = if (i >= 0) raw.substring(i, i + m.length) else m
        return text.trim().replaceFirstChar { it.uppercase() }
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
            "auto_reply" -> VoiceAction.AutoReplyOn(str("reason"), j.optInt("minutes", 0).takeIf { it > 0 })
            "auto_reply_off" -> VoiceAction.AutoReplyOff
            "roast_mode" -> VoiceAction.RoastMode(j.optBoolean("on", true))
            "roast_list_add", "roast_list_remove" -> {
                val arr = j.optJSONArray("names")
                val list = (0 until (arr?.length() ?: 0)).mapNotNull { i -> arr?.optString(i)?.trim()?.takeIf { it.isNotEmpty() && it != "null" } }
                when {
                    list.isEmpty() -> VoiceAction.Unknown("Who should I add to the roast list?")
                    str("action") == "roast_list_add" -> VoiceAction.RoastListAdd(list)
                    else -> VoiceAction.RoastListRemove(list)
                }
            }
            "roast_list_clear" -> VoiceAction.RoastListClear
            "roast_list_show" -> VoiceAction.RoastListShow
            "reply" -> str("message").let {
                if (it.isEmpty()) VoiceAction.Unknown("What should the reply say?") else VoiceAction.Reply(str("contact").ifEmpty { null }, it)
            }
            "calendar" -> {
                val start = runCatching {
                    java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).parse(str("start"))?.time
                }.getOrNull()
                val allDay = j.optBoolean("all_day", false)
                val minutes = j.optInt("minutes", 60).coerceIn(5, 24 * 60)
                when {
                    str("title").isEmpty() -> VoiceAction.Unknown("What should the event be called?")
                    start == null -> VoiceAction.Unknown("I didn't get when the event is")
                    else -> VoiceAction.CalendarEvent(str("title"), start, minutes, allDay)
                }
            }
            "call" -> str("contact").let { if (it.isEmpty()) VoiceAction.Unknown("Who should I call?") else VoiceAction.Call(it) }
            "whatsapp" -> {
                val who = str("contact"); val msg = str("message")
                when {
                    who.isEmpty() -> VoiceAction.Unknown("Who should get the WhatsApp message?")
                    msg.isEmpty() -> VoiceAction.Unknown("What should the WhatsApp message say?")
                    else -> VoiceAction.WhatsApp(who, msg)
                }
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
        {"action":"calendar","title":"<short event title>","start":"YYYY-MM-DDTHH:MM","minutes":60,"all_day":false}
            (resolve "tomorrow", "next Friday", "in 2 hours" from the current date and time given below)
        {"action":"auto_reply","reason":"<what the user is busy with, as they'd say it after I'm busy: studying, in a meeting, driving>","minutes":N}
            (WhatsApp auto-reply while busy; "minutes": how long, 0 = until they say they're back; resolve "until 6 pm" from the time below)
        {"action":"auto_reply_off"}   ("I'm back", "stop auto reply")
        {"action":"roast_mode","on":true|false}
        {"action":"roast_list_add","names":["Rahul","Anshu"]}   {"action":"roast_list_remove","names":["Rahul"]}
        {"action":"roast_list_clear"}   {"action":"roast_list_show"}
        {"action":"reply","contact":"<who to reply to, or empty for the latest message>","message":"<the reply>"}
            (use "reply" when the user says reply/respond/answer; "whatsapp" for a new message)
        {"action":"call","contact":"<contact name as said, or a phone number>"}
        {"action":"whatsapp","contact":"<contact name as said, or a phone number>","message":"<the message, written as the user would send it>"}
        {"action":"unknown","reason":"<short reason, e.g. I can't send emails yet>"}
        Never invent an action that isn't listed. If it isn't clearly one of these, use "unknown".
    """.trimIndent()

    // ---------------- doing ----------------

    /** Carries out [action] (main thread). */
    fun run(ctx: Context, action: VoiceAction): Outcome = runCatching { runAction(ctx, action) }.getOrElse { e ->
        Log.w(TAG, "Command failed: $action", e)
        Outcome(false, "That didn't work (${e.javaClass.simpleName})")
    }

    private fun runAction(ctx: Context, action: VoiceAction): Outcome {
        return when (action) {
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
            is VoiceAction.AutoReplyOn -> {
                if (!ReplyListener.allowed(ctx)) return Outcome(false, "Allow replying to messages in VoxType (Wake word card) first")
                AutoReply.start(ctx, action.reason, action.minutes)
                Outcome(true, "🤖 Auto-reply on ${AutoReply.untilText(ctx)}")
            }
            is VoiceAction.AutoReplyOff -> {
                val names = AutoReply.stop(ctx, "voice command")
                when {
                    names == null -> Outcome(true, "Auto-reply wasn't on")
                    names.isEmpty() -> Outcome(true, "🤖 Auto-reply off. No one messaged you")
                    else -> Outcome(true, "🤖 Auto-reply off. ${names.size} messaged you: ${names.joinToString(", ")}")
                }
            }
            is VoiceAction.RoastMode -> {
                val p = Prefs(ctx)
                p.roastMode = action.on
                when {
                    !action.on -> Outcome(true, "🔥 Roast mode off. Everyone gets the polite reply")
                    p.roastList.isEmpty() -> Outcome(true, "🔥 Roast mode on. Add people: “add Rahul to the roast list”")
                    else -> Outcome(true, "🔥 Roast mode on for ${p.roastList.joinToString(", ")} (while auto-reply is on)")
                }
            }
            is VoiceAction.RoastListAdd -> {
                val p = Prefs(ctx)
                val now = p.roastList
                val added = action.names.filter { n -> now.none { it.equals(n, ignoreCase = true) } }
                p.roastList = now + added
                Outcome(true, "🔥 Roast list: ${p.roastList.joinToString(", ")}" + if (!p.roastMode) " (say “roast mode on”)" else "")
            }
            is VoiceAction.RoastListRemove -> {
                val p = Prefs(ctx)
                p.roastList = p.roastList.filter { n -> action.names.none { it.equals(n, ignoreCase = true) } }
                Outcome(true, if (p.roastList.isEmpty()) "🔥 Roast list is empty" else "🔥 Roast list: ${p.roastList.joinToString(", ")}")
            }
            VoiceAction.RoastListClear -> { Prefs(ctx).roastList = emptyList(); Outcome(true, "🔥 Roast list cleared") }
            VoiceAction.RoastListShow -> Prefs(ctx).roastList.let {
                Outcome(true, if (it.isEmpty()) "🔥 The roast list is empty" else "🔥 Roast list: ${it.joinToString(", ")}")
            }
            is VoiceAction.Reply -> {
                val chat = if (ReplyListener.allowed(ctx)) ReplyListener.find(action.contact, preferApp = "com.whatsapp") else null
                when {
                    chat != null && ReplyListener.send(ctx, chat, action.message) -> Outcome(true, "↩ Replied to ${chat.name}")
                    action.contact != null -> {
                        // No message to answer (or no notification access): open WhatsApp with the reply typed in.
                        val out = runAction(ctx, VoiceAction.WhatsApp(action.contact, action.message))
                        if (!out.ok) out
                        else if (!ReplyListener.allowed(ctx)) Outcome(true, out.message + " (allow replying in VoxType to skip the tap)")
                        else Outcome(true, out.message)
                    }
                    !ReplyListener.allowed(ctx) -> Outcome(false, "Allow replying to messages in VoxType (Wake word card) first")
                    else -> Outcome(false, "There's no recent message to reply to")
                }
            }
            is VoiceAction.CalendarEvent -> {
                val end = action.start + action.minutes * 60_000L
                start(ctx, Intent(Intent.ACTION_INSERT, android.provider.CalendarContract.Events.CONTENT_URI)
                    .putExtra(android.provider.CalendarContract.Events.TITLE, action.title)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, action.start)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, end)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, action.allDay))
                Outcome(true, "📅 ${action.title}, ${whenText(action.start, action.allDay)}: tap Save")
            }
            is VoiceAction.Call -> {
                val c = Contacts.find(ctx, action.contact) ?: return Contacts.notFound(ctx, action.contact)
                start(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(c.number))))
                Outcome(true, "📞 ${c.name}: tap Call")
            }
            is VoiceAction.WhatsApp -> {
                val c = Contacts.find(ctx, action.contact) ?: return Contacts.notFound(ctx, action.contact)
                val phone = Contacts.international(ctx, c.number)
                    ?: return Outcome(false, "${c.name}'s number has no country code, and I couldn't work it out")
                val uri = Uri.parse("https://api.whatsapp.com/send?phone=$phone&text=" + Uri.encode(action.message))
                val opened = tryStart(ctx, Intent(Intent.ACTION_VIEW, uri).setPackage("com.whatsapp")) ||
                    tryStart(ctx, Intent(Intent.ACTION_VIEW, uri).setPackage("com.whatsapp.w4b"))
                if (!opened) return Outcome(false, "WhatsApp isn't installed")
                Outcome(true, "💬 ${c.name}: tap Send")
            }
            is VoiceAction.Unknown -> Outcome(false, action.why)
        }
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
        is VoiceAction.CalendarEvent -> "📅 ${action.title.take(18)}, ${whenText(action.start, action.allDay)}"
        is VoiceAction.Reply -> "↩ ${action.contact ?: "Reply"}: “${action.message.take(20)}”"
        is VoiceAction.AutoReplyOn -> "🤖 Auto-reply" + (if (action.reason.isNotBlank()) ": ${action.reason.take(16)}" else "") +
            (action.minutes?.let { ", ${duration(it * 60)}" } ?: "")
        VoiceAction.AutoReplyOff -> "🤖 Auto-reply off"
        is VoiceAction.RoastMode -> "🔥 Roast mode ${if (action.on) "on" else "off"}"
        is VoiceAction.RoastListAdd -> "🔥 Add ${action.names.joinToString(", ")}"
        is VoiceAction.RoastListRemove -> "🔥 Remove ${action.names.joinToString(", ")}"
        VoiceAction.RoastListClear -> "🔥 Clear the roast list"
        VoiceAction.RoastListShow -> "🔥 Roast list"
        is VoiceAction.Call -> "📞 Call ${action.contact}"
        is VoiceAction.WhatsApp -> "💬 ${action.contact}: “${action.message.take(20)}”"
        is VoiceAction.Unknown -> null
    }

    private fun start(ctx: Context, intent: Intent) {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun tryStart(ctx: Context, intent: Intent): Boolean =
        try { start(ctx, intent); true } catch (_: ActivityNotFoundException) { false }

    /** "today 3:00 PM", "tomorrow 10:30 AM", "Fri 28 Nov 3:00 PM". */
    fun whenText(millis: Long, allDay: Boolean = false): String {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        fun dayNumber(cal: Calendar) = cal.get(Calendar.YEAR) * 400 + cal.get(Calendar.DAY_OF_YEAR)
        val today = Calendar.getInstance()
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val day = when (dayNumber(c)) {
            dayNumber(today) -> "today"
            dayNumber(tomorrow) -> "tomorrow"
            else -> String.format(Locale.US, "%1\$ta %1\$td %1\$tb", c)
        }
        return if (allDay) day else "$day ${clock(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}"
    }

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

/**
 * Finds the person a command names ("Mom", "Rahul", or a number said aloud) in the phone's contacts. Read on the phone
 * only, at the moment a call or WhatsApp command runs; nothing is stored or sent. Needs READ_CONTACTS.
 */
object Contacts {
    data class Person(val name: String, val number: String)

    fun allowed(ctx: Context) =
        ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** A number said aloud ("98765 43210", "+91 98765 43210"): just its digits (and a leading +). */
    fun spokenNumber(said: String): String? {
        val compact = said.replace(Regex("[\\s()-]"), "")
        return compact.takeIf { Regex("^\\+?\\d{6,15}$").matches(it) }
    }

    fun find(ctx: Context, said: String): Person? {
        spokenNumber(said)?.let { return Person(said, it) }
        if (!allowed(ctx)) return null
        val name = said.trim().removePrefix("my ").trim()
        val uri = android.net.Uri.withAppendedPath(
            android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, android.net.Uri.encode(name))
        val cols = arrayOf(
            android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
            android.provider.ContactsContract.CommonDataKinds.Phone.TYPE,
            android.provider.ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY,
        )
        data class Row(val name: String, val number: String, val mobile: Boolean, val primary: Boolean)
        val rows = mutableListOf<Row>()
        ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0).orEmpty(); val num = c.getString(1).orEmpty()
                if (n.isNotBlank() && num.isNotBlank()) rows += Row(n, num,
                    c.getInt(2) == android.provider.ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE, c.getInt(3) == 1)
            }
        }
        if (rows.isEmpty()) return null
        val want = name.lowercase(Locale.ROOT)
        // The best person: exact name, then a name starting with what was said, then any match.
        val person = rows.map { it.name }.distinct().let { names ->
            names.firstOrNull { it.lowercase(Locale.ROOT) == want }
                ?: names.firstOrNull { it.lowercase(Locale.ROOT).startsWith(want) }
                ?: names.first()
        }
        // Their best number: the default one, else a mobile, else the first.
        val theirs = rows.filter { it.name == person }
        val best = theirs.firstOrNull { it.primary } ?: theirs.firstOrNull { it.mobile } ?: theirs.first()
        return Person(person, best.number)
    }

    /** Why [find] found nobody, as an outcome the user can act on. */
    fun notFound(ctx: Context, said: String): VoiceCommands.Outcome =
        if (!allowed(ctx)) VoiceCommands.Outcome(false, "Allow contacts in VoxType (Wake word card) to call or message people by name")
        else VoiceCommands.Outcome(false, "I couldn't find “$said” in your contacts")

    /** [number] in international form without "+" (what WhatsApp links need), using the SIM's country if it has none. */
    fun international(ctx: Context, number: String): String? {
        val digits = number.filter { it.isDigit() || it == '+' }
        if (digits.startsWith("+")) return digits.drop(1)
        if (digits.startsWith("00")) return digits.drop(2)
        val iso = runCatching {
            ctx.getSystemService(android.telephony.TelephonyManager::class.java)?.let { it.simCountryIso.ifBlank { it.networkCountryIso } }
        }.getOrNull().orEmpty().ifBlank { Locale.getDefault().country }.uppercase(Locale.ROOT)
        val e164 = runCatching { android.telephony.PhoneNumberUtils.formatNumberToE164(digits, iso) }.getOrNull()
        return e164?.removePrefix("+")
    }
}
