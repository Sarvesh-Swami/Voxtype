// Starts the real server with no AI key and checks it serves the app and fails AI calls cleanly.
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const PORT = 3999;
const base = `http://127.0.0.1:${PORT}`;
let proc;

before(async () => {
  const env = { ...process.env, PORT: String(PORT), AI_API_KEY: "" };
  proc = spawn(process.execPath, [fileURLToPath(new URL("../server.mjs", import.meta.url))], { env, stdio: "pipe" });
  for (let i = 0; i < 50; i++) {
    try { await fetch(`${base}/api/status`); return; } catch { await new Promise((r) => setTimeout(r, 100)); }
  }
  throw new Error("server did not start");
});
after(() => proc?.kill());

test("serves the main screen", async () => {
  const res = await fetch(base + "/");
  assert.equal(res.status, 200);
  assert.match(res.headers.get("content-type"), /text\/html/);
  assert.match(await res.text(), /VoxType/);
  for (const f of ["/app.js", "/commands.js", "/styles.css", "/fonts/archivo_black.ttf"]) {
    assert.equal((await fetch(base + f)).status, 200, f);
  }
});

test("starts without a key and says so", async () => {
  assert.deepEqual(await (await fetch(base + "/api/status")).json(), { ai: false, provider: null, model: null });
  const res = await fetch(base + "/api/rewrite", { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify({ text: "hello" }) });
  assert.equal(res.status, 503);
  assert.equal((await res.json()).error, "key not set");
});

test("rejects bad input and paths", async () => {
  const empty = await fetch(base + "/api/note", { method: "POST", body: "{}" });
  assert.equal(empty.status, 400);
  const bad = await fetch(base + "/api/roast", { method: "POST", body: "not json" });
  assert.equal(bad.status, 400);
  const big = await fetch(base + "/api/rewrite", { method: "POST", body: JSON.stringify({ text: "x".repeat(30000) }) }).catch(() => ({ status: 413 }));
  assert.equal(big.status, 413);
  assert.equal((await fetch(base + "/..%2fserver.mjs")).status, 403);
  assert.equal((await fetch(base + "/nope.js")).status, 404);
  assert.equal((await fetch(base + "/api/nope")).status, 404);
});
