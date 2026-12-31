import { MALFORMED } from "./browserModel/toolCalls";
import type { ChatMessage } from "./openrouter";

/**
 * Places of a tool call the conversation does not tell, refused before the call: a small model writes an origin the
 * user never gave ("Je veux aller à Bordeaux": from "Vodou"), copies an id wrong, or picks a candidate of an ambiguous
 * place the user did not choose (Za vodou, in Czechia). The error, given back to the model as the tool result, tells
 * it to ask the user instead.
 */

/** The arguments naming a place, by tool. */
const PLACE_ARGUMENTS: Record<string, string[]> = { plan_journey: ["from", "to"] };

/** Words of a place name telling nothing of it: "Gare de Lyon" is said by "lyon". */
const COMMON_WORDS = new Set([
  "gare", "station", "stazione", "estacion", "estacao", "bahnhof", "hbf", "hauptbahnhof", "centraal", "central", "centrale",
  "ville", "city", "the", "les", "des", "del", "der", "die", "das", "von", "van", "aux", "sur", "and", "arret", "stop",
]);

/** Lower case, without accents nor punctuation: "Saint-Étienne" → "saint etienne". */
function normalized(text: string): string {
  return text
    .normalize("NFD")
    .replace(/\p{M}/gu, "")
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .trim();
}

/**
 * Words of the questions, never a place: the model takes them for one ("caen rouen demain matin": to "demain"; "et le
 * retour demain soir ?": from "et le retour").
 */
const NOT_PLACES = new Set([
  "demain", "aujourd", "hui", "soir", "matin", "midi", "apres", "retour", "aller", "trajet", "train", "trains", "depart",
  "arrivee", "plus", "tard", "tot", "prochain", "prochains", "ensuite", "tomorrow", "today", "tonight", "morning",
  "evening", "afternoon", "back", "return", "later", "next", "morgen", "heute", "abend", "zuruck", "spater", "manana",
  "hoy", "tarde", "noche", "vuelta", "domani", "oggi", "sera", "ritorno", "vandaag", "avond", "terug", "amanha", "hoje",
  "noite", "regresso",
]);

/** A refusal of this guard (see unsaidPlace, malformedCallError). */
const GUARD_REFUSAL = /^'\w+' is empty: |\) is not in the tool results: |\) is a candidate the user did not choose: |\) is not a place of the conversation: |^The call .* could not be read: /s;

/** The words of [text] that may tell a place: 3 letters at least, not [COMMON_WORDS] nor [NOT_PLACES]. */
const placeWords = (text: string) => normalized(text).split(" ").filter((word) => word.length >= 3 && !COMMON_WORDS.has(word) && !NOT_PLACES.has(word));

/**
 * [word] in [text] (normalized), or one of its words of the same stem (4 letters at least: "Londres", "London"); in
 * the text and not as one of its words, for the languages without spaces ("東京駅から新宿駅まで").
 */
const said = (word: string, text: string) =>
  text.includes(word) || (word.length >= 4 && text.split(" ").some((other) => other.length >= 4 && other.slice(0, 4) === word.slice(0, 4)));

/** `lat,lon`, or a place of the server retried with its position (`Brest@48.39,-4.49`). */
const COORDINATES = /^-?\d+(\.\d+)?\s*,\s*-?\d+(\.\d+)?$/;

/** An id of a stop given by a tool (`fr-lyon-tcl_32126`), or a place with its position (`Brest@48.39,-4.49`). */
const fromResults = (value: string) => value.includes("@") || (!/\s/.test(value) && /[_:]/.test(value));

/**
 * The words telling the candidate of an ambiguity error retried with [value] (`- Brest — France (48.39,-4.49):
 * from="Brest@48.39,-4.49"`): those of its area, else of its name but the ambiguous one ("Lyon Part-Dieu" for "Lyon":
 * "part", "dieu"). Undefined when [value] is not a candidate.
 */
function candidateWords(results: readonly string[], value: string): string[] | undefined {
  for (const result of results) {
    const input = /^"(.+?)" \('\w+'\) is ambiguous, candidates:/.exec(result)?.[1];
    if (input === undefined) continue;
    for (const m of result.matchAll(/^- (.+?)(?: — (.+?))? \(-?[\d.]+,-?[\d.]+\): \w+="([^"]+)"$/gm)) {
      if (m[3] !== value) continue;
      const ambiguous = new Set(placeWords(input));
      return m[2] ? placeWords(m[2]) : placeWords(m[1]).filter((word) => !ambiguous.has(word));
    }
  }
  return undefined;
}

