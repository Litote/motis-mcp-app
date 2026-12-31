import { afterEach, describe, expect, it, vi } from "vitest";
import type { ChatModelRunOptions, ChatModelRunResult, ThreadMessage } from "@assistant-ui/react";
import type { ChatDelta } from "./openrouter";

const mcp = vi.hoisted(() => ({
  connectMcp: vi.fn(),
  callTool: vi.fn(),
}));
const openrouter = vi.hoisted(() => ({ streamChat: vi.fn() }));
const browserModel = vi.hoisted(() => ({ streamBrowserChat: vi.fn(), browserModelUsable: vi.fn(), browserModelSupported: vi.fn(async () => true) }));

vi.mock("./mcp", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./mcp")>()),
  connectMcp: mcp.connectMcp,
  callTool: mcp.callTool,
}));
vi.mock("./openrouter", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./openrouter")>()),
  streamChat: openrouter.streamChat,
}));

vi.mock("./browserModel", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./browserModel")>()),
  streamBrowserChat: browserModel.streamBrowserChat,
  browserModelUsable: browserModel.browserModelUsable,
  browserModelSupported: browserModel.browserModelSupported,
}));

const { createAgent } = await import("./agent");
const { BROWSER_MODEL } = await import("./browserModel");

const server = {
  instructions: "MOTIS server.",
  tools: new Map([["departures", { name: "departures", description: "Departures", inputSchema: { type: "object" } }]]),
  resources: new Map(),
};

const userMessage = { role: "user", content: [{ type: "text", text: "Next train?" }] } as unknown as ThreadMessage;

/** streamChat answering [delta] after streaming it. */
function answer(delta: ChatDelta) {
  return async (...args: unknown[]) => {
    const onDelta = args[3] as (delta: ChatDelta) => void;
    onDelta({ text: delta.text, toolCalls: [] });
    onDelta(delta);
    return delta;
  };
}

async function run(settings: Parameters<typeof createAgent>[0]): Promise<ChatModelRunResult[]> {
  const options = { messages: [userMessage], abortSignal: new AbortController().signal } as unknown as ChatModelRunOptions;
  const results: ChatModelRunResult[] = [];
  for await (const result of createAgent(settings).run(options) as AsyncGenerator<ChatModelRunResult>) results.push(result);
  return results;
}

const settings = (onRunEnd = vi.fn()) => ({
  key: () => "sk-or-v1-key",
  model: () => "model",
  fallbackModels: () => ["fallback"],
  onRunEnd,
});

afterEach(() => vi.resetAllMocks());

