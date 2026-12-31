/**
 * Agent loop run in the browser: the model (OpenRouter) asks for tool calls, they are executed on the MCP server, their
 * results go back to the model, until it answers. Each step is streamed to the thread as assistant-ui message parts;
 * the tool call parts carry the MCP result, rendered by the views (ToolCall.tsx).
 */
import type {
  ChatModelAdapter,
  ThreadAssistantMessagePart,
  ThreadMessage,
  ToolCallMessagePart,
} from "@assistant-ui/react";
import type { CallToolResult } from "@modelcontextprotocol/client";
import { callTool, connectMcp, modelTools, resultText, withLanguage, type McpServer } from "./mcp";
import { malformedCallError, unsaidPlace } from "./placeGuard";
import { language, t } from "./i18n";
import { viewContextTexts } from "./viewContext";
import { currentPosition, formatPosition, type UserPosition } from "./location";
import { streamChat, type ChatDelta, type ChatMessage, type ChatRequest, type ChatTool, type ChatToolCall } from "./openrouter";
import { BROWSER_MODEL, browserModelSupported, browserModelUsable, isBrowserModel, isGpuError, streamBrowserChat } from "./browserModel";
import { BROWSER_PROFILE, cutText, liteResult, liteTools } from "./lite";

/**
 * Model calls per user message: bounds the loop, and the consumption of the free quota (2 to 3 calls usually). The last
 * one is made without tools, for an answer with the results already there (see [withoutToolCalls]).
 */
const MAX_STEPS = 6;
/** Added to the system prompt of the last model call. */
const LAST_STEP_INSTRUCTION =
  "No more tool calls are possible for this question: answer now with the results above. If they are not enough, " +
  "say briefly what is missing or ask the user to be more precise.";
/** Tool result size given back to the model. */
const MAX_RESULT_CHARS = 12_000;

export interface AgentSettings {
  key(): string | null;
  model(): string;
  /** Models tried by OpenRouter when the selected one fails. */
  fallbackModels(): string[];
  /**
   * OpenRouter when the model in the browser cannot answer (browser without WebGPU, loading failed, generation failed):
   * its model and fallbacks, or null (option off, or no OpenRouter key).
   */
  browserFallback?(): { model: string; fallbackModels: string[] } | null;
  /** Called after each run (quota refresh). */
  onRunEnd?(): void;
}

export { setViewContext } from "./viewContext";

/**
 * The system prompt: the same from one question to the next, the context of the question (date, position, views) in
 * the user message ([questionContext]): a model in the browser computes the system prompt and the tools once (cache of
 * the prompt prefix), not for each question.
 */
export function systemPrompt(instructions: string): string {
  return [
    instructions,
    "Never write the ids of the tools (stopId, tripId) in the answer: name the stops and the trains.",
    "Interactive views (maps, departure boards, itineraries) are shown to the user below your tool calls, with every " +
      "result line. Do not reproduce these lists or tables: answer in a few sentences with the key facts (best " +
      "option, next times, transfers), the user reads the details in the views.",
    // the language of the interface, not that of the question: a small model guesses wrong that of a question without
    // words of a language ("Lille Amiens"); the tools get it from the app (withLanguage)
    "Answer in the language of the user interface given in brackets before the question, not in the language of the " +
      "place names or of the tool results.",
  ].join("\n\n");
}

/** The English name of the language [code] ("French" for fr), else the code. */
function languageName(code: string): string {
  try {
    return new Intl.DisplayNames(["en"], { type: "language" }).of(code) ?? code;
  } catch {
    return code;
  }
}

/** The context of the question, in brackets before it ([withContext]): the date, the position, the views. */
export function questionContext(
  now: Date = new Date(),
  position: UserPosition | null = currentPosition(),
  lang: string = language(),
): string {
  const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  // the language of the interface: that of the answer, named (a small model knows "French" better than "fr")
  // the days told: a small model does not reckon them from the UTC time ("tomorrow")
  const parts = [
    `Current date and time: ${now.toISOString()} (user time zone: ${timeZone}). ` +
      `Today: ${localDay(now, timeZone)}, tomorrow: ${localDay(now, timeZone, 1)}. ` +
      `Language of the user interface: ${languageName(lang)} (${lang}).`,
  ];
  if (position) {
    parts.push(
      `Current position of the user: ${formatPosition(position)} (accuracy ${Math.round(position.accuracy)} m). ` +
        "When the user gives no origin or says 'here', 'near me': pass it as 'from' of plan_journey, or as 'lat,lon' " +
        "place of the other tools. Pass it as 'position' of plan_journey in any case: the places are searched near it.",
    );
  }
  const viewContexts = viewContextTexts();
  if (viewContexts.length) parts.push("Context from the views the user interacted with:\n" + viewContexts.join("\n"));
  return `[${parts.join("\n")}]`;
}

