/**
 * A lighter prompt for the small models (the 4k context of the models in the browser): the tools given to the model and
 * their results cut down, the server unchanged. Shared by the evaluation (EVAL_LITE) and the fine-tuning data
 * (finetune/), so that a model is trained on the prompt it is evaluated and run with.
 */
import type { ChatTool } from "../src/openrouter";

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

/** The options of EVAL_LITE_* (see agent.eval.ts). */
export function liteOptionsFromEnv(env: Record<string, string | undefined>): LiteOptions {
  if (env.EVAL_LITE_PROFILE === "browser") return BROWSER_PROFILE;
  const list = (value: string | undefined) => value?.split(",").map((v) => v.trim()).filter(Boolean);
  return {
    tools: list(env.EVAL_LITE_TOOLS),
    toolChars: Number(env.EVAL_LITE_TOOL_CHARS ?? 200),
    paramChars: Number(env.EVAL_LITE_PARAM_CHARS ?? 100),
    drop: list(env.EVAL_LITE_DROP) ?? [],
    require: list(env.EVAL_LITE_REQUIRE) ?? [],
    resultChars: Number(env.EVAL_LITE_RESULT_CHARS ?? 3000),
  };
}

/**
 * The profile of the models in the browser: the 3 tools answering most questions, short descriptions, the rare
 * parameters left out, results of 1500 characters: a first request of about 1500 tokens with Gemma 4 E2B.
 */
export const BROWSER_PROFILE: LiteOptions = {
  tools: ["plan_journey", "departures", "search_places"],
  toolChars: 150,
  paramChars: 100,
  drop: ["count", "limit", "maxWalkMinutes", "walkingSpeed", "transferMargin", "bike", "maxTransfers", "near", "types", "via"],
  require: [],
  resultChars: 1500,
};

/** [text] cut to its first sentence, at most [max] characters. */
function firstSentence(text: string | undefined, max: number): string {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  // the end of the first sentence: not the colon of "true: ..." nor the period of "e.g."
  const end = flat.search(/(?<!\b(?:e\.g|i\.e|etc))\.(\s|$)/);
  const sentence = end > 0 ? flat.slice(0, end + 1) : flat;
  return sentence.length > max ? `${sentence.slice(0, max - 1)}…` : sentence;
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

/**
 * [text] cut to [LiteOptions.resultChars], by whole lines: its beginning (the summary, the first items) and its end (the
 * last items, e.g. the last train of the evening, and the lines after the list, e.g. `Fastest: 4, 9 (122 min).`).
 */
export function liteResult(text: string, options: LiteOptions): string {
  if (text.length <= options.resultChars) return text;
  const lines = text.split("\n");
  const head: string[] = [];
  const tail: string[] = [];
  let headChars = 0;
  let tailChars = 0;
  for (const line of lines) {
    if (headChars + line.length + 1 > options.resultChars * 0.6) break;
    head.push(line);
    headChars += line.length + 1;
  }
  for (const line of lines.slice(head.length).reverse()) {
    if (tailChars + line.length + 1 > options.resultChars * 0.4) break;
    tail.unshift(line);
    tailChars += line.length + 1;
  }
  const left = lines.length - head.length - tail.length;
  return [...head, `[… ${left} lines left out …]`, ...tail].join("\n");
}
