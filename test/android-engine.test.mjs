import assert from "node:assert/strict";
import test from "node:test";

const calls = [];
globalThis.HachidoriEngine = {
  call: (name, args) => {
    calls.push([name, JSON.parse(args)]);
    if (name === "hdw_media_data") return "\u0001\u0002";
    return name === "hdw_lookup" ? "{}" : name === "hdw_deinflect" ? "!native-error:boom" : "1";
  },
  fs: (op, a) => (a === "/dicts/missing" ? "err:ENOENT" : `ok:${op === "stat" ? JSON.stringify({ d: true, size: 0, mtime: 5 }) : "[\"x\"]"}`),
};

const { default: createHoshidicts } = await import("../extension/android-engine.js");
const engine = await createHoshidicts();

test("ccall passes strings and converts the reply by return type", () => {
  assert.equal(engine.ccall("hdw_lookup", "string", ["string", "number"], ["a", 3]), "{}");
  assert.deepEqual(calls.at(-1), ["hdw_lookup", ["a", "3"]]);
  assert.equal(engine.ccall("hdw_add_dict", "number", ["string"], ["p"]), 1);
});

test("a native error becomes an exception", () => {
  assert.throws(() => engine.ccall("hdw_deinflect", "string", ["string"], ["x"]), /boom/);
});

test("FS maps native errors and entries", () => {
  assert.throws(() => engine.FS.stat("/dicts/missing"), { code: "ENOENT" });
  assert.equal((engine.FS.stat("/dicts/a").mode & 0o170000), 0o040000);
  assert.deepEqual(engine.FS.readdir("/dicts"), [".", "..", "x"]);
});

test("media bytes come back through HEAPU8 at the returned pointer", () => {
  const pointer = engine.ccall("hdw_media_data", "pointer", [], []);
  assert.deepEqual([...engine.HEAPU8.subarray(pointer, pointer + 2)], [1, 2]);
});
