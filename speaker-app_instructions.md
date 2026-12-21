# speaker-app: agent instructions

Android dictation app **VoxType** (renamed from "Speaker" on 2026-11-24). Only user-visible text says VoxType: the
package `app.speaker.dictate`, class names (`SpeakerApp`, services) and log tags (`Speaker.*`) keep the old name on
purpose. Changing the package breaks Play/in-place updates, and the enabled accessibility service is tracked by class name. User-facing overview: `README.md`.
Play Store release steps and policy notes: `docs/play-store-release-checklist.md`.
The public website is a separate repo: `D:\Projects\speaker-website` (GitHub Pages on a Namecheap subdomain; see its
`README.md` and `speaker-website_instructions.md`). Keep its `src/privacy-policy.html` the same as
`docs/privacy-policy.html` here.

## One codebase, private dev tools kept local
- **`dev` and `Main` hold the same code.** Everything committed is the Play-safe app. Work on `dev`, then bring
  `Main` up to it (fast-forward: `git fetch . dev:Main`). There are no dev-only files in git any more, so merges
  between them can't conflict. Commit locally only; the user pushes from their own account.
- **Private dev tools live in `dev-local/`** at the repo root. It's git-ignored (never commit or `git add -f` it)
  and exists only on the user's laptop, so it must be backed up outside git:
  - `dev-local/android/AndroidManifest.xml` + `android/java/.../Updater.kt`: the sideload Update button
    (`REQUEST_INSTALL_PACKAGES`, `UpdateReceiver`, `PackageReplacedReceiver`, PackageInstaller).
  - `dev-local/dev.properties`: `speakerLogUrl` (ngrok log URL) and `devVersionCode` (debug versionCode).
  - `dev-local/tools/log-server.mjs` (+ `ngrok-log-policy.yml`): log receiver and update server.
  - `dev-local/speaker-dev-workflow-README.md`: the user's dev notes. `dev-local/build-apk.ps1`: old helper.
- **How the build uses it (`app/build.gradle.kts`):**
  - **debug** + `dev-local/android/` present: adds that code and manifest, `BuildConfig.DEV_TOOLS = true`, log URL
    and `devVersionCode` from `dev.properties`, versionName suffix `-dev`.
  - **debug** without `dev-local/` (fresh clone, CI): plain build using the no-op `app/src/nodev/.../Updater.kt`.
  - **release**: always `src/nodev`, `DEV_TOOLS = false`, blank log URL, upload key only. Never touches `dev-local/`.
- Shared code may only reach dev tools through APIs that also exist in `src/nodev` (same `Updater` API), or
  behind `BuildConfig.DEV_TOOLS` (a compile-time constant, so R8 strips the dead branch from release builds).
  Anything Play forbids (self-update, install permission) belongs in `dev-local/android/`, never in `src/main`.
- Before a Play upload, check the release: no `REQUEST_INSTALL_PACKAGES` in `aapt2 dump badging`, no
  `ngrok`/`PackageInstaller`/`UpdateReceiver` in the dex, signed with the upload key. Now and then, rename
  `dev-local` and build `assembleDebug bundleRelease` to prove the repo builds without it.

## Builds
- **Unit tests (JVM, no phone):** `gradlew testDebugUnitTest` runs `app/src/test` (voice commands, note commands,
  wake-word matching). JUnit + org.json are test-only dependencies; the APK has none. Add a test with every
  behaviour change to those parsers.
- **Phone test build:** `gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`.
- **Play:** `gradlew bundleRelease lintRelease` → `app/build/outputs/bundle/release/app-release.aab` (upload it plus
  `app/build/outputs/mapping/release/mapping.txt`). Signed with the upload key `keystore/speaker-upload.jks` +
  `keystore/upload.properties` (git-ignored; back up). Without them, the release is unsigned (never the debug key).