/**
 * The day of [date] in [timeZone], or [days] after it: "Saturday 2026-12-12". Calendar days, not 24 hours: a day lasts
 * 23 or 25 hours when the clocks change.
 */
function localDay(date: Date, timeZone: string, days = 0): string {
  const day = new Date(`${date.toLocaleDateString("sv", { timeZone })}T12:00:00Z`);
  day.setUTCDate(day.getUTCDate() + days);
  return `${day.toLocaleDateString("en-US", { weekday: "long", timeZone: "UTC" })} ${day.toISOString().slice(0, 10)}`;
}

/** [chat] with [context] before the text of its last user message (the earlier ones as they were written). */
export function withContext<M extends { role: string; content?: unknown }>(chat: readonly M[], context: string): M[] {
  let last = -1;
  chat.forEach((message, i) => {
    if (message.role === "user") last = i;
  });
  return chat.map((message, i) => (i === last ? { ...message, content: `${context}\n\n${typeof message.content === "string" ? message.content : ""}` } : message));
}

/**
 * [chat] without tool calls, for a model call without tools: the tool calls and their results become text (assistant
 * and user messages), as the providers refuse tool messages without tools, and some ignore `tool_choice: "none"`.
 */
export function withoutToolCalls(chat: readonly ChatMessage[]): ChatMessage[] {
  const result: ChatMessage[] = [];
  const names = new Map<string, string>();
  for (const message of chat) {
    if (message.role === "assistant" && message.tool_calls?.length) {
      const calls = message.tool_calls.map((call) => {
        names.set(call.id, call.function.name);
        return `[tool call] ${call.function.name} ${call.function.arguments || "{}"}`;
      });
      result.push({ role: "assistant", content: [message.content, ...calls].filter(Boolean).join("\n") });
    } else if (message.role === "tool") {
      const text = `[tool result] ${names.get(message.tool_call_id) ?? "tool"}:\n${message.content}`;
      // the results of one step: a single user message
      const previous = result.at(-1);
      if (previous?.role === "user" && previous.content.startsWith("[tool result]")) previous.content += `\n\n${text}`;
      else result.push({ role: "user", content: text });
    } else {
      result.push({ ...message });
    }
  }
  return result;
}

/** Arguments of a tool call part (JSON object). */
type ToolArgs = ToolCallMessagePart["args"];
type ToolPart = ToolCallMessagePart<ToolArgs, CallToolResult>;

/** Converts the thread history into chat messages: tool calls and their results included. */
export function toChatMessages(messages: readonly ThreadMessage[]): ChatMessage[] {
  const chat: ChatMessage[] = [];
  for (const message of messages) {
    if (message.role === "user") {
      const text = message.content.map((part) => (part.type === "text" ? part.text : "")).join("\n");
      chat.push({ role: "user", content: text });
    } else if (message.role === "assistant") {
      chat.push(...assistantMessages(message.content));
    }
  }
  return chat;
}

/**
 * [chat] with the content of its tool results cut by [liteResult] to the [BROWSER_PROFILE], as the model in the browser
 * was trained on: the earlier exchanges kept, for the follow-up questions ("and the way back?"), without the questions
 * left without an answer (stopped by the user), which this small model would mix with the next one.
 */
export function liteHistory(chat: readonly ChatMessage[]): ChatMessage[] {
  return chat
    .filter((message, i) => !(message.role === "user" && chat[i + 1]?.role === "user"))
    .map((message) =>
      message.role === "tool" && typeof message.content === "string"
        ? { ...message, content: liteResult(message.content, BROWSER_PROFILE) }
        : message,
    );
}

