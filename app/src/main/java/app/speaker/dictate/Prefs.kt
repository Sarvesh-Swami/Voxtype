package app.speaker.dictate

import android.content.Context
import android.net.Uri

/** Speech-to-text engines. `vendor` is the key slot the API key is stored under. */
enum class SttProvider(val id: String, val label: String, val vendor: String, val defaultModel: String) {
    BUILTIN("builtin", "Android built-in (free, no key)", "", ""),
    OPENAI("openai", "OpenAI", "openai", "gpt-4o-mini-transcribe"),
    GROQ("groq", "Groq Whisper (fast, free tier)", "groq", "whisper-large-v3-turbo"),
    GEMINI("gemini", "Google Gemini", "gemini", "gemini-2.5-flash"),
    DEEPGRAM("deepgram", "Deepgram", "deepgram", "nova-3"),
    CUSTOM("custom", "Custom (OpenAI-compatible URL)", "custom", "whisper-1");

    val needsKey get() = vendor.isNotEmpty()

    companion object {
        fun from(id: String) = entries.firstOrNull { it.id == id } ?: BUILTIN
    }
}

/** LLMs used for the optional "polish the transcript" step. */
enum class LlmProvider(val id: String, val label: String, val vendor: String, val defaultModel: String) {
    OPENAI("openai", "OpenAI", "openai", "gpt-4o-mini"),
    ANTHROPIC("anthropic", "Anthropic Claude", "anthropic", "claude-haiku-5-5"),
    GEMINI("gemini", "Google Gemini", "gemini", "gemini-2.5-flash"),
    GROQ("groq", "Groq", "groq", "llama-3.3-70b-versatile"),
    CUSTOM("custom", "Custom (OpenAI-compatible URL)", "custom", "");

    companion object {
        fun from(id: String) = entries.firstOrNull { it.id == id } ?: OPENAI
    }
}

/** Vendors that can hold an API key, in the order shown in settings. */
val KEY_VENDORS = listOf(
    "openai" to "OpenAI API key",
    "groq" to "Groq API key",
    "gemini" to "Google Gemini API key",
    "deepgram" to "Deepgram API key",
    "anthropic" to "Anthropic API key",
    "custom" to "Custom provider API key",
)

const val DEFAULT_POLISH_PROMPT =
    "You clean up dictated text. Fix punctuation, capitalization and obvious speech-recognition " +
        "mistakes, and remove filler words (um, uh, like). Do not add content, do not answer " +
        "questions, do not add quotes, explanations or commentary. Return only the cleaned text."

