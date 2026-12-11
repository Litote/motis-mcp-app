/**
 * The prompt of a chat completion request for the model in the browser, as transformers renders it for the training:
 * the chat template of the model (chat_template.jinja of its repository), rendered by @huggingface/jinja.
 */
import { Template } from "@huggingface/jinja";
import type { ChatMessage, ChatTool } from "../openrouter";

/**
 * The chat template [text] of LFM2, readable by @huggingface/jinja: without its {% generation %} tags (the tokens of
 * the assistant, for the training only), the booleans and None of the arguments of the past calls written as Python
 * (True, not true), as they were trained.
 */
export function chatTemplate(text: string): Template {
  return new Template(
    text
      .replace(/\{%-?\s*(end)?generation\s*-?%\}/g, "")
      .replace(
        "{{- arg_value | string -}}",
        '{%- if arg_value is boolean -%}{{- "True" if arg_value else "False" -}}{%- elif arg_value is none -%}' +
          '{{- "None" -}}{%- else -%}{{- arg_value | string -}}{%- endif -%}',
      ),
  );
}

/** The messages for the template: the arguments of the tool calls as objects, not JSON strings. */
export function templateMessages(messages: readonly ChatMessage[]): unknown[] {
  return messages.map((m) =>
    m.role === "assistant" && m.tool_calls
      ? {
          ...m,
          tool_calls: m.tool_calls.map((c) => ({
            ...c,
            function: { ...c.function, arguments: JSON.parse(c.function.arguments || "{}") as unknown },
          })),
        }
      : m,
  );
}

/** The special tokens of the template. */
export interface TemplateTokens {
  bos: string;
  eos: string;
}

function render(template: Template, messages: readonly ChatMessage[], tools: readonly ChatTool[], generation: boolean, tokens: TemplateTokens) {
  return template.render({
    messages: templateMessages(messages),
    tools: tools.length ? tools : undefined,
    add_generation_prompt: generation,
    enable_thinking: false,
    bos_token: tokens.bos,
    eos_token: tokens.eos,
  });
}

/** The prompt of [messages] and [tools], the start of the answer of the assistant at its end. */
export function renderPrompt(template: Template, messages: readonly ChatMessage[], tools: readonly ChatTool[], tokens: TemplateTokens): string {
  return render(template, messages, tools, true, tokens);
}

/**
 * The start of the prompt the same from one question to the next: the system message and the tools (the context of the
 * question is in the user message). Its state is computed once.
 */
export function renderPrefix(template: Template, system: string, tools: readonly ChatTool[], tokens: TemplateTokens): string {
  return render(template, [{ role: "system", content: system }], tools, false, tokens);
}
