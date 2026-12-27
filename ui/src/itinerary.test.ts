import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { $, FakeApp, fixture, flush, loadView } from "./test/host";
import L from "leaflet";
import type { DeparturesResult, JourneyResult } from "./shared/types";

const items = (selector: string) => [...document.querySelectorAll(selector)].map((el) => el.textContent!.replace(/\s+/g, " ").trim());

/** Journey with the second itinerary in real time, 2 min late, and a direct walk. */
function journey(): JourneyResult {
  const data = fixture<JourneyResult>("journey");
  const bus = data.itineraries[1].legs[1];
  Object.assign(bus, { realTime: true, startTime: new Date(Date.parse(bus.scheduledStartTime) + 120_000).toISOString() });
  bus.from.track = "B";
  data.direct = [{ ...data.itineraries[0], transfers: 0, legs: [data.itineraries[0].legs[0]] }];
  return data;
}

// the day of the fixtures: without a time asked, their times are of today, not marked "J+1"
beforeEach(() => vi.useFakeTimers({ now: new Date("2026-10-12T10:00:00Z"), toFake: ["Date"] }));
afterEach(() => vi.useRealTimers());

describe("itinerary view", () => {
  it("lists the itineraries and shows the first one", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({ from: "45.7605,4.8597", to: "45.7676,4.8344" }, journey());

    expect($("#title").textContent).toBe("Start → Destination");
    expect($("#subtitle").textContent).toBe("Mon 12 Oct");
    expect(items("#itineraries li")).toEqual([
      "23:10 → 23:32 22 min · direct C23",
      "23:14 → 23:38 24 min · direct TB11",
      "23:18 → 23:40 22 min · direct C13",
      "23:10 → 23:32 22 min · direct Walk",
    ]);
    expect($("#itineraries li.selected").dataset.index).toBe("0");
    const legs = items("#legs > li");
    expect(legs[0]).toBe("23:10 Start Walk 562 m (8 min)");
    expect(legs[1]).toBe("23:18 Part-Dieu Jules Favre C23 → Cité Internationale3 stops · TCL23:20Halles Paul Bocuse23:21Saxe - Lafayette23:23CordeliersOther departures to Hôtel de Ville L. Pradel");
    expect(legs.at(-1)).toBe("23:32 Destination");
    expect($<HTMLButtonElement>("#earlier").disabled).toBe(false);
  });

  it("marks the times on another day than the one asked, a journey through midnight", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    data.itineraries[2].endTime = "2026-10-12T22:40:00Z";
    await app.toolResult({ time: "2026-10-12T22:00" }, data);

    expect(items("#itineraries li .trip-head strong")).toEqual(["23:10 → 23:32", "23:14 → 23:38", "23:18 → 00:40+1d", "23:10 → 23:32"]);

    await app.toolResult({ time: "2026-10-11T22:00" }, journey());

    expect(items("#itineraries li .trip-head strong")[0]).toBe("23:10+1d → 23:32+1d");
    expect(items("#legs > li")[0]).toBe("23:10+1d Start Walk 562 m (8 min)");
    expect($("#legs .day-shift").title).toBe("Mon 12 Oct");
  });

  it("shows the times of places without time zone in the one of their stops, not of the browser", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const zone = "America/New_York";
    delete data.from.tz;
    delete data.to.tz;
    for (const it of data.itineraries) {
      for (const leg of it.legs) Object.assign(leg.from, { tz: zone }) && Object.assign(leg.to, { tz: zone });
      delete it.legs[0].from.tz;
      delete it.legs.at(-1)!.to.tz;
    }
    await app.toolResult({ time: "2026-10-12T17:00" }, data);

    expect(items("#itineraries li .trip-head strong")[0]).toBe("17:10 → 17:32");
  });

  it("names the ends given as coordinates in the language of the host", async () => {
    FakeApp.nextLocale = "fr-FR";
    const app = await loadView("itinerary");
    await app.toolResult({}, journey());

    expect($("#title").textContent).toBe("Départ → Arrivée");
    expect(items("#legs > li").at(-1)).toBe("23:32 Arrivée");
  });

  it("keeps the names of the places asked", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    data.from.name = "Gare de Lyon";
    await app.toolResult({}, data);

    expect($("#title").textContent).toBe("Gare de Lyon → Destination");
  });

  it("tells the area of the places asked, unless their name does", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    Object.assign(data.from, { name: "Saint Michel", area: "Bordeaux" });
    Object.assign(data.to, { name: "Lyon Part-Dieu", area: "Lyon" });
    await app.toolResult({}, data);

    expect($("#title").textContent).toBe("Saint Michel (Bordeaux) → Lyon Part-Dieu");
  });

  it("selects an itinerary, with its delays", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({}, journey());

    (document.querySelector("#itineraries li[data-index='1']") as HTMLElement).click();

    expect($("#itineraries li.selected").dataset.index).toBe("1");
    expect(items("#legs > li")[1]).toMatch(/^23:\d\d \+2 .+ TB11 → .+ · track B/);
  });

  it("pages with the arguments of the call", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({ from: "a", to: "b", pageCursor: "OLD" }, journey());
    app.answer({ ...journey(), itineraries: [], direct: [], previousPageCursor: undefined, nextPageCursor: undefined });

    $("#later").click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b", pageCursor: "LATER|1791839940" } });
    expect(items("#itineraries li")).toEqual(["No itinerary found."]);
    expect($("#legs").innerHTML).toBe("");
    expect($<HTMLButtonElement>("#later").disabled).toBe(true);

    // no page left
    $("#earlier").click();
    await flush();
    expect(app.callServerTool).toHaveBeenCalledOnce();
  });

  it("plans the journey again leaving now, and tells the model", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({ from: "a", to: "b", time: "2026-10-12T08:00:00Z", arriveBy: true, maxTransfers: 1, pageCursor: "OLD" }, journey());
    expect($("#refresh").hidden).toBe(false);
    app.answer(journey());

    $("#refresh").click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b", maxTransfers: 1 } });
    const options = $<HTMLFormElement>("#options").elements;
    expect((options.namedItem("time") as HTMLInputElement).value).toBe("");
    expect((options.namedItem("arriveBy") as RadioNodeList).value).toBe("false");
    expect(app.updateModelContext.mock.lastCall![0].content[0].text).toMatch(
      /^The user refreshed the journey planner view for now: plan_journey was called again with \{"from":"a","to":"b","maxTransfers":1\}/,
    );
  });

  it("reports a failed page", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({}, journey());
    app.answer(new Error("MOTIS error: no route"));

    $("#earlier").click();
    await flush();

    expect($("#status").textContent).toBe("The request failed (MOTIS error: no route)");
    expect($("#title").textContent).toBe("Start → Destination");
  });

  describe("options panel", () => {
    const field = <T extends HTMLInputElement | HTMLSelectElement>(name: string) =>
      ($<HTMLFormElement>("#options").elements.namedItem(name) as T);
    const checkedModes = () =>
      [...document.querySelectorAll<HTMLInputElement>("#options input[name=mode]")].filter((b) => b.checked).map((b) => b.value);
    const search = async (app: FakeApp) => {
      app.answer(journey());
      $<HTMLFormElement>("#options").requestSubmit();
      await flush();
    };

    it("is hidden until toggled", async () => {
      await loadView("itinerary");

      expect($("#options").hidden).toBe(true);
      $("#options-toggle").click();
      expect($("#options").hidden).toBe(false);
      expect($("#options-toggle").getAttribute("aria-expanded")).toBe("true");
    });

    it("is filled with the arguments of the call", async () => {
      const app = await loadView("itinerary");
      await app.toolResult(
        {
          from: "a",
          to: "b",
          arriveBy: true,
          modes: ["REGIONAL_RAIL", "BUS"],
          maxTransfers: 1,
          maxWalkMinutes: 10,
          walkingSpeed: "slow",
          wheelchair: true,
          transferMargin: "COMFORTABLE",
          bike: "ON_BOARD",
        },
        journey(),
      );

      expect(field("arriveBy").value).toBe("true");
      expect(checkedModes()).toEqual(["train", "bus"]);
      expect(field("maxTransfers").value).toBe("1");
      expect(field("maxWalkMinutes").value).toBe("10");
      expect(field("walkingSpeed").value).toBe("SLOW");
      expect(field<HTMLInputElement>("wheelchair").checked).toBe(true);
      expect(field("transferMargin").value).toBe("COMFORTABLE");
      expect(field("bike").value).toBe("ON_BOARD");
    });

    it("has the default values without arguments", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b" }, journey());

      expect(field("arriveBy").value).toBe("false");
      expect(field("time").value).toBe("");
      expect(checkedModes()).toEqual(["train", "metro", "tram", "bus", "ferry", "other"]);
      expect(field("maxTransfers").value).toBe("");
      expect(field("maxWalkMinutes").value).toBe("25");
      expect(field("walkingSpeed").value).toBe("NORMAL");
      expect(field("bike").value).toBe("NONE");
    });

    it("searches again with the options, and tells the model", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b", language: "fr", pageCursor: "OLD" }, journey());
      field("maxWalkMinutes").value = "15";
      field("walkingSpeed").value = "FAST";
      field<HTMLInputElement>("wheelchair").checked = true;
      field("bike").value = "TO_STATION";
      field("time").value = "2026-10-15T08:00";
      document.querySelector<HTMLInputElement>("#options input[value=bus]")!.checked = false;

      await search(app);

      expect(app.callServerTool).toHaveBeenLastCalledWith({
        name: "plan_journey",
        arguments: {
          from: "a",
          to: "b",
          language: "fr",
          // in the local time of the origin, as the field
          time: "2026-10-15T08:00",
          modes: ["RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN", "SUBWAY", "TRAM", "FERRY", "FUNICULAR", "AERIAL_LIFT", "AIRPLANE", "OTHER"],
          maxWalkMinutes: 15,
          walkingSpeed: "FAST",
          wheelchair: true,
          bike: "TO_STATION",
        },
      });
      expect(items("#itineraries li")).toHaveLength(4);
      expect(app.updateModelContext).toHaveBeenCalledOnce();
      const text = app.updateModelContext.mock.calls[0][0].content[0].text;
      expect(text).toMatch(/^The user changed the options in the journey planner view: plan_journey was called again with \{"from":"a"/);
      expect(text).toMatch(/\n$/);

      // the next pages keep the options
      app.answer(journey());
      $("#later").click();
      await flush();
      expect(app.callServerTool.mock.lastCall![0].arguments).toMatchObject({ walkingSpeed: "FAST", bike: "TO_STATION" });
    });

    it("keeps the position of the call, near which the names are resolved", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "Gare", to: "b", position: "45.76,4.86" }, journey());

      await search(app);

      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "Gare", to: "b", position: "45.76,4.86" } });
    });

    /** Journey from New York: another time zone than the browser (Paris). */
    const fromNewYork = () => {
      const data = journey();
      data.itineraries.flatMap((it) => it.legs).forEach((leg) => (leg.from.tz = leg.to.tz = "America/New_York"));
      return data;
    };

    it("keeps the time of the call when it is not changed, whatever the time zone of the browser", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b", time: "2026-10-15T08:00" }, fromNewYork());
      expect(field("time").value).toBe("2026-10-15T08:00");
      field("walkingSpeed").value = "FAST";

      await search(app);

      expect(app.callServerTool).toHaveBeenLastCalledWith({
        name: "plan_journey",
        arguments: { language: "en", from: "a", to: "b", time: "2026-10-15T08:00", walkingSpeed: "FAST" },
      });
    });

    it("shows and sends the time in the time zone of the origin", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b", time: "2026-10-15T12:00:00Z" }, fromNewYork());
      expect(field("time").value).toBe("2026-10-15T08:00");
      field("time").value = "2026-10-15T09:00";

      await search(app);

      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b", time: "2026-10-15T09:00" } });
    });

    it("sends the walk only when changed, the server giving its default", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b" }, { ...journey(), maxWalkMinutes: 30 });
      expect(field("maxWalkMinutes").value).toBe("30");

      await search(app);
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b" } });

      field("maxWalkMinutes").value = "15";
      await search(app);
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b", maxWalkMinutes: 15 } });

      // back to the walk of the first search
      field("maxWalkMinutes").value = "30";
      await search(app);
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b", maxWalkMinutes: 30 } });
    });

    it("keeps the modes of the call when they are not changed", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b", modes: ["REGIONAL_RAIL"], maxTransfers: 2 }, journey());
      field("maxTransfers").value = "";

      await search(app);

      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "plan_journey", arguments: { language: "en", from: "a", to: "b", modes: ["REGIONAL_RAIL"] } });
    });

    it("searches from the places of the result without arguments", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({}, journey());

      await search(app);

      const data = journey();
      expect(app.callServerTool).toHaveBeenLastCalledWith({
        name: "plan_journey",
        arguments: { language: "en", from: `${data.from.lat},${data.from.lon}`, to: `${data.to.lat},${data.to.lon}` },
      });
    });

    it("requires a transport mode", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b" }, journey());
      document.querySelectorAll<HTMLInputElement>("#options input[name=mode]").forEach((b) => (b.checked = false));

      $<HTMLFormElement>("#options").requestSubmit();
      await flush();

      expect(app.callServerTool).not.toHaveBeenCalled();
      expect($("#status").textContent).toBe("Select at least one transport mode.");
    });

    it("does not update the model context of a host without it, nor after a failed search", async () => {
      const app = await loadView("itinerary");
      await app.toolResult({ from: "a", to: "b" }, journey());
      app.hostCapabilities = { serverTools: {} };
      await search(app);
      expect(app.updateModelContext).not.toHaveBeenCalled();

      app.hostCapabilities = { serverTools: {}, updateModelContext: {} };
      app.answer(new Error("MOTIS error: no route"));
      $<HTMLFormElement>("#options").requestSubmit();
      await flush();
      expect($("#status").textContent).toBe("The request failed (MOTIS error: no route)");
      expect(app.updateModelContext).not.toHaveBeenCalled();
    });
  });

  it("highlights a leg of the itinerary on the map, and shows it when clicked", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({}, journey());
    const legs = [...document.querySelectorAll<HTMLElement>("#legs > li[data-leg]")];

    expect(legs.map((li) => li.dataset.leg)).toEqual(["0", "1", "2"]);
    expect(document.querySelector("#legs > li.end")?.hasAttribute("data-leg")).toBe(false);
    legs[1].dispatchEvent(new MouseEvent("mouseover", { bubbles: true }));
    legs[1].click();
    legs[2].dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true }));
    $("#legs").dispatchEvent(new MouseEvent("mouseleave"));
    expect($("#status").hidden).toBe(true);
  });

  it("draws the paths of the legs given in the _meta of the result", async () => {
    const app = await loadView("itinerary");
    const { default: L } = await import("leaflet");
    const lines = vi.spyOn(L, "polyline");
    const data = journey();
    const legPolylines = {
      itineraries: data.itineraries.map((it) => it.legs.map((leg) => leg.polyline)),
      direct: data.direct.map((it) => it.legs.map((leg) => leg.polyline)),
    };
    for (const it of [...data.itineraries, ...data.direct]) for (const leg of it.legs) delete (leg as Partial<typeof leg>).polyline;
    app.ontoolinput?.({ arguments: { language: "en" } });
    app.ontoolresult?.({ content: [{ type: "text", text: "summary" }], structuredContent: data, _meta: { legPolylines } });
    await flush();

    expect($("#status").textContent).toBe("");
    // the legs of the first itinerary, drawn with their path
    const drawn = lines.mock.calls.map(([points]) => (points as unknown[]).length);
    expect(drawn.length).toBeGreaterThanOrEqual(data.itineraries[0].legs.length);
    expect(drawn.every((n) => n > 1)).toBe(true);
    lines.mockRestore();
  });

  it("unfolds the intermediate stops of a leg, without moving the map", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const bus = data.itineraries[0].legs[1];
    const [first, second] = bus.intermediateStops!;
    Object.assign(bus, { realTime: true });
    Object.assign(first, { arrival: new Date(Date.parse(first.scheduledArrival!) + 120_000).toISOString() });
    Object.assign(second, { cancelled: true });
    await app.toolResult({}, data);

    const stops = $<HTMLDetailsElement>("#legs li[data-leg='1'] details.stops");
    expect(stops.open).toBe(false);
    // the scheduled time struck out before the actual one on each stop late, only the time back on time
    expect(items("#legs li[data-leg='1'] .stops li")).toEqual(["23:20 23:22Halles Paul Bocuse", "23:21Saxe - Lafayette", "23:23Cordeliers"]);
    expect(items("#legs li[data-leg='1'] .stops s.scheduled-time")).toEqual(["23:20"]);
    expect(stops.querySelectorAll("li")[1].classList.contains("cancelled")).toBe(true);
    // the walks and the legs without intermediate stops have no list
    expect(document.querySelector("#legs li[data-leg='0'] .stops")).toBeNull();

    stops.querySelector("summary")!.click();
    expect(stops.open).toBe(true);
    expect($("#status").hidden).toBe(true);
  });

  it("unfolds the other departures to the arrival stop of a leg, from just before its own, loaded once", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    await app.toolResult({}, data);
    const departures = fixture<DeparturesResult>("departures");
    departures.stopTimes[1].tripId = data.itineraries[0].legs[1].tripId!;
    departures.stopTimes[2].cancelled = true;
    app.answer(departures, { ...departures, stopTimes: [] }, new Error("MOTIS error: timeout"));
    const others = $<HTMLDetailsElement>("#legs li[data-leg='1'] details.departures");
    const unfold = async () => {
      others.open = !others.open;
      others.dispatchEvent(new Event("toggle"));
      await flush();
    };

    expect(document.querySelectorAll("#legs details.departures")).toHaveLength(1);
    await unfold();

    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "departures",
      arguments: { language: "en", stopId: "fr-lyon-tcl_47118", stop: "Part-Dieu Jules Favre", time: "2026-10-12T21:17:00.000Z", count: 6, via: "Hôtel de Ville L. Pradel" },
    });
    expect(items("#legs li[data-leg='1'] .other-departures li")).toEqual([
      "23:166633Lyon Perrache",
      "05:50+1d9852Bruxelles Midi",
      "06:04+1d6602Paris Gare de Lyon Hall 1 - 2",
    ]);
    expect(others.querySelector(".other-departures li:nth-child(2)")!.classList.contains("current")).toBe(true);
    expect(others.querySelector(".other-departures li:nth-child(3)")!.classList.contains("cancelled")).toBe(true);
    // the map stays where it is
    expect($("#status").hidden).toBe(true);

    // folded and unfolded again: not loaded again
    await unfold();
    await unfold();
    expect(app.callServerTool).toHaveBeenCalledTimes(1);

    // another itinerary: its own departures
    $("#itineraries li[data-index='1']").click();
    const second = $<HTMLDetailsElement>("#legs details.departures");
    second.open = true;
    second.dispatchEvent(new Event("toggle"));
    await flush();
    expect(items("#legs .other-departures li")).toEqual(["No other departure"]);
  });

  it("links the other departures to the whole board of the stop at their time, when the server gives the public origin", async () => {
    const app = await loadView("itinerary");
    document.head.insertAdjacentHTML("beforeend", '<script type="application/json" id="motis-share">{"origin":"https://errance.example.org"}</script>');
    await app.toolResult({}, journey());
    app.answer(fixture("departures"));
    const others = $<HTMLDetailsElement>("#legs li[data-leg='1'] details.departures");
    others.open = true;
    others.dispatchEvent(new Event("toggle"));
    await flush();

    expect(items("#legs .other-departures li").at(-1)).toBe("Full departure board");
    $("#legs .full-board button").click();
    // the local time of the stop, read by the board in its time zone; without the share panel
    expect(app.openLink).toHaveBeenCalledWith({
      url: "https://errance.example.org/v/departures?stop=Part-Dieu+Jules+Favre&stopId=fr-lyon-tcl_47118&time=2026-10-12T23%3A17&lang=en",
    });
    // the map stays where it is
    expect($("#status").hidden).toBe(true);
  });

  it("does not link the other departures to the board without the public origin", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({}, journey());
    app.answer(fixture("departures"));
    const others = $<HTMLDetailsElement>("#legs li[data-leg='1'] details.departures");
    others.open = true;
    others.dispatchEvent(new Event("toggle"));
    await flush();

    expect(document.querySelectorAll("#legs .other-departures li")).toHaveLength(3);
    expect(document.querySelector("#legs .full-board")).toBeNull();
  });

  it("shows the other departures of a boarding stop clicked on the map, and the failure to load them", async () => {
    const clicks: (() => void)[] = [];
    const on = vi.spyOn(L.Layer.prototype, "on").mockImplementation(function (this: L.Layer, type: unknown, handler?: unknown) {
      if (type === "click" && typeof handler === "function") clicks.push(handler as () => void);
      return this;
    } as typeof L.Layer.prototype.on);
    const app = await loadView("itinerary");
    await app.toolResult({}, journey());
    on.mockRestore();
    app.answer(new Error("MOTIS error: timeout"), fixture("departures"));

    // the boarding stop of the bus, the only one clickable
    expect(clicks).toHaveLength(1);
    const popup = async () => {
      clicks[0]();
      await flush();
      return document.querySelector(".leaflet-popup-content")?.textContent ?? "";
    };

    expect(await popup()).toBe("Part-Dieu Jules FavreOther departures to Hôtel de Ville L. PradelThe request failed (MOTIS error: timeout)");
    // loaded again after a failure
    expect(await popup()).toMatch(/^Part-Dieu Jules FavreOther departures to Hôtel de Ville L. Pradel23:166633Lyon Perrache/);
    expect(app.callServerTool).toHaveBeenCalledTimes(2);
  });

  it("counts the intermediate stops of a leg, those unfolded, and says a leg without them nonstop", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    data.itineraries[0].legs[1].intermediateStops = [];
    await app.toolResult({}, data);

    expect(items("#legs li[data-leg='1'] div.detail")).toEqual(["nonstop · TCL"]);
    expect(document.querySelector("#legs li[data-leg='1'] .stops")).toBeNull();
  });

  it("shows the train number of a leg next to its badge, unless the badge or the line already shows it", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const [, first] = data.itineraries[0].legs;
    Object.assign(first, { mode: "REGIONAL_RAIL", line: "RE", agency: "DB Regio", trainNumber: "4711" });
    const second = data.itineraries[1].legs[1];
    Object.assign(second, { mode: "HIGHSPEED_RAIL", line: "TGV INOUI", agency: "SNCF", trainNumber: "6203" });
    const third = data.itineraries[2].legs[1];
    Object.assign(third, { mode: "REGIONAL_RAIL", line: "TER 847459", agency: "SNCF", trainNumber: "847459" });
    await app.toolResult({}, data);

    expect(items("#legs li[data-leg='1'] .what")).toEqual(["RE 4711 → Cité Internationale"]);
    // the DB feeds name the train like its line: "ICE 703", once; the brand not repeated before the number
    Object.assign(first, { line: "ICE 703", trainNumber: "ICE 703" });
    await app.toolResult({}, data);
    expect(items("#legs li[data-leg='1'] .what")).toEqual(["ICE 703 → Cité Internationale"]);
    Object.assign(first, { line: "ICE", trainNumber: "ICE 703" });
    await app.toolResult({}, data);
    expect(items("#legs li[data-leg='1'] .what")).toEqual(["ICE 703 → Cité Internationale"]);
    (document.querySelector("#itineraries li[data-index='1']") as HTMLElement).click();
    expect(document.querySelector("#legs li[data-leg='1'] .what .badge.sncf-train")!.textContent).toBe("6203");
    expect(document.querySelector("#legs li[data-leg='1'] .train-number")).toBeNull();
    (document.querySelector("#itineraries li[data-index='2']") as HTMLElement).click();
    expect(document.querySelector("#legs li[data-leg='1'] .train-number")).toBeNull();
  });

  it("shows the mission code of a RER leg in place of its number, the train going to its terminus", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const [, leg] = data.itineraries[0].legs;
    Object.assign(leg, { mode: "REGIONAL_RAIL", line: "C", agency: "RER", headsign: "Juju", terminus: "Juvisy", trainNumber: "147205" });
    await app.toolResult({}, data);

    expect(items("#legs li[data-leg='1'] .what")).toEqual(["JUJU → Juvisy"]);
    expect(document.querySelector("#legs li[data-leg='1'] .train-number")!.getAttribute("title")).toBe("147205");
  });

  it("strikes out on each intermediate stop the scheduled time, the delay kept from the departure", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const bus = data.itineraries[0].legs[1];
    const early = (at: string) => new Date(Date.parse(at) - 180_000).toISOString();
    Object.assign(bus, { realTime: true, startTime: early(bus.scheduledStartTime!) });
    bus.intermediateStops!.forEach((stop) => Object.assign(stop, { arrival: early(stop.scheduledArrival!) }));
    await app.toolResult({}, data);

    expect(items("#legs li[data-leg='1'] > .time .delay")).toEqual(["-3"]);
    expect(document.querySelectorAll("#legs li[data-leg='1'] .stops .delay")).toHaveLength(0);
    expect(document.querySelectorAll("#legs li[data-leg='1'] .stops s.scheduled-time")).toHaveLength(3);
  });

  it("marks the itineraries with service alerts, and lists them under their legs", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    data.alerts = [
      { header: "Tram C : travaux", description: "Ligne interrompue entre A et B.", effect: "NO_SERVICE", url: "https://www.tcl.fr", end: "2026-10-20T03:00:00Z" },
      { header: "Ascenseur hors service" },
    ];
    data.itineraries[0].legs[1].alerts = [0, 1];
    data.itineraries[2].legs[1].alerts = [1];
    await app.toolResult({}, data);

    const marks = [...document.querySelectorAll("#itineraries li")].map((li) => li.querySelector(".alert-mark"));
    expect(marks[0]?.classList.contains("severe")).toBe(true);
    expect(marks[0]?.getAttribute("title")).toBe("Tram C : travaux\nAscenseur hors service");
    expect(marks[1]).toBeNull();
    expect(marks[2]?.classList.contains("severe")).toBe(false);
    expect(items("#legs .alert")).toEqual([
      "Tram C : travauxLigne interrompue entre A et B.Until Tue 20 Oct 05:00More information",
      "Ascenseur hors service",
    ]);
    // Among several alerts, each is unfolded on a click.
    expect(document.querySelector<HTMLDetailsElement>("#legs .alert details")?.open).toBe(false);

    $("#legs .alert a").click();
    expect(app.openLink).toHaveBeenCalledWith({ url: "https://www.tcl.fr/" });
  });

  it("shows the link ending the description of an alert under its text, right after it", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const url = "https://www.sncf-voyageurs.com/panne-de-train.jpg";
    data.alerts = [{ header: "Votre train est retardé.", description: "Veuillez cliquer sur :", url, linkText: "panne de train", end: "2026-10-20T03:00:00Z" }];
    data.itineraries[0].legs[1].alerts = [0];
    await app.toolResult({}, data);

    expect(items("#legs .alert details > p")).toEqual(["Veuillez cliquer sur :", "panne de train", "Until Tue 20 Oct 05:00"]);
    $("#legs .alert a").click();
    expect(app.openLink).toHaveBeenCalledWith({ url });
  });

  it("makes the web addresses of the description of an alert links, without the link of the alert again", async () => {
    const app = await loadView("itinerary");
    const data = journey();
    const url = "https://www.sncf-voyageurs.com/medias-publics/2024-01/chute-darbres_2.jpg";
    const description = `Consultez l'infographie en cliquant sur le lien ci-dessous :\n${url}\nPlus d'informations sur le site <TER>.`;
    data.alerts = [{ header: "Trafic interrompu.", description, url }];
    data.itineraries[0].legs[1].alerts = [0];
    await app.toolResult({}, data);

    const links = [...document.querySelectorAll<HTMLAnchorElement>("#legs .alert a")];
    expect(links.map((a) => a.textContent)).toEqual([url]);
    expect($("#legs .alert-description").textContent).toBe(description);
    links[0].click();
    expect(app.openLink).toHaveBeenCalledWith({ url });
  });

  it("selects the itinerary of its link, without giving it to the tool", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("itinerary", "https://errance.example.org");
    await app.toolResult({ from: "A", to: "B", itinerary: "2026-10-12T21:18:00Z/2026-10-12T21:40:00Z" }, journey());

    expect($("#itineraries li.selected").dataset.index).toBe("2");
    // the options of the view call the tool without it
    app.answer(journey());
    $<HTMLButtonElement>("#later").click();
    await flush();
    expect(app.callServerTool.mock.calls.at(-1)?.[0].arguments).not.toHaveProperty("itinerary");
  });

  it("selects the itinerary of its link by its rank, a direct one by its mode, and one of an older link by its times", async () => {
    const app = await loadView("itinerary");
    await app.toolResult({ itinerary: "2" }, journey());
    expect($("#itineraries li.selected").dataset.index).toBe("1");

    await app.toolResult({ itinerary: "WALK" }, journey());
    expect($("#itineraries li.selected").dataset.index).toBe("3");

    // an older link, with an offset

    await app.toolResult({ itinerary: "2026-10-12T23:14:00 02:00/2026-10-12T23:38:00+02:00" }, journey());
    expect($("#itineraries li.selected").dataset.index).toBe("1");
  });

  it("selects the first itinerary when the one of its link is not in the result", async () => {
    const app = await loadView("itinerary");
    // the same departure as the second one, another arrival
    await app.toolResult({ itinerary: "2026-10-12T21:14:00Z/2026-10-12T21:50:00Z" }, journey());
    expect($("#itineraries li.selected").dataset.index).toBe("0");

    // a link edited by hand
    await app.toolResult({ itinerary: "2026-10-12T21:14:00Z" }, journey());
    expect($("#itineraries li.selected").dataset.index).toBe("0");

    // a rank beyond the itineraries by public transport: not the direct one after them
    await app.toolResult({ itinerary: "4" }, journey());
    expect($("#itineraries li.selected").dataset.index).toBe("0");
  });

  it("forgets the itinerary of its link when the result has none", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("itinerary", "https://errance.example.org");
    await app.toolResult({ from: "A", to: "B", itinerary: "2026-10-12T21:18:00Z/2026-10-12T21:40:00Z" }, { ...journey(), itineraries: [], direct: [] });

    app.answer(journey());
    $<HTMLButtonElement>("#refresh").click();
    await flush();
    expect($("#itineraries li.selected").dataset.index).toBe("0");
  });

  it("tells its page the itinerary chosen by the user, by its rank", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("itinerary", "https://errance.example.org");
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { args: Record<string, unknown>; initial: boolean });
    await app.toolResult({ from: "A", to: "B" }, journey());
    await flush();
    expect(shared().at(-1)?.args).toEqual({ from: "A", to: "B" });

    document.body.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    $<HTMLElement>('#itineraries li[data-index="1"]').click();
    await flush();
    // a link leaving now shows the second itinerary when opened, not a bus gone since
    expect(shared().at(-1)).toMatchObject({ args: { from: "A", to: "B", itinerary: "2" }, initial: false });

    // a direct one, by its mode: its times are those of the request
    $<HTMLElement>('#itineraries li[data-index="3"]').click();
    await flush();
    expect(shared().at(-1)?.args).toEqual({ from: "A", to: "B", itinerary: "WALK" });
  });

  it("does not put in its link an itinerary chosen on another page, which the link would not show", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("itinerary", "https://errance.example.org");
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { args: Record<string, unknown>; initial: boolean });
    await app.toolResult({ from: "A", to: "B" }, journey());
    app.answer(journey());
    $<HTMLButtonElement>("#later").click();
    await flush();

    document.body.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    $<HTMLElement>('#itineraries li[data-index="1"]').click();
    await flush();
    expect($("#itineraries li.selected").dataset.index).toBe("1");
    expect(shared().at(-1)?.args).toEqual({ from: "A", to: "B" });
  });
});
