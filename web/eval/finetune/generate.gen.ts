/**
 * Fine-tuning data of a small model, without teacher model: the questions and their tool calls come from templates
 * (cases.ts), the calls are run against a real MCP server, and the final answer is written by the model to fine-tune
 * itself (it answers well once the tool results are there), kept only when it passes the checks (language, short,
 * no time missing from the tool results, the user asked which place when ambiguous). The prompt is the one of the browser (lite.ts, BROWSER_PROFILE).
 *
 * Output (GEN_OUT, default eval/finetune/out): train.jsonl, valid.jsonl in the `tools` format of MLX-LM, one sample per
 * message of the model (its prefix as prompt: `--mask-prompt` learns the last message only), and cases.jsonl (status of
 * each case). Environment: GEN_COUNT (default 50), GEN_SEED (default 1), GEN_BASE_URL (default
 * http://localhost:8080/v1), GEN_MODEL (default gemma-4-E2B-it-Q4_K_M), EVAL_MCP_URL (default http://localhost:3001/mcp),
 * GEN_CACHE (the results of the tool calls kept between the generations, see toolCache.ts; default: none).
 *
 * `npm run gen`
 */
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { describe, it, vi } from "vitest";
import { handlesAmbiguity, mentionsAlerts, namesCandidates, technicalIds, wrongWeekdays, type RunRecord } from "../checks";
import { BROWSER_PROFILE, liteResult, liteTools } from "../lite";
import { addDays, ambiguousCityPrompt, cases, random, type Case, type Lang } from "./cases";
import { ToolCache } from "./toolCache";

vi.mock("../../src/config", () => ({
  // the name of the MCP client (connectMcp)
  instanceTitle: () => Promise.resolve("MOTIS explorer"),
  loadConfig: () => Promise.resolve({ mcpUrl: process.env.EVAL_MCP_URL ?? "http://localhost:3001/mcp", sandboxUrl: "", hostOrigins: [] }),
}));
vi.stubGlobal("window", { location: new URL("http://localhost:5173/") });

const { connectMcp, callTool, modelTools, resultText, STRICT_ARGUMENTS, withLanguage } = await import("../../src/mcp");
const { questionContext, systemPrompt, withContext } = await import("../../src/agent");

const env = process.env;
const count = Number(env.GEN_COUNT ?? 50);
const seed = Number(env.GEN_SEED ?? 1);
const baseUrl = (env.GEN_BASE_URL ?? "http://localhost:8080/v1").replace(/\/$/, "");
const model = env.GEN_MODEL ?? "gemma-4-E2B-it-Q4_K_M";
const out = env.GEN_OUT ?? "eval/finetune/out";
/** The results of the tool calls of the previous generations (see ToolCache): GEN_CACHE, a JSONL file. */
const toolCache = new ToolCache(env.GEN_CACHE);

interface ToolCallMessage {
  id: string;
  type: "function";
  function: { name: string; arguments: string };
}

type Message =
  | { role: "system" | "user"; content: string }
  | { role: "assistant"; content: string | null; tool_calls?: ToolCallMessage[] }
  | { role: "tool"; tool_call_id: string; content: string };

/** French words of an answer: an answer in another language should not have them (beyond the place names). */
const FRENCH = /\b(prochains?|départs?|vous|pour aller|voie|trajet)\b/i;

/** Words of an answer in each language. */
const WORDS: Record<Lang, RegExp> = {
  fr: /\b(vous|départs?|trajet|arrivée|train|correspondance|prochains?|les|des|est|sont|ligne|arrêts?)\b/i,
  en: /\b(the|you|departures?|train|arrive|leave|next|from|is|are|line|stops?)\b/i,
  de: /\b(und|nach|mit|Uhr|Abfahrt(en)?|Ankunft|Zug|umsteigen|Sie|der|die|das|ist|sind|Linie)\b/i,
  es: /\b(salidas?|próxim[oa]s?|hacia|tren(es)?|llegada|usted|para|los|las|hay|está|línea|paradas?)\b/i,
  it: /\b(treno|treni|partenza|arrivo|alle|binario|cambio|partenze|il|gli|sono|linea|fermate?)\b/i,
  nl: /\b(vertrek(ken)?|aankomst|trein|naar|uur|overstappen|je|u|het|een|zijn|lijn|haltes?)\b/i,
  pt: /\b(partidas?|próxim[oa]s?|comboios?|chegada|para|linha|os|as|há|são|paragens?)\b/i,
};

