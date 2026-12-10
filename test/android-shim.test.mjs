import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const SHIM = readFileSync(new URL("../extension/android-shim.js", import.meta.url), "utf8");
const BASE = "https://appassets.androidplatform.net/hachidori/";

function hub() {
  const contexts = new Map();
  const inbox = new Map();
  const requests = new Map();
  const store = {};
  let nextId = 0;
  let nextSocket = 0;
  const sent = [];
  const aborts = [];
  const scene = { picture: "", audio: "" };
  let nextKey = 0;
  const put = (to, message) => {
    const key = ++nextKey;
    inbox.set(key, JSON.stringify(message));
    queueMicrotask(() => contexts.get(to)?.sandbox.__hdIn(to, key));
  };
  const finish = (r, has, v, err) => {
    const request = requests.get(r);
    if (request.done) return;
    request.done = true;
    put(request.from, { t: "rep", r, has, v, err });
  };
  const bridge = () => ({
    base: () => BASE,
    manifest: () => JSON.stringify({ permissions: [], host_permissions: [], options_page: "settings.html" }),
    tabId: () => 1,
    register(info) { const id = ++nextId; contexts.set(id, { id, ...JSON.parse(info) }); return id; },
    take: key => inbox.get(key),
    send(from, r, json) {
      const targets = [...contexts.values()].filter(c => c.page && c.id !== from);
      requests.set(r, { from, left: targets.length, done: false, listeners: false });
      if (targets.length === 0) finish(r, false, undefined, "Could not establish connection. Receiving end does not exist.");
      for (const c of targets) put(c.id, { t: "msg", r, m: JSON.parse(json), s: { url: contexts.get(from).url } });
    },
    reply(r, from, has, json) {
      const request = requests.get(r);
      if (has) finish(r, true, JSON.parse(json));
      else {
        if (json !== "none") request.listeners = true;
        if (--request.left === 0) finish(r, false, undefined, request.listeners ? undefined : "Could not establish connection. Receiving end does not exist.");
      }
    },
    sGet: keys => JSON.stringify(Object.fromEntries(Object.entries(store).filter(([k]) => keys === "null" || JSON.parse(keys).includes(k)))),
    sReason: () => "dictionary list changed, retry",
    sSet(from, json) {
      if (json.includes("refuse")) return false;
      const changes = {};
      for (const [k, v] of Object.entries(JSON.parse(json))) { changes[k] = { oldValue: store[k], newValue: v }; store[k] = v; }
      for (const c of contexts.values()) put(c.id, { t: "sc", c: changes });
      return true;
    },
    tabs: () => JSON.stringify([...contexts.values()].filter(c => !c.page).map(c => ({ id: 1, url: c.tabUrl }))),
    wsOpen(from, url) {
      const w = ++nextSocket;
      queueMicrotask(() => { put(from, { t: "ws", w, e: "open" }); put(from, { t: "ws", w, e: "message", d: `hello ${url}` }); });
      return w;
    },
    wsSend: (from, w, text) => { sent.push(text); },
    wsClose: (from, w, code) => put(from, { t: "ws", w, e: "close", d: "", code }),
    unregister: () => {},
    httpPost: () => 7,
    httpAbort: (from, h) => aborts.push(h),
    scene(from, audio, png) {
      const k = ++nextKey;
      const d = audio ? scene.audio : scene.picture && (png ? `png:${scene.picture}` : scene.picture);
      setTimeout(() => put(from, { t: "scene", k, d }), 5);
      return k;
    },
    hasSceneAudio: () => scene.audio !== "",
  });
  function context(url) {
    const b = bridge();
    const sandbox = { HachidoriNative: b, AbortController, TypeError, location: { href: url }, console, JSON, structuredClone, queueMicrotask, setTimeout, EventTarget, Event, DOMException, addEventListener() {}, length: 0 };
    sandbox.window = sandbox;
    sandbox.top = sandbox;
    vm.createContext(sandbox);
    vm.runInContext(SHIM, sandbox);
    contexts.get(nextId).sandbox = sandbox;
    return sandbox.chrome;
  }
  return { context, sent, aborts, scene, sandboxes: contexts, push: put };
}

