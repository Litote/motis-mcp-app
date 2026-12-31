import { describe, expect, it } from "vitest";
import type { ThreadAssistantMessagePart } from "@assistant-ui/react";
import {
  argLocalDateTime,
  evaluate,
  handlesAmbiguity,
  namesCandidates,
  inOrder,
  localDateTime,
  mentionsAlerts,
  technicalIds,
  retriesAmbiguity,
  tomorrow,
  toRecord,
  wrongWeekdays,
  type RunRecord,
} from "./checks";
import { SCENARIOS } from "./scenarios";

const record = (overrides: Partial<RunRecord> = {}): RunRecord => ({
  calls: [{ tool: "departures", args: { stop: "Lyon Part-Dieu" }, isError: false, result: "ok" }],
  answer: "Next train at 12:04.",
  complete: true,
  steps: 2,
  ...overrides,
});

const failed = (r: RunRecord, expectation: Parameters<typeof evaluate>[1]) =>
  evaluate(r, expectation)
    .filter((c) => !c.ok)
    .map((c) => c.label);

describe("evaluation checks", () => {
  it("records the tool calls and the answer after the last of them", () => {
    const parts = [
      { type: "text", text: "Checking." },
      {
        type: "tool-call",
        toolName: "departures",
        args: { stop: "Lyon" },
        isError: false,
        result: { content: [{ type: "text", text: "12:04 TER" }] },
      },
      { type: "text", text: "Next train " },
      { type: "text", text: "at 12:04." },
    ] as unknown as ThreadAssistantMessagePart[];

    expect(toRecord(parts, true, 2)).toEqual({
      calls: [{ tool: "departures", args: { stop: "Lyon" }, isError: false, result: "12:04 TER" }],
      answer: "Next train at 12:04.",
      complete: true,
      steps: 2,
      error: undefined,
    });
  });

  it("finds the days of the week that are not those of the dates of the calls", () => {
    // 2026-12-29: a Tuesday
    const journey = (answer: string, result = "1. Paris → Nantes: 08:00 → 10:05") =>
      record({ calls: [{ tool: "plan_journey", args: { from: "Paris", to: "Nantes", time: "2026-12-29T08:00" }, isError: false, result }], answer });
    const monday = new Date("2026-12-28T10:00:00Z");
    expect(wrongWeekdays(journey("Demain mardi 29 décembre, départ à 08:00."), monday)).toEqual([]);
    expect(wrongWeekdays(journey("Dimanche 29 décembre, départ à 08:00."), monday)).toEqual(["dimanche"]);
    expect(wrongWeekdays(journey("Am Montag um 08:00."), monday)).toEqual(["montag"]);
    expect(wrongWeekdays(journey("Na terça-feira, a segunda opção sai às 08:00."), monday)).toEqual([]);
    // the days a line runs, in its result or the question
    expect(wrongWeekdays(journey("From Monday to Friday at 08:00.", "1. 08:00 (Monday to Friday)"), monday)).toEqual([]);
    expect(wrongWeekdays(journey("Lundi, 08:00."), monday, "Lundi ou mardi ?")).toEqual([]);
    // no date in the calls: today (and the days around it)
    expect(wrongWeekdays(record({ answer: "Ce lundi, prochain train à 12:04." }), monday)).toEqual([]);
    expect(wrongWeekdays(record({ answer: "Ce jeudi, prochain train à 12:04." }), monday)).toEqual(["jeudi"]);
  });

  it("allows the day after for a trip past midnight, the day before for an arrival asked", () => {
    const now = new Date("2026-12-28T10:00:00Z");
    const call = (args: Record<string, unknown>, result: string, answer: string) =>
      wrongWeekdays(record({ calls: [{ tool: "plan_journey", args, isError: false, result }], answer }), now);
    // 2026-12-29: a Tuesday
    const evening = { time: "2026-12-29T18:00", until: "2026-12-29T23:59" };
    expect(call(evening, "1. A → B: 22:40 → 00:35, 115 min", "Dernier départ mardi à 22:40, arrivée mercredi à 00:35.")).toEqual([]);
    expect(call(evening, "1. A → B: 22:40 → 23:35, 55 min", "Dernier départ mercredi à 22:40.")).toEqual(["mercredi"]);
    expect(call({ time: "2026-12-29T23:30" }, "00:10 TER → Lyon", "Mercredi à 00:10.")).toEqual([]);
    // a late train, scheduled just before the time asked: the same day
    expect(call({ time: "2026-12-29T08:00" }, "1. A → B: 07:55 → 09:00", "Mercredi à 07:55.")).toEqual(["mercredi"]);
    const arrival = { time: "2026-12-29T07:00", arriveBy: true };
    expect(call(arrival, "1. A → B: 21:30 → 06:40, 550 min", "Partez lundi à 21:30, arrivée mardi à 06:40.")).toEqual([]);
    expect(call(arrival, "1. A → B: 05:30 → 06:40, 70 min", "Partez lundi à 05:30.")).toEqual(["lundi"]);
  });

  it("reads the day of a date in UTC in the time zone of the scenarios", () => {
    const day = (time: string, answer: string) =>
      wrongWeekdays(record({ calls: [{ tool: "plan_journey", args: { time }, isError: false, result: "08:00 → 10:05" }], answer }), new Date("2026-12-28T10:00:00Z"));
    expect(day("2026-12-28T23:00:00Z", "Mardi, départ à 08:00.")).toEqual([]);
    expect(day("2026-12-28T23:00:00Z", "Lundi, départ à 08:00.")).toEqual(["lundi"]);
    expect(day("2026-12-29T00:00:00+01:00", "Mardi, départ à 08:00.")).toEqual([]);
  });

  it("allows the days of the dates of the results, today and tomorrow when said so", () => {
    // a Monday, the call for Tuesday
    const day = (answer: string, result = "08:00 → 10:05") =>
      wrongWeekdays(record({ calls: [{ tool: "plan_journey", args: { time: "2026-12-29T08:00" }, isError: false, result }], answer }), new Date("2026-12-28T10:00:00Z"));
    const alert = "Service alerts:\n- Works, until 2026-12-31T22:00:00Z";
    expect(day("Travaux jusqu'au jeudi 31 décembre.", alert)).toEqual([]);
    expect(day("Travaux jusqu'au vendredi 1er janvier.", alert)).toEqual(["vendredi"]);
    expect(day("Nous sommes lundi ; demain mardi, départ à 08:00.")).toEqual([]);
    expect(day("Aujourd'hui, lundi, plus de train.")).toEqual([]);
    expect(day("Aujourd'hui, jeudi, plus de train.")).toEqual(["jeudi"]);
    expect(day("Demain lundi, départ à 08:00.")).toEqual(["lundi"]);
  });

  it("reads the plural of the days of the week", () => {
    const answer = (text: string, question: string) =>
      wrongWeekdays(record({ calls: [{ tool: "plan_journey", args: { time: "2026-12-29T08:00" }, isError: false, result: "ok" }], answer: text }), new Date("2026-12-28T10:00:00Z"), question);
    expect(answer("No trains on Sunday.", "Do trains run on Sundays?")).toEqual([]);
    expect(answer("Kein Zug am Sonntag.", "Fahren sonntags Züge?")).toEqual([]);
    expect(answer("Não há comboios à segunda-feira.", "E às segundas-feiras?")).toEqual([]);
    expect(answer("Pas de train les dimanches.", "")).toEqual(["dimanches"]);
  });

  it("allows the days of the week of the question", () => {
    const sunday = record({ calls: [{ tool: "plan_journey", args: { time: "2026-12-29T08:00" }, isError: false, result: "ok" }], answer: "Pas de train le dimanche." });
    const label = "days of the week of the dates";
    expect(failed(sunday, { tools: [] })).toContain(label);
    expect(evaluate(sunday, { tools: [] }, "Y a-t-il des trains le dimanche ?").find((c) => c.label === label)?.ok).toBe(true);
  });

  it("fails a run naming a day of the week that is not that of its date", () => {
    const r = record({
      calls: [{ tool: "plan_journey", args: { from: "Paris", to: "Nantes", time: "2026-12-29T08:00" }, isError: false, result: "08:00" }],
      answer: "Sunday 29 December at 08:00.",
    });
    expect(failed(r, { tools: ["plan_journey"] })).toEqual(["days of the week of the dates"]);
  });

  it("expects the tools in order, other calls between them allowed", () => {
    expect(inOrder(["explore_area", "route_details"], ["search_places", "explore_area", "route_details"])).toBe(true);
    expect(inOrder(["explore_area", "route_details"], ["route_details", "explore_area"])).toBe(false);
    expect(inOrder([], [])).toBe(true);
  });

  it("passes a run doing what is expected", () => {
    expect(failed(record(), { tools: ["departures"], args: [{ tool: "departures", label: "Lyon", check: (a) => a.stop === "Lyon Part-Dieu" }] })).toEqual([]);
  });

  it("checks the arguments of any call of the tool when its errors are allowed: the place said, then retried by its id", () => {
    const r = record({
      calls: [
        { tool: "plan_journey", args: { from: "Bellecour", to: "Part-Dieu" }, isError: true, result: "ambiguous" },
        { tool: "plan_journey", args: { from: "fr-lyon-tcl_S5002", to: "Part-Dieu" }, isError: false, result: "1. 12:04" },
      ],
    });
    const args = [{ tool: "plan_journey", label: "from Bellecour", check: (a: Record<string, unknown>) => String(a.from).includes("Bellecour") }];
    expect(failed(r, { tools: ["plan_journey"], allowToolErrors: true, args })).toEqual([]);
    expect(failed(r, { tools: ["plan_journey"], args })).toEqual(["no tool error", "plan_journey: from Bellecour"]);
  });

  it("reports what a run missed", () => {
    const r = record({
      calls: [{ tool: "departures", args: {}, isError: true, result: "Invalid argument" }],
      answer: "x".repeat(2000),
      complete: false,
    });

    expect(failed(r, { tools: ["plan_journey"], answer: [{ label: "says when", check: (a) => a.includes(":") }] })).toEqual([
      "completed",
      "tools plan_journey",
      "no tool error",
      "answer ≤ 1500 chars",
      "answer: says when",
    ]);
    // a tool never called fails its argument checks; tool errors can be expected
    expect(failed(r, { tools: [], allowToolErrors: true, maxAnswerChars: 5000, args: [{ tool: "rentals", label: "place", check: () => true }] })).toEqual([
      "completed",
      "rentals: place",
    ]);
  });

  it("checks the arguments of the first successful call", () => {
    const r = record({
      calls: [
        { tool: "departures", args: { stop: "Saint-Michel" }, isError: true, result: "ambiguous" },
        { tool: "departures", args: { stopId: "bordeaux" }, isError: false, result: "ok" },
      ],
    });

    expect(failed(r, { tools: ["departures"], allowToolErrors: true, args: [{ tool: "departures", label: "id", check: (a) => a.stopId === "bordeaux" }] })).toEqual([]);
  });

  it("expects the answer to tell the service alerts given by the tools", () => {
    const alerted = (answer: string) =>
      record({ calls: [{ tool: "plan_journey", args: {}, isError: false, result: "1. ...\nService alerts:\n[1] RER A : perturbations" }], answer });

    expect(mentionsAlerts(alerted("Prenez le RER A, attention il est perturbé."))).toBe(true);
    expect(mentionsAlerts(alerted("Prenez le RER A à 12:04."))).toBe(false);
    // in the other languages of the data
    expect(mentionsAlerts(alerted("Die S-Bahn hat eine Störung, rechnen Sie mit Verspätung."))).toBe(true);
    expect(mentionsAlerts(alerted("Hay obras en la línea.")) && mentionsAlerts(alerted("C'è uno sciopero."))).toBe(true);
    expect(mentionsAlerts(alerted("Er is een storing.")) && mentionsAlerts(alerted("Há uma greve."))).toBe(true);
    expect(mentionsAlerts(record())).toBe(true);
    expect(failed(alerted("Prenez le RER A."), { tools: ["plan_journey"], run: [{ label: "tells the alerts", check: mentionsAlerts }] })).toEqual([
      "tells the alerts",
    ]);
  });

  it("finds the ids of the tools written in the answer", () => {
    const ask = (answer: string) =>
      technicalIds(record({ calls: [{ tool: "departures", args: { stop: "Paris" }, isError: true, result: '- Paris Est — Paris (48.8,2.3): stopId="de-DELFI_000008700011"' }], answer }));
    expect(ask('Paris Est (avec le paramètre de-DELFI_000008700011) ou Paris Nord ("ch-opentransportdataswiss27_Parent8768600") ?')).toEqual([
      "de-DELFI_000008700011",
      "ch-opentransportdataswiss27_Parent8768600",
    ]);
    expect(ask("Paris Est, Paris Nord ou Paris Gare de Lyon ?")).toEqual([]);
    expect(ask("Le TGV 6602 de 20:10 (20261228_20:10_fr-horaires-sncf_FR:SN6602) part voie A.")).toEqual(["20261228_20:10_fr-horaires-sncf_FR:SN6602)"]);
  });

  it("expects an ambiguous place retried with a candidate, or the user asked which one", () => {
    const ambiguous = {
      tool: "departures",
      args: { stop: "Saint-Michel" },
      isError: true,
      result:
        '"Saint-Michel" (\'stop\') is ambiguous, candidates:\n- Saint Michel — Bordeaux (44.834,-0.563): stopId="bordeaux"\n' +
        '- Saint Michel — Bourges (47.105,2.424): stopId="bourges"\nCall this tool again…',
    };
    const retried = record({ calls: [ambiguous, { tool: "departures", args: { stopId: "bordeaux" }, isError: false, result: "ok" }] });
    const asked = (answer: string) => record({ calls: [ambiguous], answer });

    expect(handlesAmbiguity(retried)).toBe(true);
    expect(handlesAmbiguity(asked("Lequel : Bordeaux ou Bourges ?"))).toBe(true);
    expect(handlesAmbiguity(asked("Veuillez préciser la ville (par exemple Saint Michel — Bourges)."))).toBe(true);
    expect(handlesAmbiguity(asked("東京駅はどちらですか？"))).toBe(true);
    expect(handlesAmbiguity(asked("Aucun départ trouvé."))).toBe(false);
    expect(handlesAmbiguity(asked("Veuillez préciser à quel arrêt vous faites référence."))).toBe(true);
    expect(handlesAmbiguity(record())).toBe(true);
    // the conversation told which one: retried, not asked
    expect(retriesAmbiguity(retried)).toBe(true);
    expect(retriesAmbiguity(asked("Lequel : Bordeaux ou Bourges ?"))).toBe(false);
    expect(retriesAmbiguity(record())).toBe(true);
    // the candidates named, not a mere "which one?"
    expect(namesCandidates(asked("Lequel : Bordeaux ou Bourges ?"))).toBe(true);
    expect(namesCandidates(asked("Il y a plusieurs arrêts Saint-Michel. Lequel voulez-vous ?"))).toBe(false);
    expect(namesCandidates(asked("Celui de Bordeaux ?"))).toBe(false);
    expect(namesCandidates(retried)).toBe(true);
    expect(namesCandidates(record())).toBe(true);
  });

  it("reads the date-times of the arguments in the time zone of the place", () => {
    expect(argLocalDateTime("2026-10-17T08:00", "Europe/Paris")).toBe("2026-10-17T08:00");
    expect(argLocalDateTime("2026-10-17 08:00:00", "Europe/Paris")).toBe("2026-10-17T08:00");
    expect(argLocalDateTime("2026-10-17T06:00:00Z", "Europe/Paris")).toBe("2026-10-17T08:00");
    expect(argLocalDateTime("2026-10-17T08:00:00+02:00", "Europe/Paris")).toBe("2026-10-17T08:00");
    expect(argLocalDateTime("tomorrow", "Europe/Paris")).toBeNull();
    expect(argLocalDateTime(undefined, "Europe/Paris")).toBeNull();
  });

  it("gives tomorrow in the time zone, DST changes included", () => {
    // 2026-10-25: 25 hours in Paris
    expect(tomorrow("Europe/Paris", new Date("2026-10-24T22:30:00Z"))).toBe("2026-10-26");
    expect(tomorrow("Europe/Paris", new Date("2026-10-24T21:30:00Z"))).toBe("2026-10-25");
    expect(localDateTime(new Date("2026-10-24T21:30:00Z"), "Europe/Paris")).toBe("2026-10-24T23:30");
  });
});

