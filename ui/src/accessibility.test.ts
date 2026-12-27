import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { $, fixture, flush, loadView } from "./test/host";
import type { DeparturesResult, JourneyResult, StationLineDto, TripResult } from "./shared/types";

const press = (el: Element, key: string) => el.dispatchEvent(new KeyboardEvent("keydown", { key, bubbles: true, cancelable: true }));

beforeEach(() => vi.useFakeTimers({ now: new Date("2026-10-12T10:00:00Z"), toFake: ["Date"] }));
afterEach(() => vi.useRealTimers());

describe("the views by the keyboard and with a screen reader", () => {
  it("opens a departure by Enter, which tells a cancelled train by its text", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, fixture("departures"));
    const row = $("[data-index='0']");
    expect(row.tabIndex).toBe(0);

    const trip = fixture<TripResult>("trip");
    const [leg] = trip.itinerary.legs;
    [leg.from, ...(leg.intermediateStops ?? []), leg.to].forEach((stop) => (stop.cancelled = true));
    app.answer(trip);
    press(row, "Enter");
    await flush();
    expect($(".trip-cancelled").textContent).toBe("cancelled");
    expect($("li.stop .visually-hidden").textContent).toBe("cancelled");
  });

  it("does not tell cancelled a train cancelled on a part of its trip", async () => {
    const app = await loadView("departures");
    const trip = fixture<TripResult>("trip");
    trip.itinerary.legs[0].to.cancelled = true;
    await app.toolResult({ tripId: "t" }, trip);
    expect(document.querySelector(".trip-cancelled")).toBeNull();
    expect(document.querySelectorAll("li.stop .visually-hidden")).toHaveLength(1);
  });

  it("moves between the tabs of a station by the arrows", async () => {
    const app = await loadView("departures");
    const line = (mode: string, name: string): StationLineDto => ({ mode, line: name, agency: "x" });
    const board: DeparturesResult = { ...fixture<DeparturesResult>("departures"), stationLines: [line("REGIONAL_RAIL", "TER"), line("TRAM", "T1"), line("BUS", "C3")] };
    app.answer(board, board, board);
    await app.toolResult({ stopId: "S1" }, board);
    await flush();
    const tabs = [...document.querySelectorAll<HTMLButtonElement>("[role=tab]")];
    expect(tabs.map((tab) => tab.tabIndex)).toEqual([0, -1, -1]);
    expect(document.getElementById(tabs[0].getAttribute("aria-controls")!)!.getAttribute("aria-labelledby")).toBe(tabs[0].id);

    tabs[0].focus();
    press(tabs[0], "ArrowRight");
    await flush();
    expect(document.activeElement).toBe(tabs[1]);
    expect(tabs.map((tab) => tab.getAttribute("aria-selected"))).toEqual(["false", "true", "false"]);
    press(tabs[1], "End");
    await flush();
    expect(tabs.map((tab) => tab.tabIndex)).toEqual([-1, -1, 0]);
  });

  it("reaches the tabs of a station when the lines asked are in none of them", async () => {
    const app = await loadView("departures");
    const board = fixture<DeparturesResult>("departures");
    const line = (mode: string, name: string): StationLineDto => ({ mode, line: name, agency: "x" });
    await app.toolResult({ stopId: "S1", lines: ["99"] }, { ...board, stationLines: [line("REGIONAL_RAIL", "TER"), line("TRAM", "T1")] });
    await flush();
    const tabs = [...document.querySelectorAll<HTMLButtonElement>("[role=tab]")];
    expect(tabs.map((tab) => tab.getAttribute("aria-selected"))).toEqual(["false", "false"]);
    expect(tabs.map((tab) => tab.tabIndex)).toEqual([0, -1]);
    expect($("#tab-panel").hasAttribute("aria-labelledby")).toBe(false);
  });

  it("chooses an itinerary by Enter, and names the date of the options", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({}, fixture<JourneyResult>("journey"));
    const items = [...document.querySelectorAll<HTMLElement>("#itineraries li")];
    press(items[1], "Enter");
    expect(items.map((li) => li.getAttribute("aria-current"))).toEqual(items.map((_, i) => (i === 1 ? "true" : null)));
    const time = $<HTMLInputElement>("input[name=time]");
    expect(document.getElementById(time.getAttribute("aria-labelledby")!)!.textContent).toBe("date and time (empty: now)");
  });

  it("opens a line of an area by Enter, and names the zoom of the map in the language of the view", async () => {
    const app = await loadView("explorer");
    await app.toolResult({}, fixture("area"));
    app.answer(fixture("route"));
    press($("#chips [data-route]"), "Enter");
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith(expect.objectContaining({ name: "route_details" }));

    app.onhostcontextchanged?.({ locale: "fr" });
    expect($(".leaflet-control-zoom-in").title).toBe("Zoom avant");
    expect($(".leaflet-control-zoom-out").getAttribute("aria-label")).toBe("Zoom arrière");
  });

  it("tells an error at once", async () => {
    const app = await loadView("departures");
    app.ontoolresult?.({ isError: true, content: [{ type: "text", text: "x" }] });
    expect($("#status").getAttribute("role")).toBe("alert");
  });
});
