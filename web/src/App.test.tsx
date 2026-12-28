// @vitest-environment jsdom
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({ completeLogin: vi.fn(), startLogin: vi.fn(), loadConfig: vi.fn(), browserModelSupport: "no-webgpu" }));

vi.mock("./openrouter", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./openrouter")>()),
  completeLogin: mocks.completeLogin,
  startLogin: mocks.startLogin,
}));
vi.mock("./config", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./config")>()),
  loadConfig: mocks.loadConfig,
}));
// WebGPU (shader-f16) or not, as the test says
vi.mock("./browserModel", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./browserModel")>()),
  useBrowserModelSupport: () => mocks.browserModelSupport,
}));
vi.mock("./Chat", () => ({
  default: ({ apiKey, title, loginError }: { apiKey: string | null; title: string; loginError: string | null }) => (
    <p>{loginError ?? `chat with ${apiKey} in ${title}`}</p>
  ),
}));

const { App } = await import("./App");
const { chooseLanguage } = await import("./i18n");

const KEY = "sk-or-v1-0123abcd";

// no config.json by default (as in a test without a server): the defaults apply
beforeEach(() => {
  mocks.loadConfig.mockRejectedValue(new Error("config.json: HTTP 404"));
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  mocks.browserModelSupport = "no-webgpu";
  sessionStorage.clear();
});

