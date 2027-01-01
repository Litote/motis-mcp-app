import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { $, FakeApp, fixture, flush, loadView } from "./test/host";
import type { DeparturesResult, StopTimeDto, TripResult } from "./shared/types";
import { tripEnd } from "./boards/row";

/** Board of Lyon Part Dieu: the first train 3 min late on track 4, the second cancelled, the third on time. */
function sncfBoard(): DeparturesResult {
  const data = fixture<DeparturesResult>("departures");
  Object.assign(data.stopTimes[0], {
    realTime: true,
    time: "2026-10-12T21:19:00Z",
    track: "4",
    trainNumber: "6633",
    stops: [
      { name: "Lyon Perrache", time: "2026-10-12T21:28:00Z" },
    ],
  });
  Object.assign(data.stopTimes[1], {
    cancelled: true,
    stops: [
      { name: "Paris Gare de Lyon Hall 1 - 2", time: "2026-10-13T05:56:00Z" },
      { name: "Bruxelles Midi", time: "2026-10-13T07:30:00Z" },
    ],
  });
  Object.assign(data.stopTimes[2], { realTime: true });
  return data;
}

const data = () => sncfBoard();

/** The same board in a station of a country without a board of its own (Austria): the generic board. */
function board(): DeparturesResult {
  const data = sncfBoard();
  data.stop.tz = "Europe/Vienna";
  return data;
}

/** Text of [el] as read out: without the copy of the scrolling stops (aria-hidden). */
const text = (el: Element) => {
  const read = el.cloneNode(true) as Element;
  read.querySelectorAll(".defile.copie").forEach((copy) => copy.remove());
  return read.textContent!.replace(/\s+/g, " ").trim();
};
const rows = () => [...document.querySelectorAll("tr[data-index]")].map(text);
const trains = () => [...document.querySelectorAll("ol.sncf-board li.train")];

// the day of the fixtures: without a time asked, their times are of today, not marked "J+1"
beforeEach(() => vi.useFakeTimers({ now: new Date("2026-10-12T10:00:00Z"), toFake: ["Date"] }));
afterEach(() => vi.useRealTimers());

