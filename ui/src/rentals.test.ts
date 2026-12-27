import { describe, expect, it } from "vitest";
import { $, FakeApp, fixture, flush, loadView } from "./test/host";
import type { RentalsResult } from "./shared/types";

const providers = () => [...document.querySelectorAll("#content label")].map((el) => el.textContent!.replace(/\s+/g, " ").trim());

describe("rentals view", () => {
  it("shows the providers of the area, with their stations and vehicles", async () => {
    const app = await loadView("rentals");
    await app.toolResult({}, fixture("rentals"));

    expect($("#title").textContent).toBe("Shared mobility · 48.8586,2.3470 (1.5 km)");
    expect($("#subtitle").textContent).toBe("2 providers · 2 stations or parking spots · 1 free-floating vehicle");
    expect(providers()).toEqual([
      "Lime Paris Proper bike · 1 free-floating vehicle · 5556 in its whole area",
      "Paris bike · 2 stations or parking spots · 30 at stations",
    ]);
  });

  it("refreshes the vehicles available, the providers hidden and the item selected kept", async () => {
    const app = await loadView("rentals");
    await app.toolResult({ place: "Châtelet", radiusKm: 1.5 }, fixture("rentals"));
    const checkbox = () => document.querySelector<HTMLInputElement>("input[data-provider='fr-gbfs-paris-1']")!;
    checkbox().checked = false;
    checkbox().dispatchEvent(new Event("change", { bubbles: true }));
    $("#nearby li[data-key='station:6245']").click();
    app.answer(fixture("rentals"));

    $("#refresh").click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "rentals", arguments: { language: "en", place: "Châtelet", radiusKm: 1.5 } });
    expect(checkbox().checked).toBe(false);
    expect($("#nearby li.selected").dataset.key).toBe("station:6245");
  });

  it("refreshes the area of the result when the arguments of the call are unknown", async () => {
    const app = await loadView("rentals");
    const data = fixture<RentalsResult>("rentals");
    await app.toolResult({}, data);
    app.answer(data);
    $("#refresh").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "rentals", arguments: { language: "en", ...data.bbox } });
  });

  it("hides and shows a provider", async () => {
    const app = await loadView("rentals");
    await app.toolResult({}, fixture("rentals"));
    const checkbox = () => document.querySelector<HTMLInputElement>("input[data-provider='fr-gbfs-paris-1']")!;

    checkbox().checked = false;
    checkbox().dispatchEvent(new Event("change", { bubbles: true }));
    expect(checkbox().checked).toBe(false);

    checkbox().checked = true;
    checkbox().dispatchEvent(new Event("change", { bubbles: true }));
    expect(checkbox().checked).toBe(true);
  });

  it("shares the area with the providers left shown", async () => {
    const app = await loadView("rentals", "https://errance.example.org");
    await app.toolResult({ place: "Châtelet", radiusKm: 1 }, fixture("rentals"));
    $("#share").click();
    expect(app.openLink).toHaveBeenLastCalledWith({ url: "https://errance.example.org/v/rentals?place=Ch%C3%A2telet&radiusKm=1&lang=en&share=1" });

    const checkbox = document.querySelector<HTMLInputElement>("input[data-provider='fr-gbfs-paris-1']")!;
    checkbox.checked = false;
    checkbox.dispatchEvent(new Event("change", { bubbles: true }));
    $("#share").click();
    expect(app.openLink).toHaveBeenLastCalledWith({
      url: "https://errance.example.org/v/rentals?place=Ch%C3%A2telet&radiusKm=1&providers=fr-velib-velos-et-bornes-disponibilite-temps-reel&lang=en&share=1",
    });

    // all of them shown again: the area as asked
    checkbox.checked = true;
    checkbox.dispatchEvent(new Event("change", { bubbles: true }));
    $("#share").click();
    expect(app.openLink).toHaveBeenLastCalledWith({ url: "https://errance.example.org/v/rentals?place=Ch%C3%A2telet&radiusKm=1&lang=en&share=1" });
  });

  it("asks its page without its form to show it again, the button hidden once the form is shown", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("rentals", "https://errance.example.org");
    await app.toolResult({ place: "Châtelet", radiusKm: 1 }, fixture("rentals"));
    expect($("#form").hidden).toBe(true);

    app.onhostcontextchanged?.({ "errance/formHidden": true });
    expect($("#form").hidden).toBe(false);
    expect($("#form").title).toBe("Show the form");
    $("#form").click();
    expect(app.updateModelContext).toHaveBeenLastCalledWith({ structuredContent: { "errance/showForm": true } });

    app.onhostcontextchanged?.({ "errance/formHidden": false });
    expect($("#form").hidden).toBe(true);
  });

  it("has no button of the form out of its page", async () => {
    const app = await loadView("rentals", "https://errance.example.org");
    app.onhostcontextchanged?.({ "errance/formHidden": true });
    expect($("#form").hidden).toBe(true);
  });

  it("tells its page the area shown, with the providers left shown, instead of a share button", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("rentals", "https://errance.example.org");
    await app.toolResult({ place: "Châtelet", radiusKm: 1 }, fixture("rentals"));
    await flush();
    expect($("#share").hidden).toBe(true);
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"]);
    expect(shared()).toEqual([{ tool: "rentals", args: { place: "Châtelet", radiusKm: 1 }, initial: true }]);

    const checkbox = document.querySelector<HTMLInputElement>("input[data-provider='fr-gbfs-paris-1']")!;
    checkbox.checked = false;
    checkbox.dispatchEvent(new Event("change", { bubbles: true }));
    expect(shared().at(-1)).toEqual({
      tool: "rentals",
      args: { place: "Châtelet", radiusKm: 1, providers: ["fr-velib-velos-et-bornes-disponibilite-temps-reel"] },
      initial: false,
    });

    // the same call is not sent again
    checkbox.dispatchEvent(new Event("change", { bubbles: true }));
    expect(shared()).toHaveLength(2);
  });

  it("keeps the call told to its page when every provider is hidden", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("rentals", "https://errance.example.org");
    await app.toolResult({ place: "Châtelet", radiusKm: 1 }, fixture("rentals"));
    await flush();
    for (const checkbox of document.querySelectorAll<HTMLInputElement>("input[data-provider]")) {
      checkbox.checked = false;
      checkbox.dispatchEvent(new Event("change", { bubbles: true }));
    }
    const shared = app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { args: Record<string, unknown> });
    expect(shared.at(-1)?.args).toEqual({ place: "Châtelet", radiusKm: 1, providers: ["fr-velib-velos-et-bornes-disponibilite-temps-reel"] });
  });

  it("does not tell the host what it shows out of its page", async () => {
    const app = await loadView("rentals", "https://errance.example.org");
    await app.toolResult({ place: "Châtelet", radiusKm: 1 }, fixture("rentals"));
    await flush();
    expect(app.updateModelContext).not.toHaveBeenCalled();
  });

  it("keeps the providers and the selected item when a provider is hidden", async () => {
    const app = await loadView("rentals");
    await app.toolResult({}, fixture("rentals"));
    const checkbox = document.querySelector<HTMLInputElement>("input[data-provider='fr-gbfs-paris-1']")!;
    $("#nearby li[data-key='station:6245']").click();

    checkbox.checked = false;
    checkbox.dispatchEvent(new Event("change", { bubbles: true }));

    expect(checkbox.isConnected).toBe(true);
    expect([...document.querySelectorAll<HTMLElement>("#nearby li")].map((li) => li.dataset.key)).toEqual([
      "station:82328045",
      "station:6245",
    ]);
    expect($("#nearby li.selected").dataset.key).toBe("station:6245");

    document.querySelector<HTMLInputElement>("input[data-provider='fr-velib-velos-et-bornes-disponibilite-temps-reel']")!.click();
    expect(document.querySelector("#nearby li.selected")).toBeNull();
  });

  it("tells when the closest only are shown, or when there is no provider", async () => {
    const app = await loadView("rentals");
    const data = fixture<RentalsResult>("rentals");
    await app.toolResult({}, { ...data, totalStations: 40 });
    expect($("#subtitle").textContent).toMatch(/ \(closest shown\)$/);

    await app.toolResult({}, { ...data, providers: [], stations: [], vehicles: [], totalStations: 0, totalVehicles: 0 });
    expect($("#content").textContent).toContain("No shared mobility provider in this area.");
  });

  it("follows the theme of the host", async () => {
    const app = await loadView("rentals");
    app.onhostcontextchanged?.({ theme: "light" });
    expect($(".map").classList.contains("dark-tiles")).toBe(false);
    app.onhostcontextchanged?.({ theme: "dark" });
    expect($(".map").classList.contains("dark-tiles")).toBe(true);
  });

  it("lists the stations and vehicles, closest or available first, and shows the one clicked", async () => {
    const app = await loadView("rentals");
    const data = fixture<RentalsResult>("rentals");
    data.vehicles[0].available = false;
    await app.toolResult({}, data);
    const nearby = () => [...document.querySelectorAll("#nearby li")].map((li) => li.textContent!.replace(/\s+/g, " ").trim());

    expect(nearby()).toEqual([
      "Victoria - Place du ChateletParis · 17 vehicles 68 m",
      "Lime Paris Proper · bikeelectric assist · unavailable 1 km",
      "Ventadour - OpéraParis · 13 vehicles 1.3 km",
    ]);

    $("button[data-sort=availability]").click();
    expect(nearby()[2]).toMatch(/^Lime Paris Proper/);
    expect($("button[data-sort=availability]").getAttribute("aria-pressed")).toBe("true");

    $("#nearby li[data-key='station:6245']").click();
    expect($("#nearby li.selected").dataset.key).toBe("station:6245");
    expect(document.querySelector(".leaflet-popup")?.textContent).toContain("Ventadour - Opéra");

    $("#nearby li[data-key='station:82328045']").dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true }));
    expect($("#nearby li.selected").dataset.key).toBe("station:82328045");
  });

  it("names a station by its provider when its name is an internal id, and finds its address on click", async () => {
    const app = await loadView("rentals");
    const data = fixture<RentalsResult>("rentals");
    data.stations[1] = { ...data.stations[1], name: "id_47388", unnamed: true };
    await app.toolResult({}, data);

    expect($("#nearby li[data-key='station:6245'] strong").textContent).toBe("Paris parking spot");
    app.answer({
      kind: "search",
      query: "48.866810653323,2.3343884482519",
      matches: [
        { id: "node/1", name: "Café", type: "PLACE", lat: 48.8668, lon: 2.3344 },
        { id: "", name: "2 Rue Ventadour", type: "ADDRESS", lat: 48.8668, lon: 2.3344 },
      ],
    });
    $("#nearby li[data-key='station:6245']").click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "search_places", arguments: { text: "48.866810653323,2.3343884482519", limit: 10 } });
    const popup = document.querySelector(".leaflet-popup")!.textContent!;
    expect(popup).toContain("Paris parking spot");
    expect(popup).toContain("2 Rue Ventadour");
    expect(popup).toContain("1.3 km from the center");
    expect(popup).not.toContain("id_47388");

    // once per station
    $("#nearby li[data-key='station:82328045']").click();
    $("#nearby li[data-key='station:6245']").click();
    expect(app.callServerTool).toHaveBeenCalledTimes(1);
  });

  it("names the provider of a vehicle in its details", async () => {
    const app = await loadView("rentals");
    await app.toolResult({}, fixture("rentals"));

    $("#nearby li[data-key='vehicle:014105ba-9390-479f-bc55-aa3c30c705fc']").click();
    expect(document.querySelector(".leaflet-popup")!.textContent).toBe("Lime Paris Properbike, electric assist");
  });

  it("fills the height of the window on its page, not in the chat", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("rentals");
    app.onhostcontextchanged?.({ containerDimensions: { width: 640, height: 868 } });
    const root = document.documentElement;
    expect(root.dataset.fillPage).toBe("true");
    expect(root.style.getPropertyValue("--page-height")).toBe("868px");

    // a maximum height only: the height of the content
    app.onhostcontextchanged?.({ containerDimensions: { width: 640, maxHeight: 6000 } });
    expect(root.dataset.fillPage).toBeUndefined();
    expect(root.style.getPropertyValue("--page-height")).toBe("");

    const chat = await loadView("rentals");
    chat.onhostcontextchanged?.({ containerDimensions: { width: 640, height: 868 } });
    expect(root.dataset.fillPage).toBeUndefined();
  });
});