const inLanguage = (lang: Lang, answer: string) => WORDS[lang].test(answer) && (lang === "fr" || !FRENCH.test(answer));

/**
 * The answer a model should learn: short (the views show the details, the model should not repeat them: a list of 3
 * items at most, 600 characters), and every time it gives (`08:46`) found in the tool results or the question (a time
 * made up is the worst answer).
 */
function faithful(answer: string, sources: string): string[] {
  const items = answer.split("\n").filter((line) => /^\s*([-*•]|\d+\.)\s/.test(line)).length;
  const unknown = answerTimes(answer).filter((t) => !sources.includes(t));
  return [
    ...(answer.length > 600 ? [`${answer.length} chars`] : []),
    ...(items > 3 ? [`${items} items`] : []),
    ...(unknown.length ? [`times not in the results: ${unknown.join(" ")}`] : []),
  ];
}

/**
 * The lines of an explore_area result: `- 924170: TRAM A` (routeIdx, mode, name), the first one of each name, not the
 * routes of several lines (`19, 19/29`): the line the user names is the first one of its name.
 */
function routes(result: string): { routeIdx: number; name: string }[] {
  const seen = new Set<string>();
  return [...result.matchAll(/^- (\d+): [A-Z_]+ (.+)$/gm)]
    .map((m) => ({ routeIdx: Number(m[1]), name: m[2].trim() }))
    .filter((r) => !/[,/]/.test(r.name) && !seen.has(r.name) && seen.add(r.name));
}

/**
 * The trains of a departures result: their destination (its station, without `Hall 1 - 2`) and their trip, the first
 * one of each destination (the next train to it).
 */
function trains(result: string): { dest: string; type?: string; tripId: string; realTimeTripId?: string }[] {
  const seen = new Set<string>();
  return [...result.matchAll(/^- \d\d:\d\d (?:\([^)]*\) )?(?:RAIL|REGIONAL_RAIL|REGIONAL_FAST_RAIL|HIGHSPEED_RAIL|LONG_DISTANCE|NIGHT_RAIL|SUBURBAN) (\S+).*?→ (.+?)(?: \(real time[^)]*\))?(?: track \S+)?(?: alerts \[[^\]]*\])? (?:realTimeTripId="([^"]+)" )?tripId="([^"]+)"(?: realTimeTripId="([^"]+)")?/gm)]
    .map((m) => ({
      dest: m[2].replace(/ Hall .*$/, "").trim(),
      type: TRAIN_TYPES.has(m[1]) ? m[1] : undefined,
      tripId: m[4],
      realTimeTripId: m[3] ?? m[5],
    }))
    .filter((t) => !seen.has(t.dest) && seen.add(t.dest));
}

/** Types of trains a user names (the first word of their line): "le prochain TGV". */
const TRAIN_TYPES = new Set(["TGV", "TER", "ICE", "IC", "EC", "RE", "RB", "IR", "RJ", "RJX", "Intercités", "OUIGO", "Eurostar", "Frecciarossa", "AVE", "Thalys"]);

/** Big cities said instead of their station ("vers Paris" for Paris Montparnasse). */
const BIG_CITIES = ["Paris", "Lyon", "Marseille", "Lille", "Bordeaux", "Toulouse", "Nantes", "Strasbourg", "Berlin", "München", "Hamburg", "Köln", "Frankfurt", "Wien", "Zürich", "Milano", "Roma", "Madrid", "Barcelona", "Lisboa", "Bruxelles", "Amsterdam"];

