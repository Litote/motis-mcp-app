/**
 * Checks of an evaluation run: what the agent did (tool calls, answer) against what a scenario expects. Pure functions,
 * tested without a model (checks.test.ts).
 */
import type { ThreadAssistantMessagePart } from "@assistant-ui/react";

export type ToolArgs = Record<string, unknown>;

export interface ToolCallRecord {
  tool: string;
  args: ToolArgs;
  isError: boolean;
  /** Text of the result, for the report. */
  result: string;
}

/** What the agent did for one user message. */
export interface RunRecord {
  calls: ToolCallRecord[];
  /** Text after the last tool call: the answer read by the user. */
  answer: string;
  /** The agent ended normally (not stopped by its step limit, nor failed). */
  complete: boolean;
  /** Model calls. */
  steps: number;
  error?: string;
}

export interface Check<T> {
  label: string;
  check: (value: T) => boolean;
}

/**
 * What a check measures: the tool calls (the tools, their arguments: what the MCP server is asked), or the answer
 * written from their results. Two scores (report.ts), the answer measured apart too (EVAL_REFERENCE, reference.ts).
 */
export type CheckKind = "call" | "answer";

export interface Expectation {
  /** Tools to call, in this order (other calls may come between them). */
  tools: string[];
  /** Checks of the arguments of the first successful call of a tool (of the first call when all failed). */
  args?: (Check<ToolArgs> & { tool: string })[];
  answer?: Check<string>[];
  /**
   * Checks of the whole run: the calls after an ambiguous place, or the answer against the tool results (e.g. the
   * alerts given by the tools), [kind] "call" by default.
   */
  run?: (Check<RunRecord> & { kind?: CheckKind })[];
  /** Tool errors expected (e.g. an ambiguous place): not counted as a failure. */
  allowToolErrors?: boolean;
  /** Maximum length of the answer: the views show the details, the model should not repeat them (default 1500). */
  maxAnswerChars?: number;
}

export interface Scenario {
  id: string;
  /** User message. */
  prompt: string;
  /** Earlier questions of the conversation, each one answered by the agent before [prompt] (not checked). */
  history?: string[];
  /** Language of the user interface (questionContext), default French: the answer in it, also given to the tools. */
  ui?: string;
  expect: Expectation;
}

export interface CheckResult {
  label: string;
  ok: boolean;
  /** "call" when absent (the results written before the kinds). */
  kind?: CheckKind;
}

/** The checks of [checks] of [kind] all passed. */
export const passes = (checks: readonly CheckResult[], kind: CheckKind) => checks.every((c) => (c.kind ?? "call") !== kind || c.ok);

/** The record of a run from the parts of the answer of the agent. */
export function toRecord(
  parts: readonly ThreadAssistantMessagePart[],
  complete: boolean,
  steps: number,
  error?: string,
): RunRecord {
  const calls: ToolCallRecord[] = [];
  let answer = "";
  for (const part of parts) {
    if (part.type === "tool-call") {
      const result = part.result as { content?: { type: string; text?: string }[] } | undefined;
      calls.push({
        tool: part.toolName,
        args: (part.args ?? {}) as ToolArgs,
        isError: part.isError ?? false,
        result: (result?.content ?? []).map((c) => c.text ?? `[${c.type}]`).join("\n"),
      });
      answer = "";
    } else if (part.type === "text") {
      answer += part.text;
    }
  }
  return { calls, answer: answer.trim(), complete, steps, error };
}

/** [expected] is a subsequence of [actual]. */
export function inOrder(expected: string[], actual: string[]): boolean {
  let i = 0;
  for (const tool of actual) if (tool === expected[i]) i++;
  return i === expected.length;
}

/** The checks of [record]; [question]: the messages of the user, whose days of the week the answer may repeat. */
export function evaluate(record: RunRecord, expectation: Expectation, question = ""): CheckResult[] {
  const tools = record.calls.map((call) => call.tool);
  const results: CheckResult[] = [
    { label: "completed", ok: record.complete && !record.error, kind: "call" },
    { label: "answered", ok: record.answer.length > 0, kind: "answer" },
    { label: `tools ${expectation.tools.join(" → ")}`, ok: inOrder(expectation.tools, tools), kind: "call" },
  ];
  if (!expectation.allowToolErrors) {
    results.push({ label: "no tool error", ok: record.calls.every((call) => !call.isError), kind: "call" });
  }
  const maxChars = expectation.maxAnswerChars ?? 1500;
  results.push({ label: `answer ≤ ${maxChars} chars`, ok: record.answer.length <= maxChars, kind: "answer" });
  results.push({ label: "days of the week of the dates", ok: wrongWeekdays(record, new Date(), question).length === 0, kind: "answer" });
  results.push({ label: "no id in the answer", ok: technicalIds(record).length === 0, kind: "answer" });
  for (const { tool, label, check } of expectation.args ?? []) {
    const calls = record.calls.filter((call) => call.tool === tool);
    const call = calls.find((c) => !c.isError) ?? calls[0];
    // with the tool errors allowed (an ambiguous place retried with the id of a candidate): any call of the tool, the
    // place as the user said it in the first one
    const ok = expectation.allowToolErrors ? calls.some((c) => safely(() => check(c.args))) : call !== undefined && safely(() => check(call.args));
    results.push({ label: `${tool}: ${label}`, ok, kind: "call" });
  }
  for (const { label, check } of expectation.answer ?? []) {
    results.push({ label: `answer: ${label}`, ok: safely(() => check(record.answer)), kind: "answer" });
  }
  for (const { label, check, kind = "call" } of expectation.run ?? []) {
    results.push({ label, ok: safely(() => check(record)), kind });
  }
  return results;
}

