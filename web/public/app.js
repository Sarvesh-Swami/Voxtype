// VoxType web prototype. One speech recognizer feeds everything, like the Android app:
// tap = dictate into the text box; "Hey Voxy" = wake up for a note or a command; "take a note … save it" = note;
// "… go ahead" = command; auto-reply and roast mode answer the pretend WhatsApp chat.
import * as C from "./commands.js";

const $ = (id) => document.getElementById(id);
const el = {
  mic: $("micBtn"), micPill: $("micPill"), lang: $("lang"), target: $("target"), live: $("live"),
  aiToggle: $("aiToggle"), prompt: $("prompt"), aiPill: $("aiPill"),
  wakeToggle: $("wakeToggle"), wakePill: $("wakePill"),
  noteBtn: $("noteBtn"), notes: $("notes"), notesPill: $("notesPill"),
  cmdInput: $("cmdInput"), cmdGo: $("cmdGo"), cmdPreview: $("cmdPreview"), chips: $("chips"), cmdLog: $("cmdLog"),
  arPill: $("arPill"), roastPill: $("roastPill"), roastList: $("roastList"),
  chat: $("chat"), simFrom: $("simFrom"), simText: $("simText"), simSend: $("simSend"), simGroup: $("simGroup"),
  boy: $("boy"), bubble: $("bubble"), balloon: $("balloon"),
  ocard: $("ocard"), ocardKind: $("ocardKind"), ocardText: $("ocardText"), ocardLive: $("ocardLive"), ocardBtns: $("ocardBtns"),
  toasts: $("toasts"), torch: $("torch"),
};

const PROMPTS = [
  ["Clean up", "You clean up dictated text. Fix punctuation, capitalization and obvious speech-recognition mistakes, and remove filler words (um, uh, like). Do not add content, do not answer questions. Return only the cleaned text."],
  ["Fix grammar", "Fix grammar, spelling and punctuation. Keep my words and tone; change as little as possible."],
  ["Professional", "Rewrite it as clear, polite, professional writing suitable for work chat or email."],
  ["Casual", "Rewrite it as friendly, casual chat. Fix mistakes, keep it short and natural."],
  ["To English", "Translate it into natural English (it may be Hindi, Hinglish or another language). Fix grammar."],
  ["Concise", "Make it shorter and clearer without losing meaning. Fix grammar."],
];
const FALLBACK_ROASTS = [
  "Still typing? Your persistence is impressive. Your timing, not so much.",
  "I said I'm busy. Your message count says you're not.",
  "Breaking news: local person discovers the send button, refuses to stop pressing it.",
  "You've sent more messages than I've had thoughts about replying.",
  "Even my auto-reply is tired of you. And it's a robot.",
  "Message received, read, and lovingly ignored. Try again later. Much later.",
];
const MAX_ROASTS = 5;
const FINAL_LINE = "And that's your last reply from me: I'm not burning any more AI credits on you.";
const WAKE_SILENCE_MS = 6000;
const SESSION_SILENCE_MS = 45000;

// ---- small helpers ----

const store = {
  get(key, fallback) { try { const v = localStorage.getItem(key); return v ? JSON.parse(v) : fallback; } catch { return fallback; } },
  set(key, value) { try { localStorage.setItem(key, JSON.stringify(value)); } catch { /* private mode: keep in memory */ } },
};

function toast(html, ms = 4200) {
  const t = document.createElement("div");
  t.className = "toast";
  t.innerHTML = html;
  el.toasts.append(t);
  while (el.toasts.children.length > 3) el.toasts.firstChild.remove();
  setTimeout(() => t.remove(), ms);
}
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

async function api(path, body) {
  const res = await fetch(path, body ? { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(body) } : {});
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw Object.assign(new Error(data.error || `HTTP ${res.status}`), { status: res.status });
  return data;
}
const keyNotSet = () => toast("AI key not set: add <code>AI_API_KEY</code> to <code>.env</code> (see <code>.env.example</code>) and restart.");

