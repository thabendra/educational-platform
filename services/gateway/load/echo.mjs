// A stand-in for Chat in GW-04's load test on kind (realtime-load.sh): a WebSocket echo server, Node only, no packages.
// It answers the upgrade on any path, echoes every text, binary and continuation frame as it came, answers ping with
// pong and a close with the same code. GET /health is 200 (the readiness probe). Not for anything but the load test.
import { createServer } from "node:http";
import { createHash } from "node:crypto";

const GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"; // RFC 6455 §1.3
const OPEN = { value: 0 };

/** One frame from the server (never masked): its first byte (FIN and opcode), then the payload. */
function frame(first, payload) {
  const n = payload.length;
  let head;
  if (n < 126) {
    head = Buffer.from([first, n]);
  } else if (n < 65536) {
    head = Buffer.from([first, 126, n >> 8, n & 255]);
  } else {
    head = Buffer.alloc(10);
    head[0] = first;
    head[1] = 127;
    head.writeBigUInt64BE(BigInt(n), 2);
  }
  return Buffer.concat([head, payload]);
}

const server = createServer((request, response) => {
  response.writeHead(request.url === "/health" ? 200 : 426, { "Content-Type": "text/plain" });
  response.end(request.url === "/health" ? `open ${OPEN.value}\n` : "a WebSocket upgrade only\n");
});

server.on("upgrade", (request, socket) => {
  const key = request.headers["sec-websocket-key"];
  if (!key) {
    socket.destroy();
    return;
  }
  const accept = createHash("sha1").update(key + GUID).digest("base64");
  socket.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
    + `Sec-WebSocket-Accept: ${accept}\r\n\r\n`);
  socket.setNoDelay(true);
  OPEN.value++;
  socket.once("close", () => OPEN.value--);
  socket.on("error", () => socket.destroy());

  let pending = Buffer.alloc(0);
  socket.on("data", (chunk) => {
    pending = Buffer.concat([pending, chunk]);
    for (;;) {
      if (pending.length < 2) return;
      const first = pending[0];
      const opcode = first & 0x0f;
      const masked = (pending[1] & 0x80) !== 0;
      let length = pending[1] & 0x7f;
      let at = 2;
      if (length === 126) {
        if (pending.length < 4) return;
        length = pending.readUInt16BE(2);
        at = 4;
      } else if (length === 127) {
        if (pending.length < 10) return;
        length = Number(pending.readBigUInt64BE(2));
        at = 10;
      }
      const maskAt = at;
      if (masked) at += 4;
      if (pending.length < at + length) return; // the rest of the frame is still on its way
      const payload = Buffer.from(pending.subarray(at, at + length));
      if (masked) {
        for (let i = 0; i < length; i++) payload[i] ^= pending[maskAt + (i & 3)];
      }
      pending = pending.subarray(at + length);
      if (opcode === 0x8) { // close: answer with the same code, then end
        socket.end(frame(0x88, payload.subarray(0, 2)));
        return;
      }
      if (opcode === 0x9) {
        socket.write(frame(0x8a, payload)); // ping → pong
      } else if (opcode !== 0xa) {
        socket.write(frame(first, payload)); // text, binary, continuation: echoed as they came
      }
    }
  });
});

const PORT = Number(process.env.PORT ?? 8080); // 8080 in the cluster (the chat route's port)
server.listen(PORT, () => console.log(`echo: listening on ${PORT}`));
process.on("SIGTERM", () => server.close(() => process.exit(0)));
