package app.speaker.dictate

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

/**
 * Voice notes: list (newest first) with search, "Take a note", and a detail dialog to edit, copy, share, see the
 * original words, retry the AI cleanup or delete. Notes are made by BubbleService (see Notes.kt).
 */
class NotesActivity : Activity() {

    companion object {
        /** Start a voice note as soon as the screen opens (from the Quick Settings tile). */
        const val EXTRA_TAKE_NOTE = "take_note"
        private const val REQ_MIC = 41
    }

    private lateinit var prefs: Prefs
    private lateinit var list: LinearLayout
    private lateinit var search: EditText
    private lateinit var info: TextView
    private lateinit var empty: TextView
    private var takeNoteAfterPermission = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun ui(msg: String) = android.util.Log.i("Speaker.notes", msg)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_header)
            setPadding(dp(20), dp(18), dp(20), dp(22))
            addView(LinearLayout(this@NotesActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@NotesActivity).apply {
                    text = "←"; textSize = 24f; setTextColor(getColor(R.color.on_brand))
                    setPadding(0, 0, dp(14), 0)
                    contentDescription = "Back"
                    setOnClickListener { finish() }
                })
                addView(TextView(this@NotesActivity).apply {
                    text = "Notes"; textSize = 26f; setTextColor(getColor(R.color.on_brand))
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                })
            })
            addView(TextView(this@NotesActivity).apply {
                text = "Tap the bubble and start with “take a note”, then finish with “save it”. VoxType fixes the grammar and keeps it clear and short."
                textSize = 13f; setTextColor(0xD9FFFFFF.toInt()); setPadding(0, dp(6), 0, 0)
            })
        }
        val take = Button(this, null, 0, R.style.ButtonPrimary).apply {
            text = "🎤  Take a note"
            setOnClickListener { ui("Tap: Take a note"); takeNote() }
        }
        info = TextView(this, null, 0, R.style.Body).apply { setPadding(dp(4), dp(10), dp(4), 0) }
        search = EditText(this, null, 0, R.style.Field).apply {
            hint = "Search notes"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) = refresh()
            })
        }
        empty = TextView(this, null, 0, R.style.Body).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(32), dp(16), dp(32))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
            addView(take, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))
            addView(info)
            addView(search, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
            addView(empty)
            addView(list)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
            addView(header)
            addView(ScrollView(this@NotesActivity).apply { isFillViewport = true; addView(content) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        applySystemBarPadding(root, header)
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_TAKE_NOTE, false)) takeNote()
    }

    /** targetSdk 36 is edge-to-edge: pad for the status/navigation bars and the keyboard (as MainActivity does). */
    private fun applySystemBarPadding(root: View, header: View) {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 30 && !dark) {
            window.insetsController?.setSystemBarsAppearance(
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        }
        if (Build.VERSION.SDK_INT < 35) return
        val headerTop = header.paddingTop
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime.bottom))
            header.setPadding(header.paddingLeft, headerTop + bars.top, header.paddingRight, header.paddingBottom)
            insets
        }
        root.requestApplyInsets()
    }

    override fun onResume() {
        super.onResume()
        NoteStore.onChanged = { refresh() }
        refresh()
        NoteCleaner.retryPending(this)
    }

    override fun onPause() {
        if (NoteStore.onChanged != null) NoteStore.onChanged = null
        super.onPause()
    }

    private fun takeNote() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            takeNoteAfterPermission = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (BubbleService.noteActive) {
            Toast.makeText(this, "Already taking a note. Say “save it” when you're done", Toast.LENGTH_SHORT).show()
            return
        }
        ui("Starting a voice note (service running=${BubbleService.isRunning})")
        BubbleService.startNote(this)
        Toast.makeText(this, "Listening… say your note, then “save it”", Toast.LENGTH_LONG).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && takeNoteAfterPermission) {
            takeNoteAfterPermission = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) takeNote()
            else Toast.makeText(this, "VoxType needs the microphone to take voice notes", Toast.LENGTH_LONG).show()
        }
    }

    private fun refresh() {
        val q = search.text.toString().trim()
        val all = NoteStore.all(this)
        val shown = if (q.isEmpty()) all else all.filter {
            it.title.contains(q, true) || it.text.contains(q, true) || it.original.contains(q, true)
        }
        info.text = if (NoteCleaner.available(prefs)) {
            "Cleanup with ${LlmProvider.from(prefs.llmProvider).label} is on. Your own words are kept with every note."
        } else if (!prefs.noteCleanup) {
            "AI cleanup is off (VoxType → Notes). Notes are saved as you say them."
        } else {
            "To fix grammar and rephrase notes automatically, add an AI provider, API key and model in VoxType (AI rewrite)."
        }
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = if (all.isEmpty()) "No notes yet.\nTap Take a note, or use the bubble's menu, the notification or the “Take a note” Quick Settings tile."
        else "No notes match “$q”."
        list.removeAllViews()
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        shown.forEach { n ->
            val status = when {
                NoteCleaner.isCleaning(n.id) -> "✨ Cleaning up…"
                n.status == Note.Status.CLEAN -> "✨ Cleaned up"
                n.status == Note.Status.PENDING -> "⏳ Cleanup pending" + (n.error?.let { ": $it" } ?: "")
                n.status == Note.Status.EDITED -> "✎ Edited"
                else -> "As dictated"
            }
            val card = LinearLayout(this, null, 0, R.style.Card).apply {
                isClickable = true; isFocusable = true
                setOnClickListener { openNote(n.id) }
                addView(TextView(this@NotesActivity, null, 0, R.style.CardTitle).apply {
                    text = n.title.ifBlank { "Note" }; maxLines = 2
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(TextView(this@NotesActivity, null, 0, R.style.Body).apply {
                    text = "${fmt.format(Date(n.created))}  ·  $status"; textSize = 12f; setPadding(0, dp(2), 0, 0)
                })
                addView(TextView(this@NotesActivity, null, 0, R.style.Body).apply {
                    text = n.text; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(getColor(R.color.text_primary)); setPadding(0, dp(8), 0, 0)
                })
            }
            list.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
        }
    }

    /** Reads a note: title, text and (if the AI changed it) what was said. ✎ Edit opens [editNote]; More… has the rest. */
    private fun openNote(id: Long) {
        val n = NoteStore.get(this, id) ?: return
        ui("Open note $id (${n.status})")
        val title = TextView(this).apply {
            text = n.title; textSize = 19f; setTextColor(getColor(R.color.text_primary))
            typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextIsSelectable(true)
        }
        val body = TextView(this, null, 0, R.style.Body).apply {
            text = n.text; textSize = 15.5f; setTextColor(getColor(R.color.text_primary)); setTextIsSelectable(true)
            setPadding(0, dp(10), 0, 0)
        }
        val original = TextView(this, null, 0, R.style.Body).apply {
            text = n.original; setTextIsSelectable(true); visibility = View.GONE; setPadding(0, dp(6), 0, 0)
        }
        val toggle = TextView(this).apply {
            text = "▸ What you said"; textSize = 14f; setTextColor(getColor(R.color.brand)); setPadding(0, dp(14), 0, 0)
            setOnClickListener {
                val show = original.visibility != View.VISIBLE
                original.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "▾ What you said" else "▸ What you said"
            }
        }
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(16), dp(22), 0)
            addView(title)
            addView(body)
            if (n.original != n.text) { addView(toggle); addView(original) }
        }
        AlertDialog.Builder(this)
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("✎ Edit") { _, _ -> editNote(id) }
            .setNegativeButton("Close", null)
            .setNeutralButton("More…") { _, _ -> noteActions(id) }
            .show()
    }

    /** Edits a note's title and text. Save marks it EDITED, so a pending AI cleanup never replaces the user's text. */
    private fun editNote(id: Long) {
        val n = NoteStore.get(this, id) ?: return
        ui("Edit note $id")
        fun label(t: String) = TextView(this, null, 0, R.style.Label).apply { text = t }
        val title = EditText(this, null, 0, R.style.Field).apply {
            setText(n.title); setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val body = EditText(this, null, 0, R.style.Field).apply {
            setText(n.text)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 4; maxLines = 14
            gravity = Gravity.TOP or Gravity.START
        }
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(4), dp(22), 0)
            addView(label("TITLE"))
            addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            addView(label("NOTE"))
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Edit note")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Save") { _, _ ->
                val t = title.text.toString().trim(); val b = body.text.toString().trim()
                if (b.isEmpty()) {
                    Toast.makeText(this, "A note can't be empty. Use Delete in More… to remove it", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (t != n.title || b != n.text) {
                    // EDITED: the user's text now; a pending AI cleanup must never replace it.
                    NoteStore.update(this, n.copy(title = t.ifBlank { Note.quickTitle(b) }, text = b, status = Note.Status.EDITED,
                        error = null, updated = System.currentTimeMillis()))
                    ui("Note $id edited")
                    Toast.makeText(this, "Note saved", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        body.requestFocus()
        body.setSelection(body.text.length)
    }

    private fun noteActions(id: Long) {
        val n = NoteStore.get(this, id) ?: return
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "✎ Edit" to { editNote(id) },
            "Copy" to {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(n.title, n.text))
                Toast.makeText(this, "Note copied", Toast.LENGTH_SHORT).show()
            },
            "Share" to {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, n.title).putExtra(Intent.EXTRA_TEXT, "${n.title}\n\n${n.text}"), "Share note"))
            },
        )
        if (n.original != n.text) actions += "Copy what I said" to {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(n.title, n.original))
            Toast.makeText(this, "Your original words are copied", Toast.LENGTH_SHORT).show()
        }
        actions += "Clean up again with AI" to {
            if (!NoteCleaner.available(prefs)) {
                Toast.makeText(this, "Add an AI provider, API key and model in VoxType first (AI rewrite)", Toast.LENGTH_LONG).show()
            } else {
                ui("Retry cleanup of note $id")
                NoteStore.update(this, n.copy(status = Note.Status.PENDING, error = null))
                NoteCleaner.clean(this, id) { r ->
                    Toast.makeText(this, if (r.status == Note.Status.CLEAN) "Cleaned up: ${r.title}" else "Cleanup failed: ${r.error}", Toast.LENGTH_LONG).show()
                }
                refresh()
            }
        }
        if (n.original != n.text) actions += "Use my original words" to {
            NoteStore.update(this, n.copy(text = n.original, status = Note.Status.RAW, updated = System.currentTimeMillis()))
        }
        actions += "Delete" to {
            AlertDialog.Builder(this)
                .setMessage("Delete “${n.title}”?")
                .setPositiveButton("Delete") { _, _ -> NoteStore.delete(this, id); Toast.makeText(this, "Note deleted", Toast.LENGTH_SHORT).show() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        AlertDialog.Builder(this)
            .setTitle(n.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }
}