/** Short synthesized chimes, like the app's (no audio files). */
const Chime = {
  ctx: null,
  unlock() { try { this.ctx ||= new AudioContext(); this.ctx.resume(); } catch { /* no audio */ } },
  play(freqs, step = 0.11) {
    try {
      this.unlock();
      const t0 = this.ctx.currentTime + 0.01;
      freqs.forEach((f, i) => {
        const o = this.ctx.createOscillator(), g = this.ctx.createGain(), t = t0 + i * step;
        o.type = "sine"; o.frequency.value = f;
        g.gain.setValueAtTime(0.0001, t);
        g.gain.exponentialRampToValueAtTime(0.22, t + 0.02);
        g.gain.exponentialRampToValueAtTime(0.0001, t + step * 2);
        o.connect(g).connect(this.ctx.destination);
        o.start(t); o.stop(t + step * 2.2);
      });
    } catch { /* no audio */ }
  },
  wake() { this.play([660, 880, 1175]); },
  sleep() { this.play([740, 554, 415], 0.14); },
  ding() { this.play([988, 1319], 0.09); },
  alarm() { this.play([880, 1175, 880, 1175, 880, 1175], 0.16); },
};

// ---- the character, his balloon and his card ----

let typingTimer = 0;
function setBoy(mode) { el.boy.classList.remove("idle", "listening", "thinking"); el.boy.classList.add(mode); }
function boyTypes() {
  el.boy.classList.add("typing");
  clearTimeout(typingTimer);
  typingTimer = setTimeout(() => el.boy.classList.remove("typing"), 700);
}
let balloonTimer = 0;
function balloon(text, ms = 0) {
  clearTimeout(balloonTimer);
  if (!text) { el.balloon.hidden = true; return; }
  el.balloon.textContent = text;
  el.balloon.hidden = false;
  el.balloon.style.animation = "none"; void el.balloon.offsetWidth; el.balloon.style.animation = "";
  if (ms) balloonTimer = setTimeout(() => { el.balloon.hidden = true; }, ms);
}

const CARD = {
  note: { label: "📝 NOTE · say “save it”", buttons: [["Save", "btn-primary", () => saveNote()], ["Cancel", "", () => cancelNote()]] },
  command: { label: "⚡ COMMAND · say “go ahead”", buttons: [["▶ Go ahead", "btn-primary", () => runCommand(cardText(), "card")], ["Cancel", "", () => endSession("Cancelled")]] },
  draft: { label: "✨ DRAFT · edit, then Send", buttons: [["✨ Send", "btn-primary", () => sendDraft()], ["Type as is", "", () => typeDraftAsIs()], ["Clear", "", () => endSession()]] },
};
function showCard(kind, text = "") {
  const c = CARD[kind];
  el.ocardKind.textContent = c.label;
  el.ocardText.value = text;
  el.ocardLive.textContent = "";
  el.ocardBtns.replaceChildren(...c.buttons.map(([label, cls, fn]) => {
    const b = document.createElement("button");
    b.className = `btn btn-sm ${cls}`; b.textContent = label; b.onclick = fn;
    return b;
  }));
  el.ocard.hidden = false;
}
const cardText = () => el.ocardText.value.trim();
function appendCard(words) {
  if (!words) return;
  const cur = el.ocardText.value.trimEnd();
  el.ocardText.value = cur ? `${cur} ${words}` : words;
  el.ocardText.scrollTop = el.ocardText.scrollHeight;
  boyTypes();
}
function hideCard() { el.ocard.hidden = true; el.ocardText.value = ""; }

// ---- speech recognition ----

const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
let rec = null, recRunning = false, wantRec = false, restartTimer = 0;

const state = {
  mode: "off",      // why the mic is on: "off" | "dictate" (tapped) | "wake" (waiting for "Hey Voxy")
  awake: false,     // woken by the wake word, waiting for a note or a command
  session: null,    // what the card holds: null | "note" | "command" | "draft"
};

function startRec() {
  if (!SR) { toast("Speech recognition needs Chrome or Edge."); return false; }
  wantRec = true;
  if (recRunning) return true;
  rec = new SR();
  rec.lang = el.lang.value;
  rec.continuous = true;
  rec.interimResults = true;
  rec.maxAlternatives = 1;
  rec.onresult = onResult;
  rec.onerror = onError;
  rec.onend = () => {
    recRunning = false;
    // Chrome ends a session after a pause or about a minute: keep listening while we still want to.
    if (wantRec) { clearTimeout(restartTimer); restartTimer = setTimeout(() => wantRec && startRec(), 250); }
  };
  try { rec.start(); recRunning = true; } catch { recRunning = false; }
  return true;
}
function stopRec() {
  wantRec = false;
  clearTimeout(restartTimer);
  try { rec?.stop(); } catch { /* already stopped */ }
}
function onError(e) {
  if (e.error === "no-speech" || e.error === "aborted") return;
  if (e.error === "not-allowed" || e.error === "service-not-allowed") {
    toast("🎤 Microphone blocked. Allow it from the icon in the address bar, then try again.");
    stopAll();
  } else if (e.error === "network") {
    toast("Chrome's speech service is unreachable (it needs internet).");
  } else if (e.error === "language-not-supported") {
    toast("This language isn't supported here; switched to English (India).");
    el.lang.value = "en-IN";
  } else if (e.error === "audio-capture") {
    toast("No microphone found.");
    stopAll();
  }
}
function onResult(e) {
  let interim = "";
  for (let i = e.resultIndex; i < e.results.length; i++) {
    const r = e.results[i];
    if (r.isFinal) handleFinal(r[0].transcript.trim());
    else interim += r[0].transcript;
  }
  handleInterim(interim.trim());
}
el.lang.onchange = () => { if (recRunning) { try { rec.stop(); } catch { /* restarts with the new language */ } } };

