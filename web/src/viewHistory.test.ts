// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import { ViewHistory } from "./viewHistory";

/** Runs [action], which moves in the history, and waits for the page shown: the one after an entry skipped too. */
async function moved(action: () => void): Promise<void> {
  action();
  await new Promise((resolve) => setTimeout(resolve, 50));
}

const back = () => moved(() => window.history.back());
const shown = () => (window.history.state as { erranceView?: number } | null)?.erranceView ?? 0;

const views: ViewHistory[] = [];
function view() {
  const onBack = vi.fn();
  const history = new ViewHistory(onBack);
  views.push(history);
  return { history, onBack };
}

afterEach(() => {
  views.splice(0).forEach((history) => history.close());
  window.history.pushState(null, "", "/");
});

describe("ViewHistory", () => {
  it("goes back in the view, the page kept", async () => {
    const { history, onBack } = view();
    history.setDepth(1);
    expect(shown()).toBe(1);

    await back();
    expect(onBack.mock.calls).toEqual([[0]]);
    expect(shown()).toBe(0);
    // the view tells its new depth: known already
    history.setDepth(0);
    await back();
    expect(onBack).toHaveBeenCalledTimes(1);
  });

  it("leaves the entry closed by the button of the view, without telling it", async () => {
    const { history, onBack } = view();
    history.setDepth(1);
    await moved(() => history.setDepth(0));
    expect(shown()).toBe(0);
    expect(onBack).not.toHaveBeenCalled();
  });

  it("goes back in the last view opened first", async () => {
    const first = view();
    const second = view();
    first.history.setDepth(1);
    second.history.setDepth(1);

    await back();
    expect(second.onBack).toHaveBeenCalledWith(0);
    expect(first.onBack).not.toHaveBeenCalled();
    await back();
    expect(first.onBack).toHaveBeenCalledWith(0);
  });

  it("skips the entry of a view closed under the one of another view", async () => {
    const first = view();
    const second = view();
    const third = view();
    first.history.setDepth(1);
    second.history.setDepth(1);
    third.history.setDepth(1);
    await moved(() => second.history.setDepth(0));
    // the train of the third view is still shown
    expect(shown()).toBe(3);

    await back();
    expect(third.onBack).toHaveBeenCalledWith(0);
    await back();
    expect(first.onBack).toHaveBeenCalledWith(0);
    expect(second.onBack).not.toHaveBeenCalled();
  });

  it("opens again after a page back", async () => {
    const { history, onBack } = view();
    history.setDepth(1);
    await back();
    history.setDepth(1);
    await back();
    expect(onBack).toHaveBeenCalledTimes(2);
  });

  it("forgets a view removed from the page", async () => {
    const { history, onBack } = view();
    history.setDepth(1);
    history.close();
    await back();
    expect(onBack).not.toHaveBeenCalled();
  });
});
