// The tool calls in an output of the model, for the OpenAI messages (as llama-server reads them), in the format of
// its family: gemma4 (<|tool_call>call:NAME{...}<tool_call|>), json (Qwen3: <tool_call>{"name", "arguments"}</tool_call>)
// xml (Qwen3.5: <tool_call><function=NAME><parameter=P>value</parameter></function></tool_call>) or pythonic (LFM2:
// <|tool_call_start|>[NAME(p='value', n=1), ...]<|tool_call_end|>) or functiongemma (that of Gemma 4, but
// <start_function_call>call:NAME{key:<escape>str<escape>}<end_function_call>).

/**
 * A value of a tool call of Gemma 4: strings between <|"|>, numbers, true, false, null, [lists] and {objects} whose keys
 * are bare. Returns [value, index after it].
 */
export function parseValue(s, i, Q = '<|"|>') {
  if (s.startsWith(Q, i)) {
    const end = s.indexOf(Q, i + Q.length);
    if (end < 0) throw new Error("unterminated string");
    return [s.slice(i + Q.length, end), end + Q.length];
  }
  if (s[i] === "{") {
    const object = {};
    i++;
    while (s[i] !== "}") {
      const colon = s.indexOf(":", i);
      if (colon < 0) throw new Error("key without value");
      const key = s.slice(i, colon).trim();
      const [value, next] = parseValue(s, colon + 1, Q);
      object[key] = value;
      i = s[next] === "," ? next + 1 : next;
      if (i >= s.length) throw new Error("unterminated object");
    }
    return [object, i + 1];
  }
  if (s[i] === "[") {
    const list = [];
    i++;
    while (s[i] !== "]") {
      const [value, next] = parseValue(s, i, Q);
      list.push(value);
      i = s[next] === "," ? next + 1 : next;
      if (i >= s.length) throw new Error("unterminated list");
    }
    return [list, i + 1];
  }
  const match = /^[^,}\]]*/.exec(s.slice(i))[0];
  // a stray } or ]: read as an empty value, it would never be passed (endless loop of the lists)
  if (!match.trim()) throw new Error(`no value at ${s.slice(i, i + 20)}`);
  return [scalar(match.trim()), i + match.length];
}

/** A bare value: true, false, null, a number, else the text. */
function scalar(word) {
  return word === "true" ? true : word === "false" ? false : word === "null" ? null
    : word !== "" && !Number.isNaN(Number(word)) ? Number(word) : word;
}

/** A parameter of the xml format: a JSON value (number, boolean, list, object), else the text itself. */
function xmlValue(text) {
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

/**
 * The calls of the pythonic format: NAME(key=value, ...), separated by commas; values are Python literals ('str' or
 * "str" with backslash escapes, numbers, True, False, None, [lists], {dicts}).
 */
export function parsePythonCalls(s) {
  let i = 0;
  const space = () => { while (/\s/.test(s[i] ?? "")) i++; };
  const value = () => {
    space();
    const c = s[i];
    if (c === "'" || c === '"') {
      let out = "";
      for (i++; s[i] !== c; i++) {
        if (i >= s.length) throw new Error("unterminated string");
        if (s[i] === "\\") {
          const e = s[++i];
          out += { n: "\n", r: "\r", t: "\t" }[e] ?? e;
        } else out += s[i];
      }
      i++;
      return out;
    }
    if (c === "[" || c === "(") {
      const close = c === "[" ? "]" : ")";
      const list = [];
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
      const object = {};
      for (i++, space(); s[i] !== "}"; space()) {
        const key = value();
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
    const word = /^[^,)\]}\s]*/.exec(s.slice(i))[0];
    // a stray ), ] or }: read as an empty value, it would never be passed (endless loop of the lists)
    if (!word) throw new Error(`no value at ${s.slice(i, i + 20)}`);
    i += word.length;
    return word === "None" ? null : word === "True" ? true : word === "False" ? false : scalar(word);
  };
  const calls = [];
  space();
  if (s[i] === "[") i++;
  for (space(); i < s.length && s[i] !== "]"; space()) {
    const name = /^[\w.-]+/.exec(s.slice(i))?.[0];
    if (!name) throw new Error(`no call at ${s.slice(i, i + 20)}`);
    i += name.length;
    space();
    i++; // (
    const args = {};
    for (space(); s[i] !== ")"; space()) {
      const key = /^\w+/.exec(s.slice(i))[0];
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

const CALLS = {
  gemma4: {
    pattern: /<\|tool_call>call:([\w.-]+)(\{[\s\S]*?)<tool_call\|>/g,
    read: (match) => [match[1], parseValue(match[2], 0)[0]],
  },
  functiongemma: {
    pattern: /<start_function_call>call:([\w.-]+)(\{[\s\S]*?)<end_function_call>/g,
    read: (match) => [match[1], parseValue(match[2], 0, "<escape>")[0]],
  },
  json: {
    pattern: /<tool_call>\s*(\{[\s\S]*?\})\s*<\/tool_call>/g,
    read: (match) => {
      const call = JSON.parse(match[1]);
      return [call.name, typeof call.arguments === "string" ? JSON.parse(call.arguments) : call.arguments ?? {}];
    },
  },
  xml: {
    pattern: /<tool_call>\s*<function=([^>\s]+)>([\s\S]*?)<\/function>\s*<\/tool_call>/g,
    read: (match) => [match[1], Object.fromEntries([...match[2].matchAll(/<parameter=([^>\s]+)>\n?([\s\S]*?)\n?<\/parameter>/g)]
      .map((p) => [p[1], xmlValue(p[2])]))],
  },
  pythonic: {
    pattern: /<\|tool_call_start\|>([\s\S]*?)<\|tool_call_end\|>/g,
    read: (match) => parsePythonCalls(match[1]),
  },
};

/**
 * The text and the tool calls of an output of the model, in the format of its family (see CALLS). The ids are unique in
 * the conversation, not only in the output: the results of the tools are matched to their call by them (chat.js).
 */
export function parseOutput(output, format = "gemma4") {
  const { pattern, read } = CALLS[format];
  const toolCalls = [];
  for (const match of output.matchAll(pattern)) {
    let parsed;
    try {
      parsed = format === "pythonic" ? read(match) : [read(match)];
    } catch {
      continue; // malformed: no call, as llama-server leaves it in the text
    }
    for (const [name, args] of parsed) {
      toolCalls.push({ id: `call-${crypto.randomUUID()}`, type: "function", function: { name, arguments: JSON.stringify(args) } });
    }
  }
  const text = output.replace(pattern, "")
    .replace(/<think>[\s\S]*?<\/think>/g, "")
    .replace(/<turn\|>|<\|tool_response>|<eos>|<\|im_end\|>|<\|endoftext\|>|<end_of_turn>|<start_function_response>/g, "")
    .trim();
  return { text, toolCalls };
}