// ---- what the mic is doing ----

function refreshMicUi() {
  const on = state.mode === "dictate";
  el.mic.classList.toggle("on", on);
  el.mic.setAttribute("aria-label", on ? "Stop dictation" : "Start dictation");
  el.micPill.textContent = on ? "Listening…" : state.mode === "wake" ? "Waiting for “Hey Voxy”" : "Mic off";
  el.micPill.className = `pill ${on ? "hot" : state.mode === "wake" ? "on" : ""}`;
  el.wakePill.textContent = el.wakeToggle.checked ? (state.awake ? "Awake" : "Listening") : "Off";
  el.wakePill.className = `pill ${el.wakeToggle.checked ? "on" : ""}`;
}

function startDictation() {
  Chime.unlock();
  if (!startRec()) return;
  state.mode = "dictate";
  state.awake = false;
  clearTimeout(silenceTimer);
  setBoy("listening");
  if (!state.session) balloon("I'm listening…", 1800);
  refreshMicUi();
}
/** Tap again (bubble or mic): a note is saved, a draft waits for Send, the mic goes back to the wake word or off. */
function stopDictation() {
  if (state.session === "note") { saveNote(); return; }
  if (state.session === "command") { state.session = null; hideCard(); balloon(""); }
  el.live.textContent = "";
  backToIdle();
}
function backToIdle() {
  state.awake = false;
  clearTimeout(silenceTimer);
  if (el.wakeToggle.checked) { state.mode = "wake"; startRec(); }
  else { state.mode = "off"; stopRec(); }
  setBoy("idle");
  refreshMicUi();
}
function stopAll() {
  el.wakeToggle.checked = false;
  state.mode = "off"; state.awake = false;
  stopRec();
  setBoy("idle");
  refreshMicUi();
}
function toggleDictation() {
  if (state.mode === "dictate" || state.awake) stopDictation();
  else startDictation();
}
el.mic.onclick = toggleDictation;
el.bubble.onclick = toggleDictation;

// ---- wake word ----

let silenceTimer = 0;
function armSilence() {
  clearTimeout(silenceTimer);
  if (!state.awake || document.activeElement === el.ocardText) return;
  const ms = state.session ? SESSION_SILENCE_MS : WAKE_SILENCE_MS;
  silenceTimer = setTimeout(() => {
    if (!state.session || !cardText()) { endSession(); Chime.sleep(); balloon("Zzz…", 1600); }
    else if (state.session === "note") saveNote();
    else endSession("Timed out");
  }, ms);
}
function wakeUp() {
  state.awake = true;
  state.session = null;
  Chime.wake();
  navigator.vibrate?.(60);
  setBoy("listening");
  balloon("Listening…");
  armSilence();
  refreshMicUi();
}
el.wakeToggle.onchange = () => {
  Chime.unlock();
  if (el.wakeToggle.checked) {
    if (!SR) { el.wakeToggle.checked = false; toast("The wake word needs Chrome or Edge."); return; }
    if (state.mode === "off") { state.mode = "wake"; startRec(); }
    toast("Say “Hey Voxy”, then a note or a command.");
  } else if (state.mode === "wake") {
    if (state.awake) endSession();
    state.mode = "off"; stopRec(); setBoy("idle");
  }
  refreshMicUi();
};
el.ocardText.addEventListener("focus", () => clearTimeout(silenceTimer));
el.ocardText.addEventListener("blur", () => armSilence());

// ---- routing what was said ----