describe("departures view", () => {
  /** Board of Paris Gare de Lyon: its long-distance trains, RER A and buses. */
  function station(): DeparturesResult {
    const data = sncfBoard();
    data.stopTimes.push({ ...data.stopTimes[2], mode: "REGIONAL_RAIL", line: "A", agency: "RER", tripId: "rer-a", trainNumber: "ZUMO83" });
    data.stationLines = [
      { mode: "HIGHSPEED_RAIL", line: "TGV INOUI", agency: "SNCF VOYAGEURS" },
      { mode: "REGIONAL_RAIL", line: "A", agency: "RER" },
      { mode: "BUS", line: "24", agency: "RATP" },
    ];
    return data;
  }

  const tabs = () => [...document.querySelectorAll<HTMLButtonElement>("button[role=tab]")];

  describe("with the board of its first tab in the result", () => {
    const modes = ["HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"];
    const withTab = (loadedAt: string, lines = ["TGV INOUI"]): DeparturesResult => ({ ...station(), firstTab: { modes, lines, loadedAt, board: sncfBoard() } });

    it("shows it at once, without asking it", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "IDFM:73626" }, withTab("2026-10-12T11:59:30+02:00"));
      expect(trains()).toHaveLength(3);
      expect(tabs()[0].getAttribute("aria-selected")).toBe("true");
      expect(app.callServerTool).not.toHaveBeenCalled();

      // another tab is asked, the first one clicked back is not
      app.answer(sncfBoard());
      tabs()[2].click();
      await flush();
      expect(app.callServerTool).toHaveBeenCalledOnce();
      tabs()[0].click();
      await flush();
      expect(app.callServerTool).toHaveBeenCalledOnce();
      expect(trains()).toHaveLength(3);
    });

    it.each([
      ["loaded long ago (a conversation opened again)", withTab("2026-10-12T09:50:00Z")],
      ["of another tab", withTab("2026-10-12T10:00:00Z", ["TER"])],
    ])("asks the board when the one given is %s", async (_, result) => {
      const app = await loadView("departures");
      app.answer(sncfBoard());
      await app.toolResult({ stopId: "IDFM:73626" }, result);
      await flush();
      expect(app.callServerTool).toHaveBeenCalledOnce();
      expect(trains()).toHaveLength(3);
    });
  });

  it("shows the departures of a station by tab, the trains first", async () => {
    const app = await loadView("departures");
    const longDistance = sncfBoard();
    longDistance.stopTimes = longDistance.stopTimes.slice(0, 2);
    app.answer(longDistance);
    await app.toolResult({ stopId: "IDFM:73626" }, station());

    // the board drawn once, with the departures of its tab: not first with those of the result, its height changing
    expect(trains()).toHaveLength(0);
    expect(app.callServerTool).toHaveBeenCalledWith({
      name: "departures",
      arguments: {
        language: "en",
        stop: "Lyon Part Dieu",
        stopId: "IDFM:73626",
        station: true,
        modes: ["HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"],
        lines: ["TGV INOUI"],
      },
    });
    await flush();
    expect(trains()).toHaveLength(2);
    // the clock of the station also inline, left of the buttons of the header
    expect($(".clock").textContent).toMatch(/^\d\d:\d\d$/);
    expect($(".clock").title).toBe("Local time in Lyon Part Dieu");
    expect($(".clock").previousElementSibling?.className).toBe("titles");
    expect(tabs().map((tab) => tab.getAttribute("aria-label"))).toEqual(["Trains", "RER A", "Bus"]);
    expect(tabs()[0].getAttribute("aria-selected")).toBe("true");
    expect(tabs()[1].querySelector("svg")).not.toBeNull();

    const bus = sncfBoard();
    bus.stopTimes = [{ ...bus.stopTimes[0], mode: "BUS", line: "24", agency: "RATP", trainNumber: undefined }];
    app.answer(bus);
    tabs()[2].click();
    expect(tabs()[2].getAttribute("aria-selected")).toBe("true");
    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "departures",
      arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "IDFM:73626", station: true, modes: ["BUS", "COACH"] },
    });
    await flush();
    expect(rows()).toHaveLength(1);
    expect(trains()).toHaveLength(0);

    // pages of the tab
    app.answer(bus);
    $<HTMLButtonElement>("button[data-action=next]").click();
    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "departures",
      arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "IDFM:73626", station: true, modes: ["BUS", "COACH"], pageCursor: bus.nextPageCursor },
    });
    await flush();
  });

  it("tells its page the tab it chose as the call of the page, even if the user touches the view meanwhile", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("departures", "https://errance.example.org");
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { args: Record<string, unknown>; initial: boolean });
    let answer: () => void = () => undefined;
    app.callServerTool.mockImplementationOnce(
      () => new Promise((resolve) => (answer = () => resolve({ content: [], structuredContent: sncfBoard() }))),
    );
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();

    // a touch to scroll while the tab is loading
    document.body.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    answer();
    await flush();
    expect(shared().at(-1)).toMatchObject({ args: { stopId: "IDFM:73626", station: true, lines: ["TGV INOUI"] }, initial: true });

    // a tab chosen by the user
    app.answer(sncfBoard());
    tabs()[2].click();
    await flush();
    expect(shared().at(-1)).toMatchObject({ args: { modes: ["BUS", "COACH"] }, initial: false });
  });

  it("tells its page a board asked by the user while the tabs of the station are loading, as a change", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("departures", "https://errance.example.org");
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { args: Record<string, unknown>; initial: boolean });
    const metro = sncfBoard();
    metro.stopTimes = [{ ...metro.stopTimes[0], mode: "SUBWAY", line: "14", agency: "RATP", trainNumber: undefined, track: undefined }];
    let answerTabs: () => void = () => undefined;
    const whole = station();
    app.callServerTool.mockImplementationOnce(() => new Promise((resolve) => (answerTabs = () => resolve({ content: [], structuredContent: whole }))));
    await app.toolResult({ stop: "Gare de Lyon, Paris", station: true, modes: ["SUBWAY"] }, metro);
    expect(shared().at(-1)?.initial).toBe(true);

    // the next page, asked by the user before the tabs of the station come
    app.answer(metro);
    const next = $<HTMLButtonElement>("button[data-action=next]");
    next.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    next.click();
    await flush();
    const asked = shared().length;
    expect(shared().at(-1)?.initial).toBe(false);
    answerTabs();
    await flush();
    expect(shared().slice(asked - 1).every((call) => !call.initial)).toBe(true);
  });

  it("tells its page the departures of the result, shown when the tab cannot be loaded, as the call of the page", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("departures", "https://errance.example.org");
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { initial: boolean });
    let fail: () => void = () => undefined;
    app.callServerTool.mockImplementationOnce(
      () => new Promise((resolve) => (fail = () => resolve({ content: [{ type: "text", text: "timeout" }], isError: true }))),
    );
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();

    document.body.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    fail();
    await flush();
    expect(shared().every((call) => call.initial)).toBe(true);
  });

  it("tells its page the board without the stop id it filled in, nor the trains of its later pages", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("departures", "https://errance.example.org");
    const shared = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/shared"] as { args: Record<string, unknown>; initial: boolean });
    const data = sncfBoard();
    data.stopTimes[0].mode = "BUS";
    await app.toolResult({ stop: "Lyon Part Dieu" }, data);

    // later departures: its trains only, to fill the board
    app.answer(sncfBoard());
    $("button[data-action=next]").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: expect.objectContaining({ stopId: data.stop.stopId, modes: expect.any(Array) }) });
    expect(shared().at(-1)?.args).toEqual({ stop: "Lyon Part Dieu" });

    // the arrivals, activated by a screen reader (a click only): a change of the user
    app.answer(sncfBoard());
    $("button[data-action=arrivals]").click();
    await flush();
    expect(shared().at(-1)).toEqual({ tool: "departures", args: { stop: "Lyon Part Dieu", arriveBy: true }, initial: false });
  });

  it("tells nothing to its page when the host does not take a structured context", async () => {
    FakeApp.nextOnPage = true;
    const app = await loadView("departures", "https://errance.example.org");
    app.hostCapabilities = { serverTools: {}, updateModelContext: { text: {} } };
    app.answer(sncfBoard());
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();
    expect(app.updateModelContext).not.toHaveBeenCalled();
  });

  it("shows the departures asked by the model with modes, among the tabs of the whole station", async () => {
    const app = await loadView("departures");
    const metro = sncfBoard();
    metro.stopTimes = [{ ...metro.stopTimes[0], mode: "SUBWAY", line: "14", agency: "RATP", trainNumber: undefined, track: undefined }];
    const whole = station();
    whole.stationLines!.push({ mode: "SUBWAY", line: "14", agency: "RATP" });
    app.answer(whole);
    await app.toolResult({ stop: "Gare de Lyon, Paris", station: true, modes: ["SUBWAY"], count: 12 }, metro);

    // the answer of the model as it is, then the lines of the whole station for the tabs
    expect(rows()).toHaveLength(1);
    expect(app.callServerTool).toHaveBeenCalledWith({
      name: "departures",
      arguments: { language: "en", stop: "Gare de Lyon, Paris", stopId: metro.stop.stopId, station: true, count: 1 },
    });
    await flush();
    expect(tabs().map((tab) => tab.getAttribute("aria-label"))).toEqual(["Trains", "RER A", "Metro", "Bus"]);
    expect(tabs()[2].getAttribute("aria-selected")).toBe("true");
    expect(rows()).toHaveLength(1);

    // the trains of the station, a click away
    app.answer(sncfBoard());
    tabs()[0].click();
    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "departures",
      arguments: expect.objectContaining({ station: true, modes: expect.arrayContaining(["HIGHSPEED_RAIL"]), lines: ["TGV INOUI"] }),
    });
    await flush();
    expect(trains()).toHaveLength(3);
  });

  it("ignores the tabs loaded for a board replaced since", async () => {
    const app = await loadView("departures");
    let answerTabs: (value: unknown) => void = () => undefined;
    app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answerTabs = resolve)));
    const metro = sncfBoard();
    metro.stopTimes = [{ ...metro.stopTimes[0], mode: "SUBWAY", line: "14", agency: "RATP" }];
    await app.toolResult({ stop: "Gare de Lyon", lines: ["14"], station: true }, metro);
    await app.toolResult({ stopId: "AT:1" }, board());

    answerTabs({ content: [], structuredContent: station() });
    await flush();
    expect(tabs()).toHaveLength(0);
  });

  it("loads a tab under the tabs only, the tab bar and the rest of the view left as they are", async () => {
    const app = await loadView("departures");
    app.answer(sncfBoard());
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();
    const bar = $(".tabs");
    let answer: (value: unknown) => void = () => undefined;
    app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
    tabs()[2].click();

    // no status bar above the view, moving it down: the board under the tabs shown loading
    expect($("#status").hidden).toBe(true);
    expect($(".tab-panel").getAttribute("aria-busy")).toBe("true");
    const bus = sncfBoard();
    bus.stopTimes = [{ ...bus.stopTimes[0], mode: "BUS", line: "24", agency: "RATP", trainNumber: undefined }];
    answer({ content: [], structuredContent: bus });
    await flush();
    expect(rows()).toHaveLength(1);
    expect($(".tabs")).toBe(bar);
    expect(tabs()[2].getAttribute("aria-selected")).toBe("true");
    expect($(".tab-panel").hasAttribute("aria-busy")).toBe(false);
  });

  it("shows again a tab loaded less than a minute ago without asking it again, unless refreshed", async () => {
    const app = await loadView("departures");
    app.answer(sncfBoard());
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();
    const bus = sncfBoard();
    bus.stopTimes = [{ ...bus.stopTimes[0], mode: "BUS", line: "24", agency: "RATP", trainNumber: undefined }];
    app.answer(bus);
    tabs()[2].click();
    await flush();
    const calls = app.callServerTool.mock.calls.length;

    tabs()[0].click();
    await flush();
    expect(trains()).toHaveLength(3);
    tabs()[2].click();
    await flush();
    expect(rows()).toHaveLength(1);
    expect(app.callServerTool).toHaveBeenCalledTimes(calls);

    app.answer(bus);
    $("#refresh").click();
    await flush();
    expect(app.callServerTool).toHaveBeenCalledTimes(calls + 1);

    // a minute later, asked again
    vi.useFakeTimers({ now: Date.now() + 61_000, toFake: ["Date"] });
    try {
      app.answer(sncfBoard());
      tabs()[0].click();
      await flush();
      expect(app.callServerTool).toHaveBeenCalledTimes(calls + 2);
    } finally {
      vi.useRealTimers();
    }
  });

  it("shows the answer of the last tab clicked", async () => {
    const app = await loadView("departures");
    app.answer(sncfBoard());
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();
    let answerFirst: (value: unknown) => void = () => undefined;
    app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answerFirst = resolve)));
    tabs()[2].click();
    const rerA = sncfBoard();
    rerA.stopTimes = [{ ...rerA.stopTimes[0], mode: "REGIONAL_RAIL", line: "A", agency: "RER" }];
    app.answer(rerA);
    tabs()[1].click();
    await flush();

    answerFirst({ content: [], structuredContent: sncfBoard() });
    await flush();
    expect(trains()).toHaveLength(1);
    expect(tabs()[1].getAttribute("aria-selected")).toBe("true");
  });

  it("shows the departures of its tab in the result when the tab cannot be loaded", async () => {
    const app = await loadView("departures");
    app.callServerTool.mockRejectedValueOnce(new Error("offline"));
    await app.toolResult({ stopId: "IDFM:73626" }, station());
    await flush();

    expect(trains()).toHaveLength(3);
    expect(tabs()[0].getAttribute("aria-selected")).toBe("true");
  });

  it("shows the time asked in place of the current one, until the refresh", async () => {
    const app = await loadView("departures");
    // the first departure is the next day: the header has the day asked, as the "+1d" of the departure
    await app.toolResult({ stopId: "S1", time: "2026-10-11T22:05" }, board());
    expect($("#subtitle").textContent).toBe("Departures · Sun 11 Oct · 22:05");
    expect($(".clock").hidden).toBe(true);

    // the next page starts at another time
    app.answer(board());
    $("button[data-action=next]").click();
    await flush();
    expect($("#subtitle").textContent).toBe("Departures · Mon 12 Oct");
    expect($(".clock").hidden).toBe(true);

    app.answer(board());
    $("#refresh").click();
    await flush();
    expect($("#subtitle").textContent).toBe("Departures · Mon 12 Oct");
    expect($(".clock").hidden).toBe(false);
  });

  it("shows the board with delays, tracks and cancellations", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stop: "Lyon Part-Dieu", count: 3 }, board());

    expect($("#title").textContent).toBe("Lyon Part Dieu");
    expect($("#subtitle").textContent).toBe("Departures · Mon 12 Oct");
    expect(rows()).toEqual([
      "23:19 +3 23:16 6633 Lyon PerracheSNCF VOYAGEURS track 4",
      "05:50+1d 9852 Bruxelles Midi cancelledSNCF VOYAGEURS",
      "06:04+1d 6602 Paris Gare de Lyon Hall 1 - 2SNCF VOYAGEURS",
    ]);
    expect(document.querySelectorAll("tr[data-index] .sncf-train svg")).toHaveLength(3);
    expect($("#status").hidden).toBe(true);
    expect(document.documentElement.dataset.theme).toBe("dark");
    expect($("#fullscreen").hidden).toBe(false);
  });

  it("dims the departures gone, by their expected time, else their scheduled one", async () => {
    // between the expected time of the first train (21:19, 3 min late) and the next departure
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(new Date("2026-10-12T21:17:00Z"));
    try {
      const app = await loadView("departures");
      await app.toolResult({}, board());
      expect([...document.querySelectorAll("tr[data-index]")].map((row) => row.classList.contains("past"))).toEqual([false, false, false]);

      vi.setSystemTime(new Date("2026-10-12T21:20:00Z"));
      await app.toolResult({}, sncfBoard());
      expect(trains().map((train) => train.classList.contains("past"))).toEqual([true, false, false]);
    } finally {
      vi.useRealTimers();
    }
  });

  it("dims a departure once the minute of its expected time is over", async () => {
    // the first train is expected at 21:19
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(new Date("2026-10-12T21:19:59Z"));
    try {
      const app = await loadView("departures");
      await app.toolResult({}, sncfBoard());
      expect(trains()[0].classList.contains("past")).toBe(false);

      vi.setSystemTime(new Date("2026-10-12T21:20:00Z"));
      await app.toolResult({}, sncfBoard());
      expect(trains()[0].classList.contains("past")).toBe(true);
    } finally {
      vi.useRealTimers();
    }
  });

  it("marks the scheduled times of a board mixing real and scheduled times", async () => {
    const app = await loadView("departures");
    const mixed = board();
    mixed.stopTimes[2].realTime = false;
    await app.toolResult({ stop: "Lyon Part-Dieu" }, mixed);

    // the cancelled departure is not marked
    expect(rows()[1]).not.toContain("scheduled");
    expect(rows()[2]).toBe("06:04+1d scheduled 6602 Paris Gare de Lyon Hall 1 - 2SNCF VOYAGEURS");
    expect(document.querySelector(".theoretical-note")).toBeNull();

    await app.toolResult({ stopId: "S1" }, { ...sncfBoard(), stopTimes: mixed.stopTimes });
    expect(trains().map((train) => train.querySelector(".theoretical") !== null)).toEqual([false, false, true]);
  });

  it("says once that a board without real time has scheduled times", async () => {
    const app = await loadView("departures");
    const scheduled = sncfBoard();
    scheduled.stopTimes.forEach((st) => Object.assign(st, { realTime: false, time: st.scheduledTime }));
    await app.toolResult({ stopId: "S1" }, scheduled);

    expect($(".theoretical-note").textContent).toBe("Scheduled times: no real-time data for these departures.");
    expect(document.querySelectorAll(".theoretical:not(.theoretical-note)")).toHaveLength(0);
  });

  it("shows the board of a French station like the SNCF boards", async () => {
    // the departures asked on the evening of the 12th, gone since
    vi.setSystemTime(new Date("2026-10-14T00:00:00Z"));
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1", count: 3, time: "2026-10-12T23:00" }, sncfBoard());

    expect($("ol.sncf-board").classList.contains("arrivals")).toBe(false);
    // the category and number of a train alternate with its state; its stops, its destination included, without
    // their times (in the title)
    expect(trains().map(text)).toEqual([
      "TGV INOUI6633+3 min 23:16 Lyon Perrache Lyon Perrache 4",
      "TGV INOUI9852cancelled 05:50+1d Bruxelles Midi Paris Gare de Lyon Hall 1 - 2Bruxelles Midi",
      "TGV INOUI6602on time 06:04+1d Paris Gare de Lyon Hall 1 - 2",
    ]);
    expect(trains().map((li) => li.querySelector(".repere")!.classList.contains("alterne"))).toEqual([true, true, true]);
    expect(trains()[1].querySelector(".second-line")!.getAttribute("title")).toBe("Paris Gare de Lyon Hall 1 - 2 07:56 • Bruxelles Midi 09:30");
    expect($("ol.sncf-board .filigrane").textContent).toBe("Departures");
    // the fixture is in the past: its departures are gone
    expect(trains().map((li) => [...li.classList].join(" "))).toEqual(["train delayed past", "train deleted past", "train past"]);
    expect(trains()[0].querySelector(".min")!.getAttribute("title")).toBe("expected at 23:19");
    expect(trains()[0].querySelector(".origine svg")).not.toBeNull();
    expect(trains()[2].querySelector(".platform")!.classList.contains("empty")).toBe(true);

    app.answer(fixture<TripResult>("trip"));
    (trains()[0] as HTMLElement).click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "trip_details", arguments: { language: "en", tripId: data().stopTimes[0].tripId } });
  });

  it("shows the regional trains of a TER agency named by their route as TER", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.stopTimes = [
      {
        ...data.stopTimes[2],
        mode: "REGIONAL_RAIL",
        line: "Nantes - Clisson",
        agency: "TER BreizhGo",
        trainNumber: undefined,
        headsign: "Clisson",
        stops: [{ name: "Clisson", time: "2026-10-13T04:30:00Z" }],
      },
    ];
    await app.toolResult({ stopId: "S1" }, data);

    expect(trains()[0].querySelector(".origine")!.textContent).toBe("TER");
    // no number: the brand alone, alternating with the state
    expect(trains()[0].querySelector(".categorie")!.textContent).toBe("TER");
  });

  it("brings the top of the view back into view when a trip is opened from the bottom of the board", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, data());
    const scrollIntoView = vi.fn();
    $("header").scrollIntoView = scrollIntoView;

    app.answer(fixture<TripResult>("trip"));
    (trains()[2] as HTMLElement).click();
    await flush();

    expect(scrollIntoView).toHaveBeenCalledWith({ block: "nearest" });
  });

  it("orders the SNCF board by scheduled time: a late train keeps its place", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    // MOTIS gives them by expected time: the train scheduled at 23:16, expected at 23:30, after the one of 23:20
    const late = { ...data.stopTimes[0], time: "2026-10-12T21:30:00Z" };
    const onTime = { ...data.stopTimes[2], scheduledTime: "2026-10-12T21:20:00Z", time: "2026-10-12T21:20:00Z" };
    data.stopTimes = [onTime, late];
    await app.toolResult({ stopId: "S1", count: 2 }, data);

    expect(trains().map((li) => li.querySelector(".numero")!.textContent)).toEqual(["6633", "6602"]);
    app.answer(fixture<TripResult>("trip"));
    (trains()[0] as HTMLElement).click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "trip_details", arguments: { language: "en", tripId: late.tripId } });
  });

  it("shows the origin and the previous stops of the arrivals of a French station", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.arriveBy = true;
    data.stopTimes[1].stops = [
      { name: "Marseille Saint-Charles", time: "2026-10-13T02:00:00Z" },
      { name: "Avignon TGV", time: "2026-10-13T02:30:00Z" },
    ];
    await app.toolResult({ stopId: "S1", arriveBy: true }, data);

    expect($("ol.sncf-board").classList.contains("arrivals")).toBe(true);
    expect(text(trains()[1])).toBe("TGV INOUI9852cancelled 05:50+1d Marseille Saint-Charles Marseille Saint-CharlesAvignon TGV");
    expect($("ol.sncf-board .filigrane").textContent).toBe("Arrivals");
  });

  it("shows the origin of the arrivals of a station outside France, its headsign when unknown", async () => {
    const app = await loadView("departures");
    const data = board();
    data.arriveBy = true;
    data.stopTimes[0].headsign = "Bruxelles-Midi";
    data.stopTimes[0].stops = [{ name: "Ostende", time: "2026-10-13T02:00:00Z" }];
    data.stopTimes[1].stops = undefined;
    await app.toolResult({ stopId: "S1", arriveBy: true }, data);

    expect(rows()[0]).toContain("Ostende");
    expect(rows()[0]).not.toContain("Bruxelles-Midi");
    expect(rows()[1]).toContain(data.stopTimes[1].headsign);
  });

  it("shows the brand, line pictogram or badge of the other trains and lines of a French station", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    Object.assign(data.stopTimes[0], { mode: "REGIONAL_RAIL", line: "TER", trainNumber: "891001" });
    Object.assign(data.stopTimes[1], { mode: "REGIONAL_RAIL", line: "D", agency: "RER", trainNumber: "ZEUS" });
    Object.assign(data.stopTimes[2], { mode: "BUS", line: "C3", agency: "TCL", routeColor: "#ff0000" });
    await app.toolResult({ stopId: "S1" }, data);

    expect(trains()[0].querySelector(".origine")!.textContent).toBe("TER");
    expect(trains()[0].querySelector(".numero")!.textContent).toBe("891001");
    expect(trains()[1].querySelector(".origine .sncf-line svg")).not.toBeNull();
    expect(trains()[1].querySelector(".numero")!.textContent).toBe("ZEUS");
    expect(trains()).toHaveLength(2);
    expect(document.querySelector("tr[data-index='2'] .badge")!.textContent).toBe("C3");
  });

  it("shows the mission code of a RER train in place of its number, without repeating its line", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    Object.assign(data.stopTimes[0], { mode: "REGIONAL_RAIL", line: "C", agency: "RER", headsign: "Juju", trainNumber: "147205" });
    Object.assign(data.stopTimes[1], { mode: "REGIONAL_RAIL", line: "C", agency: "RER", headsign: "Juvisy", trainNumber: "147207" });
    await app.toolResult({ stopId: "S1" }, data);

    const numero = trains()[0].querySelector(".numero")!;
    expect(numero.textContent).toBe("JUJU");
    expect(numero.getAttribute("title")).toBe("147205");
    expect(trains()[0].querySelector(".categorie")!.textContent).toBe("");
    // a headsign which is not a mission code: the number of the train
    expect(trains()[1].querySelector(".numero")!.textContent).toBe("147207");
  });

  it("marks the departures of an SNCF board on the days after the one asked", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1", time: "2026-10-12T23:00" }, sncfBoard());

    const shifts = trains().map((li) => li.querySelector(".heure .day-shift")?.textContent ?? "");
    expect(shifts).toEqual(["", "+1d", "+1d"]);
    expect(trains()[1].querySelector(".day-shift")!.getAttribute("title")).toMatch(/\b13\b/);
  });

  it("marks the departures of a generic board on the other days than the one asked, its offset taken into account", async () => {
    const app = await loadView("departures");
    const shifts = () => [...document.querySelectorAll("tr[data-index]")].map((tr) => tr.querySelector(".day-shift")?.textContent ?? "");
    // 22:30 UTC on the 12th: already the 13th in Vienna, the first departure the day before
    await app.toolResult({ stopId: "S1", time: "2026-10-12T22:30:00Z" }, board());
    expect(shifts()).toEqual(["−1d", "", ""]);
    expect(document.querySelector(".day-shift")!.getAttribute("title")).toMatch(/\b12\b/);

    await app.toolResult({ stopId: "S1", time: "2026-10-11T12:00:00+02:00" }, board());
    expect(shifts()).toEqual(["+1d", "+2d", "+2d"]);
    // without a time asked: today at the station, e.g. no train before the 12th
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      vi.setSystemTime(new Date("2026-10-10T22:30:00Z")); // already the 11th in Vienna
      await app.toolResult({ stopId: "S1" }, board());
      expect(shifts()).toEqual(["+1d", "+2d", "+2d"]);
    } finally {
      vi.useRealTimers();
    }
  });

  it("scrolls the stops of every departure of an SNCF board, even when they fit", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.stopTimes[0].stops = [
      { name: "Lyon Part-Dieu", time: "2026-10-12T21:22:00Z" },
      { name: "Lyon Perrache", time: "2026-10-12T21:28:00Z" },
    ];
    await app.toolResult({ stopId: "S1" }, data);

    const ribbons = [...document.querySelectorAll("ol.sncf-board .ruban")];
    expect(ribbons.length).toBeGreaterThan(1);
    ribbons.forEach((ribbon) => {
      expect(ribbon.classList.contains("actif")).toBe(true);
      expect(ribbon.querySelectorAll(".defile.copie")).toHaveLength(1);
    });
  });

  it("lists the buses and metros of a French station with few trains below its SNCF board", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.stopTimes[0].mode = "BUS";
    data.stopTimes[1].mode = "SUBWAY";
    await app.toolResult({ stopId: "S1" }, data);

    expect(trains().map((li) => (li as HTMLElement).dataset.index)).toEqual(["2"]);
    expect($("h3").textContent).toBe("Other lines");
    expect([...document.querySelectorAll<HTMLElement>("tr[data-index]")].map((tr) => tr.dataset.index)).toEqual(["0", "1"]);

    app.answer(fixture<TripResult>("trip"));
    (document.querySelector("tr[data-index='1']") as HTMLElement).click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "trip_details", arguments: { language: "en", tripId: data.stopTimes[1].tripId } });
  });

  it("opens a train with the trip of the other feed that gives its real time", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.stopTimes[2].realTimeTripId = "fr-trenitalia-1";
    await app.toolResult({ stopId: "S1" }, data);

    app.answer(fixture<TripResult>("trip"));
    (trains()[2] as HTMLElement).click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "trip_details",
      arguments: { language: "en", tripId: data.stopTimes[2].tripId, realTimeTripId: "fr-trenitalia-1" },
    });
  });

  it("shows only the trains of the later departures of a French station with other lines", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.stopTimes[0].mode = "BUS";
    await app.toolResult({ stopId: "S1", count: 3 }, data);

    app.answer(sncfBoard());
    $("button[data-action=next]").click();
    await flush();
    const modes = ["HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"];
    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "departures",
      arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3, modes, pageCursor: "LATER|1791864300" },
    });
    expect(document.querySelector("h3")).toBeNull();

    app.answer(sncfBoard());
    $("button[data-action=previous]").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: expect.objectContaining({ modes }) });
  });

  it("keeps the generic board at a French stop without trains", async () => {
    const app = await loadView("departures");
    const data = sncfBoard();
    data.stopTimes.forEach((st) => (st.mode = "BUS"));
    await app.toolResult({ stopId: "S1" }, data);

    expect(document.querySelector("ol.sncf-board")).toBeNull();
    expect(rows()).toHaveLength(3);
  });

  it("pages and switches to the arrivals, with the arguments of the call", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1", count: 3 }, board());

    app.answer({ ...board(), previousPageCursor: undefined, nextPageCursor: undefined });
    $("button[data-action=next]").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3, pageCursor: "LATER|1791864300" } });
    expect($<HTMLButtonElement>("button[data-action=next]").disabled).toBe(true);

    app.answer({ ...board(), arriveBy: true, stopTimes: [] });
    $("button[data-action=arrivals]").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3, arriveBy: true } });
    expect($("#subtitle").textContent).toBe("Arrivals");
    expect($("#content").textContent).toContain("No arrival in this period.");

    app.answer(new Error("MOTIS error: unknown stop"));
    $("button[data-action=departures]").click();
    await flush();
    expect($("#status").textContent).toBe("The request failed (MOTIS error: unknown stop)");
    expect($("#status").dataset.kind).toBe("error");
  });

  describe("destination", () => {
    const destination = () => $<HTMLSelectElement>("select[data-action=via]");
    const options = () => [...destination().options].map((o) => o.textContent);
    const choose = async (value: string) => {
      destination().value = value;
      destination().dispatchEvent(new Event("change"));
      await flush();
    };

    it("loads the station chosen in the board only, without the status bar moving the view, the list keeping the focus", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", count: 3 }, board());
      await flush();
      let answer: (value: unknown) => void = () => undefined;
      app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
      destination().focus();
      void choose("Bruxelles Midi");

      expect($("#status").hidden).toBe(true);
      expect($(".tab-panel").getAttribute("aria-busy")).toBe("true");
      const through = board();
      through.stopTimes = [through.stopTimes[1]];
      answer({ content: [], structuredContent: through });
      await flush();
      expect(rows()).toHaveLength(1);
      expect($(".tab-panel").hasAttribute("aria-busy")).toBe(false);
      expect(document.activeElement).toBe(destination());
    });

    it("loads the later departures in the board only, without the status bar moving the view", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", count: 3 }, board());
      await flush();
      let answer: (value: unknown) => void = () => undefined;
      app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
      $<HTMLButtonElement>("button[data-action=next]").focus();
      $("button[data-action=next]").click();

      expect($("#status").hidden).toBe(true);
      expect($(".tab-panel").getAttribute("aria-busy")).toBe("true");
      answer({ content: [], structuredContent: board() });
      await flush();
      expect($(".tab-panel").hasAttribute("aria-busy")).toBe(false);
      expect(document.activeElement).toBe($("button[data-action=next]"));
    });

    it("loads the arrivals in the board only, without the status bar moving the view", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", count: 3 }, board());
      await flush();
      let answer: (value: unknown) => void = () => undefined;
      app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
      $("button[data-action=arrivals]").click();

      expect($("#status").hidden).toBe(true);
      expect($(".tab-panel").getAttribute("aria-busy")).toBe("true");
      answer({ content: [], structuredContent: { ...board(), arriveBy: true } });
      await flush();
      expect($(".tab-panel").hasAttribute("aria-busy")).toBe(false);
      expect($("button[data-action=arrivals]").getAttribute("aria-pressed")).toBe("true");
    });

    it("lists the stations served by the departures, and shows only the trains through the one chosen", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", count: 3 }, board());

      // their stops, the headsign of a departure without them
      expect(options()).toEqual(["All destinations", "Bruxelles Midi", "Lyon Perrache", "Paris Gare de Lyon Hall 1 - 2"]);
      expect(destination().getAttribute("aria-label")).toBe("Destination");

      const through = board();
      through.stopTimes = [through.stopTimes[1]];
      app.answer(through);
      await choose("Bruxelles Midi");
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3, via: "Bruxelles Midi" } });
      expect(rows()).toHaveLength(1);
      // the stations of the other departures are still there to choose
      expect(options()).toHaveLength(4);
      expect(destination().value).toBe("Bruxelles Midi");

      // the pages keep the station
      app.answer(through);
      $("button[data-action=next]").click();
      await flush();
      expect(app.callServerTool).toHaveBeenLastCalledWith({
        name: "departures",
        arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3, via: "Bruxelles Midi", pageCursor: "LATER|1791864300" },
      });

      app.answer({ ...through, stopTimes: [] });
      await choose("Lyon Perrache");
      expect($("#content").textContent).toContain("No train via Lyon Perrache in the next departures.");

      app.answer(board());
      await choose("");
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3 } });
      expect(rows()).toHaveLength(3);
    });

    it("chooses again among the origins of the arrivals", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer(board());
      await choose("Lyon Perrache");

      const arrivals = board();
      arrivals.arriveBy = true;
      arrivals.stopTimes = arrivals.stopTimes.map((st) => ({ ...st, stops: [{ name: "Marseille Saint-Charles" }] }));
      app.answer(arrivals);
      $("button[data-action=arrivals]").click();
      await flush();
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: true } });
      expect(options()).toEqual(["All origins", "Marseille Saint-Charles"]);
      expect(destination().value).toBe("");
    });

    it("shows the station asked by the model as chosen, and keeps it in the tabs of the station", async () => {
      const app = await loadView("departures");
      const result = station();
      result.stopTimes = [result.stopTimes[0]];
      app.answer(result);
      await app.toolResult({ stopId: "IDFM:73626", via: "Dijon" }, result);
      await flush();

      expect(destination().value).toBe("Dijon");
      expect(options()).toEqual(["All destinations", "Dijon", "Lyon Perrache"]);
      expect(app.callServerTool).toHaveBeenLastCalledWith({
        name: "departures",
        arguments: expect.objectContaining({ stopId: "IDFM:73626", station: true, via: "Dijon", lines: ["TGV INOUI"] }),
      });
    });

    it("lists the stations of the departures of the tab only, the station chosen left with its tab", async () => {
      const app = await loadView("departures");
      const longDistance = sncfBoard();
      longDistance.stopTimes = [longDistance.stopTimes[0]];
      longDistance.stopTimes[0].stops = [{ name: "Lyon Perrache" }];
      app.answer(longDistance);
      await app.toolResult({ stopId: "IDFM:73626" }, station());
      await flush();
      app.answer({ ...longDistance, stopTimes: longDistance.stopTimes });
      await choose("Lyon Perrache");

      const rer = sncfBoard();
      rer.stopTimes = [{ ...rer.stopTimes[0], mode: "REGIONAL_RAIL", line: "A", agency: "RER", stops: [{ name: "Marne-la-Vallée Chessy" }] }];
      app.answer(rer);
      tabs()[1].click();
      await flush();
      expect(app.callServerTool).toHaveBeenLastCalledWith({
        name: "departures",
        arguments: expect.not.objectContaining({ via: expect.anything() }),
      });
      expect(options()).toEqual(["All destinations", "Marne-la-Vallée Chessy"]);
      expect(destination().value).toBe("");

      app.answer(longDistance);
      tabs()[0].click();
      await flush();
      // the trains of the tab in the first result, without the stations of the RER
      expect(options()).toEqual(["All destinations", "Bruxelles Midi", "Lyon Perrache", "Paris Gare de Lyon Hall 1 - 2"]);
    });

    it("lists a station once, whatever its spelling in the feeds", async () => {
      const app = await loadView("departures");
      const result = board();
      result.stopTimes[0].stops = [{ name: "Lyon-Part-Dieu" }, { name: "Lyon Perrache" }];
      result.stopTimes[1].stops = [{ name: "Lyon Part Dieu" }, { name: "Lyon Perrache" }];
      result.stop.name = "Paris Gare de Lyon";
      await app.toolResult({ stopId: "S1" }, result);

      expect(options()).toEqual(["All destinations", "Lyon Perrache", "Lyon-Part-Dieu", "Paris Gare de Lyon Hall 1 - 2"]);
    });

    it("leaves out the station of the board, and the choice when no station is known", async () => {
      const app = await loadView("departures");
      const result = board();
      result.stopTimes = [{ ...result.stopTimes[0], stops: [{ name: "Lyon Part-Dieu" }] }];
      await app.toolResult({ stopId: "S1" }, result);

      expect(document.querySelector("select[data-action=via]")).toBeNull();
    });
  });

  it("refreshes the board from now, on the first page of its direction", async () => {
    const app = await loadView("departures");
    expect($("#refresh").hidden).toBe(true);
    await app.toolResult({ stopId: "S1", count: 3, time: "2026-10-12T08:00:00+02:00" }, board());
    expect($("#refresh").hidden).toBe(false);
    app.answer({ ...board(), arriveBy: true });
    $("button[data-action=arrivals]").click();
    await flush();
    app.answer({ ...board(), arriveBy: true });
    $("button[data-action=next]").click();
    await flush();

    let answer: (value: unknown) => void = () => undefined;
    app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
    $("#refresh").click();
    expect($("#refresh").getAttribute("aria-busy")).toBe("true");
    // one refresh at a time
    $("#refresh").click();
    expect(app.callServerTool).toHaveBeenCalledTimes(3);
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", count: 3, arriveBy: true } });

    answer({ content: [], structuredContent: { ...board(), arriveBy: true, stopTimes: [] } });
    await flush();
    expect($("#refresh").hasAttribute("aria-busy")).toBe(false);
    expect($("#content").textContent).toContain("No arrival in this period.");

    app.answer(new Error("MOTIS error: unknown stop"));
    $("#refresh").click();
    await flush();
    expect($("#status").textContent).toBe("The request failed (MOTIS error: unknown stop)");
    expect($("#refresh").hasAttribute("aria-busy")).toBe(false);
  });

  describe("automatic refresh", () => {
    beforeEach(() => vi.useFakeTimers({ now: new Date("2026-10-12T10:00:00Z"), toFake: ["Date", "setInterval", "clearInterval"] }));

    /** The board a minute later: the first train 5 min late. */
    function later(): DeparturesResult {
      const data = board();
      data.stopTimes[0].time = "2026-10-12T21:21:00Z";
      return data;
    }

    it("loads again the board from now every minute, without a loading status", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      expect(rows()[0]).toContain("+3");

      vi.advanceTimersByTime(45_000);
      expect(app.callServerTool).not.toHaveBeenCalled();

      let answer: (value: unknown) => void = () => undefined;
      app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
      vi.advanceTimersByTime(15_000);
      expect(app.callServerTool).toHaveBeenCalledExactlyOnceWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1" } });
      expect($("#status").textContent).toBe("");
      // one refresh at a time
      vi.advanceTimersByTime(15_000);
      expect(app.callServerTool).toHaveBeenCalledTimes(1);

      answer({ content: [], structuredContent: later() });
      await flush();
      expect(rows()[0]).toContain("+5");
      // a minute after the board loaded again
      vi.advanceTimersByTime(45_000);
      expect(app.callServerTool).toHaveBeenCalledTimes(1);
      app.answer(later());
      vi.advanceTimersByTime(15_000);
      expect(app.callServerTool).toHaveBeenCalledTimes(2);
    });

    it("keeps the board shown when it cannot be loaded again", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer(new Error("MOTIS error: timeout"));
      vi.advanceTimersByTime(60_000);
      await flush();
      expect($("#status").textContent).toBe("Data not refreshed: MOTIS error: timeout");
      expect($("#status").dataset.kind).toBe("warning");
      expect(rows()[0]).toContain("+3");
    });

    it("warns that the board is not refreshed when the servers are unavailable, in the language of the view", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.callServerTool.mockResolvedValueOnce({
        content: [{ type: "text", text: "Transitous servers overloaded, they asked to slow down: retry in 30 s" }],
        isError: true,
        _meta: { unavailable: { server: "Transitous", retryAfterSeconds: 30 } },
      });
      vi.advanceTimersByTime(60_000);
      await flush();
      expect($("#status").textContent).toBe("Data not refreshed: Transitous servers overloaded, retry in 30 s");
    });

    it("warns that the board is not refreshed when the network is lost, and no longer once refreshed", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.callServerTool.mockRejectedValueOnce(new Error("fetch error: Failed to fetch"));
      vi.advanceTimersByTime(60_000);
      await flush();
      expect($("#status").textContent).toBe("Data not refreshed: no network");
      expect($("#status").dataset.kind).toBe("warning");
      expect(rows()[0]).toContain("+3");

      app.answer(later());
      vi.advanceTimersByTime(60_000);
      await flush();
      expect($("#status").hidden).toBe(true);
      expect(rows()[0]).toContain("+5");
    });

    it("does not load again a board at a time asked, a later page or a view not seen", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", time: "2026-10-12T08:00:00+02:00" }, board());
      vi.advanceTimersByTime(120_000);
      expect(app.callServerTool).not.toHaveBeenCalled();

      await app.toolResult({ stopId: "S1" }, { ...board(), nextPageCursor: "p2" });
      app.answer(board());
      $("button[data-action=next]").click();
      await flush();
      vi.advanceTimersByTime(120_000);
      expect(app.callServerTool).toHaveBeenCalledTimes(1);

      // the board from now again (an earlier page is not): loaded again while the view is seen
      app.answer(board());
      $("#refresh").click();
      await flush();
      const visibility = vi.spyOn(document, "visibilityState", "get").mockReturnValue("hidden");
      vi.advanceTimersByTime(120_000);
      expect(app.callServerTool).toHaveBeenCalledTimes(2);
      visibility.mockReturnValue("visible");
      app.answer(board());
      document.dispatchEvent(new Event("visibilitychange"));
      expect(app.callServerTool).toHaveBeenCalledTimes(3);
      visibility.mockRestore();
    });

    it("leaves the board asked by the user while loading", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      let answer: (value: unknown) => void = () => undefined;
      app.callServerTool.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
      vi.advanceTimersByTime(60_000);

      app.answer({ ...board(), arriveBy: true });
      $("button[data-action=arrivals]").click();
      await flush();
      answer({ content: [], structuredContent: later() });
      await flush();
      expect($("button[data-action=arrivals]").getAttribute("aria-pressed")).toBe("true");
    });
  });

  it("refreshes the trip shown in place of the board, the board kept to go back to", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, board());
    const trip = fixture<TripResult>("trip");
    app.answer(trip);
    (document.querySelector("tr[data-index='0']") as HTMLElement).click();
    await flush();

    app.answer({ ...trip, itinerary: { ...trip.itinerary, legs: [{ ...trip.itinerary.legs[0], line: "TGV INOUI 6635" }] } });
    $("#refresh").click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "trip_details",
      arguments: { language: "en", tripId: "20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392" },
    });
    expect($("#title").textContent).toBe("TGV INOUI 6635 → Lyon Perrache");
    $("#back").click();
    expect($("#title").textContent).toBe("Lyon Part Dieu");
  });

  it("shows the mission code of a RER trip, the train going to its terminus", async () => {
    const app = await loadView("departures");
    const trip = fixture<TripResult>("trip");
    const [leg] = trip.itinerary.legs;
    Object.assign(leg, { mode: "REGIONAL_RAIL", line: "C", agency: "RER", headsign: "Juju", terminus: "Juvisy", trainNumber: "147205" });
    await app.toolResult({ tripId: "t" }, trip);

    expect($("#title").textContent).toBe("C JUJU → Juvisy");
    const mission = document.querySelector(".trip .mission")!;
    expect(mission.textContent).toBe("JUJU");
    expect(mission.getAttribute("title")).toBe("147205");
    expect(text(mission.parentElement!)).toBe("JUJU → Juvisy");
  });

  it("refreshes a trip result with the arguments of its call", async () => {
    const app = await loadView("departures");
    await app.toolResult({ tripId: "T1", realTimeTripId: "T2" }, fixture("trip"));
    app.answer(fixture("trip"));
    $("#refresh").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "trip_details", arguments: { language: "en", tripId: "T1", realTimeTripId: "T2" } });
  });

  it("asks the names of the stations in the language of the page, else of the call of the host", async () => {
    // Strasbourg: "Strasbourg Bahnhof" in the German feed, its name without language
    FakeApp.nextLocale = "fr-FR";
    const app = await loadView("departures");
    app.answer(data());
    await app.toolResult({ stop: "Strasbourg" }, data());
    $("#refresh").click();
    await flush();
    const languages = () => app.callServerTool.mock.calls.map(([call]) => (call as { arguments: Record<string, unknown> }).arguments.language);
    expect(languages()).not.toHaveLength(0);
    expect(new Set(languages())).toEqual(new Set(["fr"]));
    // the page has its own language: not in what the view shares
    expect(JSON.stringify(app.updateModelContext.mock.calls)).not.toContain('"language"');

    app.callServerTool.mockClear();
    await app.toolResult({ stop: "Strasbourg", language: "de" }, data());
    $("#refresh").click();
    await flush();
    expect(new Set(languages())).toEqual(new Set(["de"]));
  });

  it("opens a trip from the board, and goes back", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, board());
    const trip = fixture<TripResult>("trip");
    trip.itinerary.legs[0].intermediateStops![0].departure = "2026-10-12T19:30:00Z";
    app.answer(trip);

    (document.querySelector("tr[data-index='0']") as HTMLElement).click();
    await flush();

    expect(app.callServerTool).toHaveBeenLastCalledWith({
      name: "trip_details",
      arguments: { language: "en", tripId: "20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392" },
    });
    expect($("#title").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");
    expect($("#subtitle").textContent).toBe("Mon 12 Oct · 2 h 24 · SNCF VOYAGEURS");
    const stops = [...document.querySelectorAll("li.stop")].map((li) => li.textContent!.replace(/\s+/g, " ").trim());
    expect(stops).toHaveLength(5);
    expect(stops[0]).toMatch(/^\d\d:\d\d Paris Gare de Lyon Hall 1 - 2$/);
    expect(stops.at(-1)).toMatch(/Lyon Perrache$/);

    $("#back").click();
    expect($("#title").textContent).toBe("Lyon Part Dieu");
  });

  it("goes back to the board with the browser, in a chat keeping the trip in its history", async () => {
    const app = await loadView("departures");
    const depths = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/back"]);
    app.onhostcontextchanged?.({ "errance/history": true });
    await app.toolResult({ stopId: "S1" }, board());
    expect(depths()).toEqual([]);
    const openTrip = async () => {
      app.answer(fixture<TripResult>("trip"));
      (document.querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();
    };

    await openTrip();
    expect(depths()).toEqual([1]);
    app.onhostcontextchanged?.({ "errance/back": 0 });
    expect($("#title").textContent).toBe("Lyon Part Dieu");
    // known by the chat already
    expect(depths()).toEqual([1]);

    await openTrip();
    $("#back").click();
    expect($("#title").textContent).toBe("Lyon Part Dieu");
    expect(depths()).toEqual([1, 1, 0]);
  });

  it("does not tell its trips to a host without history", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, board());
    app.answer(fixture<TripResult>("trip"));
    (document.querySelector("tr[data-index='0']") as HTMLElement).click();
    await flush();
    expect(app.updateModelContext).not.toHaveBeenCalled();
  });

  it("shows the station of the board in bold in the stops of the trip, whatever its id in the feed of the trip", async () => {
    const app = await loadView("departures");
    // the board of Lyon Part Dieu from the Renfe feed, the trip from the SNCF one
    await app.toolResult({ stopId: "S1" }, board());
    app.answer(fixture<TripResult>("trip"));
    (document.querySelector("tr[data-index='0']") as HTMLElement).click();
    await flush();

    expect([...document.querySelectorAll("li.stop.board-stop .name")].map(text)).toEqual(["Lyon Part Dieu"]);
  });

  it("shows the station of the board in bold at the time of the departure, for a trip through it twice", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, board());
    const trip = fixture<TripResult>("trip");
    const leg = trip.itinerary.legs[0];
    // the first stop renamed Lyon Part Dieu too, left before the departure of the board (21:16)
    leg.from.name = "Lyon Part Dieu";
    app.answer(trip);
    (document.querySelector("tr[data-index='0']") as HTMLElement).click();
    await flush();

    const stops = [...document.querySelectorAll("li.stop")];
    expect(stops.map((li) => li.classList.contains("board-stop"))).toEqual([false, false, false, true, false]);
  });

  it("shows no station in bold for a trip asked without a board", async () => {
    const app = await loadView("departures");
    await app.toolResult({ tripId: "t" }, fixture("trip"));

    expect(document.querySelector("li.stop.board-stop")).toBeNull();
  });

  describe("position of the train", () => {
    async function tripAt(now: string): Promise<Element[]> {
      vi.useFakeTimers({ toFake: ["Date"] });
      vi.setSystemTime(new Date(now));
      const app = await loadView("departures");
      await app.toolResult({ tripId: "t" }, fixture("trip"));
      return [...document.querySelectorAll("ol.timeline > li")];
    }
    const shape = (items: Element[]) =>
      items.map((li) => (li.classList.contains("between") ? "train" : li.querySelector(".vehicle") ? "stop+train" : "stop"));

    it("is between two stops while running", async () => {
      try {
        // left Le Creusot at 20:23, at Mâcon at 20:41
        expect(shape(await tripAt("2026-10-12T20:30:00Z"))).toEqual(["stop", "stop", "train", "stop", "stop", "stop"]);
        expect($("li.between .vehicle").getAttribute("aria-label")).toBe("Current position of the train");
      } finally {
        vi.useRealTimers();
      }
    });

    it("is at a stop between its arrival and its departure", async () => {
      try {
        // at Lyon Part Dieu from 21:10 to 21:16
        expect(shape(await tripAt("2026-10-12T21:12:00Z"))).toEqual(["stop", "stop", "stop", "stop+train", "stop"]);
      } finally {
        vi.useRealTimers();
      }
    });

    it("moves every minute, the rest of the timeline left as it is", async () => {
      vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] });
      try {
        vi.setSystemTime(new Date("2026-10-12T20:30:00Z"));
        const app = await loadView("departures");
        await app.toolResult({ tripId: "t" }, fixture("trip"));
        const stops = [...document.querySelectorAll("li.stop")];
        const items = () => [...document.querySelectorAll("ol.timeline > li")];
        expect(shape(items())).toEqual(["stop", "stop", "train", "stop", "stop", "stop"]);

        // at Mâcon from 20:41 to 20:44
        vi.advanceTimersByTime(12 * 60_000);
        expect(shape(items())).toEqual(["stop", "stop", "stop+train", "stop", "stop"]);
        expect([...document.querySelectorAll("li.stop")]).toEqual(stops);
        expect(document.querySelectorAll(".vehicle")).toHaveLength(1);
        expect(getComputedStyle(stops[2].querySelector(".dot")!).display).toBe("none");
      } finally {
        vi.useRealTimers();
      }
    });

    it("is not shown before the departure or after the arrival", async () => {
      try {
        await tripAt("2026-10-12T18:00:00Z");
        expect(document.querySelector(".vehicle")).toBeNull();
        await tripAt("2026-10-12T21:30:00Z");
        expect(document.querySelector(".vehicle")).toBeNull();
      } finally {
        vi.useRealTimers();
      }
    });
  });

  it("strikes out the scheduled time of each stop of a trip late or early, before the actual one", async () => {
    const app = await loadView("departures");
    const trip = fixture<TripResult>("trip");
    const leg = trip.itinerary.legs[0];
    const shift = (at: string | null | undefined, minutes: number) => (at ? new Date(Date.parse(at) + minutes * 60_000).toISOString() : at);
    // 3 min early from the start, then on time again from the third stop
    [leg.from, ...leg.intermediateStops!, leg.to].forEach((stop, i) => {
      const minutes = i < 2 ? -3 : 0;
      Object.assign(stop, { departure: shift(stop.scheduledDeparture, minutes), arrival: shift(stop.scheduledArrival, minutes) });
    });
    await app.toolResult({ tripId: "t" }, trip);

    const times = [...document.querySelectorAll("li.stop .time")];
    expect(times.map((time) => time.querySelector("s.scheduled-time") !== null)).toEqual([true, true, false, false, false]);
    expect(times[0].textContent).toMatch(/^\d\d:\d\d \d\d:\d\d$/);
    expect(document.querySelector("li.stop .delay")).toBeNull();
  });

  it("shows a trip result without a board to go back to", async () => {
    const app = await loadView("departures");
    await app.toolResult({ tripId: "t" }, fixture("trip"));

    expect($("#title").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");
    expect($("#back").hidden).toBe(true);
  });

  it("reports the failures of the calls of the view in its language", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, board());

    app.callServerTool.mockRejectedValueOnce(new Error("fetch error: Failed to fetch"));
    $("#refresh").click();
    await flush();
    expect($("#status").textContent).toBe("Server unreachable: check the network connection");
    expect($("#status").dataset.kind).toBe("error");

    const online = vi.spyOn(navigator, "onLine", "get").mockReturnValue(false);
    app.callServerTool.mockRejectedValueOnce(new Error("fetch error: Failed to fetch"));
    $("#refresh").click();
    await flush();
    expect($("#status").textContent).toBe("No network: the request did not go through");
    online.mockRestore();

    app.callServerTool.mockResolvedValueOnce({
      content: [{ type: "text", text: "Transitous servers unreachable or invalid response: retry in a moment" }],
      isError: true,
      _meta: { unavailable: { server: "Transitous" } },
    });
    $("#refresh").click();
    await flush();
    expect($("#status").textContent).toBe("Transitous servers unavailable, retry in a moment");

    app.callServerTool.mockResolvedValueOnce({
      content: [{ type: "text", text: "Rate limit of the server reached (60 tool calls a minute): retry in 40 seconds" }],
      isError: true,
      _meta: { rateLimited: { retryAfterSeconds: 40 } },
    });
    $("#refresh").click();
    await flush();
    expect($("#status").textContent).toBe("Too many requests, retry in 40 s");
  });

  it("reports the tool errors and cancellations of the host", async () => {
    const app = await loadView("departures");

    app.ontoolresult?.({ content: [{ type: "text", text: "MOTIS error: unknown stop" }], isError: true });
    expect($("#status").textContent).toBe("The request failed (MOTIS error: unknown stop)");
    app.ontoolresult?.({ content: [{ type: "text", text: "plain text" }] });
    expect($("#status").textContent).toBe("plain text");
    app.ontoolcancelled?.();
    expect($("#status").textContent).toBe("Cancelled");
  });

  it("toggles fullscreen, and leaves it with Escape", async () => {
    const app = await loadView("departures");

    $("#fullscreen").click();
    await flush();
    expect(app.requestDisplayMode).toHaveBeenLastCalledWith({ mode: "fullscreen" });
    expect(document.documentElement.dataset.displayMode).toBe("fullscreen");

    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape" }));
    await flush();
    expect(document.documentElement.dataset.displayMode).toBe("inline");

    app.requestDisplayMode.mockRejectedValueOnce(new Error("not supported"));
    $("#fullscreen").click();
    await flush();
    expect(document.documentElement.dataset.displayMode).toBe("inline");
  });

  it("follows the host context changes", async () => {
    const app = await loadView("departures");

    app.onhostcontextchanged?.({ theme: "light", availableDisplayModes: ["inline"], displayMode: "inline" });

    expect(document.documentElement.dataset.theme).toBe("light");
    expect($("#fullscreen").hidden).toBe(true);
    expect(document.body.style.padding).toBe("1px 2px 3px 4px");
  });

  it("reports a failed connection to the host", async () => {
    FakeApp.failNextConnection = true;
    await loadView("departures");
    await flush();

    expect($("#status").textContent).toBe("Connection to the host failed: Error: no host");
  });

  describe("fullscreen", () => {
    const columns = () => [...document.querySelectorAll(".board-column")];
    const fullscreen = async (app: FakeApp, mode: "fullscreen" | "inline") => {
      app.onhostcontextchanged?.({ displayMode: mode });
      await flush();
    };

    it("shows the departures and the arrivals side by side, paging both", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      const arrivals = { ...board(), arriveBy: true, previousPageCursor: "EARLIER|arrivals", nextPageCursor: "LATER|arrivals" };
      app.answer(arrivals);

      await fullscreen(app, "fullscreen");

      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: true } });
      expect(columns().map((c) => text(c.querySelector(".board-head")!))).toEqual(["Departures", "Arrivals"]);
      expect($("#subtitle").textContent).toMatch(/^Departures · Arrivals · /);
      expect(document.querySelector("button[data-action=arrivals]")).toBeNull();
      expect($(".clock").textContent).toMatch(/^\d\d:\d\d$/);

      // the other board is asked first
      app.answer(arrivals, board());
      $("button[data-action=next]").click();
      await flush();
      expect(app.callServerTool).toHaveBeenCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: true, pageCursor: "LATER|arrivals" } });
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", pageCursor: "LATER|1791864300" } });

      await fullscreen(app, "inline");
      expect(columns()).toHaveLength(0);
      expect($("#subtitle").textContent).toMatch(/^Departures · /);
      expect(document.querySelector("button[data-action=arrivals]")).not.toBeNull();
    });

    it("shows one board at a time on a phone, a button switching them without asking them again", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      const calls = app.callServerTool.mock.calls.length;
      const boards = $(".boards");
      expect(boards.dataset.shown).toBe("departures");
      expect(columns().map((c) => (c as HTMLElement).dataset.direction)).toEqual(["departures", "arrivals"]);
      expect($("button[data-board-switch=departures]").getAttribute("aria-pressed")).toBe("true");

      $("button[data-board-switch=arrivals]").click();
      expect(boards.dataset.shown).toBe("arrivals");
      expect($("button[data-board-switch=arrivals]").getAttribute("aria-pressed")).toBe("true");
      expect($("button[data-board-switch=departures]").getAttribute("aria-pressed")).toBe("false");
      expect(app.callServerTool.mock.calls.length).toBe(calls);

      // kept when the boards are drawn again
      app.answer(board(), { ...board(), arriveBy: true });
      $("button[data-action=next]").click();
      await flush();
      expect($(".boards").dataset.shown).toBe("arrivals");
      $("button[data-board-switch=departures]").click();
    });

    it("filters the departures by the destination chosen, even entered from the arrivals", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", arriveBy: true }, { ...board(), arriveBy: true });
      await flush();
      app.answer(board());
      await fullscreen(app, "fullscreen");
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: false } });
      const destination = $<HTMLSelectElement>("select[data-action=via]");
      expect(destination.options[0].textContent).toBe("All destinations");

      const through = board();
      through.stopTimes = [through.stopTimes[1]];
      app.answer(through);
      destination.value = "Bruxelles Midi";
      destination.dispatchEvent(new Event("change"));
      await flush();

      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: false, via: "Bruxelles Midi" } });
      expect(columns().map((c) => text(c.querySelector(".board-head")!))).toEqual(["Departures", "Arrivals"]);
      expect(columns().map((c) => c.querySelectorAll("[data-index]").length)).toEqual([1, 3]);
    });

    it("shows back the arrivals left, with their origin, once back inline", async () => {
      const app = await loadView("departures");
      const arrivals = { ...board(), arriveBy: true };
      arrivals.stopTimes = [arrivals.stopTimes[0]];
      await app.toolResult({ stopId: "S1", arriveBy: true, via: "Lyon Perrache" }, arrivals);
      await flush();
      // the arrivals of all the origins beside the departures
      app.answer(board(), { ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: true } });
      expect(columns().map((c) => c.querySelectorAll("[data-index]").length)).toEqual([3, 3]);

      await fullscreen(app, "inline");
      expect($("button[data-action=arrivals]").getAttribute("aria-pressed")).toBe("true");
      expect($<HTMLSelectElement>("select[data-action=via]").value).toBe("Lyon Perrache");
      expect(rows()).toHaveLength(1);
    });

    it("opens a trip beside the boards, and in place of the board once back inline", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      const trip = { ...fixture<TripResult>("trip"), tripId: board().stopTimes[0].tripId };
      app.answer(trip);

      const boards = $(".boards");
      (columns()[1].querySelector("tr[data-index='0']") as HTMLElement).click();
      // loading in the panel, without the status bar above the boards
      expect($(".trip-panel").getAttribute("aria-busy")).toBe("true");
      expect($("#status").hidden).toBe(true);
      await flush();

      expect($(".trip-panel strong").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");
      // the boards are left as they are: only the panel and the departure of the trip change
      expect(boards.isConnected).toBe(true);
      expect(boards.style.gridTemplateColumns).toBe("minmax(0px, 1fr) minmax(0px, 1fr) minmax(260px, 340px)");
      expect($("#title").textContent).toBe("Lyon Part Dieu");
      expect(document.querySelectorAll("tr.open")).toHaveLength(2);

      $("button[data-action=close-trip]").click();
      expect(document.querySelector(".trip-panel")).toBeNull();
      expect(document.querySelectorAll("tr.open")).toHaveLength(0);
      expect(boards.isConnected).toBe(true);

      app.answer(new Error("MOTIS error: unknown trip"));
      (columns()[0].querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();
      expect(document.querySelector(".trip-panel")).toBeNull();
      expect($("#status").textContent).toBe("The request failed (MOTIS error: unknown trip)");

      app.answer(trip);
      (columns()[0].querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();
      await fullscreen(app, "inline");
      expect($("#title").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");
      expect($("#back").hidden).toBe(false);

      // the trip of the panel refreshed in place of the board
      app.answer(trip);
      $("#refresh").click();
      await flush();
      expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "trip_details", arguments: { language: "en", tripId: trip.tripId } });
    });

    it("closes the trip panel with the browser, in a chat keeping it in its history", async () => {
      const app = await loadView("departures");
      const depths = () => app.updateModelContext.mock.calls.map(([params]) => params.structuredContent?.["errance/back"]);
      app.onhostcontextchanged?.({ "errance/history": true });
      await app.toolResult({ stopId: "S1" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      const openTrip = async (index: number) => {
        app.answer(fixture<TripResult>("trip"));
        (columns()[0].querySelector(`tr[data-index='${index}']`) as HTMLElement).click();
        await flush();
      };

      await openTrip(0);
      // another train in the same panel: one entry for both
      await openTrip(2);
      expect(depths()).toEqual([1]);
      app.onhostcontextchanged?.({ "errance/back": 0 });
      expect(document.querySelector(".trip-panel")).toBeNull();
      expect(columns()).toHaveLength(2);
      expect(depths()).toEqual([1]);

      await openTrip(0);
      $("button[data-action=close-trip]").click();
      expect(depths()).toEqual([1, 1, 0]);

      // back inline, the trip takes the place of the board: the same entry
      await openTrip(0);
      await fullscreen(app, "inline");
      expect($("#back").hidden).toBe(false);
      expect(depths()).toEqual([1, 1, 0, 1]);
      app.onhostcontextchanged?.({ "errance/back": 0 });
      expect($("#title").textContent).toBe("Lyon Part Dieu");
    });

    it("brings the trip panel into view, above the boards on a phone, when a departure lower down is clicked", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      const scrolled: Element[] = [];
      Element.prototype.scrollIntoView = function (this: Element) {
        scrolled.push(this);
      };
      try {
        app.answer({ ...fixture<TripResult>("trip"), tripId: board().stopTimes[2].tripId });
        (columns()[0].querySelector("tr[data-index='2']") as HTMLElement).click();
        await flush();
        expect(scrolled.map((e) => e.className)).toEqual(["trip-panel"]);
      } finally {
        delete (Element.prototype as Partial<Element>).scrollIntoView;
      }
    });

    it("refreshes both boards and the trip of the panel", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1", time: "2026-10-12T08:00:00+02:00" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      const trip = { ...fixture<TripResult>("trip"), tripId: board().stopTimes[0].tripId };
      app.answer(trip);
      (columns()[0].querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();
      app.callServerTool.mockClear();

      app.answer(board(), { ...board(), arriveBy: true }, trip);
      $("#refresh").click();
      await flush();

      expect(app.callServerTool.mock.calls.map(([call]) => call)).toEqual([
        { name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1" } },
        { name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: true } },
        { name: "trip_details", arguments: { language: "en", tripId: board().stopTimes[0].tripId } },
      ]);
      expect(columns()).toHaveLength(2);
      expect($(".trip-panel strong").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");
      // the clock left of all the buttons of the header, the local time of the station in its tooltip
      expect($(".clock").previousElementSibling?.className).toBe("titles");
      expect($(".clock").title).toBe("Local time in Lyon Part Dieu");
    });

    it("loads again both boards from now and the trip of the panel every minute, drawn at once", async () => {
      vi.useFakeTimers({ now: new Date("2026-10-12T10:00:00Z"), toFake: ["Date", "setInterval", "clearInterval"] });
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      const trip = { ...fixture<TripResult>("trip"), tripId: board().stopTimes[0].tripId };
      app.answer(trip);
      (columns()[0].querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();
      app.callServerTool.mockClear();

      const late = board();
      late.stopTimes[0].time = "2026-10-12T21:21:00Z";
      app.answer(late, { ...board(), arriveBy: true }, trip);
      vi.advanceTimersByTime(60_000);
      await flush();

      expect(app.callServerTool.mock.calls.map(([call]) => call)).toEqual([
        { name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1" } },
        { name: "departures", arguments: { language: "en", stop: "Lyon Part Dieu", stopId: "S1", arriveBy: true } },
        { name: "trip_details", arguments: { language: "en", tripId: board().stopTimes[0].tripId } },
      ]);
      expect(columns()).toHaveLength(2);
      expect(text(columns()[0].querySelector("tr[data-index='0']")!)).toContain("+5");
      expect($(".trip-panel strong").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");
    });

    it("draws the other board again on its own when it comes after the board", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer({ ...board(), arriveBy: true });
      await fullscreen(app, "fullscreen");
      let answerOpposite!: (result: unknown) => void;
      app.callServerTool.mockImplementationOnce(() => new Promise((resolve) => (answerOpposite = resolve)));
      app.answer(board());

      $("button[data-action=next]").click();
      await flush();
      const departures = columns()[0];
      answerOpposite({ content: [], structuredContent: { ...board(), arriveBy: true, stopTimes: [] } });
      await flush();

      expect(departures.isConnected).toBe(true);
      expect(columns()[1].textContent).toContain("No arrival in this period.");
      app.answer(fixture("trip"));
      (departures.querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();
      expect(document.querySelector(".trip-panel")).not.toBeNull();
      await fullscreen(app, "inline");
    });

    it("shows a trip opened inline, and the boards side by side once back to the board", async () => {
      const app = await loadView("departures");
      await app.toolResult({ stopId: "S1" }, board());
      app.answer(fixture("trip"));
      (document.querySelector("tr[data-index='0']") as HTMLElement).click();
      await flush();

      await fullscreen(app, "fullscreen");
      expect($("#title").textContent).toBe("TGV INOUI 6633 → Lyon Perrache");

      app.answer({ ...board(), arriveBy: true });
      $("#back").click();
      await flush();
      expect(columns()).toHaveLength(2);
      await fullscreen(app, "inline");
    });
  });
});

describe("departures view in French", () => {
  it("uses the locale of the host for the static texts, the board and the dates", async () => {
    FakeApp.nextLocale = "fr-FR";
    const app = await loadView("departures");
    await Promise.resolve();
    expect(document.documentElement.lang).toBe("fr");
    expect($("#title").textContent).toBe("Départs");
    expect($("#fullscreen").title).toBe("Plein écran");
    expect($("#status").textContent).toBe("Chargement…");

    await app.toolResult({ stopId: "S1", count: 3 }, board());
    expect($("#subtitle").textContent).toMatch(/^Départs · lun\. 12 oct\.$/);
    expect(rows()[0]).toContain("voie 4");
    expect(rows()[1]).toContain("supprimé");
    expect($("button[data-action=arrivals]").textContent).toBe("Arrivées");
    expect($("button[data-action=next]").textContent).toBe("Plus tard");
  });

  it("marks the departures with service alerts, and lists those of the board under a banner", async () => {
    const app = await loadView("departures");
    const result = board();
    result.alerts = [{ header: "Grève" }, { header: "Ligne interrompue", effect: "NO_SERVICE" }, { header: "Not on the board" }];
    result.stopTimes[0].alerts = [0];
    result.stopTimes[2].alerts = [0, 1];
    await app.toolResult({}, result);

    const marks = [...document.querySelectorAll("tr[data-index]")].map((row) => row.querySelector(".alert-mark"));
    // the alert of several departures is marked on their rows and under the banner
    expect(marks.map((m) => m?.getAttribute("title") ?? null)).toEqual(["Grève", null, "Grève"]);
    expect(text($(".alert-banner > summary"))).toBe("Service alerts (1)");
    expect([...document.querySelectorAll(".alert-banner .alert")].map(text)).toEqual(["6633, 6602 — Grève"]);
    // the alert of a single departure is under its row
    const lines = [...document.querySelectorAll("tr[data-index]")].map((row) => row.querySelector(".alert-line"));
    expect(lines.map((l) => (l ? text(l) : null))).toEqual([null, null, "Ligne interrompue"]);
    expect(lines[2]?.classList.contains("severe")).toBe(true);
  });

  it("marks the trains of a French station with service alerts", async () => {
    const app = await loadView("departures");
    const result = sncfBoard();
    result.alerts = [{ header: "Train court" }];
    result.stopTimes[1].alerts = [0];
    await app.toolResult({}, result);

    // the alert of a single train is under its row, not under the banner
    expect(trains().map((train) => train.querySelector(".alert-line")?.textContent ?? null)).toEqual([null, "Train court", null]);
    expect(document.querySelector(".alert-mark, .alert-banner")).toBeNull();
  });

  it("names the trains of the alerts of a few trains under the banner: the SNCF gives them the same header", async () => {
    const app = await loadView("departures");
    const result = sncfBoard();
    // a TGV coupled to another one at the station: the alert of both is on two rows
    result.stopTimes.push({ ...result.stopTimes[0], tripId: "coupled", line: "TGV INOUI 12526", trainNumber: undefined, alerts: [1] });
    result.alerts = [
      { header: "Votre train est retardé.", description: "Cause : maintenance à Perpignan." },
      { header: "Votre train est retardé.", description: "Cause : maintenance à Roissy." },
    ];
    result.stopTimes[0].alerts = [0];
    result.stopTimes[1].alerts = [1];
    result.stopTimes[2].alerts = [0];
    await app.toolResult({}, result);

    expect([...document.querySelectorAll(".alert-banner .alert summary")].map(text)).toEqual([
      "6633, 6602 — Votre train est retardé.",
      "9852, 12526 — Votre train est retardé.",
    ]);
  });

  it("lists the service alerts of a trip above its stops", async () => {
    const app = await loadView("departures");
    const trip = fixture<TripResult>("trip");
    trip.alerts = [{ header: "Travaux", description: "Arrêt reporté." }];
    trip.itinerary.legs.find((leg) => leg.tripId)!.alerts = [0];
    await app.toolResult({}, trip);

    expect([...document.querySelectorAll(".trip .alert")].map(text)).toEqual(["TravauxArrêt reporté."]);
    // A lone alert is unfolded already: nothing hints to click it.
    expect(document.querySelector<HTMLDetailsElement>(".trip .alert details")?.open).toBe(true);
  });
});


describe("departures view at a German station", () => {
  /** Board of Berlin Hbf: an ICE 3 min late on track 6, a cancelled RE 20, an S-Bahn, and a bus. */
  function dbBoard(): DeparturesResult {
    const data = fixture<DeparturesResult>("departures");
    data.stop = { ...data.stop, name: "Berlin Hbf", stopId: "de:11000:900003200", tz: "Europe/Berlin" };
    const [first, second, third] = data.stopTimes;
    data.stopTimes = [
      {
        ...first,
        line: "ICE 546",
        agency: "DB Fernverkehr AG",
        // with its category, as in the feed of the DB
        trainNumber: "ICE 546",
        realTime: true,
        time: "2026-10-12T21:19:00Z",
        track: "6",
        headsign: "Köln Hbf",
        stops: [
          { name: "Berlin-Spandau", time: "2026-10-12T21:30:00Z" },
          { name: "Köln Hbf", time: "2026-10-13T01:46:00Z" },
        ],
      },
      { ...second, mode: "REGIONAL_RAIL", line: "RE20", agency: "DB Regio AG Nordost", trainNumber: "018516", cancelled: true, track: "1", headsign: "Lübbenau, Bahnhof" },
      { ...third, mode: "SUBURBAN", line: "S3", agency: "S-Bahn Berlin GmbH", trainNumber: "3102", routeColor: "0066ad", track: "16", headsign: "S Spandau Bhf (Berlin)" },
      { ...third, mode: "BUS", line: "M41", agency: "Berliner Verkehrsbetriebe", tripId: "bus-m41", headsign: "Sonnenallee/Baumschulenstr.", track: "Pos. 2" },
    ];
    return data;
  }

  const trains = () => [...document.querySelectorAll<HTMLElement>("ol.db-board li.train")];

  it("shows the board of a German station like the timetables posted at its stations", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, dbBoard());

    expect(document.querySelector("ol.sncf-board")).toBeNull();
    expect($("ol.db-board").classList.contains("arrivals")).toBe(false);
    expect(trains().map(text)).toEqual([
      "23:16 ICE 546 Köln Hbf 03:46+3 min Berlin-Spandau 23:30 6",
      "05:50+1d RE 2018516 Lübbenau, Bahnhofcancelled 1",
      "06:04+1d S3 S Spandau Bhf (Berlin)scheduled 16",
    ]);
    // a regional line apart from its train number, without its leading zeros
    expect(trains()[1].querySelector(".nummer")!.textContent).toBe("18516");
    // the long-distance trains in red
    expect(trains().map((li) => li.classList.contains("fern"))).toEqual([true, false, false]);
    expect(trains()[1].classList.contains("deleted")).toBe(true);
    expect(trains()[0].querySelector(".verspaetung")!.getAttribute("title")).toBe("expected at 23:19");
    // the bus below the board, on the generic one
    expect($("h3").textContent).toBe("Other lines");
    expect(document.querySelector("tr[data-index='3']")).not.toBeNull();

    app.answer(fixture<TripResult>("trip"));
    trains()[2].click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "trip_details", arguments: { language: "en", tripId: dbBoard().stopTimes[2].tripId } });
  });

  it("shows once the number of a German train written in the name of its line", async () => {
    const app = await loadView("departures");
    const data = dbBoard();
    data.stopTimes = [{ ...data.stopTimes[1], mode: "REGIONAL_RAIL", line: "RE1 (4143)", trainNumber: "4143", train: { brand: "RE1 (4143)", number: "4143" } }];
    await app.toolResult({ stopId: "S1" }, data);
    expect(trains()[0].querySelector(".zug")!.textContent).toBe("RE 14143");
    expect(trains()[0].querySelector(".zug strong")!.textContent).toBe("RE 1");
  });

  it("shows the arrivals of a German station on a white timetable, with their origin", async () => {
    const app = await loadView("departures");
    const data = dbBoard();
    data.arriveBy = true;
    data.stopTimes[0].stops = [
      { name: "Köln Hbf", time: "2026-10-12T17:13:00Z" },
      { name: "Hannover Hbf", time: "2026-10-12T19:31:00Z" },
    ];
    await app.toolResult({ stopId: "S1", arriveBy: true }, data);

    expect($("ol.db-board").classList.contains("arrivals")).toBe(true);
    expect(text(trains()[0])).toBe("23:16 ICE 546 Köln Hbf 19:13+3 min Hannover Hbf 21:31 6");
  });

  it("shows only the trains of the later departures of a German station with other lines", async () => {
    const app = await loadView("departures");
    await app.toolResult({ stopId: "S1" }, dbBoard());

    app.answer(dbBoard());
    $("button[data-action=next]").click();
    await flush();
    expect(app.callServerTool).toHaveBeenLastCalledWith({ name: "departures", arguments: expect.objectContaining({ modes: expect.arrayContaining(["SUBURBAN"]) }) });
  });

  it("keeps the generic board at a German stop without trains", async () => {
    const app = await loadView("departures");
    const data = dbBoard();
    data.stopTimes.forEach((st) => (st.mode = "BUS"));
    await app.toolResult({ stopId: "S1" }, data);

    expect(document.querySelector("ol.db-board")).toBeNull();
    expect(document.querySelectorAll("tr[data-index]")).toHaveLength(4);
  });
});

