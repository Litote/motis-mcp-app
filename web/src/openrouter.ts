/**
 * OpenRouter, called from the browser (CORS allowed): the user brings their own key, through the OAuth PKCE flow or
 * pasted. The key is kept in sessionStorage (cleared with the tab), never sent elsewhere than openrouter.ai.
 */
import { DEFAULT_TITLE, instanceTitle } from "./config";
import { t } from "./i18n";
import { rankModels } from "./modelScores";

const API = "https://openrouter.ai/api/v1";
const KEY_STORAGE = "openrouter-key";
const VERIFIER_STORAGE = "openrouter-pkce-verifier";
const MODEL_STORAGE = "openrouter-model";

/** Fallback models accepted by OpenRouter besides the requested one: its `models` array holds 3 models at most. */
const MAX_FALLBACKS = 2;

/**
 * Free models reliable in the evaluation (modelScores.ts), best first, that are still free in [models]: not any free
 * model (some are small, or for code).
 */
export function reliableFreeModels(models: readonly Model[]): string[] {
  const free = new Set(models.filter((m) => m.free).map((m) => m.id));
  return rankModels()
    .map((s) => s.model)
    .filter((id) => free.has(id));
}

/**
 * Free model recommended, selected unless the user chose another one: the best of the evaluation still free in
 * [models], or the best of the evaluation while [models] is unknown (not loaded yet, or none of them listed).
 */
export function recommendedModel(models: readonly Model[]): string {
  return reliableFreeModels(models)[0] ?? rankModels()[0]?.model ?? "openrouter/free";
}

/** Fallbacks of the free model [selected] (rate limited provider…): the next [reliableFreeModels], none for a paid model. */
export function freeFallbackModels(selected: string, models: readonly Model[]): string[] {
  if (!selected.endsWith(":free")) return [];
  return reliableFreeModels(models)
    .filter((id) => id !== selected)
    .slice(0, MAX_FALLBACKS);
}

// ─── Key ──────────────────────────────────────────────────────────────────────

export function getKey(): string | null {
  return sessionStorage.getItem(KEY_STORAGE);
}

/** Format of the OpenRouter API keys. */
const KEY_FORMAT = /^sk-or-[\w-]+$/;

/** Stores [key], after checking it is an OpenRouter key. */
export function setKey(key: string): void {
  const trimmed = key.trim();
  if (!KEY_FORMAT.test(trimmed)) throw new Error(t("error.notAKey"));
  sessionStorage.setItem(KEY_STORAGE, trimmed);
}

export function forgetKey(): void {
  sessionStorage.removeItem(KEY_STORAGE);
}

// ─── OAuth PKCE ───────────────────────────────────────────────────────────────

function base64Url(bytes: Uint8Array): string {
  // "=" is only the padding of base64
  return btoa(String.fromCodePoint(...bytes))
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replaceAll("=", "");
}

/** Redirects to OpenRouter, which comes back to this page with `?code=`. */
export async function startLogin(): Promise<void> {
  const verifier = base64Url(crypto.getRandomValues(new Uint8Array(32)));
  const challenge = base64Url(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier))));
  sessionStorage.setItem(VERIFIER_STORAGE, verifier);
  const callback = window.location.origin + window.location.pathname;
  const url = new URL("https://openrouter.ai/auth");
  url.searchParams.set("callback_url", callback);
  url.searchParams.set("code_challenge", challenge);
  url.searchParams.set("code_challenge_method", "S256");
  url.searchParams.set("key_label", await instanceTitle());
  window.location.assign(url.href);
}

/** Back from OpenRouter: exchanges the `code` of the URL for a key. Returns false when the URL has no code. */
export async function completeLogin(): Promise<boolean> {
  const params = new URLSearchParams(window.location.search);
  const code = params.get("code");
  if (!code) return false;
  const verifier = sessionStorage.getItem(VERIFIER_STORAGE);
  sessionStorage.removeItem(VERIFIER_STORAGE);
  window.history.replaceState(null, "", window.location.pathname);
  if (!verifier) throw new Error(t("error.loginExpired"));
  const response = await fetch(`${API}/auth/keys`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code, code_verifier: verifier, code_challenge_method: "S256" }),
  });
  if (!response.ok) throw new Error(t("error.loginFailed", { status: response.status }));
  const { key } = (await response.json()) as { key: string };
  setKey(key);
  return true;
}

// ─── Models and quota ─────────────────────────────────────────────────────────

export interface Model {
  id: string;
  name: string;
  free: boolean;
  /** Release date, seconds since the epoch. */
  created: number;
}

interface ApiModel {
  id: string;
  name: string;
  created?: number;
  pricing?: { prompt?: string; completion?: string };
  supported_parameters?: string[];
}

