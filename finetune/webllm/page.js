// The model in the browser, as the application will run it: WebLLM (WebGPU), the prompt rendered by the chat template
// of the model (@huggingface/jinja: the render of transformers, which trains the models), the tool calls read from the
// text. bridge.mjs calls window.complete with OpenAI chat completion requests.
//
// URL parameters: base, a model of WebLLM (its model library; default Gemma 4 E2B); model, an MLC package of the same
// architecture (fine-tuned, mlc_patch.py) instead of its weights; template, the Hugging Face repository (repo@revision)
// of the chat template, default the one of the base; cache=0, no cache of the prefix.
import * as webllm from "./web-llm.js";
import { chatTemplate, renderPrompt } from "./chat.js";
import { parseOutput } from "./toolcalls.js";

const params = new URLSearchParams(location.search);

/**
 * The families of models: the chat template of the base (Hugging Face repo@revision), the format of its tool calls,
 * the start of the first user turn (the prefix before it cached) and whether its cache can be cut (not the recurrent
 * state of the linear attention of Qwen3.5).
 */
const FAMILIES = [
  // the revision of google/gemma-4-E2B-it of the MLC package (mlc-build-info.json)
  // cut: false: popped past its sliding window of 512 tokens, the cache of Gemma 4 gave worse answers (eval 13.3 against
  // 18.3 of 30), right below it the same
  { base: /^gemma-4-E2B-it/, template: "google/gemma-4-E2B-it@3e22461f65e89153144f8adb70e3b8c2cc9845a7", calls: "gemma4", userTurn: "<|turn>user", cut: false },
  { base: /^Qwen3-(0\.6B|1\.7B|4B)/, template: (m) => `Qwen/Qwen3-${m[1]}@main`, calls: "json", userTurn: "<|im_start|>user", cut: true },
  { base: /^Qwen3\.5-(0\.8B|2B|4B)/, template: (m) => `Qwen/Qwen3.5-${m[1]}@main`, calls: "xml", userTurn: "<|im_start|>user", cut: false },
  // LFM2: convolution layers, a recurrent state as Qwen3.5
  { base: /^LFM2\.5-(350M|1\.2B-Instruct)/, template: (m) => `LiquidAI/LFM2.5-${m[1]}@main`, calls: "pythonic", userTurn: "<|im_start|>user", cut: false },
];

const status = (text) => console.log(`[status] ${text}`);

/**
 * The packages served by bridge.mjs out of the cache of WebLLM, kept in the browser profile: all have the same URL, so
 * the weights of the package evaluated before would run in place of those of this one.
 */
async function forgetLocalPackages() {
  for (const name of await caches.keys()) {
    const cache = await caches.open(name);
    for (const request of await cache.keys()) {
      const url = new URL(request.url);
      if (url.origin === location.origin && url.pathname.startsWith("/local/")) await cache.delete(request);
    }
  }
}

