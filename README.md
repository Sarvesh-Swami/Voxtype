# VoxType: voice typing for every Android app

VoxType floats a mic bubble over every app. Tap it, talk, and your words are typed live into whatever
text field you're in: chats, email, notes, even terminals like Termux. Tap again to stop.

Dictation is **continuous**: one tap starts it, and it keeps typing as you speak, pauses included,
until you tap again or leave the text field.

**▶ Demo video:** https://www.youtube.com/watch?v=WXJg5yEeu1k

**⬇ Android app:** [voxtype.sarveshh.me/download.html](https://voxtype.sarveshh.me/download.html) (APK, version 1.2.0). Download the app to test every feature shown in the demo. **Coming soon to Google Play.**

## Run it in one command (web prototype)

VoxType is an Android app (`app/`). For judging, `web/` holds a web prototype of the same experience that runs
anywhere with Docker:

```bash
docker compose up --build
```

Then open **http://localhost:3000** in **Chrome or Edge** and allow the microphone. No keys or `.env` needed:

- **Dictation:** tap the mic or the character and talk (English, Hindi, Hinglish); words are typed live.
- **Voice notes:** "take a note … save it".
- **Wake word:** turn on *Listen for "Hey Voxy"*, then say "Hey Voxy" followed by a note or a command.
- **Voice commands ending in "go ahead":** say them or type them. Timers, alarms, search, maps, YouTube and
  calendar really run in the browser; phone-only actions show what the phone would do.
- **WhatsApp auto-reply and roast mode:** try them in the pretend chat.

AI features (rewrite, note tidying, AI command understanding, AI roasts) show "key not set" until you add a key:
copy `.env.example` to `.env`, fill in `AI_PROVIDER` and `AI_API_KEY`, and run the command again. Without a key,
roasts use built-in lines.

Without Docker: `cd web && npm start` (Node 20+). Tests: `cd web && npm test`.

## Features

- **Floating character** over every app: a little guy leaning on the screen edge. Tap = start/stop,
  drag = move, long-press = quick menu. While you talk he pulls his headphones down, opens his laptop and types.
- **Island / media controls**: start and stop from your phone's island, notification shade or lock
  screen (▶ = dictate, ⏸ = stop).
- **Notification** and **Quick Settings tile** ("Dictate").
- **Live typing**: words appear as you speak and are corrected as the recognizer refines them.
- **AI rewrite** (optional): your words collect in an editable draft; tap **Send** and the whole draft is
  rewritten once with your prompt ("fix my grammar", "make it professional", "translate to English"...).
  Pick a preset, or write and save your own prompts, and switch them from the app or the bubble's menu.
- **Voice notes**: tap the bubble and start with "take a note" (or tap *Take a note* in the app, bubble menu,
  notification or Quick Settings tile), speak, and say "save it". The note is cleaned up by AI (grammar, clear and concise) and your original words are kept.
- **Wake word** (optional): while the bubble is on screen, say "Hey Voxy" (or your own wake word). A chime plays, the
  character opens his laptop with a "Taking a note…" balloon: say your note, then "save it". Silence for 6 s = back to
  sleep. Recognised offline by the phone; audio is never stored or sent. *Set by voice* records your wake word a
  few times (guided), so VoxType learns exactly how your phone hears it.
- **No account, no servers, no ads, no analytics.** Your keys and settings stay on your phone.

## Speech engines (bring your own key)

| Engine | Default model | Key needed |
|---|---|---|
| Android built-in | (your phone's recognizer) | No |
| OpenAI | `gpt-4o-mini-transcribe` | Yes |
| Groq | `whisper-large-v3-turbo` | Yes (free tier available) |
| Google Gemini | `gemini-2.5-flash` | Yes |
| Deepgram | `nova-3` | Yes |
| Custom OpenAI-compatible | `whisper-1` | Yes (plus base URL) |

AI rewrite providers: OpenAI, Anthropic Claude, Google Gemini, Groq, or a custom OpenAI-compatible
endpoint. Every model name is editable in settings, so newer models work without an app update.

API keys are stored only in the app's private storage (excluded from backups and phone-to-phone
transfer) and are sent only to the provider each key belongs to.

## Getting started

1. Install VoxType from Google Play and open it.
2. Follow the **Finish setup** checklist:
   1. **Microphone**: to hear you.
   2. **Display over other apps**: for the floating bubble.
   3. **Auto-typing**: VoxType explains what it does, then opens Accessibility settings; turn on
      **VoxType auto-type**. Without it, dictation is copied to the clipboard so you can paste it.
   4. **Run in background** (recommended): stops the phone from closing the bubble.
3. Optional: choose an engine and paste your API key, or turn on **AI rewrite**.
4. Tap **Start floating bubble**, open any app, tap a text field, then tap the bubble and talk.

## Privacy

VoxType has no servers; the developer receives nothing. Audio is processed by your phone's speech
service (built-in engine) or sent directly from your phone to the provider you chose. See
[docs/privacy-policy.html](docs/privacy-policy.html) and the in-app **Privacy & permissions** screen.

## Build from source

Requirements: JDK 17 and the Android SDK (platform 36, build-tools 36.0.0). No Android Studio needed;
the Gradle wrapper pins Gradle 8.9. No third-party libraries.

```powershell
.\gradlew.bat assembleDebug     # debug APK: app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat bundleRelease     # Play bundle: app\build\outputs\bundle\release\app-release.aab
```

`bundleRelease` signs with the Play upload key in `keystore/` (`speaker-upload.jks` + `upload.properties`,
git-ignored). Release steps and Play Console declarations: [docs/play-store-release-checklist.md](docs/play-store-release-checklist.md).

Release builds contain only what's in this repository. The developer's private test tools (live logs to a
PC, sideload updater) live in a git-ignored `dev-local/` folder that only debug builds use when it's present.
