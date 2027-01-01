// @vitest-environment jsdom
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

/** AppBridge of the last view: its handlers are the ones set by McpAppView. */
type Handler = (params: Record<string, unknown>) => unknown;
interface FakeBridge {
  onmessage?: Handler;
  onopenlink?: Handler;
  onupdatemodelcontext?: Handler;
  onsizechange?: Handler;
  onrequestdisplaymode?: Handler;
  oninitialized?: () => void;
  onclose?: () => void;
  connect: ReturnType<typeof vi.fn>;
  close: ReturnType<typeof vi.fn>;
  sendSandboxResourceReady: ReturnType<typeof vi.fn>;
  sendToolInput: ReturnType<typeof vi.fn>;
  sendToolResult: ReturnType<typeof vi.fn>;
  sendHostContextChange: ReturnType<typeof vi.fn>;
}

const mocks = vi.hoisted(() => ({
  bridges: [] as FakeBridge[],
  connectMcp: vi.fn(),
  toolView: vi.fn(),
  setViewContext: vi.fn(),
  resizeCallbacks: [] as (() => void)[],
}));

vi.mock("@modelcontextprotocol/ext-apps/app-bridge", () => ({
  AppBridge: vi.fn(function (this: FakeBridge) {
    this.connect = vi.fn(async () => undefined);
    this.close = vi.fn(async () => this.onclose?.());
    // the view initializes once it has its HTML
    this.sendSandboxResourceReady = vi.fn(async () => setTimeout(() => this.oninitialized?.()));
    this.sendToolInput = vi.fn(async () => undefined);
    this.sendToolResult = vi.fn(async () => undefined);
    this.sendHostContextChange = vi.fn(async () => undefined);
    mocks.bridges.push(this);
  }),
  PostMessageTransport: vi.fn(function () {}),
  buildAllowAttribute: (permissions?: { geolocation?: object }) => (permissions?.geolocation ? "geolocation" : ""),
}));
vi.mock("./mcp", () => ({ connectMcp: mocks.connectMcp, toolView: mocks.toolView }));
vi.mock("./viewContext", () => ({ setViewContext: mocks.setViewContext }));
vi.mock("./config", () => ({ loadConfig: async () => ({ sandboxUrl: "https://sandbox.example/sandbox.html" }) }));

const { McpAppView } = await import("./McpAppView");
const { chooseLanguage } = await import("./i18n");

const RESULT = { content: [{ type: "text" as const, text: "12:04" }] };
const server = { implementation: { name: "Errance", version: "1" }, client: { getServerCapabilities: () => ({ tools: {}, resources: {} }) } };

function frame(): HTMLIFrameElement {
  return screen.getByTitle("departures") as HTMLIFrameElement;
}

/** Renders the view and plays the sandbox handshake. */
async function renderView(
  onMessage = vi.fn(),
  page?: { onShared: (tool: string, args: Record<string, unknown>, initial: boolean) => void },
  embeddedFullPageUrl?: string,
): Promise<FakeBridge> {
  render(
    <McpAppView
      toolCallId="call-1"
      toolName="departures"
      args={{ stop: "Lyon" }}
      result={RESULT}
      onMessage={onMessage}
      page={!!page}
      onShared={page?.onShared}
      embeddedFullPageUrl={embeddedFullPageUrl}
    />,
  );
  await waitFor(() => expect(frame().src).not.toBe(""));
  window.dispatchEvent(new MessageEvent("message", { source: frame().contentWindow, data: { method: "ui/notifications/sandbox-proxy-ready" } }));
  await waitFor(() => expect(mocks.bridges.at(-1)?.sendToolResult).toHaveBeenCalled());
  return mocks.bridges.at(-1)!;
}

beforeEach(() => {
  mocks.connectMcp.mockResolvedValue(server);
  mocks.toolView.mockResolvedValue({ html: "<html></html>", csp: { resourceDomains: ["https://tiles"] }, permissions: { geolocation: {} } });
  vi.stubGlobal("matchMedia", () => ({ matches: false }));
  vi.stubGlobal(
    "ResizeObserver",
    vi.fn(function (callback: () => void) {
      mocks.resizeCallbacks.push(callback);
      return { observe: vi.fn(), disconnect: vi.fn() };
    }),
  );
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.unstubAllGlobals();
  mocks.bridges.length = 0;
  mocks.resizeCallbacks.length = 0;
});

