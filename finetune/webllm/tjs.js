// The model in the browser with Transformers.js (ONNX Runtime Web, WebGPU) instead of WebLLM: the models without a
// model library of WebLLM (FunctionGemma), any ONNX export of the Hugging Face Hub. The prompt and the tool calls as
// page.js. bridge.mjs calls window.complete with OpenAI chat completion requests.
//
// URL parameters: base, the Hugging Face repository of the ONNX model (e.g. onnx-community/functiongemma-270m-it-ONNX);
// dtype, its weights (default q4f16); template, the repository (repo@revision) of the chat template, default base;
// model, the URL of a fine-tuning of base in the same layout (onnx_patch.py: bridge.mjs serves it at /local), its files
// instead of those of base (the tool call format and the template still of base); cache=0, no cache of the prompt
// prefix (else the state of the model after the system message and the tools kept, the same for each question).
import { AutoModelForCausalLM, AutoTokenizer, DynamicCache, env, InterruptableStoppingCriteria, TextStreamer } from "./transformers.js";
import { chatTemplate, renderPrefix, renderPrompt } from "./chat.js";
import { parseOutput } from "./toolcalls.js";
// the generation as the application runs it (worker.ts): the loops cut, the penalty of LFM2
import { cutLoop, endsInLoop, REPETITION_PENALTY } from "../../web/src/browserModel/loops.ts";

const params = new URLSearchParams(location.search);
const status = (text) => console.log(`[status] ${text}`);

/** The format of the tool calls of a model, by its name. */
const CALL_FORMATS = [
  [/functiongemma/i, "functiongemma"],
  [/LFM2/i, "pythonic"],
  [/Qwen3\.5/i, "xml"],
  [/Qwen3/i, "json"],
  [/gemma-4/i, "gemma4"],
];

async function load() {
  const adapter = await navigator.gpu?.requestAdapter();
  if (!adapter) throw new Error("no WebGPU adapter");
  status(`WebGPU: ${adapter.info?.vendor} ${adapter.info?.architecture}, shader-f16 ${adapter.features.has("shader-f16")}`);
  const repo = params.get("base") || "onnx-community/functiongemma-270m-it-ONNX";
  const dtype = params.get("dtype") || "q4f16";
  const files = params.get("model");
  if (files) {
    // <model>/resolve/main/<file>, as the Hub; not in the cache of the browser: the same URL for each fine-tuning
    env.remoteHost = `${files}/`;
    env.remotePathTemplate = "resolve/{revision}/";
    env.allowLocalModels = false;
    env.useBrowserCache = false;
  }
  const calls = params.get("calls") || CALL_FORMATS.find(([re]) => re.test(repo))?.[1];
  if (!calls) throw new Error(`no tool call format for ${repo}`);
  // the template of the model itself, not the copy of an export when older (LFM2.5 of onnx-community: it fails on a
  // tool call without text)
  const lfm = /LFM2\.5-(350M|1\.2B-Instruct)/.exec(repo);
  const templateRepo = params.get("template") || (lfm ? `LiquidAI/LFM2.5-${lfm[1]}` : repo);
  const from = files ? ` from ${files}` : "";
  status(`model ${repo}${from} (${dtype}), template ${templateRepo}, tool calls ${calls}, Transformers.js ${env.version}`);
  const template = await chatTemplate(templateRepo);
  const progress = (p) => p.status === "progress" ? status(`${p.file} ${Math.round(p.progress)}%`) : p.status === "done" && status(`${p.file} done`);
  // the CDN of Hugging Face fails a download now and then: again, the files already in the cache kept
  for (let attempt = 1; ; attempt++) {
    try {
      const tokenizer = await AutoTokenizer.from_pretrained(repo);
      const model = await AutoModelForCausalLM.from_pretrained(repo, { device: "webgpu", dtype, progress_callback: progress });
      const eos = [model.generation_config?.eos_token_id ?? tokenizer.eos_token_id].flat().map(Number);
      return { tokenizer, model, template, calls, eos };
    } catch (e) {
      if (attempt === 10 || !/NetworkError|network error|Failed to fetch/i.test(String(e))) throw e;
      status(`download failed (${e.message}), attempt ${attempt + 1}`);
    }
  }
}

