#!/bin/sh
# LoRA fine-tuning of Gemma 4 E2B (or LFM2.5-350M: BASE_MODEL) on a Mac (Apple silicon, 16 GB) with MLX-LM, and its
# GGUF for llama.cpp, run by the workflows of the private repository Litote/fine-tuning on a self-hosted runner (or by
# hand). What is kept between runs (Python environment, llama.cpp, Hugging Face models, adapters, GGUF) is in
# FINETUNE_HOME (default ~/motis-finetune); the data of train in FINETUNE_DATA (default data/ of the current directory).
#
#   ./finetune.sh setup            # Python environment, MLX-LM, llama.cpp (llama-server, llama-quantize): once
#   ./finetune.sh base             # the model not fine-tuned, converted the same way: models/base-BASE_MODEL.gguf
#   ./finetune.sh train            # LoRA adapters of FINETUNE_DATA (train.jsonl, valid.jsonl) in adapters/
#   ./finetune.sh gguf NAME        # the adapters fused into the bf16 model: models/NAME.gguf
#   ./finetune.sh onnx-fused NAME  # the same for Transformers.js (LFM2.5): onnx/NAME, the ONNX export of the base
#                                  # with the tensors changed quantized again (onnx_patch.py)
#   ./finetune.sh mlc NAME         # the same for WebLLM: mlc/NAME, the MLC package of mlc-ai with the adapters
#   ./finetune.sh convert NAME MODEL BASE BASE_MLC  # mlc/NAME: the Hugging Face model MODEL (a fine-tuning of BASE)
#                                  # in the MLC package BASE_MLC of BASE (e.g. kurakurai/Luth-2-0.8B, Qwen/Qwen3.5-0.8B,
#                                  # mlc-ai/Qwen3.5-0.8B-q4f16_1-MLC)
#   ./finetune.sh upload NAME REPO # mlc/NAME to the public Hugging Face repository REPO (HF_TOKEN), with its card
#   ./finetune.sh upload-onnx NAME REPO  # onnx/NAME (LFM2.5) to the public repository REPO (HF_TOKEN), with its card and
#                                  # the license of the base model; EVAL_RESULT: its evaluation in the card (25 of 30 scenarios)
#   ./finetune.sh onnx SRC REPO GRAPH...  # the ONNX export SRC for Transformers.js with the logits of the last position
#                                  # only (onnx_last_logits.py), to the public repository REPO (HF_TOKEN), with its card
#   ./finetune.sh serve NAME PORT  # llama-server of models/NAME.gguf (as the eval runs it); base: the one of BASE_MODEL
#   ./finetune.sh teacher-setup    # SwiftLM and Qwen3.6-35B-A3B (22 GB) in teacher/: a larger model writing the answers
#                                  # of the data, its experts read from the SSD (it does not fit in 16 GB)
#   ./finetune.sh teacher-serve PORT  # its server (OpenAI-compatible)
#   ./finetune.sh teacher-clean    # teacher/ removed
#
# Prerequisites: Xcode command line tools, cmake, Python >= 3.10 (brew install cmake python).
# train: ITERS (default 300), LR (default 1e-4), LAYERS (default 16, the last layers adapted).
# BASE_MODEL: gemma-4-e2b (default) or lfm2.5-350m (LoRA on the bf16 model: 0.7 GB; for the browser with
# Transformers.js, its ONNX export of onnx-community in q4f16).
set -eu
# Homebrew (cmake, python), when not in the PATH of the runner
[ -d /opt/homebrew/bin ] && PATH=/opt/homebrew/bin:$PATH