describe("end of the trip on the board of a country", () => {
  const st = (stops: string[]) =>
    ({ headsign: "Köln Hbf", stops: stops.map((name, i) => ({ name, time: `2026-12-05T13:${10 + i}:00Z` })) }) as StopTimeDto;

  it("leaves out the stops of a blank name, as the image", () => {
    // an arrival: from its first stop with a name, not from its headsign (the station itself)
    expect(tripEnd(st([" ", "Mannheim Hbf", "", "Bonn Hbf"]), true)).toEqual({
      label: "Mannheim Hbf",
      time: "2026-12-05T13:11:00Z",
      via: [{ name: "Bonn Hbf", time: "2026-12-05T13:13:00Z" }],
    });
    // a departure whose last stop has no name: its headsign, without the time of that stop
    expect(tripEnd(st(["Bonn Hbf", " ", ""]), false)).toEqual({
      label: "Köln Hbf",
      time: undefined,
      via: [{ name: "Bonn Hbf", time: "2026-12-05T13:10:00Z" }],
    });
    // an arrival whose stops have no name: no origin, not its headsign (the station itself)
    expect(tripEnd(st([" ", ""]), true)).toEqual({ label: "", time: undefined, via: [] });
    // no stops: the headsign
    expect(tripEnd({ headsign: "Basel SBB" } as StopTimeDto, false)).toEqual({ label: "Basel SBB", time: undefined, via: [] });
  });
});