/** An assistant turn: text and tool call parts, in order, become assistant(tool_calls) + tool messages. */
export function assistantMessages(parts: readonly ThreadAssistantMessagePart[]): ChatMessage[] {
  const chat: ChatMessage[] = [];
  let text = "";
  let calls: ToolPart[] = [];
  const flush = () => {
    if (calls.length) {
      chat.push({
        role: "assistant",
        content: text || null,
        tool_calls: calls.map((call) => ({
          id: call.toolCallId,
          type: "function",
          function: { name: call.toolName, arguments: JSON.stringify(call.args ?? {}) },
        })),
      });
      for (const call of calls) {
        chat.push({
          role: "tool",
          tool_call_id: call.toolCallId,
          content: call.result ? truncate(resultText(call.result)) : "No result (interrupted).",
        });
      }
    } else if (text) {
      chat.push({ role: "assistant", content: text });
    }
    text = "";
    calls = [];
  };
  for (const part of parts) {
    if (part.type === "text") {
      if (calls.length) flush();
      text += part.text;
    } else if (part.type === "tool-call") {
      calls.push(part as ToolPart);
    }
  }
  flush();
  return chat;
}

function truncate(text: string): string {
  return text.length > MAX_RESULT_CHARS ? cutText(text, MAX_RESULT_CHARS) + "\n[truncated]" : text;
}

export function parseArguments(json: string): ToolArgs {
  if (!json.trim()) return {};
  try {
    const value = JSON.parse(json);
    return value && typeof value === "object" && !Array.isArray(value) ? (value as ToolArgs) : {};
  } catch {
    return {};
  }
}

/** The model [requested], when one of the [fallbacks] answered instead of it (among the [answered] models). */
function fallbackFrom(answered: readonly string[], requested: string, fallbacks: readonly string[]): string | undefined {
  return answered.some((m) => m !== requested && fallbacks.includes(m)) ? requested : undefined;
}

/**
 * Id of a tool call that the provider sent without one: unique in the thread, as the views keep their context for the
 * model by tool call id (setViewContext), and the history sent back to the model has one tool result per id.
 */
function fallbackToolCallId(): string {
  return `call-${crypto.randomUUID()}`;
}

/** Adds a notice to [parts] when they have no text to show (e.g. reasoning only, or a stream closed by the provider). */
function noAnswerNotice(parts: ThreadAssistantMessagePart[]): void {
  if (!parts.some((part) => part.type === "text" && part.text.trim())) {
    parts.push({ type: "text", text: `_${t("agent.emptyAnswer")}_` });
  }
}

/** How a model is called: OpenRouter, or the model in the browser with the prompt it was trained with (lite.ts). */
interface Backend {
  model: string;
  fallbacks: string[];
  tools(mcp: McpServer): ChatTool[];
  resultText(result: CallToolResult): string;
  /** The conversation so far, as the model is given it. */
  history(chat: ChatMessage[]): ChatMessage[];
  complete(request: ChatRequest, signal: AbortSignal, onDelta: (delta: ChatDelta) => void): Promise<ChatDelta>;
}

const browserBackend: Backend = {
  model: BROWSER_MODEL,
  fallbacks: [],
  tools: (mcp) => liteTools(modelTools(mcp), BROWSER_PROFILE),
  resultText: (result) => liteResult(resultText(result), BROWSER_PROFILE),
  history: liteHistory,
  complete: async (request, signal, onDelta) => {
    try {
      // chosen before on a device that cannot run it: not downloaded
      if (!(await browserModelSupported())) throw new Error("GPU not suitable");
      return await streamBrowserChat(request, signal, onDelta);
    } catch (e) {
      // in words for the user, not those of the driver (kept by the notice of the chat)
      if (e instanceof Error && !signal.aborted && isGpuError(e.message)) throw new Error(t("browserModel.gpuError"), { cause: e });
      throw e;
    }
  },
};

function openRouterBackend(key: string, model: string, fallbacks: string[]): Backend {
  return {
    model,
    fallbacks,
    tools: modelTools,
    resultText,
    history: (chat) => chat,
    complete: (request, signal, onDelta) => streamChat(key, request, signal, onDelta),
  };
}

