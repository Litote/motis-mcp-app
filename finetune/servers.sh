#!/bin/sh
# The servers of the evaluation and of the generation of data, on the Mac: llama-server of models/MODEL.gguf
# (finetune.sh serve) on LLAMA_PORT, the MCP server of this repository (built by ci.sh build-server) on MCP_PORT. Logs
# and pids in logs/ of the current directory. ENGINE=webllm: the model in the browser instead (webllm/bridge.mjs,
# WebGPU in a headless Chromium) on LLAMA_PORT: the model WEBLLM_BASE of WebLLM (default Gemma 4 E2B), with the MLC
# package WEBLLM_MODEL_URL (a URL, or mlc/NAME of finetune.sh) unless MODEL is base, the chat template of
# WEBLLM_TEMPLATE (default the one of the base). ENGINE=transformersjs: the same with Transformers.js: WEBLLM_BASE the
# ONNX repository, WEBLLM_DTYPE its weights, WEBLLM_MODEL_URL onnx/NAME of finetune.sh (onnx-fused) or none.
#
#   ./servers.sh start MODEL
#   ./servers.sh stop
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(dirname "$HERE")
LOGS=$PWD/logs
LLAMA_PORT=${LLAMA_PORT:-8181}
MCP_PORT=${MCP_PORT:-3101}

case "${1:-}" in
start)
  test -n "${MOTIS_APP_CONTACT:-}" || { echo "::error::repository variable MOTIS_APP_CONTACT not set"; exit 1; }
  mkdir -p "$LOGS"
  if [ "${ENGINE:-llama}" = webllm ] || [ "${ENGINE:-llama}" = transformersjs ]; then
    (cd "$HERE/webllm" && npm ci --no-audit --no-fund -s && npx playwright install chromium)
    url=
    # Transformers.js: a fine-tuning on the Mac only (onnx/NAME), else the model of WEBLLM_BASE
    case "$ENGINE:${WEBLLM_MODEL_URL:-}" in transformersjs:onnx/*) ;; transformersjs:*) WEBLLM_MODEL_URL=none ;; esac
    # none: an empty input of a dispatched workflow takes its default
    [ "$2" = base ] || [ "${WEBLLM_MODEL_URL:-}" = none ] || url=${WEBLLM_MODEL_URL:-}
    case "$url" in mlc/* | onnx/*) url=${FINETUNE_HOME:-$HOME/motis-finetune}/$url ;; esac
    BRIDGE_ENGINE=$ENGINE WEBLLM_MODEL=$url nohup node "$HERE/webllm/bridge.mjs" "$LLAMA_PORT" > "$LOGS/llama-server.log" 2>&1 &
    wait_s=1800 # the first time, the download of the model (2.8 GB)
  else
    test -f "${FINETUNE_HOME:-$HOME/motis-finetune}/models/$2.gguf" || { echo "::error::no model $2"; exit 1; }
    nohup "$HERE/finetune.sh" serve "$2" "$LLAMA_PORT" > "$LOGS/llama-server.log" 2>&1 &
    wait_s=240
  fi
  echo $! > "$LOGS/llama-server.pid"
  nohup "$APP/docker/build/install/motis-mcp-app/bin/motis-mcp-app" --http --port "$MCP_PORT" > "$LOGS/mcp-server.log" 2>&1 &
  echo $! > "$LOGS/mcp-server.pid"
  for _ in $(seq $((wait_s / 2))); do
    if curl -sf "http://127.0.0.1:$LLAMA_PORT/health" > /dev/null &&
      [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$MCP_PORT/mcp")" != 000 ]; then
      exit 0
    fi
    sleep 2
  done
  echo "::error::servers not ready"
  tail -20 "$LOGS"/*.log
  exit 1
  ;;
stop)
  for f in "$LOGS"/*.pid; do
    [ -f "$f" ] && kill "$(cat "$f")" 2> /dev/null || true
  done
  ;;
*)
  sed -n '2,11p' "$0"
  exit 1
  ;;
esac