/** All settings live in app-private SharedPreferences; keys only leave the device as API auth headers. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("speaker", Context.MODE_PRIVATE)

    private fun str(key: String, def: String = "") = sp.getString(key, def) ?: def
    private fun put(key: String, value: String) = sp.edit().putString(key, value).apply()

    var sttProvider: String
        get() = str("stt_provider", SttProvider.BUILTIN.id)
        set(v) = put("stt_provider", v)

    var llmProvider: String
        get() = str("llm_provider", LlmProvider.OPENAI.id)
        set(v) = put("llm_provider", v)

    var language: String
        get() = str("language")
        set(v) = put("language", v.trim())

    var customBaseUrl: String
        get() = str("custom_base_url", "https://api.openai.com/v1")
        set(v) = put("custom_base_url", v.trim().trimEnd('/'))

    var polishPrompt: String
        get() = str("polish_prompt", DEFAULT_POLISH_PROMPT).ifBlank { DEFAULT_POLISH_PROMPT }
        set(v) = put("polish_prompt", v)

    /** The user's own named AI rewrite prompts (see [Prompts]), stored as a JSON array. */
    var savedPrompts: List<PromptItem>
        get() = runCatching {
            val arr = org.json.JSONArray(str("saved_prompts", "[]"))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").trim(); val text = o.optString("text").trim()
                if (name.isEmpty() || text.isEmpty()) null else PromptItem(name, text, false)
            }
        }.getOrDefault(emptyList())
        set(v) {
            val arr = org.json.JSONArray()
            v.forEach { arr.put(org.json.JSONObject().put("name", it.name).put("text", it.text)) }
            put("saved_prompts", arr.toString())
        }

    var polishEnabled: Boolean
        get() = sp.getBoolean("polish_enabled", false)
        set(v) = sp.edit().putBoolean("polish_enabled", v).apply()

    /** Sound streams VoxType muted during dictation (restored at app start if a crash left them). */
    var mutedStreams: String
        get() = str("muted_streams")
        set(v) = put("muted_streams", v)

    /** Publish a media session so the phone's island (realme Fluid Cloud / Live Alerts) shows a play/pause control. */
    var islandMedia: Boolean
        get() = sp.getBoolean("island_media", true)
        set(v) = sp.edit().putBoolean("island_media", v).apply()

    /** AI rewrite: keep the last few "you said → AI wrote" pairs on this phone (RewriteHistory). */
    var keepHistory: Boolean
        get() = sp.getBoolean("keep_history", true)
        set(v) = sp.edit().putBoolean("keep_history", v).apply()

    var showBubble: Boolean
        get() = sp.getBoolean("show_bubble", true)
        set(v) = sp.edit().putBoolean("show_bubble", v).apply()

    /** Wake word: listen on the phone for [wakeName] while the bubble is on screen (off until the user opts in). */
    var wakeEnabled: Boolean
        get() = sp.getBoolean("wake_enabled", false)
        set(v) = sp.edit().putBoolean("wake_enabled", v).apply()

    /** The wake word the user chose, e.g. "Hey Voxy". */
    var wakeName: String
        get() = str("wake_name", WakePhrase.DEFAULT_NAME).ifBlank { WakePhrase.DEFAULT_NAME }
        set(v) = sp.edit().putString("wake_name", v.trim()).apply()

    /**
     * How this phone writes the user's wake word, recorded by voice (Set by voice). Empty = typed only. They belong to
     * [wakeName]: typing a different name clears them.
     */
    var wakeSpellings: List<String>
        get() = str("wake_spellings").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("wake_spellings", v.joinToString("\n")).apply()

    /**
     * Voice commands after the wake word ("Hey Spidey, set an alarm for 7, go ahead"). Off = the wake word only takes
     * notes, exactly as before commands existed.
     */
    var commandsEnabled: Boolean
        get() = sp.getBoolean("commands_enabled", true)
        set(v) = sp.edit().putBoolean("commands_enabled", v).apply()

    /** WhatsApp auto-reply ([AutoReply]): on until this time (epoch millis), 0 = off. */
    var autoReplyUntil: Long
        get() = sp.getLong("auto_reply_until", 0L)
        set(v) = sp.edit().putLong("auto_reply_until", v).apply()

    /** What the user is busy with ("studying"), used in the reply. */
    var autoReplyReason: String
        get() = str("auto_reply_reason")
        set(v) = sp.edit().putString("auto_reply_reason", v).apply()

    /** Started without an end time ("until I'm back"). */
    var autoReplyOpenEnded: Boolean
        get() = sp.getBoolean("auto_reply_open", false)
        set(v) = sp.edit().putBoolean("auto_reply_open", v).apply()

    /** Names already auto-replied to in this period (one reply per person). Names only, never messages. */
    var autoReplied: List<String>
        get() = str("auto_replied").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("auto_replied", v.joinToString("\n")).apply()

    /** Roast mode ([AutoReply]): while auto-reply is on, people on [roastList] who keep messaging get AI comebacks. */
    var roastMode: Boolean
        get() = sp.getBoolean("roast_mode", false)
        set(v) = sp.edit().putBoolean("roast_mode", v).apply()

    /** Who may be roasted (names as said; matched against WhatsApp chat names). Everyone else only gets the polite reply. */
    var roastList: List<String>
        get() = str("roast_list").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("roast_list", v.joinToString("\n")).apply()

    /** Per-person auto-reply state for this period (JSON: last message time, messages, last roast). Never message text. */
    var autoReplyState: String
        get() = str("auto_reply_state", "{}")
        set(v) = sp.edit().putString("auto_reply_state", v).apply()

    /** The floating character (a [Characters] id): "classic" (free) or "maya" (premium). */
    var character: String
        get() = str("character", Characters.CLASSIC.id)
        set(v) = sp.edit().putString("character", v).apply()

    /** Voice notes: clean them up with the AI provider (grammar, clear rephrasing, a title). */
    var noteCleanup: Boolean
        get() = sp.getBoolean("note_cleanup", true)
        set(v) = sp.edit().putBoolean("note_cleanup", v).apply()

    var stopOnFocusLoss: Boolean
        get() = sp.getBoolean("stop_on_focus_loss", true)
        set(v) = sp.edit().putBoolean("stop_on_focus_loss", v).apply()

    var autoInsert: Boolean
        get() = sp.getBoolean("auto_insert", true)
        set(v) = sp.edit().putBoolean("auto_insert", v).apply()

    /**
     * Where RemoteLog sends logs. Blank = the URL built into the debug app
     * (speakerLogUrl in the git-ignored dev-local/dev.properties; always blank in release builds). Typing "off" disables sending.
     */
    var logUrl: String
        get() {
            val v = str("log_url")
            val url = when {
                v.equals("off", true) -> ""
                v.isBlank() -> BuildConfig.DEFAULT_LOG_URL
                else -> v
            }
            // "https://host" or "https://host/" -> "https://host/log" (the receiver's path).
            if (url.isEmpty()) return url
            val path = Uri.parse(url).path
            return if (path.isNullOrEmpty() || path == "/") url.trimEnd('/') + "/log" else url
        }
        set(v) {
            val t = v.trim()
            val normalized = when {
                t.isEmpty() || t == BuildConfig.DEFAULT_LOG_URL -> "" // follow the built-in URL
                t.equals("off", true) || t.startsWith("http") -> t
                else -> "https://$t"
            }
            put("log_url", normalized)
        }

    /** What to show in the settings field (raw value, so "off" stays visible). */
    val logUrlField: String
        get() = str("log_url").ifBlank { BuildConfig.DEFAULT_LOG_URL }

    var bubbleX: Int
        get() = sp.getInt("bubble_x", 24)
        set(v) = sp.edit().putInt("bubble_x", v).apply()

    var bubbleY: Int
        get() = sp.getInt("bubble_y", 400)
        set(v) = sp.edit().putInt("bubble_y", v).apply()

    fun apiKey(vendor: String) = str("key_$vendor").trim()
    fun setApiKey(vendor: String, key: String) = put("key_$vendor", key.trim())

    fun sttModel(p: SttProvider) = str("stt_model_${p.id}").ifBlank { p.defaultModel }
    fun setSttModel(p: SttProvider, m: String) = put("stt_model_${p.id}", m.trim())

    fun llmModel(p: LlmProvider) = str("llm_model_${p.id}").ifBlank { p.defaultModel }
    fun setLlmModel(p: LlmProvider, m: String) = put("llm_model_${p.id}", m.trim())

    /** Model names last fetched from a provider's API (see ModelCatalog), keyed like "stt_openai". */
    fun fetchedModels(slot: String): List<String> =
        str("models_$slot").split('\n').filter { it.isNotBlank() }
    fun setFetchedModels(slot: String, models: List<String>) = put("models_$slot", models.joinToString("\n"))
}