test("storage is shared and onChanged fires in every context", async () => {
  const h = hub();
  const a = h.context(`${BASE}background.html`);
  const b = h.context(`${BASE}settings.html`);
  const seen = [];
  a.storage.onChanged.addListener((c, area) => seen.push(["a", c.x.newValue, area]));
  b.storage.onChanged.addListener((c) => seen.push(["b", c.x.newValue]));
  await b.storage.local.set({ x: 1 });
  assert.deepEqual({ ...await a.storage.local.get({ x: 0, y: 5 }) }, { x: 1, y: 5 });
  assert.deepEqual(seen.sort(), [["a", 1, "local"], ["b", 1]]);
});

test("sendMessage replies through a promise and through sendResponse", async () => {
  const h = hub();
  const a = h.context(`${BASE}background.html`);
  const b = h.context(`${BASE}settings.html`);
  let echoed = 0;
  a.runtime.onMessage.addListener(() => { echoed++; });
  b.runtime.onMessage.addListener((m) => (m.kind === "promise" ? Promise.resolve({ got: m.kind }) : false));
  b.runtime.onMessage.addListener((m, s, send) => {
    if (m.kind !== "callback") return false;
    setTimeout(() => send({ got: m.kind, from: s.url }), 1);
    return true;
  });
  assert.deepEqual({ ...await a.runtime.sendMessage({ kind: "promise" }) }, { got: "promise" });
  assert.deepEqual({ ...await a.runtime.sendMessage({ kind: "callback" }) }, { got: "callback", from: `${BASE}background.html` });
  assert.equal(await a.runtime.sendMessage({ kind: "nobody" }), undefined);
  assert.equal(echoed, 0);
});

test("callback form of storage and sendMessage", async () => {
  const h = hub();
  const a = h.context(`${BASE}background.html`);
  const b = h.context(`${BASE}settings.html`);
  b.runtime.onMessage.addListener((m, s, send) => { send(m + 1); });
  const reply = await new Promise(resolve => a.runtime.sendMessage(1, resolve));
  assert.equal(reply, 2);
});

test("no-listener contexts fail the send, an undefined answer stays undefined", async () => {
  const h = hub();
  const a = h.context(`${BASE}background.html`);
  const b = h.context(`${BASE}settings.html`);
  await assert.rejects(a.runtime.sendMessage({ x: 1 }), /Receiving end does not exist/);
  b.runtime.onMessage.addListener(() => false);
  assert.equal(await a.runtime.sendMessage({ x: 1 }), undefined);
  b.runtime.onMessage.addListener((m, s, send) => { send(); return true; });
  assert.equal(await a.runtime.sendMessage({ x: 1 }), undefined);
});

test("a null answer stays null", async () => {
  const h = hub();
  const a = h.context(`${BASE}background.html`);
  const b = h.context(`${BASE}settings.html`);
  b.runtime.onMessage.addListener(() => Promise.resolve(null));
  assert.equal(await a.runtime.sendMessage({ x: 1 }), null);
});

test("tabs.query and tabs.get list the content tabs, not the caller", async () => {
  const h = hub();
  const a = h.context(`${BASE}background.html`);
  assert.deepEqual(await a.tabs.query({}), []);
  h.context("https://example.test/reader.html");
  const [tab] = await a.tabs.query({ active: true });
  assert.equal(tab.url, "https://example.test/reader.html");
  assert.equal((await a.tabs.get(tab.id)).id, tab.id);
  await assert.rejects(a.tabs.get(99), /No tab/);
});

