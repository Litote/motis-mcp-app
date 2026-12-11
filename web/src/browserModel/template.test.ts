import { describe, expect, it } from "vitest";
import { chatTemplate, renderPrefix, renderPrompt } from "./template";
import type { ChatMessage, ChatTool } from "../openrouter";

/** A template in the shape of that of LFM2.5 (chat_template.jinja): tools in the system message, pythonic calls. */
const TEMPLATE = `{{- bos_token -}}
{%- for message in messages -%}
{{- "<|im_start|>" + message.role + "\\n" -}}
{%- if message.role == "system" and tools -%}{{- "List of tools: " + (tools | tojson) + "\\n" -}}{%- endif -%}
{%- if message.content -%}{{- message.content -}}{%- endif -%}
{%- if message.tool_calls -%}{% generation %}{{- "<|tool_call_start|>[" -}}
{%- for call in message.tool_calls -%}{{- call.function.name + "(" -}}
{%- for arg_name, arg_value in call.function.arguments | items -%}{{- arg_name + "=" -}}{{- arg_value | string -}}{%- endfor -%}
{{- ")" -}}{%- endfor -%}{{- "]<|tool_call_end|>" -}}{% endgeneration %}{%- endif -%}
{{- "<|im_end|>\\n" -}}
{%- endfor -%}
{%- if add_generation_prompt -%}{{- "<|im_start|>assistant\\n" -}}{%- endif -%}`;

const tokens = { bos: "<|startoftext|>", eos: "<|im_end|>" };
const tools: ChatTool[] = [{ type: "function", function: { name: "departures", parameters: { type: "object" } } }];

describe("template", () => {
  const template = chatTemplate(TEMPLATE);

  it("renders the prompt, the start of the answer at its end, the booleans of the past calls as Python", () => {
    const messages: ChatMessage[] = [
      { role: "system", content: "Be brief." },
      { role: "user", content: "Next tram?" },
      {
        role: "assistant",
        content: null,
        tool_calls: [{ id: "c1", type: "function", function: { name: "departures", arguments: '{"wheelchair":true}' } }],
      },
    ];
    const prompt = renderPrompt(template, messages, tools, tokens);
    expect(prompt.startsWith("<|startoftext|><|im_start|>system\nList of tools: ")).toBe(true);
    expect(prompt).toContain("<|tool_call_start|>[departures(wheelchair=True)]<|tool_call_end|>");
    expect(prompt.endsWith("<|im_start|>assistant\n")).toBe(true);
  });

  it("the prefix: the system message and the tools, the start of every prompt of the same system prompt", () => {
    const prefix = renderPrefix(template, "Be brief.", tools, tokens);
    const prompt = renderPrompt(template, [{ role: "system", content: "Be brief." }, { role: "user", content: "Hi" }], tools, tokens);
    expect(prompt.startsWith(prefix)).toBe(true);
    expect(prefix.endsWith("Be brief.<|im_end|>\n")).toBe(true);
  });
});
