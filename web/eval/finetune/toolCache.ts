/**
 * The results of the tool calls of the fine-tuning data kept between two generations (GEN_CACHE, a JSONL file): the
 * same templates and places give the same calls, asked again to MOTIS (Transitous) only when new. The results depend
 * on the time they were asked at: the cases of a generation using the cache are dated from the start of the first one
 * (its first line), so that their dates and their results agree. Delete the file for results of the day.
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
  private readonly results = new Map<string, CallToolResult>();
  hits = 0;
  misses = 0;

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
    const [header, ...lines] = readFileSync(path, "utf8").split("\n").filter(Boolean);
    this.start = new Date(JSON.parse(header).start);
    for (const line of lines) {
      const { key, result } = JSON.parse(line);
      this.results.set(key, result);
    }
  }

  /** The result of [tool] with [args], from the cache or else from [call] (kept unless [keep] refuses it). */
  async get(tool: string, args: Record<string, unknown>, call: () => Promise<CallToolResult>, keep: (result: CallToolResult) => boolean): Promise<CallToolResult> {
    const key = `${tool} ${canonical(args)}`;
    const cached = this.results.get(key);
    if (cached) {
      this.hits++;
      return cached;
    }
    this.misses++;
    const result = await call();
    if (!keep(result)) return result;
    const stored = kept(result);
    this.results.set(key, stored);
    if (this.path) appendFileSync(this.path, `${JSON.stringify({ key, result: stored })}\n`);
    return result;
  }
}
