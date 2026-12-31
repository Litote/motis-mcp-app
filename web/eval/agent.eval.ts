/**
 * Evaluation of the agent of the web chat (src/agent.ts, unchanged) with real models and a real MCP server: each
 * scenario of scenarios.ts is sent to each model, and its tool calls and answer are checked. See eval/README.md.
 *
 * The results update the scores of the models (src/model-scores.json), from which the chat chooses its free model.
 *
 * Environment: OPENROUTER_API_KEY (required, else skipped), EVAL_MODELS (comma-separated, default: the recommended
 * model of the chat), EVAL_MCP_URL (default http://localhost:3001/mcp), EVAL_SCENARIOS (comma-separated ids, default: all),
 * EVAL_DELAY_MS (pause between runs, for the rate limit of the free models), EVAL_MAX_CALLS (model calls at most,
 * default: no limit), EVAL_AUTO=1 (the scenarios without result, or expired, of the free models listed by OpenRouter,
 * plan.ts, instead of EVAL_MODELS and EVAL_SCENARIOS: the daily evaluation of .github/workflows/model-scores.yml).
 * EVAL_REFERENCE: results files of earlier evaluations (eval/results/*.json, comma-separated): the answer evaluated
 * apart from the calls, those of their runs whose calls passed made in place of the model (reference.ts), their dates
 * moved to today.
 */
import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { afterAll, describe, expect, it, vi } from "vitest";
import type { ChatModelRunOptions, ChatModelRunResult, ThreadMessage } from "@assistant-ui/react";
import { accountError, MIN_CALLS, quotaError } from "./account";
import { evaluate, toRecord, type RunRecord, type Scenario } from "./checks";
import { planEvaluation, type PlannedRun } from "./plan";
import { report, type Run } from "./report";
import { SCENARIOS } from "./scenarios";
import { mergeScores } from "./scores";
import { daysBetween, movedCalls, referenceCalls, resultsDay, type ReferenceCall, type ResultRun } from "./reference";

const env = process.env;
/**
 * EVAL_BASE_URL: an OpenAI-compatible server (e.g. llama-server, http://localhost:8080/v1) answering the chat completions
 * instead of OpenRouter, for local models: no key needed, no fallback models, the OpenRouter-only fields not sent, and
 * src/model-scores.json left unchanged.
 * EVAL_DUMP: prefix of the files its requests are written to, numbered (to measure the prompts, in tokens, with the server).
 */
const baseUrl = env.EVAL_BASE_URL?.replace(/\/$/, "");
// the key of OpenRouter never sent to another server
const key = baseUrl ? "local" : env.OPENROUTER_API_KEY;
if (baseUrl) {
  const realFetch = globalThis.fetch;
  let requests = 0;
  vi.stubGlobal("fetch", (input: RequestInfo | URL, init?: RequestInit) => {
    const url = input instanceof Request ? input.url : String(input);
    if (!url.startsWith("https://openrouter.ai/api/v1/chat/completions")) return realFetch(input, init);
    const { models: _models, provider: _provider, ...body } = JSON.parse(String(init?.body ?? "{}"));
    if (env.EVAL_DUMP) writeFileSync(`${env.EVAL_DUMP}.${++requests}.json`, JSON.stringify(body));
    return realFetch(`${baseUrl}/chat/completions`, { ...init, body: JSON.stringify(body) });
  });
}
const mcpUrl = env.EVAL_MCP_URL ?? "http://localhost:3001/mcp";
const delayMs = Number(env.EVAL_DELAY_MS ?? 0);
const maxCalls = Number(env.EVAL_MAX_CALLS ?? Infinity);
const auto = env.EVAL_AUTO === "1";
const SCORES_FILE = "src/model-scores.json";
/** Written when the evaluation stopped on an error of the account (account.ts): the daily evaluation then fails. */
const ACCOUNT_ERROR_FILE = "eval/results/account-error.txt";
/** Errors in a row (rate limited…) after which the runs of a model are skipped: they would consume calls for nothing. */
const MAX_ERRORS_IN_A_ROW = 2;

