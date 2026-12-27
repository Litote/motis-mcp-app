import { describe, expect, it, vi } from "vitest";
import { $, fixture, flush, loadView } from "./test/host";
import type { AreaResult, DeparturesResult } from "./shared/types";

const texts = (selector: string) => [...document.querySelectorAll(selector)].map((el) => el.textContent!.trim());

describe("explorer view", () => {
  it("shows the stops and routes of an area", async () => {
    const app = await loadView("explorer");
    await app.toolResult({ place: "45.7605,4.8597" }, fixture("area"));

    expect($("#title").textContent).toBe("45.7605,4.8597 (0.5 km)");
    expect($("#subtitle").textContent).toBe("12 stops · 4 routes");
    // routes as chips, in the order of the server
    expect(texts("#chips [data-route]")).toEqual(["AVE INT", "A", "125", "High-speed"]);
    expect([...document.querySelectorAll<HTMLElement>("#chips [data-route]")].map((el) => el.dataset.route)).toEqual([
      "803145",
      "942270",
      "940073",
      "915397",
    ]);
    expect(texts("#legend span")).toEqual(["High-speed", "Metro", "Bus"]);
    expect($("#back").hidden).toBe(true);
  });

  it("explains the partial areas", async () => {
    const app = await loadView("explorer");
    const area = fixture<AreaResult>("area");
    await app.toolResult({}, { ...area, stops: area.stops.slice(0, 2), zoomFiltered: true });

    expect($("#subtitle").textContent).toBe("12 stops · 4 routes (2 stops shown) · minor routes hidden, zoom in");
  });

  it("opens a route from its chip, and goes back to the area", async () => {
    const app = await loadView("explorer");
    await app.toolResult({}, fixture("area"));
    app.answer(fixture("route"));

    $("#chips [data-route='940073']").click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "route_details", arguments: { language: "en", routeIdx: 940073 } });
    expect($("#title").textContent).toBe("Tram T4");
    expect($("#chips").innerHTML).toBe("");
    expect($("#back").hidden).toBe(false);

    $("#back").click();
    expect($("#title").textContent).toBe("45.7605,4.8597 (0.5 km)");
    expect($("#back").hidden).toBe(true);
  });

  it("reports a failed route", async () => {
    const app = await loadView("explorer");
    await app.toolResult({}, fixture("area"));
    app.answer(new Error("MOTIS error: unknown route"));

    $("#chips [data-route='940073']").click();
    await flush();

    expect($("#status").textContent).toBe("The request failed (MOTIS error: unknown route)");
    expect($("#title").textContent).toBe("45.7605,4.8597 (0.5 km)");
  });

  it("refreshes an isochrone from now, an area has no refresh", async () => {
    const app = await loadView("explorer");
    await app.toolResult({}, fixture("area"));
    expect($("#refresh").hidden).toBe(true);

    await app.toolResult({ place: "Lyon", maxTravelTimeMinutes: 10, time: "2026-10-12T08:00:00Z", arriveBy: true }, fixture("reachability"));
    expect($("#refresh").hidden).toBe(false);
    app.answer(fixture("reachability"));
    $("#refresh").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "reachability", arguments: { language: "en", place: "Lyon", maxTravelTimeMinutes: 10, arriveBy: true } });
    expect($("#subtitle").textContent).toBe("56 stops within 10 min");
  });

  it("shows an isochrone, colored by travel time", async () => {
    const app = await loadView("explorer");
    await app.toolResult({}, fixture("reachability"));

    expect($("#title").textContent).toBe("Reachable from ");
    expect($("#subtitle").textContent).toBe("56 stops within 10 min");
    expect(texts("#legend span")).toEqual(["0 min", "3 min", "5 min", "8 min", "10 min"]);
  });

  it("zooms on a reachable place clicked and shows the next departures of its stop", async () => {
    const { default: L } = await import("leaflet");
    const app = await loadView("explorer");
    const clicks = await layerClicks();
    await app.toolResult({}, fixture("reachability"));
    const setView = vi.spyOn(L.Map.prototype, "setView");
    app.answer(fixture("departures"));

    // drawn farthest first: the last click is the closest place, Lyon Part Dieu
    clicks[clicks.length - 1]();
    await flush();

    expect(setView).toHaveBeenCalledTimes(1);
    expect(setView.mock.calls[0][1]).toBeGreaterThanOrEqual(15);
    setView.mockRestore();
    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "departures",
      arguments: { language: "en", stopId: "ch-opentransportdataswiss27_8772319", stop: "Lyon Part Dieu", count: 8 },
    });
    expect(document.querySelector(".leaflet-popup-content")?.textContent).toMatch(/^Lyon Part Dieu1 min.*Lyon Perrache/);
  });

  it("opens a route from its shape on the map", async () => {
    const app = await loadView("explorer");
    const clicks = await layerClicks();
    await app.toolResult({}, fixture("area"));
    app.answer(fixture("route"));

    // shapes first (one per polyline), then the stops
    clicks[1]();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "route_details", arguments: { language: "en", routeIdx: 803145 } });
  });

  it("shows the next departures of a stop in a popup", async () => {
    const app = await loadView("explorer");
    const clicks = await layerClicks();
    await app.toolResult({}, fixture("area"));
    const departures = fixture<DeparturesResult>("departures");
    app.answer(departures, { ...departures, stopTimes: [] }, new Error("MOTIS error: timeout"));
    // the first stop: LYON-PART-DIEU
    const openStop = clicks[3];

    const popup = async () => {
      openStop();
      await flush();
      return document.querySelector(".leaflet-popup-content")?.textContent ?? "";
    };

    expect(await popup()).toMatch(/^LYON-PART-DIEU23:166633Lyon Perrache/);
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stopId: "it-trenitalia_870072319", stop: "LYON-PART-DIEU", count: 8 } });
    expect(await popup()).toBe("LYON-PART-DIEUNo departure soon");
    expect(await popup()).toBe("LYON-PART-DIEUThe request failed (MOTIS error: timeout)");
  });

  it("lists the stops of a route beside the fullscreen map, and shows a stop clicked", async () => {
    const app = await loadView("explorer");
    await app.toolResult({}, fixture("route"));

    const stops = texts("#route-stops [data-stop]");
    expect(stops).toHaveLength(16);
    expect(stops[0]).toBe("Lycée Lumière");
    expect($("#route-stops .route-head").textContent).toContain("16 stops");
    expect($("#route-stops").hidden).toBe(false);

    $("#route-stops [data-stop='1']").click();
    expect(document.querySelector(".leaflet-tooltip")?.textContent).toBe("Jet d'Eau - M. France");

    await app.toolResult({}, fixture("area"));
    expect($("#route-stops").hidden).toBe(true);
  });
});

/**
 * Click handlers of the shapes and markers drawn by the view, in creation order: the canvas of the map cannot be
 * clicked in jsdom. Leaflet is the instance of the loaded view.
 */
async function layerClicks(): Promise<(() => void)[]> {
  const { default: L } = await import("leaflet");
  const clicks: (() => void)[] = [];
  const on = L.Layer.prototype.on;
  L.Layer.prototype.on = function (this: L.Layer, type: unknown, handler?: unknown, ...rest: unknown[]) {
    if (type === "click" && typeof handler === "function") clicks.push(handler as () => void);
    return (on as (...args: unknown[]) => L.Layer).call(this, type, handler, ...rest);
  } as typeof on;
  return clicks;
}
