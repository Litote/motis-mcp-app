import { describe, expect, it } from "vitest";
import type { ChatMessage } from "./openrouter";
import { MALFORMED } from "./browserModel/toolCalls";
import { malformedCallError, unsaidPlace } from "./placeGuard";

const context = "[Current date and time: 2026-12-30T21:58:00.000Z (user time zone: Europe/Paris). Language of the user interface: French (fr).]";
const user = (text: string, withContext = true): ChatMessage => ({ role: "user", content: withContext ? `${context}\n\n${text}` : text });
const tool = (content: string): ChatMessage => ({ role: "tool", tool_call_id: "1", content });
const journey = (from: string, to: string) => ({ from, to });

describe("unsaidPlace", () => {
  it("refuses a place the conversation does not tell", () => {
    const chat = [user("Je veux aller à Bordeaux")];
    expect(unsaidPlace("plan_journey", journey("Vodou", "Bordeaux"), chat)).toContain("\"Vodou\" ('from') is not a place of the conversation");
    // the time zone of the context is not a place told
    expect(unsaidPlace("plan_journey", journey("Paris", "Bordeaux"), chat)).toContain("\"Paris\" ('from')");
  });

  it("accepts the places as the user wrote them, in other words or forms", () => {
    expect(unsaidPlace("plan_journey", journey("paris", "marseille"), [user("paris marseille")])).toBeNull();
    expect(unsaidPlace("plan_journey", journey("Paris Gare de Lyon", "Saint-Étienne"), [user("gare de lyon saint etienne")])).toBeNull();
    expect(unsaidPlace("plan_journey", journey("London", "Paris"), [user("Londres Paris demain")])).toBeNull();
    // an earlier question, a station of a tool result
    expect(unsaidPlace("plan_journey", journey("Lyon Part-Dieu", "Grenoble"), [user("Lyon Grenoble", false), tool("Lyon Part-Dieu → Grenoble"), user("demain")])).toBeNull();
  });

  it("refuses a place again after its refusal, which quotes it", () => {
    const chat = [user("Je vais à Bordeaux")];
    const refusal = unsaidPlace("plan_journey", journey("Vodou", "Bordeaux"), chat)!;
    const again = [...chat, { role: "tool" as const, tool_call_id: "call-1", content: refusal }];
    expect(unsaidPlace("plan_journey", journey("Vodou", "Bordeaux"), again)).toBe(refusal);
  });

  it("refuses a place left empty, the destination missing, not the origin missing (the position)", () => {
    const chat = [user("je pars de Paris")];
    expect(unsaidPlace("plan_journey", { from: "Paris", to: "" }, chat)).toBe("'to' is empty: ask the user where they go, without calling a tool.");
    expect(unsaidPlace("plan_journey", { from: "Paris" }, chat)).toBe("'to' is empty: ask the user where they go, without calling a tool.");
    expect(unsaidPlace("plan_journey", { from: " ", to: "Paris" }, chat)).toBe("'from' is empty: ask the user where they leave from, without calling a tool.");
    expect(unsaidPlace("plan_journey", { to: "Paris" }, [user("je vais à Paris")])).toBeNull();
  });

  it("refuses words of the question taken for a place", () => {
    expect(unsaidPlace("plan_journey", journey("caen", "demain"), [user("caen rouen demain matin")])).toContain("\"demain\" ('to')");
    expect(unsaidPlace("plan_journey", journey("et le retour", "paris lyon"), [user("paris lyon", false), user("et le retour demain soir ?")])).toContain(
      "\"et le retour\" ('from')",
    );
  });

  it("finds the names in the languages without spaces", () => {
    expect(unsaidPlace("plan_journey", journey("東京駅", "新宿駅"), [user("東京駅から新宿駅までの行き方は？")])).toBeNull();
  });

  it("refuses an id or a position not copied exactly from the results", () => {
    const chat = [user("je vais à Nice samedi"), tool('"Jeune" (\'from\') is ambiguous, candidates:\n- Port Jeune — Mulhouse (47.75,7.33): from="fr-horaires-sncf_FR::LMO:a5d17800-cb0a"')];
    expect(unsaidPlace("plan_journey", journey("fr-horaires-sncf_FR::LMO:a5d17800-XXXX", "Nice"), chat)).toContain("is not in the tool results");
  });

  it("refuses a candidate of an ambiguous place the user did not choose", () => {
    const ambiguous = tool(
      '"Saint-Michel" (\'from\') is ambiguous, candidates:\n- Saint Michel — Bordeaux (44.834,-0.563): fromStopId="bordeaux_sm"\n' +
        "- Saint Michel — Paris (48.853,2.344): fromStopId=\"paris_sm\"\nCall this tool again…",
    );
    const asked = [user("Comment aller de Saint-Michel à Victor Hugo ?"), ambiguous];
    expect(unsaidPlace("plan_journey", journey("bordeaux_sm", "Victor Hugo"), asked)).toContain("a candidate the user did not choose");
    // the user told it, in the question or after
    expect(unsaidPlace("plan_journey", journey("bordeaux_sm", "Victor Hugo"), [user("De Saint-Michel à Victor Hugo, à Bordeaux", false), ambiguous])).toBeNull();
    expect(unsaidPlace("plan_journey", journey("bordeaux_sm", "Victor Hugo"), [...asked, { role: "assistant", content: "Bordeaux ou Paris ?" }, user("à bordeaux")])).toBeNull();
  });

  it("checks the places of plan_journey only, and lets positions through", () => {
    expect(unsaidPlace("departures", { stop: "Vodou" }, [user("Bordeaux")])).toBeNull();
    expect(unsaidPlace("plan_journey", journey("45.76,4.83", "Bordeaux"), [user("Bordeaux")])).toBeNull();
  });

  it("tells the model a call it wrote could not be read", () => {
    expect(malformedCallError({ [MALFORMED]: "[train(nantes angers)]" }, ["plan_journey", "departures"])).toBe(
      "The call [train(nantes angers)] could not be read: call one of the tools (plan_journey, departures) with named " +
        "arguments, e.g. plan_journey(from='Paris', to='Lyon'), or answer the user without a tool.",
    );
    expect(malformedCallError({ from: "Paris", to: "Lyon" }, ["plan_journey"])).toBeNull();
  });
});