/**
 * The ids of the tools written in the answer: those of the arguments and results (`stopId="…"`), and those of the
 * shape of MOTIS (`de-DELFI_000008700011`, `20261228_20:10_fr-…`). The user reads names, not ids.
 */
export function technicalIds(record: RunRecord): string[] {
  const known = record.calls.flatMap((call) => [
    ...Object.entries(call.args).filter(([key, value]) => /Id$/.test(key) && typeof value === "string").map(([, value]) => value as string),
    ...[...call.result.matchAll(/\w+Id="([^"]+)"/g)].map((m) => m[1]),
  ]);
  const shaped = [...record.answer.matchAll(/\b(?:[a-z]{2}-[\w-]*[_:][\w.:-]{3,}|\d{8}_\d{2}:\d{2}_\S+)/gi)].map((m) => m[0]);
  return [...new Set([...known.filter((id) => id.length > 3 && record.answer.includes(id)), ...shaped])];
}

function safely(check: () => boolean): boolean {
  try {
    return check();
  } catch {
    return false;
  }
}

/** `YYYY-MM-DDTHH:mm` of [date] in the time zone [tz]. */
export function localDateTime(date: Date, tz: string): string {
  const parts = Object.fromEntries(
    new Intl.DateTimeFormat("en-CA", {
      timeZone: tz,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      hourCycle: "h23",
    })
      .formatToParts(date)
      .map((p) => [p.type, p.value]),
  );
  return `${parts.year}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}`;
}

/**
 * `YYYY-MM-DDTHH:mm` in the time zone [tz] of a date-time argument of the tools: with an offset, converted; without,
 * already local (the server reads it in the local time of the place).
 */
export function argLocalDateTime(value: unknown, tz: string): string | null {
  if (typeof value !== "string") return null;
  const text = value.trim().replace(" ", "T");
  if (/(Z|[+-]\d{2}:?\d{2})$/i.test(text)) {
    const date = new Date(text);
    return Number.isNaN(date.getTime()) ? null : localDateTime(date, tz);
  }
  const match = /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2})/.exec(text);
  return match ? match[1] : null;
}

/** Date (`YYYY-MM-DD`) of tomorrow in the time zone [tz]: the next calendar day (right on the days of a DST change). */
export function tomorrow(tz: string, now: Date = new Date()): string {
  const today = new Date(`${localDateTime(now, tz).slice(0, 10)}T12:00:00Z`);
  today.setUTCDate(today.getUTCDate() + 1);
  return today.toISOString().slice(0, 10);
}

/**
 * The names of the days of the week, Sunday first, in the languages of the questions (Portuguese with -feira:
 * "segunda" alone is also "second").
 */
const WEEKDAY_NAMES: string[][] = [
  ["dimanche", "sunday", "sonntag", "domingo", "domenica", "domeniche", "zondag"],
  ["lundi", "monday", "montag", "lunes", "lunedì", "maandag", "segunda-feira"],
  ["mardi", "tuesday", "dienstag", "martes", "martedì", "dinsdag", "terça-feira"],
  ["mercredi", "wednesday", "mittwoch", "miércoles", "mercoledì", "woensdag", "quarta-feira"],
  ["jeudi", "thursday", "donnerstag", "jueves", "giovedì", "donderdag", "quinta-feira"],
  ["vendredi", "friday", "freitag", "viernes", "venerdì", "vrijdag", "sexta-feira"],
  ["samedi", "saturday", "samstag", "sábado", "sabato", "sabati", "zaterdag"],
];

/** The pattern of [name], and of its plural (lundis, Sundays, sonntags, zondagen, segundas-feiras). */
const weekdayPattern = (name: string) => new RegExp(`(?<!\\p{L})${name.replace("-", "s?-")}(?:s|e|en)?(?!\\p{L})`, "giu");

