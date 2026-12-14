/**
 * The results of the tool calls of the fine-tuning data kept between two generations (GEN_CACHE, a JSONL file): the
 * same templates and places give the same calls, asked again to MOTIS (Transitous) only when new. The results depend
 * on the time they were asked at: the cases of a generation using the cache are dated from the start of the first one
 * (its first line), the dates of their questions (tomorrow at 9) giving the same calls; a case without a date in its
 * call (the departures now) dated from the time of its result ([ToolCache.at]), asked by an earlier generation or later
 * than the start. A call with a date not in the cache asks MOTIS the date of an old cache, maybe out of its timetables
 * (about a month before today): counted in [datedMisses], for a warning (Generate: refresh_cache to start it again).
 */
import { appendFileSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import type { CallToolResult } from "@modelcontextprotocol/client";

/** [value] as JSON, the keys of its objects sorted: the same arguments, the same key. */
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (value && typeof value === "object")
    return `{${Object.keys(value)
      .sort()
      .map((key) => `${JSON.stringify(key)}:${canonical((value as Record<string, unknown>)[key])}`)
      .join(",")}}`;
  return JSON.stringify(value);
}

/**
 * What the generator reads of a result: its text, its error flag and, of the structured content, the times of the
 * itineraries (not their shapes, megabytes for a whole day).
 */
function kept(result: CallToolResult): CallToolResult {
  const itineraries = (result.structuredContent as { itineraries?: Record<string, unknown>[] } | undefined)?.itineraries;
  return {
    content: result.content.filter((part) => part.type === "text"),
    ...(result.isError ? { isError: true } : {}),
    ...(itineraries
      ? {
          structuredContent: {
            itineraries: itineraries.map(({ startTime, endTime, durationSeconds, legs }) => ({
              startTime,
              endTime,
              durationSeconds,
              legs: ((legs as { from?: { tz?: string } }[] | undefined) ?? []).slice(0, 1).map((leg) => ({ from: { tz: leg.from?.tz } })),
            })),
          },
        }
      : {}),
  };
}

export class ToolCache {
  /** The start of the cases: that of the first generation of the cache. */
  readonly start: Date;
  private readonly results = new Map<string, { result: CallToolResult; at: string }>();
  /** The time of the result last given by [get], asked then. */
  at = new Date();
  hits = 0;
  misses = 0;
  /** Calls with a date asked to the server: dated from the start of the cache, maybe long ago. */
  datedMisses = 0;

  /** The cache of [path] (none: nothing kept), started at [now] when new. */
  constructor(
    private readonly path: string | undefined,
    now: Date = new Date(),
  ) {
    if (!path || !existsSync(path)) {
      this.start = now;
      if (path) writeFileSync(path, `${JSON.stringify({ start: now.toISOString() })}\n`);
      return;
    }
    const started = new Date(JSON.parse(readFileSync(path, "utf8").split("\n", 1)[0]).start);
    this.start = started;
    for (const line of readFileSync(path, "utf8").split("\n").filter(Boolean).slice(1)) {
      const { key, result, at } = JSON.parse(line);
      // a result kept without its time: that of the start
      this.results.set(key, { result, at: at ?? started.toISOString() });
    }
  }

  /** The result of [tool] with [args], from the cache or else from [call] (kept unless [keep] refuses it). */
  async get(tool: string, args: Record<string, unknown>, call: () => Promise<CallToolResult>, keep: (result: CallToolResult) => boolean): Promise<CallToolResult> {
    const key = `${tool} ${canonical(args)}`;
    const cached = this.results.get(key);
    if (cached) {
      this.hits++;
      this.at = new Date(cached.at);
      return cached.result;
    }
    this.misses++;
    if (typeof args.time === "string") this.datedMisses++;
    const at = new Date();
    const result = await call();
    this.at = at;
    if (!keep(result)) return result;
    const stored = { result: kept(result), at: at.toISOString() };
    this.results.set(key, stored);
    if (this.path) appendFileSync(this.path, `${JSON.stringify({ key, ...stored })}\n`);
    return result;
  }
}
