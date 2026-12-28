/// <reference lib="webworker" />
/**
 * The model in the browser, in a worker (the page stays responsive): Transformers.js on WebGPU, the ONNX export of the
 * fine-tuned model (q4f16), its chat template; the state after the system message and the tools kept from one request
 * to the next (computed once: ~3000 tokens).
 */
import {
  AutoModelForCausalLM,
  DynamicCache,
  env,
  InterruptableStoppingCriteria,
  PreTrainedTokenizer,
  TextStreamer,
  type PreTrainedModel,
  type ProgressInfo,
  type Tensor,
} from "@huggingface/transformers";
import type { Template } from "@huggingface/jinja";
// the runtime of ONNX served by the app (script-src 'self'), not by a CDN
import ortMjs from "onnxruntime-web/ort-wasm-simd-threaded.asyncify.mjs?url";
import ortWasm from "onnxruntime-web/ort-wasm-simd-threaded.asyncify.wasm?url";
import { cutLoop, endsInLoop } from "./loops";
import { BROWSER_MODEL_REPO, BROWSER_MODEL_REVISION } from "./model";
import type { FromWorker, ToWorker } from "./protocol";
import { chatTemplate, renderPrefix, renderPrompt, type TemplateTokens } from "./template";

declare const self: DedicatedWorkerGlobalScope;
const post = (message: FromWorker) => self.postMessage(message);

const onnx = env.backends.onnx as { wasm?: { wasmPaths?: unknown } };
if (onnx.wasm) onnx.wasm.wasmPaths = { mjs: new URL(ortMjs, self.location.href).href, wasm: new URL(ortWasm, self.location.href).href };
// the runtime imported from its URL, not from a blob: URL (CSP)
env.useWasmCache = false;
env.allowLocalModels = false;

interface Loaded {
  tokenizer: PreTrainedTokenizer;
  model: PreTrainedModel;
  template: Template;
  tokens: TemplateTokens;
}

let loading: Promise<Loaded> | undefined;

/** [load] called again when the CDN of Hugging Face fails a download (now and then): the files already cached kept. */
function retried<T>(load: () => Promise<T>, attempts = 5): Promise<T> {
  return load().catch((e: unknown) => {
    if (attempts <= 1 || !/NetworkError|network error|Failed to fetch/i.test(String(e))) throw e;
    return retried(load, attempts - 1);
  });
}

/** A file of the model, at its revision, on Hugging Face. */
const fileUrl = (file: string) => `https://huggingface.co/${BROWSER_MODEL_REPO}/resolve/${BROWSER_MODEL_REVISION}/${file}`;

/** A file of the model, read by [read]; asked again when its download fails ([retried]). */
function modelFile<T>(file: string, read: (response: Response) => Promise<T>): Promise<T> {
  return retried(async () => {
    const response = await fetch(fileUrl(file));
    if (!response.ok) throw new Error(`${file}: HTTP ${response.status}`);
    return read(response);
  });
}

/**
 * The tokenizer of the model, from the files of its revision. Not AutoTokenizer.from_pretrained: it looks for
 * tokenizer_config.json at the revision "main" whatever the revision asked (Transformers.js 4.3.2), so the tokenizer
 * could follow main; its class (TokenizersBackend) is PreTrainedTokenizer.
 */
async function loadTokenizer(): Promise<PreTrainedTokenizer> {
  const json = (file: string) => modelFile(file, (response) => response.json());
  const [tokenizerJson, tokenizerConfig] = await Promise.all([json("tokenizer.json"), json("tokenizer_config.json")]);
  return new PreTrainedTokenizer(tokenizerJson, tokenizerConfig);
}

/** The GPU device of the model, once loaded: its loss (driver reset, memory) ends the worker's use. */
async function watchDevice(): Promise<void> {
  const webgpu = (env.backends.onnx as { webgpu?: { device?: Promise<{ lost: Promise<{ message: string; reason: string }> }> } }).webgpu;
  const device = await webgpu?.device;
  void device?.lost.then((info) => post({ type: "error", message: `GPU device lost: ${info.message || info.reason}` }));
}

function load(): Promise<Loaded> {
  loading ??= (async () => {
    const template = await modelFile("chat_template.jinja", (response) => response.text());
    const progress = (p: ProgressInfo) => {
      if (p.status === "progress_total") post({ type: "progress", loaded: p.loaded, total: p.total });
    };
    const options = { revision: BROWSER_MODEL_REVISION, progress_callback: progress };
    const [tokenizer, model] = await Promise.all([
      loadTokenizer(),
      retried(() => AutoModelForCausalLM.from_pretrained(BROWSER_MODEL_REPO, { ...options, device: "webgpu", dtype: "q4f16" })),
    ]);
    await watchDevice().catch(() => {});
    const tokens = { bos: tokenizer.bos_token ?? "", eos: tokenizer.eos_token ?? "" };
    return { tokenizer, model, template: chatTemplate(template), tokens };
  })();
  return loading;
}