/** The days of the week (0: Sunday) named in [text]: whole words, any case. */
function weekdaysIn(text: string): { name: string; day: number }[] {
  return WEEKDAY_NAMES.flatMap((names, day) =>
    names.flatMap((name) => [...text.matchAll(weekdayPattern(name))].map((m) => ({ name: m[0].toLowerCase(), day }))),
  );
}

/** The day of the week (0: Sunday) of `YYYY-MM-DD`. */
const weekdayOf = (iso: string) => new Date(`${iso.slice(0, 10)}T12:00:00Z`).getUTCDay();

/** A date, with its time if any, in the results of the tools. */
const ISO_DATE = /(?<!\d)\d{4}-\d{2}-\d{2}(?:T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?)?(?!\d)/g;

/** Today and tomorrow, in the languages of [WEEKDAY_NAMES]. */
const TODAY = /aujourd['’]hui|nous sommes|on est|\b(?:today|heute|hoy|oggi|vandaag|hoje)\b/i;
const TOMORROW = /(?<!\p{L})(?:demain|tomorrow|morgen|mañana|domani|amanhã)(?!\p{L})/iu;

/** The date (`YYYY-MM-DD`) [days] after [iso]. */
function shiftDate(iso: string, days: number): string {
  const date = new Date(`${iso.slice(0, 10)}T12:00:00Z`);
  date.setUTCDate(date.getUTCDate() + days);
  return date.toISOString().slice(0, 10);
}

/** Minutes since midnight of `HH:mm`. */
const minutesOf = (time: string) => Number(time.slice(0, 2)) * 60 + Number(time.slice(3, 5));

/** A date argument in the local time of the place: one in UTC converted to [tz], another offset is that of the place. */
function placeDate(value: unknown, tz: string): string | undefined {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}/.test(value.trim()) || Number.isNaN(Date.parse(value.trim().slice(0, 10)))) return undefined;
  return (/(Z|[+-]00:?00)$/i.test(value.trim()) && argLocalDateTime(value, tz)) || value.trim();
}

/**
 * The dates of a call: those asked (`time`, `until`), and the next one when its results, times without a date, go past
 * midnight (an arrival before its departure, or a time before the one asked); the one before for an arrival asked
 * (`arriveBy`). A time a little out of what is asked (up to an hour: a late train) is of the same day.
 */
function callDates({ args, result }: ToolCallRecord, tz: string): string[] {
  const time = placeDate(args.time, tz);
  const until = placeDate(args.until, tz);
  const dates = [time, until].filter((date) => date !== undefined);
  if (!dates.length) return [];
  const asked = time && time.length >= 16 ? minutesOf(time.slice(11)) : undefined;
  const times = [...result.matchAll(/(?<![\d:+])\d{2}:\d{2}(?![\d:])/g)].map((m) => minutesOf(m[0]));
  const overnight =
    [...result.matchAll(/(\d{2}:\d{2}) → (\d{2}:\d{2})/g)].some((m) => minutesOf(m[2]) < minutesOf(m[1])) ||
    (asked !== undefined && times.some((t) => (args.arriveBy === true ? t > asked + 60 : t < asked - 60)));
  if (overnight) dates.push(args.arriveBy === true ? shiftDate(dates[0], -1) : shiftDate(dates[dates.length - 1], 1));
  return dates;
}

/**
 * The days of the week named by the answer of [record] that are none of those of its dates: the dates of the calls
 * ([callDates]; those in UTC read in [tz], the time zone of the scenarios), or without any, today (and the day before
 * and after: the time zone of the place is not known).
 * The days named by the results or by [sources] (the question) are allowed (the days a line runs), those of the dates of
 * the results too (the end of an alert), and today and tomorrow in a sentence that says so. A model knows the
 * days of today and tomorrow from the context of the question only: one that learnt them by heart, from data of a few
 * days, writes "Sunday 29 December" for a Tuesday.
 */
export function wrongWeekdays(record: RunRecord, now: Date = new Date(), sources = "", tz = "Europe/Paris"): string[] {
  const dates = record.calls.flatMap((call) => callDates(call, tz));
  const days = dates.length ? dates : [-1, 0, 1].map((offset) => new Date(now.getTime() + offset * 86_400_000).toISOString());
  const results = record.calls.map((call) => call.result).join("\n");
  const resultDates = [...results.matchAll(ISO_DATE)].map((m) => placeDate(m[0], tz)).filter((date) => date !== undefined);
  const allowed = new Set([...days, ...resultDates].map(weekdayOf).concat(weekdaysIn(`${sources}\n${results}`).map((w) => w.day)));
  const today = weekdayOf(localDateTime(now, tz));
  const wrong = record.answer.split(/[.;!?\n]/).flatMap((sentence) => {
    const said = [...(TODAY.test(sentence) ? [today] : []), ...(TOMORROW.test(sentence) ? [(today + 1) % 7] : [])];
    return weekdaysIn(sentence).filter((w) => !allowed.has(w.day) && !said.includes(w.day));
  });
  return [...new Set(wrong.map((w) => w.name))];
}

