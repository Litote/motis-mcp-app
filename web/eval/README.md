# Agent evaluation

Checks what models do with the tools of the server: each scenario of [scenarios.ts](scenarios.ts) is sent, as a user
message, to the agent of the web chat ([src/agent.ts](../src/agent.ts), unchanged: same system prompt, tools and loop),
which calls a real MCP server. Its tool calls and its answer are then checked ([checks.ts](checks.ts)):

- for every scenario: the run completed (not stopped by the step limit), an answer was given, no tool returned an error
  (unless the scenario expects one), and the answer is short (≤ 1500 characters: the views show the details);
- per scenario: the tools called, in order (e.g. `explore_area` then `route_details`), some arguments (e.g. `arriveBy`,
  `wheelchair`, a time of tomorrow at 08:00 in the local time of Lyon) and some properties of the answer (e.g. in English
  for an English message, or telling the service alerts given by the tools, when they give some).

The checks bear on the tool calls rather than on the facts of the answer, which depend on the timetable of the day.

## Run

```bash
# MCP server (or EVAL_MCP_URL=<deployed endpoint>)
MOTIS_APP_CONTACT=you@example.org docker/build/install/motis-mcp-app/bin/motis-mcp-app --http --port 3001

cd web
OPENROUTER_API_KEY=sk-or-... npm run eval
```

| Variable             | Default                              |                                                    |
|----------------------|--------------------------------------|----------------------------------------------------|
| `OPENROUTER_API_KEY` | —                                    | required (skipped without it)                      |
| `EVAL_MODELS`        | recommended model of the web chat    | comma-separated OpenRouter model ids               |
| `EVAL_MCP_URL`       | `http://localhost:3001/mcp`          | MCP endpoint                                       |
| `EVAL_SCENARIOS`     | all                                  | comma-separated scenario ids, e.g. `local_time,ambiguous` |
| `EVAL_DELAY_MS`      | `0`                                  | pause between runs (free models: 20 requests/min)  |

A full run is 30 scenarios × about 2 to 4 model calls per model: with a free model (50 requests per day without
credits), run a few scenarios at a time with `EVAL_SCENARIOS`.

The report is written to `web/eval/results/<date>.md` (and `.json`, git-ignored): a table scenario × model (checks
passed, model calls, duration), then the tool calls and the answer of each failed run. Vitest also lists the failed
checks of each scenario.

### Tool calls and answer apart

Each check measures either the **tool calls** (the tools, their arguments: what the MCP server is asked, and the calls
after an ambiguous place) or the **answer** (written from their results: length, ids, days of the week, alerts, the
candidates named). The report adds two rows to its total: the scenarios whose calls passed, and those whose answer
passed; each failed check is followed by its kind.

A wrong call fails the answer too (no results to answer from). To measure the answer alone, `EVAL_REFERENCE` gives
results files of earlier evaluations (comma-separated): the calls of their runs whose calls passed are made in place of
the model (their dates moved to today), and the model only writes the answer from their results:

```bash
EVAL_REFERENCE=eval/results/2026-12-31T08-12-40.json npm run eval
```

Only the scenarios with such calls are run; the report is `<date>-answers.md`, the scores of the models are not
updated. In the fine-tuning (`finetune/ci.sh eval`), `ANSWERS=1` runs it after the runs, from their calls.

## Local models

To evaluate a model running on this machine (e.g. a small model meant for the browser) with an OpenAI-compatible server
such as llama.cpp `llama-server` (`--jinja`, the tools in the chat template):

```bash
EVAL_BASE_URL=http://localhost:8080/v1 EVAL_MODELS=gemma-4-E2B-it-Q4_K_M npm run eval
```

| Variable                | Default |                                                                                       |
|-------------------------|---------|---------------------------------------------------------------------------------------|
| `EVAL_BASE_URL`         | —       | server answering the chat completions instead of OpenRouter: no key nor fallbacks     |
| `EVAL_LITE`             | —       | `1`: a lighter prompt (below), the tools of the server unchanged                      |
| `EVAL_LITE_PROFILE`     | —       | `browser`: the profile of the models in the browser (below, and the fine-tuning data) |
| `EVAL_LITE_TOOLS`       | all     | comma-separated tools given to the model                                              |
| `EVAL_LITE_TOOL_CHARS`  | `200`   | descriptions of the tools cut to their first sentence, at most these characters       |
| `EVAL_LITE_PARAM_CHARS` | `100`   | same for the descriptions of the parameters                                           |
| `EVAL_LITE_DROP`        | —       | comma-separated parameters left out (the paging ones always are)                      |
| `EVAL_LITE_REQUIRE`     | —       | comma-separated `tool.parameter` declared required, e.g. `departures.modes`           |
| `EVAL_LITE_RESULT_CHARS`| `3000`  | tool results given back to the model cut to these characters                          |
| `EVAL_DUMP`             | —       | prefix of files the requests are written to (`<prefix>.1.json`…), to measure the prompt |

