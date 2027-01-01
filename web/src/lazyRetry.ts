// The components loaded on demand (a chunk of the build): a download that fails, a network cut most of the time, is tried
// again. React keeps the failure of `lazy` for good: without it, one failure replaces the page by CrashBoundary.
import { lazy, type ComponentType, type LazyExoticComponent } from "react";

/** Waits before the new attempts, in ms. */
export const RETRY_DELAYS = [500, 2000];

/** Loads with [load], again after each of the [delays] when it fails; the error is the one of the last attempt. */
export async function withRetries<T>(load: () => Promise<T>, delays: readonly number[] = RETRY_DELAYS): Promise<T> {
  for (const delay of delays) {
    try {
      return await load();
    } catch {
      await new Promise((resolve) => setTimeout(resolve, delay));
    }
  }
  return load();
}

/** `lazy` of React for the component loaded by [load], with new attempts ([withRetries]). */
export function lazyRetry<P>(load: () => Promise<ComponentType<P>>): LazyExoticComponent<ComponentType<P>> {
  return lazy(async () => ({ default: await withRetries(load) }));
}
