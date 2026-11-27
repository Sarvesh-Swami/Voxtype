package app.speaker.dictate

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Main screen: dictate in-app, set up permissions, run the floating bubble, configure engines and keys. */
class MainActivity : Activity(), DictationEngine.Listener {

    private companion object {
        /** The open bottom tab, kept across a rotation. */
        const val STATE_TAB = "ui_tab"
    }

    private lateinit var prefs: Prefs
    private lateinit var engine: DictationEngine

    private lateinit var btnTry: ImageButton
    private lateinit var txtTryStatus: TextView
    private lateinit var txtTryHint: TextView
    private lateinit var txtResult: EditText
    private lateinit var btnUpdate: Button
    private lateinit var btnBubble: Button
    private lateinit var txtBubbleState: TextView
    private lateinit var cardSetup: View
    private lateinit var setupRows: LinearLayout
    private lateinit var txtSetupProgress: TextView
    private lateinit var swAutoType: Switch
    private lateinit var swStopOnBlur: Switch
    private lateinit var swIsland: Switch
    private lateinit var swShowBubble: Switch
    private lateinit var swPolish: Switch
    private lateinit var polishOptions: View
    private lateinit var spnStt: Spinner
    private lateinit var rowSttModel: View
    private lateinit var edtSttModel: EditText
    private lateinit var edtLanguage: EditText
    private lateinit var spnLlm: Spinner
    private lateinit var edtLlmModel: EditText
    private lateinit var edtPrompt: EditText
    private lateinit var edtCustomUrl: EditText
    private lateinit var edtLogUrl: EditText
    private val keyFields = mutableMapOf<String, EditText>()
    private lateinit var sttPicker: ModelPicker
    private lateinit var llmPicker: ModelPicker

    private var shownStt = SttProvider.BUILTIN
    private var shownLlm = LlmProvider.OPENAI
    private var micPulse: ObjectAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui("Activity onCreate (restored=${savedInstanceState != null})")
        setContentView(R.layout.activity_main)
        applySystemBarPadding()
        prefs = Prefs(this)
        engine = DictationEngine(this, this, "app")
        // The bubble may be listening for the wake word: borrow the microphone while this screen dictates.
        engine.micHook = { opening -> BubbleService.holdWake(opening) }

