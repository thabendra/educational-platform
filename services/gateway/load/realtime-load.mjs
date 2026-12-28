// GW-04's load tests on kind, the client side (realtime-load.sh sets up the echo Chat and runs this). Node 22+: its
// built-in WebSocket, no packages. Every socket goes through the kind Ingress and the gateway, like a browser.
//
//   node realtime-load.mjs restart [--sockets 200]  [--base ws://localhost:8080]
//        AC-7: open the sockets, restart the gateway (kubectl rollout restart), and check that every socket got close
//        1001 and was open again, through another pod, within 30 s (backoff 1 s, 2 s, 4 s … with jitter, like the app).
//   node realtime-load.mjs idle    [--sockets 5000] [--minutes 10] [--base ws://localhost:8080]
//        AC-8: open the sockets and keep them 10 minutes with a ping every 25 s; no error, every ping echoed, and the
//        gateway pods' memory below their limit (kubectl top, when the cluster has metrics-server).
// Exit code 0 when the test passed, 1 when not.
import { execFile, execFileSync } from "node:child_process";
import { promisify } from "node:util";

const [mode, ...rest] = process.argv.slice(2);
const option = (name, fallback) => {
  const at = rest.indexOf(`--${name}`);
  return at >= 0 ? rest[at + 1] : fallback;
};
if (mode !== "restart" && mode !== "idle") {
  console.error("usage: realtime-load.mjs restart|idle [--sockets N] [--minutes M] [--base ws://host:port]");
  process.exit(2);
}
const URL_ = `${option("base", "ws://localhost:8080")}/v1/chat/ws`;
const SOCKETS = Number(option("sockets", mode === "restart" ? "200" : "5000"));
const MINUTES = Number(option("minutes", "10"));
const PING_MS = Number(process.env.PING_MS ?? 25_000);
const ECHO_WAIT_MS = 10_000;
const RECONNECT_LIMIT_MS = 30_000;
const WAVE = 100; // sockets opened at once
const kubectl = (...args) => execFileSync("kubectl", ["-n", "sparta", ...args], { encoding: "utf8" }).trim();
/** kubectl without blocking: the sockets keep handling their closes and reconnects meanwhile. */
const kubectlAsync = (...args) => promisify(execFile)("kubectl", ["-n", "sparta", ...args], { encoding: "utf8" });
const log = (text) => console.log(`${new Date().toISOString().slice(11, 19)}  ${text}`);

const errors = [];
const sockets = [];

/** One client socket, like a browser tab. In restart mode it reconnects after a close, else a close is an error. */
class Client {
  constructor(id) {
    this.id = id;
    this.closes = [];      // {code, at}
    this.reconnects = [];  // ms from a close to open again
    this.missedEchoes = 0;
    this.stopping = false;
  }

  open() {
    return new Promise((resolve) => {
      const ws = new WebSocket(URL_);
      this.ws = ws;
      let opened = false;
      ws.onopen = () => {
        opened = true;
        const closed = this.closes.at(-1);
        if (closed && closed.reopenedAt === undefined) {
          closed.reopenedAt = Date.now();
          this.reconnects.push(closed.reopenedAt - closed.at);
        }
        resolve(true);
      };
      ws.onmessage = () => { this.echoAt = Date.now(); };
      ws.onerror = () => {}; // the close that follows says what happened
      ws.onclose = (event) => {
        if (this.stopping) return;
        if (!opened) {
          resolve(false);
          return;
        }
        this.closes.push({ code: event.code, at: Date.now() });
        if (mode === "idle") {
          errors.push(`socket ${this.id} closed with ${event.code} ${event.reason}`);
        } else {
          this.reconnect(1);
        }
      };
    });
  }

  async reconnect(attempt) {
    const backoff = Math.min(1000 * 2 ** (attempt - 1), 30_000);
    await sleep(backoff / 2 + Math.random() * backoff / 2); // jitter: half to all of the backoff
    if (this.stopping) return;
    if (!(await this.open())) this.reconnect(attempt + 1);
  }

  ping() {
    if (this.ws?.readyState !== WebSocket.OPEN) return;
    const sent = Date.now();
    this.ws.send(`ping ${sent}`);
    setTimeout(() => {
      if (this.ws?.readyState === WebSocket.OPEN && !(this.echoAt >= sent)) this.missedEchoes++;
    }, ECHO_WAIT_MS);
  }

