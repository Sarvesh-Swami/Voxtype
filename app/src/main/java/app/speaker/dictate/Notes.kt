package app.speaker.dictate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Voice notes. A note session is a dictation session whose words are collected (never typed anywhere); it ends
 * when the user says "save it" (or "cancel the note"), taps Save/Cancel, or goes quiet for a long time. The note
 * is stored with the user's own words ([Note.original]) and, when an AI provider is set up, a cleaned-up version
 * ([Note.text]: grammar fixed, rephrased clearly and concisely, with a short [Note.title]).
 */
data class Note(
    val id: Long,
    val created: Long,
    val updated: Long,
    val title: String,
    /** The note as shown: the AI's clean version, or the user's own words until cleanup has worked. */
    val text: String,
    /** Exactly what was dictated (minus the "save it" command). */
    val original: String,
    val status: Status,
    /** Why the last cleanup failed (shown with Retry). */
    val error: String? = null,
) {
    /** PENDING = AI cleanup still to do (retried), CLEAN = cleaned up, RAW = kept as dictated, EDITED = changed by the user. */
    enum class Status { PENDING, CLEAN, RAW, EDITED }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("created", created).put("updated", updated)
        .put("title", title).put("text", text).put("original", original)
        .put("status", status.name).put("error", error ?: "")

    companion object {
        fun from(j: JSONObject) = Note(
            id = j.getLong("id"),
            created = j.optLong("created", j.getLong("id")),
            updated = j.optLong("updated", j.getLong("id")),
            title = j.optString("title"),
            text = j.optString("text"),
            original = j.optString("original"),
            status = runCatching { Status.valueOf(j.optString("status")) }.getOrDefault(Status.RAW),
            error = j.optString("error").ifBlank { null },
        )

        /** A title from the first words, used until (or instead of) the AI's title. */
        fun quickTitle(text: String): String {
            val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return "Note"
            val t = words.take(6).joinToString(" ").trimEnd('.', ',', ';', ':', '!', '?')
            return if (words.size > 6) "$t…" else t
        }
    }
}

