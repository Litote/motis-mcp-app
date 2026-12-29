// @vitest-environment jsdom
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { showLanguage } from "../i18n";

const mocks = vi.hoisted(() => ({ loadConfig: vi.fn() }));

vi.mock("../config", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../config")>()),
  loadConfig: mocks.loadConfig,
}));

const { BotHelp } = await import("./BotHelp");

const CONFIG = {
  title: "Errance",
  legalPages: true,
  bot: { accounts: ["https://mastodon.social/@errance"], requestsPerHour: 30, repliesKeptDays: 7 },
};

beforeEach(() => {
  mocks.loadConfig.mockResolvedValue(CONFIG);
  window.history.replaceState(null, "", "/v/bot");
});

afterEach(async () => {
  cleanup();
  await showLanguage("en");
});

describe("BotHelp", () => {
  it("tells how to ask the bot of the instance, mentioned in the examples, in the language of the page", async () => {
    await showLanguage("fr");
    const { container } = render(<BotHelp />);

    expect(await screen.findByRole("heading", { level: 1, name: "Errance sur Mastodon" })).toBeDefined();
    expect(screen.getByRole("link", { name: "@errance@mastodon.social" }).getAttribute("href")).toBe("https://mastodon.social/@errance");
    const blocks = [...container.querySelectorAll("pre")].map((pre) => pre.textContent ?? "");
    expect(blocks[0]).toBe("@errance@mastodon.social Paris\nAvignon\ndemain 8h");
    // a message of its own before the mention
    expect(blocks[1]).toBe("En route vers le Sud ! @errance@mastodon.social Paris Gare de Lyon.Avignon");
    expect(blocks[2]).toBe(
      "@errance@mastodon.social départs Montparnasse ligne 4 vers Gare du Nord\n@errance@mastodon.social de Lille à Paris demain 8h",
    );
    expect(screen.getByText("30 réponses par heure", { exact: false })).toBeDefined();
    expect(screen.getByText("Ses réponses sont supprimées au bout de 7 jours.", { exact: false })).toBeDefined();
    expect(screen.getByRole("link", { name: "politique de confidentialité" }).getAttribute("href")).toBe("/bot/privacy.html#fr");
    await waitFor(() => expect(document.title).toBe("Bot Mastodon — Errance"));
  });

  it("lists the requests on one line with what they answer, the words of the language in them", async () => {
    render(<BotHelp />);

    await screen.findByRole("link", { name: "@errance@mastodon.social" });
    const rows = screen.getAllByRole("row").map((row) => [...row.querySelectorAll("td")].map((cell) => cell.textContent));
    expect(rows).toContainEqual(["Paris Gare de Lyon.Avignon;tomorrow 8am", "The journeys from that time"]);
    expect(rows).toContainEqual(["Montparnasse,D 4>Gare du Nord", "The departures of line 4 towards Gare du Nord"]);
    expect(rows).toContainEqual(["/image", "From now on, all your replies with an image"]);
    expect(rows).toContainEqual(["Avignon TGV,DI", "The reply with its image"]);
    expect(rows).toContainEqual(["Paris.Avignon;<6pm", "The journeys arriving before that time"]);
    // the reply with its image once, after the images for all the replies and back to text
    const requests = rows.map((row) => row[0]);
    expect(requests.indexOf("Avignon TGV,DI")).toBe(requests.indexOf("/text") + 1);
  });

  it("shows a text whose words between two codes repeat, without the error of a duplicate key", async () => {
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    await showLanguage("ar");
    render(<BotHelp />);

    await screen.findByRole("link", { name: "@errance@mastodon.social" });
    expect(screen.getByText(",T", { selector: "li code" }).parentElement?.textContent).toContain(" و");
    expect(error).not.toHaveBeenCalled();
    error.mockRestore();
  });

  it("mentions a placeholder and leaves out the count and the policy without configuration", async () => {
    mocks.loadConfig.mockRejectedValue(new Error("config.json: HTTP 404"));
    const { container } = render(<BotHelp />);

    await waitFor(() => expect(mocks.loadConfig).toHaveBeenCalled());
    expect(container.querySelector("pre")?.textContent).toBe("@bot Paris\nAvignon\ntomorrow 8am");
    expect(screen.getByText("A limited number of replies an hour", { exact: false })).toBeDefined();
    expect(screen.queryByRole("link", { name: "privacy policy" })).toBeNull();
    expect(screen.queryByText("Its replies are deleted", { exact: false })).toBeNull();
  });

  it("links to the installation of the bot on one's own account when the instance opens it", async () => {
    mocks.loadConfig.mockResolvedValue({ ...CONFIG, bot: { ...CONFIG.bot, selfService: { maxBots: 50 } } });
    render(<BotHelp />);

    const link = await screen.findByRole("link", { name: "install the bot on your account" });
    expect(link.getAttribute("href")).toBe("/v/bot-install?lang=en");
  });

  it("leaves out the installation when the instance does not open it", async () => {
    render(<BotHelp />);

    await screen.findByRole("link", { name: "@errance@mastodon.social" });
    expect(screen.queryByRole("link", { name: "install the bot on your account" })).toBeNull();
  });

  it("tells how to ask for alerts when the instance opens them, the commands in the language of the page", async () => {
    mocks.loadConfig.mockResolvedValue({ ...CONFIG, bot: { ...CONFIG.bot, alerts: true } });
    await showLanguage("fr");
    const { container } = render(<BotHelp />);

    expect(await screen.findByRole("heading", { level: 2, name: "Alertes" })).toBeDefined();
    const blocks = [...container.querySelectorAll("pre")].map((pre) => pre.textContent ?? "");
    expect(blocks).toContain("@errance@mastodon.social /suivre 8414 Bordeaux");
    expect(blocks).toContain("@errance@mastodon.social /alerte 8h Montparnasse,D 4\n@errance@mastodon.social /alerte 8h 7/7 Paris.Avignon");
    expect(screen.getByText("garde votre adresse Mastodon", { exact: false })).toBeDefined();
  });

  it("leaves out the alerts when the instance does not open them", async () => {
    render(<BotHelp />);

    await screen.findByRole("link", { name: "@errance@mastodon.social" });
    expect(screen.queryByRole("heading", { level: 2, name: "Alerts" })).toBeNull();
    expect(screen.queryByText("/follow", { exact: false })).toBeNull();
  });
});
