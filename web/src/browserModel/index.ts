/**
 * The model in the browser, from the page: its worker (worker.ts) started on demand, its loading state for the views,
 * and its completions as those of OpenRouter (streamChat): the same agent runs either.
 */
import { useEffect, useState, useSyncExternalStore } from "react";
import type { ChatDelta, ChatMessage, ChatTool } from "../openrouter";
import { BROWSER_MODEL } from "./model";
import type { FromWorker, ToWorker } from "./protocol";
import { parseOutput, streamedText } from "./toolCalls";

export * from "./model";

/** The loading of the model: not started, downloading (bytes), ready or failed. */
export type BrowserModelState =
  | { status: "idle" }
  | { status: "loading"; loaded: number; total: number }
  | { status: "ready" }
  | { status: "error"; message: string };

/** Whether an error of the model comes from the GPU: not given to the browser, or lost (driver reset, memory). */
export function isGpuError(message: string): boolean {
  return /gpu|VK_ERROR/i.test(message);
}

let state: BrowserModelState = { status: "idle" };
const listeners = new Set<() => void>();
function setState(next: BrowserModelState) {
  state = next;
  listeners.forEach((listener) => listener());
}

/** The loading state of the model, for a view. */
export function useBrowserModelState(): BrowserModelState {
  return useSyncExternalStore(
    (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    () => state,
  );
}

interface Pending {
  onDelta(output: string): void;
  resolve(output: string): void;
  reject(error: Error): void;
}

let worker: Worker | undefined;
let nextId = 1;
const pending = new Map<number, Pending>();

function post(message: ToWorker) {
  worker!.postMessage(message);
}

/**
 * The worker unusable (its loading failed, it crashed, its GPU device was lost): the completions waiting for it
 * rejected, not left waiting forever; the next [loadBrowserModel] starts another one.
 */
function fail(message: string) {
  setState({ status: "error", message });
  const waiting = [...pending.values()];
  pending.clear();
  waiting.forEach((p) => p.reject(new Error(message)));
}

/** Starts the worker and the loading of the model (once). */
export function loadBrowserModel(): void {
  if (worker && state.status !== "error") return;
  worker?.terminate();
  worker = new Worker(new URL("./worker.ts", import.meta.url), { type: "module" });
  worker.onmessage = ({ data }: MessageEvent<FromWorker>) => {
    switch (data.type) {
      case "progress":
        if (state.status !== "ready") setState({ status: "loading", loaded: data.loaded, total: data.total });
        break;
      case "ready":
        setState({ status: "ready" });
        break;
      case "delta":
        pending.get(data.id)?.onDelta(data.output);
        break;
      case "done":
        pending.get(data.id)?.resolve(data.output);
        pending.delete(data.id);
        break;
      case "error":
        if (data.id === undefined) fail(data.message);
        else {
          pending.get(data.id)?.reject(new Error(data.message));
          pending.delete(data.id);
        }
        break;
    }
  };
  worker.onerror = (event) => fail(event.message || "worker error");
  setState({ status: "loading", loaded: 0, total: 0 });
  post({ type: "load" });
}

/** The state after the system prompt and the tools computed ahead of the first question (once per prompt). */
export function prepareBrowserModel(system: string, tools: ChatTool[]): void {
  loadBrowserModel();
  post({ type: "prepare", system, tools });
}

/** Most tokens of an answer (a few sentences, or tool calls). */
const MAX_TOKENS = 1024;

/** The completion of [messages] by the model in the browser, streamed as OpenRouter's ([streamChat]). */
export async function streamBrowserChat(
  { messages, tools }: { messages: ChatMessage[]; tools: ChatTool[] },
  signal: AbortSignal,
  onDelta: (delta: ChatDelta) => void,
): Promise<ChatDelta> {
  signal.throwIfAborted();
  loadBrowserModel();
  const id = nextId++;
  const output = await new Promise<string>((resolve, reject) => {
    // stopped by the user: at once for the page, even while the model loads or answers another question
    const abort = () => {
      pending.delete(id);
      post({ type: "abort", id });
      reject(signal.reason);
    };
    signal.addEventListener("abort", abort, { once: true });
    const done = () => signal.removeEventListener("abort", abort);
    pending.set(id, {
      onDelta: (text) => onDelta({ text: streamedText(text), toolCalls: [], model: BROWSER_MODEL }),
      resolve: (text) => {
        done();
        resolve(text);
      },
      reject: (error) => {
        done();
        reject(error);
      },
    });
    post({ type: "complete", id, messages, tools, maxTokens: MAX_TOKENS });
  });
  // stopped by the user just after the end of the generation: its output not an answer
  signal.throwIfAborted();
  const { text, toolCalls } = parseOutput(output);
  const result = { text, toolCalls, model: BROWSER_MODEL };
  onDelta(result);
  return result;
}

interface GpuAdapter {
  features: ReadonlySet<string>;
  info?: { architecture?: string };
}
type GpuNavigator = Navigator & { gpu?: { requestAdapter(): Promise<GpuAdapter | null> } };

/** Whether the browser runs the model, else why: no GPU given by the browser (WebGPU), or a GPU that cannot run it. */
export type BrowserModelSupport = "supported" | "no-webgpu" | "unsuitable-gpu";

/**
 * GPUs (architectures of WebGPU) with all the model needs but computing it wrong: on an Adreno 643 (Fairphone 5,
 * Chrome 159, December 2026), its answers are random characters, not the same twice, or the GPU device is lost.
 */
const WRONG_GPUS: ReadonlySet<string> = new Set(["adreno-6xx"]);

let support: Promise<BrowserModelSupport> | undefined;

/** WebGPU with 16-bit floats in the shaders (the weights of the model are q4f16), on a GPU not known as wrong. */
export function browserModelSupport(): Promise<BrowserModelSupport> {
  support ??= (async () => {
    try {
      const adapter = await (navigator as GpuNavigator).gpu?.requestAdapter();
      if (!adapter) return "no-webgpu";
      const suitable = adapter.features.has("shader-f16") && !WRONG_GPUS.has(adapter.info?.architecture ?? "");
      return suitable ? "supported" : "unsuitable-gpu";
    } catch {
      return "no-webgpu";
    }
  })();
  return support;
}

/** Whether the browser runs the model. */
export async function browserModelSupported(): Promise<boolean> {
  return (await browserModelSupport()) === "supported";
}

/** Whether the model in the browser can answer now: the browser runs it, and its loading has not failed. */
export async function browserModelUsable(): Promise<boolean> {
  return state.status !== "error" && (await browserModelSupported());
}

/** Whether the user chose the model in the browser without an OpenRouter account (kept across visits). */
const BROWSER_ONLY_KEY = "motis.browserOnly";

export function isBrowserOnly(): boolean {
  return localStorage.getItem(BROWSER_ONLY_KEY) === "1";
}

export function chooseBrowserOnly(): void {
  localStorage.setItem(BROWSER_ONLY_KEY, "1");
}

export function leaveBrowserOnly(): void {
  localStorage.removeItem(BROWSER_ONLY_KEY);
}

/** Whether OpenRouter answers when the model in the browser cannot (an option of the user, kept across visits). */
const OPENROUTER_FALLBACK_KEY = "motis.browserFallback";

export function isOpenRouterFallback(): boolean {
  return localStorage.getItem(OPENROUTER_FALLBACK_KEY) === "1";
}

export function setOpenRouterFallback(enabled: boolean): void {
  localStorage.setItem(OPENROUTER_FALLBACK_KEY, enabled ? "1" : "0");
}

/** Whether the browser runs the model, for a view: undefined until known. */
export function useBrowserModelSupport(): BrowserModelSupport | undefined {
  const [known, setKnown] = useState<BrowserModelSupport>();
  useEffect(() => {
    void browserModelSupport().then(setKnown);
  }, []);
  return known;
}
