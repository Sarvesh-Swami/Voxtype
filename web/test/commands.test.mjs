// Run: cd web && npm test
import { test } from "node:test";
import assert from "node:assert/strict";
import * as C from "../public/commands.js";

const now = new Date(2026, 10, 30, 10, 0); // Mon 30 Nov 2026, 10:00
const u = (s) => C.understand(s, now);

test("go ahead is found only at the end", () => {
  assert.equal(C.beforeGoAhead("set a timer for 5 minutes, go ahead."), "set a timer for 5 minutes");
  assert.equal(C.beforeGoAhead("Go ahead"), "");
  assert.equal(C.beforeGoAhead("go ahead and call him"), null);
});

test("alarms", () => {
  assert.deepEqual(u("set an alarm for 6:30 am").time, { h: 6, m: 30 });
  assert.deepEqual(u("wake me up at 7").time, { h: 19, m: 0 }); // no am/pm and 1-7 = afternoon, like the app
  assert.deepEqual(u("alarm at 12 am").time, { h: 0, m: 0 });
  assert.equal(u("set an alarm for 6:30 pm").preview, "⏰ Alarm 6:30 PM");
});

test("timers and durations", () => {
  assert.equal(u("set a timer for 10 minutes").seconds, 600);
  assert.equal(u("timer for one minute").seconds, 60);
  assert.equal(u("set a timer for an hour and a half").seconds, 5400);
  assert.equal(u("5 minute timer").seconds, 300);
  assert.equal(u("set a timer for 90 seconds").seconds, 90);
  assert.equal(C.durationSeconds("half an hour"), 1800);
  assert.equal(C.durationText(3725), "1 h 2 min 5 s");
});

test("apps, search, maps, media, flashlight", () => {
  assert.equal(u("open YouTube").app, "youtube");
  assert.equal(u("search for best biryani near me").query, "best biryani near me");
  assert.equal(u("navigate to India Gate").place, "india gate");
  assert.deepEqual([u("play kesariya on youtube").kind, u("play kesariya on youtube").query], ["play", "kesariya"]);
  assert.equal(u("pause the music").command, "pause");
  assert.equal(u("turn on the flashlight").on, true);
  assert.equal(u("torch off").on, false);
});

test("people: call, WhatsApp, reply", () => {
  assert.equal(u("call Rahul").contact, "Rahul");
  const w = u("send a whatsapp to Rahul saying I'm running late");
  assert.deepEqual([w.kind, w.contact, w.message], ["whatsapp", "Rahul", "i'm running late"]);
  const r = u("reply to Priya: on my way");
  assert.deepEqual([r.kind, r.contact, r.message], ["reply", "Priya", "on my way"]);
});

test("calendar events", () => {
  const e = u("add meeting with Priya tomorrow at 3 pm");
  assert.equal(e.kind, "calendar");
  assert.equal(e.title, "Meeting With Priya");
  assert.equal(e.start.getDate(), 1); // 1 Dec
  assert.equal(e.start.getHours(), 15);
  const f = u("add dentist on friday");
  assert.equal(f.allDay, true);
  assert.equal(f.start.getDay(), 5);
});

test("auto-reply and roast mode", () => {
  const a = u("I'm studying for 2 hours, auto reply");
  assert.deepEqual([a.kind, a.reason, a.seconds], ["autoReplyOn", "studying", 7200]);
  assert.equal(u("I'm in a meeting, auto reply").reason, "in a meeting");
  assert.equal(u("I'm back").kind, "autoReplyOff");
  assert.equal(u("stop auto reply").kind, "autoReplyOff");
  assert.equal(u("roast mode on").on, true);
  assert.deepEqual(u("add Varnit and Anshu to the roast list").names, ["Varnit", "Anshu"]);
  assert.deepEqual(u("remove anshu from the roast list").names, ["Anshu"]);
  assert.equal(u("clear the roast list").kind, "roastClear");
});

test("unknown commands return null", () => {
  assert.equal(u("what is the meaning of life"), null);
  assert.equal(u("hello there"), null);
});

test("wake word and note phrases", () => {
  assert.equal(C.afterWakeWord("Hey Voxy take a note"), "take a note");
  assert.equal(C.afterWakeWord("hey foxy"), "");
  assert.equal(C.afterWakeWord("okay boxy set a timer"), "set a timer");
  assert.equal(C.afterWakeWord("I bought a new phone"), null);
  assert.equal(C.noteStart("take a note buy milk"), "buy milk");
  assert.equal(C.noteStart("taken out call the plumber"), "call the plumber");
  assert.equal(C.noteSave("buy milk and eggs, save it."), "buy milk and eggs");
  assert.equal(C.noteSave("I'll save it for later and then go"), null);
  assert.equal(C.noteCancel("cancel"), true);
  assert.equal(C.noteCancel("cancel the note"), true);
  assert.equal(C.noteCancel("we can cancel the trip"), false);
});