async function load() {
  const adapter = await navigator.gpu?.requestAdapter();
  if (!adapter) throw new Error("no WebGPU adapter");
  status(`WebGPU: ${adapter.info?.vendor} ${adapter.info?.architecture}, shader-f16 ${adapter.features.has("shader-f16")}`);
  const baseId = params.get("base") || "gemma-4-E2B-it-q4f16_1-MLC";
  const prebuilt = webllm.prebuiltAppConfig.model_list.find((m) => m.model_id === baseId);
  if (!prebuilt) throw new Error(`no model ${baseId} in WebLLM`);
  const family = FAMILIES.find((f) => f.base.test(baseId));
  if (!family) throw new Error(`no family for ${baseId}`);
  const match = family.base.exec(baseId);
  const templateRepo = params.get("template") || (typeof family.template === "function" ? family.template(match) : family.template);
  // a package of mlc_patch.py: the same parameters as the base, so the same model library
  const url = params.get("model");
  const record = url ? { ...prebuilt, model: url, model_id: `${baseId}+${url}` } : prebuilt;
  await forgetLocalPackages();
  const template = await chatTemplate(templateRepo);
  status(`model ${record.model}, template ${templateRepo}, tool calls ${family.calls}`);
  // the CDN of Hugging Face fails a download now and then: again, the files already in the cache kept
  for (let attempt = 1; ; attempt++) {
    try {
      const engine = await webllm.CreateMLCEngine(record.model_id, {
        appConfig: { model_list: [record] },
        initProgressCallback: (p) => status(p.text),
      });
      return { engine, template, family, modelId: record.model_id };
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

/**
 * The cache of the prefix (families whose cache can be cut): the system prompt and the tools (all before the first
 * user turn) are the same in every request. Their KV cache is computed once and kept: before each request, the tokens after it are popped off the cache
 * (kv_state_popn of TVM), and the request reads only the rest of its prompt. (The KV checkpoints of WebLLM cannot
 * export the cache of Gemma 4: its sliding window layers.) No <bos> added after the prefix: WebLLM puts it only in an
 * empty cache. cache=0 in the URL, or prefix_cache: false in the request: the whole prompt read each time.
 */
let cached; // { prefix, tokens, seconds }: the prefix at the start of the KV cache

function popKV(pipeline, count) {
  const tvm = pipeline.tvm;
  tvm.beginScope();
  try {
    tvm.getGlobalFunc("vm.builtin.kv_state_popn")(pipeline.kvCache, tvm.scalar(0, "int64"), tvm.scalar(count, "int32"));
  } finally {
    tvm.endScope();
  }
  pipeline.filledKVCacheLength -= count;
}

/**
 * A text completion after the prefix: WebLLM requires an empty cache for one (a check only, the prefill appends), in
 * its two paths of prompts (the models with a package manifest, as Gemma 4, and the others).
 */
function allowTextAfterPrefix(pipeline) {
  if (pipeline.textAfterPrefix) return;
  const segments = pipeline.getArtifactPromptSegments;
  pipeline.getArtifactPromptSegments = function () {
    return this.conversation.isTextCompletion ? this.conversation.getPromptArrayTextCompletion() : segments.call(this);
  };
  const inputData = pipeline.getInputData;
  pipeline.getInputData = async function () {
    const filled = this.filledKVCacheLength;
    if (!this.conversation.isTextCompletion || !filled) return inputData.call(this);
    this.filledKVCacheLength = 0; // the check passed; nothing else of it in a text completion but the context
    try {
      const result = await inputData.call(this);
      if (result[1] + filled > this.contextWindowSize) throw new Error(`prompt of ${result[1] + filled} tokens, context of ${this.contextWindowSize}`);
      return result;
    } finally {
      this.filledKVCacheLength = filled;
    }
  };
  pipeline.textAfterPrefix = true;
}

async function generate({ engine, modelId, family }, prompt, genConfig, useCache) {
  const pipeline = engine.loadedModelIdToPipeline.get(modelId);
  allowTextAfterPrefix(pipeline);
  const chatConfig = engine.loadedModelIdToChatConfig.get(modelId);
  const lock = engine.loadedModelIdToLock.get(modelId);
  const userTurn = prompt.indexOf(family.userTurn);
  const prefix = useCache && family.cut && userTurn > 0 ? prompt.slice(0, userTurn) : "";
  await lock.acquire();
  try {
    let reused = 0;
    if (prefix && cached?.prefix === prefix && pipeline.filledKVCacheLength >= cached.tokens) {
      popKV(pipeline, pipeline.filledKVCacheLength - cached.tokens);
      reused = cached.tokens;
    } else {
      cached = undefined;
      engine.preparePrefillInput({ prompt: "" }, pipeline, chatConfig); // an empty cache, a text completion
      if (prefix) {
        const started = performance.now();
        const { logits } = await pipeline.forwardPrefill(prefix, "user", undefined, genConfig);
        logits.dispose();
        cached = { prefix, tokens: pipeline.filledKVCacheLength, seconds: (performance.now() - started) / 1000 };
        status(`prefix cached: ${cached.tokens} tokens in ${cached.seconds.toFixed(1)}s`);
      }
    }
    const rest = prefix ? prompt.slice(prefix.length) : prompt;
    await pipeline.prefillStep(rest, "user", undefined, genConfig);
    const prefillSeconds = pipeline.getCurRoundPrefillTotalTime();
    while (!pipeline.stopped()) await pipeline.decodeStep(genConfig);
    return {
      output: pipeline.getMessage(),
      finish: pipeline.getFinishReason(),
      usage: {
        prompt_tokens: (prefix ? cached.tokens : 0) + pipeline.getCurRoundPrefillTotalTokens(),
        completion_tokens: pipeline.getCurRoundCompletionTotalTokens(),
        cached_tokens: reused,
        prefill_seconds: prefillSeconds,
        decode_seconds: pipeline.getCurRoundDecodingTotalTime(),
      },
    };
  } catch (e) {
    cached = undefined; // the cache in an unknown state: from scratch next time
    throw e;
  } finally {
    lock.release();
  }
}

window.complete = async (request) => {
  const loaded = await ready;
  // WebLLM puts the <bos> itself (system_prefix_token_ids of the MLC package): none in the text, else two
  const prompt = renderPrompt(loaded.template, request, "", "<eos>");
  const started = performance.now();
  const genConfig = {
    max_tokens: request.max_tokens ?? 1024,
    // greedy unless asked: the eval (and the app) give no temperature, and the default of the MLC package samples
    // (1.0 for Gemma 4, Qwen3.5, LFM2.5; 0.6 for Qwen3), worse for tool calls than the greedy of tjs.js
    temperature: request.temperature ?? 0,
  };
  const useCache = params.get("cache") !== "0" && request.prefix_cache !== false;
  const reply = await generate(loaded, prompt, genConfig, useCache);
  return { ...parseOutput(reply.output, loaded.family.calls, request.tools), ...reply, seconds: (performance.now() - started) / 1000 };
};