vi.mock("../src/config", () => ({
  DEFAULT_TITLE: "MOTIS explorer",
  instanceTitle: () => Promise.resolve("MOTIS explorer"),
  loadConfig: () => Promise.resolve({ mcpUrl: process.env.EVAL_MCP_URL ?? "http://localhost:3001/mcp", sandboxUrl: "", hostOrigins: [] }),
}));
// Node has no window: the chat completions send its origin as HTTP-Referer
vi.stubGlobal("window", { location: new URL("http://localhost:5173/") });
// counts the model calls of each run, refused over the budget [max]
// [replay]: the calls of the reference (EVAL_REFERENCE) made in place of the model, one per step, before it answers
const streamChat = vi.hoisted(() => ({ calls: 0, max: Infinity, replay: [] as { tool: string; args: Record<string, unknown> }[], replayed: 0 }));
vi.mock("../src/openrouter", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/openrouter")>();
  return {
    ...actual,
    streamChat: (...args: Parameters<typeof actual.streamChat>) => {
      const reference = streamChat.replay.shift();
      if (reference) {
        const id = `reference-${++streamChat.replayed}`;
        const delta = { text: "", toolCalls: [{ id, type: "function" as const, function: { name: reference.tool, arguments: JSON.stringify(reference.args) } }] };
        args[3](delta);
        return Promise.resolve(delta);
      }
      // the run ends with an error, not counted in the scores
      if (streamChat.calls >= streamChat.max) return Promise.reject(new Error("EVAL_MAX_CALLS reached"));
      streamChat.calls++;
      return actual.streamChat(...args);
    },
  };
});

/**
 * EVAL_LITE=1: a lighter prompt for small local models: the description of each tool cut to its first sentence, those of
 * the parameters to theirs, the paging parameters left out, and the tool results given back to the model cut to
 * EVAL_LITE_RESULT_CHARS (default 3000) characters. The views would still get the whole results.
 * For a smaller prompt still (the 4k context of the models in the browser): EVAL_LITE_TOOLS (comma-separated names: only
 * these tools given to the model), EVAL_LITE_TOOL_CHARS and EVAL_LITE_PARAM_CHARS (maximum length of the descriptions of
 * the tools and of their parameters, default 200 and 100), EVAL_LITE_DROP (comma-separated parameters left out),
 * EVAL_LITE_REQUIRE (comma-separated tool.parameter declared required, e.g. departures.stop: with a constrained decoding
 * of the tool calls, the model can no longer leave them out).
 */
/** The language of the interface of the scenario being run (Scenario.ui). */
let uiLanguage = "fr";
vi.mock("../src/i18n", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../src/i18n")>()),
  language: () => uiLanguage,
}));

vi.mock("../src/mcp", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/mcp")>();
  /**
   * A tool called again while the server pauses its calls to MOTIS (30 s after a 429 or a 503 of Transitous, each call
   * failing at once meanwhile): the model judged on its calls, not on the rate limit of the day. Up to 3 times.
   */
  const callTool: typeof actual.callTool = async (mcp, name, args, signal) => {
    for (let attempt = 0; ; attempt++) {
      // an argument the tool does not have refused: a mistake of the model, not ignored
      const result = await actual.callTool(mcp, name, args, signal, actual.STRICT_ARGUMENTS);
      if (!(result.isError === true && /MOTIS server unreachable/.test(actual.resultText(result))) || attempt === 3) return result;
      await new Promise((resolve) => setTimeout(resolve, 35_000));
    }
  };
  if (process.env.EVAL_LITE !== "1") return { ...actual, callTool };
  const { liteOptionsFromEnv, liteResult, liteTools } = await import("./lite");
  const options = liteOptionsFromEnv(process.env);
  return {
    ...actual,
    callTool,
    modelTools: (mcp: Parameters<typeof actual.modelTools>[0]) => liteTools(actual.modelTools(mcp), options),
    resultText: (result: Parameters<typeof actual.resultText>[0]) => liteResult(actual.resultText(result), options),
  };
});

const { createAgent } = await import("../src/agent");
const { freeFallbackModels, getFreeQuota, listModels, OpenRouterError, recommendedModel } = await import("../src/openrouter");

/** Error of the account that stopped the evaluation, if any. */
let accountProblem: string | null = null;

/** Day of the evaluation, YYYY-MM-DD (local), taken once: the date of its results, and the reference of their expiry. */
const today = new Date().toLocaleDateString("sv");

