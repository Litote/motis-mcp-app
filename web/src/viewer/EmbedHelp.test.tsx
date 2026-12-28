// @vitest-environment jsdom
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { showLanguage } from "../i18n";

const mocks = vi.hoisted(() => ({ loadConfig: vi.fn() }));

vi.mock("../config", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../config")>()),
  loadConfig: mocks.loadConfig,
}));

const { EmbedHelp } = await import("./EmbedHelp");

beforeEach(() => {
  mocks.loadConfig.mockResolvedValue({ title: "Errance" });
  window.history.replaceState(null, "", "/v/embed");
});

afterEach(async () => {
  cleanup();
  await showLanguage("en");
});

describe("EmbedHelp", () => {
  it("tells how to embed the views, with the address of this server, in the language of the page", async () => {
    await showLanguage("fr");
    const { container } = render(<EmbedHelp />);

    expect(await screen.findByRole("heading", { level: 1, name: "Intégrer Errance dans votre site" })).toBeDefined();
    const blocks = [...container.querySelectorAll("pre")].map((pre) => pre.textContent ?? "");
    const origin = window.location.origin;
    expect(blocks[0]).toBe(`${origin}/v/departures?stop=Lyon%20Part-Dieu\n${origin}/v/journey?from=Lyon%20Part-Dieu&to=Grenoble`);
    expect(blocks[1]).toContain(`src="${origin}/v/departures?stop=Lyon%20Part-Dieu&embed=1&lang=fr"`);
    expect(blocks[1]).toContain('title="Départs de Lyon Part-Dieu"');
    expect(blocks[2]).toContain(`event.origin !== "${origin}" || event.data?.type !== "errance:resize"`);
    expect(screen.getByText(`frame-src ${origin}`).tagName).toBe("CODE");
    expect(screen.getAllByRole("button", { name: "Copier" })).toHaveLength(3);
    await waitFor(() => expect(document.title).toBe("Intégration — Errance"));
  });

  it("links the privacy policy of the widgets, on an instance with legal pages only", async () => {
    mocks.loadConfig.mockResolvedValue({ title: "Errance", legalPages: true });
    await showLanguage("fr");
    render(<EmbedHelp />);
    expect((await screen.findByRole("link", { name: "Confidentialité" })).getAttribute("href")).toBe("/privacy.html#fr");
    cleanup();
    mocks.loadConfig.mockResolvedValue({ title: "Errance" });
    render(<EmbedHelp />);
    await waitFor(() => expect(document.title).toBe("Intégration — Errance"));
    expect(screen.queryByRole("link", { name: "Confidentialité" })).toBeNull();
  });

  it("lists the views with their arguments, a note after the argument it is about", async () => {
    render(<EmbedHelp />);

    const rows = await screen.findAllByRole("row");
    const departures = rows.find((row) => row.textContent?.startsWith("departures"));
    expect(departures?.textContent).toBe("departuresNext departures or arrivals of a stopstop (or stopId), time, arriveBy, count, modes, station, lines, via");
    const trip = rows.find((row) => row.textContent?.startsWith("trip"));
    expect(trip?.textContent).toBe("tripAll the stops of a triptripId (given by a departure or a journey)");
    expect(screen.getByText("The simplest way is", { exact: false }).querySelector("strong")?.textContent).toBe("Share");
  });
});