/** [load], its end told to bridge.mjs (GET /health). */
async function loadTold() {
  try {
    const loaded = await load();
    window.ready = true;
    status("ready");
    return loaded;
  } catch (e) {
    window.failed = String(e?.stack || e);
    status(`failed: ${window.failed}`);
    throw e;
  }
}

const ready = loadTold();

let queue = Promise.resolve();

const useCache = params.get("cache") !== "0";
/** The state of the model after the prefix of the prompt (renderPrefix): { text, ids, state }, the tensors on the CPU. */
let prefix;

/**
 * The state of the model after [text]: a generation of one token, its cache kept. On the CPU: generate replaces the
 * entries of the cache it is given and frees those on the GPU; then each request starts from this one.
 */
async function prefixState(model, tokenizer, text) {
  if (prefix?.text === text) return prefix;
  const inputs = tokenizer(text, { add_special_tokens: false });
  const cache = new DynamicCache({});
  await model.generate({ ...inputs, max_new_tokens: 1, past_key_values: cache });
  for (const tensor of Object.values(cache)) await tensor.ort_tensor.getData(true);
  prefix = { text, ids: inputs.input_ids.tolist()[0].map(Number), state: { ...cache } };
  status(`prompt prefix: ${prefix.ids.length} tokens in cache`);
  return prefix;
}

window.complete = async (request) => {
  const { tokenizer, model, template, calls, eos } = await ready;
  // the <bos> in the text, as the template puts it: none added by the tokenizer
  const prompt = renderPrompt(template, request, tokenizer.bos_token ?? "", tokenizer.eos_token ?? "");
  const run = queue.then(async () => {
    const started = performance.now();
    const inputs = tokenizer(prompt, { add_special_tokens: false });
    const promptTokens = inputs.input_ids.dims.at(-1);
    // the system message and the tools from the cache: the same tokens at the start of the prompt (else none)
    const prefixText = useCache ? renderPrefix(template, request, tokenizer.bos_token ?? "", tokenizer.eos_token ?? "") : undefined;
    const cached = prefixText && await prefixState(model, tokenizer, prefixText);
    const ids = cached && inputs.input_ids.tolist()[0].map(Number);
    const reuse = cached && cached.ids.length < promptTokens && cached.ids.every((id, i) => id === ids[i]);
    const past = reuse ? new DynamicCache({ ...cached.state }) : undefined;
    const prefillStarted = performance.now();
    let firstToken; // the time of the first generated token: the prefill done
    let puts = 0;
    const stopper = new InterruptableStoppingCriteria();
    let streamed = "";
    const streamer = new TextStreamer(tokenizer, {
      skip_prompt: true,
      skip_special_tokens: false,
      callback_function: (text) => {
        streamed += text;
        if (endsInLoop(streamed)) stopper.interrupt();
      },
    });
    const put = streamer.put.bind(streamer);
    streamer.put = (value) => {
      if (++puts === 2) firstToken = performance.now();
      put(value);
    };
    const temperature = request.temperature ?? 0;
    let sequences;
    try {
      sequences = await model.generate({
        ...inputs,
        ...(past ? { past_key_values: past } : {}),
        max_new_tokens: request.max_tokens ?? 1024,
        do_sample: temperature > 0,
        ...(temperature > 0 ? { temperature } : {}),
        ...(calls === "pythonic" ? { repetition_penalty: REPETITION_PENALTY } : {}),
        streamer,
        stopping_criteria: stopper,
      });
    } finally {
      // kept by generate when given: its tensors of the GPU (the state at the end), not those of the prefix (CPU)
      await past?.dispose();
    }
    const ended = performance.now();
    const generated = sequences.tolist()[0].slice(promptTokens).map(Number);
    const output = cutLoop(tokenizer.decode(generated, { skip_special_tokens: false }));
    const prefillEnd = firstToken ?? ended;
    return {
      output,
      finish: stopper.interrupted || eos.includes(generated.at(-1)) ? "stop" : "length",
      usage: {
        prompt_tokens: promptTokens,
        completion_tokens: generated.length,
        cached_tokens: reuse ? cached.ids.length : 0,
        // the prefill of the request, not the one of the prefix (once, the first request)
        prefill_seconds: (prefillEnd - prefillStarted) / 1000,
        decode_seconds: (ended - prefillEnd) / 1000,
      },
      seconds: (ended - started) / 1000,
    };
  });
  queue = run.catch(() => {});
  const reply = await run;
  return { ...parseOutput(reply.output, calls, request.tools), ...reply };
};