function handleInterim(text) {
  if (state.mode === "wake" && !state.awake) {
    if (text && C.afterWakeWord(text) != null) wakeUp();
    return;
  }
  if (state.awake) armSilence();
  if (!text) { el.live.textContent = ""; el.ocardLive.textContent = ""; return; }
  boyTypes();
  if (state.session) el.ocardLive.textContent = text;
  else if (state.awake) balloon(`“${text.slice(-40)}”`);
  else el.live.textContent = text;
}

function handleFinal(text) {
  el.live.textContent = "";
  el.ocardLive.textContent = "";
  if (!text) return;
  if (state.mode === "wake" && !state.awake) {
    const rest = C.afterWakeWord(text);
    if (rest == null) return;
    wakeUp();
    if (rest) route(rest);
    return;
  }
  if (state.awake) {
    const rest = C.afterWakeWord(text);         // the wake word heard live is still in the final words
    text = rest != null && !state.session ? rest : text;
    armSilence();
  }
  if (text) route(text);
}

function route(text) {
  if (state.session === "note") {
    if (C.noteCancel(text)) return cancelNote();
    const before = C.noteSave(text);
    if (before != null) { appendCard(before); return saveNote(); }
    return appendCard(text);
  }
  const note = C.noteStart(text);
  if (note != null) return startNote(note);

  const command = C.beforeGoAhead(text);
  if (command != null) {
    const full = state.session === "command" ? `${cardText()} ${command}`.trim() : command;
    return runCommand(full, state.awake || state.session === "command" ? "voice" : "dictation", text);
  }
  if (state.awake || state.session === "command") {
    if (state.session !== "command") { state.session = "command"; showCard("command"); }
    appendCard(text);
    const guess = C.understand(cardText());
    balloon(guess ? `${guess.preview} · say “go ahead”` : "Listening…");
    return;
  }
  dictate(text);
}

function dictate(text) {
  if (el.aiToggle.checked) {
    if (state.session !== "draft") { state.session = "draft"; showCard("draft"); }
    appendCard(text);
  } else {
    typeIntoBox(text);
  }
}

/** Types at the cursor like a keyboard: a space before, a capital at the start of a sentence. */
function typeIntoBox(text) {
  const box = el.target;
  const start = box.selectionStart ?? box.value.length, end = box.selectionEnd ?? box.value.length;
  const before = box.value.slice(0, start);
  const sentenceStart = !before.trim() || /[.!?]\s*$/.test(before);
  let words = sentenceStart ? text.charAt(0).toUpperCase() + text.slice(1) : text;
  if (before && !/\s$/.test(before)) words = ` ${words}`;
  box.setRangeText(words, start, end, "end");
  box.scrollTop = box.scrollHeight;
  boyTypes();
}
$("clearBtn").onclick = () => { el.target.value = ""; el.target.focus(); };
$("copyBtn").onclick = async () => {
  try { await navigator.clipboard.writeText(el.target.value); toast("Copied."); } catch { toast("Couldn't copy."); }
};

// ---- sessions end the same way ----

function endSession(message) {
  state.session = null;
  hideCard();
  balloon(message || "", message ? 1800 : 0);
  if (state.mode === "dictate" && !state.awake) { setBoy("listening"); return; }
  backToIdle();
}

// ---- AI rewrite ----

for (const [name] of PROMPTS) el.prompt.add(new Option(name, name));
el.prompt.value = store.get("vx.prompt", "Clean up");
el.prompt.onchange = () => store.set("vx.prompt", el.prompt.value);
el.aiToggle.checked = store.get("vx.ai", false);
el.aiToggle.onchange = () => store.set("vx.ai", el.aiToggle.checked);

let aiReady = false;
async function sendDraft() {
  const text = cardText();
  if (!text) return endSession();
  if (!aiReady) { keyNotSet(); return; }
  setBoy("thinking");
  balloon("Rewriting…");
  try {
    const { text: out } = await api("/api/rewrite", { text, prompt: PROMPTS.find(([n]) => n === el.prompt.value)?.[1] });
    typeIntoBox(out || text);
    endSession("Done ✓");
  } catch (err) {
    setBoy(state.mode === "dictate" ? "listening" : "idle");
    if (err.status === 503) keyNotSet();
    else toast(`Rewrite failed (${esc(err.message)}). Your draft is kept: tap ✨ Send to retry.`);
    balloon("");
  }
}
function typeDraftAsIs() { const t = cardText(); if (t) typeIntoBox(t); endSession(); }

// ---- notes ----