The prompt measured with the tokenizer of the model: send a dumped request with `max_tokens` 1 and read
`usage.prompt_tokens`. The models of the browser (WebLLM) have a context of 4096 tokens: e.g. 3 tools (`plan_journey`,
`departures`, `search_places`), descriptions of 150 and 100 characters, the rare parameters left out and results of
1500 characters make a first request of about 1500 tokens with Gemma 4 E2B. These runs leave
`src/model-scores.json` unchanged: its scores are those of the models of OpenRouter, from which the chat chooses.

## Scores and the recommended model

Each run also updates [src/model-scores.json](../src/model-scores.json): the last result of each scenario per model
(passed or not, duration, day). Commit it: the web chat chooses its free model from it ([src/modelScores.ts](../src/modelScores.ts)).

- Score of a model: (scenarios passed + 1) / (scenarios run + 2), so that a model run on few scenarios does not rank
  above one run on many with a few failures (1/1 scores 0.67, 3/3 0.8, 15/16 0.89). Equal scores: the fastest first.
- A run ended by an error (rate limited, model no longer free, network…) measured nothing: it is shown as "not
  evaluated" and leaves the score unchanged.
- The request is that of the chat, the fallbacks of the model evaluated included: a request OpenRouter refuses fails
  the runs. A run answered by a fallback model, even in part, measured another model: it is left out like an error.
- Recommended model: the best one still free on OpenRouter, unless the user chose another one. Fallbacks of a free
  model: the next ones (2 at most: OpenRouter takes 3 models in a request), scoring at least 0.5.

To evaluate a new free model, run it with `EVAL_MODELS`: it is recommended as soon as it ranks first.

## Daily evaluation

[model-scores.yml](../../.github/workflows/model-scores.yml) completes the scores every day, with 25 model calls at
most (`EVAL_AUTO=1`, `EVAL_MAX_CALLS=25`: half of the 50 daily requests of a free OpenRouter account):

- runs planned ([plan.ts](plan.ts)): the scenarios without result of the free models listed by OpenRouter, the models
  already scored first (best first), then the new ones (newest first). A model that failed twice and scores under 0.5
  is no longer completed. After the missing scenarios of the models already scored, and before the new models, the
  results older than 14 days of the models scoring at least 0.5 (oldest first): the recommended model and its
  fallbacks are evaluated again, so that their score follows the model, even while many new models wait. The plan is
  not cut to the budget: the runs stop once it is spent, and a model skipped does not hold back the
  runs after it. Nothing is planned, and nothing called, once every free model listed is evaluated and up to date;
- a scenario is started only with 4 calls left at least, and a model is skipped after 2 errors in a row (rate
  limited…). A re-run ended by an error keeps the old result, planned again the next days: a model failing every day
  keeps its old score. A model no longer listed, or no longer free, is not recommended once the chat has the list of
  the models (until then, the best of the scores is);
- the budget is also bounded by the free requests left today (`GET /api/v1/key`): with fewer than 4, nothing is
  planned. An error of the account ([account.ts](account.ts): invalid key, negative balance or key limit, daily quota
  reached) stops the evaluation: the scores obtained before it are committed, then the run fails, to be notified. A
  model failing a check does not fail it;
- the scores are committed to the branch `model-scores`, in a pull request merged once approved (auto-merge).

It needs the `OPENROUTER_API_KEY` secret (nothing is evaluated without it). Locally, the same run:
`EVAL_AUTO=1 EVAL_MAX_CALLS=25 OPENROUTER_API_KEY=sk-or-... npm run eval`.

## Add a scenario

Add it to [scenarios.ts](scenarios.ts): an `id`, the `prompt`, and the expected `tools` with checks of their `args` and
of the `answer`. Prefer checks on the arguments (what the model understood) to checks on the answer (which depends on
the data of the day).