- Shared `versionCode`/`versionName` in `app/build.gradle.kts` are for Play releases; each upload must be higher than
  every `devVersionCode` used before. They are only the local fallback: CI sets `VERSION_CODE`/`VERSION_NAME`.
- **Releases (`.github/workflows/android-release.yml`):** push a tag `vMAJOR.MINOR.PATCH` (or `-suffix` for a
  pre-release) and CI runs the unit tests, builds the signed APK + AAB, and creates the GitHub Release with the APK.
  versionName = the tag without `v`, versionCode = major*10000 + minor*100 + patch (v1.3.0 -> 10300; minor/patch 0-99).
  The AAB and `mapping.txt` are a 90-day workflow artifact, never public release assets. Needs repo secrets
  `UPLOAD_KEYSTORE_B64` (base64 of the upload .jks) and `UPLOAD_PROPERTIES` (text of `upload.properties`).

## Environment constraints
- The dev laptop is Intune-managed: **no admin rights**, so nothing can be installed system-wide.
- Portable toolchain lives in `%USERPROFILE%\devtools` (JDK 17 Temurin zip, Android SDK cmdline-tools with
  platforms 35+36 and build-tools 36.0.0, Gradle 8.9). Set `JAVA_HOME` to the `jdk-17*` folder there before
  running `gradlew`. `local.properties` (git-ignored) points `sdk.dir` at `devtools\android-sdk`.
- No Android Studio and no emulator (no rights to enable Windows Hypervisor Platform). Test on a real
  phone via the sideloaded debug APK.

## Updating the installed dev app (user requirement: never uninstall)
- The user updates in place. Every debug build must keep `applicationId = app.speaker.dictate`, be signed with
  `keystore/speaker-debug.keystore` (SHA-256 207e7e1f…1729), and **raise `devVersionCode`** in
  `dev-local/dev.properties` for each APK handed over. Don't rename the service classes (an enabled
  accessibility service is tracked by class name).
- Ship: raise `devVersionCode`, `gradlew assembleDebug`, copy `app/build/outputs/apk/debug/app-debug.apk` to
  `dist/Speaker-<versionName>-debug.apk` (the name `log-server.mjs` serves; `dist/` is git-ignored). `dev-local/tools/log-server.mjs` reads
  `devVersionCode` (else the shared versionCode) and serves `/update/latest.json` + `/update/apk`; the user taps
  **Update** in the app.
- A Play-installed copy is signed by Google's key, so it can't replace the sideloaded dev app (or vice versa)
  without an uninstall. Both share the applicationId.

## Device logs (debug builds with dev-local only)
- The user **cannot run script files** on this laptop (Intune). Don't hand them .ps1/.bat workflows; give
  single commands or in-app features instead.
- The user runs `node dev-local\tools\log-server.mjs` and `ngrok http 8787` in two terminals; read
  `.ai-workspace/logs/device.log`. The ngrok URL lives only in `dev-local/dev.properties`.
- Only a 2xx from the log server counts as delivered; anything else (ngrok offline 404, 502/503) is retried, so
  logs from an outage arrive later. Never log API keys or auth headers.
- Dictated words go through `spoken(text)` in logs: full text with DEV_TOOLS, length only in release builds. That
  includes toasts that show the user's words (`toast(msg, logAs = …)` in BubbleService), provider error bodies and
  model refusals. App package names go through `appInLog(pkg)` (release logs say `<app>`).