/**
 * Runs of EVAL_MODELS × EVAL_SCENARIOS, or planned (EVAL_AUTO, plan.ts), not cut to the budget: bounded by the free
 * requests left today, the runs stop once it is spent ([MIN_CALLS] calls left at least to start one).
 */
async function plannedRuns(apiKey: string): Promise<PlannedRun[]> {
  if (auto) {
    const quota = await getFreeQuota(apiKey);
    if (quota) {
      streamChat.max = Math.min(maxCalls, quota.remaining);
      accountProblem = quotaError(quota.remaining);
      if (accountProblem) return [];
    }
    const scores = JSON.parse(readFileSync(SCORES_FILE, "utf8"));
    return planEvaluation(await listModels(), scores, SCENARIOS.map((s) => s.id), today);
  }
  const models = (env.EVAL_MODELS ?? recommendedModel([])).split(",").map((m) => m.trim()).filter(Boolean);
  const only = env.EVAL_SCENARIOS?.split(",").map((s) => s.trim());
  // with a reference: the scenarios it has calls for
  const scenarios = SCENARIOS.filter((s) => (!only || only.includes(s.id)) && (!references || references.has(s.id)));
  return models.flatMap((model) => scenarios.map((s) => ({ model, scenario: s.id })));
}

/** The calls of the reference of each scenario (EVAL_REFERENCE), moved to today; null: the model calls the tools. */
function loadReferences(files: string | undefined): Map<string, ReferenceCall[]> | null {
  if (!files) return null;
  // each run with the calls of its day moved to today
  const runs = files.split(",").flatMap((file) => {
    const day = resultsDay(file.trim());
    const days = day ? daysBetween(day, today) : 0;
    return (JSON.parse(readFileSync(file.trim(), "utf8")) as ResultRun[]).map((run) => ({
      ...run,
      record: { ...run.record, calls: run.record.calls.map((call) => ({ ...call, ...movedCalls([call], days)[0] })) },
    }));
  });
  return referenceCalls(runs, env.EVAL_MODELS?.split(",")[0]?.trim());
}
const references = loadReferences(env.EVAL_REFERENCE);

rmSync(ACCOUNT_ERROR_FILE, { force: true });
streamChat.max = maxCalls;
const planned = key ? await plannedRuns(key) : [];
/** Models listed by OpenRouter: the fallbacks of each model evaluated are those the chat sends with it. */
const listed = planned.length && !baseUrl ? await listModels() : [];
/** The planned runs in the order of the plan (missing scenarios before expired ones), grouped while of the same model. */
const groups: { model: string; runs: PlannedRun[] }[] = [];
for (const p of planned) {
  const last = groups.at(-1);
  if (last?.model === p.model) last.runs.push(p);
  else groups.push({ model: p.model, runs: [p] });
}
const errorsInARow = new Map<string, number>();

const runs: Run[] = [];

async function run(model: string, scenario: Scenario): Promise<RunRecord> {
  // the request of the chat, its fallbacks included: a request OpenRouter refuses fails the runs
  const fallbacks = freeFallbackModels(model, listed);
  const agent = createAgent({ key: () => key ?? null, model: () => model, fallbackModels: () => fallbacks });
  uiLanguage = scenario.ui ?? "fr";
  const user = (text: string) => ({ role: "user", content: [{ type: "text", text }] }) as unknown as ThreadMessage;
  const thread: ThreadMessage[] = [];
  let last: ChatModelRunResult | undefined;
  // the earlier questions, answered by the agent: the conversation the last one follows
  for (const earlier of scenario.history ?? []) {
    thread.push(user(earlier));
    last = undefined;
    const earlierOptions = { messages: [...thread], abortSignal: new AbortController().signal } as unknown as ChatModelRunOptions;
    try {
      for await (const result of agent.run(earlierOptions) as AsyncGenerator<ChatModelRunResult>) last = result;
    } catch (e) {
      return toRecord([], false, 0, `earlier question: ${e instanceof Error ? e.message : String(e)}`);
    }
    thread.push({ role: "assistant", content: last?.content ?? [] } as unknown as ThreadMessage);
  }
  thread.push(user(scenario.prompt));
  const options = { messages: thread, abortSignal: new AbortController().signal } as unknown as ChatModelRunOptions;
  const before = streamChat.calls;
  last = undefined;
  streamChat.replay = [...(references?.get(scenario.id) ?? [])];
  try {
    for await (const result of agent.run(options) as AsyncGenerator<ChatModelRunResult>) last = result;
    const steps = streamChat.calls - before;
    // a fallback model answered instead of [model]: the run measured another model, left out of the scores
    const custom = last?.metadata?.custom as { models?: string[]; fallbackFrom?: string } | undefined;
    if (custom?.fallbackFrom) {
      return toRecord(last?.content ?? [], false, steps, `answered by a fallback model: ${custom.models?.join(", ")}`);
    }
    return toRecord(last?.content ?? [], last?.status?.type === "complete", steps);
  } catch (e) {
    if (e instanceof OpenRouterError) {
      const remaining = e.status === 429 ? (await getFreeQuota(key ?? "").catch(() => null))?.remaining : undefined;
      accountProblem ??= accountError(e.status, e.message, remaining);
    }
    return toRecord(last?.content ?? [], false, streamChat.calls - before, e instanceof Error ? e.message : String(e));
  } finally {
    streamChat.replay = [];
  }
}

