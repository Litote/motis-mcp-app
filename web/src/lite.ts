/**
 * A lighter prompt for the small models (the 4k context of the models in the browser): the tools given to the model and
 * their results cut down, the server unchanged. Shared by the model in the browser (browserModel/), the evaluation
 * (EVAL_LITE) and the fine-tuning data (eval/finetune/), so that a model is trained on the prompt it is evaluated and
 * run with.
 */
import type { ChatTool } from "./openrouter";

export interface LiteOptions {
  /** Only these tools given to the model (default: all). */
  tools?: string[];
  /** Maximum length of the descriptions of the tools, cut to their first sentence. */
  toolChars: number;
  /** Same for the descriptions of the parameters. */
  paramChars: number;
  /** Parameters left out (the paging ones always are). */
  drop: string[];
  /** `tool.parameter` declared required. */
  require: string[];
  /** Tool results given back to the model cut to these characters. */
  resultChars: number;
}

/**
 * The profile of the models in the browser: every tool the model may call (not report_problem, of the views), short
 * descriptions, the rare parameters left out (the bounds of an area: a place and a radius instead), results of 1500
 * characters. The system prompt and the tools are the same for each question: their state is computed once.
 */
export const BROWSER_PROFILE: LiteOptions = {
  tools: ["plan_journey", "departures", "search_places", "explore_area", "route_details", "trip_details", "reachability", "rentals", "data_sources", "server_info"],
  toolChars: 150,
  paramChars: 100,
  drop: [
    "count", "limit", "maxWalkMinutes", "walkingSpeed", "transferMargin", "bike", "maxTransfers", "near", "types", "via",
    "minLat", "minLon", "maxLat", "maxLon", "providers", "withVehicles",
  ],
  require: [],
  resultChars: 1500,
};

/** [text] cut to its first sentence, at most [max] characters. */
function firstSentence(text: string | undefined, max: number): string {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  // the end of the first sentence: not the colon of "true: ..." nor the period of "e.g."
  const end = flat.search(/(?<!\b(?:e\.g|i\.e|etc))\.(\s|$)/);
  const sentence = end > 0 ? flat.slice(0, end + 1) : flat;
  return sentence.length > max ? `${cutText(sentence, max - 1)}…` : sentence;
}

type Schema = { properties?: Record<string, { description?: string }>; required?: string[] };

export function liteTools(tools: ChatTool[], options: LiteOptions): ChatTool[] {
  const dropped = new Set(["pageCursor", "cursor", ...options.drop]);
  const required = options.require.map((r) => r.split("."));
  return tools
    .filter((tool) => !options.tools || options.tools.includes(tool.function.name))
    .map((tool) => {
      const schema = tool.function.parameters as Schema;
      const properties = Object.fromEntries(
        Object.entries(schema.properties ?? {})
          .filter(([name]) => !dropped.has(name))
          .map(([name, p]) => [name, { ...p, description: firstSentence(p.description, options.paramChars) }]),
      );
      const requiredNames = [
        ...(schema.required ?? []),
        ...required.filter(([t, p]) => t === tool.function.name && p in properties).map(([, p]) => p),
      ];
      return {
        ...tool,
        function: {
          ...tool.function,
          description: firstSentence(tool.function.description, options.toolChars),
          parameters: { ...schema, properties, required: [...new Set(requiredNames)] },
        },
      };
    });
}

/** Characters of a line kept at most (a long alert, a long list of stops). */
/**
 * The first [length] UTF-16 code units of [text], one less if they would end in the middle of a character (an emoji):
 * a lone surrogate makes the JSON of a request invalid.
 */
export function cutText(text: string, length: number): string {
  const end = length > 0 && length < text.length && /[\uD800-\uDBFF]/.test(text[length - 1]) ? length - 1 : length;
  return text.slice(0, end);
}

const LINE_CHARS = 200;

/**
 * [text] cut to [LiteOptions.resultChars], by whole lines, the most useful first: its first line (the summary), the
 * items (`1. A → B: 18:17 → 19:13, …`) and the lines after them (`Fastest: 12 (140 min).`), then the other top-level
 * lines (alerts, departures), then the indented details of the items. The lines kept in their order, each one cut to
 * 200 characters: the model sees every itinerary of a whole day, the last one of the evening and the fastest.
 */
export function liteResult(text: string, options: LiteOptions): string {
  if (text.length <= options.resultChars) return text;
  const lines = text.split("\n").map((line) => (line.length > LINE_CHARS ? `${cutText(line, LINE_CHARS)}…` : line));
  const rank = (line: string, index: number) => {
    if (index === 0 || /^\d+\. /.test(line) || /^[A-Z][a-z]+: /.test(line)) return 0;
    return /^\S/.test(line) ? 1 : 2;
  };
  const order = lines.map((line, index) => ({ index, rank: rank(line, index) })).sort((a, b) => a.rank - b.rank || a.index - b.index);
  const kept = new Set<number>();
  let chars = 0;
  for (const { index } of order) {
    const length = lines[index].length + 1;
    if (chars + length > options.resultChars) continue;
    kept.add(index);
    chars += length;
  }
  const left = lines.length - kept.size;
  return [...lines.filter((_, index) => kept.has(index)), `[… ${left} lines left out]`].join("\n");
}
