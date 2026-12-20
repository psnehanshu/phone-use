// phone-use relay: gives a phone a public HTTPS URL without opening any port.
//
// The phone keeps one outbound WebSocket to /connect. Public requests to
// /p/<channel>/... are piped to it as raw HTTP byte streams, multiplexed as
// binary frames: [type u8][stream id u32 BE][payload]
//   OPEN=1 (relay -> phone)  DATA=2 (both ways)  CLOSE=3 (both ways)
//
// <channel> = hex(sha256(secret))[0:32]; only the holder of the secret can
// attach as that phone. The phone still checks its own access token on every
// request, so this relay never sees anything it could use on its own.
import { DurableObject } from "cloudflare:workers";

const OPEN = 1, DATA = 2, CLOSE = 3;
const MAX_FRAME = 256 * 1024;
const enc = new TextEncoder();
const dec = new TextDecoder();
const REQ_SKIP = new Set(["host", "connection", "upgrade", "content-length", "transfer-encoding", "keep-alive", "te", "trailer", "proxy-connection"]);
const RES_SKIP = new Set(["connection", "content-length", "transfer-encoding", "keep-alive"]);

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/connect") {
      if (req.headers.get("Upgrade")?.toLowerCase() !== "websocket") return text(426, "expected a websocket");
      const secret = req.headers.get("X-Relay-Secret") || "";
      if (secret.length < 32) return text(401, "missing relay secret");
      return stub(env, await channelOf(secret)).fetch(req);
    }
    const m = url.pathname.match(/^\/p\/([0-9a-f]{32})(\/.*)?$/);
    if (m) {
      if (!m[2]) return Response.redirect(`${url.origin}${url.pathname}/${url.search}`, 301);
      return stub(env, m[1]).fetch(req);
    }
    if (url.pathname === "/") return text(200, "phone-use relay is running.\nhttps://github.com/psnehanshu/phone-use\n");
    return text(404, "not found");
  },
};

export class PhoneRelay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.streams = new Map(); // id -> { ws, buf, resolve, controller }
    // Keepalives are answered without waking the object.
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  phone() {
    return this.ctx.getWebSockets("phone")[0];
  }

  async fetch(req) {
    const url = new URL(req.url);
    if (url.pathname === "/connect") {
      for (const old of this.ctx.getWebSockets("phone")) {
        try { old.close(4000, "replaced by a newer connection"); } catch {}
      }
      const { 0: client, 1: server } = new WebSocketPair();
      this.ctx.acceptWebSocket(server, ["phone"]);
      return new Response(null, { status: 101, webSocket: client });
    }

    const ws = this.phone();
    if (!ws) return text(502, "Phone is offline. Open Phone Use and check Remote access.");

    const path = url.pathname.replace(/^\/p\/[0-9a-f]{32}/, "") + url.search;
    const body = new Uint8Array(await req.arrayBuffer());
    let head = `${req.method} ${path} HTTP/1.1\r\n`;
    for (const [k, v] of req.headers) if (!REQ_SKIP.has(k) && !k.startsWith("cf-")) head += `${k}: ${v}\r\n`;
    head += `Host: phone\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n`;
    const raw = concat(enc.encode(head), body);

    const id = crypto.getRandomValues(new Uint32Array(1))[0];
    const isHead = req.method === "HEAD";
    return new Promise((resolve) => {
      this.streams.set(id, { ws, buf: new Uint8Array(0), resolve, controller: null, isHead });
      try {
        ws.send(frame(OPEN, id));
        for (let o = 0; o < raw.length; o += MAX_FRAME) ws.send(frame(DATA, id, raw.subarray(o, o + MAX_FRAME)));
      } catch (e) {
        this.streams.delete(id);
        resolve(text(502, "Phone connection failed: " + e));
      }
    });
  }

  webSocketMessage(ws, msg) {
    if (typeof msg === "string") return; // "ping" is auto-answered
    const d = new Uint8Array(msg);
    if (d.length < 5) return;
    const type = d[0];
    const id = new DataView(d.buffer, d.byteOffset, d.byteLength).getUint32(1);
    const s = this.streams.get(id);
    if (!s) {
      if (type !== CLOSE) try { ws.send(frame(CLOSE, id)); } catch {}
      return;
    }
    if (type === DATA) this.onData(id, s, d.slice(5));
    else if (type === CLOSE) this.finish(id, s);
  }

  onData(id, s, p) {
    if (s.controller) {
      try { s.controller.enqueue(p); } catch {}
      return;
    }
    // Still reading the response head.
    s.buf = concat(s.buf, p);
    const end = indexOfHeadEnd(s.buf);
    if (end < 0) {
      if (s.buf.length > 64 * 1024) this.fail(id, s, "response head too large");
      return;
    }
    const lines = dec.decode(s.buf.subarray(0, end)).split("\r\n");
    const status = parseInt(lines[0].split(" ")[1], 10) || 502;
    const headers = new Headers();
    for (const l of lines.slice(1)) {
      const i = l.indexOf(":");
      if (i > 0 && !RES_SKIP.has(l.slice(0, i).trim().toLowerCase())) headers.append(l.slice(0, i).trim(), l.slice(i + 1).trim());
    }
    const rest = s.buf.slice(end + 4);
    s.buf = null;
    if (s.isHead || [101, 204, 205, 304].includes(status)) {
      s.controller = { enqueue() {}, close() {}, error() {} };
      s.resolve(new Response(null, { status, headers }));
      return;
    }
    const self = this;
    const body = new ReadableStream({
      start(c) {
        s.controller = c;
        if (rest.length) c.enqueue(rest);
      },
      cancel() {
        // The HTTP client went away (e.g. closed the live view): tell the phone.
        self.streams.delete(id);
        try { s.ws.send(frame(CLOSE, id)); } catch {}
      },
    });
    s.resolve(new Response(body, { status, headers }));
  }

  finish(id, s) {
    this.streams.delete(id);
    if (s.controller) { try { s.controller.close(); } catch {} }
    else s.resolve(text(502, "Phone closed the connection without a response."));
  }

  fail(id, s, why) {
    this.streams.delete(id);
    try { s.ws.send(frame(CLOSE, id)); } catch {}
    if (s.controller) { try { s.controller.error(new Error(why)); } catch {} }
    else s.resolve(text(502, why));
  }

  webSocketClose(ws, code, reason) {
    for (const [id, s] of this.streams) if (s.ws === ws) this.fail(id, s, "Phone disconnected.");
    try { ws.close(code, reason); } catch {}
  }

  webSocketError(ws) {
    for (const [id, s] of this.streams) if (s.ws === ws) this.fail(id, s, "Phone connection error.");
  }
}

function stub(env, channel) {
  return env.RELAY.get(env.RELAY.idFromName(channel));
}

async function channelOf(secret) {
  const h = new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(secret)));
  return [...h.slice(0, 16)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function frame(type, id, payload = new Uint8Array(0)) {
  const f = new Uint8Array(5 + payload.length);
  f[0] = type;
  new DataView(f.buffer).setUint32(1, id);
  f.set(payload, 5);
  return f;
}

function concat(a, b) {
  const r = new Uint8Array(a.length + b.length);
  r.set(a, 0);
  r.set(b, a.length);
  return r;
}

function indexOfHeadEnd(b) {
  for (let i = 0; i + 3 < b.length; i++) if (b[i] === 13 && b[i + 1] === 10 && b[i + 2] === 13 && b[i + 3] === 10) return i;
  return -1;
}

function text(status, s) {
  return new Response(s, { status, headers: { "Content-Type": "text/plain; charset=utf-8" } });
}
