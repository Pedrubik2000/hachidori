const bridge = globalThis.HachidoriEngine;
const CHUNK = 1 << 20;

function toBinary(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i += 8192) out += String.fromCharCode.apply(null, bytes.subarray(i, i + 8192));
  return out;
}

function fromBinary(text) {
  const out = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i += 1) out[i] = text.charCodeAt(i);
  return out;
}

function fs(op, a = "", b = "", c = "") {
  const reply = bridge.fs(op, a, b, c);
  if (reply.startsWith("err:")) {
    const code = reply.slice(4);
    throw Object.assign(new Error(code), { name: "ErrnoError", code });
  }
  return reply.slice(3);
}

function stat(path) {
  const { d, size, mtime } = JSON.parse(fs("stat", path));
  return { mode: d ? 0o040755 : 0o100644, size, mtime: new Date(mtime) };
}

const FS = {
  stat,
  lstat: stat,
  readdir: (path) => [".", "..", ...JSON.parse(fs("readdir", path))],
  mkdir: (path) => { fs("mkdir", path); },
  mkdirTree: (path) => { fs("mkdirTree", path); },
  rmdir: (path) => { fs("rmdir", path); },
  unlink: (path) => { fs("unlink", path); },
  rename: (from, to) => { fs("rename", from, to); },
  readFile: (path) => fromBinary(fs("read", path, "0", "-1")),
  writeFile(path, data) {
    fs("put", path, "", "0");
    for (let i = 0; i < data.length; i += CHUNK) fs("put", path, toBinary(data.subarray(i, i + CHUNK)), "1");
  },
  open: (path, flags) => ({ fd: Number(fs("open", path, flags)) }),
  close: (stream) => { fs("close", String(stream.fd), stream.sent ? String(stream.sent) : ""); },
  read(stream, buffer, offset, length, position) {
    const bytes = fromBinary(fs("pread", String(stream.fd), String(position), String(length)));
    buffer.set(bytes, offset);
    return bytes.length;
  },
  write(stream, data, offset, length) {
    for (let i = 0; i < length; i += CHUNK) {
      const part = data.subarray(offset + i, offset + Math.min(length, i + CHUNK));
      if (globalThis.HachidoriBin) {
        const message = new Uint8Array(4 + part.length);
        new DataView(message.buffer).setUint32(0, stream.fd);
        message.set(part, 4);
        globalThis.HachidoriBin.postMessage(message.buffer);
        stream.sent = (stream.sent ?? 0) + part.length;
      } else {
        fs("write", String(stream.fd), toBinary(part));
      }
    }
    return length;
  },
};

export default async function createHoshidicts() {
  let media = new Uint8Array(0);
  const engine = {
    FS,
    HEAPU8: new Uint8Array(0),
    UTF8ToString: (text) => text,
    ccall(name, returnType, argumentTypes, args) {
      if (name === "hdw_media_data") {
        engine.HEAPU8 = new Uint8Array(media.length + 1);
        engine.HEAPU8.set(media, 1);
        return 1;
      }
      const text = JSON.stringify(args.map(String));
      if (name === "hdw_media") {
        const bytes = bridge.call("hdw_media_bytes", text);
        if (bytes && !bytes.startsWith("!native-error:")) media = fromBinary(bytes);
        else media = Number(bridge.call("hdw_media", text)) > 0 ? fromBinary(bridge.call("hdw_media_data", "[]")) : new Uint8Array(0);
        return media.length;
      }
      const out = bridge.call(name, text);
      if (out.startsWith("!native-error:")) throw new Error(out.slice(14));
      if (returnType === "string") return out;
      return returnType === null ? undefined : Number(out);
    },
  };
  return engine;
}
