// also read by the evaluation of the fine-tuning (finetune/webllm), its types only erased: no import here

/**
 * The penalty of the tokens already in the prompt or the output, the one recommended by Liquid AI for LFM2: without it,
 * the model looped on a time ("um 10:43 Uhr um 10:43 Uhr…") until the token limit.
 */
export const REPETITION_PENALTY = 1.05;

/**
 * A text that loops: the same piece of 5 to 60 characters 7 times in a row or more (" um 10:43 Uhr", ", 19:38"). The
 * model in the browser looped so on a time until the token limit, even with a repetition penalty.
 */
const LOOP = /([\s\S]{5,60}?)\1{6,}/g;

/** The first loop of [text]; not the lines of Markdown (the separators of a table, a rule): no letter nor digit. */
function findLoop(text: string): RegExpExecArray | undefined {
  return [...text.matchAll(LOOP)].find((loop) => /[\p{L}\p{N}]/u.test(loop[1]));
}

/** The characters of the end of a streamed text searched for a loop, at each token. */
const TAIL = 600;

/** If the end of [text] loops. */
export function endsInLoop(text: string): boolean {
  return findLoop(text.slice(-TAIL)) !== undefined;
}

/** [text] up to its first loop, the piece repeated kept once, then "…"; [text] itself if it does not loop. */
export function cutLoop(text: string): string {
  const loop = findLoop(text);
  if (!loop) return text;
  let end = loop.index + loop[1].length;
  while (end > 0 && SEPARATORS.has(text[end - 1])) end--;
  return text.slice(0, end) + "…";
}

/** The characters removed at the end of a text cut: those between the pieces of a list. */
const SEPARATORS = new Set([" ", "\n", "\t", ",", ";", ":", "-"]);