let notes = store.get("vx.notes", []);
function renderNotes() {
  el.notesPill.textContent = String(notes.length);
  if (!notes.length) { el.notes.innerHTML = '<li class="empty">No notes yet.</li>'; return; }
  el.notes.replaceChildren(...notes.map((n) => {
    const li = document.createElement("li");
    const when = new Date(n.created).toLocaleString([], { day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });
    li.innerHTML = `<div class="t"><span>${esc(n.title || "Note")}</span><span class="d">${esc(when)}${n.status === "pending" ? " · tidying…" : ""}</span>` +
      `<button class="del" title="Delete" aria-label="Delete note">🗑</button></div><p>${esc(n.body)}</p>` +
      (n.body !== n.original ? `<p class="orig">You said: ${esc(n.original)}</p>` : "");
    li.querySelector(".del").onclick = () => { notes = notes.filter((x) => x.id !== n.id); store.set("vx.notes", notes); renderNotes(); };
    return li;
  }));
}
function startNote(words) {
  // From the button while the mic is off or only waiting for the wake word: listen to the note directly.
  if (state.mode !== "dictate" && !state.awake) { if (!startRec()) return; state.mode = "dictate"; }
  state.session = "note";
  showCard("note");
  setBoy("listening");
  balloon("Taking a note…");
  Chime.ding();
  armSilence();
  refreshMicUi();
  if (words) route(words);          // "take a note buy milk save it" in one breath
}
async function saveNote() {
  const text = cardText();
  if (!text) return cancelNote();
  const note = { id: Date.now(), created: Date.now(), original: text, body: text, title: text.split(/\s+/).slice(0, 5).join(" "), status: aiReady ? "pending" : "raw" };
  notes.unshift(note);
  store.set("vx.notes", notes);
  renderNotes();
  Chime.ding();
  endSession("Saved! ✓");
  if (state.mode === "dictate") stopDictation();
  if (!aiReady) return;
  try {
    const { title, body } = await api("/api/note", { text });
    Object.assign(note, { title: title || note.title, body: body || text, status: "clean" });
  } catch { note.status = "raw"; }
  store.set("vx.notes", notes);
  renderNotes();
}
function cancelNote() { endSession("Note cancelled"); if (state.mode === "dictate") stopDictation(); }
el.noteBtn.onclick = () => { Chime.unlock(); if (!SR) { toast("Voice notes need Chrome or Edge."); return; } startNote(""); };

// ---- voice commands ----

const EXAMPLES = [
  "set a timer for 1 minute", "set an alarm for 6:30 am", "search for best biryani near me", "navigate to India Gate",
  "play kesariya on youtube", "turn on the flashlight", "send a whatsapp to Rahul saying I'm running late",
  "add meeting with Priya tomorrow at 3 pm", "I'm studying for 2 hours, auto reply", "roast mode on",
  "add Varnit and Anshu to the roast list", "I'm back",
];
for (const ex of EXAMPLES) {
  const b = document.createElement("button");
  b.className = "chip"; b.textContent = ex;
  b.onclick = () => { el.cmdInput.value = ex; el.cmdInput.dispatchEvent(new Event("input")); el.cmdInput.focus(); };
  el.chips.append(b);
}
el.cmdInput.oninput = () => {
  const guess = el.cmdInput.value.trim() && C.understand(el.cmdInput.value);
  el.cmdPreview.textContent = guess ? `${guess.preview} · press ▶ Go ahead` : "";
};
el.cmdInput.onkeydown = (e) => { if (e.key === "Enter") el.cmdGo.click(); };
el.cmdGo.onclick = () => { Chime.unlock(); runCommand(el.cmdInput.value, "typed"); };

function logCommand(title, detail, { link, bad } = {}) {
  const li = document.createElement("li");
  if (bad) li.className = "bad";
  li.innerHTML = `<b>${esc(title)}</b>${esc(detail)}` + (link ? ` <a href="${esc(link.url)}" target="_blank" rel="noopener">${esc(link.label)} ↗</a>` : "");
  el.cmdLog.prepend(li);
  while (el.cmdLog.children.length > 8) el.cmdLog.lastChild.remove();
  return li;
}

