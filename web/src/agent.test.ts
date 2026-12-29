import { describe, expect, it, vi } from "vitest";
import type { ThreadAssistantMessagePart, ThreadMessage } from "@assistant-ui/react";
import {
  assistantMessages,
  liteHistory,
  parseArguments,
  questionContext,
  setViewContext,
  systemPrompt,
  toChatMessages,
  withContext,
  withoutToolCalls,
} from "./agent";
import type { ChatMessage } from "./openrouter";
import { BROWSER_PROFILE, liteResult } from "./lite";

const result = (text: string) => ({ content: [{ type: "text", text }] });

describe("assistantMessages", () => {
  it("turns text, tool calls and the final answer into assistant + tool messages, in order", () => {
    const parts = [
      { type: "text", text: "Looking up." },
      { type: "tool-call", toolCallId: "c1", toolName: "departures", args: { stop: "Lyon" }, argsText: "", result: result("12:04 TER") },
      { type: "tool-call", toolCallId: "c2", toolName: "search_places", args: {}, argsText: "", result: result("Lyon Part-Dieu") },
      { type: "text", text: "Next train at 12:04." },
    ] as unknown as ThreadAssistantMessagePart[];

    expect(assistantMessages(parts)).toEqual([
      {
        role: "assistant",
        content: "Looking up.",
        tool_calls: [
          { id: "c1", type: "function", function: { name: "departures", arguments: '{"stop":"Lyon"}' } },
          { id: "c2", type: "function", function: { name: "search_places", arguments: "{}" } },
        ],
      },
      { role: "tool", tool_call_id: "c1", content: "12:04 TER" },
      { role: "tool", tool_call_id: "c2", content: "Lyon Part-Dieu" },
      { role: "assistant", content: "Next train at 12:04." },
    ]);
  });

  it("gives an interrupted tool call a placeholder result, as every tool call needs one", () => {
    const parts = [
      { type: "tool-call", toolCallId: "c1", toolName: "departures", args: {}, argsText: "" },
    ] as unknown as ThreadAssistantMessagePart[];
    expect(assistantMessages(parts)[1]).toEqual({ role: "tool", tool_call_id: "c1", content: "No result (interrupted)." });
  });

  it("truncates long tool results", () => {
    const parts = [
      { type: "tool-call", toolCallId: "c1", toolName: "t", args: {}, argsText: "", result: result("x".repeat(20_000)) },
    ] as unknown as ThreadAssistantMessagePart[];
    const tool = assistantMessages(parts)[1] as { content: string };
    expect(tool.content.length).toBeLessThan(13_000);
    expect(tool.content.endsWith("[truncated]")).toBe(true);
  });
});

describe("toChatMessages", () => {
  it("keeps user text and converts assistant turns", () => {
    const messages = [
      { role: "user", content: [{ type: "text", text: "Hi" }] },
      { role: "assistant", content: [{ type: "text", text: "Hello" }] },
    ] as unknown as ThreadMessage[];
    expect(toChatMessages(messages)).toEqual([
      { role: "user", content: "Hi" },
      { role: "assistant", content: "Hello" },
    ]);
  });
});

describe("withoutToolCalls", () => {
  it("turns the tool calls and their results into text", () => {
    const call = (id: string, name: string, args: string) => ({ id, type: "function" as const, function: { name, arguments: args } });
    const chat: ChatMessage[] = [
      { role: "system", content: "System." },
      { role: "user", content: "Paris to Versailles?" },
      { role: "assistant", content: "Let me search.", tool_calls: [call("a", "search_places", '{"text":"Versailles"}'), call("b", "explore_area", "")] },
      { role: "tool", tool_call_id: "a", content: "Versailles (48.8,2.13)" },
      { role: "tool", tool_call_id: "b", content: "12 stops" },
      { role: "assistant", content: null, tool_calls: [call("c", "plan_journey", '{"to":"48.8,2.13"}')] },
      { role: "tool", tool_call_id: "c", content: "3 itineraries" },
    ];

    expect(withoutToolCalls(chat)).toEqual([
      { role: "system", content: "System." },
      { role: "user", content: "Paris to Versailles?" },
      { role: "assistant", content: 'Let me search.\n[tool call] search_places {"text":"Versailles"}\n[tool call] explore_area {}' },
      { role: "user", content: "[tool result] search_places:\nVersailles (48.8,2.13)\n\n[tool result] explore_area:\n12 stops" },
      { role: "assistant", content: '[tool call] plan_journey {"to":"48.8,2.13"}' },
      { role: "user", content: "[tool result] plan_journey:\n3 itineraries" },
    ]);
    // the chat itself is unchanged
    expect(chat[3]).toEqual({ role: "tool", tool_call_id: "a", content: "Versailles (48.8,2.13)" });
  });
});