/** The backend of the selected model, and that of OpenRouter taking over from the model in the browser (if any). */
function backends(settings: AgentSettings): { selected: Backend; fallback?: Backend } {
  const key = settings.key();
  if (isBrowserModel(settings.model())) {
    const fallback = key ? settings.browserFallback?.() : null;
    return {
      selected: browserBackend,
      fallback: fallback && key ? openRouterBackend(key, fallback.model, fallback.fallbackModels) : undefined,
    };
  }
  if (!key) throw new Error(t("error.logInFirst"));
  return { selected: openRouterBackend(key, settings.model(), settings.fallbackModels()) };
}

/** The refusals of the tool calls of a turn (see unsaidPlace): [again], the same one twice. */
class Refusals {
  private readonly seen = new Set<string>();
  again = false;

  add(refusal: string): void {
    if (this.seen.has(refusal)) this.again = true;
    this.seen.add(refusal);
  }
}

/**
 * The result of [call]: refused without calling the server when it cannot be read or names a place [chat] does not
 * tell (made up, an id copied wrong), the model asking the user instead.
 */
function runCall(mcp: McpServer, call: ChatToolCall, chat: readonly ChatMessage[], refusals: Refusals, signal: AbortSignal): Promise<CallToolResult> {
  const args = { ...parseArguments(call.function.arguments) };
  const refusal = malformedCallError(args, [...mcp.tools.keys()]) ?? unsaidPlace(call.function.name, args, chat);
  if (refusal) {
    refusals.add(refusal);
    return Promise.resolve({ content: [{ type: "text", text: refusal }], isError: true });
  }
  return callTool(mcp, call.function.name, withLanguage(mcp, call.function.name, args, language()), signal);
}

/**
 * The answer [text] of a step without tool calls: at the last step, without the calls written as text (as the chat
 * without tools shows them, see withoutToolCalls); nothing left after a place refused again, the user asked for it.
 */
function finalText(text: string, last: boolean, refusedAgain: boolean): string {
  const answered = last ? text.replace(/^\[tool call\].*$/gm, "").trim() : text;
  return refusedAgain && !answered ? t("agent.askPlace") : answered;
}

/** The parts of an answer stopped with tool calls asked for anyway: the user asked for a place refused again. */
function stoppedParts(text: string, refusedAgain: boolean): ThreadAssistantMessagePart[] {
  if (refusedAgain) return [{ type: "text", text: t("agent.askPlace") }];
  return [...(text ? [{ type: "text" as const, text }] : []), { type: "text", text: `\n\n_${t("agent.tooManySteps")}_` }];
}

