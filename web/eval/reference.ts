/**
 * The answer evaluated apart from the tool calls (EVAL_REFERENCE): the calls of a reference run, made in place of the
 * model, then the model answers from their results (of now). The answer of a model is then measured with the right
 * calls, whatever its own ones. Pure, tested in reference.test.ts.
 */
import { passes, type CheckResult, type RunRecord } from "./checks";

/** A run of a results file (agent.eval.ts): its scenario as its id. */
export interface ResultRun {
  model: string;
  scenario: string;
  record: RunRecord;
  checks: CheckResult[];
}

export interface ReferenceCall {
  tool: string;
  args: Record<string, unknown>;
}

/**
 * The calls of the reference of each scenario of [runs]: those of the first run whose tool calls passed their checks,
 * of [model] first if given (a scenario without such a run has none: not evaluated).
 */
export function referenceCalls(runs: readonly ResultRun[], model?: string): Map<string, ReferenceCall[]> {
  const references = new Map<string, ReferenceCall[]>();
  const ordered = [...runs].sort((a, b) => Number(b.model === model) - Number(a.model === model));
  for (const run of ordered) {
    if (references.has(run.scenario) || run.record.error || !passes(run.checks, "call")) continue;
    references.set(run.scenario, run.record.calls.map(({ tool, args }) => ({ tool, args })));
  }
  return references;
}

/** The day of a results file of agent.eval.ts (results/2026-12-31T08-12-40.json), YYYY-MM-DD; null for another name. */
export function resultsDay(file: string): string | null {
  return /(\d{4}-\d{2}-\d{2})T\d{2}-\d{2}-\d{2}\.json$/.exec(file)?.[1] ?? null;
}

/**
 * [calls] made [days] days later: their dates ("2026-12-31T08:00", "time" or "until") moved by as many days, the same
 * hour of the day ("demain" of the reference, tomorrow of the evaluation).
 */
export function movedCalls(calls: readonly ReferenceCall[], days: number): ReferenceCall[] {
  if (!days) return [...calls];
  const moved = (value: unknown): unknown => {
    if (typeof value !== "string") return value;
    return value.replace(/\b(\d{4}-\d{2}-\d{2})(?=T\d{2}:\d{2})/g, (day) => {
      const date = new Date(`${day}T12:00:00Z`);
      date.setUTCDate(date.getUTCDate() + days);
      return date.toISOString().slice(0, 10);
    });
  };
  return calls.map(({ tool, args }) => ({ tool, args: Object.fromEntries(Object.entries(args).map(([k, v]) => [k, moved(v)])) }));
}

/** The days from [from] to [to] (YYYY-MM-DD). */
export function daysBetween(from: string, to: string): number {
  return Math.round((Date.parse(`${to}T12:00:00Z`) - Date.parse(`${from}T12:00:00Z`)) / 86_400_000);
}