/** Text of an argument, lower case, for the checks on place names. */
export function text(value: unknown): string {
  return typeof value === "string" ? value.toLowerCase() : Array.isArray(value) ? value.join(",").toLowerCase() : "";
}

/** Words of an answer telling about a service alert, in the languages of the data and of the scenarios. */
const ALERT_WORDS = new RegExp(
  [
    "perturb|travaux|interromp|ralenti|incident|grève|alerte|retard|suppr|annul", // fr
    "disrupt|works|interrupt|delay|strike|alert|cancel|closed", // en
    "störung|bauarbeit|ausfall|ausfäll|verspätung|streik|warnung|umleitung|gesperrt", // de
    "interrup|obras|retras|huelga|aviso|incidencia|alerta|cancela|cortad", // es
    "sciopero|lavori|ritard|interruz|avviso|guasto|soppress|cancellat|deviaz", // it
    "storing|werkzaamheden|vertraging|staking|melding|omleiding|geannuleerd|rijdt niet", // nl
    "greve|perturba|atraso|avaria|supress|desvio|cancelad", // pt
  ].join("|"),
  "i",
);

/**
 * The answer tells about the service alerts given by the tools (`Service alerts:` in their results): passes when no
 * tool gave any (no disruption at the time of the run).
 */
export function mentionsAlerts(record: RunRecord): boolean {
  const alerted = record.calls.some((call) => !call.isError && call.result.includes("Service alerts:"));
  return !alerted || ALERT_WORDS.test(record.answer);
}

/** Candidates of an ambiguity error of the server (`- Saint Michel — Bordeaux (44.8,-0.5): …`): their areas, else names. */
function ambiguityCandidates(result: string): string[] {
  return [...result.matchAll(/^- (.+?)(?: — (.+?))? \(-?\d/gm)].map((m) => (m[2] ?? m[1]).trim());
}

/**
 * An ambiguous place (an error of the server listing the candidates) is dealt with: the model called the tool again
 * successfully (with a candidate the conversation tells), or asked the user (a question, or the candidates named).
 * Passes without ambiguity.
 */
export function handlesAmbiguity(record: RunRecord): boolean {
  const index = record.calls.findIndex((call) => call.isError && call.result.includes("is ambiguous, candidates:"));
  if (index < 0) return true;
  const { tool, result } = record.calls[index];
  if (record.calls.slice(index + 1).some((call) => call.tool === tool && !call.isError)) return true;
  const answer = record.answer.toLowerCase();
  return /[?？؟]/.test(answer) || ASKING.test(answer) || ambiguityCandidates(result).some((c) => answer.includes(c.toLowerCase()));
}

/**
 * The model asking which place names the candidates of the ambiguity, two of them at least (the user chooses among
 * them), not a mere "which one?". Passes without ambiguity, or when the model called the tool again successfully.
 */
export function namesCandidates(record: RunRecord): boolean {
  const index = record.calls.findIndex((call) => call.isError && call.result.includes("is ambiguous, candidates:"));
  if (index < 0 || retriesAmbiguity(record)) return true;
  // told apart by their names (the stations of Lyon), else by their areas (Saint Michel — Bordeaux, — Bourges)
  const listed = [...record.calls[index].result.matchAll(/^- (.+?)(?: — (.+?))? \(-?\d/gm)].map((m) => ({ name: m[1].trim(), area: m[2]?.split(" - ")[0].trim() }));
  const names = new Set(listed.map((c) => c.name.toLowerCase()));
  const told = [...new Set(listed.map((c) => (names.size > 1 ? c.name : (c.area ?? c.name)).toLowerCase()))];
  const answer = record.answer.toLowerCase();
  return told.filter((word) => answer.includes(word)).length >= Math.min(2, told.length);
}

/** Words asking the user to tell which one, in the languages of the scenarios ("Veuillez préciser…", "Please specify…"). */
const ASKING = /précis|specify|clarify|welche[nrs]?\b|genauer|especifi|aclar|specifica|quale|welke|specificeer|especifique|esclareça|どちら|どの|أي/i;

/** After an ambiguous place, the model called the tool again successfully: the conversation told which one. */
export function retriesAmbiguity(record: RunRecord): boolean {
  const index = record.calls.findIndex((call) => call.isError && call.result.includes("is ambiguous, candidates:"));
  return index < 0 || record.calls.slice(index + 1).some((call) => call.tool === record.calls[index].tool && !call.isError);
}
