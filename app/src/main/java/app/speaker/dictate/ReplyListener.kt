package app.speaker.dictate

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.Locale

/**
 * "Reply to Rahul saying I'll call you later": replies through a message notification's own reply box, like a
 * smartwatch does. Works for any app whose notifications have one (WhatsApp, Telegram, SMS…).
 *
 * Privacy: only the sender/chat name, the app and the notification's reply action are kept, in memory, for recent
 * notifications (cleared when they go away or after [KEEP_MS]). Message text is never read or stored.
 * Needs notification access, granted by the user in Settings after VoxType's explanation.
 */
class ReplyListener : NotificationListenerService() {

    /** A chat that can be replied to right now. */
    data class Chat(val key: String, val app: String, val name: String, val action: Notification.Action, val at: Long)

    companion object {
        private const val TAG = "Speaker.reply"
        private const val KEEP_MS = 6 * 60 * 60_000L
        private const val MAX = 40
        private val chats = LinkedHashMap<String, Chat>()

        fun allowed(ctx: Context): Boolean {
            val me = ComponentName(ctx, ReplyListener::class.java).flattenToString()
            return Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners").orEmpty()
                .split(':').any { it.equals(me, ignoreCase = true) }
        }

        /** Opens the system screen where the user turns notification access on for VoxType. */
        fun openSettings(ctx: Context) {
            val intent = if (android.os.Build.VERSION.SDK_INT >= 30) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(ctx, ReplyListener::class.java).flattenToString())
            } else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }

        /** The most recent chat whose name matches [who] (null or blank = the most recent chat of all). */
        fun find(who: String?, preferApp: String? = null): Chat? = synchronized(chats) {
            val now = System.currentTimeMillis()
            chats.values.removeAll { now - it.at > KEEP_MS }
            val recent = chats.values.sortedByDescending { it.at }
            if (who.isNullOrBlank()) return recent.firstOrNull()
            fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()
            val want = norm(who)
            val matches = recent.filter { c -> val n = norm(c.name); n == want || n.startsWith("$want ") || n.split(' ').contains(want) || n.contains(want) }
            return matches.firstOrNull { preferApp != null && it.app == preferApp } ?: matches.firstOrNull()
        }

        /** Sends [message] through [chat]'s reply box. Returns false if the app refused it. */
        fun send(ctx: Context, chat: Chat, message: String): Boolean {
            val inputs = chat.action.remoteInputs ?: return false
            val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, message) } }
            val fill = Intent()
            RemoteInput.addResultsToIntent(inputs, fill, results)
            return try {
                chat.action.actionIntent.send(ctx, 0, fill)
                Log.i(TAG, "Replied in ${chat.app} (${message.length} chars)")
                true
            } catch (e: PendingIntent.CanceledException) {
                Log.w(TAG, "Reply action no longer valid in ${chat.app}")
                synchronized(chats) { chats.remove(chat.key) }
                false
            }
        }
    }

    override fun onListenerConnected() { Log.i(TAG, "Notification access connected") }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        // Only notifications with a free-text reply box (messages). Summaries of grouped chats are skipped.
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val reply = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true } ?: return
        val extras = n.extras ?: return
        // The chat's name: the conversation title (groups), else the notification title (the sender). Never the text.
        val name = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
            .replace(Regex("\\s*\\(\\d+ messages?\\)$"), "") // WhatsApp: "Rahul (2 messages)"
        if (name.isEmpty()) return
        val chat = Chat(sbn.key, sbn.packageName, name, reply, System.currentTimeMillis())
        synchronized(chats) {
            chats.remove(sbn.key)
            chats[sbn.key] = chat
            while (chats.size > MAX) chats.remove(chats.keys.first())
        }
        Log.d(TAG, "Can reply to a chat in ${appInLog(sbn.packageName)} (${chats.size} kept)")
        // Auto-reply (if on): a group chat has a conversation title / is marked as a group; those are skipped.
        val isGroup = (android.os.Build.VERSION.SDK_INT >= 28 && extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)) ||
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) != null
        if (Prefs(this).autoReplyUntil > 0) AutoReply.onMessage(this, chat, isGroup, extras, sbn.postTime)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        synchronized(chats) { chats.remove(sbn.key) }
    }
}
