// @vitest-environment jsdom
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { showLanguage } from "../i18n";

const mocks = vi.hoisted(() => ({ loadConfig: vi.fn() }));

vi.mock("../config", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../config")>()),
  loadConfig: mocks.loadConfig,
}));

const { BotInstall, INSTALL_PATH } = await import("./BotInstall");

const CONFIG = {
  title: "Errance",
  legalPages: true,
  bot: { accounts: ["https://mastodon.social/@errance"], requestsPerHour: 30, selfService: { maxBots: 50 } },
};

beforeEach(() => {
  mocks.loadConfig.mockResolvedValue(CONFIG);
  window.history.replaceState(null, "", "/v/bot-install");
});

afterEach(async () => {
  cleanup();
  await showLanguage("en");
});

describe("BotInstall", () => {
  it("posts the server of the account to the bot function, telling before what to prepare, in the language of the page", async () => {
    await showLanguage("fr");
    const { container } = render(<BotInstall />);

    expect(await screen.findByRole("heading", { level: 1, name: "Votre propre bot Errance" })).toBeDefined();
    const form = container.querySelector("form");
    expect(form?.getAttribute("method")).toBe("post");
    expect(form?.getAttribute("action")).toBe(INSTALL_PATH);
    const input = screen.getByLabelText("Serveur ou adresse du compte");
    expect(input.getAttribute("name")).toBe("server");
    expect(screen.getByRole("button", { name: "Autoriser sur mon serveur" })).toBeDefined();
    // the label of the checkbox as Mastodon writes it
    expect(screen.getAllByText("Ceci est un compte automatisé", { selector: "q" }).length).toBeGreaterThan(0);
    expect(screen.getByText("Applications autorisées", { selector: "q" })).toBeDefined();
    expect(screen.getByText("Au plus 50 bots", { exact: false })).toBeDefined();
    expect(screen.getByRole("link", { name: "politique de confidentialité" }).getAttribute("href")).toBe("/bot/privacy.html#install-fr");
    expect(screen.queryByRole("alert")).toBeNull();
    expect(screen.queryByRole("status")).toBeNull();
    await waitFor(() => expect(document.title).toBe("Votre propre bot — Errance"));
  });

  it("tells the account installed, with the way to ask it", async () => {
    window.history.replaceState(null, "", "/v/bot-install?installed=%40trains%40piaille.fr");
    render(<BotInstall />);

    const status = await screen.findByRole("status");
    expect(status.textContent).toContain("@trains@piaille.fr");
    expect(screen.getByRole("link", { name: "See how to ask it" }).getAttribute("href")).toBe("/v/bot?lang=en");
  });

  it("tells why the installation was refused, an unknown code as a failure", async () => {
    window.history.replaceState(null, "", "/v/bot-install?error=not-bot");
    render(<BotInstall />);

    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toContain("This is an automated account");
    cleanup();

    window.history.replaceState(null, "", "/v/bot-install?error=whatever");
    render(<BotInstall />);
    expect((await screen.findByRole("alert")).textContent).toContain("The installation failed");
  });

  it("shows the page of the bot when the instance does not open the installation", async () => {
    mocks.loadConfig.mockResolvedValue({ ...CONFIG, bot: { ...CONFIG.bot, selfService: undefined } });
    const { container } = render(<BotInstall />);

    await waitFor(() => expect(container.querySelector("form")).toBeNull());
    expect(await screen.findByRole("heading", { level: 1, name: "Errance on Mastodon" })).toBeDefined();
    expect(screen.queryByRole("link", { name: "install the bot on your account" })).toBeNull();
  });
});
