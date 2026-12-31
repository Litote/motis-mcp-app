/**
 * The tool calls in an output of LFM2 (pythonic format: <|tool_call_start|>[NAME(p='value', n=1), ...]<|tool_call_end|>),
 * as OpenAI tool calls, and the text of the answer without them nor the special tokens.
 */
import type { ChatToolCall } from "../openrouter";

type Value = string | number | boolean | null | Value[] | { [key: string]: Value };

/** A bare word of a call: True, False, None, a number, else the text. */
function scalar(word: string): Value {
  if (word === "True" || word === "true") return true;
  if (word === "False" || word === "false") return false;
  if (word === "None" || word === "null") return null;
  return word !== "" && !Number.isNaN(Number(word)) ? Number(word) : word;
}

const ESCAPES: Record<string, string> = { n: "\n", r: "\r", t: "\t" };

/** A reader of the pythonic calls: a position in [s], a method per kind of value. */
class PythonReader {
  private i = 0;
  private readonly s: string;

  // not a parameter property: finetune/webllm reads this file with its types only erased
  constructor(s: string) {
    this.s = s;
  }

  private skipSpaces(): void {
    while (/\s/.test(this.s[this.i] ?? "")) this.i++;
  }

  /** The current character, after the spaces. */
  private peek(): string | undefined {
    this.skipSpaces();
    return this.s[this.i];
  }

  /** Skips [char] when it is the next character. */
  private skip(char: string): void {
    if (this.peek() === char) this.i++;
  }

  private expect(char: string): void {
    if (this.peek() !== char) throw new Error(`${char} expected at ${this.s.slice(this.i, this.i + 20)}`);
    this.i++;
  }

  private ended(): boolean {
    return this.i >= this.s.length;
  }

  private string(quote: string): string {
    let out = "";
    this.i++;
    while (this.s[this.i] !== quote) {
      if (this.ended()) throw new Error("unterminated string");
      const c = this.s[this.i++];
      if (c === "\\") {
        const escaped = this.s[this.i++];
        out += ESCAPES[escaped] ?? escaped;
      } else out += c;
    }
    this.i++;
    return out;
  }

  /** The items of a list, up to [close], separated by commas. */
  private items<T>(close: string, item: () => T): T[] {
    const items: T[] = [];
    this.i++;
    while (this.peek() !== close) {
      if (this.ended()) throw new Error(`unterminated, ${close} expected`);
      items.push(item());
      this.skip(",");
    }
    this.i++;
    return items;
  }

  private word(pattern: RegExp): string {
    const word = pattern.exec(this.s.slice(this.i))?.[0];
    if (!word) throw new Error(`unexpected ${this.s.slice(this.i, this.i + 20)}`);
    this.i += word.length;
    return word;
  }

  value(): Value {
    const c = this.peek();
    if (c === "'" || c === '"') return this.string(c);
    if (c === "[") return this.items("]", () => this.value());
    if (c === "(") return this.items(")", () => this.value());
    if (c === "{") {
      return Object.fromEntries(
        this.items("}", () => {
          const key = this.value();
          this.expect(":");
          return [typeof key === "string" ? key : JSON.stringify(key), this.value()];
        }),
      );
    }
    return scalar(this.word(/^[^,)\]}\s]+/));
  }

  private argument(): [string, Value] {
    this.skipSpaces();
    const key = this.word(/^\w+/);
    this.expect("=");
    return [key, this.value()];
  }

  private call(): [string, Record<string, Value>] {
    this.skipSpaces();
    const name = this.word(/^[\w.-]+/);
    if (this.peek() !== "(") throw new Error(`no arguments for ${name}`);
    return [name, Object.fromEntries(this.items(")", () => this.argument()))];
  }

  calls(): [string, Record<string, Value>][] {
    if (this.peek() !== "[") return [this.call()];
    return this.items("]", () => this.call());
  }
}

/**
 * The calls of the pythonic format: NAME(key=value, ...), separated by commas, in [brackets]; values are Python literals
 * ('str' or "str" with backslash escapes, numbers, True, False, None, [lists], {dicts}).
 */
export function parsePythonCalls(s: string): [string, Record<string, Value>][] {
  return new PythonReader(s).calls();
}

/**
 * The argument of a call that could not be read ("[train(nantes angers)]"): its text, for the agent to tell the model
 * (see malformedCallError) rather than the answer left empty.
 */
export const MALFORMED = "_malformed";

/**
 * The calls of [s] (see [parsePythonCalls]); one that cannot be read as the call of the name it starts with (else
 * "unknown"), with its text in [MALFORMED].
 */
export function readPythonCalls(s: string): [string, Record<string, Value>][] {
  try {
    return parsePythonCalls(s);
  } catch {
    const name = /^([A-Za-z_]\w*)\s*\(/.exec(s.trim().replace(/^\[/, "").trimStart())?.[1];
    return [[name ?? "unknown", { [MALFORMED]: s.trim() }]];
  }
}

const CALLS = /<\|tool_call_start\|>([\s\S]*?)<\|tool_call_end\|>/g;
/** The start of the calls: the text streamed is shown up to it. */
export const CALLS_START = "<|tool_call_start|>";
/** The special tokens left out of the text. */
const SPECIAL = /<\|im_end\|>|<\|endoftext\|>|<\|im_start\|>(assistant)?/g;

/** The text of an output being streamed: up to its tool calls, without the special tokens. */
export function streamedText(output: string): string {
  const start = output.indexOf(CALLS_START);
  return (start < 0 ? output : output.slice(0, start)).replace(SPECIAL, "").replace(/<\|?\w*$/, "").trim();
}

/**
 * The text and the tool calls of an output of the model: a malformed call with its text (see [readPythonCalls]), one
 * not closed left out (cut by the token limit or by a loop).
 */
export function parseOutput(output: string): { text: string; toolCalls: ChatToolCall[] } {
  const toolCalls: ChatToolCall[] = [];
  for (const match of output.matchAll(CALLS)) {
    for (const [name, args] of readPythonCalls(match[1])) {
      toolCalls.push({ id: `call-${crypto.randomUUID()}`, type: "function", function: { name, arguments: JSON.stringify(args) } });
    }
  }
  const [text] = output.replace(CALLS, "").split(CALLS_START);
  return { text: text.replace(SPECIAL, "").trim(), toolCalls };
}