## Architecture (app/src/main/java/app/speaker/dictate)
- `DictationEngine`: continuous sessions (tap to start, tap to stop). API providers: `SegmentingRecorder` cuts
  phrases at pauses; a single-thread worker transcribes them in order (`onWorker`/`post` are no-ops after
  `release()`). Built-in `SpeechRecognizer`: Android 13+ streams the app-owned mic through `MicPipe`
  (EXTRA_AUDIO_SOURCE, segmented session). Fallbacks (recognizer-owned mic, en-US, default recognizer, non-segmented) last ONE session: `start()` resets them,
  and SERVER_DISCONNECTED / RECOGNIZER_BUSY before any result are retried as is (the speech service is shared with the
  wake word). Language errors never count against the app's audio stream. Stopping an API session stops the recorder
  at once (its own thread); queued phrases still finish. One watchdog loop: restarts the recognizer when it closes the pipe,
  stops reporting mic levels for 6 s, or goes 90 s without callbacks.
  AI rewrite (`draftMode`, fixed per session from `Prefs.polishEnabled`): nothing is typed while you speak.
  Words go out through `onDraft(phrase, isFinal)`; the listener keeps the draft and later calls
  `rewrite(fullText)` once for the whole text (no per-phrase rewriting: chunks lose context). Logs: grep
  `AI REWRITE` (queued/sending/OK/FAILED `cause=`) and `Speaker.ai` (finish/stop reasons, Gemini blocks).
  `BubbleService` draft card (only in AI mode, never shows the AI's text): editable, scrolls after 6 lines;
  tapping the text makes the overlay focusable for the keyboard, an outside touch hands focus back.
  ✨ Send or a bubble tap stops listening and sends; the bubble shows Processing; the result goes through
  `LiveTyper.insert` (focused field, else clipboard). On failure the draft stays for Retry. Bubble long-press =
  quick menu (AI rewrite on/off, Prompt switcher, Open VoxType). Bubble hidden = the draft is sent when the session ends.
  `RewriteHistory`: last 50 pairs, phone-only, behind `Prefs.keepHistory`; shown in "Recent dictations".
- `MicPipe`: owns the AudioRecord; reports pipe closed by recognizer, mic silenced by another app, mic failure;
  reopens a dead AudioRecord.
- `BoyView`: the floating bubble's character on a transparent 54x96dp window: a little big-headed (chibi) guy in a baggy green hoodie and loose joggers (folds, bunched hood, drawstrings), side view,
  leaning back on the screen edge with legs crossed (Canvas paths in a 60x108 box, mirrored on the right edge).
  VIBING: headphones on, laptop closed at his side (goes still after 30 s). LISTENING: headphones to the neck, raises
  and opens the laptop (only the lid's back is visible), screen light on his face, types on `onVoice(true)`/`nudge()`.
  THINKING: same pose, light pulses. Prototype for visual checks: `.ai-workspace/scratch/chibi-boy.html`.
- Voice notes (`Notes.kt`, `NotesActivity`, `NoteTileService`): a tapped dictation that STARTS with "take a note" (or
  similar, `NoteCommands.noteStart`) becomes a note: with `DictationEngine.noteCommand` on (bubble only), the first
  phrase's live words are held back while `NoteCommands.mayStartNote` says they could still be the command, then the
  engine switches to `noteMode` and calls `Listener.onNoteCommand(rest)`. `BubbleService.startNote()` / `ACTION_NOTE` also starts
  `DictationEngine.startNote()` (`noteMode`: words go to `onDraft`, never typed). `BubbleService` collects them, shows a
  note card beside the bubble, and ends the note on `NoteCommands` ("save it", "save the note" at the END of a finished
  phrase; cancelling throws the whole note away, so it needs "…cancel/delete the note" at the end, or a short command
  said ALONE as its own phrase: "cancel", "forget it", "scrap that"; "…, scrap that." inside a sentence is just words), Save/Cancel (card, notification, Note tile,
  bubble tap = Save), or after 45 s of silence / 15 min. Beep + vibration on start/save/cancel (works locked).
  `NoteStore` = JSON file in filesDir (not backed up), written via fsync + rename; a damaged file/entry is skipped
  (not the whole list) and an untouched copy kept as `notes-backup-<mtime>.json` before any rewrite. Statuses:
  PENDING (cleanup retried), CLEAN, RAW, EDITED (user edited: never auto-cleaned). Cleanup results are written with
  `replaceIfUnchanged`, so an edit or delete made while the AI works wins. `NoteCleaner` sends the text to the user's LLM via
  `Transcriber.note()` (Title + clean body); failures stay `PENDING` and retry when Notes opens; original words kept.
  Starting from the tile when the service isn't running opens `NotesActivity` with `EXTRA_TAKE_NOTE` (mic FGS must
  start from the foreground).
- Wake word (`WakeWord.kt`: `WakePhrase` + `WakeListener`; `BubbleService.updateWake`): off by default
  (`Prefs.wakeEnabled`, `Prefs.wakeName`, default "Hey Voxy"). Listens ONLY while the bubble is on screen, the screen
  is on and unlocked, and nothing else records (no dictation, note, AI processing, or the app's own dictation:
  `DictationEngine.micHook` / `BubbleService.holdWake`). It runs the phone's ON-DEVICE `SpeechRecognizer` on its own
  `MicPipe` (Android 13+ audio source, segmented session; no beeps, nothing leaves the phone) and fuzzy-matches the
  transcript (`WakePhrase.find`: "hey" ~ hi/a/okay, name by rough sound-alike + edit distance, so "hey foxy/boxy/proxy"
  count). On a match it frees the mic and starts a VOICE NOTE (`startNoteSession(fromWake = true)`): `Chime.wake()`
  (synthesized rising chime) + vibration, the character goes LISTENING (laptop open) and a comic `SpeechBalloonView`
  ("Taking a note…", `showBalloon`/`moveBalloon`, follows drags) pops over his head. The engine starts after
  `MIC_HANDOVER_MS` (600 ms): the phone's speech service is shared, and starting a recognizer while the previous one is
  still closing gives SERVER_DISCONNECTED (the engine now retries that as is instead of falling back). Words said after
  the wake word seed the note (`WakePhrase.noteWords` drops a leading "take a note", also misheard "taken out").
  Nothing said within `WAKE_NOTE_SILENCE_MS` (6 s) = cancelled quietly, `Chime.sleep()`, balloon "Zzz…". "save it" =
  saved, balloon "Saved! ✓". Logs: `Speaker.wake`, `Balloon:`.
  Set by voice (`WakeVoiceSetup.kt`, Wake word card): a guided dialog records the wake word 4 times with the same
  on-device recognizer (chime → "say it now" with live words and a mic-level bar → "✓ Heard …" → next; a missed take
  is repeated, 3 misses in a row = "check the microphone"). It saves the most common result as `Prefs.wakeName` and
  every usable spelling the phone wrote (best guesses + alternatives) as `Prefs.wakeSpellings`; `WakePhrase.find`
  accepts those closely (same sound-alike form), on top of the fuzzy name match. `WakePhrase.usableSpelling` drops
  spellings made only of everyday words (`COMMON`, words under 4 letters): "a spy" would fire in conversation.
  Typing a different name clears the spellings. The bubble's wake listener is paused (`holdWake`) while it runs;
  no audio is kept. Logs: `Speaker.wakesetup`.
  Voice commands (`VoiceCommands.kt`, `Prefs.commandsEnabled`, on by default; off = wake word only takes notes, as
  in v50): a wake session starts UNDECIDED (balloon "Listening…"). "take a note…" first = NOTE (as before; "save it").
  A phrase ending in "go ahead" (`CommandWords.beforeGoAhead`) runs everything said so far as a command
  (`BubbleService.runVoiceCommand`, `NoteEnd.COMMAND`: nothing saved). `VoiceCommands.understand` = `rules()` offline
  first, else the user's LLM (`Transcriber.command`, JSON per `AI_INSTRUCTIONS`, parsed by `parseAi`). `run()` uses
  standard intents only (AlarmClock, launcher, web search, Maps, media keys, torch, settings panels); activities start
  from the service thanks to the overlay permission. Step 2: "call X" (ACTION_DIAL: the user taps Call) and WhatsApp
  ("send a WhatsApp to X saying …": api.whatsapp.com/send link with com.whatsapp: the user taps Send). `Contacts.find`
  looks the name up with READ_CONTACTS (asked in the Wake word card after a disclosure; numbers said aloud need no
  permission); `Contacts.international` adds the SIM country code (PhoneNumberUtils.formatNumberToE164).
  Step 3: calendar ("add a meeting with X tomorrow at 3": ACTION_INSERT into the calendar app, the user taps Save; no
  calendar permission). `calendarRule` covers today/tomorrow/<weekday> + "at <time>" (no am/pm: 1-7 = afternoon);
  anything else goes to the AI ("start":"YYYY-MM-DDTHH:MM").
  Step 4: replies (`ReplyListener.kt`, a NotificationListenerService "VoxType replies", notification access granted in
  Settings after the Wake card's disclosure). It keeps, in memory only, chat name + the notification's free-form reply
  action for recent messages (never text); "reply to X saying …" sends through RemoteInput (no tap). No matching
  notification (or no access) + a name = falls back to the WhatsApp step-2 flow (tap Send). Reply rules accept only
  "saying", ":" or "," after the name (names of 1-3 words, `isName`); other wordings go to the AI.
  Auto-reply (`AutoReply.kt`): "I'm studying for 2 hours, auto reply, go ahead" (`autoReplyRule`, or the AI's
  auto_reply) -> `AutoReply.start` (Prefs autoReplyUntil/Reason/OpenEnded/autoReplied; ongoing "🤖 auto-reply is on"
  notification with Stop; inexact end alarm -> `AutoReplyReceiver`). `ReplyListener` calls `AutoReply.onMessage` for
  every message notification: WhatsApp only, groups skipped (EXTRA_IS_GROUP_CONVERSATION / conversation title), ONE
  reply per person per period, text = `AutoReply.message(reason)` in the user's voice. Ends at the time, on Stop, or
  "I'm back" / "stop auto reply" (AutoReplyOff) with a summary notification of who got it (names only). Max 12 h.
  Roast mode (`Prefs.roastMode`, off by default, voice: "roast mode on/off"; `Prefs.roastList` via "add/remove X
  to/from the roast list", "clear/show the roast list"): while auto-reply is on, a person ON THE ROAST LIST who sends a
  NEW message after the polite reply gets an AI comeback INSTANTLY (`Transcriber.roast`, only their latest message is
  sent; `AutoReply.FALLBACK_ROASTS` if the AI fails), escalating 1..`MAX_ROASTS` (5): the AI gets the roast number and
  the roasts already sent; the 5th ends with `FINAL_LINE` ("not burning any more AI credits on you"), then nothing
  more for that person. No cooldown: while one roast is being written (`inFlight`), their newest message waits and is
  answered right after, so the order holds. Pending text / sent roasts live in memory only; `start()` / `stop()`
  ("I'm back", Stop, time up) wipe the counts and memory. Never replies to the "You" chat. "New" = the latest MessagingStyle
  message with a sender (no sender = the phone's owner, e.g. our own reply) newer than `autoReplyState.seen`. Name
  match: `AutoReply.onRoastList` (whole name or one of its words). The prompt bans slurs, threats, sexual content and
  jokes about protected traits/looks/family/death.
- Wake-session card (`showNoteCard`): an EditText like the AI draft card; tap to type (`startNoteEditing`, the overlay
  becomes focusable), spoken words keep being appended (`appendNoteWords`), typing syncs into `noteText`; ▶ Go ahead
  runs the card's text; the 6 s / 45 s silence stops wait while the user is editing. While undecided, the balloon previews a rule match ("⏰ Alarm
  6:30 AM · say “go ahead”"). Rollback: git tag `v50-before-voice-commands`, APK in `dist/backup/`.
  History: a sherpa-onnx keyword spotter (25 Nov, 18 MB native lib) never detected the wake word on the user's phone
  and was dropped; don't bring it back.
- Characters (`Characters.kt`): `CharacterBubble` is the bubble API (mode/speaking/faceLeft/nudge/wake) that
  BubbleService uses. `BoyView` = free "Classic" code-drawn guy. `MayaView` = premium "Maya" (Rs 299/month planned),
  drawn from the user's own licensed artwork. ONE drawing per state (`res/drawable-nodpi/maya_{idle,listen,think}.png`),
  aligned on her legs/feet so state changes never shift her body; motion = live mesh deformation
  (`Canvas.drawBitmapMesh`, 15x25 grid): breathing, head turn around the neck, typing hands pressing alternately,
  soft-edged region boxes from `work/regions.json`. Swapping separately generated frames (RIFE in-betweens) was tried
  and rejected: each Canva pose is a slightly different drawing, so frames jumped. Built by the separate local project
  `D:\Projects\maya-frames` (`align.py` -> `build_keys.py` -> `match_regions.py`). `build_keys.py` also erases the drawn
  wall's pencil hatching around her. `emulate.py` replays MayaView's maths frame by frame (start/stop/ai contact sheets
  and GIFs); keep its constants in sync with MayaView. Pose changes: both drawings bend toward each other (measured
  head/torso moves, short laptop travel), then swap in ~2 frames mid-move, hidden in a small knee dip. A long crossfade
  shows two laptops/faces, so don't widen the swap window. A short THINKING (<500 ms, finishing the last phrase) keeps
  the current pose, so stopping doesn't flash the thinking drawing. The poses were generated in Canva from the user's sheet; full-size originals are in the user's
  Canva accounts (see `README-character-art.txt` there). Drop full-size downloads (01-idle.png ... 05-typing2.png)
  into that folder and re-run the script to replace the placeholder-quality previews. `Prefs.character`; the Characters
  card in MainActivity; BubbleService swaps the bubble when idle. **Maya is hidden until launch:**
  `Characters.PREMIUM_VISIBLE = false` drops premium characters from `Characters.ALL`, so `byId` maps a saved "maya"
  to Classic and the Characters card is hidden (fewer than 2 characters). Code and art stay; flip it to true to launch.
  `Characters.PREMIUM_UNLOCKED_FOR_TESTING = true`:
  before selling, replace with a Google Play Billing subscription check + Restore purchase, and hide prices in builds
  where it can't be bought (website APK).
- `BubbleService.toggleDictation(source)` is the ONLY way to start/stop a dictation (bubble tap, notification, tile,
  island, the card's 🎤 More): it ignores starts while a note is starting (`noteStarting`) or the AI is processing.
  The delayed note start is the `noteStart` Runnable, cancelled in `onDestroy`; `DictationEngine.start()` refuses after
  `release()`.
- `BubbleService`: microphone-type foreground service; overlay bubble, notification, optional MediaSession for
  the island/media controls (hardware media buttons are ignored so they can't start the mic).
- `MicTileService`: Quick Settings tile that toggles the running service.
- `TypeAccessibilityService` + `LiveTyper`: types into the focused field via the accessibility InputMethod
  (Android 13+), else ACTION_SET_TEXT / ACTION_PASTE, else clipboard.
- `Prompts` + `Prefs.savedPrompts`: AI rewrite prompt library. Built-in presets plus the user's named prompts (JSON in prefs,
  max 30). The active prompt is just `Prefs.polishPrompt`; its name is found by matching text (edited by hand = "Custom").
  Managed in the app's prompt dialog: one tab row (＋ Custom, ★ saved, presets; selected tab highlighted). Custom shows
  an inline Name field + "Save to my prompts"; long-press a ★ tab to rename/delete. Editing a preset's text makes it Custom and
  switchable from the bubble's quick menu (📝 Prompt). `MainActivity.onResume` re-reads AI on/off and the prompt so
  changes made from the bubble aren't overwritten by `saveSettings()`.
- `Transcriber` / `Http`: provider REST calls with `HttpURLConnection` + `org.json` (AI rewrite times out at 30 s).
- `Prefs`: SharedPreferences (excluded from backup and device transfer), provider enums and default models.
- `ModelCatalog`: the Model dropdowns. Built-in model list per provider, plus the provider's own list-models
  API (fetched with the user's key, cached in Prefs, filtered to models the app's endpoint can use).
  "Other" lets the user type any name.

## Look and layout (same design as the website)
- Theme = the website's (`speaker-website/assets/style.css`): dotted paper (`bg_paper`, tile `drawable-xxhdpi/paper_dot.png`),
  ink `#111` outlines, HARD shadows (offset, no blur), flat yellow/pink/blue/lime/orange/mint, Archivo Black
  headings (`@font/archivo_black`), Space Grotesk text (`@font/space_grotesk` = static 450/700 instances made from the
  website's variable woff2 with fontTools). Colour roles keep their old names (`brand` = blue, `on_brand` = ink…).
- Shapes are layer-lists: an ink copy offset down-right + the fill with an ink stroke (`bg_card`, `bg_button_primary`
  = yellow .btn, `bg_button_tonal` = white .btn-sm, `bg_mic_*` circles, `bg_pill`). Pressed = the box drops onto its
  shadow. Change the look in `values/colors.xml`, `values/styles.xml` and these drawables, not per view.
- `activity_main.xml`: fixed top bar, then four pages in one ScrollView (`pageHome`, `pageVoice`, `pageAi`,
  `pageMore`) and a bottom tab bar (`tabHome`…; `MainActivity.setupTabs/showTab`, selected tab = `bg_tab_on`).
  Home = dictate, setup, bubble on/off, notes. Voice = wake word + commands + permissions, bubble & typing switches,
  characters. AI = AI rewrite (+ notes cleanup), speech engine, API keys. More = logs, privacy, version. All view ids
  are unchanged from before the redesign; keep card texts to one or two short lines.
- Rollback point for the old look: git tag `v57-before-ui-redesign`, APK in `dist/backup/`. Font licences:
  `docs/third-party-notices.md`.

## Conventions
- Settings text fields: `MainActivity.addSaveButton(field, saved, save)` puts a Save button under a field that shows
  while its text differs from the stored value (fields still also save on leaving the screen). `saveSettings()` must
  not re-save values the bubble can change (AI rewrite on/off is saved when switched; the prompt only if edited here,
  see `promptShown`). Notes open read-only (`openNote`) with ✎ Edit (`editNote`).
- targetSdk 36 means edge-to-edge (no opt-out): the theme has no action bar, and
  `MainActivity.applySystemBarPadding()` pads for system bars + IME. New screens must do the same.
- Edit source files with the Edit tool, or with .NET `[IO.File]` using UTF-8. PowerShell 5.1's
  `Get-Content`/`Set-Content` garble non-ASCII text. Keep LF line endings.
- The `Field` style must keep its `android:Widget.Material.Light.EditText` parent. Code-made text boxes use
  `EditText(ctx, null, 0, R.style.Field)`, which skips the theme's defaults; without the parent they aren't focusable and
  the keyboard never opens.
- No third-party dependencies (no AndroidX); keep it that way unless there's a strong reason.
- minSdk 26, targetSdk/compileSdk 36, Kotlin 2.0.21, AGP 8.7.3.
- Default model names go stale. Update the defaults in `Prefs.kt` and the built-in lists in `ModelCatalog.kt`
  (users also get the live list via Refresh).
- The mic foreground service must be started from the foreground (the activity) to keep mic access on
  Android 14+. Don't start it from the tile or background.
- Play policy: keep the accessibility disclosure dialog before opening Accessibility settings, and keep the
  in-app Privacy screen accurate when data flows change (also update `docs/privacy-policy.html`).
