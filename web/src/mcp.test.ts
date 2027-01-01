import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Tool } from "@modelcontextprotocol/client";

const client = vi.hoisted(() => ({
  connect: vi.fn(),
  listTools: vi.fn(),
  listResources: vi.fn(),
  getInstructions: vi.fn(),
  callTool: vi.fn(),
  readResource: vi.fn(),
}));

vi.mock("@modelcontextprotocol/client", () => ({
  Client: vi.fn(function () {
    return client;
  }),
  StreamableHTTPClientTransport: vi.fn(function (url: URL) {
    return { url };
  }),
}));

const tool = (name: string, meta?: Record<string, unknown>): Tool => ({ name, description: name, inputSchema: { type: "object" }, _meta: meta });

const TOOLS = [
  tool("departures", { ui: { resourceUri: "ui://motis/departures.html" } }),
  tool("explore_area", { "ui/resourceUri": "ui://motis/explorer.html" }),
  tool("app_only", { ui: { visibility: ["app"] } }),
  tool("search_places"),
];

beforeEach(() => {
  vi.resetModules();
  vi.stubGlobal("fetch", vi.fn(async () => Response.json({ mcpUrl: "https://mcp.example/mcp", sandboxUrl: "", hostOrigins: [] })));
  client.listTools.mockResolvedValue({ tools: TOOLS });
  client.listResources.mockResolvedValue({
    resources: [{ uri: "ui://motis/explorer.html", name: "explorer", _meta: { ui: { csp: { resourceDomains: ["https://tiles"] } } } }],
  });
  client.getInstructions.mockReturnValue("Use the tools.");
});

afterEach(() => {
  vi.resetAllMocks();
  vi.unstubAllGlobals();
});

describe("on a page telling its server", () => {
  const VIEW = { uri: "ui://motis/v1/app.html", url: "/v/app/v1.html" };
  const discover = { supportedVersions: ["2026-07-28"], capabilities: { tools: {} } };
  const csp = { resourceDomains: ["https://tiles"] };
  const page = {
    discover,
    tools: [tool("departures", { ui: { resourceUri: VIEW.uri } })],
    resources: [{ uri: VIEW.uri, name: "app", _meta: { ui: { csp } } }],
    view: VIEW,
  };
  const config = { mcpUrl: "https://mcp.example/mcp", sandboxUrl: "", hostOrigins: [] };
  const tell = (text: string) => vi.stubGlobal("document", { getElementById: (id: string) => (id === "mcp-server" ? { textContent: text } : null) });
  const serve = (view: () => Response) => vi.stubGlobal("fetch", vi.fn(async (url: string | URL) => (String(url) === VIEW.url ? view() : Response.json(config))));

  it("connects without asking the server anything, and reads the view by its URL", async () => {
    tell(JSON.stringify(page));
    serve(() => new Response("<html>view</html>", { headers: { "content-type": "text/plain; charset=utf-8" } }));
    const { connectMcp, toolView } = await import("./mcp");
    const server = await connectMcp();
    expect(client.connect).toHaveBeenCalledExactlyOnceWith(expect.anything(), { prior: { kind: "modern", discover } });
    expect(client.listTools).not.toHaveBeenCalled();
    expect(client.listResources).not.toHaveBeenCalled();
    expect([...server.tools.keys()]).toEqual(["departures"]);
    expect(await toolView(server, "departures")).toEqual({ html: "<html>view</html>", csp, permissions: undefined });
    expect(client.readResource).not.toHaveBeenCalled();
  });

  it.each([
    ["no longer there", () => new Response("", { status: 404 })],
    ["replaced by a page", () => new Response("<html>", { headers: { "content-type": "text/html" } })],
    ["unreachable", () => { throw new TypeError("Failed to fetch"); }],
  ])("reads the view from the server when its URL is %s", async (_, view) => {
    tell(JSON.stringify(page));
    serve(view);
    client.readResource.mockResolvedValue({ contents: [{ uri: VIEW.uri, mimeType: "text/html;profile=mcp-app", text: "<html>read</html>" }] });
    const { connectMcp, toolView } = await import("./mcp");
    expect(await toolView(await connectMcp(), "departures")).toEqual({ html: "<html>read</html>", csp, permissions: undefined });
  });

  it.each([
    ["is not readable", "{", 0],
    ["has another protocol", JSON.stringify(page), 1],
  ])("asks the server when what the page tells %s", async (_, text, refused) => {
    tell(text);
    if (refused) client.connect.mockRejectedValueOnce(new Error("no mutual protocol version"));
    const { connectMcp } = await import("./mcp");
    expect([...(await connectMcp()).tools.keys()]).toHaveLength(TOOLS.length);
    expect(client.listTools).toHaveBeenCalledOnce();
  });
});