describe("App", () => {
  it("asks for a key, then keeps a pasted one", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    fireEvent.click(screen.getByText("Log in with OpenRouter"));
    expect(mocks.startLogin).toHaveBeenCalled();

    const input = screen.getByPlaceholderText(/paste an OpenRouter key/);
    fireEvent.submit(input.closest("form")!);
    expect(sessionStorage.getItem("openrouter-key")).toBeNull();

    fireEvent.change(input, { target: { value: "not a key" } });
    fireEvent.submit(input.closest("form")!);
    expect(await screen.findByText("Not an OpenRouter key (sk-or-…).")).toBeDefined();

    fireEvent.change(input, { target: { value: KEY } });
    fireEvent.submit(input.closest("form")!);
    expect(sessionStorage.getItem("openrouter-key")).toBe(KEY);
  });

  it("opens the chat once back from the OpenRouter login", async () => {
    mocks.completeLogin.mockImplementation(async () => {
      sessionStorage.setItem("openrouter-key", KEY);
      return true;
    });
    render(<App />);

    expect(await screen.findByText(`chat with ${KEY} in MOTIS explorer`)).toBeDefined();
  });

  it("names the instance and links its legal pages from its configuration", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    mocks.loadConfig.mockResolvedValue({ title: "Errance", legalPages: true });
    render(<App />);

    expect(await screen.findByRole("heading", { name: "Errance" })).toBeDefined();
    // the title of the page is set by an effect, after the render of the heading
    await waitFor(() => expect(document.title).toBe("Errance"));
    // the policy of the chat next to its login, that of the site at the bottom
    expect(screen.getAllByText("Privacy").map((link) => link.getAttribute("href"))).toEqual(["/chat/privacy.html#en", "/privacy.html#en"]);
    expect(screen.getByText("Terms of use").getAttribute("href")).toBe("/terms.html");
  });

  it("tells the Mastodon bot of the instance, linking the page telling how to ask it", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    mocks.loadConfig.mockResolvedValue({ title: "Errance", bot: { accounts: ["https://mastodon.social/@errance"] } });
    render(<App />);

    expect(await screen.findByRole("heading", { name: "On Mastodon" })).toBeDefined();
    expect(screen.getByRole("link", { name: "@errance@mastodon.social" }).getAttribute("href")).toBe("https://mastodon.social/@errance");
    // isolated by <bdi>, not by invisible characters (FSI…PDI), which would be copied with the address
    expect(document.body.textContent).not.toMatch(/[\u2068\u2069]/);
    expect(screen.getByRole("link", { name: "How to ask it" }).getAttribute("href")).toBe("/v/bot?lang=en");
  });

  it("has a default name and no legal pages without configuration", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    mocks.loadConfig.mockRejectedValue(new Error("config.json: HTTP 404"));
    render(<App />);

    await waitFor(() => expect(mocks.loadConfig).toHaveBeenCalled());
    expect(screen.getByRole("heading", { name: "MOTIS explorer" })).toBeDefined();
    expect(screen.queryByText("Privacy")).toBeNull();
    expect(screen.getByText("Source code (AGPL, Litote)")).toBeDefined();
    expect(screen.getByText("Embed in your site").getAttribute("href")).toBe("/v/embed");
  });

  it("credits Transitous and OpenStreetMap on the home page", () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    expect(screen.getByText("Transitous and its sources").getAttribute("href")).toBe("https://transitous.org/sources/");
    expect(screen.getByText("© OpenStreetMap contributors").getAttribute("href")).toBe(
      "https://www.openstreetmap.org/copyright",
    );
    expect(screen.getByRole("img").getAttribute("src")).toBe("/home-journey.png");
  });

  it("has a main landmark, for the screen readers", () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    expect(screen.getByRole("main").textContent).toContain("Transitous");
  });

  it("opens the views first, without an account: an example each, then their forms", () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    const headings = screen.getAllByRole("heading", { level: 2 }).map((h) => h.textContent);
    expect(headings).toEqual(["Look it up directly", "Ask a bot"]);
    // vitest runs as the dev server: the links of its viewer
    expect(screen.getByRole("link", { name: "Departures" }).getAttribute("href")).toBe(`${window.location.origin}/viewer.html?view=departures&lang=en`);
    // the examples first, then in the folded cards of the views
    const journeys = screen.getAllByText("London Kings Cross → Edinburgh");
    expect(journeys).toHaveLength(2);
    expect(journeys[0].getAttribute("href")).toBe(
      `${window.location.origin}/viewer.html?view=journey&from=London+Kings+Cross&to=Edinburgh&form=1&lang=en`,
    );
    expect(journeys[1].getAttribute("href")).not.toContain("form=");
    expect(screen.getAllByText("London Waterloo, 30 min")[0].getAttribute("href")).toContain("maxTravelTimeMinutes=30");
  });

  it("gives examples in a country of the language of the page, none for a view without data there", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    await act(() => chooseLanguage("de"));
    expect(screen.getByText("Beispiele:")).toBeDefined();
    expect(screen.getAllByText("Berlin Hbf → München Hbf")).toHaveLength(2);
    await act(() => chooseLanguage("ar"));
    // only departures and journeys in Morocco
    expect(document.querySelectorAll(".home-quick li")).toHaveLength(2);
    expect(screen.getAllByText("مثال:")).toHaveLength(2);
    await act(() => chooseLanguage(undefined));
  });

  it("shows the English screenshot only in English", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);
    expect(screen.queryByRole("img")).not.toBeNull();

    await act(() => chooseLanguage("fr"));
    expect(screen.queryByRole("img")).toBeNull();
    await act(() => chooseLanguage(undefined));
  });

  it("folds the views and the login of the assistant", () => {
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    const folded = [...document.querySelectorAll("details")];
    expect(folded.map((d) => d.querySelector("summary")?.textContent)).toEqual(["All the views", "How it works"]);
    expect(folded.every((d) => !d.open)).toBe(true);
    expect(screen.getByText("Log in with OpenRouter").closest("details")).toBe(folded[1]);
  });

  it("offers the model in the browser first where it runs, the model of OpenRouter folded", async () => {
    mocks.browserModelSupport = "supported";
    mocks.completeLogin.mockResolvedValue(false);
    render(<App />);

    const local = await screen.findByRole("button", { name: "Use a local bot" });
    expect(local.closest("details")).toBeNull();
    expect(screen.getByText(/“Add OpenRouter as a backup” connects a free OpenRouter account/)).toBeDefined();
    expect(screen.getByText("Log in with OpenRouter").closest("details")?.querySelector("summary")?.textContent).toBe(
      "Use a remote model instead (OpenRouter)",
    );
    fireEvent.click(local);
    expect(await screen.findByText(/^chat with/)).toBeDefined();
    expect(localStorage.getItem("motis.browserOnly")).toBe("1");
    localStorage.clear();
  });

  it("tells why the local bot is not offered", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    const { unmount } = render(<App />);
    expect(screen.queryByRole("button", { name: "Use a local bot" })).toBeNull();
    expect(screen.getByText(/but not in this browser/)).toBeDefined();
    unmount();
    mocks.browserModelSupport = "unsuitable-gpu";
    render(<App />);
    expect(screen.getByText(/but not on this device/)).toBeDefined();
  });

  it("shows the login errors, unfolded", async () => {
    mocks.completeLogin.mockRejectedValue(new Error("Login expired: please try again."));
    render(<App />);

    const error = await screen.findByText("Login expired: please try again.");
    expect(error.closest("details")?.open).toBe(true);
  });

  it("gives the login errors to the chat of the model in the browser", async () => {
    localStorage.setItem("motis.browserOnly", "1");
    mocks.completeLogin.mockRejectedValue(new Error("Login expired: please try again."));
    render(<App />);
    expect(await screen.findByText("Login expired: please try again.")).toBeDefined();
    localStorage.removeItem("motis.browserOnly");
  });

  it("opens the chat with a stored key", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    sessionStorage.setItem("openrouter-key", KEY);
    render(<App />);

    expect(await screen.findByText(`chat with ${KEY} in MOTIS explorer`)).toBeDefined();
  });

  it("names the instance of its configuration in the chat", async () => {
    mocks.completeLogin.mockResolvedValue(false);
    mocks.loadConfig.mockResolvedValue({ title: "Errance" });
    sessionStorage.setItem("openrouter-key", KEY);
    render(<App />);

    expect(await screen.findByText(`chat with ${KEY} in Errance`)).toBeDefined();
  });
});
