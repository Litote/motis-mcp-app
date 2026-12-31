// The tool calls in an output of the model, for the OpenAI messages (as llama-server reads them), in the format of
// its family: gemma4 (<|tool_call>call:NAME{...}<tool_call|>), json (Qwen3: <tool_call>{"name", "arguments"}</tool_call>)
// xml (Qwen3.5: <tool_call><function=NAME><parameter=P>value</parameter></function></tool_call>) or pythonic (LFM2:
// <|tool_call_start|>[NAME(p='value', n=1), ...]<|tool_call_end|>) or functiongemma (that of Gemma 4, but
// <start_function_call>call:NAME{key:<escape>str<escape>}<end_function_call>).
// The pythonic format: read by the application itself (its model is LFM2), for the same calls in the evaluation.
import { readPythonCalls } from "../../web/src/browserModel/toolCalls.ts";

/** The index of the first character of [s] from [i] that is not a space. */
function skipSpaces(s, i) {
  while (/\s/.test(s[i] ?? "")) i++;
  return i;
}

/** Reads the items of a list or an object from [i] to [close]: [item] reads one, returns the index after it. */
function parseItems(s, i, close, item) {
  i = skipSpaces(s, i);
  while (s[i] !== close) {
    i = skipSpaces(s, item(i));
    if (s[i] === ",") i = skipSpaces(s, i + 1);
    if (i >= s.length) throw new Error(`unterminated, ${close} expected`);
  }
  return i + 1;
}

/**
 * A value of a tool call of Gemma 4: strings between <|"|>, numbers, true, false, null, [lists] and {objects} whose keys
 * are bare. Returns [value, index after it].
 */
export function parseValue(s, i, Q = '<|"|>') {
  i = skipSpaces(s, i);
  if (s.startsWith(Q, i)) {
    const end = s.indexOf(Q, i + Q.length);
    if (end < 0) throw new Error("unterminated string");
    return [s.slice(i + Q.length, end), end + Q.length];
  }
  if (s[i] === "{") {
    const object = {};
    const end = parseItems(s, i + 1, "}", (at) => {
      const colon = s.indexOf(":", at);
      if (colon < 0) throw new Error("key without value");
      const [value, next] = parseValue(s, colon + 1, Q);
      object[s.slice(at, colon).trim()] = value;
      return next;
    });
    return [object, end];
  }
  if (s[i] === "[") {
    const list = [];
    const end = parseItems(s, i + 1, "]", (at) => {
      const [value, next] = parseValue(s, at, Q);
      list.push(value);
      return next;
    });
    return [list, end];
  }
  const match = /^[^,}\]]*/.exec(s.slice(i))[0];
  // the end, or a stray } or ]: read as an empty value, it would never be passed (endless loop of the lists)
  if (!match.trim()) throw new Error(`no value at ${s.slice(i, i + 20)}`);
  return [scalar(match.trim()), i + match.length];
}

const WORDS = new Map([["true", true], ["false", false], ["null", null]]);

/** A bare value: true, false, null, a number, else the text. */
function scalar(word) {
  if (WORDS.has(word)) return WORDS.get(word);
  return Number.isNaN(Number(word)) ? word : Number(word);
}

/**
 * A parameter of the xml format: a JSON value (number, boolean, list, object), else the text itself; the text too when
 * the [schema] of the parameter is a string (the id 8011160 of a stop): the format has no quotes to tell it.
 */
function xmlValue(text, schema) {
  const types = [schema?.type ?? []].flat().filter((type) => type !== "null");
  if (types.length && types.every((type) => type === "string")) return text;
  if (/^(true|false)$/i.test(text.trim())) return text.trim().toLowerCase() === "true"; // True, as Python writes it
  if (/^(true|false|null|-?\d[\d.eE+-]*|\[[\s\S]*\]|\{[\s\S]*\})$/.test(text.trim())) {
    try {
      return JSON.parse(text.trim());
    } catch {
      // the text
    }
  }
  return text;
}

/** The JSON schema of the parameter [name] of [tool] in the OpenAI [tools]. */
function parameterSchema(tools, tool, name) {
  return tools.find((t) => t.function?.name === tool)?.function.parameters?.properties?.[name];
}

/** The formats: start, the marker opening a call; read, the call (pythonic: the calls) of a match of pattern. */
const CALLS = {
  gemma4: {
    start: "<|tool_call>",
    pattern: /<\|tool_call>call:([\w.-]+)(\{[\s\S]*?)<tool_call\|>/g,
    read: (match) => [match[1], parseValue(match[2], 0)[0]],
  },
  functiongemma: {
    start: "<start_function_call>",
    pattern: /<start_function_call>call:([\w.-]+)(\{[\s\S]*?)<end_function_call>/g,
    read: (match) => [match[1], parseValue(match[2], 0, "<escape>")[0]],
  },
  json: {
    start: "<tool_call>",
    pattern: /<tool_call>\s*(\{[\s\S]*?\})\s*<\/tool_call>/g,
    read: (match) => {
      const call = JSON.parse(match[1]);
      return [call.name, typeof call.arguments === "string" ? JSON.parse(call.arguments) : call.arguments ?? {}];
    },
  },
  xml: {
    start: "<tool_call>",
    pattern: /<tool_call>\s*<function=([^>\s]+)>([\s\S]*?)<\/function>\s*<\/tool_call>/g,
    read: (match, tools) => [match[1], Object.fromEntries([...match[2].matchAll(/<parameter=([^>\s]+)>\n?([\s\S]*?)\n?<\/parameter>/g)]
      .map((p) => [p[1], xmlValue(p[2], parameterSchema(tools, match[1], p[1]))]))],
  },
  pythonic: {
    start: "<|tool_call_start|>",
    pattern: /<\|tool_call_start\|>([\s\S]*?)<\|tool_call_end\|>/g,
    // a malformed call with its text, as the application reads it
    read: (match) => readPythonCalls(match[1]),
  },
};

/**
 * The text and the tool calls of an output of the model, in the format of its family (see CALLS). The ids are unique in
 * the conversation, not only in the output: the results of the tools are matched to their call by them (chat.js).
 * A malformed call is left out (a pythonic one kept with its text, as the application does), and one not closed too
 * (cut by the token limit). [tools]: those
 * of the request, for the types of the parameters (xml).
 */
export function parseOutput(output, format = "gemma4", tools = []) {
  const { start, pattern, read } = CALLS[format];
  const toolCalls = [];
  for (const match of output.matchAll(pattern)) {
    let parsed;
    try {
      parsed = format === "pythonic" ? read(match) : [read(match, tools)];
    } catch {
      continue; // malformed
    }
    for (const [name, args] of parsed) {
      toolCalls.push({ id: `call-${crypto.randomUUID()}`, type: "function", function: { name, arguments: JSON.stringify(args) } });
    }
  }
  const text = output.replace(pattern, "").split(start)[0]
    .replace(/<think>[\s\S]*?<\/think>/g, "")
    .replace(/<turn\|>|<\|tool_response>|<eos>|<\|im_end\|>|<\|endoftext\|>|<end_of_turn>|<start_function_response>/g, "")
    .trim();
  return { text, toolCalls };
}