describe("McpAppView", () => {
  it("loads the view in the sandbox and sends it the tool input and result", async () => {
    const bridge = await renderView();

    const url = new URL(frame().src);
    expect(url.origin + url.pathname).toBe("https://sandbox.example/sandbox.html");
    expect(JSON.parse(url.searchParams.get("csp")!)).toEqual({ resourceDomains: ["https://tiles"] });
    expect(frame().getAttribute("allow")).toBe("geolocation");
    expect(bridge.sendSandboxResourceReady).toHaveBeenCalledWith({
      html: "<html></html>",
      csp: { resourceDomains: ["https://tiles"] },
      permissions: { geolocation: {} },
    });
    expect(bridge.sendToolInput).toHaveBeenCalledWith({ arguments: { stop: "Lyon" } });
    expect(bridge.sendToolResult).toHaveBeenCalledWith(RESULT);
  });

  it("loads the view while its tool runs, its height followed from the result", async () => {
    const view = (result?: typeof RESULT) => <McpAppView toolCallId="call-1" toolName="departures" args={{ stop: "Lyon" }} result={result} onMessage={vi.fn()} />;
    const { rerender } = render(view());
    await waitFor(() => expect(frame().src).not.toBe(""));
    window.dispatchEvent(new MessageEvent("message", { source: frame().contentWindow, data: { method: "ui/notifications/sandbox-proxy-ready" } }));
    await waitFor(() => expect(mocks.bridges.at(-1)?.sendSandboxResourceReady).toHaveBeenCalled());
    const bridge = mocks.bridges.at(-1)!;
    await act(() => new Promise((resolve) => setTimeout(resolve, 5)));
    expect(bridge.sendToolInput).not.toHaveBeenCalled();
    // the height of the view while it loads
    act(() => void bridge.onsizechange!({ height: 60 }));
    expect(frame().style.height).toBe("");
    expect(document.querySelector(".view-loading")).not.toBeNull();

    rerender(view(RESULT));
    await waitFor(() => expect(document.querySelector(".view-loading")).toBeNull());
    expect(bridge.sendToolInput).toHaveBeenCalledExactlyOnceWith({ arguments: { stop: "Lyon" } });
    expect(bridge.sendToolResult).toHaveBeenCalledExactlyOnceWith(RESULT);
    expect(mocks.bridges).toHaveLength(1);
    act(() => void bridge.onsizechange!({ height: 700 }));
    expect(frame().style.height).toBe("700px");
  });

  it("handles the requests of the view", async () => {
    const onMessage = vi.fn();
    const open = vi.fn();
    vi.stubGlobal("open", open);
    const bridge = await renderView(onMessage);

    await bridge.onmessage!({ content: [{ type: "text", text: " Departures of Perrache " }, { type: "image" }] });
    expect(onMessage).toHaveBeenCalledWith("Departures of Perrache");

    await bridge.onopenlink!({ url: "https://tcl.fr" });
    expect(open).toHaveBeenCalledWith("https://tcl.fr", "_blank", "noopener,noreferrer");
    // a view is not trusted: only web links are opened
    expect(await bridge.onopenlink!({ url: "javascript:alert(document.domain)" })).toEqual({ isError: true });
    expect(await bridge.onopenlink!({ url: "not a url" })).toEqual({ isError: true });
    expect(open).toHaveBeenCalledTimes(1);

    await bridge.onupdatemodelcontext!({ content: [{ type: "text", text: "Selected: T1" }] });
    expect(mocks.setViewContext).toHaveBeenCalledWith("call-1", "Selected: T1");
    await bridge.onupdatemodelcontext!({});
    expect(mocks.setViewContext).toHaveBeenLastCalledWith("call-1", null);

    act(() => void bridge.onsizechange!({ height: 420 }));
    expect(frame().style.height).toBe("420px");

    mocks.resizeCallbacks.forEach((callback) => callback());
    // jsdom has no layout: width 0, nothing sent
    expect(bridge.sendHostContextChange).not.toHaveBeenCalled();
  });

  it("gives its page the call shown by the view, checked, and not as a context of a model", async () => {
    const onShared = vi.fn();
    const bridge = await renderView(vi.fn(), { onShared });

    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/shared": { tool: "departures", args: { stop: "Lyon", stopId: "s1" }, initial: true } } });
    expect(onShared).toHaveBeenCalledWith("departures", { stop: "Lyon", stopId: "s1" }, true);
    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/shared": { tool: "departures", args: { stop: "Lyon", via: "Grenoble" } } } });
    expect(onShared).toHaveBeenLastCalledWith("departures", { stop: "Lyon", via: "Grenoble" }, false);
    // a view is not trusted
    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/shared": { tool: 1, args: {} } } });
    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/shared": { tool: "departures", args: ["Lyon"] } } });
    expect(onShared).toHaveBeenCalledTimes(2);
    expect(mocks.setViewContext).not.toHaveBeenCalled();
  });

  it("tells the view whether its page hides its form, and gives the page its request to show it", async () => {
    const { AppBridge } = await import("@modelcontextprotocol/ext-apps/app-bridge");
    const onShowForm = vi.fn();
    const view = (formHidden: boolean) => (
      <McpAppView toolCallId="call-1" toolName="departures" args={{ stop: "Lyon" }} result={RESULT} onMessage={vi.fn()} page formHidden={formHidden} onShowForm={onShowForm} />
    );
    const { rerender } = render(view(true));
    await waitFor(() => expect(frame().src).not.toBe(""));
    window.dispatchEvent(new MessageEvent("message", { source: frame().contentWindow, data: { method: "ui/notifications/sandbox-proxy-ready" } }));
    await waitFor(() => expect(mocks.bridges.at(-1)?.sendToolResult).toHaveBeenCalled());
    const bridge = mocks.bridges.at(-1)!;
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![3]?.hostContext).toMatchObject({ "errance/page": true, "errance/formHidden": true });

    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/showForm": true } });
    expect(onShowForm).toHaveBeenCalledTimes(1);
    expect(mocks.setViewContext).not.toHaveBeenCalled();
    rerender(view(false));
    expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ "errance/formHidden": false });
  });

  it("gives a view on its page the height down to the bottom of the window, a view in the chat a maximum height", async () => {
    const { AppBridge } = await import("@modelcontextprotocol/ext-apps/app-bridge");
    vi.stubGlobal("innerHeight", 900);
    const bridge = await renderView(vi.fn(), { onShared: vi.fn() });
    // jsdom: the frame at the top of the page, the border and the margin of the page under it
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![3]?.hostContext?.containerDimensions).toEqual({ height: 874 });

    // from the top of the frame to the bottom of the window
    vi.spyOn(frame(), "getBoundingClientRect").mockReturnValue({ width: 640, height: 500, top: 190 } as DOMRect);
    vi.stubGlobal("innerHeight", 1000);
    window.dispatchEvent(new Event("resize"));
    expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ containerDimensions: { width: 640, height: 784 } });
    // a low window: a header and a map of 420 px at least
    vi.stubGlobal("innerHeight", 600);
    window.dispatchEvent(new Event("resize"));
    expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ containerDimensions: { width: 640, height: 520 } });

    cleanup();
    await renderView();
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![3]?.hostContext?.containerDimensions).toEqual({ maxHeight: 6000 });
  });

  it("takes a structured context of a view on its page only", async () => {
    const { AppBridge } = await import("@modelcontextprotocol/ext-apps/app-bridge");
    await renderView();
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![2].updateModelContext).toEqual({ text: {} });
    cleanup();
    await renderView(vi.fn(), { onShared: vi.fn() });
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![2].updateModelContext).toEqual({ text: {}, structuredContent: {} });
  });

  it("ignores the call shown by a view out of its page", async () => {
    const bridge = await renderView();
    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/shared": { tool: "departures", args: { stop: "Lyon" } } } });
    expect(mocks.setViewContext).not.toHaveBeenCalled();
  });

  it("keeps the train opened in a view of the chat in the history of the browser, whose Back is told to the view", async () => {
    const { AppBridge } = await import("@modelcontextprotocol/ext-apps/app-bridge");
    const bridge = await renderView();
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![3]?.hostContext).toMatchObject({ "errance/history": true });
    const length = window.history.length;

    // a view is not trusted
    for (const depth of ["1", -1, 1.5, 1000]) await bridge.onupdatemodelcontext!({ structuredContent: { "errance/back": depth } });
    expect(window.history.length).toBe(length);
    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/back": 1 } });
    expect(window.history.length).toBe(length + 1);
    window.history.back();
    await waitFor(() => expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ "errance/back": 0 }));
    expect(mocks.setViewContext).not.toHaveBeenCalled();
  });

  it("leaves the history to the page of a view", async () => {
    const { AppBridge } = await import("@modelcontextprotocol/ext-apps/app-bridge");
    const bridge = await renderView(vi.fn(), { onShared: vi.fn() });
    expect(vi.mocked(AppBridge).mock.calls.at(-1)![3]?.hostContext).not.toHaveProperty("errance/history");
    const pushState = vi.spyOn(window.history, "pushState");
    await bridge.onupdatemodelcontext!({ structuredContent: { "errance/back": 1 } });
    expect(pushState).not.toHaveBeenCalled();
    pushState.mockRestore();
  });

  it("switches to fullscreen on request of the view, and back with Close or Escape", async () => {
    const bridge = await renderView();
    act(() => void bridge.onsizechange!({ height: 300 }));

    let mode: unknown;
    await act(async () => {
      mode = await bridge.onrequestdisplaymode!({ mode: "fullscreen" });
    });
    expect(mode).toEqual({ mode: "fullscreen" });
    expect(document.body.style.overflow).toBe("hidden");
    expect(bridge.sendHostContextChange).toHaveBeenCalledWith({ displayMode: "fullscreen" });
    // fullscreen: the frame fills the window (CSS), the size of the content applies once back inline
    expect(frame().style.height).toBe("");
    act(() => void bridge.onsizechange!({ height: 900 }));
    expect(frame().style.height).toBe("");

    fireEvent.click(screen.getByText("Close"));
    expect(screen.queryByText("Close")).toBeNull();
    expect(frame().style.height).toBe("900px");
    expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ displayMode: "inline" });

    await act(async () => void (await bridge.onrequestdisplaymode!({ mode: "fullscreen" })));
    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.queryByText("Close")).toBeNull();
    expect(document.body.style.overflow).toBe("");
  });

  describe("embedded in another site", () => {
    const FULL_PAGE = "/v/departures?stop=Lyon";
    let fullscreenElement: Element | null = null;

    beforeEach(() => {
      fullscreenElement = null;
      Object.defineProperty(document, "fullscreenElement", { configurable: true, get: () => fullscreenElement });
      Object.defineProperty(document, "fullscreenEnabled", { configurable: true, value: true });
      document.exitFullscreen = vi.fn(() => {
        fullscreenElement = null;
        document.dispatchEvent(new Event("fullscreenchange"));
        return Promise.resolve();
      });
      HTMLElement.prototype.requestFullscreen = vi.fn(function (this: HTMLElement) {
        fullscreenElement = this;
        document.dispatchEvent(new Event("fullscreenchange"));
        return Promise.resolve();
      });
      vi.stubGlobal("open", vi.fn());
    });

    afterEach(() => {
      Reflect.deleteProperty(document, "fullscreenElement");
      Reflect.deleteProperty(document, "fullscreenEnabled");
    });

    it("fills the screen, not only its frame, and is back inline when the browser leaves it", async () => {
      const bridge = await renderView(vi.fn(), undefined, FULL_PAGE);

      let mode: unknown;
      await act(async () => {
        mode = await bridge.onrequestdisplaymode!({ mode: "fullscreen" });
      });
      expect(mode).toEqual({ mode: "fullscreen" });
      expect(fullscreenElement).toBe(frame().parentElement);

      // Escape of the browser
      act(() => {
        fullscreenElement = null;
        document.dispatchEvent(new Event("fullscreenchange"));
      });
      expect(screen.queryByText("Close")).toBeNull();
      expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ displayMode: "inline" });

      await act(async () => void (await bridge.onrequestdisplaymode!({ mode: "fullscreen" })));
      fireEvent.click(screen.getByText("Close"));
      expect(document.exitFullscreen).toHaveBeenCalled();
      expect(screen.queryByText("Close")).toBeNull();
    });

    it("opens its page in a tab when the site does not allow fullscreen", async () => {
      Object.defineProperty(document, "fullscreenEnabled", { configurable: true, value: false });
      const bridge = await renderView(vi.fn(), undefined, FULL_PAGE);

      let mode: unknown;
      await act(async () => {
        mode = await bridge.onrequestdisplaymode!({ mode: "fullscreen" });
      });
      expect(mode).toEqual({ mode: "inline" });
      expect(window.open).toHaveBeenCalledWith(FULL_PAGE, "_blank", "noopener,noreferrer");
      expect(screen.queryByText("Close")).toBeNull();
    });
  });

  it("sends the language chosen in the chat to the view", async () => {
    const bridge = await renderView();

    await act(() => chooseLanguage("de"));
    expect(bridge.sendHostContextChange).toHaveBeenCalledWith({ locale: "de" });
    await act(() => chooseLanguage(undefined));
    expect(bridge.sendHostContextChange).toHaveBeenLastCalledWith({ locale: "en-US" });
  });

  it("closes the bridge when removed", async () => {
    const bridge = await renderView();
    cleanup();
    expect(bridge.close).toHaveBeenCalled();
    expect(mocks.setViewContext).toHaveBeenCalledWith("call-1", null);
  });

  it("shows the form of its page when the view cannot be shown", async () => {
    mocks.toolView.mockRejectedValueOnce(new Error("server down"));
    const onShowForm = vi.fn();
    render(<McpAppView toolCallId="call-1" toolName="departures" args={{}} result={RESULT} onMessage={vi.fn()} page formHidden onShowForm={onShowForm} />);
    await waitFor(() => expect(onShowForm).toHaveBeenCalledOnce());
  });

  it("shows the errors", async () => {
    mocks.toolView.mockRejectedValue(new Error("server down"));
    render(<McpAppView toolCallId="call-1" toolName="departures" args={{}} result={RESULT} onMessage={vi.fn()} />);

    expect(await screen.findByText("View unavailable: server down")).toBeDefined();
  });
});