/** The state of the model after a prefix of the prompt: its tokens, the tensors of its cache (on the CPU). */
interface Prefix {
  ids: number[];
  state: Record<string, Tensor>;
}

/** The states of the prefixes computed, by text: the usual one, that of the last step (another system prompt). */
const prefixes = new Map<string, Promise<Prefix>>();

/**
 * The penalty of the tokens already in the prompt or the output, the one recommended by Liquid AI for LFM2: without it,
 * the model looped on a time ("um 10:43 Uhr um 10:43 Uhr…") until the token limit.
 */
const REPETITION_PENALTY = 1.05;

/**
 * The state of the model after [text]: a generation of one token, its cache kept. On the CPU: generate replaces the
 * entries of the cache it is given and frees those on the GPU; then each request starts from this one.
 */
function prefixState({ model, tokenizer }: Loaded, text: string): Promise<Prefix> {
  let prefix = prefixes.get(text);
  if (!prefix) {
    prefix = (async () => {
      const inputs = tokenizer(text, { add_special_tokens: false });
      const cache = new DynamicCache({});
      await model.generate({ ...inputs, max_new_tokens: 1, past_key_values: cache });
      await Promise.all((Object.values(cache) as Tensor[]).map((tensor) => tensor.ort_tensor.getData(true)));
      return { ids: (inputs.input_ids as Tensor).tolist()[0].map(Number), state: { ...cache } as Record<string, Tensor> };
    })();
    prefix.catch(() => prefixes.delete(text));
    if (prefixes.size >= 2) prefixes.delete(prefixes.keys().next().value!);
    prefixes.set(text, prefix);
  }
  return prefix;
}

/** One generation at a time (one model on the GPU). */
let queue: Promise<unknown> = Promise.resolve();
/** The completions asked, from their request (waiting for the model or for another one) to their end: to stop them. */
const stoppers = new Map<number, InterruptableStoppingCriteria>();

/** The output of the model; empty when stopped before its generation (the page no longer waits for it). */
async function complete(
  { id, messages, tools, maxTokens }: Extract<ToWorker, { type: "complete" }>,
  stopper: InterruptableStoppingCriteria,
): Promise<string> {
  if (stopper.interrupted) return "";
  const loaded = await load();
  if (stopper.interrupted) return "";
  const { tokenizer, model, template, tokens } = loaded;
  const prompt = renderPrompt(template, messages, tools, tokens);
  const inputs = tokenizer(prompt, { add_special_tokens: false });
  const ids = (inputs.input_ids as Tensor).tolist()[0].map(Number);
  // the system message and the tools from the cache: the same tokens at the start of the prompt (else none)
  const [system] = messages;
  const prefixText = system?.role === "system" ? renderPrefix(template, system.content, tools, tokens) : undefined;
  const cached = prefixText && prompt.startsWith(prefixText) ? await prefixState(loaded, prefixText) : undefined;
  const reuse = cached && cached.ids.length < ids.length && cached.ids.every((token, i) => token === ids[i]);
  if (stopper.interrupted) return "";
  const past = reuse ? new DynamicCache({ ...cached.state }) : undefined;
  let output = "";
  const streamer = new TextStreamer(tokenizer, {
    skip_prompt: true,
    skip_special_tokens: false,
    callback_function: (text: string) => {
      output += text;
      post({ type: "delta", id, output });
      if (endsInLoop(output)) stopper.interrupt();
    },
  });
  try {
    const sequences = (await model.generate({
      ...inputs,
      ...(past ? { past_key_values: past } : {}),
      max_new_tokens: maxTokens,
      do_sample: false,
      repetition_penalty: REPETITION_PENALTY,
      streamer,
      stopping_criteria: stopper,
    })) as Tensor;
    const generated = (sequences.tolist()[0] as bigint[]).slice(ids.length).map(Number);
    return cutLoop(tokenizer.decode(generated, { skip_special_tokens: false }));
  } finally {
    // kept by generate when given: its tensors on the GPU (the state at the end), not those of the prefix (CPU)
    await past?.dispose();
  }
}

const errorMessage = (e: unknown) => (e instanceof Error ? e.message : String(e));

self.onmessage = ({ data }: MessageEvent<ToWorker>) => {
  switch (data.type) {
    case "load":
      load().then(
        () => post({ type: "ready" }),
        (e: unknown) => post({ type: "error", message: errorMessage(e) }),
      );
      break;
    case "prepare":
      queue = queue.then(async () => {
        const loaded = await load();
        await prefixState(loaded, renderPrefix(loaded.template, data.system, data.tools, loaded.tokens));
      }).catch(() => {});
      break;
    case "complete": {
      const stopper = new InterruptableStoppingCriteria();
      stoppers.set(data.id, stopper);
      const run = queue.then(() => complete(data, stopper)).finally(() => stoppers.delete(data.id));
      queue = run.catch(() => {});
      run.then(
        (output) => post({ type: "done", id: data.id, output }),
        (e: unknown) => post({ type: "error", id: data.id, message: errorMessage(e) }),
      );
      break;
    }
    case "abort":
      stoppers.get(data.id)?.interrupt();
      break;
  }
};
