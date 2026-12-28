import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { $, fixture, flush, loadView } from "./test/host";
import type { AreaResult, DeparturesResult, JourneyResult, LegDto, TripResult } from "./shared/types";

const texts = (selector: string) => [...document.querySelectorAll(selector)].map((el) => el.textContent!.replace(/\s+/g, " ").trim());

beforeEach(() => vi.useFakeTimers({ now: new Date("2026-10-12T10:00:00Z"), toFake: ["Date"] }));
afterEach(() => vi.useRealTimers());

describe("times and notices of the views", () => {
  it("tells a board of another day than the one asked, not of the next morning", async () => {
    const app = await loadView("departures");
    // the first departure is on Mon 12 Oct at 23:16
    await app.toolResult({ stopId: "S1", time: "2026-10-05T08:00" }, fixture("departures"));
    expect($(".other-day").textContent).toBe("Nothing found on Mon 5 Oct: these are the closest results. The timetables of that day may not be available.");
    await app.toolResult({ stopId: "S1", time: "2026-10-12T05:00" }, fixture("departures"));
    expect(document.querySelector(".other-day")).toBeNull();
    await app.toolResult({ stopId: "S1" }, fixture("departures"));
    expect(document.querySelector(".other-day")).toBeNull();
  });

  it("shows a time expected by a feed without real time, and its delay", async () => {
    const app = await loadView("departures");
    const board = fixture<DeparturesResult>("departures");
    board.stop = { ...board.stop, country: "IE", tz: "Europe/Dublin" };
    board.board = undefined;
    board.stopTimes = [{ ...board.stopTimes[0], mode: "BUS", realTime: false, scheduledTime: "2026-10-12T18:03:00+01:00", time: "2026-10-12T20:27:00+01:00" }];
    await app.toolResult({ stopId: "S1" }, board);
    expect(texts("tr[data-index] td")[0]).toBe("20:27 +144 18:03");
  });

  it("marks the stops of a night train after midnight", async () => {
    const app = await loadView("departures");
    const trip = fixture<TripResult>("trip");
    trip.itinerary.legs[0].to.arrival = "2026-10-13T04:10:00Z";
    trip.itinerary.legs[0].to.scheduledArrival = "2026-10-13T04:10:00Z";
    await app.toolResult({ tripId: "t" }, trip);
    expect(texts("li.stop .time").at(-1)).toBe("06:10+1d");
    expect(texts("li.stop .time")[0]).not.toContain("+1d");
  });

  it("gives the duration between the times shown, and the time asked in the header", async () => {
    const app = await loadView("itinerary");
    const journey = fixture<JourneyResult>("journey");
    const [first] = journey.itineraries;
    Object.assign(first, { startTime: "2026-10-12T21:10:20Z", endTime: "2026-10-12T21:15:58Z", durationSeconds: 338 });
    await app.toolResult({ time: "2026-10-12T23:00" }, journey);
    expect(texts("#itineraries li .trip-head")[0]).toContain("23:10 → 23:15 5 min");
    expect($("#subtitle").textContent).toBe("Mon 12 Oct · 23:00");
  });

  it("shows the time taken by the server for a date without hour", async () => {
    const app = await loadView("itinerary");
    const search = async (args: Record<string, unknown>, resolvedTime: string) => {
      app.ontoolinput?.({ arguments: args });
      app.ontoolresult?.({ content: [], structuredContent: fixture("journey"), _meta: { resolvedTime } });
      await flush();
    };
    await search({ from: "paris", to: "marseille", day: "2026-10-13" }, "2026-10-13T08:00");
    expect($("#subtitle").textContent).toBe("Tue 13 Oct · 08:00");
    expect($<HTMLInputElement>("#options [name=time]").value).toBe("2026-10-13T08:00");
    // today: from now, as without time
    await search({ from: "paris", to: "marseille", time: "2026-10-12" }, "");
    expect($("#subtitle").textContent).toBe("Mon 12 Oct");
  });

  it("marks the times of another time zone, and a change in the same station", async () => {
    const app = await loadView("itinerary");
    const journey = fixture<JourneyResult>("journey");
    const [first] = journey.itineraries;
    const transit = first.legs.find((leg) => leg.tripId)!;
    const at = (name: string, tz: string) => ({ ...transit.from, name, tz });
    const leg = (from: LegDto["from"], to: LegDto["to"], startTime: string, endTime: string, changes: Partial<LegDto> = {}): LegDto => ({ ...transit, from, to, startTime, endTime, scheduledStartTime: startTime, scheduledEndTime: endTime, ...changes });
    const [badajoz, hub, elvas] = [at("Badajoz", "Europe/Madrid"), at("Hub", "Europe/Madrid"), at("Elvas", "Europe/Lisbon")];
    first.legs = [
      leg(badajoz, hub, "2026-10-12T14:25:00Z", "2026-10-12T14:30:00Z"),
      leg(hub, hub, "2026-10-12T14:30:00Z", "2026-10-12T14:32:00Z", { mode: "WALK", tripId: undefined, distanceMeters: 0 }),
      leg(hub, elvas, "2026-10-12T14:40:00Z", "2026-10-12T14:45:00Z"),
    ];
    Object.assign(first, { startTime: "2026-10-12T14:25:00Z", endTime: "2026-10-12T14:45:00Z" });
    delete journey.from.tz;
    delete journey.to.tz;
    journey.itineraries = [first];
    await app.toolResult({}, journey);
    expect(texts("#itineraries strong")[0]).toBe("16:25 → 15:45UTC+1");
    expect(texts("#legs > li")[1]).toContain("Transfer · 10 min");
    expect(texts("#legs > li").at(-1)).toBe("15:45UTC+1 Elvas");
    expect(texts("#legs > li")[0]).not.toContain("UTC");
  });

  it("does not show the internal number of a bus", async () => {
    const app = await loadView("itinerary");
    const journey = fixture<JourneyResult>("journey");
    const transit = journey.itineraries[0].legs.find((leg) => leg.tripId)!;
    Object.assign(transit, { mode: "BUS", line: "91", trainNumber: "50551343" });
    await app.toolResult({}, journey);
    expect($("#legs").textContent).toContain("91");
    expect($("#legs").textContent).not.toContain("50551343");
  });

  it("tells a journey to the same place", async () => {
    const app = await loadView("itinerary");
    const journey = fixture<JourneyResult>("journey");
    const walk = { ...journey.itineraries[0].legs[0], distanceMeters: 0 };
    await app.toolResult({}, { ...journey, itineraries: [], direct: [{ ...journey.itineraries[0], legs: [walk] }] });
    expect($("#notice").textContent).toBe("The start and the end are the same place.");
  });

  it("counts the lines shown of an area with more of them", async () => {
    const app = await loadView("explorer");
    const area = fixture<AreaResult>("area");
    await app.toolResult({}, { ...area, totalRoutes: 473 });
    expect($("#subtitle").textContent).toBe("12 stops · 4/473 routes");
  });

  it("tells the period of the timetables", async () => {
    const app = await loadView("itinerary");
    app.ontoolresult?.({ isError: true, content: [{ type: "text", text: "MOTIS error: query time 2027-03-20 09:00 is outside of loaded timetable window [2026-11-22 00:00, 2027-03-13 00:00[" }] });
    await flush();
    expect($("#status").textContent).toBe("The timetables are only known from 22 November 2026 to 12 March 2027.");
  });

  it("tells a date or time that cannot be read, not a period too long", async () => {
    const app = await loadView("itinerary");
    const shown = async (text: string) => {
      app.ontoolresult?.({ isError: true, content: [{ type: "text", text }] });
      await flush();
      return $("#status").textContent;
    };
    expect(await shown("Invalid argument: 'time' must be an ISO-8601 date-time, e.g. 2026-10-09T08:00:00+02:00")).toBe("The date or time is not valid.");
    expect(await shown("Invalid argument: 'until' must be at most 24 h after 'time'")).toBe("The request failed (Invalid argument: 'until' must be at most 24 h after 'time')");
  });
});