describe("connectMcp", () => {
  it("connects once to the configured server", async () => {
    const { connectMcp } = await import("./mcp");

    const server = await connectMcp();

    expect(await connectMcp()).toBe(server);
    expect(client.connect).toHaveBeenCalledOnce();
    expect(client.connect.mock.calls[0][0].url.href).toBe("https://mcp.example/mcp");
    expect(server.instructions).toBe("Use the tools.");
    expect([...server.tools.keys()]).toEqual(["departures", "explore_area", "app_only", "search_places"]);
  });

  it("gives the name of the instance as the one of the client", async () => {
    const config = { mcpUrl: "https://mcp.example/mcp", sandboxUrl: "", hostOrigins: [], title: "Errance" };
    vi.stubGlobal("fetch", vi.fn(async () => Response.json(config)));
    const { Client } = await import("@modelcontextprotocol/client");
    const { connectMcp } = await import("./mcp");

    const server = await connectMcp();

    expect(server.implementation.name).toBe("Errance");
    expect(Client).toHaveBeenCalledWith(server.implementation);
  });

  it("retries after a failure", async () => {
    const { connectMcp } = await import("./mcp");
    client.connect.mockRejectedValueOnce(new Error("offline"));

    await expect(connectMcp()).rejects.toThrow("offline");
    await expect(connectMcp()).resolves.toBeDefined();
  });

  it("fails without configuration", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("", { status: 404 })));
    const { connectMcp } = await import("./mcp");

    await expect(connectMcp()).rejects.toThrow("config.json: HTTP 404");
  });
});

describe("tools", () => {
  it("offers the model the tools not reserved to the views", async () => {
    const { connectMcp, modelTools } = await import("./mcp");
    const tools = modelTools(await connectMcp());

    expect(tools.map((t) => t.function.name)).toEqual(["departures", "explore_area", "search_places"]);
    expect(tools[0]).toEqual({ type: "function", function: { name: "departures", description: "departures", parameters: { type: "object" } } });
  });

  it("gives the language of the interface to the tools, not the model", async () => {
    client.listTools.mockResolvedValue({
      tools: [
        { name: "plan_journey", inputSchema: { type: "object", properties: { from: { type: "string" }, language: { type: "string" } }, required: ["from", "language"] } },
        { name: "server_info", inputSchema: { type: "object" } },
      ],
    });
    const { connectMcp, modelTools, withLanguage } = await import("./mcp");
    const server = await connectMcp();

    expect(modelTools(server)[0].function.parameters).toEqual({ type: "object", properties: { from: { type: "string" } }, required: ["from"] });
    expect(withLanguage(server, "plan_journey", { from: "Lille", language: "en" }, "fr")).toEqual({ from: "Lille", language: "fr" });
    expect(withLanguage(server, "server_info", {}, "fr")).toEqual({});
  });

  it("calls the tools, errors included", async () => {
    const { callTool, connectMcp, resultText, STRICT_ARGUMENTS } = await import("./mcp");
    const server = await connectMcp();
    client.callTool.mockResolvedValueOnce({ content: [{ type: "text", text: "ok" }, { type: "image", data: "", mimeType: "image/png" }] });

    const result = await callTool(server, "departures", { stop: "Lyon" });

    expect(client.callTool).toHaveBeenCalledWith({ name: "departures", arguments: { stop: "Lyon" } }, { signal: undefined });
    const signal = new AbortController().signal;
    await callTool(server, "departures", {}, signal);
    expect(client.callTool).toHaveBeenLastCalledWith({ name: "departures", arguments: {} }, { signal });
    // the arguments checked by the server (the evaluation)
    await callTool(server, "departures", {}, undefined, STRICT_ARGUMENTS);
    expect(client.callTool).toHaveBeenLastCalledWith(
      { name: "departures", arguments: {}, _meta: { "org.litote.motis/strictArguments": true } },
      { signal: undefined },
    );
    expect(resultText(result)).toBe("ok\n[image]");

    // the tools named: the model calls one of them next
    expect(await callTool(server, "unknown", {})).toEqual({
      content: [{ type: "text", text: `Unknown tool: unknown. The tools: ${[...server.tools.keys()].join(", ")}.` }],
      isError: true,
    });

    client.callTool.mockRejectedValueOnce(new Error("timeout"));
    expect(await callTool(server, "departures", {})).toEqual({ content: [{ type: "text", text: "Tool call failed: timeout" }], isError: true });
  });
});