/** Runs a command; "source" says where it came from: typed, card, voice (wake session) or dictation. */
async function runCommand(text, source, spoken) {
  text = (text || "").trim();
  if (!text) return;
  let cmd = C.understand(text);
  if (!cmd && aiReady) {
    setBoy("thinking"); balloon("Thinking…");
    try { const { command } = await api("/api/command", { text }); if (command) cmd = C.understand(command); } catch { /* falls through */ }
  }
  if (!cmd) {
    if (source === "dictation") { dictate(spoken || text); return; }   // "… go ahead" in normal speech is just words
    logCommand("🤷 Not sure", ` “${text}”: try one of the examples, or say it differently.`, { bad: true });
    if (state.session || state.awake) endSession("I didn't get that");
    else balloon("I didn't get that", 1800);
    return;
  }
  if (source === "typed") { el.cmdInput.value = ""; el.cmdPreview.textContent = ""; }
  Chime.ding();
  const result = execute(cmd);
  if (state.session || state.awake) endSession(`${cmd.preview} ✓`);
  else { setBoy(state.mode === "dictate" ? "listening" : "idle"); balloon(`${cmd.preview} ✓`, 2200); }
  return result;
}

const APPS = {
  youtube: "https://www.youtube.com", gmail: "https://mail.google.com", mail: "https://mail.google.com",
  whatsapp: "https://web.whatsapp.com", maps: "https://maps.google.com", "google maps": "https://maps.google.com",
  instagram: "https://www.instagram.com", spotify: "https://open.spotify.com", chatgpt: "https://chatgpt.com",
  gemini: "https://gemini.google.com", calendar: "https://calendar.google.com", drive: "https://drive.google.com",
  linkedin: "https://www.linkedin.com", github: "https://github.com", twitter: "https://x.com", x: "https://x.com",
  netflix: "https://www.netflix.com", amazon: "https://www.amazon.in", flipkart: "https://www.flipkart.com",
  swiggy: "https://www.swiggy.com", zomato: "https://www.zomato.com",
};

/** Opens a link if the browser allows it (voice isn't a click, so pop-ups may be blocked); the log keeps a link anyway. */
function openLink(url) { try { window.open(url, "_blank", "noopener"); } catch { /* blocked */ } }

function execute(cmd) {
  const q = encodeURIComponent;
  switch (cmd.kind) {
    case "timer": return startTimer(cmd.seconds);
    case "alarm": return setAlarm(cmd.time);
    case "flashlight":
      el.torch.hidden = !cmd.on;
      return logCommand(cmd.preview, cmd.on ? " The screen lights up here; on Android the torch turns on." : " Torch off.");
    case "media":
      return logCommand(cmd.preview, " On Android this controls whatever is playing (Spotify, YouTube…).");
    case "play": {
      const url = cmd.app === "spotify" ? `https://open.spotify.com/search/${q(cmd.query)}` : `https://www.youtube.com/results?search_query=${q(cmd.query)}`;
      openLink(url);
      return logCommand(cmd.preview, ` on ${cmd.app}.`, { link: { url, label: "Open" } });
    }
    case "search": {
      const url = `https://www.google.com/search?q=${q(cmd.query)}`;
      openLink(url);
      return logCommand(cmd.preview, " Searching the web.", { link: { url, label: "Results" } });
    }
    case "navigate": {
      const url = `https://www.google.com/maps/dir/?api=1&destination=${q(cmd.place)}`;
      openLink(url);
      return logCommand(cmd.preview, " Directions in Google Maps.", { link: { url, label: "Maps" } });
    }
    case "open": {
      const url = APPS[cmd.app.toLowerCase()];
      if (url) openLink(url);
      return logCommand(cmd.preview, url ? "" : ` On Android this opens the ${cmd.app} app.`, url ? { link: { url, label: "Open" } } : {});
    }
    case "call":
      return logCommand(cmd.preview, ` On Android the dialer opens with ${cmd.contact}'s number from your contacts; you tap Call.`);
    case "whatsapp": {
      const url = `https://wa.me/?text=${q(cmd.message)}`;
      openLink(url);
      return logCommand(cmd.preview, ` WhatsApp opens with the message typed; pick ${cmd.contact} and tap Send.`, { link: { url, label: "WhatsApp" } });
    }
    case "reply":
      simReply(cmd.contact, cmd.message);
      return logCommand(cmd.preview, " Sent from the notification, no tap needed (see the pretend chat).");
    case "calendar": {
      const url = calendarUrl(cmd);
      openLink(url);
      return logCommand(cmd.preview, " The calendar opens with the event filled in; you tap Save.", { link: { url, label: "Calendar" } });
    }
    case "autoReplyOn": return autoReplyStart(cmd.reason, cmd.seconds);
    case "autoReplyOff": return autoReplyStop("you're back");
    case "roastMode":
      roast.mode = cmd.on; saveRoast();
      return logCommand(cmd.preview, cmd.on ? " Friends on the roast list who keep messaging get comebacks while auto-reply is on." : "");
    case "roastAdd":
      for (const n of cmd.names) if (!roast.list.some((x) => x.toLowerCase() === n.toLowerCase())) roast.list.push(n);
      saveRoast();
      return logCommand(cmd.preview, ` Roast list: ${roast.list.join(", ")}.`);
    case "roastRemove":
      roast.list = roast.list.filter((x) => !cmd.names.some((n) => n.toLowerCase() === x.toLowerCase()));
      saveRoast();
      return logCommand(cmd.preview, ` Roast list: ${roast.list.join(", ") || "empty"}.`);
    case "roastClear":
      roast.list = []; saveRoast();
      return logCommand(cmd.preview, "");
    case "roastShow":
      return logCommand(cmd.preview, `: ${roast.list.join(", ") || "empty"}.`);
    default:
      return logCommand("🤷", " Not supported.", { bad: true });
  }
}

