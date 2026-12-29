#!/bin/sh
# The servers of the evaluation and of the generation of data, on the Mac: llama-server of models/MODEL.gguf
# (finetune.sh serve) on LLAMA_PORT, the MCP server of this repository (built by ci.sh build-server) on MCP_PORT. Logs
# and pids in logs/ of the current directory. ENGINE=webllm: the model in the browser instead (webllm/bridge.mjs,
# WebGPU in a headless Chromium) on LLAMA_PORT: the model WEBLLM_BASE of WebLLM (default Gemma 4 E2B), with the MLC
# package WEBLLM_MODEL_URL (a URL, or mlc/NAME of finetune.sh) unless MODEL is base, the chat template of
# WEBLLM_TEMPLATE (default the one of the base). ENGINE=transformersjs: the same with Transformers.js: WEBLLM_BASE the
# ONNX repository, WEBLLM_DTYPE its weights, WEBLLM_MODEL_URL onnx/NAME of finetune.sh (onnx-fused) or none.
# WEBLLM_MODEL_URL is required unless MODEL is base (none: the weights of WEBLLM_BASE under the name MODEL).
# ENGINE=swiftlm: the teacher (finetune.sh teacher-setup), whatever MODEL.
# MODEL base with llama-server: the model not fine-tuned of BASE_MODEL (finetune.sh base).
#
#   ./servers.sh start MODEL
#   ./servers.sh stop
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(dirname "$HERE")
LOGS=$PWD/logs
LLAMA_PORT=${LLAMA_PORT:-8181}
MCP_PORT=${MCP_PORT:-3101}

# the port $1 free (curl: 7, connection refused): a server left by another run would be evaluated in place of the new one
port_free() {
  port=$1 code=0
  curl -s -o /dev/null --max-time 5 "http://127.0.0.1:$port/" || code=$?
  [ "$code" = 7 ] || { echo "::error::port $port already in use: stop the server left on it"; exit 1; }
}

# the servers not ready: why, the logs, none left running
fail() {
  message=$1
  echo "::error::$message"
  tail -n 20 "$LOGS"/*.log || true
  "$HERE/servers.sh" stop
  exit 1
}

case "${1:-}" in
start)
  test -n "${MOTIS_APP_CONTACT:-}" || { echo "::error::repository variable MOTIS_APP_CONTACT not set"; exit 1; }
  port_free "$LLAMA_PORT"
  port_free "$MCP_PORT"
  mkdir -p "$LOGS"
  if [ "${ENGINE:-llama}" = webllm ] || [ "${ENGINE:-llama}" = transformersjs ]; then
    # the package of MODEL: without it, the base would be evaluated under its name
    case "$2:$ENGINE:${WEBLLM_MODEL_URL:-}" in
    base:* | *:none | *:transformersjs:onnx/* | *:webllm:?*) ;;
    *) echo "::error::WEBLLM_MODEL_URL: the package of $2 (transformersjs: onnx/NAME; webllm: mlc/NAME or a URL), or none"; exit 1 ;;
    esac
    (cd "$HERE/webllm" && npm ci --ignore-scripts --no-audit --no-fund -s && node_modules/.bin/playwright install chromium)
    url=
    # none: an empty input of a dispatched workflow takes its default
    [ "$2" = base ] || [ "${WEBLLM_MODEL_URL:-}" = none ] || url=${WEBLLM_MODEL_URL:-}
    case "$url" in
    mlc/* | onnx/*) url=${FINETUNE_HOME:-$HOME/motis-finetune}/$url ;;
    *) ;; # a URL, or none
    esac
    BRIDGE_ENGINE=$ENGINE WEBLLM_MODEL=$url nohup node "$HERE/webllm/bridge.mjs" "$LLAMA_PORT" > "$LOGS/llama-server.log" 2>&1 &
    wait_s=1800 # the first time, the download of the model (2.8 GB)
  elif [ "${ENGINE:-llama}" = swiftlm ]; then
    test -f "${FINETUNE_HOME:-$HOME/motis-finetune}/teacher/model.revision" || { echo "::error::no teacher: finetune.sh teacher-setup"; exit 1; }
    nohup "$HERE/finetune.sh" teacher-serve "$LLAMA_PORT" > "$LOGS/llama-server.log" 2>&1 &
    wait_s=600
  else
    file=$2
    [ "$2" != base ] || file=base-${BASE_MODEL:-gemma-4-e2b}
    test -f "${FINETUNE_HOME:-$HOME/motis-finetune}/models/$file.gguf" || { echo "::error::no model $file"; exit 1; }
    nohup "$HERE/finetune.sh" serve "$2" "$LLAMA_PORT" > "$LOGS/llama-server.log" 2>&1 &
    wait_s=240
  fi
  model_pid=$!
  echo "$model_pid" > "$LOGS/llama-server.pid"
  nohup "$APP/docker/build/install/motis-mcp-app/bin/motis-mcp-app" --http --port "$MCP_PORT" > "$LOGS/mcp-server.log" 2>&1 &
  mcp_pid=$!
  echo "$mcp_pid" > "$LOGS/mcp-server.pid"
  for _ in $(seq $((wait_s / 2))); do
    kill -0 "$model_pid" 2> /dev/null || fail "the server of the model stopped"
    kill -0 "$mcp_pid" 2> /dev/null || fail "the MCP server stopped"
    # bridge.mjs: {"failed": ...} when the model cannot be loaded, no need to wait
    case "$(curl -s "http://127.0.0.1:$LLAMA_PORT/health" || true)" in
    *'"failed":'*) fail "the model not loaded" ;;
    *) ;;
    esac
    if curl -sf "http://127.0.0.1:$LLAMA_PORT/health" > /dev/null &&
      [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$MCP_PORT/mcp")" != 000 ]; then
      exit 0
    fi
    sleep 2
  done
  fail "servers not ready"
  ;;
stop)
  for f in "$LOGS"/*.pid; do
    [ -f "$f" ] || continue
    pid=$(cat "$f")
    kill "$pid" 2> /dev/null || true
    # its port free for the next start
    for _ in $(seq 30); do
      kill -0 "$pid" 2> /dev/null || break
      sleep 1
    done
    rm -f "$f"
  done
  ;;
*)
  sed -n '2,14p' "$0"
  exit 1
  ;;
esac