describe("toolView", () => {
  it("reads the view of a tool once, with the metadata of the content or of the listing", async () => {
    const { connectMcp, toolView } = await import("./mcp");
    const server = await connectMcp();
    client.readResource.mockImplementation(async ({ uri }: { uri: string }) => ({
      contents:
        uri === "ui://motis/departures.html"
          ? [{ uri, mimeType: "text/html;profile=mcp-app", text: "<html>departures</html>", _meta: { ui: { permissions: { geolocation: {} } } } }]
          : [{ uri, mimeType: "text/html;profile=mcp-app", blob: btoa("<html>explorer</html>") }],
    }));

    const departures = await toolView(server, "departures");
    expect(departures).toEqual({ html: "<html>departures</html>", csp: undefined, permissions: { geolocation: {} } });
    expect(await toolView(server, "departures")).toBe(departures);
    expect(client.readResource).toHaveBeenCalledOnce();

    expect(await toolView(server, "explore_area")).toEqual({ html: "<html>explorer</html>", csp: { resourceDomains: ["https://tiles"] }, permissions: undefined });
    expect(toolView(server, "search_places")).toBeUndefined();
  });

  it("rejects resources that are not views, and reads them again later", async () => {
    const { connectMcp, toolView } = await import("./mcp");
    const server = await connectMcp();
    client.readResource.mockResolvedValue({ contents: [{ uri: "ui://motis/departures.html", mimeType: "text/html", text: "" }] });

    await expect(toolView(server, "departures")).rejects.toThrow("Not an MCP App view: ui://motis/departures.html");
    await expect(toolView(server, "departures")).rejects.toThrow();
    expect(client.readResource).toHaveBeenCalledTimes(2);
  });
});

describe("toolUiResourceUri", () => {
  it("rejects URIs that are not ui://", async () => {
    const { toolUiResourceUri } = await import("./mcp-apps");
    expect(() => toolUiResourceUri(tool("x", { ui: { resourceUri: "https://evil" } }))).toThrow("Invalid UI resource URI");
  });
});

describe("retryingFetch", () => {
  const throttled = (headers?: Record<string, string>) => new Response("Rate Exceeded.", { status: 429, headers });

  it("sends again a request throttled by the Lambda, after a pause", async () => {
    const { retryingFetch } = await import("./mcp");
    const fetchImpl = vi.fn<typeof fetch>().mockResolvedValueOnce(throttled()).mockResolvedValueOnce(throttled()).mockResolvedValue(new Response("ok"));
    const sleep = vi.fn(async () => {});

    const response = await retryingFetch(fetchImpl, [10, 20, 30], sleep)("https://mcp.example/mcp", { method: "POST", body: "{}" });

    expect(await response.text()).toBe("ok");
    expect(fetchImpl).toHaveBeenCalledTimes(3);
    expect(fetchImpl.mock.calls[2]).toEqual(["https://mcp.example/mcp", { method: "POST", body: "{}" }]);
    expect(sleep.mock.calls).toEqual([[10], [20]]);
  });

  it("gives back the 429 after the last try", async () => {
    const { retryingFetch } = await import("./mcp");
    const fetchImpl = vi.fn<typeof fetch>(async () => throttled());

    const response = await retryingFetch(fetchImpl, [1, 1], async () => {})("https://mcp.example/mcp");

    expect(response.status).toBe(429);
    expect(fetchImpl).toHaveBeenCalledTimes(3);
  });

  it("waits the pause of a Retry-After, but not a long one", async () => {
    const { retryingFetch } = await import("./mcp");
    const sleep = vi.fn(async () => {});
    const short = vi.fn<typeof fetch>().mockResolvedValueOnce(throttled({ "retry-after": "2" })).mockResolvedValue(new Response("ok"));
    const long = vi.fn<typeof fetch>(async () => throttled({ "retry-after": "60" }));

    expect((await retryingFetch(short, [10], sleep)("https://mcp.example/mcp")).status).toBe(200);
    expect(sleep.mock.calls).toEqual([[2000]]);
    expect((await retryingFetch(long, [10], sleep)("https://mcp.example/mcp")).status).toBe(429);
    expect(long).toHaveBeenCalledOnce();
  });

  it("does not try again another error, nor a cancelled request", async () => {
    const { retryingFetch } = await import("./mcp");
    const failing = vi.fn<typeof fetch>(async () => new Response("", { status: 503 }));
    const controller = new AbortController();
    controller.abort();
    const cancelled = vi.fn<typeof fetch>(async () => throttled());

    expect((await retryingFetch(failing, [1])("https://mcp.example/mcp")).status).toBe(503);
    expect((await retryingFetch(cancelled, [1])("https://mcp.example/mcp", { signal: controller.signal })).status).toBe(429);
    expect(failing).toHaveBeenCalledOnce();
    expect(cancelled).toHaveBeenCalledOnce();
  });

  it("does not ask the notifications of the server, which has none", async () => {
    const { withoutNotifications } = await import("./mcp");
    const server = vi.fn<typeof fetch>(async () => new Response("{}"));
    const fetchImpl = withoutNotifications(server);

    expect((await fetchImpl("https://mcp.example/mcp", { method: "GET" })).status).toBe(405);
    expect(server).not.toHaveBeenCalled();
    expect((await fetchImpl("https://mcp.example/mcp", { method: "POST" })).status).toBe(200);
  });
});