/**
 * [callTool], called again while MOTIS is unavailable: the server pauses its calls for 30 s when MOTIS answers 429 or
 * 503 (rate limit of Transitous), each call failing at once meanwhile. Waited for rather than the case left out.
 */
async function callPaced(mcp: Parameters<typeof callTool>[0], tool: string, args: Record<string, unknown>): ReturnType<typeof callTool> {
  const unavailable = (result: Awaited<ReturnType<typeof callTool>>) =>
    result.isError === true && /unreachable|retry in a moment|Tool call failed/i.test(resultText(result));
  return toolCache.get(
    tool,
    args,
    async () => {
      for (let attempt = 0; ; attempt++) {
        const result = await callTool(mcp, tool, args, undefined, STRICT_ARGUMENTS);
        if (!unavailable(result) || attempt === 10) return result;
        await new Promise((resolve) => setTimeout(resolve, 35_000));
      }
    },
    (result) => !unavailable(result),
  );
}

/** Candidates of an ambiguity error of the server: area and the argument to retry with. */
function candidates(result: string): { area: string; argument: string; value: string }[] {
  return [...result.matchAll(/^- .+? — (.+?) \(-?[\d.]+,-?[\d.]+\): (\w+)="([^"]+)"$/gm)].map((m) => ({ area: m[1], argument: m[2], value: m[3] }));
}

interface Itinerary {
  startTime: string;
  endTime: string;
  durationSeconds: number;
  legs: { from: { tz?: string } }[];
}

/** `HH:MM` of the ISO date-time [time] in the time zone [tz]. */
const localTime = (time: string, tz: string | undefined) =>
  new Date(time).toLocaleTimeString("fr-FR", { timeZone: tz ?? "Europe/Paris", hour: "2-digit", minute: "2-digit" });

/** The times of an answer, as `HH:MM` (`8h19`, `08:19`). */
const answerTimes = (answer: string) => [...answer.matchAll(/\b(\d{1,2})[:h](\d{2})\b/g)].map((m) => `${m[1].padStart(2, "0")}:${m[2]}`);

/**
 * The departures of which the answer must tell one for [kind], from the itineraries of plan_journey (structured
 * content, with the dates): the last one of the evening, the latest arrival (in time, for arriveBy: the time to
 * leave), the fastest of the day (ties). Null: no departure required; undefined: no itinerary.
 */
function expectedDepartures(kind: Case["kind"], structured: unknown): string[] | null | undefined {
  if (kind !== "last_evening" && kind !== "arrive_by" && kind !== "whole_day") return null;
  const found = ((structured as { itineraries?: Itinerary[] } | undefined)?.itineraries ?? []).filter((i) => i.startTime);
  if (!found.length) return undefined;
  const departure = (i: Itinerary) => localTime(i.startTime, i.legs[0]?.from.tz);
  if (kind === "whole_day") {
    const fastest = Math.min(...found.map((i) => i.durationSeconds));
    return found.filter((i) => i.durationSeconds === fastest).map(departure);
  }
  const key = kind === "arrive_by" ? "endTime" : "startTime";
  const latest = found.reduce((best, i) => (i[key] > best[key] ? i : best));
  return [departure(latest)];
}

const LANGUAGE_NAMES: Record<Lang, string> = {
  fr: "French",
  en: "English",
  de: "German",
  es: "Spanish",
  it: "Italian",
  nl: "Dutch",
  pt: "Portuguese",
};

/** The kinds of a trip, of which the answer tells the service alerts given by the tools. */
const TRIP_KINDS: Case["kind"][] = ["arrive_by", "depart_at", "journey", "wheelchair", "whole_day", "last_evening", "period", "trip_details", "ambiguous_journey", "follow_up", "ask_trip", "trip_sentence", "ambiguous_reply"];

/** The service alerts of the results told, for a trip ([TRIP_KINDS]). */
const alertsTold = (kind: Case["kind"], r: RunRecord) => (!TRIP_KINDS.includes(kind) || mentionsAlerts(r) ? [] : ["alerts not told"]);