        btnTry = findViewById(R.id.btnTry)
        txtTryStatus = findViewById(R.id.txtTryStatus)
        txtTryHint = findViewById(R.id.txtTryHint)
        txtResult = findViewById(R.id.txtResult)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnBubble = findViewById(R.id.btnBubble)
        txtBubbleState = findViewById(R.id.txtBubbleState)
        cardSetup = findViewById(R.id.cardSetup)
        setupRows = findViewById(R.id.setupRows)
        txtSetupProgress = findViewById(R.id.txtSetupProgress)
        swAutoType = findViewById(R.id.swAutoType)
        swStopOnBlur = findViewById(R.id.swStopOnBlur)
        swIsland = findViewById(R.id.swIsland)
        swShowBubble = findViewById(R.id.swShowBubble)
        swPolish = findViewById(R.id.swPolish)
        polishOptions = findViewById(R.id.polishOptions)
        spnStt = findViewById(R.id.spnStt)
        rowSttModel = findViewById(R.id.rowSttModel)
        edtSttModel = findViewById(R.id.edtSttModel)
        edtLanguage = findViewById(R.id.edtLanguage)
        spnLlm = findViewById(R.id.spnLlm)
        edtLlmModel = findViewById(R.id.edtLlmModel)
        edtPrompt = findViewById(R.id.edtPrompt)
        edtPrompt.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) { refreshPromptLabel(s?.toString() ?: "") }
        })
        edtCustomUrl = findViewById(R.id.edtCustomUrl)
        edtLogUrl = findViewById(R.id.edtLogUrl)

        findViewById<TextView>(R.id.txtVersion).text = "v${BuildConfig.VERSION_NAME}"
        findViewById<TextView>(R.id.txtFooter).text =
            "VoxType v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · your keys stay on this phone"

        sttPicker = ModelPicker(
            R.id.spnSttModel, R.id.edtSttModel, R.id.btnSttModels,
            slot = { ModelCatalog.sttSlot(shownStt) },
            choices = { ModelCatalog.sttChoices(prefs, shownStt) },
            fetch = { ModelCatalog.fetchStt(prefs, shownStt) },
            missingKey = {
                val p = shownStt
                if (p == SttProvider.BUILTIN || p == SttProvider.CUSTOM || prefs.apiKey(p.vendor).isNotEmpty()) null
                else keyLabel(p.vendor)
            },
        )
        llmPicker = ModelPicker(
            R.id.spnLlmModel, R.id.edtLlmModel, R.id.btnLlmModels,
            slot = { ModelCatalog.llmSlot(shownLlm) },
            choices = { ModelCatalog.llmChoices(prefs, shownLlm) },
            fetch = { ModelCatalog.fetchLlm(prefs, shownLlm) },
            missingKey = {
                val p = shownLlm
                if (p == LlmProvider.CUSTOM || prefs.apiKey(p.vendor).isNotEmpty()) null else keyLabel(p.vendor)
            },
        )
        buildKeyFields()
        setupSpinners()
        loadSettings()
        wireActions()
        applyFlavor()
        setupNotes()
        setupWake()
        setupCharacters()
        setupSaveButtons()
        setupTabs(savedInstanceState?.getInt(STATE_TAB) ?: 0)
    }

    // ---- Bottom tabs: Home, Voice, AI, More (one page shown at a time; the website's nav look) ----

    private val tabIds = intArrayOf(R.id.tabHome, R.id.tabVoice, R.id.tabAi, R.id.tabMore)
    private val pageIds = intArrayOf(R.id.pageHome, R.id.pageVoice, R.id.pageAi, R.id.pageMore)
    private var currentTab = 0

    private fun setupTabs(start: Int) {
        tabIds.forEachIndexed { i, id -> findViewById<View>(id).setOnClickListener { showTab(i) } }
        showTab(start.coerceIn(0, tabIds.size - 1), log = false)
    }

    private fun showTab(index: Int, log: Boolean = true) {
        if (log && index != currentTab) ui("Tab: ${listOf("Home", "Voice", "AI", "More")[index]}")
        currentTab = index
        pageIds.forEachIndexed { i, id -> findViewById<View>(id).visibility = if (i == index) View.VISIBLE else View.GONE }
        tabIds.forEachIndexed { i, id ->
            findViewById<TextView>(id).apply {
                setBackgroundResource(if (i == index) R.drawable.bg_tab_on else R.drawable.bg_tab_off)
                isSelected = i == index
                contentDescription = "$text tab" + if (i == index) ", selected" else ""
            }
        }
        currentFocus?.clearFocus()
        findViewById<android.widget.ScrollView>(R.id.scroll).scrollTo(0, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, currentTab)
    }

    /**
     * Text fields save by themselves when the screen is left, but a visible Save is reassuring: each field gets a
     * Save button that appears as soon as its text differs from what's saved, and disappears once saved.
     */
    private fun setupSaveButtons() {
        addSaveButton(edtSttModel, { prefs.sttModel(shownStt) }) { prefs.setSttModel(shownStt, it); true }
        addSaveButton(edtLanguage, { prefs.language }) { prefs.language = it; true }
        addSaveButton(edtLlmModel, { prefs.llmModel(shownLlm) }) { prefs.setLlmModel(shownLlm, it); true }
        addSaveButton(edtPrompt, { prefs.polishPrompt }) { prefs.polishPrompt = it; promptShown = prefs.polishPrompt; refreshPromptLabel(); true }
        addSaveButton(edtCustomUrl, { prefs.customBaseUrl }) { prefs.customBaseUrl = it; true }
        keyFields.forEach { (vendor, field) ->
            addSaveButton(field, { prefs.apiKey(vendor) }) { prefs.setApiKey(vendor, it); true }
        }
        if (BuildConfig.DEV_TOOLS) addSaveButton(edtLogUrl, { prefs.logUrlField }) {
            prefs.logUrl = it; RemoteLog.setUrl(prefs.logUrl); true
        }
    }

    /**
     * Puts a Save button under [field]. It shows while the text differs from [saved] (and the field is visible);
     * tapping it calls [save] (false = not saved, e.g. invalid), then shows what was actually stored.
     */
    private fun addSaveButton(field: EditText, saved: () -> String, save: (String) -> Boolean) {
        val parent = field.parent as? LinearLayout ?: return
        val btn = Button(this, null, 0, R.style.ButtonTonal).apply {
            text = "Save"; isAllCaps = false; visibility = View.GONE
        }
        parent.addView(btn, parent.indexOfChild(field) + 1,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                topMargin = dp(8); gravity = android.view.Gravity.END
            })
        fun refresh() {
            val changed = field.text.toString().trim() != saved().trim()
            btn.visibility = if (changed && field.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = refresh()
        })
        btn.setOnClickListener {
            if (!save(field.text.toString())) { refresh(); return@setOnClickListener }
            // Show what was stored (a setting may trim the text or fall back to a default).
            val stored = saved()
            if (field.text.toString() != stored) field.setText(stored)
            field.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(field.windowToken, 0)
            ui("Saved a setting from its Save button")
            toast("Saved")
            BubbleService.refresh(this)
            refresh()
        }
        refresh()
    }

    /**
     * Characters card: one tile per [Characters] entry with a live preview. Tapping a tile makes it the floating
     * character (a running bubble switches as soon as it's idle). Premium ones show their price; while testing they
     * are unlocked for everyone ([Characters.PREMIUM_UNLOCKED_FOR_TESTING]).
     */
    private fun setupCharacters() {
        // Only one character to pick (premium ones hidden until launch): no card.
        if (Characters.ALL.size < 2) { findViewById<View>(R.id.cardCharacters).visibility = View.GONE; return }
        val row = findViewById<LinearLayout>(R.id.rowCharacters)
        val state = findViewById<TextView>(R.id.txtCharacter)
        row.removeAllViews()
        val tiles = mutableListOf<Triple<Characters.Info, LinearLayout, TextView>>()
        fun refresh() {
            val current = Characters.byId(prefs.character)
            state.text = current.name
            tiles.forEach { (info, tile, status) ->
                val on = info.id == current.id
                tile.setBackgroundResource(if (on) R.drawable.bg_char_tile_on else R.drawable.bg_char_tile)
                status.text = when {
                    on -> "✓ In use"
                    info.premium && Characters.PREMIUM_UNLOCKED_FOR_TESTING -> "${info.price} · free while testing"
                    info.premium -> "${info.price} · 🔒"
                    else -> "Free · Tap to use"
                }
                status.setTextColor(getColor(if (on) R.color.brand else R.color.text_secondary))
            }
        }
        Characters.ALL.forEachIndexed { i, info ->
            val preview = Characters.create(this, info.id).apply {
                still = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setBackgroundResource(R.drawable.bg_char_stage)
            }
            val status = TextView(this).apply { textSize = 12f; setPadding(dp(2), dp(6), 0, 0) }
            val nameRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(8), 0, 0)
                addView(TextView(this@MainActivity).apply {
                    text = info.name; textSize = 15f
                    setTextColor(getColor(R.color.text_primary)); typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                if (info.premium) addView(TextView(this@MainActivity).apply {
                    text = "PREMIUM"; textSize = 9f; typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(0xFF3A2A00.toInt()); setBackgroundResource(R.drawable.bg_premium)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
            }
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(10))
                isClickable = true; isFocusable = true
                contentDescription = "${info.name}: ${info.tagline}"
                addView(preview, LinearLayout.LayoutParams(dp(104), dp(184)))
                addView(nameRow)
                addView(TextView(this@MainActivity).apply {
                    text = info.tagline; textSize = 11.5f; maxLines = 2
                    setTextColor(getColor(R.color.text_secondary)); setPadding(dp(2), dp(2), 0, 0)
                }, LinearLayout.LayoutParams(dp(104), LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(status)
                setOnClickListener {
                    if (prefs.character == info.id) return@setOnClickListener
                    if (!Characters.unlocked(info)) { toast("${info.name} is a premium character (${info.price})"); return@setOnClickListener }
                    prefs.character = info.id
                    ui("Character chosen: ${info.id}")
                    preview.mode = CharacterBubble.Mode.VIBING
                    preview.postDelayed({ preview.mode = CharacterBubble.Mode.LISTENING }, 450)
                    BubbleService.refresh(this@MainActivity)
                    refresh()
                    toast("${info.name} is your floating character")
                }
            }
            row.addView(tile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) marginStart = dp(10)
            })
            tiles += Triple(info, tile, status)
            // Show the "laptop open" pose in the store.
            preview.postDelayed({ preview.mode = CharacterBubble.Mode.LISTENING }, 500L + i * 200L)
        }
        refresh()
    }

    /** Notes card: start a voice note, open the Notes screen, AI cleanup on/off. */
    private fun setupNotes() {
        findViewById<Button>(R.id.btnTakeNote).setOnClickListener {
            ui("Tap: Take a note")
            if (!hasMic()) { toast("Allow the microphone first"); requestPerms(); return@setOnClickListener }
            if (BubbleService.noteActive) { toast("Already taking a note. Say “save it” when you're done"); return@setOnClickListener }
            saveSettings()
            BubbleService.startNote(this)
            toast("Listening… say your note, then “save it”")
            findViewById<View>(R.id.btnTakeNote).postDelayed({ refreshStatus() }, 500)
        }
        findViewById<Button>(R.id.btnOpenNotes).setOnClickListener {
            ui("Tap: Open my notes")
            startActivity(Intent(this, NotesActivity::class.java))
        }
        findViewById<Switch>(R.id.swNoteCleanup).apply {
            isChecked = prefs.noteCleanup
            setOnCheckedChangeListener { _, on -> prefs.noteCleanup = on; ui("Notes AI cleanup ${if (on) "on" else "off"}") }
        }
        refreshNotesCount()
    }

    /** Wake word card: on/off (with a clear explanation first), the phrase, and a 20-second test. */
    private fun setupWake() {
        val sw = findViewById<Switch>(R.id.swWake)
        val name = findViewById<EditText>(R.id.edtWakeName)
        name.setText(prefs.wakeName)
        sw.isChecked = prefs.wakeEnabled
        findViewById<Switch>(R.id.swWakeCommands).apply {
            isChecked = prefs.commandsEnabled
            setOnCheckedChangeListener { _, on ->
                if (on == prefs.commandsEnabled) return@setOnCheckedChangeListener
                prefs.commandsEnabled = on
                ui("Voice commands ${if (on) "ON" else "OFF"}")
                refreshWakeState()
                toast(if (on) "Say “${prefs.wakeName}, set a timer for 5 minutes, go ahead”" else "The wake word only takes notes now")
            }
        }

        fun saveName(): Boolean {
            val typed = WakePhrase.display(name.text.toString())
            if (typed.isEmpty()) {
                toast("Type a wake word, e.g. Hey Voxy")
                name.setText(prefs.wakeName)
                return false
            }
            if (WakePhrase.words(typed).size == 1 && typed.length < 6) toast("Short wake words trigger by mistake more often. Try adding “Hey”")
            if (typed != prefs.wakeName) {
                prefs.wakeName = typed
                if (prefs.wakeSpellings.isNotEmpty()) {
                    prefs.wakeSpellings = emptyList() // they were recorded for the old name
                    toast("New wake word typed. Tap 🎙 Set by voice to record it for best results")
                }
                ui("Wake word set to \"$typed\" (typed)")
                BubbleService.refresh(this)
                refreshWakeSource()
            }
            if (name.text.toString() != typed) name.setText(typed)
            return true
        }
        name.setOnEditorActionListener { v, _, _ -> saveName(); v.clearFocus(); false }
        addSaveButton(name, { prefs.wakeName }) { saveName() }
        name.setOnFocusChangeListener { _, focused -> if (!focused) saveName() }

        sw.setOnCheckedChangeListener { _, on ->
            if (on == prefs.wakeEnabled) return@setOnCheckedChangeListener
            if (!on) {
                prefs.wakeEnabled = false
                ui("Wake word OFF")
                BubbleService.refresh(this)
                refreshWakeState()
                return@setOnCheckedChangeListener
            }
            if (!WakeListener.supported(this)) {
                toast("This phone can't listen for a wake word (needs Android 13+ with on-device speech recognition)")
                sw.isChecked = false
                return@setOnCheckedChangeListener
            }
            if (!saveName()) { sw.isChecked = false; return@setOnCheckedChangeListener }
            android.app.AlertDialog.Builder(this)
                .setTitle("Listen for “${prefs.wakeName}”?")
                .setMessage(
                    "While the floating bubble is on screen, VoxType keeps the microphone on and listens for your wake word. " +
                        "Say it, then your note, then “save it”. If you say nothing for 6 seconds, it goes back to listening.\n\n" +
                        "• Your phone's own offline speech recognition listens. Nothing is recorded, stored or sent until you say the wake word.\n" +
                        "• It stops while the bubble is hidden or the screen is off, and while you dictate.\n" +
                        "• Android shows the microphone indicator while it listens.\n" +
                        "• It uses extra battery while the bubble is on screen.\n\n" +
                        "Turn it off here any time."
                )
                .setPositiveButton("Turn on") { _, _ ->
                    if (!hasMic()) { toast("Allow the microphone first"); requestPerms(); sw.isChecked = false; return@setPositiveButton }
                    prefs.wakeEnabled = true
                    ui("Wake word ON (\"${prefs.wakeName}\")")
                    if (BubbleService.isRunning) BubbleService.refresh(this) else {
                        saveSettings()
                        startForegroundService(Intent(this, BubbleService::class.java))
                    }
                    toast(if (prefs.showBubble) "Say “${prefs.wakeName}” while the bubble is on screen"
                        else "Turn on the floating bubble too: the wake word only listens while it's on screen")
                    sw.postDelayed({ refreshStatus(); refreshWakeState() }, 800)
                }
                .setNegativeButton("Cancel") { _, _ -> sw.isChecked = false }
                .setOnCancelListener { sw.isChecked = false }
                .show()
        }

        findViewById<Button>(R.id.btnWakeContacts).setOnClickListener {
            ui("Tap: Allow contacts for voice commands")
            android.app.AlertDialog.Builder(this)
                .setTitle("Allow VoxType to look up contacts?")
                .setMessage("So you can say “call Mom” or “WhatsApp Rahul saying I'm late, go ahead”.\n\n" +
                    "• VoxType looks up the name you said in your contacts, on this phone, only when such a command runs.\n" +
                    "• Your contacts are never stored, copied or sent anywhere.\n" +
                    "• Calls and messages are never sent by themselves: the dialer or WhatsApp opens and you tap Call or Send.")
                .setPositiveButton("Continue") { _, _ -> requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 2) }
                .setNegativeButton("Not now", null)
                .show()
        }

        findViewById<Button>(R.id.btnWakeReplies).setOnClickListener {
            ui("Tap: Allow replying to messages")
            android.app.AlertDialog.Builder(this)
                .setTitle("Allow VoxType to reply to messages?")
                .setMessage("So you can say “reply to Rahul saying I'll call you later, go ahead” and the reply is sent " +
                    "without opening the app, the way a smartwatch replies.\n\n" +
                    "• Android calls this “notification access”. VoxType uses it only to find the reply button of " +
                    "recent message notifications (WhatsApp, Telegram, SMS…).\n" +
                    "• It keeps only the sender's name and that reply button, in memory, while the notification is " +
                    "there. It doesn't read, store or send your messages, with one exception you control: in roast mode " +
                    "(off unless you say “roast mode on”), the latest WhatsApp message from someone on your roast list is " +
                    "read and sent to your AI provider to write a comeback. It's never stored.\n" +
                    "• A reply is only sent when you say it and finish with “go ahead”, or while WhatsApp auto-reply is on " +
                    "(“I'm studying for 2 hours, auto-reply, go ahead”): then each person who messages you on WhatsApp " +
                    "(not groups) gets one automated reply, until it ends.\n\n" +
                    "On the next screen, turn on “VoxType replies”. You can turn it off there any time.")
                .setPositiveButton("Continue") { _, _ -> ReplyListener.openSettings(this) }
                .setNegativeButton("Not now", null)
                .show()
        }

        findViewById<Button>(R.id.btnWakeVoice).setOnClickListener {
            ui("Tap: Set wake word by voice")
            if (!hasMic()) { toast("Allow the microphone first"); requestPerms(); return@setOnClickListener }
            if (!WakeListener.supported(this)) {
                toast("This phone can't listen for a wake word (needs Android 13+ with on-device speech recognition)")
                return@setOnClickListener
            }
            if (engine.state != DictationEngine.State.IDLE) { toast("Finish the dictation first"); return@setOnClickListener }
            name.clearFocus()
            wakeSetup = WakeVoiceSetup(this) {
                name.setText(prefs.wakeName)
                refreshWakeSource()
                refreshWakeState()
                BubbleService.refresh(this)
            }.also { it.show() }
        }
        refreshWakeSource()

        findViewById<Button>(R.id.btnWakeTest).setOnClickListener {
            ui("Tap: Test wake word")
            if (!hasMic()) { toast("Allow the microphone first"); requestPerms(); return@setOnClickListener }
            if (!WakeListener.supported(this)) { toast("This phone can't listen for a wake word (needs Android 13+ with on-device speech recognition)"); return@setOnClickListener }
            if (!saveName()) return@setOnClickListener
            val intent = Intent(this, BubbleService::class.java).setAction(BubbleService.ACTION_WAKE_TEST)
            if (BubbleService.isRunning) startService(intent) else { saveSettings(); startForegroundService(intent) }
            it.postDelayed({ refreshStatus(); refreshWakeState() }, 800)
        }
        refreshWakeState()
    }

    private var wakeSetup: WakeVoiceSetup? = null

    /** Under the wake word: typed, or recorded by voice (and which spellings it listens for). */
    private fun refreshWakeSource() {
        val spellings = prefs.wakeSpellings
        findViewById<TextView>(R.id.txtWakeSource).text = if (spellings.isEmpty())
            "✎ Typed. Recording it with 🎙 Set by voice makes it wake up more reliably."
        else "🎙 Recorded by voice. Listens for: " + spellings.joinToString(", ") { "“$it”" }
    }

    private fun refreshWakeState() {
        findViewById<View>(R.id.btnWakeContacts).visibility =
            if (prefs.commandsEnabled && !Contacts.allowed(this)) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnWakeReplies).visibility =
            if (prefs.commandsEnabled && !ReplyListener.allowed(this)) View.VISIBLE else View.GONE
        val label = findViewById<TextView>(R.id.txtWakeState)
        val (text, color) = when {
            !prefs.wakeEnabled -> "Off" to R.color.text_secondary
            BubbleService.wakeListening -> "● Listening" to R.color.success
            !BubbleService.isRunning || !prefs.showBubble -> "Start the bubble" to R.color.warning
            else -> "Paused" to R.color.text_secondary
        }
        label.text = text
        label.setTextColor(getColor(color))
    }

    private fun refreshNotesCount() {
        val n = NoteStore.count(this)
        findViewById<TextView>(R.id.txtNotesCount).text = if (n == 1) "1 note" else "$n notes"
    }

    /** Without dev tools (all release builds): hide the sideload Update button and the remote-log URL. */
    private fun applyFlavor() {
        if (BuildConfig.DEV_TOOLS) return
        btnUpdate.visibility = View.GONE
        edtLogUrl.visibility = View.GONE
        findViewById<View>(R.id.lblLogUrl).visibility = View.GONE
        findViewById<View>(R.id.btnTestLog).visibility = View.GONE
        findViewById<TextView>(R.id.txtLogsBody).text =
            "Having a problem? Copy or share a diagnostic log with support. Nothing is sent automatically, " +
                "and the words you dictate are never written to the log."
    }

    private fun wireActions() {
        btnTry.setOnClickListener {
            ui("Tap: in-app mic (state=${engine.state})")
            if (!hasMic()) { requestPerms(); return@setOnClickListener }
            saveSettings()
            engine.toggle()
        }
        findViewById<Button>(R.id.btnCopy).setOnClickListener {
            ui("Tap: Copy text (${txtResult.text.length} chars)")
            copy("Dictation", txtResult.text)
            toast("Copied")
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            ui("Tap: Clear text")
            txtResult.setText("")
            resultBase = ""
        }
        btnBubble.setOnClickListener { ui("Tap: ${btnBubble.text}"); toggleBubble() }
        btnUpdate.setOnClickListener {
            ui("Tap: Update")
            saveSettings()
            btnUpdate.isEnabled = false
            btnUpdate.text = "Checking…"
            Updater.checkAndInstall(this) { msg ->
                btnUpdate.isEnabled = true
                btnUpdate.text = "Update"
                toast(msg)
            }
        }
        swAutoType.setOnCheckedChangeListener { _, on -> ui("Toggle: auto-type = $on"); prefs.autoInsert = on }
        swStopOnBlur.setOnCheckedChangeListener { _, on -> ui("Toggle: stop when leaving text field = $on"); prefs.stopOnFocusLoss = on }
        swIsland.setOnCheckedChangeListener { _, on ->
            if (prefs.islandMedia == on) return@setOnCheckedChangeListener
            ui("Toggle: island/media controls = $on"); prefs.islandMedia = on; BubbleService.refresh(this)
        }
        swShowBubble.setOnCheckedChangeListener { _, on ->
            if (prefs.showBubble == on) return@setOnCheckedChangeListener
            ui("Toggle: show floating bubble = $on"); prefs.showBubble = on; BubbleService.refresh(this)
        }
        swPolish.setOnCheckedChangeListener { _, on ->
            polishOptions.visibility = if (on) View.VISIBLE else View.GONE
            findViewById<View>(R.id.btnEditPrompt).visibility = if (on) View.VISIBLE else View.GONE
            if (prefs.polishEnabled == on) return@setOnCheckedChangeListener // just loading settings
            ui("Toggle: AI rewrite = $on")
            if (on) showPromptDialog(enabling = true) else prefs.polishEnabled = false
        }
        findViewById<Switch>(R.id.swHistory).setOnCheckedChangeListener { _, on ->
            if (prefs.keepHistory == on) return@setOnCheckedChangeListener
            ui("Toggle: keep recent dictations = $on"); prefs.keepHistory = on
            if (!on) {
                RewriteHistory.clear(this)
                toast("Recent dictations cleared and turned off")
            }
        }
        findViewById<Button>(R.id.btnHistory).setOnClickListener { ui("Tap: Recent dictations"); showHistory() }
        findViewById<Button>(R.id.btnEditPrompt).setOnClickListener {
            ui("Tap: Prompt button (active: \"${Prompts.activeName(prefs)}\")")
            showPromptDialog(enabling = false)
        }
        findViewById<Button>(R.id.btnTestLog).setOnClickListener {
            ui("Tap: Test log URL")
            saveSettings()
            val url = prefs.logUrl
            if (url.isEmpty()) { toast("Enter your log URL first (or use Copy)"); return@setOnClickListener }
            toast("Testing…")
            RemoteLog.test(url) { toast(it) }
        }
        findViewById<View>(R.id.btnPrivacy).setOnClickListener { ui("Tap: Privacy"); showPrivacy() }
        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener {
            ui("Tap: Copy logs")
            copy("VoxType logs", RemoteLog.recentText())
            toast("Logs copied. Paste them anywhere")
        }
        findViewById<Button>(R.id.btnShareLogs).setOnClickListener {
            ui("Tap: Share logs")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "VoxType logs")
                putExtra(Intent.EXTRA_TEXT, RemoteLog.recentText())
            }
            startActivity(Intent.createChooser(send, "Share logs"))
        }
    }

    override fun onResume() {
        super.onResume()
        ui("Settings screen opened (multi-window=$isInMultiWindowMode)")
        // The bubble's quick menu can switch AI rewrite or the prompt while this screen is in the background.
        // Pick those up now, or onPause would save the stale values over them.
        if (swPolish.isChecked != prefs.polishEnabled) swPolish.isChecked = prefs.polishEnabled
        if (edtPrompt.text.toString().trim() != prefs.polishPrompt.trim()) showPrompt()
        refreshPromptLabel()
        refreshStatus()
        refreshNotesCount()
        refreshWakeState()
        if (BuildConfig.DEV_TOOLS) Updater.check(this) { info ->
            if (info != null && info.versionCode > BuildConfig.VERSION_CODE) {
                btnUpdate.text = "Update to v${info.versionName}"
                btnUpdate.setBackgroundResource(R.drawable.bg_pill_success)
            }
        }
    }

    override fun onPause() {
        saveSettings()
        ui("Settings screen left. Saved: " + settingsSummary())
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        ui("Activity onStart")
    }

    override fun onStop() {
        ui("Activity onStop (in-app dictation state=${engine.state}, bubble running=${BubbleService.isRunning})")
        // The in-app mic has no foreground service: Android blocks it in the background anyway, and an
        // app must not keep listening once the user has left it. The bubble is for other apps.
        engine.stopIfActive("app moved to the background")
        if (wakeSetup?.isShowing == true) { ui("Wake word setup closed: app moved to the background"); wakeSetup?.dismiss() }
        super.onStop()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration?) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        ui("Multi-window mode changed: $isInMultiWindowMode")
    }

    override fun onDestroy() {
        ui("Activity onDestroy (isFinishing=$isFinishing, in-app dictation state=${engine.state}); releasing in-app engine")
        micPulse?.cancel()
        engine.release()
        BubbleService.holdWake(false)
        super.onDestroy()
    }

    private fun ui(msg: String) = android.util.Log.i("Speaker.ui", msg)

    /** Shows the active prompt's name on the AI rewrite button ("Prompt: Professional · Edit"). */
    private fun refreshPromptLabel(text: String = prefs.polishPrompt) {
        findViewById<Button>(R.id.btnEditPrompt).text = "Prompt: ${Prompts.nameFor(prefs, text)} · Edit"
    }

    /**
     * Prompt editor. Opened when AI rewrite is switched on (Cancel leaves it off) and from the Prompt button.
     * One row of tabs: "＋ Custom", the user's saved prompts (★) and the presets. The selected tab is highlighted.
     * Custom clears the box and shows a Name field with "Save to my prompts" right below it (no second dialog).
     * Editing a preset's text turns it into Custom. Long-press a ★ prompt to rename or delete it.
     */
    private fun showPromptDialog(enabling: Boolean) {
        val custom = Prompts.CUSTOM
        val field = EditText(this, null, 0, R.style.Field).apply {
            setText(prefs.polishPrompt)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 4
            maxLines = 8
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            hint = "Type your own prompt, e.g. Reply like a friendly support agent"
        }
        val nameField = EditText(this, null, 0, R.style.Field).apply {
            hint = "Name it, e.g. Work email"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            filters = arrayOf(android.text.InputFilter.LengthFilter(Prompts.MAX_NAME))
        }
        val btnSave = Button(this, null, 0, R.style.ButtonTonal).apply { text = "Save to my prompts"; isAllCaps = false }
        fun label(t: String) = TextView(this, null, 0, R.style.Label).apply { text = t }
        val customBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("NAME (TO SAVE IT FOR LATER)"))
            addView(nameField, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            addView(btnSave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) })
        }

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val brand = getColor(R.color.brand)
        var selected = Prompts.nameFor(prefs, field.text.toString())
        var quiet = false // true while we set the box's text ourselves

        fun select(name: String) {
            selected = name
            customBox.visibility = if (name == custom) View.VISIBLE else View.GONE
            for (i in 0 until tabs.childCount) {
                val b = tabs.getChildAt(i) as Button
                val on = b.tag == name
                b.setBackgroundResource(if (on) R.drawable.bg_button_primary else R.drawable.bg_button_tonal)
                b.setTextColor(if (on) getColor(R.color.ink) else (b.getTag(R.id.btnEditPrompt) as Int))
            }
        }
        fun setBox(t: String) { quiet = true; field.setText(t); field.setSelection(field.text.length); quiet = false }
        fun tab(label: String, key: String, onTap: () -> Unit, onLong: (() -> Unit)? = null) =
            Button(this, null, 0, R.style.ButtonTonal).apply {
                text = label
                tag = key
                isAllCaps = false
                setTag(R.id.btnEditPrompt, currentTextColor) // normal text colour, restored when deselected
                setOnClickListener { onTap() }
                if (onLong != null) setOnLongClickListener { onLong(); true }
            }
        fun tabParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(8) }

        lateinit var rebuild: () -> Unit
        rebuild = {
            tabs.removeAllViews()
            tabs.addView(tab("＋ Custom", custom, {
                ui("Prompt tab: Custom")
                if (selected != custom) { setBox(""); nameField.setText("") }
                select(custom)
                showKeyboard(field)
            }), tabParams())
            prefs.savedPrompts.forEach { item ->
                tabs.addView(tab("★ ${item.name}", item.name, {
                    ui("Prompt tab: saved \"${item.name}\" (${item.text.length} chars)")
                    setBox(item.text); select(item.name)
                }, {
                    savedPromptOptions(item) { rebuild(); select(Prompts.nameFor(prefs, field.text.toString())) }
                }), tabParams())
            }
            Prompts.BUILT_IN.forEach { item ->
                tabs.addView(tab(item.name, item.name, {
                    ui("Prompt tab: preset \"${item.name}\" (${item.text.length} chars)")
                    setBox(item.text); select(item.name)
                }), tabParams())
            }
            select(selected)
        }
        rebuild()

        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                if (quiet) return
                val t = s?.toString() ?: ""
                // Typing your own text makes it Custom; an empty box stays Custom while you're on that tab.
                select(if (t.isBlank() && selected == custom) custom else Prompts.nameFor(prefs, t))
            }
        })

        btnSave.setOnClickListener {
            val text = field.text.toString().trim()
            val name = nameField.text.toString().trim()
            when {
                text.isEmpty() -> { toast("Type your prompt in the box first"); showKeyboard(field) }
                name.isEmpty() -> { toast("Give it a name so you can find it later"); showKeyboard(nameField) }
                Prompts.BUILT_IN.any { it.name.equals(name, ignoreCase = true) } || name.equals(custom, ignoreCase = true) ->
                    toast("“$name” is already taken by a preset. Pick another name")
                else -> {
                    val replacing = Prompts.exists(prefs, name)
                    if (Prompts.save(prefs, name, text)) {
                        val savedName = prefs.savedPrompts.first { it.name.equals(name, ignoreCase = true) }.name
                        ui("Saved prompt \"$savedName\" (${text.length} chars, replaced=$replacing, total=${prefs.savedPrompts.size})")
                        toast(if (replacing) "Updated “$savedName”" else "Saved “$savedName”. It's now in your tabs")
                        selected = savedName
                        rebuild()
                    } else toast("You can keep up to ${Prompts.MAX_SAVED} prompts. Long-press one to delete it")
                }
            }
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(TextView(this@MainActivity, null, 0, R.style.Body).apply {
                text = "Pick a prompt, or tap ＋ Custom to write your own. When you tap Send, your whole draft goes to the AI with this prompt. Long-press a ★ prompt to rename or delete it."
            })
            addView(android.widget.HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(tabs)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            addView(label("PROMPT"))
            addView(field, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            addView(customBox)
        }
        var saved = false
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(if (enabling) "Turn on AI rewrite" else "AI rewrite prompt")
            .setView(android.widget.ScrollView(this).apply { addView(body) })
            .setPositiveButton(if (enabling) "Turn on" else "Use this prompt") { _, _ ->
                saved = true
                val p = field.text.toString().trim()
                prefs.polishPrompt = p // blank falls back to the default clean-up prompt
                showPrompt()
                refreshPromptLabel()
                prefs.polishEnabled = true
                ui("Prompt in use: \"${Prompts.activeName(prefs)}\" (${p.length} chars, AI rewrite on)")
                val llm = LlmProvider.from(prefs.llmProvider)
                if (prefs.apiKey(llm.vendor).isBlank()) {
                    toast("AI rewrite is on. Add your ${llm.label} API key in API keys below")
                } else toast("AI rewrite is on (${llm.label}) · Prompt: ${Prompts.activeName(prefs)}")
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnDismissListener {
            if (enabling && !saved) {
                ui("Prompt dialog cancelled: AI rewrite stays off")
                swPolish.isChecked = false
            }
        }
        // Let the keyboard push the dialog up instead of covering the Name field and Save button.
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        // AlertDialog blocks the keyboard if it decides the custom view has no text box; make sure typing works.
        dialog.window?.clearFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
    }

    /** Focuses [v] and opens the keyboard for it (after layout, so it works inside dialogs too). */
    private fun showKeyboard(v: View) {
        v.requestFocus()
        v.post {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Long-press menu for a saved prompt: rename or delete. */
    private fun savedPromptOptions(item: PromptItem, done: () -> Unit) {
        android.app.AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0) {
                    val name = EditText(this, null, 0, R.style.Field).apply {
                        setSingleLine()
                        filters = arrayOf(android.text.InputFilter.LengthFilter(Prompts.MAX_NAME))
                        setText(item.name); setSelection(text.length)
                    }
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Rename prompt")
                        .setView(LinearLayout(this).apply { setPadding(dp(22), dp(8), dp(22), 0); addView(name, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)) })
                        .setPositiveButton("Rename") { _, _ ->
                            val n = name.text.toString().trim()
                            when {
                                n.isEmpty() || n == item.name -> Unit
                                Prompts.BUILT_IN.any { it.name.equals(n, ignoreCase = true) } -> toast("“$n” is a preset name. Pick another name")
                                prefs.savedPrompts.any { it.name.equals(n, ignoreCase = true) && it.name != item.name } -> toast("You already have a prompt called “$n”")
                                else -> { Prompts.rename(prefs, item.name, n); ui("Renamed prompt \"${item.name}\" -> \"$n\""); refreshPromptLabel(); done() }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    android.app.AlertDialog.Builder(this)
                        .setMessage("Delete “${item.name}”?")
                        .setPositiveButton("Delete") { _, _ ->
                            Prompts.delete(prefs, item.name)
                            ui("Deleted prompt \"${item.name}\" (total=${prefs.savedPrompts.size})")
                            toast("Deleted “${item.name}”")
                            refreshPromptLabel(); done()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .show()
    }

    // ---------------- layout / system bars ----------------

    /**
     * Android 15+ draws edge-to-edge. The gradient header extends under the status bar (padded by its
     * height); the rest of the layout is padded for the navigation bar, cutouts and keyboard.
     */
    private fun applySystemBarPadding() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 30 && !dark) {
            // Dark navigation-bar icons on our light background; status bar stays light-on-gradient.
            // Light paper top bar and tab bar: dark status- and navigation-bar icons.
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            window.insetsController?.setSystemBarsAppearance(light, light)
        }
        if (Build.VERSION.SDK_INT < 35) return // older Android isn't edge-to-edge
        val root = findViewById<View>(R.id.root)
        val header = findViewById<View>(R.id.header)
        val headerTop = header.paddingTop
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime.bottom))
            header.setPadding(header.paddingLeft, headerTop + bars.top, header.paddingRight, header.paddingBottom)
            ui("Window insets applied: top=${bars.top} bottom=${maxOf(bars.bottom, ime.bottom)} left=${bars.left} right=${bars.right}")
            insets
        }
        root.requestApplyInsets()
    }

    // ---------------- settings ----------------

    private fun settingsSummary(): String {
        val stt = SttProvider.from(prefs.sttProvider)
        val llm = LlmProvider.from(prefs.llmProvider)
        val keys = KEY_VENDORS.map { it.first }.filter { prefs.apiKey(it).isNotEmpty() }
        return "stt=${stt.id}/${prefs.sttModel(stt)} lang=${prefs.language.ifBlank { "auto" }} " +
            "polish=${prefs.polishEnabled} llm=${llm.id}/${prefs.llmModel(llm)} autoType=${prefs.autoInsert} " +
            "keysSet=$keys logUrl=${if (prefs.logUrl.isEmpty()) "off" else "on"}"
    }

    private fun buildKeyFields() {
        val container = findViewById<LinearLayout>(R.id.keysContainer)
        KEY_VENDORS.forEach { (vendor, label) ->
            val title = TextView(this, null, 0, R.style.Label).apply { text = label.uppercase() }
            val field = EditText(this, null, 0, R.style.Field).apply {
                hint = "Paste key"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO // keep password managers away from API keys
            }
            container.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(6) })
            container.addView(field, LinearLayout.LayoutParams(-1, -2))
            keyFields[vendor] = field
        }
    }

    private fun listAdapter(items: List<String>) = ArrayAdapter(this, R.layout.spinner_item, items).apply {
        setDropDownViewResource(R.layout.spinner_dropdown_item)
    }

    /**
     * Model dropdown for one provider picker: built-in + fetched model names, plus "Other" which reveals
     * a text field. The text field always holds the chosen name, so saving reads it as before.
     */
    private inner class ModelPicker(
        spinnerId: Int, fieldId: Int, refreshId: Int,
        private val slot: () -> String,
        private val choices: () -> List<String>,
        private val fetch: () -> List<String>,
        /** Vendor label whose missing key blocks fetching, or null when fetching can go ahead. */
        private val missingKey: () -> String?,
    ) {
        val field: EditText = findViewById(fieldId)
        private val spinner: Spinner = findViewById(spinnerId)
        private var models = emptyList<String>()
        private var fetching = false

        init {
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos < models.size) {
                        if (field.text.toString() != models[pos]) ui("Select: model ${slot()} = ${models[pos]}")
                        field.setText(models[pos])
                        field.visibility = View.GONE
                    } else {
                        field.visibility = View.VISIBLE
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
            findViewById<View>(refreshId).setOnClickListener { ui("Tap: refresh models ${slot()}"); refresh(manual = true) }
        }

        /** Shows the list for the current provider; fetches the full list once if a key is set. */
        fun show() {
            bind()
            if (prefs.fetchedModels(slot()).isEmpty() && missingKey() == null) refresh(manual = false)
        }

        private fun bind() {
            val current = field.text.toString().trim()
            val available = prefs.fetchedModels(slot())
            if (available.isNotEmpty()) {
                // The provider told us what this key can use: offer exactly that, nothing else.
                models = choices()
                var index = models.indexOf(current)
                if (index < 0) {
                    ui("Model \"$current\" is not available for this key (${slot()}); switched to ${models.first()}")
                    if (current.isNotEmpty()) toast("\"$current\" isn't available for your key. Using ${models.first()}")
                    field.setText(models.first())
                    index = 0
                }
                spinner.adapter = listAdapter(models)
                spinner.setSelection(index, false)
                field.visibility = View.GONE
                return
            }
            // No list from the provider yet (no key, or it couldn't be loaded): suggestions + free typing.
            models = choices().let { if (current.isNotEmpty() && current !in it) listOf(current) + it else it }
            spinner.adapter = listAdapter(models + "Other (type a name)")
            val index = models.indexOf(current)
            spinner.setSelection(if (index >= 0) index else models.size, false)
            field.visibility = if (index >= 0) View.GONE else View.VISIBLE
        }

        private fun refresh(manual: Boolean) {
            if (fetching) return
            // The fetch reads keys and the custom URL from prefs. Only save on a tap: an automatic
            // fetch can run while the screen is still loading, before the fields hold the settings.
            if (manual) saveSettings()
            missingKey()?.let { vendor ->
                if (manual) toast("Add your $vendor in API keys below")
                return
            }
            val requested = slot()
            fetching = true
            Thread({
                val result = runCatching { fetch() }
                runOnUiThread {
                    fetching = false
                    if (isDestroyed || slot() != requested) return@runOnUiThread
                    result.onSuccess { list ->
                        ui("Models $requested: ${list.size} available for this key: ${list.joinToString()}")
                        bind()
                        if (manual) toast(if (list.isEmpty()) "The provider returned no models" else "${list.size} models loaded")
                    }.onFailure { e ->
                        ui("Models $requested: fetch failed: $e")
                        if (manual) toast("Couldn't load models: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }, "model-list").start()
        }
    }

    private fun keyLabel(vendor: String) = KEY_VENDORS.firstOrNull { it.first == vendor }?.second ?: vendor

    private fun setupSpinners() {
        spnStt.adapter = listAdapter(SttProvider.entries.map { it.label })
        spnLlm.adapter = listAdapter(LlmProvider.entries.map { it.label })
        spnStt.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.setSttModel(shownStt, edtSttModel.text.toString())
                if (SttProvider.entries[pos] != shownStt) ui("Select: speech engine = ${SttProvider.entries[pos].id}")
                shownStt = SttProvider.entries[pos]
                prefs.sttProvider = shownStt.id
                edtSttModel.setText(prefs.sttModel(shownStt))
                rowSttModel.visibility = if (shownStt == SttProvider.BUILTIN) View.GONE else View.VISIBLE
                if (shownStt != SttProvider.BUILTIN) sttPicker.show()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        spnLlm.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.setLlmModel(shownLlm, edtLlmModel.text.toString())
                if (LlmProvider.entries[pos] != shownLlm) ui("Select: polish LLM = ${LlmProvider.entries[pos].id}")
                shownLlm = LlmProvider.entries[pos]
                prefs.llmProvider = shownLlm.id
                edtLlmModel.setText(prefs.llmModel(shownLlm))
                llmPicker.show()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
    }

    private fun loadSettings() {
        shownStt = SttProvider.from(prefs.sttProvider)
        shownLlm = LlmProvider.from(prefs.llmProvider)
        edtSttModel.setText(prefs.sttModel(shownStt))
        edtLlmModel.setText(prefs.llmModel(shownLlm))
        spnStt.setSelection(shownStt.ordinal)
        spnLlm.setSelection(shownLlm.ordinal)
        rowSttModel.visibility = if (shownStt == SttProvider.BUILTIN) View.GONE else View.VISIBLE
        if (shownStt != SttProvider.BUILTIN) sttPicker.show()
        llmPicker.show()
        edtLanguage.setText(prefs.language)
        swPolish.isChecked = prefs.polishEnabled
        polishOptions.visibility = if (prefs.polishEnabled) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnEditPrompt).visibility = if (prefs.polishEnabled) View.VISIBLE else View.GONE
        swAutoType.isChecked = prefs.autoInsert
        swStopOnBlur.isChecked = prefs.stopOnFocusLoss
        swIsland.isChecked = prefs.islandMedia
        swShowBubble.isChecked = prefs.showBubble
        findViewById<Switch>(R.id.swHistory).isChecked = prefs.keepHistory
        showPrompt()
        refreshPromptLabel()
        edtCustomUrl.setText(prefs.customBaseUrl)
        keyFields.forEach { (vendor, field) -> field.setText(prefs.apiKey(vendor)) }
        edtLogUrl.setText(prefs.logUrlField)
    }

    /** The prompt text this screen last showed from the settings (to tell the user's edits from the bubble's). */
    private var promptShown = ""

    private fun showPrompt() {
        promptShown = prefs.polishPrompt
        edtPrompt.setText(promptShown)
    }

    private fun saveSettings() {
        prefs.sttProvider = shownStt.id
        prefs.setSttModel(shownStt, edtSttModel.text.toString())
        prefs.llmProvider = shownLlm.id
        prefs.setLlmModel(shownLlm, edtLlmModel.text.toString())
        prefs.language = edtLanguage.text.toString()
        // AI rewrite on/off is saved the moment it's switched (here or from the bubble's menu): not re-saved here,
        // or leaving this screen would undo a change made from the bubble meanwhile.
        prefs.autoInsert = swAutoType.isChecked
        prefs.stopOnFocusLoss = swStopOnBlur.isChecked
        // Only if it was edited on this screen: the bubble's menu may have switched the prompt meanwhile.
        if (edtPrompt.text.toString() != promptShown) prefs.polishPrompt = edtPrompt.text.toString()
        prefs.customBaseUrl = edtCustomUrl.text.toString()
        keyFields.forEach { (vendor, field) -> prefs.setApiKey(vendor, field.text.toString()) }
        prefs.logUrl = edtLogUrl.text.toString()
        RemoteLog.setUrl(prefs.logUrl)
    }

    // ---------------- permissions, setup checklist, bubble ----------------

    private fun ignoringBattery() =
        getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(perms.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        ui("Permission result: " + permissions.indices.joinToString {
            "${permissions[it].substringAfterLast('.')}=${if (grantResults.getOrNull(it) == PackageManager.PERMISSION_GRANTED) "granted" else "denied"}"
        })
        refreshStatus()
        refreshWakeState()
    }

    private data class SetupItem(val done: Boolean, val title: String, val subtitle: String, val action: String, val fix: () -> Unit)

    private fun setupItems() = listOf(
        SetupItem(hasMic(), "Microphone", "Needed to hear you", "Allow") {
            ui("Tap: setup Microphone"); requestPerms()
        },
        SetupItem(Settings.canDrawOverlays(this), "Display over apps", "Shows the floating bubble", "Allow") {
            ui("Tap: setup Display over other apps")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        },
        SetupItem(TypeAccessibilityService.isEnabled(this), "Auto-typing", "Types into any text field", "Enable") {
            ui("Tap: setup Auto-typing (showing accessibility disclosure)")
            showAccessibilityDisclosure()
        },
        SetupItem(ignoringBattery(), "Run in background", "Stops the phone closing the bubble", "Allow") {
            ui("Tap: setup battery optimization (ignoring=${ignoringBattery()})")
            toast("Choose VoxType → “Don't optimize” / Unrestricted")
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                .onFailure { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        },
    )

    /**
     * Google Play requires a prominent, in-app disclosure and the user's affirmative consent before
     * an app that isn't an accessibility tool sends them to turn on its AccessibilityService.
     */
    private fun showAccessibilityDisclosure() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Allow VoxType to type for you?")
            .setMessage(
                "VoxType uses Android's Accessibility service to type the words you dictate into the text " +
                    "field you're using in any app, the way a keyboard does.\n\n" +
                    "• It only types when you start dictation. It also notices when a text field gets focus, so dictation " +
                    "can stop when you leave the field.\n" +
                    "• To put your words in the right place, it looks only at the field you're dictating into: the cursor " +
                    "position and the text next to it (on Android 12 and older, that field's text).\n" +
                    "• It doesn't read the rest of your screen, and nothing from it is stored, shared or leaves your phone.\n\n" +
                    "On the next screen, open “VoxType auto-type” and turn it on. You can turn it off any time " +
                    "in Settings → Accessibility."
            )
            .setPositiveButton("Agree & continue") { _, _ ->
                ui("Accessibility disclosure: agreed; opening Accessibility settings")
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure { toast("Open Settings → Accessibility → VoxType auto-type") }
                toast(
                    if (BuildConfig.DEV_TOOLS) "Open “VoxType auto-type” and turn it on. Greyed out? App info → ⋮ → Allow restricted settings"
                    else "Open “VoxType auto-type” and turn it on"
                )
            }
            .setNegativeButton("Not now") { _, _ ->
                ui("Accessibility disclosure: declined")
                toast("Without auto-typing, dictation is copied to the clipboard so you can paste it")
            }
            .show()
    }

    /** Short in-app privacy summary (the full policy must also be linked in the Play listing). */
    /** "Recent dictations": what you said and what the AI wrote, newest first. Tap a card to copy. */
    private fun showHistory() {
        val entries = RewriteHistory.load(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        if (entries.isEmpty()) {
            list.addView(TextView(this, null, 0, R.style.Body).apply {
                text = if (prefs.keepHistory) "Nothing yet. Dictate with AI rewrite on and your sentences show up here."
                else "Recent dictations are turned off."
            })
        }
        val timeFmt = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
        entries.forEach { e ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            item.addView(TextView(this, null, 0, R.style.Label).apply {
                text = timeFmt.format(java.util.Date(e.time)) + if (e.rewritten == null) "  ·  AI FAILED" else ""
            })
            item.addView(TextView(this, null, 0, R.style.Body).apply { text = "🎤 ${e.spoken}" })
            item.addView(TextView(this).apply {
                text = if (e.rewritten != null) "✨ ${e.rewritten}" else "⚠ ${e.note ?: "AI rewrite failed"}"
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                setPadding(0, dp(4), 0, 0)
            })
            item.setOnClickListener {
                val copyText = e.rewritten ?: e.spoken
                copy("Dictation", copyText)
                ui("Recent dictations: copied an entry (${copyText.length} chars)")
                toast(if (e.rewritten != null) "AI version copied" else "Your words copied")
            }
            item.setOnLongClickListener {
                copy("Dictation", e.spoken)
                toast("Your original words copied")
                true
            }
            list.addView(item)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Recent dictations")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setPositiveButton("Close", null)
        if (entries.isNotEmpty()) {
            dialog.setMessage("Tap to copy the AI version, long-press to copy what you said. Stored only on this phone.")
            dialog.setNeutralButton("Clear all") { _, _ ->
                RewriteHistory.clear(this)
                ui("Recent dictations cleared")
                toast("Recent dictations cleared")
            }
        }
        dialog.show()
    }

    private fun showPrivacy() {
        val policyUrl = getString(R.string.privacy_policy_url)
        val builder = android.app.AlertDialog.Builder(this)
            .setTitle("Privacy & permissions")
            .setMessage(
                "VoxType has no account, no servers and no analytics. The developer receives nothing.\n\n" +
                    "• Microphone: used only while you dictate. With the built-in engine, audio is processed by " +
                    "your phone's speech service (Android/Google). With an API engine, each phrase is sent " +
                    "straight from your phone to the provider you chose (OpenAI, Groq, Google Gemini, Deepgram " +
                    "or your custom URL), using your own key.\n" +
                    "• AI rewrite (optional): when you tap Send, your transcribed text and your prompt go to the AI " +
                    "provider you chose. If \"Keep recent dictations\" is on, your last 50 dictations and their AI versions are kept on " +
                    "this phone only (never sent or backed up) until you clear them.\n" +
                    "• Wake word (optional, off by default): while the bubble is on screen, the microphone listens for your " +
                    "wake word with your phone's own offline speech recognition. That audio is never stored or sent.\n" +
                    "• Voice commands (optional): understood on this phone. Only when the phone can't, the command's " +
                    "words go to the AI provider you chose, to work out the action. Actions run through your phone's own apps.\n" +
                    "• Contacts (optional, for “call…” and WhatsApp commands): the name you said is looked up on this phone " +
                    "when the command runs; contacts are never stored or sent. You tap Call or Send yourself.\n" +
                    "• Replying to messages (optional, notification access): VoxType keeps only the sender's name and the " +
                    "reply button of recent message notifications, in memory. It never reads, stores or sends your messages; " +
                    "it sends a reply only when you say one and finish with “go ahead”, or one automated reply per person " +
                    "while WhatsApp auto-reply is on. Roast mode (optional, off by default): while auto-reply is on, the " +
                    "latest WhatsApp message from someone on your roast list is sent to your AI provider to write a " +
                    "comeback that is sent to them; it's never stored.\n" +
                    "• Notes: kept on this phone only (never backed up) until you delete them. If AI cleanup is on, " +
                    "the note's text is sent to the AI provider you chose to fix grammar and rephrase it.\n" +
                    "• API keys and settings stay on this phone (not backed up) and go only to that provider.\n" +
                    "• Accessibility: types your dictation into the focused field. It looks only at that field (cursor position and " +
                    "nearby text) to place your words; nothing from it is stored or sent.\n" +
                    "• Display over other apps: shows the floating mic bubble.\n\n" +
                    "Providers handle your data under their own privacy policies.\n\n" +
                    "Fonts: Archivo Black and Space Grotesk (SIL Open Font License 1.1)."
            )
            .setPositiveButton("OK", null)
        if (policyUrl.startsWith("https://")) {
            builder.setNeutralButton("Full policy") { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(policyUrl))) }
            }
        }
        builder.show()
    }

    private fun refreshStatus() {
        val items = setupItems()
        val done = items.count { it.done }
        txtSetupProgress.text = "$done of ${items.size}"
        cardSetup.visibility = if (done == items.size) View.GONE else View.VISIBLE
        setupRows.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (item in items) {
            val row = inflater.inflate(R.layout.row_setup, setupRows, false)
            row.findViewById<TextView>(R.id.title).text = item.title
            row.findViewById<TextView>(R.id.subtitle).text = if (item.done) "Done" else item.subtitle
            row.findViewById<ImageView>(R.id.icon).apply {
                setImageResource(if (item.done) R.drawable.ic_check_circle else R.drawable.ic_alert_circle)
                setBackgroundResource(if (item.done) R.drawable.bg_status_ok else R.drawable.bg_status_todo)
            }
            row.findViewById<Button>(R.id.action).apply {
                text = item.action
                visibility = if (item.done) View.GONE else View.VISIBLE
                setOnClickListener { item.fix() }
            }
            setupRows.addView(row)
        }

        val running = BubbleService.isRunning
        btnBubble.text = if (running) "Stop floating bubble" else "Start floating bubble"
        btnBubble.setBackgroundResource(if (running) R.drawable.bg_button_danger else R.drawable.bg_button_primary)
        txtBubbleState.text = if (running) "● On" else "Off"
        txtBubbleState.setTextColor(getColor(if (running) R.color.success else R.color.text_secondary))

        ui("Status: mic=${hasMic()} overlay=${Settings.canDrawOverlays(this)} " +
            "autoType=${TypeAccessibilityService.isEnabled(this)} a11yConnected=${TypeAccessibilityService.instance != null} " +
            "batteryUnrestricted=${ignoringBattery()} bubble=$running setupDone=$done/${items.size}")
    }

    private fun toggleBubble() {
        if (BubbleService.isRunning) {
            stopService(Intent(this, BubbleService::class.java))
            btnBubble.postDelayed({ refreshStatus() }, 300)
            return
        }
        if (!hasMic()) { toast("Allow the microphone first"); requestPerms(); return }
        if (!Settings.canDrawOverlays(this)) {
            toast("Allow “display over other apps” for the floating bubble")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        saveSettings()
        startForegroundService(Intent(this, BubbleService::class.java))
        btnBubble.postDelayed({ refreshStatus() }, 300)
    }

    // ---------------- in-app dictation ----------------

    /** Text in the box before the current phrase; live words are shown after it. */
    private var resultBase = ""

    override fun onStateChanged(state: DictationEngine.State) {
        if (state == DictationEngine.State.IDLE) BubbleService.holdWake(false)
        if (state == DictationEngine.State.RECORDING) {
            resultBase = txtResult.text.toString().let { if (it.isNotEmpty() && !it.last().isWhitespace()) "$it " else it }
            draftStart = if (engine.draftMode) resultBase.length else -1
        }
        when (state) {
            DictationEngine.State.IDLE -> {
                btnTry.setBackgroundResource(R.drawable.bg_mic_idle)
                btnTry.setImageResource(R.drawable.ic_mic)
                txtTryStatus.text = "Tap to dictate"
                txtTryHint.text = "Try it here, or use the floating bubble in any app"
            }
            DictationEngine.State.RECORDING -> {
                btnTry.setBackgroundResource(R.drawable.bg_mic_recording)
                btnTry.setImageResource(R.drawable.ic_stop)
                txtTryStatus.text = "Listening…"
                txtTryHint.text = if (engine.draftMode) "AI rewrite on: speak, then tap stop to rewrite it all"
                else "Speak naturally. Pauses are fine. Tap to stop"
            }
            DictationEngine.State.WORKING -> {
                btnTry.setBackgroundResource(R.drawable.bg_mic_working)
                btnTry.setImageResource(R.drawable.ic_dots)
                txtTryStatus.text = "Finishing…"
            }
        }
        btnTry.isEnabled = state != DictationEngine.State.WORKING
        setMicPulse(state == DictationEngine.State.RECORDING)
        if (state == DictationEngine.State.IDLE && draftStart >= 0) rewriteInAppDraft()
    }

    private fun setMicPulse(on: Boolean) {
        if (on && micPulse == null) {
            micPulse = ObjectAnimator.ofPropertyValuesHolder(
                btnTry,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.08f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.08f),
            ).apply {
                duration = 650
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        } else if (!on) {
            micPulse?.cancel()
            micPulse = null
            btnTry.scaleX = 1f
            btnTry.scaleY = 1f
        }
    }

    override fun onText(text: String, isFinal: Boolean, sessionText: String) {
        val shown = resultBase + text.trimStart()
        txtResult.setText(shown)
        txtResult.setSelection(shown.length)
        if (isFinal) {
            resultBase = shown
            ui("In-app phrase settled: ${text.length} chars")
        }
    }

    // In-app AI rewrite test: the words collect in the box (editable) and, when you tap stop, the
    // text dictated this session is sent to the AI in one call and replaced with its version.
    private var draftStart = -1 // where this session's draft begins in the box; -1 = not in AI mode

    override fun onDraft(phrase: String, isFinal: Boolean) {
        val shown = resultBase + phrase
        txtResult.setText(shown)
        txtResult.setSelection(shown.length)
        if (isFinal) resultBase = "$shown "
    }

    private fun rewriteInAppDraft() {
        val all = txtResult.text.toString()
        val start = draftStart.coerceIn(0, all.length)
        draftStart = -1
        val draft = all.substring(start).trim()
        if (draft.isEmpty()) return
        ui("In-app AI rewrite: sending ${draft.length} chars")
        txtTryStatus.text = "✨ Processing with AI…"
        btnTry.isEnabled = false
        engine.rewrite(draft) { r ->
            btnTry.isEnabled = true
            txtTryStatus.text = "Tap to dictate"
            if (r.ok) {
                RewriteHistory.add(this, draft, r.text, null)
                val now = txtResult.text.toString()
                val before = now.take(start)
                // Replace the draft only if the box still starts the same way (the user may have edited).
                if (now.length >= start) {
                    val shown = before + r.text
                    txtResult.setText(shown)
                    txtResult.setSelection(shown.length)
                }
            } else {
                RewriteHistory.add(this, draft, null, r.why)
                toast("AI rewrite failed: ${r.why}. Your words are left as they were")
            }
        }
    }

    override fun onError(message: String) {
        android.util.Log.w("Speaker.ui", "Error shown in app: $message")
        toast(message)
    }

    // ---------------- helpers ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun copy(label: String, text: CharSequence) =
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))

    private fun toast(msg: String) {
        ui("Toast: $msg")
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