export function createAgent(settings: AgentSettings): ChatModelAdapter {
  return {
    async *run({ messages, abortSignal }) {
      const { selected, fallback } = backends(settings);
      const mcp = await connectMcp();
      // the model in the browser unusable (no WebGPU, failed loading): OpenRouter from the start
      let model = fallback && !(await browserModelUsable()) ? fallback : selected;
      let tools = model.tools(mcp);
      const context = questionContext();
      const startChat = (): ChatMessage[] => [
        { role: "system", content: systemPrompt(mcp.instructions) },
        ...withContext(model.history(toChatMessages(messages)), context),
      ];
      const chat = startChat();
      const started = chat.length;
      // Parts of the answer: completed steps, then the step being streamed
      const done: ThreadAssistantMessagePart[] = [];
      // models that answered (fallback ones included), shown with the message
      const models: string[] = [];
      const requested = settings.model();
      const fallbacks = [...selected.fallbacks, ...(fallback ? [fallback.model, ...fallback.fallbacks] : [])];
      // set when a fallback model answered instead of the selected one: the chat says so
      const metadata = () => ({ custom: { models: [...models], fallbackFrom: fallbackFrom(models, requested, fallbacks) } });
      const addModel = (model: string | undefined) => {
        if (model && !models.includes(model)) models.push(model);
      };
      try {
        // the refusals of the calls (see unsaidPlace): the same one twice, the model answers without tools (it asks the user)
        const refusals = new Refusals();
        for (let step = 0; step < MAX_STEPS; step++) {
          let streamed: ThreadAssistantMessagePart[] = [];
          // ids of the tool calls without one (some providers), by index: the same while streaming and once complete
          const fallbackIds: string[] = [];
          const withIds = (calls: ChatToolCall[]): ChatToolCall[] =>
            calls
              .map((call, i) => ({ ...call, id: call.id || (fallbackIds[i] ??= fallbackToolCallId()) }))
              .filter((call) => call.function.name);
          const parts = (text: string, calls: ChatToolCall[]): ThreadAssistantMessagePart[] => [
            ...(text ? [{ type: "text" as const, text }] : []),
            ...withIds(calls).map((call) => ({
              type: "tool-call" as const,
              toolCallId: call.id,
              toolName: call.function.name,
              args: parseArguments(call.function.arguments),
              argsText: call.function.arguments,
            })),
          ];
          const updates: ThreadAssistantMessagePart[][] = [];
          let wake: (() => void) | undefined;
          let finished = false;
          const last = step === MAX_STEPS - 1 || refusals.again;
          const onDelta = (delta: ChatDelta) => {
            addModel(delta.model);
            updates.push(parts(delta.text, last ? [] : delta.toolCalls));
            wake?.();
          };
          const request = () => ({
            model: model.model,
            fallbackModels: model.fallbacks,
            messages: last
              ? withoutToolCalls([{ ...chat[0], content: `${chat[0].content}\n\n${LAST_STEP_INSTRUCTION}` }, ...chat.slice(1)])
              : chat,
            tools: last ? [] : tools,
          });
          // the model in the browser failing (generation, worker, GPU): OpenRouter takes over, once
          const complete = async (): Promise<ChatDelta> => {
            try {
              return await model.complete(request(), abortSignal, onDelta);
            } catch (e) {
              if (abortSignal.aborted || !fallback || model === fallback) throw e;
              model = fallback;
              tools = model.tools(mcp);
              // nothing done yet in this turn: the whole conversation as OpenRouter is given it (full tool results)
              if (chat.length === started) chat.splice(0, chat.length, ...startChat());
              return model.complete(request(), abortSignal, onDelta);
            }
          };
          const completion = complete().finally(() => {
            finished = true;
            wake?.();
          });
          // rejection handled by `await completion` below, once the deltas are yielded
          completion.catch(() => undefined);
          // Yields the streamed deltas as they arrive
          while (!finished || updates.length) {
            if (!updates.length) {
              await new Promise<void>((resolve) => (wake = resolve)); // NOSONAR waits for the next streamed delta
              wake = undefined;
              continue;
            }
            streamed = updates.splice(0).at(-1)!;
            yield { content: [...done, ...streamed], metadata: metadata() };
          }
          const result = await completion;
          addModel(result.model);
          const toolCalls = withIds(result.toolCalls);
          if (!toolCalls.length) {
            // the last step: the calls written as text, as the chat without tools shows them (see withoutToolCalls)
            done.push(...parts(finalText(result.text, last, refusals.again), []));
            noAnswerNotice(done);
            yield { content: done, status: { type: "complete", reason: "stop" }, metadata: metadata() };
            return;
          }
          if (last) {
            // tool calls asked for anyway (in a provider specific format…); a place refused again: the user asked for it
            done.push(...stoppedParts(result.text, refusals.again));
            yield { content: done, status: { type: "incomplete", reason: "other" }, metadata: metadata() };
            return;
          }
          // Executes the tool calls, then gives their results back to the model
          chat.push({ role: "assistant", content: result.text || null, tool_calls: toolCalls });
          const running = parts(result.text, toolCalls);
          yield { content: [...done, ...running], metadata: metadata() };
          const results = await Promise.all( // NOSONAR each step needs the tool results of the previous one
            toolCalls.map((call) => runCall(mcp, call, chat, refusals, abortSignal)),
          );
          results.forEach((toolResult, i) => {
            chat.push({ role: "tool", tool_call_id: toolCalls[i].id, content: truncate(model.resultText(toolResult)) });
          });
          done.push(
            ...running.map((part) => {
              if (part.type !== "tool-call") return part;
              const i = toolCalls.findIndex((call) => call.id === part.toolCallId);
              return { ...part, result: results[i], isError: results[i]?.isError ?? false };
            }),
          );
          yield { content: done, metadata: metadata() };
          // stopped by the user during the tool calls: no model call with their (cancelled) results
          abortSignal.throwIfAborted();
        }
      } finally {
        settings.onRunEnd?.();
      }
    },
  };
}