  stop() {
    this.stopping = true;
    this.ws?.close(1000);
  }
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const openNow = () => sockets.filter((s) => s.ws?.readyState === WebSocket.OPEN).length;

async function openAll() {
  for (let i = 0; i < SOCKETS; i += WAVE) {
    const wave = [];
    for (let j = i; j < Math.min(i + WAVE, SOCKETS); j++) {
      const client = new Client(j);
      sockets.push(client);
      wave.push(client.open().then((ok) => ok || errors.push(`socket ${j} did not open`)));
    }
    await Promise.all(wave);
  }
  log(`${openNow()} of ${SOCKETS} sockets open`);
}

/** The largest memory of the gateway's own container per pod, and its limit; null without metrics-server. */
async function gatewayMemory() {
  try {
    const { stdout } = await kubectlAsync("top", "pod", "-l", "app.kubernetes.io/name=gateway", "--containers",
      "--no-headers");
    const rows = stdout.trim();
    const mib = rows.split("\n").map((row) => row.trim().split(/\s+/))
      .filter((cols) => cols[1] && cols[1] !== "linkerd-proxy")
      .map((cols) => Number.parseInt(cols[3], 10));
    return Math.max(...mib);
  } catch {
    return null;
  }
}

function mib(quantity) {
  const n = Number.parseFloat(quantity);
  if (quantity.endsWith("Gi")) return n * 1024;
  if (quantity.endsWith("Mi")) return n;
  return n / 1024 / 1024;
}

async function idle() {
  let limit = 0;
  try {
    limit = mib(kubectl("get", "deploy", "gateway", "-o",
      "jsonpath={.spec.template.spec.containers[?(@.name==\"gateway\")].resources.limits.memory}") || "0");
  } catch {
    log("the gateway's memory limit can't be read (kubectl): memory is not checked here");
  }
  await openAll();
  const pinger = setInterval(() => sockets.forEach((s) => s.ping()), PING_MS);
  let maxMemory = null;
  const until = Date.now() + MINUTES * 60_000;
  while (Date.now() < until) {
    await sleep(30_000);
    const memory = await gatewayMemory();
    if (memory !== null) maxMemory = Math.max(maxMemory ?? 0, memory);
    const missed = sockets.reduce((n, s) => n + s.missedEchoes, 0);
    log(`${openNow()} open, ${errors.length} errors, ${missed} pings without echo`
      + (memory === null ? "" : `, gateway memory ${memory} Mi of ${limit} Mi`));
  }
  clearInterval(pinger);
  await sleep(ECHO_WAIT_MS);
  const missed = sockets.reduce((n, s) => n + s.missedEchoes, 0);
  const results = [
    [`all ${SOCKETS} sockets open for ${MINUTES} min`, openNow() === SOCKETS && errors.length === 0],
    ["every ping echoed", missed === 0],
  ];
  if (maxMemory === null || limit === 0) {
    log("no kubectl top (metrics-server): realtime-load.sh checks the pods for restarts and OOMKilled instead");
  } else {
    results.push([`gateway memory ≤ its limit (max ${maxMemory} Mi of ${limit} Mi)`, maxMemory <= limit]);
  }
  return results;
}

async function restart() {
  await openAll();
  await sleep(5_000);
  log("kubectl rollout restart deploy/gateway");
  await kubectlAsync("rollout", "restart", "deploy/gateway");
  await kubectlAsync("rollout", "status", "deploy/gateway", "--timeout=300s");
  log("rollout done; waiting for every socket to be open again");
  const until = Date.now() + 2 * RECONNECT_LIMIT_MS;
  while (Date.now() < until && openNow() < SOCKETS) await sleep(1_000);
  await sleep(5_000); // a socket that landed on an old pod in its last seconds is closed once more
  while (Date.now() < until && openNow() < SOCKETS) await sleep(1_000);

  const closes = sockets.flatMap((s) => s.closes);
  const not1001 = closes.filter((c) => c.code !== 1001);
  const never = sockets.filter((s) => s.closes.length === 0);
  const slow = sockets.flatMap((s) => s.reconnects).filter((ms) => ms > RECONNECT_LIMIT_MS);
  const worst = Math.max(0, ...sockets.flatMap((s) => s.reconnects));
  const codes = [...new Set(not1001.map((c) => c.code))].join(", ");
  log(`${closes.length} closes on ${SOCKETS} sockets; slowest reconnect ${(worst / 1000).toFixed(1)} s`);
  return [
    [`all ${SOCKETS} sockets opened`, errors.length === 0],
    ["every socket was closed by the restart", never.length === 0],
    [`every close was 1001 (going away)${not1001.length ? `: also ${codes}` : ""}`, not1001.length === 0],
    [`every socket open again within 30 s (slowest ${(worst / 1000).toFixed(1)} s)`, slow.length === 0],
    [`all ${SOCKETS} open at the end`, openNow() === SOCKETS],
  ];
}

log(`${mode}: ${SOCKETS} sockets to ${URL_}`);
const results = await (mode === "restart" ? restart() : idle());
sockets.forEach((s) => s.stop());
for (const error of errors.slice(0, 10)) log(`  ${error}`);
let failed = 0;
for (const [name, ok] of results) {
  console.log(`${ok ? "✅" : "❌"} ${name}`);
  if (!ok) failed++;
}
await sleep(500);
process.exit(failed === 0 ? 0 : 1);