/** Notes live in one JSON file in the app's private storage (excluded from backup, never sent anywhere). */
object NoteStore {
    private const val TAG = "Speaker.notes"
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())

    /** Called on the main thread after any change (the Notes screen refreshes itself). */
    @Volatile var onChanged: (() -> Unit)? = null

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "notes.json")

    /**
     * All notes, newest first. A damaged entry is skipped, not the whole list; whenever the file has a problem, an
     * untouched copy is kept first (notes-backup-<time>.json), because the next save rewrites the file from this list.
     */
    fun all(ctx: Context): List<Note> = synchronized(lock) {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val arr = try {
            JSONArray(f.readText())
        } catch (e: Exception) {
            Log.e(TAG, "Notes file can't be read (${e.javaClass.simpleName}); keeping a copy and starting a new list", e)
            keepBrokenCopy(f)
            return emptyList()
        }
        val notes = mutableListOf<Note>()
        var bad = 0
        for (i in 0 until arr.length()) {
            runCatching { notes += Note.from(arr.getJSONObject(i)) }.onFailure { bad++ }
        }
        if (bad > 0) {
            Log.e(TAG, "Skipped $bad damaged note(s) of ${arr.length()}; keeping a copy of the file")
            keepBrokenCopy(f)
        }
        notes.sortedByDescending { it.created }
    }

    /** Copies a damaged notes file aside once (named after its last change), so a later save can't destroy it. */
    private fun keepBrokenCopy(f: File) {
        val copy = File(f.parentFile, "notes-backup-${f.lastModified()}.json")
        if (copy.exists()) return
        runCatching { f.copyTo(copy) }
            .onSuccess { Log.w(TAG, "Damaged notes file kept as ${copy.name}") }
            .onFailure { Log.e(TAG, "Could not keep a copy of the damaged notes file", it) }
    }

    fun get(ctx: Context, id: Long) = all(ctx).firstOrNull { it.id == id }

    fun count(ctx: Context) = all(ctx).size

    private fun write(ctx: Context, notes: List<Note>) {
        val arr = JSONArray()
        notes.forEach { arr.put(it.toJson()) }
        val f = file(ctx)
        val tmp = File(f.parentFile, "notes.json.tmp")
        // On disk before the swap: a power cut can't leave a half-written notes file behind.
        java.io.FileOutputStream(tmp).use { out ->
            out.write(arr.toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        main.post { onChanged?.invoke() }
    }

    /** Saves a new note with the user's own words; cleanup (if any) updates it later. */
    fun add(ctx: Context, original: String): Note = synchronized(lock) {
        val now = System.currentTimeMillis()
        val note = Note(now, now, now, Note.quickTitle(original), original, original, Note.Status.PENDING)
        write(ctx, listOf(note) + all(ctx))
        Log.i(TAG, "Note ${note.id} saved: ${original.length} chars")
        note
    }

    fun update(ctx: Context, note: Note) = synchronized(lock) {
        write(ctx, all(ctx).map { if (it.id == note.id) note else it })
    }

    /**
     * Replaces [before] with [after] only if the stored note is still exactly [before]: not edited, replaced or deleted
     * in the meantime (a cleanup takes seconds, and the user may edit the note meanwhile). Returns whether it was written.
     */
    fun replaceIfUnchanged(ctx: Context, before: Note, after: Note): Boolean = synchronized(lock) {
        val notes = all(ctx)
        if (notes.none { it == before }) return false
        write(ctx, notes.map { if (it.id == before.id) after else it })
        true
    }

    fun delete(ctx: Context, id: Long) = synchronized(lock) {
        write(ctx, all(ctx).filterNot { it.id == id })
        Log.i(TAG, "Note $id deleted")
    }
}

/** Spoken commands that end a note. They count only at the end of a finished phrase (the user then paused). */
object NoteCommands {
    enum class Command { SAVE, CANCEL }

    data class Match(val command: Command, val before: String)

    // "save it / this / that / the note" ends the note; "store" only with "note" ("I need to store that" is speech).
    private val save = Regex(
        "(?i)(?:^|[\\s,.;:!?-])(?:(?:ok(?:ay)?|alright|now|and|so)[\\s,]+)?" +
            "(?:save\\s+(?:it|this|that|the note|this note|my note|the notes|note)|store\\s+(?:the\\s+|this\\s+|my\\s+)?notes?)" +
            "(?:\\s+(?:now|please))?[\\s.!?,]*$"
    )
    // Cancelling throws the WHOLE note away, so at the end of a sentence it needs the word "note":
    // "…cancel the note". Endings like "…scrap that" or "…forget it" are normal speech and stay in the note.
    private val cancel = Regex(
        "(?i)(?:^|[\\s,.;:!?-])(?:(?:ok(?:ay)?|no|actually)[\\s,]+)?(?:cancel|discard|delete|scrap|forget)\\s+" +
            "(?:the\\s+|this\\s+|my\\s+)?note(?:\\s+(?:now|please))?[\\s.!?,]*$"
    )
    // ...or a short command said on its own, as a whole phrase: "cancel", "forget it", "okay, discard that".
    private val cancelAlone = Regex(
        "(?i)^\\s*(?:(?:ok(?:ay)?|no|actually)[\\s,]+)?" +
            "(?:cancel|discard|(?:cancel|discard|delete|scrap|forget)\\s+(?:it|this|that))(?:\\s+(?:now|please))?[\\s.!?]*$"
    )

    // "take a note" (and similar) at the START of a dictation turns it into a voice note. Not "note that…" or
    // "write a note to…": those are ordinary ways to start a sentence in an email or a message.
    private val start = Regex(
        "(?i)^\\s*(?:(?:ok(?:ay)?|hey|so|um+|uh+|please)[\\s,]+)?" +
            "(?:(?:take|make|start|create)\\s+(?:a\\s+|new\\s+|another\\s+)?notes?|new\\s+note|note\\s+(?:this|that)\\s+down)" +
            "(?![a-z])[\\s,.:;!?-]*"
    )
    private val starts = listOf(
        "take a note", "take note", "take notes", "make a note", "new note", "note this down", "note that down", "start a note",
        "create a note", "take a new note", "take another note",
        "ok take a note", "okay take a note", "so take a note", "hey take a note", "please take a note",
    )

    /** If [phrase] starts with "take a note" (or similar), the words after it (maybe empty); otherwise null. */
    fun noteStart(phrase: String): String? = start.find(phrase)?.let { phrase.substring(it.range.last + 1).trim() }

    /** Whether the live words so far could still become "take a note" (so they shouldn't be typed yet). */
    fun mayStartNote(partial: String): Boolean {
        val p = partial.lowercase().replace(Regex("[^a-z ]"), " ").trim().replace(Regex("\\s+"), " ")
        if (p.isEmpty()) return true
        return starts.any { it.startsWith(p) || p.startsWith("$it ") || p == it }
    }

    fun find(phrase: String): Match? {
        cancelAlone.find(phrase)?.let { return Match(Command.CANCEL, "") }
        cancel.find(phrase)?.let { return Match(Command.CANCEL, phrase.substring(0, it.range.first).trim()) }
        save.find(phrase)?.let { return Match(Command.SAVE, phrase.substring(0, it.range.first).trim().trimEnd(',', ';', ':', '-').trim()) }
        return null
    }
}

/** AI cleanup of notes (grammar, clear and concise rephrasing, a short title). Runs off the main thread. */
object NoteCleaner {
    private const val TAG = "Speaker.notes"
    private val main = Handler(Looper.getMainLooper())

    /** Whether cleanup can run now (setting on, and an AI provider with key and model). */
    fun available(prefs: Prefs): Boolean {
        if (!prefs.noteCleanup) return false
        val llm = LlmProvider.from(prefs.llmProvider)
        return prefs.apiKey(llm.vendor).isNotBlank() && prefs.llmModel(llm).isNotBlank()
    }

    private val inProgress = java.util.Collections.synchronizedSet(mutableSetOf<Long>())

    /** Cleans note [id] up; [done] gets the updated note on the main thread. Ignored if it's already running. */
    fun clean(ctx: Context, id: Long, done: ((Note) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (!inProgress.add(id)) return
        Thread({
            try { cleanNow(app, id, done) } finally { inProgress.remove(id) }
        }, "note-cleanup").start()
    }

    fun isCleaning(id: Long) = id in inProgress

    private fun cleanNow(app: Context, id: Long, done: ((Note) -> Unit)?) {
            val note = NoteStore.get(app, id) ?: return
            val prefs = Prefs(app)
            val result = if (!available(prefs)) {
                Log.i(TAG, "Note $id kept as dictated (cleanup ${if (prefs.noteCleanup) "needs an AI provider, key and model" else "turned off"})")
                note.copy(status = Note.Status.RAW, error = null, updated = System.currentTimeMillis())
            } else {
                val t0 = System.currentTimeMillis()
                try {
                    val (title, body) = Transcriber(prefs).note(note.original)
                    Log.i(TAG, "Note $id cleaned up in ${System.currentTimeMillis() - t0} ms: ${note.original.length} -> ${body.length} chars")
                    note.copy(title = title.ifBlank { Note.quickTitle(body) }, text = body, status = Note.Status.CLEAN,
                        error = null, updated = System.currentTimeMillis())
                } catch (e: Exception) {
                    Log.e(TAG, "Note $id cleanup FAILED after ${System.currentTimeMillis() - t0} ms: ${e.message}", e)
                    note.copy(status = Note.Status.PENDING, error = reason(e, prefs), updated = System.currentTimeMillis())
                }
            }
            if (!NoteStore.replaceIfUnchanged(app, note, result)) {
                // Edited, reset or deleted while the AI was working: the user's version wins.
                Log.i(TAG, "Note $id changed while it was being cleaned up; keeping the current version")
                val now = NoteStore.get(app, id) ?: return
                main.post { done?.invoke(now) }
                return
            }
            main.post { done?.invoke(result) }
    }

    /** Retries notes whose cleanup failed (e.g. no internet at the time). */
    fun retryPending(ctx: Context) {
        val prefs = Prefs(ctx)
        if (!available(prefs)) return
        NoteStore.all(ctx).filter { it.status == Note.Status.PENDING }.forEach {
            Log.i(TAG, "Retrying cleanup of note ${it.id}")
            clean(ctx, it.id)
        }
    }

    private fun reason(e: Exception, prefs: Prefs): String {
        val llm = LlmProvider.from(prefs.llmProvider).label
        val code = Regex("^HTTP (\\d{3})").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        return when {
            e is java.net.SocketTimeoutException -> "$llm didn't answer in time"
            e is java.net.UnknownHostException || e is java.net.ConnectException -> "no internet"
            code == 401 || code == 403 -> "$llm rejected the API key"
            code == 429 -> "$llm rate limit; try again soon"
            else -> e.message?.take(80) ?: "AI cleanup failed"
        }
    }
}
