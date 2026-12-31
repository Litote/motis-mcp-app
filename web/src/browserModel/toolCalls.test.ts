import { describe, expect, it } from "vitest";
import { MALFORMED, parseOutput, parsePythonCalls, readPythonCalls, streamedText } from "./toolCalls";

describe("toolCalls", () => {
  it("reads the calls of LFM2: strings, numbers, booleans, None, lists", () => {
    const { text, toolCalls } = parseOutput(
      "<|tool_call_start|>[plan_journey(from='Lyon Part-Dieu', to=\"Gare d'Austerlitz\", wheelchair=True, radiusKm=2.5, " +
        "time=None, modes=['TRAM', 'BUS'], language='fr')]<|tool_call_end|><|im_end|>",
    );
    expect(text).toBe("");
    expect(toolCalls).toHaveLength(1);
    expect(toolCalls[0].function.name).toBe("plan_journey");
    expect(JSON.parse(toolCalls[0].function.arguments)).toEqual({
      from: "Lyon Part-Dieu",
      to: "Gare d'Austerlitz",
      wheelchair: true,
      radiusKm: 2.5,
      time: null,
      modes: ["TRAM", "BUS"],
      language: "fr",
    });
    expect(toolCalls[0].id).toMatch(/^call-/);
  });

  it("reads several calls, escapes, and keeps a malformed one with its text", () => {
    expect(parsePythonCalls("[departures(stop='l\\'Isle'), search_places(text='Lyon')]")).toEqual([
      ["departures", { stop: "l'Isle" }],
      ["search_places", { text: "Lyon" }],
    ]);
    const { text, toolCalls } = parseOutput("Je cherche.<|tool_call_start|>[departures(stop='Lyon'<|tool_call_end|>");
    expect(text).toBe("Je cherche.");
    expect(toolCalls.map((c) => [c.function.name, JSON.parse(c.function.arguments)])).toEqual([["departures", { [MALFORMED]: "[departures(stop='Lyon'" }]]);
    // "train nantes angers": no tool of this name, no named arguments
    expect(readPythonCalls("[train(nantes angers)]")).toEqual([["train", { [MALFORMED]: "[train(nantes angers)]" }]]);
    expect(readPythonCalls("nantes angers")).toEqual([["unknown", { [MALFORMED]: "nantes angers" }]]);
  });

  it("leaves out a call that is not closed (token limit, loop), the closed ones kept", () => {
    expect(parseOutput("<|tool_call_start|>[departures(stop='Ly…")).toEqual({ text: "", toolCalls: [] });
    const { text, toolCalls } = parseOutput(
      "Je cherche.<|tool_call_start|>[departures(stop='Lyon')]<|tool_call_end|><|tool_call_start|>[departures(stop='Par",
    );
    expect(text).toBe("Je cherche.");
    expect(toolCalls.map((c) => c.function.arguments)).toEqual(['{"stop":"Lyon"}']);
  });

  it("an answer without call, the special tokens left out", () => {
    expect(parseOutput("Le prochain train part à 17:57.<|im_end|>")).toEqual({ text: "Le prochain train part à 17:57.", toolCalls: [] });
  });

  it("the text streamed: up to the calls, without a special token being written", () => {
    expect(streamedText("Le prochain")).toBe("Le prochain");
    expect(streamedText("Le prochain train.<|im_")).toBe("Le prochain train.");
    expect(streamedText("Je cherche.<|tool_call_start|>[departures(stop='Ly")).toBe("Je cherche.");
  });

  it("reads dicts, tuples, a call without brackets, and refuses the unterminated ones", () => {
    expect(parsePythonCalls("rentals(place={'lat': 48.8, 'lon': 2.3}, modes=('BIKE',), note=\"a\\tb\\n\")")).toEqual([
      ["rentals", { place: { lat: 48.8, lon: 2.3 }, modes: ["BIKE"], note: "a\tb\n" }],
    ]);
    expect(() => parsePythonCalls("[departures(stop='Lyon)]")).toThrow("unterminated string");
    expect(() => parsePythonCalls("[departures(stop=['Lyon'")).toThrow("unterminated");
    expect(() => parsePythonCalls("[departures]")).toThrow("no arguments");
    expect(() => parsePythonCalls("[departures(stop 'Lyon')]")).toThrow("= expected");
    expect(() => parsePythonCalls("[(stop='Lyon')]")).toThrow("unexpected");
  });
});