REPO=$(cd "$(dirname "$0")" && pwd)
DATA=${FINETUNE_DATA:-$PWD/data}
WORK=${FINETUNE_HOME:-$HOME/motis-finetune}
# relative: to the directory of the caller, left below
case "$DATA" in /*) ;; *) DATA=$PWD/$DATA ;; esac
case "$WORK" in /*) ;; *) WORK=$PWD/$WORK ;; esac
LLAMA_CPP_REF=b13019
# the teacher: a release of SwiftLM (its archive checked) and a revision of the model
SWIFTLM_REF=b1113
SWIFTLM_SHA256=929702390060d0f525e95135180c83e6787863d1896ece6838049f3c4a8d037c
TEACHER_REPO=unsloth/Qwen3.6-35B-A3B-UD-MLX-4bit
TEACHER_REVISION=6700c3e5bdeb050a379c8d2a4133f43f3647f20f
case "${BASE_MODEL:-gemma-4-e2b}" in
gemma-4-e2b)
  # QLoRA: the adapters learned on the 4-bit model (fits in 16 GB), fused into the bf16 one (no double quantization)
  TRAIN_ON=mlx-community/gemma-4-e2b-it-4bit
  BASE=google/gemma-4-E2B-it
  # the model of WebLLM, whose model library (wasm) runs the fine-tuned weights too (mlc_patch.py)
  BASE_MLC=mlc-ai/gemma-4-E2B-it-q4f16_1-MLC
  ;;
lfm2.5-350m)
  BASE=LiquidAI/LFM2.5-350M
  TRAIN_ON=$BASE
  # the export of Transformers.js, whose q4f16 graph runs the fine-tuned weights too (onnx_patch.py)
  BASE_ONNX=onnx-community/LFM2.5-350M-ONNX
  ;;
*)
  echo "BASE_MODEL: gemma-4-e2b or lfm2.5-350m" >&2
  exit 1
  ;;
esac
BASE_NAME=base-${BASE_MODEL:-gemma-4-e2b}
PY=$WORK/.venv/bin
mkdir -p "$WORK/models"
cd "$WORK"

# the GGUF of the Hugging Face model in directory $1: models/$2.gguf (Q4_K_M, as the one evaluated before)
# (on disk at once: the model, its bf16 GGUF, its Q4_K_M: about 22 GB; less, macOS kills the converter for its swap)
to_gguf() {
  source=$1 gguf=models/$2
  rm -f models/*-bf16.gguf models/*.gguf.part
  "$PY/python" llama.cpp/convert_hf_to_gguf.py "$source" --outtype bf16 --outfile "$gguf-bf16.gguf"
  # under its name once whole: stopped (disk full), it would be taken for the model
  llama.cpp/build/bin/llama-quantize "$gguf-bf16.gguf" "$gguf.gguf.part" Q4_K_M
  mv "$gguf.gguf.part" "$gguf.gguf"
  rm "$gguf-bf16.gguf"
}

# the Hugging Face repository $1 downloaded: its directory ($2: more arguments, in Python)
download() {
  hf_repo=$1 options=${2:-}
  "$PY/python" -c "from huggingface_hub import snapshot_download; print(snapshot_download('$hf_repo'$options))"
}

case "${1:-}" in
setup)
  # a Python >= 3.10 (MLX-LM, the converter of llama.cpp): the one of Homebrew, not the 3.9 of the Xcode tools
  ok='import sys; sys.exit(sys.version_info < (3, 10))'
  [ -x "$PY/python" ] && ! "$PY/python" -c "$ok" && rm -rf .venv
  if [ ! -x "$PY/python" ]; then
    for p in /opt/homebrew/bin/python3 python3.13 python3.12 python3.11 python3.10 python3; do
      command -v "$p" > /dev/null && "$p" -c "$ok" && { "$p" -m venv .venv; break; }
    done
    [ -x "$PY/python" ] || { echo "no Python >= 3.10: brew install python" >&2; exit 1; }
  fi
  if [ ! -d llama.cpp ]; then
    git clone -q --depth 1 --branch "$LLAMA_CPP_REF" https://github.com/ggml-org/llama.cpp
  elif [ "$(git -C llama.cpp rev-parse HEAD)" != "$(git -C llama.cpp rev-parse -q --verify "refs/tags/$LLAMA_CPP_REF^{commit}")" ]; then
    # LLAMA_CPP_REF changed since the last setup: built again
    git -C llama.cpp fetch -q --depth 1 origin "refs/tags/$LLAMA_CPP_REF:refs/tags/$LLAMA_CPP_REF"
    rm -rf llama.cpp/build
    git -C llama.cpp checkout -q --detach "refs/tags/$LLAMA_CPP_REF"
  fi
  # the converter pins transformers 4, which cannot read the tokenizer of Gemma 4: then MLX-LM and transformers 5
  "$PY/pip" install -q -U pip
  "$PY/pip" install -q -r llama.cpp/requirements/requirements-convert_hf_to_gguf.txt
  "$PY/pip" install -q -U mlx-lm "transformers>=5" onnx
  if [ ! -x llama.cpp/build/bin/llama-server ] || [ ! -x llama.cpp/build/bin/llama-quantize ]; then
    cmake -S llama.cpp -B llama.cpp/build -DCMAKE_BUILD_TYPE=Release -DLLAMA_CURL=OFF
    cmake --build llama.cpp/build --target llama-server llama-quantize -j
  fi
  ;;
base)
  # a conversion stopped (disk full) leaves its files
  rm -f models/*-bf16.gguf models/*.gguf.part
  # the GGUF of Gemma 4 made before a base per BASE_MODEL (models/base.gguf): kept, not converted again (22 GB on disk)
  [ "$BASE_NAME" = base-gemma-4-e2b ] && [ -f models/base.gguf ] && [ ! -f "models/$BASE_NAME.gguf" ] && mv models/base.gguf "models/$BASE_NAME.gguf"
  [ -f "models/$BASE_NAME.gguf" ] && exit 0
  to_gguf "$("$PY/python" -c "from huggingface_hub import snapshot_download; print(snapshot_download('$BASE'))")" "$BASE_NAME"
  ;;
train)
  # before the last adapters are removed
  [ -f "$DATA/train.jsonl" ] || { echo "no $DATA/train.jsonl (FINETUNE_DATA)" >&2; exit 1; }
  rm -rf adapters
  # --mask-prompt: the loss on the last message only (each sample ends with one message of the model)
  # --max-seq-length above the longest sample: a truncated sample can lose its whole answer, then its loss is NaN
  "$PY/mlx_lm.lora" --model "$TRAIN_ON" --train --data "$DATA" --mask-prompt \
    --batch-size 1 --grad-checkpoint --num-layers "${LAYERS:-16}" --iters "${ITERS:-300}" \
    --learning-rate "${LR:-1e-4}" --max-seq-length "${MAX_SEQ:-6144}" --steps-per-eval 200 --adapter-path adapters
  ;;
gguf)
  rm -rf fused
  "$PY/mlx_lm.fuse" --model "$BASE" --adapter-path adapters --save-path fused
  to_gguf fused "$2"
  rm -rf fused
  # the adapters of NAME, for its MLC package (mlc NAME) after another training
  rm -rf "adapters-$2" && cp -R adapters "adapters-$2"
  ;;
onnx-fused)
  [ -n "${BASE_ONNX:-}" ] || { echo "no ONNX export of $BASE" >&2; exit 1; }
  rm -rf fused
  "$PY/mlx_lm.fuse" --model "$BASE" --adapter-path adapters --save-path fused
  mkdir -p onnx
  "$PY/python" "$REPO/onnx_patch.py" "$(download "$BASE")" fused \
    "$(download "$BASE_ONNX" ", allow_patterns=['*.json', '*.jinja', 'onnx/model_q4f16.onnx*']")" "onnx/$2"
  rm -rf fused
  rm -rf "adapters-$2" && cp -R adapters "adapters-$2"
  ;;
mlc)
  adapters=adapters-$2
  # not the last training instead: another model under this name
  [ -d "$adapters" ] || { echo "no $adapters: ./finetune.sh gguf $2 after its training" >&2; exit 1; }
  rm -rf fused
  "$PY/mlx_lm.fuse" --model "$BASE" --adapter-path "$adapters" --save-path fused
  mkdir -p mlc
  "$PY/python" "$REPO/mlc_patch.py" "$(download "$BASE")" fused "$(download "$BASE_MLC")" "mlc/$2"
  echo "adapters $BASE $BASE_MLC" > "mlc/$2.source" # for the card of upload
  rm -rf fused
  ;;
convert)
  mkdir -p mlc
  "$PY/python" "$REPO/mlc_patch.py" "$(download "$4")" "$(download "$3")" "$(download "$5")" "mlc/$2"
  echo "$3 $4 $5" > "mlc/$2.source" # for the card of upload
  ;;
upload)
  # what the package was made from, written by mlc and convert: the card never tells another model
  [ -f "mlc/$2.source" ] || { echo "no mlc/$2.source: make the package again (./finetune.sh mlc or convert)" >&2; exit 1; }
  read -r MODEL BASE BASE_MLC < "mlc/$2.source"
  # the card: what the package is, from which model, how it was made (Apache 2.0: the changes stated)
  if [ "$MODEL" != adapters ]; then
    license=$("$PY/python" -c "from huggingface_hub import model_info; print((model_info('$MODEL').card_data or {}).get('license') or 'other')")
    cat > "mlc/$2/README.md" <<CARD
---
license: $license
base_model: $MODEL
library_name: mlc-llm
tags: [web-llm, mlc-llm]
---

# $2: $MODEL for WebLLM

[$MODEL](https://huggingface.co/$MODEL), a fine-tuning of [$BASE](https://huggingface.co/$BASE), converted for
[WebLLM](https://github.com/mlc-ai/web-llm) (q4f16_1). The model is not made by the authors of this package: only its
format is changed.

- Made from [$BASE_MLC](https://huggingface.co/$BASE_MLC): its tensors that differ in the fine-tuning are quantized
  again, the others are those of the package. It runs with the WebLLM model library of \`${BASE_MLC##*/}\`.
- Made by [mlc_patch.py](https://github.com/Litote/motis-mcp-app/blob/main/finetune/mlc_patch.py) of
  [motis-mcp-app](https://github.com/Litote/motis-mcp-app). The license and the terms of use of the original model apply.
CARD
  else
    cat > "mlc/$2/README.md" <<CARD
---
license: apache-2.0
base_model: $BASE
library_name: mlc-llm
tags: [web-llm, mlc-llm, gemma4, tool-calling, public-transport]
---

# $2: Gemma 4 E2B fine-tuned for the tools of motis-mcp-app, for WebLLM

[$BASE](https://huggingface.co/$BASE) with LoRA adapters learned for the chat of
[motis-mcp-app](https://github.com/Litote/motis-mcp-app), the model of the browser calling its MCP server (public
transport: journeys, departures, places), quantized q4f16_1 for [WebLLM](https://github.com/mlc-ai/web-llm).

- Made from [$BASE_MLC](https://huggingface.co/$BASE_MLC): its tensors changed by the adapters are quantized again,
  the others are those of the package. It runs with the WebLLM model library of \`gemma-4-E2B-it-q4f16_1-MLC\`.
- Training data: questions and tool calls from templates in many languages, run on the real MCP server, the final
  answers written by the model itself and kept when they pass the checks (no teacher model).
- Tools: \`plan_journey\`, \`departures\`, \`search_places\`. The prompt is the chat template of Gemma 4
  (\`chat_template.jinja\` of $BASE, tools declared, thinking off), rendered by the application.

Changed from the original model: the weights of the last layers (LoRA fused). License: Apache 2.0, as the model.
CARD
  fi
  "$PY/python" - "$2" "$3" <<'PYTHON'
import sys
from huggingface_hub import HfApi
name, repo = sys.argv[1:]
api = HfApi()
if not api.repo_exists(repo):  # created only when missing: a token writing into an existing repository is enough
    api.create_repo(repo)
api.upload_folder(folder_path=f"mlc/{name}", repo_id=repo, commit_message=f"{name}")
print(f"https://huggingface.co/{repo}")
PYTHON
  ;;
upload-onnx)
  [ -d "onnx/$2" ] || { echo "no onnx/$2 (./finetune.sh onnx-fused $2)" >&2; exit 1; }
  # the license of the base model, its terms kept (LFM Open License v1.0: the license and the notice of the changes)
  cp "$("$PY/python" -c "from huggingface_hub import snapshot_download; print(snapshot_download('$BASE', allow_patterns=['LICENSE']))")/LICENSE" "onnx/$2/LICENSE"
  # the result of the evaluation of this model, told only when given
  evaluation=
  [ -z "${EVAL_RESULT:-}" ] || evaluation="
- Evaluation (the scenarios of the application, \`web/eval\`): $EVAL_RESULT"
  cat > "onnx/$2/README.md" <<CARD
---
license: other
license_name: lfm1.0
license_link: LICENSE
base_model: $BASE
library_name: transformers.js
pipeline_tag: text-generation
tags: [transformers.js, onnx, lfm2, tool-calling, public-transport]
---

# $2: LFM2.5-350M fine-tuned for the tools of motis-mcp-app, for Transformers.js

[$BASE](https://huggingface.co/$BASE) with LoRA adapters learned for the chat of
[motis-mcp-app](https://github.com/Litote/motis-mcp-app): the model of the browser calling its MCP server (public
transport worldwide, from the open data of [Transitous](https://transitous.org)), run with
[Transformers.js](https://huggingface.co/docs/transformers.js) on WebGPU (\`dtype: "q4f16"\`).

- Made from [$BASE_ONNX](https://huggingface.co/$BASE_ONNX) (\`onnx/model_q4f16.onnx\`): its weights changed by the
  adapters quantized again the same way (4 bits, blocks of 32), the others those of the export.
- Tools: \`plan_journey\`, \`departures\`, \`search_places\`, \`explore_area\`, \`route_details\`, \`trip_details\`,
  \`reachability\`, \`rentals\`, \`data_sources\`, \`server_info\`, with the short descriptions of the browser profile of
  the application (\`web/eval/lite.ts\`). The prompt is the chat template of the model, the system prompt the same for
  each question (\`web/src/agent.ts\`): its state can be computed once.
- Training data: questions and tool calls from templates in French, English, German, Spanish, Italian, Dutch and
  Portuguese, run on the real MCP server (ambiguous places retried, ids copied from the results), the final answers
  written by a model and kept when they pass the checks (\`web/eval/finetune\` of the application).$evaluation

Changed from the original model: the weights of its layers (LoRA fused, quantized again). License: LFM Open License
v1.0 ([LICENSE](LICENSE)), as the original model.
CARD
  "$PY/python" - "$2" "$3" <<'PYTHON'
import sys
from huggingface_hub import HfApi
name, repo = sys.argv[1:]
api = HfApi()
if not api.repo_exists(repo):
    api.create_repo(repo)
api.upload_folder(folder_path=f"onnx/{name}", repo_id=repo, commit_message=f"{name}")
print(f"https://huggingface.co/{repo}")
PYTHON
  ;;
onnx)
  src=$2 repo=$3
  shift 3
  "$PY/pip" install -q onnx
  out=onnx/$(basename "$repo")
  "$PY/python" "$REPO/onnx_last_logits.py" \
    "$("$PY/python" -c "from huggingface_hub import snapshot_download; print(snapshot_download('$src', allow_patterns=['*.json', '*.jinja', $(printf "'onnx/%s*'," "$@")]))")" \
    "$out" "$@"
  # the card: what was changed, from which export (the terms of the model kept: Gemma Terms of Use for FunctionGemma)
  license=$("$PY/python" -c "from huggingface_hub import model_info; print((model_info('$src').card_data or {}).get('license') or 'other')")
  cat > "$out/README.md" <<CARD
---
license: $license
base_model: $src
library_name: transformers.js
tags: [onnx, transformers.js, tool-calling]
---

# $(basename "$repo")

The ONNX export [$src](https://huggingface.co/$src) for [Transformers.js](https://github.com/huggingface/transformers.js),
its graphs ($*) computing the logits of the last position only (a Slice before lm_head): the export gives those of
every position of the prompt, about 1.7 GB in fp32 for 1600 tokens with a vocabulary of 262k tokens (slow, then out of
GPU memory in the browser). The weights are the same files; generation gives the same tokens.

Made by [onnx_last_logits.py](https://github.com/Litote/motis-mcp-app/blob/main/finetune/onnx_last_logits.py) for the evaluation of small models in the browser
calling the MCP server of [motis-mcp-app](https://github.com/Litote/motis-mcp-app). The license and the terms of use of
the original model apply$( [ "$license" = gemma ] && echo ': Gemma is provided under and subject to the Gemma Terms of Use found at ai.google.dev/gemma/terms' ).
CARD
  "$PY/python" - "$out" "$repo" <<'PYTHON'
import sys
from huggingface_hub import HfApi
folder, repo = sys.argv[1:]
api = HfApi()
if not api.repo_exists(repo):
    api.create_repo(repo)
api.upload_folder(folder_path=folder, repo_id=repo, commit_message="logits of the last position")
print(f"https://huggingface.co/{repo}")
PYTHON
  ;;
serve)
  # as on the other machine: the tools in the chat template, no thinking
  file=$2
  [ "$2" != base ] || file=$BASE_NAME
  exec llama.cpp/build/bin/llama-server -m "models/$file.gguf" --alias "$2" --jinja -ngl 99 -c 16384 --parallel 1 \
    --chat-template-kwargs '{"enable_thinking":false}' --host 127.0.0.1 --port "$3"
  ;;
teacher-setup)
  mkdir -p teacher
  if [ ! -x "teacher/swiftlm-$SWIFTLM_REF/SwiftLM" ]; then
    rm -rf teacher/swiftlm-* teacher/swiftlm.tar.gz
    curl --proto '=https' -fsSL -o teacher/swiftlm.tar.gz \
      "https://github.com/SharpAI/SwiftLM/releases/download/$SWIFTLM_REF/SwiftLM-$SWIFTLM_REF-macos-arm64.tar.gz"
    echo "$SWIFTLM_SHA256  teacher/swiftlm.tar.gz" | shasum -a 256 -c -
    mkdir "teacher/swiftlm-$SWIFTLM_REF"
    tar -xzf teacher/swiftlm.tar.gz -C "teacher/swiftlm-$SWIFTLM_REF"
    rm teacher/swiftlm.tar.gz
  fi
  # the revision written once the download is whole
  [ "$(cat teacher/model.revision 2> /dev/null || true)" != "$TEACHER_REVISION" ] || exit 0
  # what is left to download, and 8 GB kept free for macOS (its swap)
  free_gb=$(($(df -Pk "$WORK" | awk 'NR == 2 { print $4 }') / 1048576))
  have_gb=$(($(du -sk teacher | awk '{ print $1 }') / 1048576))
  need_gb=$((22 - have_gb + 8))
  [ "$free_gb" -ge "$need_gb" ] || { echo "::error::$free_gb GB free on the disk, $need_gb needed for the teacher" >&2; exit 1; }
  "$PY/python" -c "from huggingface_hub import snapshot_download; snapshot_download('$TEACHER_REPO', revision='$TEACHER_REVISION', local_dir='teacher/model')"
  echo "$TEACHER_REVISION" > teacher/model.revision
  ;;
teacher-serve)
  # no thinking (the default of SwiftLM), as the base model; --no-vision: text only, with the prompt cache
  exec "teacher/swiftlm-$SWIFTLM_REF/SwiftLM" --model "$WORK/teacher/model" --stream-experts --no-vision --no-token-echo \
    --max-prompt-tokens 16384 --host 127.0.0.1 --port "$2"
  ;;
teacher-clean)
  rm -rf teacher
  ;;
*)
  sed -n '2,31p' "$REPO/finetune.sh"
  exit 1
  ;;
esac
