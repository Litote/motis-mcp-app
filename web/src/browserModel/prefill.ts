/**
 * Most tokens of the prompt read by the model in one pass. The prompt (~3000 tokens) in a single one is a long work of
 * the GPU: that of some phones is reset by its driver before the end (VK_ERROR_DEVICE_LOST).
 */
export const PREFILL_CHUNK = 128;

/**
 * Where the passes reading the tokens [from, to[ of a prompt end, of [size] tokens at most each: the last one is [to].
 */
export function passEnds(from: number, to: number, size = PREFILL_CHUNK): number[] {
  const ends: number[] = [];
  for (let end = from + size; end < to; end += size) ends.push(end);
  if (to > from) ends.push(to);
  return ends;
}
