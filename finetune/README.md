# Fine-tuning

LoRA fine-tuning of LFM2.5-350M (or Gemma 4 E2B) for the web chat (the model of the browser calling the MCP server),
on a Mac mini (Apple silicon, 16 GB), and its evaluation.

The code is here; it runs from the workflows of the private repository `Litote/fine-tuning`, on its self-hosted
runner (the Mac): a self-hosted runner runs the code of any workflow of its repository, so it is never attached to
this public one. Those workflows hold the inputs, the runner, the secret `HF_TOKEN` and the data (`data/`). Each one
checks out this repository at its input `app_ref` (default `main`) in `app/` and runs the scripts below: an experiment
(generator, prompt, training, evaluation) is a branch of this repository.

- [finetune.sh](finetune.sh): setup, LoRA (MLX-LM), GGUF (llama.cpp), ONNX for Transformers.js, MLC package
  (WebLLM), the uploads to Hugging Face, llama-server. What is kept between runs (Python environment, llama.cpp,
  models, adapters) is in `~/motis-finetune` of the user of the runner (`FINETUNE_HOME`); the data of the training in
  `data/` of the current directory (`FINETUNE_DATA`).
- [servers.sh](servers.sh): llama-server (or the model in the browser, below) and the MCP server, for Eval and
  Generate.
- [ci.sh](ci.sh): the other steps of the workflows (the generation, the evaluation, their summaries, the pull request of
  the data).
- [onnx_patch.py](onnx_patch.py): a fine-tuning of LFM2.5-350M in the q4f16 ONNX export of onnx-community for
  Transformers.js: the tensors changed quantized again as the export (MatMulNBits, 4 bits, blocks of 32, asymmetric),
  each checked first on the base against the bytes of the export; no ONNX toolchain needed.
- [mlc_patch.py](mlc_patch.py): a model in the MLC package of WebLLM of its base model (Gemma 4 E2B with the adapters
  fused, or a fine-tuning of Qwen3.5 as Luth-2): the tensors changed quantized again (q4f16_1), each checked first on
  the base against the package of mlc-ai; the model library (wasm) of WebLLM runs it, no MLC toolchain needed.
- [onnx_last_logits.py](onnx_last_logits.py): an ONNX export for Transformers.js computing the logits of the last
  position only (onnx-community/functiongemma-270m-it-ONNX gives those of every position: 1.7 GB per prefill).
- [webllm/](webllm): the model in the browser for Eval: an OpenAI-compatible server whose model runs in a headless
  Chromium, with WebLLM (`engine: webllm`, an MLC package) or Transformers.js (`engine: transformersjs`, an ONNX
  export), the prompt rendered by the chat template of the model and the tool calls read from the output, as the
  application does. With Transformers.js, the state of the model after the system message and the tools is computed
  once, each request starts from it (`webllm_cache: false`: none).

## The data

From the generator of [web/eval/finetune](../web/eval/finetune) (`npm run gen`): questions and tool calls from
templates in several languages, run on the real MCP server, the final answer written by the base model and kept when
it passes the checks (no teacher model). The results of the tool calls are kept on the Mac (`gen-cache.jsonl` of
`FINETUNE_HOME`): a generation asks Transitous only the calls it has not made yet, its cases dated from the first one,
a question without a date (the departures now) from the time of its result. Kept until `refresh_cache`: a new call
with a date (tomorrow at 9) is dated from the start of the cache, maybe out of the timetables of MOTIS (about a month
back), told in the summary.

## The workflows (Litote/fine-tuning, run by hand)

- **Generate**: the data, by the generator with the base model on the Mac, proposed by a pull request (`data/<run id>`).
- **Train**: LoRA on `data/`, then **Eval** of the model. `base_model: lfm2.5-350m`: its ONNX export in
  `~/motis-finetune/onnx/<name>` (onnx_patch.py), evaluated with Transformers.js; `gemma-4-e2b`: its GGUF, evaluated
  with llama-server.
- **Eval**: the evaluation of [web/eval](../web/eval) (the prompt of the browser) of a model of the Mac (`base`: not
  fine-tuned), the reports in the summary of the run.
- **Publish ONNX**: a fine-tuned LFM2.5 (`onnx/<name>`) uploaded to Hugging Face with its card and the license of the
  base model: the model of the web chat (`web/src/browserModel/model.ts`, its revision pinned there).
- **MLC**, **ONNX**: the MLC package of a fine-tuned Gemma for WebLLM, an ONNX export with the logits of the last
  position, uploaded to Hugging Face.

## The runner on the Mac

1. Prerequisites: Xcode command line tools (`xcode-select --install`), [Homebrew](https://brew.sh), then
   `brew install cmake python`.
2. A macOS user for the runner (it runs the jobs with its rights): System Settings → Users & Groups.
3. Settings → Actions → Runners → New self-hosted runner → macOS, ARM64 of `Litote/fine-tuning`: its commands, run as
   this user, then `./svc.sh install && ./svc.sh start` (the runner started with the session of the user).
4. No sleep: System Settings → Energy → Prevent automatic sleeping.
5. Settings → Secrets and variables → Actions of `Litote/fine-tuning`: the variable `MOTIS_APP_CONTACT` (the contact
   sent to Transitous by the MCP server), the secret `HF_TOKEN` (write access to the Hugging Face organization).

The first run builds llama.cpp and downloads the models.