/** Models able to call tools, free ones first. */
export async function listModels(): Promise<Model[]> {
  const response = await fetch(`${API}/models`);
  if (!response.ok) throw new Error(`OpenRouter models: HTTP ${response.status}`);
  const { data } = (await response.json()) as { data: ApiModel[] };
  return data
    .filter((m) => m.supported_parameters?.includes("tools"))
    .map((m) => ({
      id: m.id,
      name: m.name,
      free: m.id.endsWith(":free") || (Number(m.pricing?.prompt) === 0 && Number(m.pricing?.completion) === 0),
      created: m.created ?? 0,
    }))
    .sort((a, b) => Number(b.free) - Number(a.free) || a.name.localeCompare(b.name));
}

/** Providers whose paid models are proposed by default (the full list has hundreds of models). */
const MAJOR_PROVIDERS = new Set([
  "anthropic",
  "openai",
  "google",
  "mistralai",
  "deepseek",
  "qwen",
  "x-ai",
  "moonshotai",
  "z-ai",
  "meta-llama",
]);
/** Variants and specialized models, not for a chat with tools. */
const SPECIALIZED = /preview|audio|image|banana|codex|customtools|safeguard|vision|omni|devstral|\b(exp|code|build)\b|\(batch\)/i;
/** Models older than this, relative to the newest one, are left out (aliases excepted). */
const MAX_AGE_SECONDS = 548 * 24 * 3600;
/** Most recent models proposed per provider, besides its "latest" aliases. */
const MODELS_PER_PROVIDER = 5;

/**
 * Paid models proposed by default: the "latest" aliases (`~`) and the most recent general models of the major
 * providers. Variants (`:batch`, `:online`…), previews and specialized models are left out.
 */
export function recommendedPaidModels(models: Model[]): Model[] {
  const candidates = models.filter((m) => {
    const provider = m.id.split("/")[0].replace(/^~/, "");
    return !m.free && MAJOR_PROVIDERS.has(provider) && !m.id.includes(":") && !SPECIALIZED.test(`${m.id} ${m.name}`);
  });
  const aliases = candidates.filter((m) => m.id.startsWith("~"));
  const newest = Math.max(0, ...candidates.map((m) => m.created));
  const byProvider = new Map<string, Model[]>();
  for (const m of candidates.filter((m) => !m.id.startsWith("~") && m.created >= newest - MAX_AGE_SECONDS)) {
    const provider = m.id.split("/")[0];
    byProvider.set(provider, [...(byProvider.get(provider) ?? []), m]);
  }
  const recent = [...byProvider.values()].flatMap((list) => list.toSorted((a, b) => b.created - a.created).slice(0, MODELS_PER_PROVIDER));
  const byName = (a: Model, b: Model) => a.name.localeCompare(b.name);
  return [...aliases.sort(byName), ...recent.sort(byName)];
}

/** Model chosen by the user, or null: the [recommendedModel] then, which follows the evaluation. */
export function getSelectedModel(): string | null {
  return localStorage.getItem(MODEL_STORAGE);
}

/** Remembers the model chosen by the user, or forgets it with null: the [recommendedModel] then. */
export function setSelectedModel(model: string | null): void {
  if (model === null) localStorage.removeItem(MODEL_STORAGE);
  else localStorage.setItem(MODEL_STORAGE, model);
}

export interface FreeQuota {
  used: number;
  limit: number;
  remaining: number;
}

/** Daily requests to free models, or null when unknown. */
export async function getFreeQuota(key: string): Promise<FreeQuota | null> {
  const response = await fetch(`${API}/key`, { headers: { Authorization: `Bearer ${key}` } });
  if (!response.ok) return null;
  const { data } = (await response.json()) as { data?: { free_model_daily_requests?: FreeQuota } };
  return data?.free_model_daily_requests ?? null;
}

// ─── Chat completions (streaming) ─────────────────────────────────────────────

export interface ChatToolCall {
  id: string;
  type: "function";
  function: { name: string; arguments: string };
}

export type ChatMessage =
  | { role: "system" | "user"; content: string }
  | { role: "assistant"; content: string | null; tool_calls?: ChatToolCall[] }
  | { role: "tool"; tool_call_id: string; content: string };

export interface ChatTool {
  type: "function";
  function: { name: string; description?: string; parameters: unknown };
}

/** Error of OpenRouter, with a message for the user. */
export class OpenRouterError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

function errorMessage(status: number, detail: string): string {
  if (status === 401) return t("error.invalidKey");
  if (status === 402) return t("error.noCredits");
  if (status === 429) return t("error.rateLimited", { detail });
  return t("error.openRouter", { status, detail });
}