describe("departures view at the stations of the other countries with a board of their own", () => {
  /** Board of a station in [tz]: a long-distance train 5 min late, a cancelled one, a commuter line, and a bus. */
  function countryBoard(tz: string, name: string, trains: Partial<StopTimeDto>[]): DeparturesResult {
    const data = fixture<DeparturesResult>("departures");
    data.stop = { ...data.stop, name, tz };
    const [first, second, third] = data.stopTimes;
    data.stopTimes = [
      { ...first, ...trains[0], realTime: true, time: "2026-10-12T21:21:00Z", stops: [{ name: "Stop A", time: "2026-10-12T21:40:00Z" }, { name: trains[0].headsign!, time: "2026-10-12T23:00:00Z" }] },
      { ...second, ...trains[1], cancelled: true },
      { ...third, ...trains[2], realTime: true },
      { ...third, mode: "BUS", line: "42", agency: "Bus", tripId: "bus-42", headsign: "Somewhere" },
    ];
    return data;
  }

  const rowsOf = (board: string) => [...document.querySelectorAll<HTMLElement>(`ol.${board} li.train`)].map(text);

  it("shows the board of an Italian station like the monitors of RFI", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/Rome", "Roma Termini", [
        { mode: "HIGHSPEED_RAIL", line: "FR 9540", trainNumber: "9540", agency: "TRENITALIA", routeColor: "#c8102e", headsign: "MILANO CENTRALE", track: "8" },
        { mode: "REGIONAL_RAIL", line: "RE2", trainNumber: "RE_2 - 2229", agency: "Trenord", routeColor: "#e40314", headsign: "Bergamo", track: "20 BIS" },
        { mode: "SUBURBAN", line: "S5", agency: "Trenord", headsign: "Treviglio" },
      ]),
    );

    // brand, category, number, destination, time, delay, platform: the Frecce are high-speed trains, a line its agency
    expect([...document.querySelectorAll("ol.rfi-board .intestazione > span")].map(text)).toEqual(["Impresa", "Categoria", "Treno", "Per", "Orario", "Ritardo", "Binario"]);
    expect(rowsOf("rfi-board")).toEqual([
      "Frecciarossa AV 9540 MILANO CENTRALE 23:16 5 8",
      "Trenord RE 2229 Bergamocancelled 05:50+1d 20 BIS",
      "Trenord S5 Treviglio 06:04+1d",
    ]);
    expect(document.querySelector("tr[data-index='3']")).not.toBeNull();
  });

  it("names the operator of a EuroCity on the Italian board: Trenitalia only for its own", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/Rome", "Milano Centrale", [
        { mode: "LONG_DISTANCE", line: "EC 37", trainNumber: "37", agency: "SBB", headsign: "Zürich HB", track: "14" },
        { mode: "LONG_DISTANCE", line: "EC 81", trainNumber: "81", agency: "Trenitalia", headsign: "Bolzano", track: "9" },
        { mode: "LONG_DISTANCE", line: "EC 86", trainNumber: "86", agency: "", headsign: "München Hbf", track: "7" },
      ]),
    );
    // without an operator (a feed without it): Trenitalia
    expect(rowsOf("rfi-board").map((row) => row.split(" EC ")[0])).toEqual(["SBB", "Trenitalia", "Trenitalia"]);
  });

  it("shows the board of a Spanish station like the screens of Adif", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/Madrid", "Madrid Puerta de Atocha", [
        { mode: "HIGHSPEED_RAIL", line: "AVE 03143", trainNumber: "03143", agency: "RENFE OPERADORA", headsign: "Barcelona-Sants" },
        { mode: "HIGHSPEED_RAIL", line: "OUIGO 06231", trainNumber: "06231", agency: "OUIGO ESPAÑA", headsign: "Valencia" },
        { mode: "REGIONAL_RAIL", line: "C4a", agency: "Renfe Cercanias", routeColor: "#2c2a86", headsign: "Parla" },
      ]),
    );

    // time, destination, operator over its product (the operator alone when it is the product), number, remarks
    expect(text($("ol.adif-board .titulo"))).toBe("Salidas DEPARTURES");
    expect(rowsOf("adif-board")).toEqual([
      "23:16 Barcelona-Sants renfeAVE 03143 +5 min",
      "05:50+1d Valencia ouigo 06231 cancelled",
      "06:04+1d Parla C4a",
    ]);
    expect([...document.querySelectorAll("ol.adif-board .operador")].map((p) => p.className)).toEqual(["operador renfe", "operador ouigo"]);
  });

  it("shows the board of a Belgian station like the screens of the SNCB", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/Brussels", "Bruxelles-Midi", [
        { mode: "REGIONAL_RAIL", line: "IC 2812", trainNumber: "2812", agency: "NMBS/SNCB", headsign: "Liège-Guillemins", track: "12" },
        { mode: "HIGHSPEED_RAIL", line: "EST 9126", trainNumber: "9126", agency: "Eurostar", headsign: "London St. Pancras Int." },
        { mode: "SUBURBAN", line: "S1", trainNumber: "1763", agency: "NMBS/SNCB", routeColor: "#006033", headsign: "Anvers-Central" },
      ]),
    );

    expect(rowsOf("sncb-board")).toEqual([
      "23:16 IC2812 Liège-Guillemins+5' Stop A 12",
      "05:50+1d EST9126 London St. Pancras Int.cancelled",
      "06:04+1d S1 Anvers-Central",
    ]);
  });

  it("shows the board of a Swiss station like the boards of the SBB", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/Zurich", "Zürich HB", [
        { mode: "LONG_DISTANCE", line: "IC 727", trainNumber: "727", agency: "Schweizerische Bundesbahnen SBB", headsign: "St. Gallen", track: "32" },
        { mode: "REGIONAL_RAIL", line: "IR36", trainNumber: "2068", agency: "Schweizerische Bundesbahnen SBB", headsign: "Basel SBB", track: "16" },
        { mode: "SUBURBAN", line: "S12", trainNumber: "19252", agency: "Schweizerische Bundesbahnen SBB", headsign: "Brugg AG", track: "41/42" },
      ]),
    );

    // a line per train: category, time, the next stops then the destination, track, remark; red but for R and S
    expect(text($("ol.sbb-board .kopf"))).toBe("Départ Abfahrt Partenza");
    expect(rowsOf("sbb-board")).toEqual([
      "IC 23:16 Stop ASt. Gallen 32 +5'",
      "IR36 05:50+1d Basel SBB 16 cancelled",
      "S12 06:04+1d Brugg AG 41/42",
    ]);
    expect([...document.querySelectorAll("ol.sbb-board .piktogramm")].map((p) => p.classList.contains("rot"))).toEqual([true, true, false]);
  });

  it("shows the board of a Dutch station like the screens of the NS", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/Amsterdam", "Amsterdam Centraal", [
        { mode: "HIGHSPEED_RAIL", line: "ICE 127", trainNumber: "127", agency: "NS International", headsign: "Frankfurt (M) Hbf", track: "2b" },
        { mode: "REGIONAL_RAIL", line: "Intercity", trainNumber: "2145", agency: "NS", headsign: "Den Haag Centraal", track: "2a" },
        { mode: "REGIONAL_RAIL", line: "Sprinter", trainNumber: "4053", agency: "NS", headsign: "Rotterdam Centraal", track: "10b" },
      ]),
    );

    // the delay next to the time, the type of train and its operator
    expect(rowsOf("ns-board")).toEqual([
      "23:16+5 Frankfurt (M) Hbf Stop A 2b ICENS International",
      "05:50+1d Den Haag Centraalcancelled 2a IntercityNS",
      "06:04+1d Rotterdam Centraal 10b SprinterNS",
    ]);
  });

  it("chooses the board of a station by its country, its time zone may be the one of a foreign operator", async () => {
    const app = await loadView("departures");
    // Amsterdam Centraal: Europe/Brussels in MOTIS, from an operator of Belgium
    const data = countryBoard("Europe/Brussels", "Amsterdam Centraal", [
      { mode: "REGIONAL_RAIL", line: "Sprinter", trainNumber: "8257", agency: "NS", headsign: "Hoofddorp", track: "11a" },
      { mode: "REGIONAL_RAIL", line: "Intercity", trainNumber: "2149", agency: "NS", headsign: "Den Haag Centraal", track: "2a" },
      { mode: "REGIONAL_RAIL", line: "Sprinter", trainNumber: "4057", agency: "NS", headsign: "Rotterdam Centraal", track: "2b" },
    ]);
    data.stop.country = "NL";
    await app.toolResult({ stopId: "S1" }, data);

    expect(document.querySelector("ol.sncb-board")).toBeNull();
    expect(rowsOf("ns-board")).toHaveLength(3);
  });

  it("shows the board of a British station like the dot-matrix boards of National Rail", async () => {
    const app = await loadView("departures");
    await app.toolResult(
      { stopId: "S1" },
      countryBoard("Europe/London", "London Kings Cross", [
        { mode: "LONG_DISTANCE", line: "LNER", trainNumber: "GR232000", agency: "LNER", headsign: "Leeds", track: "5" },
        { mode: "REGIONAL_RAIL", line: "GN221600", trainNumber: "GN221600", agency: "Great Northern", headsign: "Cambridge", track: "10" },
        { mode: "SUBURBAN", line: "TL351900", trainNumber: "TL351900", agency: "Thameslink", headsign: "Brighton", track: "A" },
      ]),
    );

    // in the time zone of London; the time it is expected at when late, "on time" in real time
    expect(rowsOf("nr-board")).toEqual([
      "22:16 Leeds Stop A LNER 5 22:21",
      "04:50+1d Cambridge Great Northern 10 cancelled",
      "05:04+1d Brighton Thameslink A on time",
    ]);
  });
});
