import { describe, expect, it } from "vitest";
import type { RunRecord } from "./checks";
import { daysBetween, movedCalls, referenceCalls, resultsDay, type ResultRun } from "./reference";

const record = (stop: string, error?: string): RunRecord => ({
  calls: [{ tool: "departures", args: { stop }, isError: false, result: "ok" }],
  answer: "Done",
  complete: true,
  steps: 2,
  error,
});
const run = (model: string, scenario: string, stop: string, callsOk: boolean, error?: string): ResultRun => ({
  model,
  scenario,
  record: record(stop, error),
  checks: [
    { label: "departures: Lyon", ok: callsOk, kind: "call" },
    { label: "answered", ok: false, kind: "answer" },
  ],
});

describe("referenceCalls", () => {
  it("the calls of the first run whose calls passed, whatever its answer", () => {
    const references = referenceCalls([run("a", "s1", "X", false), run("b", "s1", "Lyon", true), run("c", "s1", "Lyon Part-Dieu", true)]);
    expect(references.get("s1")).toEqual([{ tool: "departures", args: { stop: "Lyon" } }]);
  });

  it("those of the model given first, none without a run passing, nor from a run ended by an error", () => {
    const references = referenceCalls([run("a", "s1", "Lyon", true), run("b", "s1", "Lyon Part-Dieu", true), run("a", "s2", "X", false), run("a", "s3", "Y", true, "rate limited")], "b");
    expect(references.get("s1")).toEqual([{ tool: "departures", args: { stop: "Lyon Part-Dieu" } }]);
    expect(references.has("s2")).toBe(false);
    expect(references.has("s3")).toBe(false);
  });
});

describe("movedCalls", () => {
  it("moves the dates of the calls by days, across a year, the other arguments kept", () => {
    const calls = [{ tool: "plan_journey", args: { from: "Paris", to: "Lyon", time: "2026-12-31T08:00", until: "2026-12-31T23:59", arriveBy: true } }];
    expect(movedCalls(calls, 2)).toEqual([{ tool: "plan_journey", args: { from: "Paris", to: "Lyon", time: "2027-01-02T08:00", until: "2027-01-02T23:59", arriveBy: true } }]);
    expect(movedCalls(calls, 0)).toEqual(calls);
  });

  it("the day of a results file, and the days between two days", () => {
    expect(resultsDay("eval/results/2026-12-31T08-12-40.json")).toBe("2026-12-31");
    expect(resultsDay("reference.json")).toBeNull();
    expect(daysBetween("2026-12-30", "2027-01-02")).toBe(3);
  });
});
