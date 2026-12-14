// SPDX-License-Identifier: GPL-3.0-or-later
import { createAnkiGateway } from "./anki.js";
import { fetchAnkiIndex } from "./anki-index.js";

const waiting = new Map();
let next = 0;

function parentFetch(url, init = {}) {
  return new Promise((resolve, reject) => {
    if (init.signal?.aborted) { reject(init.signal.reason ?? new DOMException("Aborted", "AbortError")); return; }
    const k = ++next;
    waiting.set(k, { resolve, reject });
    init.signal?.addEventListener("abort", () => {
      if (waiting.delete(k)) reject(init.signal.reason ?? new DOMException("Aborted", "AbortError"));
    }, { once: true });
    self.postMessage({ post: { k, url: String(url), body: init.body } });
  });
}

self.onmessage = async ({ data }) => {
  if (data?.reply) {
    const { k, status, text, failed } = data.reply;
    const w = waiting.get(k);
    if (!w) return;
    waiting.delete(k);
    if (failed !== undefined) w.reject(new TypeError(failed)); else w.resolve(new Response(text, { status }));
    return;
  }
  const source = data;
  try {
    const gateway = createAnkiGateway({ fetch: parentFetch });
    const invoke = (action, params, timeoutMs) =>
      gateway.invoke(action, params, source.apiKey, timeoutMs, source.url);
    self.postMessage({ rows: await fetchAnkiIndex(invoke, source) });
  } catch (error) {
    self.postMessage({ error: error.message || String(error) });
  }
};