function startTimer(seconds) {
  const li = logCommand(`⏱ Timer ${C.durationText(seconds)}`, "");
  const span = document.createElement("span");
  li.append(span);
  const end = Date.now() + seconds * 1000;
  const tick = () => {
    const left = Math.max(0, Math.round((end - Date.now()) / 1000));
    span.textContent = ` · ${C.durationText(left)} left`;
    if (left > 0) return setTimeout(tick, 500);
    span.textContent = " · done ✓";
    Chime.alarm();
    toast("⏱ Timer done!");
    balloon("⏱ Time's up!", 3000);
  };
  tick();
}
function setAlarm({ h, m }) {
  const now = new Date();
  const at = new Date(now.getFullYear(), now.getMonth(), now.getDate(), h, m);
  if (at <= now) at.setDate(at.getDate() + 1);
  setTimeout(() => { Chime.alarm(); toast(`⏰ Alarm: ${C.clock({ h, m })}`, 10000); balloon("⏰ Wake up!", 6000); }, at - now);
  return logCommand(`⏰ Alarm ${C.clock({ h, m })}`, ` set${at.getDate() !== now.getDate() ? " for tomorrow" : ""}. It rings here while this page is open; on Android the Clock app sets it.`);
}
function calendarUrl({ title, start, allDay }) {
  const pad = (n) => String(n).padStart(2, "0");
  const day = (d) => `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}`;
  const stamp = (d) => `${day(d)}T${pad(d.getHours())}${pad(d.getMinutes())}00`;
  const s = new Date(start);
  const e = allDay ? new Date(s.getFullYear(), s.getMonth(), s.getDate() + 1) : new Date(s.getTime() + 3600_000);
  const dates = allDay ? `${day(s)}/${day(e)}` : `${stamp(s)}/${stamp(e)}`;
  const tz = Intl.DateTimeFormat().resolvedOptions().timeZone;
  return `https://calendar.google.com/calendar/render?action=TEMPLATE&text=${encodeURIComponent(title)}&dates=${dates}&ctz=${encodeURIComponent(tz)}`;
}

// ---- WhatsApp auto-reply and roast mode (pretend chat) ----

const roast = { mode: store.get("vx.roastMode", false), list: store.get("vx.roastList", []) };
function saveRoast() { store.set("vx.roastMode", roast.mode); store.set("vx.roastList", roast.list); renderAutoReply(); }

const ar = { on: false, reason: "", until: 0, timer: 0, replied: new Set(), roasts: new Map(), chains: new Map() };
const autoMessage = (reason) => `This is an automated message: I'm busy${reason ? ` ${reason}` : ""} right now and will reach out to you as soon as possible.`;