describe("createAgent", () => {
  it("gives the tool calls without id one unique in the thread, the same while streaming and once complete", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: "12:04" }] });
    const withoutId = { text: "", toolCalls: [{ id: "", type: "function" as const, function: { name: "departures", arguments: "{}" } }] };
    const toolCallIds = async () => {
      openrouter.streamChat.mockImplementationOnce(answer(withoutId)).mockImplementationOnce(answer({ text: "At 12:04.", toolCalls: [] }));
      const results = await run(settings());
      const ids = results.flatMap((result) => result.content!.flatMap((part) => (part.type === "tool-call" ? [part.toolCallId] : [])));
      // the tool result given back to the model has the id of its call
      const messages = openrouter.streamChat.mock.calls.at(-1)![1].messages;
      expect(messages.at(-1)).toMatchObject({ role: "tool", tool_call_id: ids[0] });
      return new Set(ids);
    };

    const first = await toolCallIds();
    const second = await toolCallIds();

    expect(first.size).toBe(1);
    expect(second.size).toBe(1);
    // not call-0-0 for the first call of every user message: the views keep their context by tool call id
    expect([...first][0]).not.toBe([...second][0]);
  });

  it("stops after the tool calls when the user stops the run", async () => {
    const controller = new AbortController();
    mcp.connectMcp.mockResolvedValue(server);
    mcp.callTool.mockImplementation(async () => {
      controller.abort();
      return { content: [{ type: "text", text: "cancelled" }], isError: true };
    });
    openrouter.streamChat.mockImplementationOnce(
      answer({ text: "", toolCalls: [{ id: "c1", type: "function", function: { name: "departures", arguments: "{}" } }] }),
    );
    const onRunEnd = vi.fn();
    const options = { messages: [userMessage], abortSignal: controller.signal } as unknown as ChatModelRunOptions;
    const results: ChatModelRunResult[] = [];

    await expect(async () => {
      for await (const result of createAgent(settings(onRunEnd)).run(options) as AsyncGenerator<ChatModelRunResult>) results.push(result);
    }).rejects.toThrow();

    expect(mcp.callTool).toHaveBeenCalledWith(server, "departures", {}, controller.signal);
    expect(openrouter.streamChat).toHaveBeenCalledTimes(1);
    // the tool call is shown with its result before stopping
    expect(results.at(-1)!.content).toEqual([expect.objectContaining({ type: "tool-call", toolCallId: "c1", isError: true })]);
    expect(onRunEnd).toHaveBeenCalled();
  });

  it("calls the tools asked by the model, then streams its answer", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: "12:04 TER" }] });
    openrouter.streamChat
      .mockImplementationOnce(
        answer({
          text: "Checking.",
          toolCalls: [{ id: "", type: "function", function: { name: "departures", arguments: '{"stop":"Lyon"}' } }],
          model: "model",
        }),
      )
      .mockImplementationOnce(answer({ text: "Next train at 12:04.", toolCalls: [], model: "fallback" }));
    const onRunEnd = vi.fn();

    const results = await run(settings(onRunEnd));

    expect(mcp.callTool).toHaveBeenCalledWith(server, "departures", { stop: "Lyon" }, expect.any(AbortSignal));
    const last = results.at(-1)!;
    expect(last.status).toEqual({ type: "complete", reason: "stop" });
    // the models that answered, each once
    expect(last.metadata).toEqual({ custom: { models: ["model", "fallback"], fallbackFrom: "model" } });
    expect(last.content).toEqual([
      { type: "text", text: "Checking." },
      expect.objectContaining({ type: "tool-call", toolCallId: expect.stringMatching(/^call-/), toolName: "departures", isError: false }),
      { type: "text", text: "Next train at 12:04." },
    ]);
    // the second model call gets the tool result
    const chat = openrouter.streamChat.mock.calls[1][1].messages;
    const toolCallId = (last.content![1] as { toolCallId: string }).toolCallId;
    expect(chat.at(-1)).toEqual({ role: "tool", tool_call_id: toolCallId, content: "12:04 TER" });
    expect(chat[0].content).toContain("MOTIS server.");
    expect(openrouter.streamChat.mock.calls[0][1]).toMatchObject({ model: "model", fallbackModels: ["fallback"] });
    expect(onRunEnd).toHaveBeenCalledOnce();
  });

  it("stops after too many steps", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: "x".repeat(20_000) }] });
    openrouter.streamChat.mockImplementation(
      answer({ text: "", toolCalls: [{ id: "c", type: "function", function: { name: "departures", arguments: "" } }] }),
    );

    const results = await run(settings());

    expect(openrouter.streamChat).toHaveBeenCalledTimes(6);
    // the last call is made without tools nor tool messages; tool calls asked for anyway are neither shown nor run
    expect(mcp.callTool).toHaveBeenCalledTimes(5);
    expect(openrouter.streamChat.mock.calls[4][1].tools).toHaveLength(1);
    expect(openrouter.streamChat.mock.calls[5][1].tools).toEqual([]);
    const chat = openrouter.streamChat.mock.calls[5][1].messages;
    expect(chat[0].content).toContain("No more tool calls are possible");
    expect(openrouter.streamChat.mock.calls[4][1].messages[0].content).not.toContain("No more tool calls are possible");
    expect(chat.filter((m: { role: string }) => m.role === "tool")).toEqual([]);
    expect(chat.at(-1)).toMatchObject({ role: "user", content: expect.stringMatching(/^\[tool result] departures:\n.*\[truncated]$/s) });
    const last = results.at(-1)!;
    expect(last.status).toEqual({ type: "incomplete", reason: "other" });
    expect(last.content!.filter((part) => part.type === "tool-call")).toHaveLength(5);
    expect(last.content!.at(-1)).toEqual({ type: "text", text: "\n\n_Stopped: too many steps for one question._" });
  });

  it("answers with the results already there at the last step", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: "\"Versailles\" is ambiguous" }] });
    const toolCall = answer({ text: "", toolCalls: [{ id: "c", type: "function", function: { name: "departures", arguments: "" } }] });
    openrouter.streamChat.mockImplementation((...args: unknown[]) =>
      (args[1] as { tools: unknown[] }).tools.length === 0 ? answer({ text: "Which Versailles?", toolCalls: [] })(...args) : toolCall(...args),
    );

    const results = await run(settings());

    expect(openrouter.streamChat).toHaveBeenCalledTimes(6);
    const last = results.at(-1)!;
    expect(last.status).toEqual({ type: "complete", reason: "stop" });
    expect(last.content!.at(-1)).toEqual({ type: "text", text: "Which Versailles?" });
  });

  it("refuses a place of a journey the conversation does not tell, without calling the server", async () => {
    mcp.connectMcp.mockResolvedValue({
      ...server,
      tools: new Map([["plan_journey", { name: "plan_journey", description: "Journeys", inputSchema: { type: "object" } }]]),
    });
    const madeUp = { text: "", toolCalls: [{ id: "c", type: "function" as const, function: { name: "plan_journey", arguments: '{"from":"Vodou","to":"Bordeaux"}' } }] };
    openrouter.streamChat.mockImplementationOnce(answer(madeUp)).mockImplementationOnce(answer({ text: "D'où partez-vous ?", toolCalls: [] }));

    const options = {
      messages: [{ role: "user", content: [{ type: "text", text: "Je veux aller à Bordeaux" }] }],
      abortSignal: new AbortController().signal,
    } as unknown as ChatModelRunOptions;
    const results: ChatModelRunResult[] = [];
    for await (const result of createAgent(settings()).run(options) as AsyncGenerator<ChatModelRunResult>) results.push(result);

    expect(mcp.callTool).not.toHaveBeenCalled();
    const second = openrouter.streamChat.mock.calls[1][1] as { messages: { role: string; content: string }[] };
    expect(second.messages.at(-1)).toMatchObject({ role: "tool", content: expect.stringContaining("is not a place of the conversation") });
    expect(results.at(-1)!.content!.at(-1)).toEqual({ type: "text", text: "D'où partez-vous ?" });
  });

  it("asks the model for an answer without tools when it calls a refused place again", async () => {
    mcp.connectMcp.mockResolvedValue({
      ...server,
      tools: new Map([["plan_journey", { name: "plan_journey", description: "Journeys", inputSchema: { type: "object" } }]]),
    });
    const madeUp = { text: "", toolCalls: [{ id: "c", type: "function" as const, function: { name: "plan_journey", arguments: '{"from":"paris","to":"demain"}' } }] };
    openrouter.streamChat
      .mockImplementationOnce(answer(madeUp))
      .mockImplementationOnce(answer(madeUp))
      .mockImplementationOnce(answer({ text: "Où allez-vous ?", toolCalls: [] }));

    const options = {
      messages: [{ role: "user", content: [{ type: "text", text: "paris demain 10h" }] }],
      abortSignal: new AbortController().signal,
    } as unknown as ChatModelRunOptions;
    const results: ChatModelRunResult[] = [];
    for await (const result of createAgent(settings()).run(options) as AsyncGenerator<ChatModelRunResult>) results.push(result);

    expect(mcp.callTool).not.toHaveBeenCalled();
    expect(openrouter.streamChat).toHaveBeenCalledTimes(3);
    expect((openrouter.streamChat.mock.calls[2][1] as { tools: unknown[] }).tools).toEqual([]);
    expect(results.at(-1)!.content!.at(-1)).toEqual({ type: "text", text: "Où allez-vous ?" });
  });

  it("asks the user for the place when the model writes the refused call as text, without tools", async () => {
    mcp.connectMcp.mockResolvedValue({
      ...server,
      tools: new Map([["plan_journey", { name: "plan_journey", description: "Journeys", inputSchema: { type: "object" } }]]),
    });
    const madeUp = { text: "", toolCalls: [{ id: "c", type: "function" as const, function: { name: "plan_journey", arguments: '{"from":"paris","to":"demain"}' } }] };
    openrouter.streamChat
      .mockImplementationOnce(answer(madeUp))
      .mockImplementationOnce(answer(madeUp))
      .mockImplementationOnce(answer({ text: '[tool call] plan_journey {"from":"paris","to":"demain"}', toolCalls: [] }));

    const results = await run(settings());

    expect(results.at(-1)!.content!.at(-1)).toEqual({
      type: "text",
      text: "I did not find this place in your message: where do you leave from, and where are you going?",
    });
  });

  it("asks the user for the place when the model calls a refused place again even without tools", async () => {
    mcp.connectMcp.mockResolvedValue({
      ...server,
      tools: new Map([["plan_journey", { name: "plan_journey", description: "Journeys", inputSchema: { type: "object" } }]]),
    });
    const madeUp = { text: "", toolCalls: [{ id: "c", type: "function" as const, function: { name: "plan_journey", arguments: '{"from":"paris","to":"demain"}' } }] };
    openrouter.streamChat.mockImplementation(answer(madeUp));

    const results = await run(settings());

    expect(mcp.callTool).not.toHaveBeenCalled();
    expect(results.at(-1)!.content!.at(-1)).toEqual({
      type: "text",
      text: "I did not find this place in your message: where do you leave from, and where are you going?",
    });
  });

  it("reports the model errors", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    openrouter.streamChat.mockRejectedValue(new Error("quota"));
    const onRunEnd = vi.fn();

    await expect(run(settings(onRunEnd))).rejects.toThrow("quota");
    expect(onRunEnd).toHaveBeenCalledOnce();
  });

  it("says so when the model gives no answer", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    openrouter.streamChat.mockImplementation(answer({ text: "", toolCalls: [] }));

    const last = (await run(settings())).at(-1)!;

    expect(last.status).toEqual({ type: "complete", reason: "stop" });
    expect(last.content).toEqual([{ type: "text", text: "_The model gave no answer: retry, or choose another model._" }]);
  });

  it("tells when a fallback model answered instead of the selected one", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    openrouter.streamChat.mockImplementation(answer({ text: "Hi", toolCalls: [], model: "fallback" }));

    const last = (await run(settings())).at(-1)!;

    expect(last.metadata).toEqual({ custom: { models: ["fallback"], fallbackFrom: "model" } });
  });

  it("does not tell when the selected model answered", async () => {
    mcp.connectMcp.mockResolvedValue(server);
    openrouter.streamChat.mockImplementation(answer({ text: "Hi", toolCalls: [], model: "model" }));

    const last = (await run(settings())).at(-1)!;

    expect(last.metadata).toEqual({ custom: { models: ["model"], fallbackFrom: undefined } });
  });

  it("requires a key", async () => {
    await expect(run({ ...settings(), key: () => null })).rejects.toThrow("Log in with OpenRouter first.");
  });

  it("runs the model in the browser without an OpenRouter key: the tools and their results of its profile", async () => {
    mcp.connectMcp.mockResolvedValue({
      ...server,
      tools: new Map([
        ["departures", { name: "departures", description: "Departures. More details.", inputSchema: { type: "object", properties: { stop: {}, count: {} } } }],
        ["report_problem", { name: "report_problem", description: "Report", inputSchema: { type: "object" } }],
      ]),
    });
    mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: `Departures\n${"line\n".repeat(600)}` }] });
    const call = { id: "c1", type: "function" as const, function: { name: "departures", arguments: '{"stop":"Lyon"}' } };
    browserModel.streamBrowserChat
      .mockImplementationOnce(async () => ({ text: "", toolCalls: [call] }))
      .mockImplementationOnce(async () => ({ text: "12:04", toolCalls: [] }));
    const results = await run({ key: () => null, model: () => BROWSER_MODEL, fallbackModels: () => ["fallback"] });
    expect(openrouter.streamChat).not.toHaveBeenCalled();
    const [first] = browserModel.streamBrowserChat.mock.calls[0] as [{ tools: { function: { name: string; description: string; parameters: { properties: object } } }[] }];
    expect(first.tools.map((t) => t.function.name)).toEqual(["departures"]);
    expect(first.tools[0].function.description).toBe("Departures.");
    expect(Object.keys(first.tools[0].function.parameters.properties)).toEqual(["stop"]);
    const [second] = browserModel.streamBrowserChat.mock.calls[1] as [{ messages: { role: string; content: string }[] }];
    expect(second.messages.at(-1)!.content.length).toBeLessThanOrEqual(1600);
    expect(results.at(-1)!.content!.at(-1)).toEqual({ type: "text", text: "12:04" });
  });

  describe("OpenRouter as the fallback of the model in the browser", () => {
    const call = { id: "c1", type: "function" as const, function: { name: "departures", arguments: '{"stop":"Lyon"}' } };
    const withFallback = {
      key: () => "sk-or-v1-key",
      model: () => BROWSER_MODEL,
      fallbackModels: () => [],
      browserFallback: () => ({ model: "free/model", fallbackModels: ["free/other"] }),
    };
    const answered = (results: ChatModelRunResult[]) => results.at(-1)!.metadata!.custom;

    it("answers with OpenRouter from the start when the browser cannot run the model", async () => {
      mcp.connectMcp.mockResolvedValue(server);
      browserModel.browserModelUsable.mockResolvedValue(false);
      openrouter.streamChat.mockImplementationOnce(answer({ text: "12:04", toolCalls: [], model: "free/model" }));
      const results = await run(withFallback);
      expect(browserModel.streamBrowserChat).not.toHaveBeenCalled();
      expect(openrouter.streamChat.mock.calls[0][1]).toMatchObject({ model: "free/model", fallbackModels: ["free/other"] });
      expect(answered(results)).toEqual({ models: ["free/model"], fallbackFrom: BROWSER_MODEL });
    });

    it("takes over when the model in the browser fails: the whole turn, with the full tool results", async () => {
      mcp.connectMcp.mockResolvedValue(server);
      browserModel.browserModelUsable.mockResolvedValue(true);
      browserModel.streamBrowserChat.mockRejectedValueOnce(new Error("GPU device lost"));
      mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: `Departures\n${"line\n".repeat(600)}` }] });
      openrouter.streamChat
        .mockImplementationOnce(answer({ text: "", toolCalls: [call], model: "free/model" }))
        .mockImplementationOnce(answer({ text: "12:04", toolCalls: [], model: "free/model" }));
      const results = await run(withFallback);
      expect(browserModel.streamBrowserChat).toHaveBeenCalledTimes(1);
      const second = openrouter.streamChat.mock.calls[1][1] as { messages: { content: string }[] };
      // the result of the tool as OpenRouter is given it, not cut to the profile of the model in the browser
      expect(second.messages.at(-1)!.content.length).toBeGreaterThan(3000);
      expect(results.at(-1)!.content!.at(-1)).toEqual({ type: "text", text: "12:04" });
      expect(answered(results)).toEqual({ models: ["free/model"], fallbackFrom: BROWSER_MODEL });
    });

    it("takes over after a tool call of the model in the browser, its answer kept", async () => {
      mcp.connectMcp.mockResolvedValue(server);
      browserModel.browserModelUsable.mockResolvedValue(true);
      browserModel.streamBrowserChat
        .mockImplementationOnce(async (...args: unknown[]) => {
          const delta = { text: "", toolCalls: [call], model: BROWSER_MODEL };
          (args[2] as (delta: ChatDelta) => void)(delta);
          return delta;
        })
        .mockRejectedValueOnce(new Error("worker error"));
      mcp.callTool.mockResolvedValue({ content: [{ type: "text", text: "12:04" }] });
      openrouter.streamChat.mockImplementationOnce(answer({ text: "At 12:04.", toolCalls: [], model: "free/model" }));
      const results = await run(withFallback);
      const request = openrouter.streamChat.mock.calls[0][1] as { messages: { role: string }[]; tools: unknown[] };
      expect(request.messages.map((m) => m.role)).toEqual(["system", "user", "assistant", "tool"]);
      expect(request.tools).toHaveLength(1);
      expect(answered(results)).toEqual({ models: [BROWSER_MODEL, "free/model"], fallbackFrom: BROWSER_MODEL });
    });

    it("tells a failure of the GPU in words for the user, and does not load the model where it cannot run", async () => {
      mcp.connectMcp.mockResolvedValue(server);
      const alone = { ...withFallback, browserFallback: () => null };
      browserModel.streamBrowserChat.mockRejectedValueOnce(new Error("GPU device lost: VK_ERROR_DEVICE_LOST"));
      await expect(run(alone)).rejects.toThrow("The graphics processor of your device could not run the local model.");

      browserModel.streamBrowserChat.mockClear();
      browserModel.browserModelSupported.mockResolvedValueOnce(false);
      await expect(run(alone)).rejects.toThrow("The graphics processor of your device could not run the local model.");
      expect(browserModel.streamBrowserChat).not.toHaveBeenCalled();
    });

    it("does not take over when the option is off, nor when the user stopped the answer", async () => {
      mcp.connectMcp.mockResolvedValue(server);
      browserModel.browserModelUsable.mockResolvedValue(true);
      browserModel.streamBrowserChat.mockRejectedValue(new Error("worker error"));
      await expect(run({ ...withFallback, browserFallback: () => null })).rejects.toThrow("worker error");

      const controller = new AbortController();
      browserModel.streamBrowserChat.mockImplementation(async () => {
        controller.abort();
        throw new DOMException("stopped", "AbortError");
      });
      const options = { messages: [userMessage], abortSignal: controller.signal } as unknown as ChatModelRunOptions;
      const runs = async () => {
        for await (const result of createAgent(withFallback).run(options) as AsyncGenerator<ChatModelRunResult>) void result;
      };
      await expect(runs()).rejects.toThrow("stopped");
      expect(openrouter.streamChat).not.toHaveBeenCalled();
    });
  });
});
