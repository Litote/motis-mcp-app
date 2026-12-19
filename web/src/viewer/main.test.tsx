// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({ render: vi.fn(), showLanguage: vi.fn(), loadLanguage: vi.fn(), showTheme: vi.fn() }));

vi.mock("react-dom/client", () => ({ createRoot: () => ({ render: mocks.render }) }));
vi.mock("../i18n", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../i18n")>()),
  showLanguage: mocks.showLanguage,
  loadLanguage: mocks.loadLanguage,
}));
vi.mock("../theme", async (importOriginal) => ({ ...(await importOriginal<typeof import("../theme")>()), showTheme: mocks.showTheme }));
vi.mock("./Viewer", () => ({ EMBED_HELP: "embed", BOT_HELP: "bot", BOT_INSTALL: "bot-install", Viewer: () => "viewer" }));
vi.mock("./EmbedHelp", () => ({ EmbedHelp: () => "embed help" }));
vi.mock("./BotHelp", () => ({ BotHelp: () => "bot help" }));
vi.mock("./BotInstall", () => ({ BotInstall: () => "bot install" }));

/** The page rendered, within the fallback of a rendering failing. */
function page(): { type: () => string } {
  const boundary = mocks.render.mock.calls[0][0] as { type: { name: string }; props: { page: string; children: { type: () => string } } };
  // by its name: the modules are loaded again for each page (vi.resetModules)
  expect(boundary.type.name).toBe("CrashBoundary");
  expect(boundary.props.page).toBe("viewer");
  return boundary.props.children;
}

async function start(url: string) {
  vi.resetModules();
  document.body.innerHTML = '<div id="root"></div>';
  window.history.replaceState(null, "", url);
  await import("./main");
}

afterEach(() => {
  vi.clearAllMocks();
  document.head.querySelectorAll("style").forEach((style) => style.remove());
});

describe("viewer entry", () => {
  it("shows the page in the theme and the language of its URL, with the styles inlined", async () => {
    mocks.showLanguage.mockResolvedValue(true);
    await start("/v/departures?stop=Lyon&theme=dark&lang=fr");

    expect(mocks.showTheme).toHaveBeenCalledWith("dark");
    expect(mocks.showLanguage).toHaveBeenCalledWith("fr");
    expect(mocks.loadLanguage).not.toHaveBeenCalled();
    expect(document.head.querySelectorAll("style")).toHaveLength(1);
    expect(mocks.render).toHaveBeenCalledOnce();
  });

  it("shows the page in the language of the browser when the one of the URL is not translated", async () => {
    mocks.showLanguage.mockResolvedValue(false);
    await start("/v/departures?lang=xx&theme=blue");

    expect(mocks.showTheme).not.toHaveBeenCalled();
    expect(mocks.loadLanguage).toHaveBeenCalledOnce();
  });

  it("shows the page telling how to embed the views at /v/embed", async () => {
    mocks.showLanguage.mockResolvedValue(true);
    await start("/v/embed?lang=fr");

    expect(page().type()).toBe("embed help");
  });

  it("shows the page telling how to ask the Mastodon bot at /v/bot", async () => {
    mocks.showLanguage.mockResolvedValue(true);
    await start("/v/bot?lang=fr");

    expect(page().type()).toBe("bot help");
  });

  it("shows the page installing the Mastodon bot on one's own account at /v/bot-install", async () => {
    mocks.showLanguage.mockResolvedValue(true);
    await start("/v/bot-install?error=denied");

    expect(page().type()).toBe("bot install");
  });
});