describe.skipIf(!key)(`agent evaluation (MCP server ${mcpUrl})`, () => {
  if (!planned.length) it.skip(accountProblem ?? "nothing to evaluate: every free model listed is evaluated and up to date", () => {});
  for (const { model, runs: modelRuns } of groups) {
    describe(model, () => {
      for (const scenario of modelRuns.map((p) => SCENARIOS.find((s) => s.id === p.scenario)!)) {
        it(`${scenario.id}: ${scenario.prompt}`, async ({ skip }) => {
          if (accountProblem) skip(accountProblem);
          if (streamChat.max - streamChat.calls < MIN_CALLS) skip("EVAL_MAX_CALLS, or the free requests of the day, reached");
          if ((errorsInARow.get(model) ?? 0) >= MAX_ERRORS_IN_A_ROW) skip(`${MAX_ERRORS_IN_A_ROW} errors in a row`);
          if (delayMs && runs.length) await new Promise((resolve) => setTimeout(resolve, delayMs));
          const start = Date.now();
          const record = await run(model, scenario);
          errorsInARow.set(model, record.error ? (errorsInARow.get(model) ?? 0) + 1 : 0);
          const checks = evaluate(record, scenario.expect, [...(scenario.history ?? []), scenario.prompt].join("\n"));
          runs.push({ model, scenario, record, checks, seconds: (Date.now() - start) / 1000 });
          for (const check of checks) expect.soft(check.ok, check.label).toBe(true);
        });
      }
    });
  }

  afterAll(() => {
    if (accountProblem) {
      mkdirSync("eval/results", { recursive: true });
      writeFileSync(ACCOUNT_ERROR_FILE, `${accountProblem}\n`);
      console.error(`Stopped: ${accountProblem}`);
    }
    if (!runs.length) return;
    mkdirSync("eval/results", { recursive: true });
    // the answers from the calls of a reference: apart, not read as a reference in turn (resultsDay)
    const name = `eval/results/${new Date().toISOString().replaceAll(":", "-").slice(0, 19)}${references ? "-answers" : ""}`;
    writeFileSync(`${name}.json`, JSON.stringify(runs.map(({ scenario, ...run }) => ({ ...run, scenario: scenario.id })), null, 2));
    writeFileSync(`${name}.md`, report(runs, mcpUrl, new Date(), references ? `Answers from the tool calls of ${env.EVAL_REFERENCE}` : undefined));
    console.log(`Report: web/${name}.md (${streamChat.calls} model calls)`);
    // the scores are those of the models of OpenRouter, from which the chat chooses: not of the local ones
    // nor of the answers from the calls of a reference
    if (baseUrl || references) return;
    const scores = JSON.parse(readFileSync(SCORES_FILE, "utf8"));
    writeFileSync(SCORES_FILE, `${JSON.stringify(mergeScores(scores, runs, today, SCENARIOS.map((s) => s.id)), null, 2)}\n`);
    console.log(`Scores: web/${SCORES_FILE}`);
  });
});
