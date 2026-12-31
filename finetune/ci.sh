#!/bin/sh
# The steps of the workflows of the fine-tuning (Generate, Train, Eval of the private repository Litote/fine-tuning,
# on the self-hosted runner of the Mac), run from the checkout of that repository (data/, logs/, summary.md there),
# this repository checked out in it (app/). The summaries in GITHUB_STEP_SUMMARY.
#
#   ./ci.sh build-server         # the MCP server (servers.sh start)
#   ./ci.sh generate             # the data in GEN_OUT (default data/): GEN_COUNT, GEN_SEED, REFRESH_CACHE=true
#   ./ci.sh generate-summary T   # the cases kept (of GEN_OUT), by kind, in summary.md under the title T
#   ./ci.sh compare A B TITLE    # the answers of two generations of the same cases (their GEN_OUT), side by side
#   ./ci.sh data-pr TITLE        # data/ proposed by a pull request (branch BRANCH) to GITHUB_REF_NAME (GH_TOKEN)
#   ./ci.sh eval                 # RUNS runs of the scenarios (EVAL_SCENARIOS, empty: all), ANSWERS=1: then the answer
#                                # apart, from the tool calls of these runs that passed
#   ./ci.sh eval-summary TITLE   # the reports of the eval
#   ./ci.sh losses TITLE         # the losses of train.log (finetune.sh train)
#   ./ci.sh memory               # the memory and the disk of the Mac
#   ./ci.sh memory-after         # the same after a failure, with the kills of macOS
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(dirname "$HERE")
SUMMARY=${GITHUB_STEP_SUMMARY:-/dev/stdout}
WORK=${FINETUNE_HOME:-$HOME/motis-finetune}
case "$WORK" in /*) ;; *) WORK=$PWD/$WORK ;; esac

case "${1:-}" in
build-server)
  (cd "$APP" && ./gradlew --no-daemon -q :docker:installDist)
  ;;
generate)
  # the results of the tool calls kept on the Mac between the generations (toolCache.ts of the generator): the same
  # calls not asked again to Transitous
  export GEN_CACHE="$WORK/gen-cache.jsonl"
  export GEN_OUT="${GEN_OUT:-$PWD/data}"
  case "$GEN_OUT" in /*) ;; *) GEN_OUT=$PWD/$GEN_OUT ;; esac # from here, as generate-summary reads it
  if [ "${REFRESH_CACHE:-false}" = true ]; then rm -f "$GEN_CACHE"; fi
  cd "$APP/web"
  npm ci --ignore-scripts --no-audit --no-fund
  caffeinate -i npm run gen
  ;;
generate-summary)
  data=${GEN_OUT:-data}
  [ -f "$data/cases.jsonl" ] || exit 0
  {
    echo "## $2"
    echo "$(grep -c '"status":"ok"' "$data/cases.jsonl") kept of $(wc -l < "$data/cases.jsonl");" \
      "$(wc -l < "$data/train.jsonl") train and $(wc -l < "$data/valid.jsonl") valid samples"
    if [ -f "$data/tool-calls.json" ]; then
      # a call with a date asked of an old cache: dated from its start, maybe out of the timetables of MOTIS (about a
      # month before today), without real time
      python3 -c '
import json, sys, datetime
c = json.load(open(sys.argv[1]))
print("tool calls: %d from the cache, %d to the server" % (c["cache"], c["server"]))
start = c.get("cacheStart")
if start and c.get("datedServer"):
    age = (datetime.datetime.now(datetime.timezone.utc) - datetime.datetime.fromisoformat(start.replace("Z", "+00:00"))).days
    if age >= 20:
        print("")
        print("> [!WARNING]")
        print("> %d calls with a date asked to MOTIS for a cache of %d days: dated then, maybe out of its timetables. Run Generate with refresh_cache for cases with a date." % (c["datedServer"], age))
' "$data/tool-calls.json"
    fi
    echo
    echo '| kind | kept | of |'
    echo '|---|---|---|'
    python3 -c '
import json, sys, collections
kept, all = collections.Counter(), collections.Counter()
for line in open(sys.argv[1]):
    case = json.loads(line)
    kind = case["id"].split("-")[1]
    all[kind] += 1
    kept[kind] += case["status"] == "ok"
for kind in sorted(all):
    print(f"| {kind} | {kept[kind]} | {all[kind]} |")
' "$data/cases.jsonl"
  } > summary.md
  cat summary.md >> "$SUMMARY"
  ;;
compare)
  python3 "$HERE/compare.py" "$2" "$3" "$4" > comparison.md
  cat comparison.md >> "$SUMMARY"
  ;;
data-pr)
  TITLE=$2
  export TITLE
  git config user.name "github-actions[bot]"
  git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
  # the branch from the branch of the run as it is now, not as checked out: a workflow changed meanwhile would be
  # pushed back by the bot, refused without the workflows permission
  cp -R data "$RUNNER_TEMP/data"
  git fetch -q origin "$GITHUB_REF_NAME"
  git checkout -q -- data
  git switch -c "$BRANCH" FETCH_HEAD
  rm -rf data && cp -R "$RUNNER_TEMP/data" data
  git add data
  git commit -m "$TITLE"
  git push origin "$BRANCH"
  BODY=$(printf '%s\n\nRun: %s/%s/actions/runs/%s' "$(sed -n '2,$p' summary.md)" \
    "$GITHUB_SERVER_URL" "$GITHUB_REPOSITORY" "$GITHUB_RUN_ID")
  export BODY
  # the JSON with python3 (of macOS), not jq: not on every Mac
  python3 -c 'import json, os, sys; json.dump({k: os.environ[v] for k, v in
    [("title", "TITLE"), ("head", "BRANCH"), ("base", "GITHUB_REF_NAME"), ("body", "BODY")]}, sys.stdout)' |
    curl -sf -X POST -H "Authorization: Bearer $GH_TOKEN" -H "Accept: application/vnd.github+json" \
      "$GITHUB_API_URL/repos/$GITHUB_REPOSITORY/pulls" -d @- |
    python3 -c 'import json, sys; print(json.load(sys.stdin)["html_url"])'
  ;;
eval)
  cd "$APP/web"
  npm ci --ignore-scripts --no-audit --no-fund
  # no sleep of the Mac while the runs go on
  caffeinate -i -w $$ &
  [ -n "${EVAL_SCENARIOS:-}" ] || unset EVAL_SCENARIOS
  for i in $(seq "${RUNS:-1}"); do
    echo "::group::run $i"
    # a failed scenario fails vitest: the report is written all the same, the next runs go on
    npm run eval || echo "::warning::run $i: scenarios failed (see the report)"
    echo "::endgroup::"
  done
  # ANSWERS=1: the answer apart, from the tool calls of the runs that passed (EVAL_REFERENCE of agent.eval.ts)
  if [ "${ANSWERS:-0}" = 1 ]; then
    reference=$(ls eval/results/*.json 2> /dev/null | grep -v -- '-answers\.json$' | paste -sd, -)
    if [ -n "$reference" ]; then
      echo "::group::answers"
      EVAL_REFERENCE=$reference npm run eval || echo "::warning::answers: scenarios failed (see the report)"
      echo "::endgroup::"
    fi
  fi
  ;;
eval-summary)
  echo "## $2" >> "$SUMMARY"
  for f in "$APP"/web/eval/results/*.md; do
    if [ -f "$f" ]; then { cat "$f"; echo; } >> "$SUMMARY"; fi
  done
  ;;
losses)
  {
    echo "## $2"
    echo '```'
    # the table of MLX-LM (iteration, train loss or "val" and the validation loss), without its colors
    sed 's/\x1b\[[0-9;]*m//g' train.log | grep -E '^ +[0-9]+ ' || true
    echo '```'
  } >> "$SUMMARY"
  ;;
memory)
  df -h "$HOME" | tail -1
  sysctl -n hw.memsize vm.swapusage
  memory_pressure | tail -1
  du -sh "$WORK"/* "$HOME/.cache/huggingface" 2> /dev/null || true
  ;;
memory-after)
  df -h "$HOME" | tail -1
  sysctl -n vm.swapusage
  log show --last 15m --predicate 'eventMessage CONTAINS "jetsam" OR eventMessage CONTAINS "memorystatus"' --style compact 2> /dev/null | tail -20 || true
  ;;
*)
  sed -n '2,15p' "$0"
  exit 1
  ;;
esac