describe("parseArguments", () => {
  it("parses a JSON object, and falls back to {} on empty, invalid or non-object arguments", () => {
    expect(parseArguments('{"stop":"Lyon","count":3}')).toEqual({ stop: "Lyon", count: 3 });
    expect(parseArguments("")).toEqual({});
    expect(parseArguments('{"stop":')).toEqual({});
    expect(parseArguments("[1]")).toEqual({});
  });
});

describe("systemPrompt", () => {
  it("is the same from one question to the next: no date, position or view context", () => {
    setViewContext("c1", "Selected stop: Bellecour");
    const prompt = systemPrompt("Server instructions.");
    expect(prompt).toContain("Server instructions.");
    expect(prompt).not.toContain("Current date");
    expect(prompt).not.toContain("Bellecour");
    setViewContext("c1", null);
    expect(systemPrompt("Server instructions.")).toBe(prompt);
  });
});

describe("questionContext", () => {
  it("gives the date, and the context sent by the views", () => {
    setViewContext("c1", "Selected stop: Bellecour");
    const context = questionContext(new Date("2026-10-10T08:00:00Z"), null);
    expect(context).toMatch(/^\[Current date and time: 2026-10-10T08:00:00.000Z .*Selected stop: Bellecour\]$/s);
    setViewContext("c1", null);
    expect(questionContext(new Date(), null)).not.toContain("Bellecour");
  });

  it("tells the days of today and tomorrow", () => {
    expect(questionContext(new Date("2026-12-12T12:00:00Z"), null)).toContain("Today: Saturday 2026-12-12, tomorrow: Sunday 2026-12-13.");
  });

  it("tells tomorrow when the clocks change: a day of 25 or 23 hours", () => {
    const resolved = Intl.DateTimeFormat().resolvedOptions();
    const zone = vi.spyOn(Intl.DateTimeFormat.prototype, "resolvedOptions").mockReturnValue({ ...resolved, timeZone: "Europe/Paris" });
    try {
      // 00:30 then 23:30 in Paris
      expect(questionContext(new Date("2026-10-24T22:30:00Z"), null)).toContain("Today: Sunday 2026-10-25, tomorrow: Monday 2026-10-26.");
      expect(questionContext(new Date("2027-03-27T22:30:00Z"), null)).toContain("Today: Saturday 2027-03-27, tomorrow: Sunday 2027-03-28.");
    } finally {
      zone.mockRestore();
    }
  });

  it("gives the position of the user when shared", () => {
    const context = questionContext(new Date(), { lat: 45.760512, lon: 4.859734, accuracy: 35.4 });
    expect(context).toContain("Current position of the user: 45.7605,4.8597 (accuracy 35 m).");
    expect(questionContext(new Date(), null)).not.toContain("position of the user");
  });

  it("gives the language of the interface", () => {
    expect(questionContext(new Date(), null, "fr")).toContain("Language of the user interface: French (fr).");
  });
});

describe("withContext", () => {
  it("puts the context before the last user message only", () => {
    const chat = withContext(
      [
        { role: "system", content: "s" },
        { role: "user", content: "a" },
        { role: "assistant", content: "b" },
        { role: "user", content: "c" },
        { role: "assistant", content: "d" },
      ],
      "[ctx]",
    );
    expect(chat.map((m) => m.content)).toEqual(["s", "a", "b", "[ctx]\n\nc", "d"]);
  });
});

describe("liteHistory", () => {
  it("leaves out the questions without an answer, stopped by the user", () => {
    const question = (content: string) => ({ role: "user" as const, content });
    const answer = { role: "assistant" as const, content: "At 12:04." };

    expect(liteHistory([question("Next trains?"), answer, question("Where in 30 minutes?"), question("Departures?")])).toEqual([
      question("Next trains?"),
      answer,
      question("Departures?"),
    ]);
  });

  it("keeps the earlier exchanges, their tool results cut to the browser profile", () => {
    const call = { id: "c1", type: "function" as const, function: { name: "departures", arguments: '{"stop":"Lyon"}' } };
    const long = ["Departures from Lyon:", ...Array.from({ length: 200 }, (_, i) => `- 12:${i % 60} T${i}`)].join("\n");
    const chat = liteHistory([
      { role: "user", content: "Next departures from Lyon" },
      { role: "assistant", content: null, tool_calls: [call] },
      { role: "tool", tool_call_id: "c1", content: long },
      { role: "assistant", content: "T1 at 12:04." },
      { role: "user", content: "paris nantes" },
    ]);
    expect(chat.map((m) => m.role)).toEqual(["user", "assistant", "tool", "assistant", "user"]);
    expect(chat[2].content).toBe(liteResult(long, BROWSER_PROFILE));
    expect((chat[2].content as string).length).toBeLessThan(long.length);
    expect(chat[4]).toEqual({ role: "user", content: "paris nantes" });
  });
});
