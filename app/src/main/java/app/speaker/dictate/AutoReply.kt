package app.speaker.dictate

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.Locale

/**
 * Auto-reply while busy: "Hey Bamax, I'm studying for the next 2 hours, auto-reply, go ahead". Until it ends, every
 * new WhatsApp message from a person (never a group) gets ONE reply, in the user's voice:
 * "This is an automated message: I'm busy studying right now and will reach out to you as soon as possible."
 *
 * It runs from [ReplyListener] (notification access), so it works with the phone locked and without the bubble or the
 * microphone. A notification shows that it's on, with Stop. At the end (time up, "I'm back", or Stop) a notification
 * lists who messaged. Only names are kept, never message text.
 */
object AutoReply {
    private const val TAG = "Speaker.autoreply"
    private const val CHANNEL = "auto_reply"
    private const val STATUS_ID = 3
    private const val SUMMARY_ID = 4
    const val ACTION_STOP = "app.speaker.dictate.AUTO_REPLY_STOP"
    const val ACTION_END = "app.speaker.dictate.AUTO_REPLY_END"
    /** Never on for more than this, even "until I'm back", so it can't be forgotten for days. */
    private const val MAX_MS = 12 * 60 * 60_000L
    private val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")

    /** The reply, in the user's voice. [reason] is what they're busy with ("studying", "in a meeting"). */
    fun message(reason: String): String {
        val r = reason.trim().trimEnd('.', '!').removePrefix("busy ").trim()
        val busy = if (r.isEmpty()) "busy" else "busy $r"
        return "This is an automated message: I'm $busy right now and will reach out to you as soon as possible."
    }

    fun isOn(ctx: Context): Boolean {
        val until = Prefs(ctx).autoReplyUntil
        return until > 0 && System.currentTimeMillis() < until
    }

    /** Turns it on for [minutes] (null = until stopped, at most 12 h). Returns when it ends (epoch millis). */
    fun start(ctx: Context, reason: String, minutes: Int?): Long {
        val prefs = Prefs(ctx)
        val now = System.currentTimeMillis()
        val until = now + (minutes?.let { it * 60_000L }?.coerceIn(60_000L, MAX_MS) ?: MAX_MS)
        prefs.autoReplyReason = reason.trim()
        prefs.autoReplyUntil = until
        prefs.autoReplyOpenEnded = minutes == null
        prefs.autoReplied = emptyList()
        prefs.autoReplyState = "{}"
        main.removeCallbacksAndMessages(null)
        pendingText.clear(); pendingChat.clear(); inFlight.clear(); sentRoasts.clear()
        Log.i(TAG, "Auto-reply ON (${if (minutes == null) "until stopped" else "$minutes min"}), reason ${spoken(reason)}")
        showStatus(ctx)
        scheduleEnd(ctx, until)
        return until
    }