function renderAutoReply() {
  el.arPill.textContent = ar.on ? `On until ${new Date(ar.until).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })}` : "Off";
  el.arPill.className = `pill ${ar.on ? "on" : ""}`;
  el.roastPill.textContent = `🔥 Roast mode ${roast.mode ? "on" : "off"}`;
  el.roastPill.className = `pill ${roast.mode ? "hot" : ""}`;
  el.roastList.textContent = roast.list.join(", ") || "empty";
}
function autoReplyStart(reason, seconds) {
  const sec = Math.min(seconds || 12 * 3600, 12 * 3600);
  Object.assign(ar, { on: true, reason, until: Date.now() + sec * 1000, replied: new Set(), roasts: new Map(), chains: new Map() });
  clearTimeout(ar.timer);
  ar.timer = setTimeout(() => autoReplyStop("time's up"), sec * 1000);
  chatSys(`🤖 Auto-reply on${reason ? ` (${reason})` : ""} until ${new Date(ar.until).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })}.`);
  renderAutoReply();
  return logCommand("🤖 Auto-reply on", ` Each person who messages gets: “${autoMessage(reason)}”`);
}
function autoReplyStop(why) {
  if (!ar.on) return logCommand("🤖 Auto-reply", " was already off.");
  const who = [...ar.replied].join(", ");
  Object.assign(ar, { on: false, replied: new Set(), roasts: new Map(), chains: new Map() });
  clearTimeout(ar.timer);
  chatSys(`🤖 Auto-reply off (${why}). Roast counts wiped.`);
  renderAutoReply();
  toast(`🤖 Auto-reply ended. Replied to: ${esc(who || "nobody")}.`);
  return logCommand("🤖 Auto-reply off", ` Replied to: ${who || "nobody"}.`);
}

function chatSys(text) { const p = document.createElement("p"); p.className = "sys"; p.textContent = text; el.chat.append(p); el.chat.scrollTop = el.chat.scrollHeight; }
function chatMsg(dir, from, text, extra = "") {
  const d = document.createElement("div");
  d.className = `msg ${dir} ${extra}`;
  d.innerHTML = `<small>${esc(from)}</small>${esc(text)}`;
  el.chat.append(d);
  el.chat.scrollTop = el.chat.scrollHeight;
}
const onRoastList = (name) => {
  const n = name.toLowerCase(), words = n.split(/\s+/);
  return roast.list.some((x) => { x = x.toLowerCase(); return x === n || words.includes(x); });
};

function incoming(from, text, isGroup) {
  from = from.trim() || "Friend";
  chatMsg("in", isGroup ? `${from} (group)` : from, text);
  if (!ar.on) return;
  if (isGroup) return chatSys("Group chat: auto-reply skips groups.");
  if (from.toLowerCase() === "you") return;
  const key = from.toLowerCase();
  if (!ar.replied.has(key)) {
    ar.replied.add(key);
    return setTimeout(() => chatMsg("out", "You (auto-reply)", autoMessage(ar.reason)), 400);
  }
  if (!roast.mode || !onRoastList(from)) return chatSys(`${from} already got the automated reply.`);
  // Roasts go out in order, one at a time per person, with no cooldown.
  const chain = (ar.chains.get(key) || Promise.resolve()).then(() => sendRoast(key, from, text));
  ar.chains.set(key, chain);
}
async function sendRoast(key, from, text) {
  const sent = ar.roasts.get(key) || [];
  if (!ar.on) return;
  if (sent.length >= MAX_ROASTS) return chatSys(`No more roasts for ${from}: all ${MAX_ROASTS} used.`);
  const level = sent.length + 1;
  let line;
  try {
    if (!aiReady) throw new Error("key not set");
    ({ text: line } = await api("/api/roast", { message: text, reason: ar.reason, level, earlier: sent }));
  } catch {
    line = FALLBACK_ROASTS[(level - 1) % FALLBACK_ROASTS.length];
  }
  if (!ar.on) return;
  if (level >= MAX_ROASTS) line = `${line.trim()} ${FINAL_LINE}`;
  sent.push(line);
  ar.roasts.set(key, sent);
  chatMsg("out", `You (roast ${level}/${MAX_ROASTS})`, line, "roast");
}
function simReply(contact, message) { chatMsg("out", `You → ${contact}`, message); }

el.simSend.onclick = () => {
  const text = el.simText.value.trim();
  if (!text) return;
  incoming(el.simFrom.value, text, el.simGroup.checked);
  el.simText.value = "";
  el.simText.focus();
};
el.simText.onkeydown = (e) => { if (e.key === "Enter") el.simSend.click(); };

// ---- start ----

async function init() {
  if (!SR) { $("noSpeech").hidden = false; el.mic.disabled = true; }
  const video = $("videoLink");
  if (video.getAttribute("href") === "#") video.hidden = true;
  renderNotes();
  renderAutoReply();
  refreshMicUi();
  try {
    const s = await api("/api/status");
    aiReady = s.ai;
    el.aiPill.textContent = s.ai ? `AI: ${s.provider} · ${s.model}` : "AI: key not set";
    el.aiPill.className = `pill ${s.ai ? "on" : "warn"}`;
  } catch {
    el.aiPill.textContent = "AI: server offline";
    el.aiPill.className = "pill warn";
  }
}
init();
