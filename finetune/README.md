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
- The teacher (`finetune.sh teacher-setup`, `ENGINE=swiftlm` of servers.sh): Qwen3.6-35B-A3B in 4 bits (22 GB), served
  by [SwiftLM](https://github.com/SharpAI/SwiftLM), which reads the experts of the model from the SSD. On trial, to
  write the answers of the data in place of the base model.
- [compare.py](compare.py): the answers of two models to the same cases, for a blind review.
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
- **Teacher trial**: the same cases answered by the base model and by the teacher, their comparison in the summary (no
  data proposed).
- **Eval**: the evaluation of [web/eval](../web/eval) (the prompt of the browser) of a model of the Mac (`base`: not
  fine-tuned), the reports in the summary of the run.
- **Publish ONNX**: a fine-tuned LFM2.5 (`onnx/<name>`) uploaded to Hugging Face with its card and the license of the
  base model: the model of the web chat (`web/src/browserModel/model.ts`, its revision pinned there).
- **MLC**, **ONNX**: the MLC package of a fine-tuned Gemma for WebLLM, an ONNX export with the logits of the last
  position, uploaded to Hugging Face.

## Improving the model

A generation and a training with its evaluation take about 4 and a half hours of the Mac: not the answer to each case
that fails.

1. **A scenario first.** A case that fails becomes a scenario of [web/eval/scenarios.ts](../web/eval/scenarios.ts),
   checked to fail with the current model, before any fix: it tells whether the fix works and whether the problem
   comes back. Scenarios differ from the templates of the generator (other cities, other wordings), so the evaluation
   measures what the model generalizes, not what it learnt by heart.
2. **The cause before the training.**

   | Cause | Fix | Training |
   |---|---|---|
   | the server or the app answers badly (an argument ignored, an unclear error) | code | no |
   | the context or the prompt misleads the model | code (the prompt is part of the data) | yes |
   | something the app can do instead of the model (cut a loop, chain `route_details` after `explore_area`, show the day of the week in the view) | code of the app | no |
   | a behaviour the model has not learnt (days of the week by heart, language of the answer) | templates and checks of the generator | yes |

   The code fixes come first: they work at once, for every model (OpenRouter included).
3. **A template and a check.** For a behaviour, the generator gets cases of the situation and a check refusing the
   wrong answers of the base model (as `wrongWeekdays` of [web/eval/checks.ts](../web/eval/checks.ts)): without the
   check, the base model teaches its own mistake.
4. **Several fixes per cycle.** Generate, Train and a 3-run Eval when there is enough to learn, about once a week. A
   model is published (Publish ONNX, then its revision in `web/src/browserModel/model.ts`) when it is above the
   reference and makes no scenario that passed fail.
5. **The real cases.** The server logs each tool call (`Tool name(args)`): its tool errors, places not found and
   unexpected arguments are the cases to look for. Later, a "wrong answer" button of the web chat could share the
   conversation, with the consent of the user.
6. **The limits of a 350M model.** What resists from one training to the next (two tools chained, an answer in
   Japanese) is better done by the app: the two calls chained when the case is clear, OpenRouter for the languages the
   model does not cover.

### Reference

`motis-lfm350m-tools9` (the model of the web chat, `BROWSER_MODEL_REVISION`), Eval of `main` on 2026-12-29 (3 runs):
**31, 31 and 32/39 scenarios**; `motis-lfm350m-tools7` 30, 30 and 31 the same morning. The results of the tools vary
with the time of the day (real time, the trains of the night): compare two models evaluated at the same time. The
scores of an earlier evaluation are not comparable: the scenarios and the checks changed.

These are the 35 scenarios of that day, before the 4 `compact_*` ones: a model evaluated since (39 scenarios) is
compared with it on those 35 only, until tools6 is evaluated again. The results of the tools are live: a scenario that
depends on them (`alerts` passes when there is no disruption) can change from one run to the next with the same model.

| Scenario | Check failed | Cause |
|---|---|---|
| `bare_ui_fr`, `history_new_tool` | "Lille Amiens" answered in English in a French interface | the model chooses the language (the app to give it: #516) |
| `fastest_of_day` | "Paris Nantes" as both `from` and `to` | "un Paris Nantes" in a sentence (data: #517) |
| `ambiguous` | the id of the candidate copied wrong | a long id copied by a small model |
| `route_details` | `explore_area` without `route_details` after it | two tools chained (data, or the app) |
| `station line` | `radiusKm` made up for `departures` | the line of a stop not filtered (data) |
| `ja_journey` | the answer in English | language not covered by the model (OpenRouter) |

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
