import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const CONFIG = { mcpUrl: "https://mcp.example/mcp", sandboxUrl: "https://sandbox.example/sandbox.html", hostOrigins: [] };

beforeEach(() => {
  vi.resetModules();
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

describe("DEFAULT_TITLE", () => {
  it("is the name of the instance given to the build, that of the HTML of index.html", async () => {
    vi.stubEnv("SITE_TITLE", " Errance ");
    expect((await import("./config")).DEFAULT_TITLE).toBe("Errance");
  });

  it("is MOTIS explorer without a name given to the build", async () => {
    vi.stubEnv("SITE_TITLE", "");
    expect((await import("./config")).DEFAULT_TITLE).toBe("MOTIS explorer");
  });
});

describe("loadConfig", () => {
  it("fetches the configuration once", async () => {
    const fetchMock = vi.fn(async () => Response.json(CONFIG));
    vi.stubGlobal("fetch", fetchMock);
    const { loadConfig } = await import("./config");

    expect(await loadConfig()).toEqual(CONFIG);
    expect(await loadConfig()).toEqual(CONFIG);
    expect(fetchMock).toHaveBeenCalledOnce();
  });

  it("fetches the configuration again after a failure", async () => {
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockRejectedValueOnce(new TypeError("Failed to fetch"))
      .mockResolvedValueOnce(new Response("", { status: 503 }))
      .mockResolvedValue(Response.json(CONFIG));
    vi.stubGlobal("fetch", fetchMock);
    const { loadConfig } = await import("./config");

    await expect(loadConfig()).rejects.toThrow("Failed to fetch");
    await expect(loadConfig()).rejects.toThrow("config.json: HTTP 503");
    expect(await loadConfig()).toEqual(CONFIG);
  });
});

describe("instanceTitle", () => {
  it("is the name of config.json", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => Response.json({ ...CONFIG, title: " Errance " })));
    expect(await (await import("./config")).instanceTitle()).toBe("Errance");
  });

  it("is the default one without a name in config.json, or without config.json", async () => {
    vi.stubEnv("SITE_TITLE", "");
    const fetchMock = vi.fn<typeof fetch>().mockRejectedValueOnce(new TypeError("Failed to fetch")).mockResolvedValue(Response.json(CONFIG));
    vi.stubGlobal("fetch", fetchMock);
    const { instanceTitle } = await import("./config");
    expect(await instanceTitle()).toBe("MOTIS explorer");
    expect(await instanceTitle()).toBe("MOTIS explorer");
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });
});

describe("botHandle", () => {
  it("is the address to mention of the profile of a Mastodon account", async () => {
    const { botHandle } = await import("./config");
    expect(botHandle("https://mastodon.social/@errance")).toBe("@errance@mastodon.social");
    expect(botHandle(" https://piaille.fr/@a.b_c/ ")).toBe("@a.b_c@piaille.fr");
  });

  it("is null for a URL that is not a profile", async () => {
    const { botHandle } = await import("./config");
    expect(botHandle("http://mastodon.social/@errance")).toBeNull();
    expect(botHandle("https://mastodon.social/about")).toBeNull();
    expect(botHandle("https://mastodon.social/@errance/123")).toBeNull();
  });
});
