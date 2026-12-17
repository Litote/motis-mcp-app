// @vitest-environment jsdom
import { beforeEach, describe, expect, it, vi } from "vitest";
import { ERROR_TOOL, reportError, reportRenderError, resetErrors, trackErrors } from "./errorReport";
import { MAX_SENT } from "./pageError";

describe("errorReport", () => {
  let send: ReturnType<typeof vi.fn<(args: Record<string, unknown>) => Promise<unknown>>>;
  let target: EventTarget;

  beforeEach(() => {
    resetErrors();
    send = vi.fn<(args: Record<string, unknown>) => Promise<unknown>>().mockResolvedValue({});
    target = new EventTarget();
    trackErrors("web", target as unknown as Window, send);
  });

  it("is the tool reserved to the views and the chat", () => {
    expect(ERROR_TOOL).toBe("report_error");
  });

  it("sends an exception with its stack, the page and the browser, nothing the user wrote", () => {
    const error = new TypeError("messages is undefined");
    reportError(error);
    expect(send).toHaveBeenCalledOnce();
    const args = send.mock.calls[0][0];
    expect(args.source).toBe("web");
    expect(args.message).toBe("TypeError: messages is undefined");
    expect(args.stack).toBe(error.stack);
    expect(args.context).toMatch(/^page: \/.*\nlanguage: .+\nbrowser: /);
  });

  it("sends each error once, and a few at most", () => {
    // thrown at the same place, as the same bug met again
    const fail = (message: string) => reportError(new Error(message));
    fail("same");
    fail("same");
    expect(send).toHaveBeenCalledTimes(1);
    for (let i = 0; i < MAX_SENT + 2; i++) fail(`error ${i}`);
    expect(send).toHaveBeenCalledTimes(MAX_SENT);
  });

  it("listens to the errors and the rejections of the page", () => {
    target.dispatchEvent(Object.assign(new Event("error"), { error: new RangeError("bad index"), message: "Uncaught RangeError" }));
    target.dispatchEvent(Object.assign(new Event("unhandledrejection"), { reason: "aborted" }));
    expect(send.mock.calls.map((call) => call[0].message)).toEqual(["RangeError: bad index", "aborted"]);
  });

  it("sends a value thrown that is not an Error as JSON", () => {
    reportError({ code: 42 });
    const cyclic: Record<string, unknown> = {};
    cyclic.self = cyclic;
    reportError(cyclic);
    expect(send.mock.calls.map((call) => call[0].message)).toEqual(['{"code":42}', "[object Object]"]);
  });

  it("ignores the errors of the browser", () => {
    reportError(null, "Script error.");
    reportError(new Error("ResizeObserver loop limit exceeded"));
    reportError(undefined);
    expect(send).not.toHaveBeenCalled();
  });

  it("logs and reports the errors of the rendering", () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => {});
    const error = new Error("render failed");
    reportRenderError(error);
    expect(log).toHaveBeenCalledWith(error);
    expect(send).toHaveBeenCalledOnce();
    log.mockRestore();
  });

  it("does not fail when the server cannot be reached", async () => {
    send.mockRejectedValue(new Error("offline"));
    expect(() => reportError(new Error("bug"))).not.toThrow();
    await new Promise((resolve) => setTimeout(resolve, 0));
  });
});