/** What the answer should say, for the model writing it: the language, short, the departure the question asks. */
function hint(kind: Case["kind"], lang: Lang, expected: string[] | null): string {
  const parts = [
    `Answer in ${LANGUAGE_NAMES[lang]}, in 2 or 3 sentences, without listing every result: the user sees them in the views.`,
  ];
  if (kind === "arrive_by") parts.push(`Tell the latest itinerary arriving in time: it leaves at ${expected![0]}.`);
  if (kind === "last_evening") parts.push(`Tell the last departure: ${expected![0]}.`);
  if (kind === "period") parts.push("Tell a few departures of that part of the day.");
  if (kind === "whole_day") parts.push(`Tell the fastest itinerary of the day, leaving at ${expected!.join(" or ")}.`);
  if (kind === "ambiguous_ask") parts.push("Ask the user which one they mean, naming up to 3 of the candidates.");
  if (kind === "wheelchair") parts.push("Say that these itineraries are the wheelchair accessible ones.");
  if (kind === "departures_mode") parts.push("Tell only the departures of the mode asked.");
  if (kind === "explore_area" || kind === "explore_modes") parts.push("Name a few of the lines and stops: the map shows them all.");
  if (kind === "route_details") parts.push("Say where the line goes, its terminus and a few main stops: the map shows it.");
  if (kind === "trip_details") parts.push("Tell the departure time, the arrival at the destination and a few main stops.");
  if (kind === "reachability") parts.push("Tell a few places reachable in time: the map shows them all.");
  if (kind === "rentals") parts.push("Tell the providers and the nearest stations with vehicles, or that there are none.");
  if (kind === "search_places") parts.push("Name the stops or stations found and where they are (city, area), without their ids.");
  if (kind === "data_sources") parts.push("Name the main data feeds or operators and their license.");
  if (kind === "server_info") parts.push("Answer the question with the version, real time and shared mobility as the result gives them.");
  if (TRIP_KINDS.includes(kind))
    parts.push("If service alerts concern the trip, mention them in one short sentence.");
  return parts.join(" ");
}

/** The last answer of the model refused, and the checks it failed, for the report. */
let refused = "";

/** The requests to the model for the current case and their time, for the comparison of two models (compare.py). */
let asked = { tries: 0, ms: 0 };

/** The final answer of the model, with the tool results: up to 5 tries until it passes [accept] (the failed checks). */
async function finalAnswer(
  messages: Message[],
  tools: unknown[],
  hint: string,
  accept: (answer: string) => string[],
): Promise<string | null> {
  // the hint, at the end of the last tool result: for the generation only, not in the samples (the model learns to
  // answer this way without it)
  const last = messages.at(-1)!;
  const hinted = [...messages.slice(0, -1), { ...last, content: `${last.content}\n\n[${hint}]` }];
  for (let attempt = 0; attempt < 5; attempt++) {
    const start = Date.now();
    const response = await fetch(`${baseUrl}/chat/completions`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ model, messages: hinted, tools, tool_choice: "none", temperature: 0.4 + 0.15 * attempt, max_tokens: 500 }),
    });
    if (!response.ok) throw new Error(`model: HTTP ${response.status} ${await response.text()}`);
    const message = (await response.json()).choices?.[0]?.message;
    asked.tries++;
    asked.ms += Date.now() - start;
    const answer = (message?.content ?? "").trim();
    const failed = message?.tool_calls?.length ? ["tool call"] : answer ? accept(answer) : ["empty"];
    if (!failed.length) return answer;
    refused = `${failed.join(", ")}: ${answer.slice(0, 300)}`;
  }
  return null;
}

/** The day after [date] in the time zone of the user, as questionContext tells it ("tomorrow"). */
function dayAfter(date: Date): string {
  return addDays(date.toLocaleDateString("sv"), 1);
}

