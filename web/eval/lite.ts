/** The lighter prompt of the small models (src/lite.ts), and its options of the evaluation (EVAL_LITE_*). */
import { BROWSER_PROFILE, type LiteOptions } from "../src/lite";

export * from "../src/lite";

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
