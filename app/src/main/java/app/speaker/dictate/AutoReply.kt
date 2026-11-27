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
    fun onMessage(ctx: Context, chat: ReplyListener.Chat, isGroup: Boolean): Boolean {
        endIfExpired(ctx)
        if (!isOn(ctx) || chat.app !in WHATSAPP || isGroup) return false
        val prefs = Prefs(ctx)
        val key = chat.name.trim().lowercase(Locale.ROOT)
        val done = prefs.autoReplied
        if (done.any { it.lowercase(Locale.ROOT) == key }) return false // one reply per person
        val sent = ReplyListener.send(ctx, chat, message(prefs.autoReplyReason))
        if (sent) {
            prefs.autoReplied = done + chat.name.trim()
            Log.i(TAG, "Auto-replied to a WhatsApp chat (${prefs.autoReplied.size} so far)")
            showStatus(ctx)
        }
        return sent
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
            if (n == 0) "No one has messaged yet." else "Replied to $n ${if (n == 1) "person" else "people"}."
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
