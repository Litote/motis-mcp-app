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

/**
 * The calls of the pythonic format: NAME(key=value, ...), separated by commas; values are Python literals ('str' or
 * "str" with backslash escapes, numbers, True, False, None, [lists], {dicts}).
 */
export function parsePythonCalls(s: string): [string, Record<string, Value>][] {
  let i = 0;
  const space = () => {
    while (/\s/.test(s[i] ?? "")) i++;
  };
  const value = (): Value => {
    space();
    const c = s[i];
    if (c === "'" || c === '"') {
      let out = "";
      for (i++; s[i] !== c; i++) {
        if (i >= s.length) throw new Error("unterminated string");
        if (s[i] === "\\") {
          const escaped = s[++i];
          out += ({ n: "\n", r: "\r", t: "\t" } as Record<string, string>)[escaped] ?? escaped;
        } else out += s[i];
      }
      i++;
      return out;
    }
    if (c === "[" || c === "(") {
      const close = c === "[" ? "]" : ")";
      const list: Value[] = [];
      for (i++, space(); s[i] !== close; space()) {
        list.push(value());
        space();
        if (s[i] === ",") i++;
        if (i >= s.length) throw new Error("unterminated list");
      }
      i++;
      return list;
    }
    if (c === "{") {
      const object: Record<string, Value> = {};
      for (i++, space(); s[i] !== "}"; space()) {
        const key = String(value());
        space();
        i++; // :
        object[key] = value();
        space();
        if (s[i] === ",") i++;
        if (i >= s.length) throw new Error("unterminated dict");
      }
      i++;
      return object;
    }
    const word = /^[^,)\]}\s]*/.exec(s.slice(i))![0];
    if (!word) throw new Error(`no value at ${s.slice(i, i + 20)}`);
    i += word.length;
    return scalar(word);
  };
  const calls: [string, Record<string, Value>][] = [];
  space();
  if (s[i] === "[") i++;
  for (space(); i < s.length && s[i] !== "]"; space()) {
    const name = /^[\w.-]+/.exec(s.slice(i))?.[0];
    if (!name) throw new Error(`no call at ${s.slice(i, i + 20)}`);
    i += name.length;
    space();
    if (s[i++] !== "(") throw new Error(`no arguments for ${name}`);
    const args: Record<string, Value> = {};
    for (space(); s[i] !== ")"; space()) {
      const key = /^\w+/.exec(s.slice(i))?.[0];
      if (!key) throw new Error(`no argument name at ${s.slice(i, i + 20)}`);
      i += key.length;
      space();
      i++; // =
      args[key] = value();
      space();
      if (s[i] === ",") i++;
      if (i >= s.length) throw new Error("unterminated call");
    }
    i++;
    calls.push([name, args]);
    space();
    if (s[i] === ",") i++;
  }
  return calls;
}

const CALLS = /<\|tool_call_start\|>([\s\S]*?)<\|tool_call_end\|>/g;
/** The start of the calls: the text streamed is shown up to it. */
export const CALLS_START = "<|tool_call_start|>";
/** The special tokens left out of the text. */
const SPECIAL = /<\|im_end\|>|<\|endoftext\|>|<\|im_start\|>(assistant)?/g;

/** The text of an output being streamed: up to its tool calls, without the special tokens. */
export function streamedText(output: string): string {
  const start = output.indexOf(CALLS_START);
  return (start < 0 ? output : output.slice(0, start)).replace(SPECIAL, "").replace(/<\|?[\w_]*$/, "").trim();
}

/** The text and the tool calls of an output of the model (a malformed call left out, as llama-server does). */
export function parseOutput(output: string): { text: string; toolCalls: ChatToolCall[] } {
  const toolCalls: ChatToolCall[] = [];
  for (const match of output.matchAll(CALLS)) {
    let parsed: [string, Record<string, Value>][];
    try {
      parsed = parsePythonCalls(match[1]);
    } catch {
      continue;
    }
    for (const [name, args] of parsed) {
      toolCalls.push({ id: `call-${crypto.randomUUID()}`, type: "function", function: { name, arguments: JSON.stringify(args) } });
    }
  }
  return { text: output.replace(CALLS, "").replace(SPECIAL, "").trim(), toolCalls };
}
