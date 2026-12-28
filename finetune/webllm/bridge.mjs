// An OpenAI-compatible server (as llama-server for the evaluation) whose model runs in a headless Chrome with WebLLM
// (page.js), or with Transformers.js (tjs.js, BRIDGE_ENGINE=transformersjs): the evaluation of motis-mcp-app runs
// unchanged on the model of the browser.
//
//   node bridge.mjs PORT [MODEL]
//
// Transformers.js: WEBLLM_BASE, the Hugging Face repository of the ONNX model; WEBLLM_DTYPE, its weights (default
// q4f16); MODEL, a fine-tuning of it in the same layout (onnx_patch.py), its directory served here; WEBLLM_TEMPLATE as
// below. WebLLM:
// WEBLLM_BASE: a model of WebLLM (default gemma-4-E2B-it-q4f16_1-MLC: its model library, its weights without MODEL).
// MODEL (or WEBLLM_MODEL): an MLC package of the same architecture (mlc_patch.py): its URL, or its directory, served
// here. WEBLLM_TEMPLATE: the Hugging Face repository (repo@revision) of the chat template, default the one of the base.
// WEBLLM_CACHE=0: no cache of the prompt prefix.
//
// GET /health: 200 once the model is loaded. POST /v1/chat/completions: stream or not; the requests one at a time.
// The browser profile (the model in its cache) in WEBLLM_PROFILE (default ~/motis-finetune/chrome-profile).
// Needs a Chromium for Playwright (npx playwright install chromium) and a GPU for WebGPU.
import { createServer } from "node:http";
import { createReadStream, existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { createRequire, stripTypeScriptTypes } from "node:module";
import { dirname, join, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";

const here = dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
const port = Number(process.argv[2] ?? 8181);
const model = process.argv[3] || process.env.WEBLLM_MODEL || "";
const tjs = process.env.BRIDGE_ENGINE === "transformersjs";
// a model on disk: served at /local (WebLLM and Transformers.js read <model>/resolve/main/<file>)
const localDir = model && !/^https?:/.test(model) ? model : undefined;
const marker = tjs ? "config.json" : "mlc-chat-config.json";
if (localDir && !existsSync(join(localDir, marker))) throw new Error(`no ${marker} in ${localDir}`);
// its files by URL, listed once: a request reads one of them, never a path of its own
const localFiles = new Map((localDir ? readdirSync(localDir, { recursive: true, withFileTypes: true }) : [])
  .filter((entry) => !entry.isDirectory())
  .map((entry) => join(entry.parentPath, entry.name))
  .map((path) => [`/local/resolve/main/${relative(localDir, path)}`, path]));
const modelUrl = localDir ? `http://127.0.0.1:${port}/local` : model;
const query = new URLSearchParams({
  ...(process.env.WEBLLM_BASE ? { base: process.env.WEBLLM_BASE } : {}),
  ...(modelUrl ? { model: modelUrl } : {}),
  ...(process.env.WEBLLM_TEMPLATE ? { template: process.env.WEBLLM_TEMPLATE } : {}),
  ...(process.env.WEBLLM_CACHE === "0" ? { cache: "0" } : {}),
  ...(process.env.WEBLLM_DTYPE ? { dtype: process.env.WEBLLM_DTYPE } : {}),
});
// a module of the application, its types erased: at the URL its import has from a page (../../web/... at the root)
const appModule = (path) => [`/${path}`, ["text/javascript", stripTypeScriptTypes(readFileSync(join(here, "../..", path), "utf8"))]];
const script = tjs ? "tjs.js" : "page.js";
const files = {
  "/index.html": ["text/html", `<!DOCTYPE html><html><head><meta charset="utf-8"><title>bridge</title></head><body><script type="module" src="${script}"></script></body></html>`],
  "/page.js": ["text/javascript", readFileSync(join(here, "page.js"))],
  "/tjs.js": ["text/javascript", readFileSync(join(here, "tjs.js"))],
  "/chat.js": ["text/javascript", readFileSync(join(here, "chat.js"))],
  // the bundle with ONNX Runtime Web in it (its wasm from the CDN of jsDelivr)
  "/transformers.js": ["text/javascript", readFileSync(join(dirname(require.resolve("@huggingface/transformers")), "transformers.js"))],
  "/toolcalls.js": ["text/javascript", readFileSync(join(here, "toolcalls.js"))],
  ...Object.fromEntries(["web/src/browserModel/toolCalls.ts", "web/src/browserModel/loops.ts"].map(appModule)),
  "/web-llm.js": ["text/javascript", readFileSync(join(dirname(require.resolve("@mlc-ai/web-llm")), "index.js"))],
  "/jinja.js": ["text/javascript", readFileSync(join(dirname(require.resolve("@huggingface/jinja")), "index.js"))],
};

const context = await chromium.launchPersistentContext(process.env.WEBLLM_PROFILE ?? join(homedir(), "motis-finetune", "chrome-profile"), {
  headless: true,
  // chromium: the new headless mode, with the GPU (WEBLLM_CHANNEL, WEBLLM_ARGS: another browser, more flags)
  channel: process.env.WEBLLM_CHANNEL ?? "chromium",
  args: ["--enable-unsafe-webgpu", "--enable-gpu", "--ignore-gpu-blocklist", ...(process.env.WEBLLM_ARGS?.split(" ") ?? [])],
});
const page = await context.newPage();
let lastStatus = "";
page.on("console", (m) => {
  const text = m.text();
  // the progress of the download, once in a while
  if (text.startsWith("[status]") && text.slice(0, 30) === lastStatus.slice(0, 30) && !/ready|failed/.test(text)) return;
  lastStatus = text;
  console.log(`[page] ${text.slice(0, 300)}`);
});
page.on("pageerror", (e) => console.log(`[page error] ${e.message}`));

let queue = Promise.resolve();
const complete = (request) => {
  const run = queue.then(() => page.evaluate((r) => window.complete(r), request));
  queue = run.catch(() => {});
  return run;
};

const sendJson = (res, status, body) => {
  res.writeHead(status, { "Content-Type": "application/json" });
  res.end(JSON.stringify(body));
};

async function health(res) {
  const state = await page.evaluate(() => ({ ready: window.ready === true, failed: window.failed })).catch(() => ({}));
  sendJson(res, state.ready ? 200 : 503, state);
}

/** The JSON body of a request. */
async function readJson(req) {
  req.setEncoding("utf8"); // a character split between two chunks kept
  let body = "";
  for await (const chunk of req) body += chunk;
  return JSON.parse(body);
}

function logCompletion({ usage: u, seconds, finish, output }) {
  const times = `${seconds.toFixed(1)}s (prefill ${u.prefill_seconds.toFixed(1)}s, decode ${u.decode_seconds.toFixed(1)}s)`;
  console.log(`[completion] ${u.prompt_tokens} (${u.cached_tokens} cached) + ${u.completion_tokens} tokens, ${times}, ${finish}: ${JSON.stringify(output.slice(0, 160))}`);
}

/** The [reply] of the page as an OpenAI chat completion, streamed (in one chunk) or not. */
function sendCompletion(res, request, reply) {
  const calls = reply.toolCalls.length > 0;
  const finish = calls ? "tool_calls" : reply.finish;
  const base = { id: tjs ? "transformersjs" : "webllm", created: Math.floor(Date.now() / 1000), model: request.model };
  if (!request.stream) {
    const message = { role: "assistant", content: reply.text || null, ...(calls ? { tool_calls: reply.toolCalls } : {}) };
    sendJson(res, 200, { ...base, object: "chat.completion", usage: reply.usage, choices: [{ index: 0, message, finish_reason: finish }] });
    return;
  }
  res.writeHead(200, { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" });
  const send = (choice) => {
    const chunk = JSON.stringify({ ...base, object: "chat.completion.chunk", choices: [choice] });
    res.write(`data: ${chunk}\n\n`);
  };
  const toolCalls = reply.toolCalls.map((c, index) => ({ index, ...c }));
  send({ index: 0, delta: { role: "assistant", content: reply.text, ...(calls ? { tool_calls: toolCalls } : {}) }, finish_reason: null });
  send({ index: 0, delta: {}, finish_reason: finish });
  res.end("data: [DONE]\n\n");
}

async function chatCompletion(req, res) {
  let request;
  try {
    request = await readJson(req);
  } catch (e) { // not JSON, or the client gone: this request only, not the server
    console.log(`[bad request] ${e.message}`);
    sendJson(res, 400, { error: { code: 400, message: e.message } });
    return;
  }
  try {
    const reply = await complete(request);
    logCompletion(reply);
    sendCompletion(res, request, reply);
  } catch (e) {
    console.log(`[error] ${e.message}`);
    if (res.headersSent) res.end();
    else sendJson(res, 500, { error: { code: 500, message: e.message } });
  }
}

/** A file of the pages, or of the model on disk; false: none at [path]. */
function sendFile(res, path) {
  const local = localFiles.get(path);
  if (local) {
    res.writeHead(200, { "Content-Length": statSync(local).size, "Cache-Control": "no-store" });
    createReadStream(local).pipe(res);
    return true;
  }
  if (!files[path]) return false;
  res.writeHead(200, { "Content-Type": files[path][0] });
  res.end(files[path][1]);
  return true;
}

const server = createServer(async (req, res) => {
  const { pathname } = new URL(req.url, "http://localhost");
  if (req.method === "POST" && pathname === "/v1/chat/completions") return chatCompletion(req, res);
  if (req.method === "GET" && pathname === "/health") return health(res);
  if (req.method === "GET" && sendFile(res, pathname)) return;
  res.writeHead(404);
  res.end();
});
server.listen(port, "127.0.0.1", () => {
  const local = localDir ? `, ${localDir} at /local` : "";
  console.log(`[bridge] http://127.0.0.1:${port}, ${tjs ? "Transformers.js" : "WebLLM"}, ${query}${local}`);
});
await page.goto(`http://127.0.0.1:${port}/index.html?${query}`);

const stop = async () => { server.close(); await context.close(); process.exit(0); };
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