/**
 * Why the call of [tool] with [args] names a place [chat] does not tell, for the model: null when every place is
 * told (or the tool has none). A name is told by one of its words in the conversation (the messages of the user, the
 * answers, the tool results), an id or a position by a tool result giving it exactly, a candidate of an ambiguous
 * place by the user naming it or its area.
 */
export function unsaidPlace(tool: string, args: Record<string, unknown>, chat: readonly ChatMessage[]): string | null {
  const names = PLACE_ARGUMENTS[tool];
  if (!names) return null;
  // the context added to the question (questionContext): its date, language and position (time zone Europe/Paris) are
  // not places the user told; the views the user interacted with are
  const text = (m: ChatMessage) => (m.content ?? "").replace(/^\[?(Current date and time|Current position of the user):.*$/gm, "");
  const users = chat.filter((m) => m.role === "user").map(text);
  const results = chat.filter((m) => m.role === "tool").map(text);
  const userText = users.map(normalized).join(" ");
  // not the refusals of this guard: they quote the place refused ("Vodou" told again then)
  const allText = chat
    .filter((m) => m.role !== "system" && !(m.role === "tool" && GUARD_REFUSAL.test(m.content ?? "")))
    .map((m) => normalized(text(m)))
    .join(" ");
  for (const argument of names) {
    const value = args[argument];
    const missing = missingPlace(value, argument);
    if (missing) return missing;
    if (typeof value !== "string" || COORDINATES.test(value.trim())) continue;
    const refusal = fromResults(value) ? unchosenResult(value, argument, results, userText) : unsaidName(value, argument, allText);
    if (refusal) return refusal;
  }
  return null;
}

/**
 * The refusal of a place not given, for the model to ask the user for it: [value] of [argument] empty ("je pars de
 * Paris": 'to' empty), or the destination missing (the origin missing: the position of the user); null else.
 */
function missingPlace(value: unknown, argument: string): string | null {
  if (!(typeof value === "string" && !value.trim()) && !(value === undefined && argument === "to")) return null;
  const asked = argument === "to" ? "where they go" : "where they leave from";
  return `'${argument}' is empty: ask the user ${asked}, without calling a tool.`;
}

/**
 * Why [value], an id or a position of the tool results, is not a place of the conversation: not copied exactly from
 * [results], or a candidate of an ambiguity the user ([userText]) did not choose; null else.
 */
function unchosenResult(value: string, argument: string, results: readonly string[], userText: string): string | null {
  if (!results.some((result) => result.includes(value))) {
    return `"${value}" ('${argument}') is not in the tool results: give the place as the user wrote it, or copy the id exactly.`;
  }
  const chosen = candidateWords(results, value);
  // the user told which one: its area ("à Lyon", "en France"), or its name ("Part-Dieu")
  if (chosen?.length && !chosen.some((word) => said(word, userText))) {
    return (
      `"${value}" ('${argument}') is a candidate the user did not choose: ask the user which one they mean, naming ` +
      "the candidates, without calling a tool."
    );
  }
  return null;
}

/**
 * Why [value], a name, is not a place of the conversation ([allText]): words of the question only ("demain", "et le
 * retour"), or words the conversation does not tell ("Vodou"); null else.
 */
function unsaidName(value: string, argument: string, allText: string): string | null {
  const words = placeWords(value);
  const question = !words.length && normalized(value).split(" ").some((word) => NOT_PLACES.has(word));
  if (!question && !(words.length && !words.some((word) => said(word, allText)))) return null;
  return (
    `"${value}" ('${argument}') is not a place of the conversation: give the places as the user wrote them. If the ` +
    `user did not tell it, ask them (where they leave from, or where they go), without calling a tool.`
  );
}

/**
 * The error of a call the model in the browser wrote that could not be read ("[train(nantes angers)]", see
 * readPythonCalls), for the model to call a tool again: null for a call read.
 */
export function malformedCallError(args: Record<string, unknown>, tools: readonly string[]): string | null {
  const text = args[MALFORMED];
  if (typeof text !== "string") return null;
  return (
    `The call ${text} could not be read: call one of the tools (${tools.join(", ")}) with named arguments, e.g. ` +
    "plan_journey(from='Paris', to='Lyon'), or answer the user without a tool."
  );
}