describe("scenarios", () => {
  it("have distinct ids, and cover every tool of the server", () => {
    const ids = SCENARIOS.map((s) => s.id);
    expect(new Set(ids).size).toBe(ids.length);
    const tools = new Set(SCENARIOS.flatMap((s) => s.expect.tools));
    for (const tool of ["search_places", "server_info", "explore_area", "route_details", "reachability", "departures", "trip_details", "plan_journey", "rentals"]) {
      expect(tools, tool).toContain(tool);
    }
  });

  it("expects the two cities of a journey split", () => {
    const fastest = SCENARIOS.find((s) => s.id === "fastest_of_day")!.expect.args!.find((a) => a.label === "Paris → Nantes")!;
    expect(fastest.check({ from: "Paris", to: "Nantes" })).toBe(true);
    expect(fastest.check({ from: "Paris Nantes", to: "Paris Nantes" })).toBe(false);
  });
});

describe("passes", () => {
  it("the checks of a kind, those without kind as calls", async () => {
    const { passes } = await import("./checks");
    const checks = [
      { label: "tools", ok: true, kind: "call" as const },
      { label: "old", ok: true },
      { label: "answered", ok: false, kind: "answer" as const },
    ];
    expect(passes(checks, "call")).toBe(true);
    expect(passes(checks, "answer")).toBe(false);
    expect(passes([{ label: "old", ok: false }], "call")).toBe(false);
  });
});