/**
 * The samples of a conversation: one per message of the model from [from] (the earlier exchange of another case before
 * it, learnt with that case), the conversation up to it (arguments as objects).
 */
function samples(messages: Message[], tools: unknown[], context: string, from: number): string[] {
  const asObjects = messages.map((m) =>
    m.role === "assistant" && m.tool_calls
      ? { ...m, tool_calls: m.tool_calls.map((c) => ({ ...c, function: { ...c.function, arguments: JSON.parse(c.function.arguments) } })) }
      : m,
  );
  return asObjects.flatMap((m, i) => (m.role === "assistant" && i >= from ? [JSON.stringify({ messages: withContext(asObjects.slice(0, i + 1), context), tools })] : []));
}

describe("fine-tuning data", () => {
  it(`generates ${count} cases (seed ${seed})`, async () => {
    const mcp = await connectMcp();
    const tools = liteTools(modelTools(mcp), BROWSER_PROFILE);
    const rnd = random(seed + 1);
    // written case by case: a run stopped (timeout, model server down) keeps the cases done
    mkdirSync(out, { recursive: true });
    for (const file of ["train", "valid", "cases"]) writeFileSync(`${out}/${file}.jsonl`, "");
    const counts = { train: 0, valid: 0, cases: 0, kept: 0 };
    const write = (file: "train" | "valid" | "cases", lines: string[]) => {
      if (!lines.length) return;
      appendFileSync(`${out}/${file}.jsonl`, lines.map((line) => `${line}\n`).join(""));
      counts[file] += lines.length;
    };
    let failure: unknown;
    /**
     * Exchanges of the cases kept (one question, one call, its answer), put before a quarter of the next cases: the
     * model chooses the tool of the last question, in its language, not those of the earlier ones.
     */
    const earlier: { kind: Case["kind"]; messages: Message[] }[] = [];
    for (const c of cases(count, seed, toolCache.start)) {
      const others = earlier.filter((e) => e.kind !== c.kind);
      // two city names alone after another question in half of them ("Paris Nantes" after departures: a journey still)
      const share = c.bare && c.call.tool === "plan_journey" ? 0.5 : 0.25;
      const history = !c.before && others.length && rnd() < share ? others[Math.floor(rnd() * others.length)].messages : [];
      // drawn for each case, kept or not: the next cases the same whatever the model answers
      const file = rnd() < 0.1 ? "valid" : "train";
      asked = { tries: 0, ms: 0 };
      let status: Message[] | string;
      try {
        status = await generate(c, history);
      } catch (e) {
        // the model server down (e.g. GPU device lost): the cases done so far are kept, then the test fails
        failure = e;
        break;
      }
      write("cases", [JSON.stringify({ id: c.id, prompt: c.prompt, status: typeof status === "string" ? status : "ok", ...asked, ...(typeof status === "string" ? {} : { answer: status.at(-1)!.content }) })]);
      if (typeof status === "string") continue;
      counts.kept++;
      // the split by case: the samples of a conversation in the same set
      write(file, samples(status, tools, questionContext(c.now, null, c.ui ?? c.lang), 1 + history.length));
      // a case of one call, not after another one: an exchange to put before the next ones
      const exchange = status.slice(1 + history.length);
      if (!history.length && exchange.filter((m) => m.role === "tool").length === 1) {
        earlier.push({ kind: c.kind, messages: exchange });
        if (earlier.length > 100) earlier.shift();
      }
    }
    // MLX-LM needs a validation set
    if (!counts.valid) write("valid", readFileSync(`${out}/train.jsonl`, "utf8").split("\n").filter(Boolean).slice(0, 1));
    // the calls to the server, for the summary of the workflow (the logs of the test not shown)
    writeFileSync(
      `${out}/tool-calls.json`,
      JSON.stringify({ cache: toolCache.hits, server: toolCache.misses, datedServer: toolCache.datedMisses, cacheStart: toolCache.start.toISOString() }),
    );
    console.log(`${counts.kept}/${counts.cases} cases kept: ${counts.train} train and ${counts.valid} valid samples in ${out}`);
    if (failure) throw failure;

    /** The conversation of [c], or why it was left out. */
    async function generate(c: Case, history: Message[]): Promise<Message[] | string> {
      let callId = 0;
      // the context of the question: its date set by the first call of a case without one (see run)
      const context = () => questionContext(c.now, null, c.ui ?? c.lang);
      // the context before the last question, as the agent gives it (withContext): added to each sample, not stored
      const messages: Message[] = [{ role: "system", content: systemPrompt(mcp.instructions) }, ...history];
      const calls: RunRecord["calls"] = [];
      const run = async (tool: string, args: Record<string, unknown>) => {
        const id = `call_${++callId}`;
        // the language of the interface given by the app (withLanguage), not by the model: not in its call
        const { language: _language, ...called } = args;
        messages.push({ role: "assistant", content: null, tool_calls: [{ id, type: "function", function: { name: tool, arguments: JSON.stringify(called) } }] });
        const result = await callPaced(mcp, tool, withLanguage(mcp, tool, called, c.ui ?? c.lang));
        // a question without a date (the departures now): the case dated from the time of its result, asked by this
        // generation or an earlier one (see ToolCache)
        if (!calls.length && typeof args.time !== "string") c.now = toolCache.at;
        lastStructured = result.structuredContent;
        const text = liteResult(resultText(result), BROWSER_PROFILE);
        messages.push({ role: "tool", tool_call_id: id, content: text });
        calls.push({ tool, args, isError: result.isError === true, result: text });
        return { isError: result.isError === true, text };
      };
      let lastStructured: unknown;
      let prompt = c.prompt;
      const record = (answer: string): RunRecord => ({ calls: [...calls], answer, complete: true, steps: calls.length + 1 });
      // a day of the week told that is not the one of the date: learnt, the model names the days of the data
      const weekdays = (r: RunRecord, question: string) => wrongWeekdays(r, c.now, question).map((name) => `weekday ${name}`);
      if (c.kind === "ambiguous_reply") {
        // the model asks which one, naming the candidates; the user tells the city of one of them: the journey again
        const probe = await callPaced(mcp, c.call.tool, c.call.args);
        const listed = candidates(resultText(probe)).filter((candidate) => !candidate.value.includes("@"));
        if (!probe.isError || listed.length < 2) return "not ambiguous";
        messages.push({ role: "user", content: prompt });
        const first = await run(c.call.tool, c.call.args);
        if (!first.isError) return "not ambiguous";
        const asking = await finalAnswer(withContext(messages, context()), tools, hint("ambiguous_ask", c.lang, null), (a) => [
          ...faithful(a, [first.text, prompt].join("\n")),
          ...(inLanguage(c.lang, a) ? [] : [`not in ${c.lang}`]),
          ...technicalIds(record(a)).map((id) => `id ${id}`),
          ...(namesCandidates(record(a)) ? [] : ["candidates not named"]),
        ]);
        if (asking === null) return `refused (${refused})`;
        messages.push({ role: "assistant", content: asking });
        // the city of a candidate the model named
        const cityOf = (candidate: { area: string }) => candidate.area.split(" - ")[0].trim();
        const named = listed.filter((candidate) => asking.toLowerCase().includes(cityOf(candidate).toLowerCase()));
        if (!named.length) return "no candidate named";
        const chosen = named[Math.floor(rnd() * named.length)];
        const city = cityOf(chosen);
        prompt = c.prompt = c.replyOf!({ city: rnd() < 0.35 ? city.toLowerCase() : city });
        messages.push({ role: "user", content: prompt });
        const args = { ...c.call.args, [chosen.argument]: chosen.value };
        let retried = await run(c.call.tool, args);
        const other = retried.isError ? candidates(retried.text).find((candidate) => candidate.argument !== chosen.argument && candidate.area === chosen.area) : undefined;
        if (other) retried = await run(c.call.tool, { ...args, [other.argument]: other.value });
        if (retried.isError) return `retry failed: ${retried.text.slice(0, 100)}`;
      } else if (c.kind === "ambiguous_city" || c.kind === "ambiguous_journey") {
        // the city of the question: one of the candidates of the server, then retried with it
        const probe = await callPaced(mcp, c.call.tool, c.call.args);
        // the stops only, not the places of the geocoder (`République du Mali@16.37,-2.29`)
        const listed = candidates(resultText(probe)).filter((candidate) => !candidate.value.includes("@"));
        if (!probe.isError || !listed.length) return "not ambiguous";
        const chosen = listed[Math.floor(rnd() * listed.length)];
        const city = chosen.area.split(" - ")[0];
        prompt = c.prompt = c.promptOf ? c.promptOf({ city }) : ambiguousCityPrompt(c.lang, c.ambiguous!.name, city);
        messages.push({ role: "user", content: prompt });
        const first = await run(c.call.tool, c.call.args);
        if (!first.isError) return "not ambiguous";
        const args = { ...c.call.args, [chosen.argument]: chosen.value };
        let retried = await run(c.call.tool, args);
        // the destination of a journey ambiguous too: its candidate of the same area, the city of the question
        const other = retried.isError && c.kind === "ambiguous_journey" ? candidates(retried.text).find((candidate) => candidate.argument !== chosen.argument && candidate.area === chosen.area) : undefined;
        if (other) retried = await run(c.call.tool, { ...args, [other.argument]: other.value });
        if (retried.isError) return `retry failed: ${retried.text.slice(0, 100)}`;
      } else if (c.promptOf) {
        // the question told from the result of the first call (the call itself the same): a line of the area, then
        // its route; a train of the station, then its trip
        const probe = resultText(await callPaced(mcp, c.call.tool, c.call.args));
        let next: { tool: string; args: Record<string, unknown> };
        if (c.kind === "route_details") {
          const found = routes(probe);
          if (!found.length) return "no line";
          const line = found[Math.floor(rnd() * found.length)];
          prompt = c.prompt = c.promptOf({ line: line.name });
          next = { tool: "route_details", args: { routeIdx: line.routeIdx, language: c.lang } };
        } else {
          const found = trains(probe).slice(0, 8);
          if (!found.length) return "no train";
          const train = found[Math.floor(rnd() * found.length)];
          // the destination as a user says it: its city, half of the time, for a big city when this train is the next
          // one to it (not one to another station of the city before it)
          const inCity = (dest: string, name: string) => dest.startsWith(`${name} `) || dest.startsWith(`${name}-`);
          const city = BIG_CITIES.find((name) => inCity(train.dest, name));
          const nextToCity = city && found.find((t) => inCity(t.dest, city)) === train;
          prompt = c.prompt = c.promptOf({ dest: nextToCity && rnd() < 0.5 ? city : train.dest, train: train.type ?? "" });
          next = { tool: "trip_details", args: { tripId: train.tripId, ...(train.realTimeTripId ? { realTimeTripId: train.realTimeTripId } : {}), language: c.lang } };
        }
        messages.push({ role: "user", content: prompt });
        const first = await run(c.call.tool, c.call.args);
        if (first.isError) return `tool error: ${first.text.slice(0, 100)}`;
        const second = await run(next.tool, next.args);
        if (second.isError) return `tool error: ${second.text.slice(0, 100)}`;
      } else {
        if (c.before && !c.before.call) {
          // the model asked the rest of the trip (ask_trip): its question, without a tool
          messages.push({ role: "user", content: c.before.prompt }, { role: "assistant", content: c.before.answer! });
        } else if (c.before?.call) {
          // the journey the question follows, and its answer
          messages.push({ role: "user", content: c.before.prompt });
          const earlierCall = await run(c.before.call.tool, c.before.call.args);
          if (earlierCall.isError) return `tool error: ${earlierCall.text.slice(0, 100)}`;
          const earlierAnswer = await finalAnswer(withContext(messages, context()), tools, hint("journey", c.lang, null), (a) => [
            ...faithful(a, [earlierCall.text, c.before!.prompt].join("\n")),
            ...(inLanguage(c.lang, a) ? [] : [`not in ${c.lang}`]),
            ...weekdays(record(a), c.before!.prompt),
            ...alertsTold("journey", record(a)),
          ]);
          if (earlierAnswer === null) return `refused (${refused})`;
          messages.push({ role: "assistant", content: earlierAnswer });
          if (c.later) {
            // later: the same journey after the last itinerary given (one the model sees in its cut result)
            const shown = ((lastStructured as { itineraries?: Itinerary[] } | undefined)?.itineraries ?? [])
              .filter((i) => i.startTime && earlierCall.text.includes(localTime(i.startTime, i.legs[0]?.from.tz)));
            if (!shown.length) return "no itinerary to go on from";
            const last = shown.reduce((latest, i) => (i.startTime > latest.startTime ? i : latest));
            const after = new Date(new Date(last.startTime).getTime() + 60_000);
            const time = after.toLocaleString("sv", { timeZone: last.legs[0]?.from.tz ?? "Europe/Paris" }).slice(0, 16).replace(" ", "T");
            c.call = { ...c.call, args: { ...c.call.args, time } };
          } else {
            // the case dated by the result of the journey it follows (see run): "tomorrow" that of the context
            // its time, and the end of its window (until)
            const redated = (key: "time" | "until") => {
              const value = c.call.args[key];
              return typeof value === "string" ? { [key]: `${dayAfter(c.now)}${value.slice(10)}` } : {};
            };
            c.call = { ...c.call, args: { ...c.call.args, ...redated("time"), ...redated("until") } };
          }
        }
        messages.push({ role: "user", content: prompt });
        const first = await run(c.call.tool, c.call.args);
        if (c.kind === "ambiguous_ask" && !first.isError) return "not ambiguous";
        if (c.kind !== "ambiguous_ask" && first.isError) return `tool error: ${first.text.slice(0, 100)}`;
        // no line of the mode asked around the place: nothing to learn
        if (c.kind === "explore_modes" && !routes(first.text).length) return "no line of the mode";
      }
      // the time of the question too (`à 9h`, `17 uur`), as the arguments give it
      const askedTime = typeof c.call.args.time === "string" ? c.call.args.time.slice(11, 16) : "";
      const sources = [...calls.map((call) => call.result), prompt, askedTime].join("\n");
      const found = expectedDepartures(c.kind, lastStructured);
      if (found === undefined) return "no itinerary to tell";
      // only the departures the model sees in its (cut) results: else it would learn to tell times it has not seen
      const expected = found && found.filter((t) => calls.at(-1)!.result.includes(t));
      if (expected && !expected.length) return `${found!.join(" ")} not in the cut result`;
      const answer = await finalAnswer(withContext(messages, context()), tools, hint(c.kind, c.lang, expected), (a) =>
        [
          ...faithful(a, sources),
          ...(inLanguage(c.lang, a) ? [] : [`not in ${c.lang}`]),
          ...weekdays(record(a), prompt),
          // the service alerts of the results told (learnt, the model tells them, see the scenario "alerts")
          ...alertsTold(c.kind, record(a)),
          ...technicalIds(record(a)).map((id) => `id ${id}`),
          ...(c.kind !== "ambiguous_ask" || handlesAmbiguity(record(a)) ? [] : ["does not ask"]),
          // "plusieurs arrêts nommés Brest, lequel ?": the candidates named, the user chooses among them
          ...(c.kind !== "ambiguous_ask" || namesCandidates(record(a)) ? [] : ["candidates not named"]),
          ...(expected === null || answerTimes(a).some((t) => expected.includes(t)) ? [] : [`none of ${expected.join(" ")}`]),
        ],
      );
      if (answer === null) return `refused (${refused})`;
      messages.push({ role: "assistant", content: answer });
      return messages;
    }
  });
});
