import { mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { CallToolResult } from "@modelcontextprotocol/client";
import { describe, expect, it } from "vitest";
import { ToolCache } from "./toolCache";

const text = (t: string, isError = false): CallToolResult => ({ content: [{ type: "text", text: t }], ...(isError ? { isError } : {}) });

describe("ToolCache", () => {
  const path = () => join(mkdtempSync(join(tmpdir(), "tool-cache-")), "cache.jsonl");

  it("calls once the same tool with the same arguments, in any order, and keeps them for the next generation", async () => {
    const file = path();
    const start = new Date("2026-12-10T08:00:00Z");
    const first = new ToolCache(file, start);
    let calls = 0;
    const call = async () => text(`result ${++calls}`);
    await first.get("departures", { stop: "Nantes", language: "fr" }, call, () => true);
    expect((await first.get("departures", { language: "fr", stop: "Nantes" }, call, () => true)).content).toEqual(text("result 1").content);
    expect(calls).toBe(1);

    const asked = first.at;
    const next = new ToolCache(file, new Date("2026-12-12T08:00:00Z"));
    expect(next.start).toEqual(start);
    await next.get("departures", { stop: "Nantes", language: "fr" }, call, () => true);
    expect([calls, next.hits, next.misses]).toEqual([1, 1, 0]);
    // the time of the result, not of this generation: the departures of then
    expect(next.at).toEqual(asked);
  });

  it("keeps an old cache, counting the calls with a date asked to the server", async () => {
    const file = path();
    const start = new Date("2026-11-01T08:00:00Z");
    await new ToolCache(file, start).get("server_info", {}, async () => text("v1"), () => true);
    const next = new ToolCache(file, new Date("2027-03-01T08:00:00Z"));
    expect(next.start).toEqual(start);
    expect((await next.get("server_info", {}, async () => text("v2"), () => true)).content).toEqual(text("v1").content);
    await next.get("plan_journey", { from: "A", to: "B", time: "2026-11-02T09:00" }, async () => text("1. A → B"), () => true);
    await next.get("departures", { stop: "A" }, async () => text("- 09:00"), () => true);
    expect([next.misses, next.datedMisses]).toEqual([2, 1]);
  });

  it("does not keep a result refused, nor the shapes of the itineraries", async () => {
    const file = path();
    const cache = new ToolCache(file);
    await cache.get("server_info", {}, async () => text("unreachable", true), (r) => !r.isError);
    await cache.get(
      "plan_journey",
      { from: "A", to: "B" },
      async () => ({
        ...text("1. A → B"),
        structuredContent: { itineraries: [{ startTime: "s", endTime: "e", durationSeconds: 60, legs: [{ from: { tz: "Europe/Paris" }, polyline: "x".repeat(1000) }] }] },
      }),
      () => true,
    );
    const lines = readFileSync(file, "utf8").trim().split("\n");
    expect(lines).toHaveLength(2);
    expect(JSON.parse(lines[1]).result.structuredContent).toEqual({ itineraries: [{ startTime: "s", endTime: "e", durationSeconds: 60, legs: [{ from: { tz: "Europe/Paris" } }] }] });
  });
});
