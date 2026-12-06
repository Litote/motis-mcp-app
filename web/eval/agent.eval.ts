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

const env = process.env;
/**
 * EVAL_BASE_URL: an OpenAI-compatible server (e.g. llama-server, http://localhost:8080/v1) answering the chat completions
 * instead of OpenRouter, for local models: no key needed, no fallback models, the OpenRouter-only fields not sent, and
 * src/model-scores.json left unchanged.
 * EVAL_DUMP: prefix of the files its requests are written to, numbered (to measure the prompts, in tokens, with the server).
 */
const baseUrl = env.EVAL_BASE_URL?.replace(/\/$/, "");
const key = env.OPENROUTER_API_KEY ?? (baseUrl ? "local" : undefined);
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
const streamChat = vi.hoisted(() => ({ calls: 0, max: Infinity }));
vi.mock("../src/openrouter", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/openrouter")>();
  return {
    ...actual,
    streamChat: (...args: Parameters<typeof actual.streamChat>) => {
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
vi.mock("../src/mcp", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/mcp")>();
  if (process.env.EVAL_LITE !== "1") return actual;
  const maxChars = Number(process.env.EVAL_LITE_RESULT_CHARS ?? 3000);
  const toolChars = Number(process.env.EVAL_LITE_TOOL_CHARS ?? 200);
  const paramChars = Number(process.env.EVAL_LITE_PARAM_CHARS ?? 100);
  const onlyTools = process.env.EVAL_LITE_TOOLS?.split(",").map((t) => t.trim());
  const required = (process.env.EVAL_LITE_REQUIRE?.split(",") ?? []).map((r) => r.trim().split("."));
  const firstSentence = (text: string | undefined, max: number) => {
    const flat = (text ?? "").replace(/\s+/g, " ").trim();
    // the end of the first sentence: not the colon of "true: ..." nor the period of "e.g."
    const end = flat.search(/(?<!\b(?:e\.g|i\.e|etc))\.(\s|$)/);
    const sentence = end > 0 ? flat.slice(0, end + 1) : flat;
    return sentence.length > max ? `${sentence.slice(0, max - 1)}…` : sentence;
  };
  const DROPPED = new Set(["pageCursor", "cursor", ...(process.env.EVAL_LITE_DROP?.split(",").map((p) => p.trim()) ?? [])]);
  type Schema = { properties?: Record<string, { description?: string }>; required?: string[] };
  return {
    ...actual,
    modelTools: (mcp: Parameters<typeof actual.modelTools>[0]) =>
      actual
        .modelTools(mcp)
        .filter((tool) => !onlyTools || onlyTools.includes(tool.function.name))
        .map((tool) => {
          const schema = tool.function.parameters as Schema;
          const properties = Object.fromEntries(
            Object.entries(schema.properties ?? {})
              .filter(([name]) => !DROPPED.has(name))
              .map(([name, p]) => [name, { ...p, description: firstSentence(p.description, paramChars) }]),
          );
          return {
            ...tool,
            function: {
              ...tool.function,
              description: firstSentence(tool.function.description, toolChars),
              parameters: {
                ...schema,
                properties,
                required: [
                  ...(schema.required ?? []),
                  ...required.filter(([t, p]) => t === tool.function.name && p in properties).map(([, p]) => p),
                ],
              },
            },
          };
        }),
    resultText: (result: Parameters<typeof actual.resultText>[0]) => {
      const text = actual.resultText(result);
      return text.length > maxChars ? `${text.slice(0, maxChars)}\n[truncated]` : text;
    },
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
  const scenarios = SCENARIOS.filter((s) => !only || only.includes(s.id));
  return models.flatMap((model) => scenarios.map((s) => ({ model, scenario: s.id })));
}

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
  const message = { role: "user", content: [{ type: "text", text: scenario.prompt }] } as unknown as ThreadMessage;
  const options = { messages: [message], abortSignal: new AbortController().signal } as unknown as ChatModelRunOptions;
  const before = streamChat.calls;
  let last: ChatModelRunResult | undefined;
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
          const checks = evaluate(record, scenario.expect);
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
    const name = `eval/results/${new Date().toISOString().replaceAll(":", "-").slice(0, 19)}`;
    writeFileSync(`${name}.json`, JSON.stringify(runs.map(({ scenario, ...run }) => ({ ...run, scenario: scenario.id })), null, 2));
    writeFileSync(`${name}.md`, report(runs, mcpUrl));
    console.log(`Report: web/${name}.md (${streamChat.calls} model calls)`);
    // the scores are those of the models of OpenRouter, from which the chat chooses: not of the local ones
    if (baseUrl) return;
    const scores = JSON.parse(readFileSync(SCORES_FILE, "utf8"));
    writeFileSync(SCORES_FILE, `${JSON.stringify(mergeScores(scores, runs, today, SCENARIOS.map((s) => s.id)), null, 2)}\n`);
    console.log(`Scores: web/${SCORES_FILE}`);
  });
});