test("the background context gets a native WebSocket, other contexts keep theirs", async () => {
  const h = hub();
  const background = h.context(`${BASE}background.html`);
  const settings = h.context(`${BASE}settings.html`);
  const [first, second] = [...h.sandboxes.values()].map(c => c.sandbox);
  assert.equal(typeof second.WebSocket, "undefined");
  const socket = new first.WebSocket("ws://127.0.0.1:8771/link");
  const events = [];
  socket.onopen = () => events.push("open");
  socket.addEventListener("message", e => events.push(e.data));
  socket.onclose = e => events.push(`close ${e.code}`);
  assert.equal(socket.readyState, 0);
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(socket.readyState, 1);
  socket.send("ping");
  socket.close();
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.deepEqual(events, ["open", "hello ws://127.0.0.1:8771/link", "close 1000"]);
  assert.deepEqual(h.sent, ["ping"]);
  assert.equal(socket.readyState, 3);
  assert.ok(background && settings);
});

test("a closing WebSocket ignores late frames and drops sends; wasClean follows the close", async () => {
  const h = hub();
  h.context(`${BASE}background.html`);
  const [{ sandbox }] = [...h.sandboxes.values()];
  const tick = () => new Promise(resolve => setTimeout(resolve, 5));
  const socket = new sandbox.WebSocket("ws://127.0.0.1:8771/link");
  assert.throws(() => socket.send("early"), /still connecting/);
  await tick();
  assert.throws(() => socket.send(new ArrayBuffer(1)), /Only text frames/);
  const events = [];
  socket.onmessage = () => events.push("message");
  socket.onclose = event => events.push(`close ${event.wasClean}`);
  socket.close();
  h.push(1, { t: "ws", w: 1, e: "message", d: "late" });
  socket.send("dropped");
  await tick();
  assert.deepEqual(events, ["close true"]);
  assert.deepEqual(h.sent, []);

  const clean = new sandbox.WebSocket("ws://127.0.0.1:8771/link");
  const aborted = new sandbox.WebSocket("ws://127.0.0.1:8771/link");
  const closes = [];
  clean.onclose = event => closes.push(["clean", event.code, event.wasClean]);
  aborted.onclose = event => closes.push(["aborted", event.code, event.wasClean]);
  await tick();
  h.push(1, { t: "ws", w: 2, e: "close", d: "", code: 1001 });
  h.push(1, { t: "ws", w: 3, e: "close", d: "", code: 1006 });
  await tick();
  assert.deepEqual(closes, [["clean", 1001, true], ["aborted", 1006, false]]);
});

test("a refused storage write carries the native reason", async () => {
  const chrome = hub().context(`${BASE}background.html`);
  await assert.rejects(chrome.storage.local.set({ refuse: 1 }), /dictionary list changed, retry/);
});

test("an aborted loopback POST is cancelled on the native side", async () => {
  const h = hub();
  h.context(`${BASE}background.html`);
  const background = [...h.sandboxes.values()][0].sandbox;
  const controller = new AbortController();
  const reply = background.fetch("http://127.0.0.1:8765", { method: "POST", body: "{}", signal: controller.signal });
  controller.abort();
  await assert.rejects(reply);
  assert.deepEqual(h.aborts, [7]);
});

test("captureVisibleTab gives the app's picture, and the background reads the app's line audio", async () => {
  const h = hub();
  const chrome = h.context(`${BASE}background.html`);
  const background = [...h.sandboxes.values()][0].sandbox;
  await assert.rejects(chrome.tabs.captureVisibleTab(1, { format: "jpeg" }), /no picture/);
  h.scene.picture = "/9j/AAA";
  assert.equal(await chrome.tabs.captureVisibleTab(1, { format: "jpeg" }), "data:image/jpeg;base64,/9j/AAA");
  assert.equal(await chrome.tabs.captureVisibleTab(1, { format: "png" }), "data:image/png;base64,png:/9j/AAA");
  assert.equal(background.__hdApp.hasAudio(), false);
  h.scene.audio = "//uQ";
  assert.equal(background.__hdApp.hasAudio(), true);
  assert.equal(await background.__hdApp.audio(), "//uQ");
});
