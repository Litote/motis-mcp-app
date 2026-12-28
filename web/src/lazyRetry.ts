// The components loaded on demand (a chunk of the build): a download that fails, a network cut most of the time, is tried
// again. React keeps the failure of `lazy` for good: without it, one failure replaces the page by CrashBoundary.
import { lazy, type ComponentType, type LazyExoticComponent } from "react";

/** Waits before the new attempts, in ms. */
export const RETRY_DELAYS = [500, 2000];

/** In the session storage, while a page reloaded by [reloadOnce] has not loaded its component. */
export const RELOADED_KEY = "chunk-reloaded";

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

/**
 * Loads with [load], and reloads the page when it fails: some browsers keep the failure of an import until then. Once
 * only: the error is thrown when the page was already reloaded, when this cannot be remembered (storage refused, as in
 * some iframes), and offline, where the page would be lost.
 */
export async function reloadOnce<T>(load: () => Promise<T>, reload: () => void = () => location.reload()): Promise<T> {
  try {
    const loaded = await load();
    forgetReload();
    return loaded;
  } catch (error) {
    if (!navigator.onLine || !rememberReload()) throw error;
    reload();
    // pending until the page is replaced: its loader stays
    return new Promise<T>(() => undefined);
  }
}

/** Whether the page may be reloaded: not done yet, and now remembered. */
function rememberReload(): boolean {
  try {
    if (sessionStorage.getItem(RELOADED_KEY)) return false;
    sessionStorage.setItem(RELOADED_KEY, "1");
    return true;
  } catch {
    return false;
  }
}

function forgetReload(): void {
  try {
    sessionStorage.removeItem(RELOADED_KEY);
  } catch {
    // storage refused: nothing was remembered
  }
}

/**
 * `lazy` of React for the component loaded by [load], with new attempts ([withRetries]). [reload]: then reloads the page
 * ([reloadOnce]), for a page that loses nothing by it.
 */
export function lazyRetry<P>(load: () => Promise<ComponentType<P>>, { reload = false } = {}): LazyExoticComponent<ComponentType<P>> {
  const retried = () => withRetries(load);
  return lazy(async () => ({ default: await (reload ? reloadOnce(retried) : retried()) }));
}
