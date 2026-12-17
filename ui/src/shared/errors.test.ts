import type { App } from "@modelcontextprotocol/ext-apps";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { enableErrorReports, ERROR_TOOL, record, resetErrors, trackErrors } from "./errors";
import { MAX_SENT } from "./pageError";

function fakeApp(serverTools: boolean = true) {
  const callServerTool = vi.fn().mockResolvedValue({ content: [{ type: "text", text: "Error received." }] });
  const getHostCapabilities = () => (serverTools ? { serverTools: {} } : {});
  return { app: { callServerTool, getHostCapabilities } as unknown as App, callServerTool };
}

const context = () => ({ view: "departures", tool: "departures", host: "Claude 1.2" });

describe("errors", () => {
  beforeEach(() => resetErrors());

  it("sends an exception with its stack and the view, without the arguments", () => {
    const { app, callServerTool } = fakeApp();
    trackErrors(app, context, new EventTarget() as unknown as Window);
    enableErrorReports(app);
    const error = new TypeError("board is undefined");
    record(error);
    expect(callServerTool).toHaveBeenCalledOnce();
    const { name, arguments: args } = callServerTool.mock.calls[0][0];
    expect(name).toBe(ERROR_TOOL);
    expect(args.source).toBe("departures");
    expect(args.message).toBe("TypeError: board is undefined");
    expect(args.stack).toBe(error.stack);
    expect(args.context).toContain("view: departures\ntool: departures\n");
    expect(args.context).not.toContain("arguments:");
    expect(args.host).toBe("Claude 1.2");
  });

  it("sends each error once, and a few at most", () => {
    const { app, callServerTool } = fakeApp();
    trackErrors(app, context, new EventTarget() as unknown as Window);
    enableErrorReports(app);
    const fail = (message: string) => record(new Error(message));
    fail("same");
    fail("same");
    expect(callServerTool).toHaveBeenCalledTimes(1);
    for (let i = 0; i < MAX_SENT + 2; i++) fail(`error ${i}`);
    expect(callServerTool).toHaveBeenCalledTimes(MAX_SENT);
  });

  it("keeps the errors met before the connection, sent once connected", () => {
    const { app, callServerTool } = fakeApp();
    trackErrors(app, context, new EventTarget() as unknown as Window);
    record("rejected");
    expect(callServerTool).not.toHaveBeenCalled();
    enableErrorReports(app);
    expect(callServerTool).toHaveBeenCalledOnce();
    expect(callServerTool.mock.calls[0][0].arguments.message).toBe("rejected");
  });

  it("sends nothing when the host does not let the view call the server", () => {
    const { app, callServerTool } = fakeApp(false);
    trackErrors(app, context, new EventTarget() as unknown as Window);
    record(new Error("before"));
    enableErrorReports(app);
    record(new Error("after"));
    expect(callServerTool).not.toHaveBeenCalled();
  });

  it("sends a value thrown that is not an Error as JSON", () => {
    const { app, callServerTool } = fakeApp();
    trackErrors(app, context, new EventTarget() as unknown as Window);
    enableErrorReports(app);
    record({ code: 42 });
    expect(callServerTool.mock.calls[0][0].arguments.message).toBe('{"code":42}');
  });

  it("ignores the errors of the browser", () => {
    const { app, callServerTool } = fakeApp();
    trackErrors(app, context, new EventTarget() as unknown as Window);
    enableErrorReports(app);
    record(null, "Script error.");
    record(new Error("ResizeObserver loop completed with undelivered notifications."));
    record(undefined);
    expect(callServerTool).not.toHaveBeenCalled();
  });

  it("listens to the errors and the rejections of the page", () => {
    const { app, callServerTool } = fakeApp();
    const target = new EventTarget();
    trackErrors(app, context, target as unknown as Window);
    enableErrorReports(app);
    const error = Object.assign(new Event("error"), { error: new RangeError("bad index"), message: "Uncaught RangeError: bad index" });
    target.dispatchEvent(error);
    target.dispatchEvent(Object.assign(new Event("unhandledrejection"), { reason: new Error("not loaded") }));
    expect(callServerTool.mock.calls.map((call) => call[0].arguments.message)).toEqual(["RangeError: bad index", "Error: not loaded"]);
  });

  it("does not fail when the host refuses the call", async () => {
    const { app, callServerTool } = fakeApp();
    callServerTool.mockRejectedValue(new Error("refused"));
    trackErrors(app, context, new EventTarget() as unknown as Window);
    enableErrorReports(app);
    expect(() => record(new Error("bug"))).not.toThrow();
    await new Promise((resolve) => setTimeout(resolve, 0));
  });
});
