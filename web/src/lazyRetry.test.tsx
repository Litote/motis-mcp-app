// @vitest-environment jsdom
import { cleanup, render, screen } from "@testing-library/react";
import { Suspense } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { RELOADED_KEY, RETRY_DELAYS, lazyRetry, reloadOnce, withRetries } from "./lazyRetry";

const failure = new TypeError("Failed to fetch dynamically imported module");

beforeEach(() => vi.useFakeTimers());

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe("withRetries", () => {
  it("loads once when it succeeds", async () => {
    const load = vi.fn().mockResolvedValue("module");
    await expect(withRetries(load)).resolves.toBe("module");
    expect(load).toHaveBeenCalledOnce();
  });

  it("waits before each new attempt", async () => {
    const load = vi.fn().mockRejectedValueOnce(failure).mockRejectedValueOnce(failure).mockResolvedValue("module");
    const loaded = withRetries(load);
    await vi.advanceTimersByTimeAsync(RETRY_DELAYS[0] - 1);
    expect(load).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(load).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(RETRY_DELAYS[1]);
    await expect(loaded).resolves.toBe("module");
  });

  it("fails with the error of the last attempt", async () => {
    const load = vi.fn().mockRejectedValueOnce(new Error("first")).mockRejectedValue(failure);
    const loaded = expect(withRetries(load)).rejects.toBe(failure);
    await vi.runAllTimersAsync();
    await loaded;
    expect(load).toHaveBeenCalledTimes(RETRY_DELAYS.length + 1);
  });
});

describe("reloadOnce", () => {
  const fail = () => Promise.reject(failure);

  it("reloads the page once, then throws the error", async () => {
    const reload = vi.fn();
    void reloadOnce(fail, reload);
    await vi.waitFor(() => expect(reload).toHaveBeenCalledOnce());
    // the page reloaded fails too
    await expect(reloadOnce(fail, reload)).rejects.toBe(failure);
    expect(reload).toHaveBeenCalledOnce();
  });

  it("may reload again after a success", async () => {
    sessionStorage.setItem(RELOADED_KEY, "1");
    await expect(reloadOnce(() => Promise.resolve("module"), vi.fn())).resolves.toBe("module");
    expect(sessionStorage.getItem(RELOADED_KEY)).toBeNull();
  });

  it("does not reload offline", async () => {
    vi.spyOn(navigator, "onLine", "get").mockReturnValue(false);
    const reload = vi.fn();
    await expect(reloadOnce(fail, reload)).rejects.toBe(failure);
    expect(reload).not.toHaveBeenCalled();
  });

  it("does not reload when the storage is refused, and still loads", async () => {
    vi.stubGlobal("sessionStorage", undefined);
    try {
      const reload = vi.fn();
      await expect(reloadOnce(fail, reload)).rejects.toBe(failure);
      expect(reload).not.toHaveBeenCalled();
      await expect(reloadOnce(() => Promise.resolve("module"), reload)).resolves.toBe("module");
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe("lazyRetry", () => {
  it.each([false, true])("shows the component after a failed download (reload: %s)", async (reload) => {
    vi.useRealTimers();
    const load = vi.fn().mockRejectedValueOnce(failure).mockResolvedValue(() => <p>view</p>);
    const View = lazyRetry(load, { reload });
    render(
      <Suspense fallback="loading">
        <View />
      </Suspense>,
    );
    expect(await screen.findByText("view", {}, { timeout: 3000 })).toBeTruthy();
    expect(load).toHaveBeenCalledTimes(2);
  });
});
