// The reading of the tool calls of Gemma 4 (toolcalls.js), on outputs of the model.
import { test } from "node:test";
import assert from "node:assert/strict";

import { parseOutput } from "./toolcalls.js";

test("a tool call: strings, numbers, booleans, lists and objects", () => {
  const out = parseOutput('<|tool_call>call:plan_journey{from:<|"|>Paris Bercy<|"|>,to:<|"|>Nevers, gare<|"|>,wheelchair:true,maxTransfers:2,modes:[<|"|>TRAM<|"|>,<|"|>BUS<|"|>],via:{lat:48.8,lon:2.3}}<tool_call|>');
  assert.equal(out.text, "");
  assert.equal(out.toolCalls.length, 1);
  assert.equal(out.toolCalls[0].function.name, "plan_journey");
  assert.deepEqual(JSON.parse(out.toolCalls[0].function.arguments),
    { from: "Paris Bercy", to: "Nevers, gare", wheelchair: true, maxTransfers: 2, modes: ["TRAM", "BUS"], via: { lat: 48.8, lon: 2.3 } });
});

test("text and two calls, the end of turn left out", () => {
  const out = parseOutput('Je cherche.<|tool_call>call:departures{stop:<|"|>Lyon Part-Dieu<|"|>}<tool_call|><|tool_call>call:search_places{text:<|"|>Lyon<|"|>}<tool_call|><turn|>');
  assert.equal(out.text, "Je cherche.");
  assert.deepEqual(out.toolCalls.map((c) => c.function.name), ["departures", "search_places"]);
});

test("the ids of the calls differ from one output to the next", () => {
  const output = "<|tool_call>call:search_places{text:<|\"|>Lyon<|\"|>}<tool_call|>".repeat(2);
  const ids = [...parseOutput(output).toolCalls, ...parseOutput(output).toolCalls].map((c) => c.id);
  assert.equal(new Set(ids).size, 4);
});

test("an answer without call", () => {
  assert.deepEqual(parseOutput("Le prochain train part à 17:57.<turn|>"), { text: "Le prochain train part à 17:57.", toolCalls: [] });
});

test("json (Qwen3): a call after an empty thought", () => {
  const out = parseOutput('<think>\n\n</think>\n\n<tool_call>\n{"name": "departures", "arguments": {"stop": "Lyon Part-Dieu", "language": "fr"}}\n</tool_call><|im_end|>', "json");
  assert.equal(out.text, "");
  assert.equal(out.toolCalls[0].function.name, "departures");
  assert.deepEqual(JSON.parse(out.toolCalls[0].function.arguments), { stop: "Lyon Part-Dieu", language: "fr" });
});

test("xml (Qwen3.5): text, numbers, booleans and lists of the parameters", () => {
  const out = parseOutput("Je cherche.\n<tool_call>\n<function=plan_journey>\n<parameter=from>\nParis Bercy\n</parameter>\n<parameter=wheelchair>\nTrue\n</parameter>\n<parameter=maxTransfers>\n2\n</parameter>\n<parameter=modes>\n[\"TRAM\", \"BUS\"]\n</parameter>\n<parameter=to>\n10 rue de la Paix\n</parameter>\n</function>\n</tool_call>", "xml");
  assert.equal(out.text, "Je cherche.");
  assert.deepEqual(JSON.parse(out.toolCalls[0].function.arguments),
    { from: "Paris Bercy", wheelchair: true, maxTransfers: 2, modes: ["TRAM", "BUS"], to: "10 rue de la Paix" });
});

test("pythonic (LFM2): two calls, escapes, numbers, booleans, None and lists", () => {
  const out = parseOutput("<|tool_call_start|>[departures(stop='L\\'Isle-Adam', language=\"fr\"), plan_journey(from='Paris Bercy', to='Nevers', maxTransfers=2, wheelchair=True, via=None, modes=['TRAM', 'BUS'])]<|tool_call_end|>Je cherche.<|im_end|>", "pythonic");
  assert.equal(out.text, "Je cherche.");
  assert.deepEqual(out.toolCalls.map((c) => [c.function.name, JSON.parse(c.function.arguments)]), [
    ["departures", { stop: "L'Isle-Adam", language: "fr" }],
    ["plan_journey", { from: "Paris Bercy", to: "Nevers", maxTransfers: 2, wheelchair: true, via: null, modes: ["TRAM", "BUS"] }],
  ]);
});

