// @vitest-environment jsdom
import { cleanup, render, screen } from "@testing-library/react";
import { Suspense } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { RETRY_DELAYS, lazyRetry, withRetries } from "./lazyRetry";

const failure = new TypeError("Failed to fetch dynamically imported module");

beforeEach(() => vi.useFakeTimers());

afterEach(() => {
  cleanup();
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

describe("lazyRetry", () => {
  it("shows the component after a failed download", async () => {
    vi.useRealTimers();
    const load = vi.fn().mockRejectedValueOnce(failure).mockResolvedValue(() => <p>view</p>);
    const View = lazyRetry(load);
    render(
      <Suspense fallback="loading">
        <View />
      </Suspense>,
    );
    expect(await screen.findByText("view", {}, { timeout: 3000 })).toBeTruthy();
    expect(load).toHaveBeenCalledTimes(2);
  });
});