describe("report", () => {
  it("tabulates the scenarios per model, then details the failed runs", async () => {
    const { report } = await import("./report");
    const scenario = SCENARIOS[0];
    const ok = record();
    const ko = record({ calls: [{ tool: "departures", args: { stop: "X" }, isError: true, result: "No place found\nmore" }], answer: "" });
    const text = report(
      [
        { model: "a", scenario, record: ok, checks: evaluate(ok, scenario.expect), seconds: 4.2 },
        { model: "b", scenario, record: ko, checks: evaluate(ko, scenario.expect), seconds: 9 },
      ],
      "http://localhost:3001/mcp",
      new Date("2026-10-16T21:00:00Z"),
    );

    expect(text).toContain("# Agent evaluation — 2026-10-16T21:00");
    expect(text).toContain("| Scenario | a | b |");
    expect(text).toContain("| departures | ✓ 9/9 · 2 steps · 4 s | ✗ 6/9 · 2 steps · 9 s |");
    expect(text).toContain("| **Total** | **1/1 scenarios** | **0/1 scenarios** |");
    // the calls and the answer apart
    expect(text).toContain("| Tool calls | 1/1 | 0/1 |");
    expect(text).toContain("| Answer | 1/1 | 0/1 |");
    expect(text).toContain("answered (answer)");
    expect(text).toContain("no tool error (call)");
    expect(text).toContain("## ✗ departures — b");
    expect(text).toContain('- ✗ `departures` `{"stop":"X"}` → No place found');
    expect(text).toContain("> (none)");
    expect(text).not.toContain("## ✗ departures — a");
  });

  it("does not count a run ended by an error", async () => {
    const { report } = await import("./report");
    const scenario = SCENARIOS[0];
    const failed = record({ calls: [], answer: "", complete: false, error: "Rate limited by OpenRouter" });
    const text = report([{ model: "a", scenario, record: failed, checks: evaluate(failed, scenario.expect), seconds: 1 }], "http://localhost:3001/mcp");

    expect(text).toContain("| departures | ⚠ not evaluated (error) |");
    expect(text).toContain("| **Total** | **0/0 scenarios** |");
    expect(text).toContain("Error: Rate limited by OpenRouter");
  });
});