export interface ChatDelta {
  /** Text received so far. */
  text: string;
  /** Tool calls received so far (arguments possibly incomplete while streaming). */
  toolCalls: ChatToolCall[];
  /** Model that answers (a fallback one maybe), once known. */
  model?: string;
}

/** A chat completion request. */
export interface ChatRequest {
  model: string;
  /** Models tried by OpenRouter when [model] fails (rate limited provider…). */
  fallbackModels: string[];
  messages: ChatMessage[];
  /** Empty: no tool calls possible (not sent: some providers refuse an empty list). */
  tools: ChatTool[];
}

/** [title] as the value of a header, which fetch refuses beyond Latin-1 (e.g. a name in Cyrillic): the default one then. */
function headerTitle(title: string): string {
  return [title, DEFAULT_TITLE].find((value) => /^[\x20-\x7e\xa0-\xff]+$/.test(value)) ?? "MOTIS explorer";
}

/** Streams the chat completion of [request]; [onDelta] receives the cumulative text and tool calls. */
export async function streamChat(
  key: string,
  { model, fallbackModels, messages, tools }: ChatRequest,
  signal: AbortSignal,
  onDelta: (delta: ChatDelta) => void,
): Promise<ChatDelta> {
  const title = await instanceTitle();
  const response = await fetch(`${API}/chat/completions`, {
    method: "POST",
    signal,
    headers: {
      Authorization: `Bearer ${key}`,
      "Content-Type": "application/json",
      "HTTP-Referer": window.location.origin,
      "X-Title": headerTitle(title),
    },
    body: JSON.stringify({
      model,
      ...(fallbackModels.length ? { models: [model, ...fallbackModels] } : {}),
      messages,
      ...(tools.length ? { tools } : {}),
      // only the providers supporting every parameter (the tool calls): some others ignore them
      provider: { require_parameters: true },
      stream: true,
    }),
  });
  if (!response.ok || !response.body) {
    const detail = await response.text().catch(() => "");
    throw new OpenRouterError(response.status, errorMessage(response.status, extractError(detail)));
  }
  const state: ChatDelta = { text: "", toolCalls: [] };
  for await (const data of sseData(response.body)) {
    if (data === "[DONE]") break;
    const chunk = parseChunk(data);
    if (chunk.error) {
      throw new OpenRouterError(chunk.error.code ?? 500, errorMessage(chunk.error.code ?? 500, chunk.error.message ?? ""));
    }
    if (typeof chunk.model === "string" && chunk.model) state.model = chunk.model;
    applyDelta(state, chunk.choices?.[0]?.delta);
    onDelta(state);
  }
  return state;
}

/** A chunk of the stream: an unreadable one is an error of OpenRouter, not a SyntaxError shown as is. */
function parseChunk(data: string) {
  try {
    return JSON.parse(data);
  } catch {
    throw new OpenRouterError(502, errorMessage(502, `unreadable stream chunk: ${data.slice(0, 200)}`));
  }
}

function extractError(body: string): string {
  try {
    const json = JSON.parse(body);
    return json.error?.metadata?.raw ?? json.error?.message ?? body;
  } catch {
    return body.slice(0, 200);
  }
}

interface StreamDelta {
  content?: string | null;
  tool_calls?: { index: number; id?: string; function?: { name?: string; arguments?: string } }[];
}

/** Merges a streamed delta: text is appended, tool call fragments are merged by index. */
export function applyDelta(state: ChatDelta, delta: StreamDelta | undefined): void {
  if (!delta) return;
  if (delta.content) state.text += delta.content;
  for (const fragment of delta.tool_calls ?? []) {
    const call = (state.toolCalls[fragment.index] ??= {
      id: "",
      type: "function",
      function: { name: "", arguments: "" },
    });
    if (fragment.id) call.id = fragment.id;
    if (fragment.function?.name) call.function.name += fragment.function.name;
    if (fragment.function?.arguments) call.function.arguments += fragment.function.arguments;
  }
}

/**
 * `data:` payloads of a server-sent events stream (comments such as `: OPENROUTER PROCESSING` are skipped). The stream is
 * cancelled when its reading stops before its end (`[DONE]`, error): the connection is not left open.
 */
export async function* sseData(body: ReadableStream<Uint8Array>): AsyncGenerator<string> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) return;
      buffer += decoder.decode(value, { stream: true });
      let newline: number;
      while ((newline = buffer.indexOf("\n")) >= 0) {
        const line = buffer.slice(0, newline).trimEnd();
        buffer = buffer.slice(newline + 1);
        if (line.startsWith("data:")) yield line.slice(5).trim();
      }
    }
  } finally {
    await reader.cancel().catch(() => undefined);
  }
}
