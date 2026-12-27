/**
 * Contract of the chat completions with OpenRouter: one request of the agent of the web chat (src/agent.ts, unchanged),
 * as the chat sends it (recommended free model, its fallbacks, the tools of a real MCP server), must be accepted. The
 * unit tests mock fetch: a request OpenRouter refuses (HTTP 400, e.g. too many fallback models) passes them. Run on the pull
 * requests changing the request (.github/workflows/openrouter-contract.yml): `npm run contract`, one free request.
 *
 * Environment: OPENROUTER_API_KEY (required, else skipped), CONTRACT_MCP_URL (default https://errance.litote.org/mcp).
 */
import { describe, expect, it, vi } from "vitest";
import type { ChatModelRunOptions, ThreadMessage } from "@assistant-ui/react";

const key = process.env.OPENROUTER_API_KEY;

vi.mock("../src/config", () => ({
  DEFAULT_TITLE: "MOTIS explorer",
  instanceTitle: () => Promise.resolve("MOTIS explorer"),
  loadConfig: () =>
    Promise.resolve({ mcpUrl: process.env.CONTRACT_MCP_URL ?? "https://errance.litote.org/mcp", sandboxUrl: "", hostOrigins: [] }),
}));
// Node has no window: the chat completions send its origin as HTTP-Referer
vi.stubGlobal("window", { location: new URL("http://localhost:5173/") });
// one model call: the run is stopped once OpenRouter answered it (no tool call, no second model call)
const once = vi.hoisted(() => ({ controller: new AbortController(), calls: 0, model: undefined as string | undefined }));
vi.mock("../src/openrouter", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/openrouter")>();
  return {
    ...actual,
    streamChat: async (...args: Parameters<typeof actual.streamChat>) => {
      once.calls++;
      try {
        const result = await actual.streamChat(...args);
        once.model = result.model;
        return result;
      } finally {
        once.controller.abort();
      }
    },
  };
});

const { createAgent } = await import("../src/agent");
const { freeFallbackModels, getFreeQuota, listModels, OpenRouterError, recommendedModel } = await import("../src/openrouter");

/** Not a fault of the request: the free model is rate limited, or OpenRouter (or its provider) failed. */
function unavailable(status: number): boolean {
  return status === 429 || status >= 500;
}

/** Shown as a warning of the GitHub Actions run, not only in the vitest output. */
function warn(message: string): void {
  console.warn(process.env.GITHUB_ACTIONS ? `::warning::${message}` : message);
}

describe.skipIf(!key)("OpenRouter contract", () => {
  it("accepts a request of the chat with a free model and its fallbacks", async ({ skip }) => {
    const quota = await getFreeQuota(key!);
    if (quota && quota.remaining < 1) {
      warn("OpenRouter contract not checked: no free request left today");
      skip();
    }
    const listed = await listModels();
    const model = recommendedModel(listed);
    const fallbacks = freeFallbackModels(model, listed);
    console.log(`model: ${model}, fallbacks: ${fallbacks.join(", ") || "none"}`);
    // without fallbacks, the `models` array of OpenRouter is not sent: the request of the chat is not fully checked
    expect(fallbacks.length, "free fallback models of the recommended model").toBeGreaterThan(0);

    const agent = createAgent({ key: () => key!, model: () => model, fallbackModels: () => fallbacks });
    const message = { role: "user", content: [{ type: "text", text: "Reply with the single word OK." }] } as unknown as ThreadMessage;
    const options = { messages: [message], abortSignal: once.controller.signal } as unknown as ChatModelRunOptions;
    try {
      for await (const _ of agent.run(options) as AsyncGenerator<unknown>) {
        // the answer itself is not checked: the evaluation does (eval/README.md)
      }
    } catch (e) {
      if (e instanceof OpenRouterError && unavailable(e.status)) {
        warn(`OpenRouter contract not checked: HTTP ${e.status}, ${e.message}`);
        skip();
      }
      // stopped after the model call (tool calls asked for): the request was accepted
      if (!(e instanceof Error && e.name === "AbortError" && once.model !== undefined)) throw e;
    }
    expect(once.calls).toBe(1);
    console.log(`answered by: ${once.model ?? "unknown"}`);
  });
});