    /** Ends it (Stop, "I'm back", or time up) and posts who messaged meanwhile. No-op if it wasn't on. */
    fun stop(ctx: Context, why: String): List<String>? {
        val prefs = Prefs(ctx)
        if (prefs.autoReplyUntil == 0L) return null
        val names = prefs.autoReplied
        val reason = prefs.autoReplyReason
        prefs.autoReplyUntil = 0L
        prefs.autoReplied = emptyList()
        prefs.autoReplyState = "{}"
        // Forget this period completely: roast counts, waiting messages, roasts sent.
        main.removeCallbacksAndMessages(null)
        pendingText.clear(); pendingChat.clear(); inFlight.clear(); sentRoasts.clear()
        Log.i(TAG, "Auto-reply OFF ($why): replied to ${names.size} people")
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.cancel(STATUS_ID)
        cancelEnd(ctx)
        channel(ctx)
        val text = if (names.isEmpty()) "No one messaged you on WhatsApp meanwhile."
        else "While you were busy${if (reason.isNotBlank()) " ($reason)" else ""}, ${names.size} " +
            "${if (names.size == 1) "person" else "people"} got your automated reply: ${names.joinToString(", ")}."
        runCatching {
            nm.notify(SUMMARY_ID, Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("🤖 Auto-reply ended")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp(ctx))
                .setAutoCancel(true)
                .build())
        }
        return names
    }

    /** Ends it if its time is up (called on the end alarm and before any reply). */
    fun endIfExpired(ctx: Context) {
        val until = Prefs(ctx).autoReplyUntil
        if (until > 0 && System.currentTimeMillis() >= until) stop(ctx, "time up")
    }

    /**
     * A message notification arrived (from [ReplyListener]): reply once per person while it's on. WhatsApp only, never
     * groups. Returns true if a reply was sent.
     */
    fun onMessage(ctx: Context, chat: ReplyListener.Chat, isGroup: Boolean, extras: android.os.Bundle? = null, postTime: Long = 0L): Boolean {
        endIfExpired(ctx)
        if (!isOn(ctx) || chat.app !in WHATSAPP || isGroup) return false
        // WhatsApp names the user's own messages / "Message yourself" chat "You": never reply to yourself.
        if (chat.name.trim().equals("You", ignoreCase = true) || chat.name.trim().startsWith("You (")) return false
        val prefs = Prefs(ctx)
        val key = chat.name.trim().lowercase(Locale.ROOT)
        val done = prefs.autoReplied
        val state = org.json.JSONObject(prefs.autoReplyState)
        if (done.none { it.lowercase(Locale.ROOT) == key }) {
            // First message from this person: the polite reply.
            val sent = ReplyListener.send(ctx, chat, message(prefs.autoReplyReason))
            if (sent) {
                prefs.autoReplied = done + chat.name.trim()
                // Remember their latest message, so WhatsApp re-posting the notification (with our reply) isn't "new".
                state.put(key, org.json.JSONObject().put("seen", latestIncoming(extras, postTime)?.time ?: postTime).put("roasted", 0L))
                prefs.autoReplyState = state.toString()
                Log.i(TAG, "Auto-replied to a WhatsApp chat (${prefs.autoReplied.size} so far)")
                showStatus(ctx)
            }
            return sent
        }
        // They keep messaging. Only people on the roast list, only in roast mode, get a comeback.
        if (!prefs.roastMode || !onRoastList(prefs.roastList, chat.name)) return false
        val incoming = latestIncoming(extras, postTime) ?: return false
        val st = state.optJSONObject(key) ?: org.json.JSONObject().put("seen", 0L).put("roasted", 0L).put("count", 0)
        if (incoming.time <= st.optLong("seen")) return false // not a new message (e.g. our own reply showing up)
        st.put("seen", incoming.time)
        state.put(key, st); prefs.autoReplyState = state.toString()
        if (st.optInt("count") >= MAX_ROASTS) {
            Log.i(TAG, "Not roasting: this person already got all $MAX_ROASTS roasts")
            return false
        }
        // Instant: every new message gets its roast right away (the limit is MAX_ROASTS per person, no cooldown).
        // Only while the previous roast to this person is still being written does their newest message wait; it's
        // answered the moment that one is sent, so roasts always arrive in order (and the final one comes last).
        pendingText[key] = incoming.text
        pendingChat[key] = chat
        if (key in inFlight) {
            Log.i(TAG, "Roast queued: the previous one to this person is still being written")
            return false
        }
        sendRoast(ctx.applicationContext, key)
        return true
    }

    /** Sends the next roast to [key] (their latest waiting message), escalating 1..[MAX_ROASTS]. Main thread. */
    private fun sendRoast(app: Context, key: String) {
        val prefs = Prefs(app)
        val text = pendingText.remove(key) ?: return
        val chat = pendingChat.remove(key) ?: return
        if (!isOn(app) || !prefs.roastMode) return
        val state = org.json.JSONObject(prefs.autoReplyState)
        val st = state.optJSONObject(key) ?: return
        val level = st.optInt("count") + 1
        if (level > MAX_ROASTS) return
        st.put("count", level).put("roasted", System.currentTimeMillis())
        state.put(key, st); prefs.autoReplyState = state.toString()
        inFlight.add(key)
        val reason = prefs.autoReplyReason
        val earlier = sentRoasts[key].orEmpty().toList()
        Thread({
            val ai = try {
                Transcriber(Prefs(app)).roast(text, reason, level, MAX_ROASTS, earlier).trim().trim('"', '“', '”').take(350).ifBlank { null }
            } catch (e: Exception) {
                Log.w(TAG, "AI roast failed (${e.javaClass.simpleName}); using a built-in one")
                null
            }
            val roast = roastText(ai ?: FALLBACK_ROASTS.random(), level)
            main.post {
                inFlight.remove(key)
                if (!isOn(app)) return@post
                val sent = ReplyListener.send(app, chat, roast)
                if (sent) sentRoasts.getOrPut(key) { mutableListOf() }.add(roast)
                Log.i(TAG, "Roast $level/$MAX_ROASTS ${if (sent) "sent" else "NOT sent"} to a WhatsApp chat (${roast.length} chars)")
                // They messaged again while this one was being written: answer that now.
                if (pendingText.containsKey(key)) sendRoast(app, key)
            }
        }, "roast").start()
    }

    /** The roast as sent: the last one ([MAX_ROASTS]) always ends by telling them they're not worth more AI credits. */
    fun roastText(roast: String, level: Int): String =
        if (level >= MAX_ROASTS) "${roast.trim()} $FINAL_LINE" else roast.trim()

    const val MAX_ROASTS = 5
    const val FINAL_LINE = "And that's your last reply from me: I'm not burning any more AI credits on you."
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    // In memory only, cleared when auto-reply ends: their latest unanswered message, and the roasts already sent
    // (so the AI doesn't repeat itself). Never written to storage.
    private val pendingText = HashMap<String, String>()
    private val pendingChat = HashMap<String, ReplyListener.Chat>()
    /** People whose roast is being written right now (their next one waits for it, to keep the order). */
    private val inFlight = HashSet<String>()
    private val sentRoasts = HashMap<String, MutableList<String>>()

    /** Used when the AI isn't set up, fails, or refuses. */
    val FALLBACK_ROASTS = listOf(
        "Still typing? Your persistence is impressive. Your timing, not so much.",
        "I said I'm busy. Your message count says you're not.",
        "Breaking news: local person discovers the send button, refuses to stop pressing it.",
        "You've sent more messages than I've had thoughts about replying.",
        "Even my auto-reply is tired of you. And it's a robot.",
        "Message received, read, and lovingly ignored. Try again later. Much later.",
    )

    /** Whether [chatName] (WhatsApp's name for the chat) is someone on the roast [list] ("Rahul" matches "Rahul Sharma"). */
    fun onRoastList(list: List<String>, chatName: String): Boolean {
        fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()
        val chat = norm(chatName)
        if (chat.isEmpty()) return false
        val words = chat.split(' ')
        return list.map(::norm).filter { it.isNotEmpty() }.any { r -> chat == r || words.contains(r) || chat.startsWith("$r ") }
    }

    /** Their latest message in a WhatsApp notification: its text and time. Null if there is none from them. */
    data class Incoming(val text: String, val time: Long)

    fun latestIncoming(extras: android.os.Bundle?, postTime: Long): Incoming? {
        extras ?: return null
        // MessagingStyle: an array of bundles; a message with no sender is the phone's owner (e.g. our own reply).
        @Suppress("DEPRECATION")
        val msgs = extras.getParcelableArray(android.app.Notification.EXTRA_MESSAGES)
        if (msgs != null) {
            for (i in msgs.indices.reversed()) {
                val b = msgs[i] as? android.os.Bundle ?: continue
                val text = b.getCharSequence("text")?.toString().orEmpty()
                val sender = b.getCharSequence("sender")
                    ?: if (android.os.Build.VERSION.SDK_INT >= 28) {
                        @Suppress("DEPRECATION") (b.getParcelable<android.app.Person>("sender_person"))?.name
                    } else null
                if (sender != null && text.isNotBlank()) return Incoming(text, b.getLong("time"))
            }
            return null
        }
        val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
        return if (text.isNotBlank()) Incoming(text, postTime) else null
    }

    /** "until 6:15 PM" or "until you're back". */
    fun untilText(ctx: Context): String {
        val p = Prefs(ctx)
        if (p.autoReplyOpenEnded) return "until you say you're back"
        val c = java.util.Calendar.getInstance().apply { timeInMillis = p.autoReplyUntil }
        val h = c.get(java.util.Calendar.HOUR_OF_DAY); val m = c.get(java.util.Calendar.MINUTE)
        return String.format(Locale.US, "until %d:%02d %s", if (h % 12 == 0) 12 else h % 12, m, if (h < 12) "AM" else "PM")
    }

    // ---------------- notifications and the end alarm ----------------

    private fun channel(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Auto-reply", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows when WhatsApp auto-reply is on, and who messaged"
                setShowBadge(false)
            })
    }

    private fun openApp(ctx: Context) = PendingIntent.getActivity(ctx, 30, Intent(ctx, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun receiver(ctx: Context, action: String, code: Int) = PendingIntent.getBroadcast(ctx, code,
        Intent(ctx, AutoReplyReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun showStatus(ctx: Context) {
        channel(ctx)
        val p = Prefs(ctx)
        val n = p.autoReplied.size
        val text = "Busy${if (p.autoReplyReason.isNotBlank()) " (${p.autoReplyReason})" else ""}, ${untilText(ctx)}. " +
            (if (n == 0) "No one has messaged yet." else "Replied to $n ${if (n == 1) "person" else "people"}.") +
            (if (p.roastMode && p.roastList.isNotEmpty()) " 🔥 Roast mode: ${p.roastList.joinToString(", ")}." else "")
        runCatching {
            ctx.getSystemService(NotificationManager::class.java).notify(STATUS_ID, Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("🤖 WhatsApp auto-reply is on")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp(ctx))
                .addAction(Notification.Action.Builder(null, "Stop", receiver(ctx, ACTION_STOP, 31)).build())
                .build())
        }
    }

    private fun scheduleEnd(ctx: Context, at: Long) {
        // Inexact is fine (it may end a few minutes late); replies also check the time themselves.
        runCatching { ctx.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, receiver(ctx, ACTION_END, 32)) }
            .onFailure { Log.w(TAG, "Couldn't schedule the end: $it") }
    }

    private fun cancelEnd(ctx: Context) {
        runCatching { ctx.getSystemService(AlarmManager::class.java).cancel(receiver(ctx, ACTION_END, 32)) }
    }
}

/** Stop button and end-time alarm of [AutoReply]. Not exported: only this app's own PendingIntents reach it. */
class AutoReplyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            AutoReply.ACTION_STOP -> AutoReply.stop(ctx, "Stop in the notification")
            AutoReply.ACTION_END -> AutoReply.endIfExpired(ctx)
        }
    }
}