test("functiongemma: a call, the response turn it ends on", () => {
  const out = parseOutput("<start_function_call>call:plan_journey{from:<escape>Paris Bercy<escape>,to:<escape>Nevers<escape>,wheelchair:true,modes:[<escape>TRAM<escape>]}<end_function_call><start_function_response>", "functiongemma");
  assert.equal(out.text, "");
  assert.deepEqual(JSON.parse(out.toolCalls[0].function.arguments), { from: "Paris Bercy", to: "Nevers", wheelchair: true, modes: ["TRAM"] });
});

test("a malformed call: no call, no endless recursion", () => {
  const out = parseOutput("<start_function_call>call:departures{stop<escape>Lyon<escape>,[x<end_function_call>", "functiongemma");
  assert.equal(out.toolCalls.length, 0);
});

test("a list not closed: no call read, no endless loop", () => {
  const python = (call) => `<|tool_call_start|>[${call}]<|tool_call_end|>`;
  // pythonic: the call kept with its text, the agent tells the model (as the application does)
  const malformed = (call) => parseOutput(python(call), "pythonic").toolCalls.map((c) => JSON.parse(c.function.arguments)._malformed);
  assert.deepEqual(malformed("plan_journey(from='A', modes=['TRAM')"), ["[plan_journey(from='A', modes=['TRAM')]"]);
  assert.deepEqual(malformed("plan_journey(from='A', modes=('TRAM'])"), ["[plan_journey(from='A', modes=('TRAM'])]"]);
  assert.deepEqual(malformed("plan_journey(from=, to='B')"), ["[plan_journey(from=, to='B')]"]);
  assert.equal(parseOutput('<|tool_call>call:plan_journey{modes:[<|"|>TRAM<|"|>}<tool_call|>').toolCalls.length, 0);
});

test("pythonic: a call with a character missing kept with its text, as the application does", () => {
  const { toolCalls } = parseOutput('<|tool_call_start|>[departures(stop "A")]<|tool_call_end|>', "pythonic");
  assert.deepEqual(toolCalls.map((c) => [c.function.name, JSON.parse(c.function.arguments)]), [["departures", { _malformed: '[departures(stop "A")]' }]]);
});

test("a call cut by the token limit: neither a call nor text", () => {
  const cut = {
    pythonic: '<|tool_call_start|>[departures(stop="A"',
    gemma4: '<|tool_call>call:departures{stop:<|"|>A',
    functiongemma: "<start_function_call>call:departures{stop:<escape>A",
    json: '<tool_call>\n{"name": "departures", "argum',
    xml: "<tool_call>\n<function=departures>\n<parameter=stop>\nA",
  };
  for (const [format, call] of Object.entries(cut)) {
    assert.deepEqual(parseOutput(`Je cherche.${call}`, format), { text: "Je cherche.", toolCalls: [] }, format);
  }
});

test("xml: the digits of a string parameter kept as text", () => {
  const output = "<tool_call>\n<function=departures>\n<parameter=stop>\n8011160\n</parameter>\n<parameter=count>\n5\n</parameter>\n</function>\n</tool_call>";
  const tools = [{ type: "function", function: { name: "departures", parameters: { properties: { stop: { type: ["string", "null"] }, count: { type: "integer" } } } } }];
  assert.deepEqual(JSON.parse(parseOutput(output, "xml", tools).toolCalls[0].function.arguments), { stop: "8011160", count: 5 });
});

test("gemma4: spaces around the values, the keys and the commas", () => {
  const out = parseOutput('<|tool_call>call:plan_journey{ from: <|"|>Paris, Bercy<|"|> , to: <|"|>Nevers<|"|>, modes: [ <|"|>TRAM<|"|> , <|"|>BUS<|"|> ], maxTransfers: 2 }<tool_call|>');
  assert.deepEqual(JSON.parse(out.toolCalls[0].function.arguments), { from: "Paris, Bercy", to: "Nevers", modes: ["TRAM", "BUS"], maxTransfers: 2 });
});
