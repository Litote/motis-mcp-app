// The prompt of a request, as transformers renders it (the training): the chat template of a Hugging Face repository,
// rendered by @huggingface/jinja; shared by the pages of WebLLM (page.js) and of Transformers.js (tjs.js).
import { Template } from "./jinja.js";

/** The chat template of a Hugging Face repository (repo@revision), fixed for @huggingface/jinja. */
export async function chatTemplate(repoAtRevision) {
  const [repo, revision = "main"] = repoAtRevision.split("@");
  const url = (file) => `https://huggingface.co/${repo}/resolve/${revision}/${file}`;
  const jinja = await fetch(url("chat_template.jinja"));
  const text = jinja.ok ? await jinja.text() : (await (await fetch(url("tokenizer_config.json"))).json()).chat_template;
  if (!text) throw new Error(`no chat template in ${repoAtRevision}`);
  // LFM2: {% generation %} (the tokens of the assistant, for training) unknown to @huggingface/jinja, no output; the
  // string filter of a boolean or None as Python (True, not true), as the arguments of the past calls were trained
  return new Template(text.replace(/\{%-?\s*(end)?generation\s*-?%\}/g, "")
    .replace("{{- arg_value | string -}}",
      '{%- if arg_value is boolean -%}{{- "True" if arg_value else "False" -}}{%- elif arg_value is none -%}{{- "None" -}}{%- else -%}{{- arg_value | string -}}{%- endif -%}'));
}

/**
 * OpenAI messages for the template: the arguments of the tool calls as objects, not JSON strings; the name of the
 * tool on its results (from the call of the same id: FunctionGemma requires it).
 */
export function templateMessages(messages) {
  const names = new Map(messages.flatMap((m) => m.tool_calls?.map((c) => [c.id, c.function.name]) ?? []));
  const parsed = (args) => typeof args === "string" ? JSON.parse(args || "{}") : args;
  return messages.map((m) => {
    if (m.role === "assistant" && m.tool_calls) {
      return { ...m, tool_calls: m.tool_calls.map((c) => ({ ...c, function: { ...c.function, arguments: parsed(c.function.arguments) } })) };
    }
    return m.role === "tool" && !m.name && names.has(m.tool_call_id) ? { ...m, name: names.get(m.tool_call_id) } : m;
  });
}

/** The prompt of an OpenAI chat completion request. */
export function renderPrompt(template, request, bosToken, eosToken) {
  return template.render({
    messages: templateMessages(request.messages),
    tools: request.tools?.length ? request.tools : undefined,
    add_generation_prompt: true,
    enable_thinking: false,
    bos_token: bosToken,
    eos_token: eosToken,
  });
}

/**
 * The start of the prompt the same from one question to the next: the system message and the tools (the context of
 * the question in the user message), when the prompt starts with it; else undefined, as with a template refusing a
 * conversation without a question (Qwen3.5).
 */
export function renderPrefix(template, request, bosToken, eosToken) {
  const [system] = request.messages;
  if (system?.role !== "system") return undefined;
  let prefix;
  try {
    prefix = template.render({
      messages: [system],
      tools: request.tools?.length ? request.tools : undefined,
      add_generation_prompt: false,
      enable_thinking: false,
      bos_token: bosToken,
      eos_token: eosToken,
    });
  } catch {
    return undefined;
  }
  return renderPrompt(template, request, bosToken, eosToken).startsWith(prefix) ? prefix : undefined;
}
