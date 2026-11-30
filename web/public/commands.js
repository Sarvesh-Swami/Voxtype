// Voice commands, understood on the device (no AI needed), the same way as the Android app's rules.
// understand(text) -> { kind, preview, ...fields } or null. app.js runs the action.

const NUM = {
  one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7, eight: 8, nine: 9, ten: 10, eleven: 11,
  twelve: 12, fifteen: 15, twenty: 20, thirty: 30, forty: 40, "forty five": 45, fifty: 50, sixty: 60, a: 1, an: 1,
};

const clean = (s) => s.toLowerCase().replace(/[“”"]/g, "").replace(/\s+/g, " ").replace(/[.!?]+$/, "").trim();
const title = (s) => s.replace(/\b\w/g, (c) => c.toUpperCase());
const num = (w) => (/^\d+(\.\d+)?$/.test(w) ? Number(w) : NUM[w]);

/** "go ahead" at the end of a phrase: returns what came before it, or null. */
export function beforeGoAhead(text) {
  const m = text.match(/^(.*?)[\s,.]*\bgo ahead[\s.!]*$/i);
  return m ? m[1].trim() : null;
}

/** "10 minutes", "an hour and a half", "90 seconds", "half an hour" -> seconds. */
export function durationSeconds(s) {
  s = clean(s);
  if (/^half an? hour$/.test(s)) return 1800;
  let total = 0;
  let found = false;
  const re = /(\d+(?:\.\d+)?|forty five|[a-z]+)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)(\s+and\s+a\s+half)?/g;
  for (const m of s.matchAll(re)) {
    const n = num(m[1]);
    if (n == null) continue;
    const unit = m[2][0] === "h" ? 3600 : m[2][0] === "m" ? 60 : 1;
    total += n * unit + (m[3] ? unit / 2 : 0);
    found = true;
  }
  return found && total > 0 ? Math.round(total) : null;
}

export function durationText(sec) {
  const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
  return [h && `${h} h`, m && `${m} min`, s && `${s} s`].filter(Boolean).join(" ") || "0 s";
}

/** "6:30 am", "7 pm", "18:45", "6.30" -> {h, m} in 24 h; no am/pm and 1-7 = afternoon (like the app). */
export function parseTime(s) {
  const m = clean(s).match(/^(\d{1,2})(?:[:. ](\d{2}))?\s*(a\.?m\.?|p\.?m\.?|in the morning|in the evening|at night)?$/);
  if (!m) return null;
  let h = Number(m[1]);
  const min = Number(m[2] || 0);
  if (h > 23 || min > 59) return null;
  const ap = m[3] || "";
  if (/^p|evening|night/.test(ap) && h < 12) h += 12;
  else if (/^a|morning/.test(ap) && h === 12) h = 0;
  else if (!ap && h >= 1 && h <= 7) h += 12;
  return { h, m: min };
}

export const clock = ({ h, m }) =>
  `${((h + 11) % 12) + 1}:${String(m).padStart(2, "0")} ${h < 12 ? "AM" : "PM"}`;

const names = (s) =>
  s.split(/\s*(?:,|\band\b|&)\s*/).map((n) => title(n.trim())).filter((n) => n && n.split(" ").length <= 3);

const DAYS = ["sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"];

function dayOffset(word, now) {
  if (word === "today") return 0;
  if (word === "tomorrow") return 1;
  const d = DAYS.indexOf(word);
  if (d < 0) return null;
  return ((d - now.getDay() + 7) % 7) || 7;
}

export function understand(raw, now = new Date()) {
  const s = clean(raw).replace(/^(please|hey voxy|voxy|can you|could you)\s+/, "").replace(/\s+please$/, "");
  let m;

  if ((m = s.match(/^(?:set |wake me up |create )?(?:an |the )?(?:alarm )?(?:for|at) (.+?)(?: alarm)?$/)) && /alarm|wake me/.test(s)) {
    const t = parseTime(m[1]);
    if (t) return { kind: "alarm", time: t, preview: `⏰ Alarm ${clock(t)}` };
  }
  if ((m = s.match(/^(?:set |start )?(?:a |the )?timer (?:for )?(.+)$/)) || (m = s.match(/^(?:set |start )?(?:a |an )?(.+?) timer$/))) {
    const sec = durationSeconds(m[1]);
    if (sec) return { kind: "timer", seconds: sec, preview: `⏱ Timer ${durationText(sec)}` };
  }
  if ((m = s.match(/^(?:turn |switch )?(on|off) (?:the )?(?:flash ?light|torch)$/)) ||
      (m = s.match(/^(?:turn |switch )?(?:the )?(?:flash ?light|torch) (on|off)$/))) {
    return { kind: "flashlight", on: m[1] === "on", preview: `🔦 ${m[1]}` };
  }
  if ((m = s.match(/^(pause|stop|resume|play|next|skip|previous)(?: the)? (?:music|song|track|video)$/)) || (m = s.match(/^(next|previous) (?:one)$/))) {
    const cmd = { stop: "pause", resume: "play", skip: "next" }[m[1]] || m[1];
    return { kind: "media", command: cmd, preview: `🎵 ${cmd}` };
  }
  if ((m = s.match(/^play (.+?)(?: on (youtube|spotify))?$/))) {
    return { kind: "play", query: m[1], app: m[2] || "youtube", preview: `▶ ${m[1].slice(0, 24)}` };
  }
  if ((m = s.match(/^(?:navigate|directions|take me|drive|get directions) to (.+)$/))) {
    return { kind: "navigate", place: m[1], preview: `🧭 ${title(m[1]).slice(0, 24)}` };
  }
  if ((m = s.match(/^(?:search(?: google| the web)?(?: for)?|google|look up) (.+)$/))) {
    return { kind: "search", query: m[1], preview: `🔎 ${m[1].slice(0, 24)}` };
  }
  if ((m = s.match(/^(?:send |write )?(?:a )?(?:whatsapp|message|text)(?: message)? to (.+?)(?: saying|:|,) (.+)$/))) {
    return { kind: "whatsapp", contact: title(m[1]), message: m[2], preview: `💬 ${title(m[1])}: “${m[2].slice(0, 20)}”` };
  }
  if ((m = s.match(/^reply to (.+?)(?: saying|:|,) (.+)$/)) && m[1].split(" ").length <= 3) {
    return { kind: "reply", contact: title(m[1]), message: m[2], preview: `↩ ${title(m[1])}: “${m[2].slice(0, 20)}”` };
  }
  if ((m = s.match(/^(?:call|phone|dial) (.+)$/))) {
    return { kind: "call", contact: title(m[1]), preview: `📞 Call ${title(m[1])}` };
  }
  if ((m = s.match(/^(?:add|schedule|create|put) (?:a |an )?(.+?) (today|tomorrow|on \w+day|\w+day)(?: at (.+))?(?: to my calendar| in my calendar)?$/))) {
    const off = dayOffset(m[2].replace(/^on /, ""), now);
    const t = m[3] ? parseTime(m[3].replace(/ (to|in) my calendar$/, "")) : null;
    if (off != null && (t || !m[3])) {
      const start = new Date(now.getFullYear(), now.getMonth(), now.getDate() + off, t ? t.h : 0, t ? t.m : 0);
      const titleText = title(m[1].replace(/^(?:event|meeting) (?=with)/, "meeting "));
      const when = (off === 0 ? "today" : off === 1 ? "tomorrow" : DAYS[start.getDay()].slice(0, 3)) + (t ? ` ${clock(t)}` : "");
      return { kind: "calendar", title: titleText, start, allDay: !t, preview: `📅 ${titleText.slice(0, 18)}, ${when}` };
    }
  }
  if (/^(?:i'?m|i am) back$|^(?:stop|turn off|end) (?:the )?auto[- ]?reply$|^auto[- ]?reply off$/.test(s)) {
    return { kind: "autoReplyOff", preview: "🤖 Auto-reply off" };
  }
  if ((m = s.match(/^(?:i'?m|i am|i will be|i'll be) (?:busy )?(.*?)(?: for (?:the next )?(.+?))?,? (?:turn on |put on |start )?auto[- ]?reply(?: on)?$/))) {
    const reason = m[1].replace(/^(?:going to be |gonna be )/, "").trim();
    const sec = m[2] ? durationSeconds(m[2]) : null;
    return {
      kind: "autoReplyOn", reason, seconds: sec,
      preview: `🤖 Auto-reply${reason ? `: ${reason.slice(0, 16)}` : ""}${sec ? `, ${durationText(sec)}` : ""}`,
    };
  }
  if ((m = s.match(/^roast mode (on|off)$/)) || (m = s.match(/^turn (on|off) roast mode$/))) {
    return { kind: "roastMode", on: m[1] === "on", preview: `🔥 Roast mode ${m[1]}` };
  }
  if ((m = s.match(/^(?:add|put) (.+?) (?:to|on|in) (?:the |my )?roast list$/))) {
    return { kind: "roastAdd", names: names(m[1]), preview: `🔥 Add ${names(m[1]).join(", ")}` };
  }
  if ((m = s.match(/^(?:remove|take) (.+?) (?:from|off) (?:the |my )?roast list$/))) {
    return { kind: "roastRemove", names: names(m[1]), preview: `🔥 Remove ${names(m[1]).join(", ")}` };
  }
  if (/^(?:clear|empty|reset) (?:the |my )?roast list$/.test(s)) return { kind: "roastClear", preview: "🔥 Clear the roast list" };
  if (/^(?:show|read|who is on) (?:me )?(?:the |my )?roast list$/.test(s)) return { kind: "roastShow", preview: "🔥 Roast list" };
  if ((m = s.match(/^(?:open|launch|start) (?:the )?(.+?)(?: app)?$/))) {
    return { kind: "open", app: m[1], preview: `Open ${title(m[1])}` };
  }
  return null;
}

/** Wake word: "hey voxy" and close sound-alikes ("hey foxy", "hi boxy", "okay voxy"). Returns the words after it, or null. */
export function afterWakeWord(text) {
  const m = clean(text).match(/\b(?:(?:hey|hi|hay|a|ok|okay)\s+)?(voxy|voxie|vox see|foxy|foxie|boxy|boxie|proxy|vaxy|voxi|moxie)\b[\s,]*(.*)$/);
  return m ? m[2] : null;
}

/** Note commands: start ("take a note ..."), save ("... save it") and cancel. */
export function noteStart(text) {
  const m = clean(text).match(/^(?:take|make|start|taken|take down) (?:a |an )?(?:note|not|out)\b[\s,:]*(.*)$/);
  return m ? m[1] : null;
}
export function noteSave(text) {
  const m = text.match(/^(.*?)[\s,.]*\bsave (?:it|the note|this note|this|note)[\s.!]*$/i);
  return m ? m[1].trim() : null;
}
export function noteCancel(text) {
  const t = clean(text);
  return /^(?:cancel|forget it|scrap that|never mind|delete it|discard)$/.test(t) || /\b(?:cancel|delete|discard) (?:the|this) note$/.test(t);
}
