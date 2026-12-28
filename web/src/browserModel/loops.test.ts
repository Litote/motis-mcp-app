import { describe, expect, it } from "vitest";
import { cutLoop, endsInLoop } from "./loops";

const looping = "Die Fahrt um 10:40 Uhr" + " um 10:43 Uhr".repeat(40);

describe("endsInLoop", () => {
  it("finds a piece repeated at the end of the text", () => {
    expect(endsInLoop(looping)).toBe(true);
    expect(endsInLoop("Les départs : 16:30, 16:38, 16:40" + ", 19:38".repeat(7))).toBe(true);
  });

  it("keeps the texts that do not loop", () => {
    expect(endsInLoop("Les départs : 16:30, 16:38, 16:40, 16:45, 17:00, 17:05, 17:10, 17:15, 17:20.")).toBe(false);
    expect(endsInLoop(", 19:38".repeat(6))).toBe(false);
    expect(endsInLoop("| a | b |\n|---|---|")).toBe(false);
    expect(endsInLoop(`| Départ | Arrivée |\n|${"-".repeat(80)}|${"-".repeat(80)}|`)).toBe(false);
    expect(endsInLoop("|" + " --- |".repeat(12))).toBe(false);
    expect(endsInLoop('<|tool_call_start|>[departures(stop="Lyon", language="fr")]<|tool_call_end|>')).toBe(false);
  });
});

describe("cutLoop", () => {
  it("cuts the text after the first piece repeated", () => {
    expect(cutLoop(looping)).toBe("Die Fahrt um 10:40 Uhr um 10:43…");
    expect(cutLoop("Départs : 18:45, 19:00" + ", 19:38".repeat(30) + ", 19:3")).toBe("Départs : 18:45, 19:00, 19:38…");
  });

  it("keeps the lines of Markdown, and cuts a loop after them", () => {
    const table = `| Départ | Arrivée |\n|${"-".repeat(80)}|---|\n| 10:43 | 12:05 |`;
    expect(cutLoop(table)).toBe(table);
    expect(cutLoop(`${table}\nParis${", 19:38".repeat(30)}`)).toBe(`${table}\nParis, 19:38…`);
  });

  it("keeps a text that does not loop", () => {
    expect(cutLoop("Le trajet prend 122 minutes.")).toBe("Le trajet prend 122 minutes.");
  });
});
