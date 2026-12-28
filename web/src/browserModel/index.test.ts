// @vitest-environment jsdom
import { act, renderHook } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { FromWorker, ToWorker } from "./protocol";

/** The worker of the model, played by the test: the messages it is sent, the answers it gives. */
class FakeWorker {
  static last: FakeWorker;
  readonly sent: ToWorker[] = [];
  onmessage: ((event: MessageEvent<FromWorker>) => void) | null = null;
  onerror: ((event: ErrorEvent) => void) | null = null;
  terminated = false;
  constructor() {
    FakeWorker.last = this;
  }
  postMessage(message: ToWorker) {
    this.sent.push(message);
  }
  terminate() {
    this.terminated = true;
  }
  answer(message: FromWorker) {
    this.onmessage?.({ data: message } as MessageEvent<FromWorker>);
  }
}

vi.stubGlobal("Worker", FakeWorker);

/** A fresh module: its worker and its state not shared between the tests. */
async function browserModel() {
  vi.resetModules();
  return import("./index");
}

afterEach(() => localStorage.clear());

describe("browserModel", () => {
  it("loads the model once, its progress and its readiness given to the views", async () => {
    const { loadBrowserModel, useBrowserModelState } = await browserModel();
    const { result } = renderHook(() => useBrowserModelState());
    expect(result.current).toEqual({ status: "idle" });
    act(() => loadBrowserModel());
    act(() => loadBrowserModel());
    const worker = FakeWorker.last;
    expect(worker.sent).toEqual([{ type: "load" }]);
    act(() => worker.answer({ type: "progress", loaded: 50, total: 200 }));
    expect(result.current).toEqual({ status: "loading", loaded: 50, total: 200 });
    act(() => worker.answer({ type: "ready" }));
    expect(result.current).toEqual({ status: "ready" });
    act(() => worker.answer({ type: "progress", loaded: 200, total: 200 }));
    expect(result.current).toEqual({ status: "ready" });
  });

  it("starts a new worker after a failed loading", async () => {
    const { loadBrowserModel, useBrowserModelState } = await browserModel();
    const { result } = renderHook(() => useBrowserModelState());
    act(() => loadBrowserModel());
    const first = FakeWorker.last;
    act(() => first.answer({ type: "error", message: "no WebGPU adapter" }));
    expect(result.current).toEqual({ status: "error", message: "no WebGPU adapter" });
    act(() => loadBrowserModel());
    expect(first.terminated).toBe(true);
    expect(FakeWorker.last).not.toBe(first);
    act(() => FakeWorker.last.onerror?.({ message: "" } as ErrorEvent));
    expect(result.current).toEqual({ status: "error", message: "worker error" });
  });

  it("prepares the prompt prefix", async () => {
    const { prepareBrowserModel } = await browserModel();
    prepareBrowserModel("Be brief.", []);
    expect(FakeWorker.last.sent).toEqual([{ type: "load" }, { type: "prepare", system: "Be brief.", tools: [] }]);
  });

  it("streams a completion: the text up to the tool calls, then the calls", async () => {
    const { streamBrowserChat, BROWSER_MODEL } = await browserModel();
    const deltas: unknown[] = [];
    const completion = streamBrowserChat({ messages: [{ role: "user", content: "Next tram?" }], tools: [] }, new AbortController().signal, (d) =>
      deltas.push(structuredClone(d)),
    );
    const worker = FakeWorker.last;
    const request = worker.sent.find((m) => m.type === "complete")!;
    expect(request).toMatchObject({ messages: [{ role: "user", content: "Next tram?" }], maxTokens: 1024 });
    const id = (request as { id: number }).id;
    worker.answer({ type: "delta", id, output: "I look.<|tool_call_start|>[depar" });
    worker.answer({ type: "done", id, output: "I look.<|tool_call_start|>[departures(stop='Lyon')]<|tool_call_end|>" });
    const result = await completion;
    expect(deltas[0]).toEqual({ text: "I look.", toolCalls: [], model: BROWSER_MODEL });
    expect(result.text).toBe("I look.");
    expect(result.toolCalls.map((c) => [c.function.name, c.function.arguments])).toEqual([["departures", '{"stop":"Lyon"}']]);
  });

  it("interrupts the generation when stopped by the user, and rejects the errors of the worker", async () => {
    const { streamBrowserChat } = await browserModel();
    const controller = new AbortController();
    const stopped = streamBrowserChat({ messages: [], tools: [] }, controller.signal, () => {});
    const worker = FakeWorker.last;
    const id = (worker.sent.find((m) => m.type === "complete") as { id: number }).id;
    controller.abort();
    expect(worker.sent.at(-1)).toEqual({ type: "abort", id });
    // at once: the worker may still be loading the model, its answer then ignored
    await expect(stopped).rejects.toThrow();
    worker.answer({ type: "done", id, output: "partial" });

    const failed = streamBrowserChat({ messages: [], tools: [] }, new AbortController().signal, () => {});
    const next = (worker.sent.at(-1) as { id: number }).id;
    worker.answer({ type: "error", id: next, message: "out of memory" });
    await expect(failed).rejects.toThrow("out of memory");
    await expect(streamBrowserChat({ messages: [], tools: [] }, controller.signal, () => {})).rejects.toThrow();
  });

  it("supported with WebGPU, 16-bit floats in the shaders, and a GPU not known as wrong", async () => {
    const gpu = (features: string[] | null, architecture = "rdna-3") => ({
      requestAdapter: async () => (features ? { features: new Set(features), info: { architecture } } : null),
    });
    for (const [value, expected] of [
      [gpu(["shader-f16"]), "supported"],
      [gpu(["shader-f16"], "adreno-7xx"), "supported"],
      [gpu(["shader-f16"], "adreno-6xx"), "unsuitable-gpu"],
      [gpu([]), "unsuitable-gpu"],
      [gpu(null), "no-webgpu"],
      [{ requestAdapter: () => Promise.reject(new Error("blocked")) }, "no-webgpu"],
      [undefined, "no-webgpu"],
    ] as const) {
      vi.stubGlobal("navigator", { ...navigator, gpu: value });
      const { browserModelSupport, browserModelSupported } = await browserModel();
      expect(await browserModelSupport()).toBe(expected);
      expect(await browserModelSupported()).toBe(expected === "supported");
    }
    vi.unstubAllGlobals();
    vi.stubGlobal("Worker", FakeWorker);
  });

  it("remembers the choice of the model in the browser without an account", async () => {
    const { chooseBrowserOnly, isBrowserOnly, leaveBrowserOnly, isBrowserModel, BROWSER_MODEL } = await browserModel();
    expect(isBrowserOnly()).toBe(false);
    chooseBrowserOnly();
    expect(isBrowserOnly()).toBe(true);
    leaveBrowserOnly();
    expect(isBrowserOnly()).toBe(false);
    expect(isBrowserModel(BROWSER_MODEL)).toBe(true);
    expect(isBrowserModel("openai/gpt-5")).toBe(false);
  });

  it("rejects the completions waiting for a worker that crashed or lost its GPU, then starts another one", async () => {
    const { streamBrowserChat, useBrowserModelState, loadBrowserModel } = await browserModel();
    const { result } = renderHook(() => useBrowserModelState());
    const ask = () => streamBrowserChat({ messages: [{ role: "user", content: "Next tram?" }], tools: [] }, new AbortController().signal, () => {});
    const crashed = ask();
    act(() => FakeWorker.last.onerror?.({ message: "out of memory" } as ErrorEvent));
    await expect(crashed).rejects.toThrow("out of memory");
    expect(result.current).toEqual({ status: "error", message: "out of memory" });

    const lost = ask();
    const second = FakeWorker.last;
    act(() => second.answer({ type: "error", message: "GPU device lost: destroyed" }));
    await expect(lost).rejects.toThrow("GPU device lost: destroyed");
    act(() => loadBrowserModel());
    expect(second.terminated).toBe(true);
  });

  it("is usable where the browser runs it and its loading has not failed", async () => {
    vi.stubGlobal("navigator", { gpu: { requestAdapter: async () => ({ features: new Set(["shader-f16"]) }) } });
    const { browserModelUsable, loadBrowserModel } = await browserModel();
    expect(await browserModelUsable()).toBe(true);
    act(() => loadBrowserModel());
    act(() => FakeWorker.last.answer({ type: "error", message: "HTTP 404" }));
    expect(await browserModelUsable()).toBe(false);
    vi.unstubAllGlobals();
    vi.stubGlobal("Worker", FakeWorker);
  });

  it("keeps the choice of OpenRouter as its fallback", async () => {
    const { isOpenRouterFallback, setOpenRouterFallback } = await browserModel();
    expect(isOpenRouterFallback()).toBe(false);
    setOpenRouterFallback(true);
    expect(isOpenRouterFallback()).toBe(true);
    setOpenRouterFallback(false);
    expect(isOpenRouterFallback()).toBe(false);
  });

  it("tells the errors of the GPU from the others", async () => {
    const { isGpuError } = await browserModel();
    expect(isGpuError("GPU device lost: vkQueueSubmit failed with VK_ERROR_DEVICE_LOST")).toBe(true);
    expect(isGpuError("no available backend found. ERR: [webgpu] Error: Failed to get GPU adapter.")).toBe(true);
    expect(isGpuError("tokenizer.json: HTTP 503")).toBe(false);
  });
});
