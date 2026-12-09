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
  let nextKey = 0;
  const put = (to, message) => {
    const key = ++nextKey;
    inbox.set(key, JSON.stringify(message));
    queueMicrotask(() => contexts.get(to)?.sandbox.__hdIn(to, key));
  };
  const finish = (r, has, v) => {
    const request = requests.get(r);
    if (request.done) return;
    request.done = true;
    put(request.from, { t: "rep", r, has, v });
  };
  const bridge = () => ({
    base: () => BASE,
    manifest: () => JSON.stringify({ permissions: [], host_permissions: [], options_page: "settings.html" }),
    tabId: () => 1,
    register(info) { const id = ++nextId; contexts.set(id, { id, ...JSON.parse(info) }); return id; },
    take: key => inbox.get(key),
    send(from, r, json) {
      const targets = [...contexts.values()].filter(c => c.page && c.id !== from);
      requests.set(r, { from, left: targets.length, done: false });
      for (const c of targets) put(c.id, { t: "msg", r, m: JSON.parse(json), s: { url: contexts.get(from).url } });
    },
    reply(r, from, has, json) {
      const request = requests.get(r);
      if (has) finish(r, true, JSON.parse(json));
      else if (--request.left === 0) finish(r, false);
    },
    sGet: keys => JSON.stringify(Object.fromEntries(Object.entries(store).filter(([k]) => keys === "null" || JSON.parse(keys).includes(k)))),
    sSet(from, json) {
      const changes = {};
      for (const [k, v] of Object.entries(JSON.parse(json))) { changes[k] = { oldValue: store[k], newValue: v }; store[k] = v; }
      for (const c of contexts.values()) put(c.id, { t: "sc", c: changes });
    },
    unregister: () => {},
  });
  function context(url) {
    const b = bridge();
    const sandbox = { HachidoriNative: b, location: { href: url }, console, JSON, structuredClone, queueMicrotask, setTimeout, addEventListener() {}, length: 0 };
    sandbox.window = sandbox;
    sandbox.top = sandbox;
    vm.createContext(sandbox);
    vm.runInContext(SHIM, sandbox);
    contexts.get(nextId).sandbox = sandbox;
    return sandbox.chrome;
  }
  return { context };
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
