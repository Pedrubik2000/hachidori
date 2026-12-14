(() => {
  const N = globalThis.HachidoriNative;
  if (!N || globalThis.__hdShim) return;
  globalThis.__hdShim = true;
  const EXT_ID = "hachidori-android";
  const base = N.base();
  const manifest = JSON.parse(N.manifest());
  const href = location.href;
  const page = href.startsWith(base);
  let tabUrl = href;
  try { tabUrl = top.location.href; } catch {}
  const id = N.register(JSON.stringify({ page, url: href, frameId: window === top ? 0 : 1, tabUrl }));
  const tabId = N.tabId();
  const tab = () => ({ id: tabId, windowId: 1, active: true, url: tabUrl });
  let lastError;
  let seq = 0;
  const calls = new Map();
  const ports = new Map();

  const event = () => {
    const ls = new Set();
    return { ls, addListener: f => ls.add(f), removeListener: f => ls.delete(f), hasListener: f => ls.has(f), hasListeners: () => ls.size > 0 };
  };
  const fire = (ev, ...args) => ev.ls.forEach(l => { try { l(...args); } catch (e) { console.error(e); } });
  const call = (args, fn) => {
    const cb = typeof args.at(-1) === "function" ? args.pop() : null;
    const p = fn(...args);
    if (!cb) return p;
    p.then(v => cb(v), e => {
      lastError = { message: e?.message ?? String(e) };
      try { cb(); } finally { lastError = undefined; }
    });
  };
  const request = start => new Promise((resolve, reject) => {
    const r = `${id}:${++seq}`;
    calls.set(r, { resolve, reject });
    start(r);
  });
  const json = v => JSON.stringify(v ?? null);

  const onMessage = event();
  const dispatch = (message, sender, done) => {
    let pending = 0;
    let settled = false;
    const settle = (has, v) => {
      if (settled) return;
      if (has) { settled = true; done(true, v); } else if (pending === 0) { settled = true; done(false); }
    };
    for (const l of onMessage.ls) {
      let counted = false;
      let responded = false;
      const respond = v => {
        if (responded) return;
        responded = true;
        if (counted) pending--;
        settle(true, v);
      };
      let r;
      try { r = l(message, sender, respond); } catch (e) { console.error(e); continue; }
      if (r && typeof r.then === "function") {
        counted = true;
        pending++;
        r.then(v => { pending--; settle(true, v); }, e => { pending--; console.error(e); settle(false); });
      } else if (r === true && !responded) {
        counted = true;
        pending++;
      }
    }
    settle(false);
  };

  const onConnect = event();
  const makePort = (p, name, sender) => {
    const port = {
      name, sender, onMessage: event(), onDisconnect: event(),
      postMessage: m => N.portSend(p, id, json(m)),
      disconnect: () => { ports.delete(p); N.portClose(p, id); },
    };
    ports.set(p, port);
    return port;
  };

  const sockets = new Map();
  class NativeWebSocket extends EventTarget {
    constructor(url) {
      super();
      this.url = String(url);
      this.readyState = 0;
      this.onopen = this.onmessage = this.onclose = this.onerror = null;
      const w = N.wsOpen(id, this.url);
      if (w < 0) throw new Error("This WebSocket address is not allowed.");
      this.w = w;
      sockets.set(w, this);
    }
    send(data) {
      if (this.readyState === 0) throw new DOMException("WebSocket is still connecting.", "InvalidStateError");
      if (typeof data !== "string") throw new TypeError("Only text frames are supported.");
      if (this.readyState === 1) N.wsSend(id, this.w, data);
    }
    close(code = 1000, reason = "") {
      if (this.readyState >= 2) return;
      this.readyState = 2;
      N.wsClose(id, this.w, code, reason);
    }
  }
  Object.assign(NativeWebSocket, { CONNECTING: 0, OPEN: 1, CLOSING: 2, CLOSED: 3 });
  const emit = (ws, type, init) => {
    const event = Object.assign(new Event(type), init);
    try { ws[`on${type}`]?.(event); } catch (e) { console.error(e); }
    ws.dispatchEvent(event);
  };

  const posts = new Map();
  const webFetch = globalThis.fetch;
  const loopback = /^http:\/\/(127\.0\.0\.1|localhost)(:\d+)?(\/|$)/;
  const nativeFetch = (input, init = {}) => {
    const url = typeof input === "string" ? input : input instanceof URL ? input.href : input?.url;
    if (!loopback.test(String(url)) || (init.method || "GET").toUpperCase() !== "POST" || typeof init.body !== "string") return webFetch(input, init);
    return new Promise((resolve, reject) => {
      if (init.signal?.aborted) { reject(init.signal.reason ?? new DOMException("Aborted", "AbortError")); return; }
      const h = N.httpPost(id, String(url), init.body);
      if (h < 0) { reject(new TypeError("Failed to fetch")); return; }
      posts.set(h, { resolve, reject });
      init.signal?.addEventListener("abort", () => {
        if (!posts.delete(h)) return;
        N.httpAbort?.(id, h);
        reject(init.signal.reason ?? new DOMException("Aborted", "AbortError"));
      }, { once: true });
    });
  };

  const scenes = new Map();
  const scene = (audio, png = false) => new Promise(resolve => {
    const k = N.scene(id, audio, png);
    if (k < 0) { resolve(""); return; }
    scenes.set(k, resolve);
    setTimeout(() => { if (scenes.delete(k)) resolve(""); }, 15000);
  });
  const handlers = {
    scene: m => {
      scenes.get(m.k)?.(m.d || "");
      scenes.delete(m.k);
    },
    http: m => {
      const p = posts.get(m.h);
      if (!p) return;
      posts.delete(m.h);
      if (m.s <= 0) { p.reject(new TypeError("Failed to fetch")); return; }
      try { p.resolve(new Response([204, 205, 304].includes(m.s) ? null : m.d, { status: m.s, headers: { "Content-Type": "application/json" } })); }
      catch (e) { p.reject(e); }
    },
    ws: m => {
      const ws = sockets.get(m.w);
      if (!ws) return;
      if (ws.readyState >= 2 && (m.e === "open" || m.e === "message")) return;
      if (m.e === "open") ws.readyState = 1;
      if (m.e === "close") { ws.readyState = 3; sockets.delete(m.w); }
      emit(ws, m.e, m.e === "message" ? { data: m.d } : m.e === "close" ? { code: m.code, reason: m.d, wasClean: m.code !== 1006 } : {});
    },
    msg: m => {
      if (onMessage.ls.size === 0) { N.reply(m.r, id, false, "none"); return; }
      dispatch(m.m, { id: EXT_ID, ...m.s }, (has, v) => {
        const answered = has && v !== undefined;
        N.reply(m.r, id, answered, answered ? json(v) : "null");
      });
    },
    rep: m => {
      const c = calls.get(m.r);
      calls.delete(m.r);
      if (m.err) c?.reject(new Error(m.err)); else c?.resolve(m.has ? m.v : undefined);
    },
    sc: m => fire(onChanged, m.c, "local"),
    pc: m => {
      if (onConnect.ls.size === 0) { N.portClose(m.p, id); return; }
      const port = makePort(m.p, m.name, { id: EXT_ID, ...m.s });
      fire(onConnect, port);
    },
    pm: m => { const port = ports.get(m.p); if (port) fire(port.onMessage, m.m, port); },
    pd: m => {
      const port = ports.get(m.p);
      ports.delete(m.p);
      if (port) fire(port.onDisconnect, port);
    },
  };
  globalThis.__hdIn = (to, key) => {
    if (to === id) {
      const m = JSON.parse(N.take(key));
      handlers[m.t]?.(m);
    }
    for (let i = 0; i < window.length; i++) try { window[i].__hdIn?.(to, key); } catch {}
  };
  addEventListener("pagehide", () => N.unregister(id));

  const onChanged = event();
  const keyList = k => k == null ? null : typeof k === "string" ? [k] : Array.isArray(k) ? k : Object.keys(k);
  const refused = () => new Error(N.sReason?.() || "storage is read-only here");
  const local = {
    get: (...a) => call(a, async keys => {
      const stored = JSON.parse(N.sGet(json(keyList(keys))));
      return keys && typeof keys === "object" && !Array.isArray(keys) ? { ...keys, ...stored } : stored;
    }),
    set: (...a) => call(a, async items => { if (!N.sSet(id, json(items))) throw refused(); }),
    remove: (...a) => call(a, async keys => { if (!N.sRemove(id, json(keyList(keys)))) throw refused(); }),
    clear: (...a) => call(a, async () => { if (!N.sClear(id)) throw refused(); }),
    getBytesInUse: (...a) => call(a, async keys => N.sGet(json(keyList(keys))).length),
  };
  const mem = new Map();
  const session = {
    get: (...a) => call(a, async keys => {
      const names = keyList(keys) ?? [...mem.keys()];
      const out = keys && typeof keys === "object" && !Array.isArray(keys) ? { ...keys } : {};
      for (const k of names) if (mem.has(k)) out[k] = structuredClone(mem.get(k));
      return out;
    }),
    set: (...a) => call(a, async items => { for (const [k, v] of Object.entries(items)) mem.set(k, structuredClone(v)); }),
    remove: (...a) => call(a, async keys => { for (const k of keyList(keys)) mem.delete(k); }),
    clear: (...a) => call(a, async () => mem.clear()),
    getBytesInUse: (...a) => call(a, async () => 0),
    setAccessLevel: (...a) => call(a, async () => {}),
  };

  const getURL = path => base + String(path).replace(/^\//, "");
  const openUrl = (...a) => call(a, async o => { N.openUrl(o.url ?? ""); return { id: 0, url: o.url }; });
  const ok = value => (...a) => call(a, async () => value);
  const openTabs = () => JSON.parse(N.tabs()).map(t => ({ id: t.id, windowId: 1, active: true, url: t.url }));
  const startup = event();
  const runtime = {
    id: EXT_ID,
    getURL,
    getManifest: () => manifest,
    getPlatformInfo: ok({ os: "android", arch: "arm64" }),
    reload: () => {},
    openOptionsPage: (...a) => call(a, async () => { N.openUrl(getURL(manifest.options_page)); }),
    sendMessage: (...a) => call(a, (...args) => {
      if (args.length > 1 && typeof args[0] === "string") args.shift();
      return request(r => N.send(id, r, json(args[0])));
    }),
    onMessage,
    connect: (...a) => {
      const info = a.find(x => x && typeof x === "object");
      const p = `${id}:p${++seq}`;
      const port = makePort(p, info?.name ?? "", undefined);
      N.connect(id, p, port.name);
      return port;
    },
    onConnect,
    onInstalled: event(),
    onStartup: startup,
  };
  Object.defineProperty(runtime, "lastError", { get: () => lastError, enumerable: true });

  const api = {
    runtime,
    storage: { local, session, sync: { getBytesInUse: ok(0) }, onChanged },
    alarms: { getAll: ok([]) },
    scripting: {
      getRegisteredContentScripts: ok([]),
      executeScript: (...a) => call(a, async ({ target, func, args = [] }) => {
        if (typeof func !== "function") throw new Error("Only func is supported.");
        const n = N.run(id, target.tabId, json(target.documentIds ?? []), `(${func})(...${json(args)})`);
        if (n === 0) throw new Error("No frame to run the script in.");
        return Array.from({ length: n }, () => ({ frameId: 0, result: undefined }));
      }),
    },
    tabs: {
      create: openUrl,
      update: (...a) => call(a, async (t, o) => { if (o?.url) N.openUrl(o.url); return tab(); }),
      remove: ok(),
      sendMessage: (...a) => call(a, (tab, message) => request(r => N.tabSend(id, r, tab, json(message)))),
      query: (...a) => call(a, async () => openTabs()),
      get: (...a) => call(a, async t => {
        const found = openTabs().find(x => x.id === t);
        if (!found) throw new Error(`No tab with id: ${t}.`);
        return found;
      }),
      captureVisibleTab: (...a) => call(a, async (w, o = w) => {
        const png = o?.format === "png";
        const picture = await scene(false, png);
        if (!picture) throw new Error("This app gives no picture to capture.");
        return `data:image/${png ? "png" : "jpeg"};base64,${picture}`;
      }),
      getCurrent: (...a) => call(a, async () => tabId >= 0 ? tab() : undefined),
      getZoom: ok(1),
    },
    windows: { getCurrent: ok({ id: 1, focused: true, type: "normal" }), get: ok({ id: 1, focused: true, type: "normal" }), create: openUrl, update: ok({}) },
    permissions: {
      contains: ok(true),
      request: ok(true),
      remove: ok(true),
      getAll: ok({ permissions: manifest.permissions, origins: manifest.host_permissions }),
      onAdded: event(),
      onRemoved: event(),
    },
    commands: { getAll: ok([]), openShortcutSettings: ok(), onCommand: event() },
    downloads: {
      download: (...a) => call(a, async o => N.download(json(o))),
      search: ok([]),
      onChanged: event(),
    },
    extension: { isAllowedIncognitoAccess: ok(false), isAllowedFileSchemeAccess: ok(true) },
    management: { getSelf: ok({ id: EXT_ID, installType: "normal" }) },
    action: { setBadgeText: ok(), setBadgeBackgroundColor: ok() },
  };
  globalThis.chrome = api;
  globalThis.browser = api;

  globalThis.__hdApp = { hasPicture: () => N.hasScenePicture?.() === true };
  if (href === getURL("offscreen.html")) globalThis.fetch = nativeFetch;
  if (href === getURL("background.html")) {
    globalThis.WebSocket = NativeWebSocket;
    globalThis.fetch = nativeFetch;
    Object.assign(globalThis.__hdApp, { hasAudio: () => N.hasSceneAudio(), audio: () => scene(true),
      canRemove: () => N.canRemoveNote?.() === true, remove: ids => N.removeNotes?.(json(ids)) === true });
    addEventListener("load", () => setTimeout(() => fire(startup), 0));
  }
})();
