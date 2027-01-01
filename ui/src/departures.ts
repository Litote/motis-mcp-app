// Departures board (departures) and trip timeline (trip_details).
import { callTool, isFullscreen, setBackDepth, setShared, startView, type Args } from "./shared/app";
import { askedDay, askedMoment, clickedByKeyboard, day, dayShiftMark, delayMinutes, duration, esc, lineBadge, otherDayNotice, stopTimeHtml, time } from "./shared/format";
import { route, t } from "./shared/i18n";
import { alertBanner, alertLine, alertList, alertMark, alertsOf } from "./shared/alerts";
import { arrowLeft, chevronLeft, chevronRight, trainFront } from "./shared/icons";
import { TRAIN_MODES, legDirection } from "./shared/sncf";
import { countryBoard, countryBoardsCss, mountCountryBoards, theoreticalMark } from "./boards";
import { inTab, stationTabs, tabOf, type StationTab } from "./shared/stationTabs";
import type { AlertDto, DeparturesResult, LegDto, PlaceDto, StopTimeDto, TripResult, TabBoard } from "./shared/types";

type BoardData = DeparturesResult | TripResult;

const title = document.getElementById("title")!;
const subtitle = document.getElementById("subtitle")!;
const content = document.getElementById("content")!;

const history: BoardData[] = [];
let current: BoardData | null = null;
/** Arguments of the departures call, reused for paging and the arrivals toggle. */
let boardArgs: Args = {};
/** Arguments of the call of the host: the stop it gave (its name, its id) is shared, not the one the view fills in. */
let hostArgs: Args = {};
/** The modes of the board are those of its later pages (its trains only), not chosen by the user: not shared. */
let pagingModes = false;
/** Tabs of the board of a railway station (none for the other stops), and the one shown. */
let tabs: StationTab[] = [];
let activeTab: StationTab | null = null;
/** Fullscreen: board of the other direction (the arrivals of a departures board...), shown beside the board. */
let opposite: DeparturesResult | null = null;
/** Fullscreen on a phone: the board shown of the two, the other one a button away (no room for both). */
let narrowShown: "departures" | "arrivals" = "departures";
/** Fullscreen: trip opened from the boards, shown in a panel beside them (null while loading). */
let panelTrip: TripResult | null = null;
/** Fullscreen: id of the trip of the panel, loaded or loading; null when the panel is closed. */
let panelTripId: string | null = null;
/** Arguments of the trip_details call of the trip shown in place of the board, and of the one of the panel. */
let tripArgs: Args = {};
let panelTripArgs: Args = {};
/** Station of the board the trip shown was opened from, in bold in its stops (null for a trip asked directly). */
let tripFrom: BoardStop | null = null;
/**
 * Stations served by the departures shown since the board was given (where the arrivals come from), by tab (see
 * tabKey), to choose the one the trains go through: kept when a station is chosen, the board then showing only its
 * trains. A tab proposes only the stations of its own departures.
 */
const destinationsByTab = new Map<string, string[]>();
/** Key of the active tab in destinationsByTab ("" for a board without tabs). */
const tabKey = () => activeTab?.id ?? "";
/** Stations served by the departures of the active tab. */
const destinations = () => destinationsByTab.get(tabKey()) ?? [];

/** Station of a board and the scheduled time there of a departure (or an arrival) of it. */
interface BoardStop {
  place: PlaceDto;
  scheduledTime?: string;
  arriveBy: boolean;
}

const app = startView("MOTIS departures", {
  render: (data, args) => {
    history.length = 0;
    opposite = null;
    tripFrom = null;
    destinationsByTab.clear();
    boardCache.clear();
    arrivalsLeft = null;
    closeTripPanel();
    if (data.kind !== "departures") {
      tripArgs = args;
      show(data as unknown as BoardData, false, true);
      return;
    }
    const departures = data as unknown as DeparturesResult;
    const rendering = ++lastRender;
    boardPage = undefined;
    oppositePage = undefined;
    boardLoadedAt = Date.now();
    boardArgs = { ...args, pageCursor: undefined };
    hostArgs = args;
    pagingModes = false;
    tabs = stationTabs(departures.stationLines ?? []);
    if (stringsOf(args.modes) || stringsOf(args.lines)) {
      // the departures asked by the model (e.g. the metro line 14) as they are, among the tabs of the whole station
      activeTab = tabOf(tabs, departures.stationLines ?? [], stringsOf(args.modes), stringsOf(args.lines)) ?? null;
      show(departures, false, true);
      void loadOpposite();
      if (!tabs.length) void loadStationTabs(departures, args, rendering);
      return;
    }
    activeTab = tabs[0] ?? null;
    if (!activeTab) {
      show(departures, false, true);
      void loadOpposite();
      return;
    }
    // the board drawn once, with all the departures of its tab: drawn first with the few of them in the result (the
    // buses of the station before its trains), its height would change twice, the host resizing the view and its page
    // jumping. The departures of the result, its stop kept for the request, are drawn if the tab cannot be loaded.
    const inResult: DeparturesResult = { ...departures, stopTimes: departures.stopTimes.filter((st) => inTab(activeTab!, st)) };
    current = inResult;
    destinationsByTab.set(tabKey(), stationsOf(inResult));
    // the tab chosen for the board of the host: not a change of the user
    const tabShown = selectTab(activeTab, {}, true, givenBoard(departures.firstTab, activeTab));
    const reloads = lastReload;
    void tabShown.then((shown) => {
      // the departures of the result: still the call of the host, unless the user asked another board meanwhile
      if (!shown && rendering === lastRender && current === inResult) show(inResult, false, lastReload === reloads);
    });
  },
  displayModeChanged: () => {
    const trip = panelTrip;
    closeTripPanel();
    if (!isFullscreen()) backToArrivals();
    opposite = null;
    // back inline, the trip of the panel is shown in place of the board, as when opened inline
    if (trip && !isFullscreen()) {
      tripArgs = panelTripArgs;
      show(trip, true);
    } else if (current) show(current, false);
    void loadOpposite();
  },
  refresh,
  goBack,
});

/**
 * Loads again what is shown for now: the trip in place of the board, or the first page of the board (of its tab and
 * direction) from now, with the other board and the trip of the panel in fullscreen.
 */
async function refresh(): Promise<void> {
  if (current?.kind === "trip") {
    const trip = await callTool<TripResult>(app, "trip_details", tripArgs);
    if (current?.kind === "trip") show(trip, false);
    return;
  }
  const boards = [reload({ time: undefined, pageCursor: undefined }, true), loadOpposite()];
  await Promise.all([...boards, panelTripId ? loadPanelTrip(panelTripId, panelTripArgs) : undefined]);
}

// ─── Automatic refresh of the boards from now ───────────────────────────────────

/** Age of the boards from now after which they are loaded again, while the view is seen, in ms. */
const AUTO_REFRESH_MS = 60_000;
/** How often the age of the boards is checked, in ms. */
const AUTO_REFRESH_CHECK_MS = 15_000;
/** When the board shown was loaded (its result, or its request). */
let boardLoadedAt = 0;
/** Page of the board shown, and of the other board in fullscreen: their cursor, undefined for their first page. */
let boardPage: string | undefined;
let oppositePage: string | undefined;
/** An automatic refresh is loading. */
let autoRefreshing = false;
let autoRefreshTimer: ReturnType<typeof setInterval> | undefined;
/** Some of the view is on the screen: false for a view of an earlier message, scrolled out of the conversation. */
let onScreen = true;

/** Checks the age of the boards every [AUTO_REFRESH_CHECK_MS], and as soon as the view is seen again. */
function startAutoRefresh(): void {
  if (autoRefreshTimer) return;
  autoRefreshTimer = setInterval(() => void autoRefresh(), AUTO_REFRESH_CHECK_MS);
  document.addEventListener("visibilitychange", () => void autoRefresh());
  // in the frame of the host, against the screen
  if (typeof IntersectionObserver === "function")
    new IntersectionObserver((entries) => {
      onScreen = entries.some((entry) => entry.isIntersecting);
      void autoRefresh();
    }).observe(document.body);
}

/**
 * The boards shown can be loaded again without the user noticing other than by their times: a board from now (no time
 * asked) on its first page, the other board too, the view seen and on the screen, loaded more than [AUTO_REFRESH_MS] ago, and no list of
 * destinations open (drawn again, it would close).
 */
function autoRefreshable(): boolean {
  return (
    !autoRefreshing &&
    document.visibilityState === "visible" &&
    onScreen &&
    current?.kind === "departures" &&
    boardArgs.time === undefined &&
    boardPage === undefined &&
    oppositePage === undefined &&
    Date.now() - boardLoadedAt >= AUTO_REFRESH_MS &&
    !(document.activeElement instanceof HTMLSelectElement && content.contains(document.activeElement))
  );
}

/**
 * Loads again the boards from now, and the trip of the panel in fullscreen, without a loading status: drawn at once when
 * all are loaded, where they were scrolled to, unless the user asked something else meanwhile. What the view shares is
 * left as it is: the same board, at the same time.
 */
async function autoRefresh(): Promise<void> {
  if (!autoRefreshable() || current?.kind !== "departures") return;
  const board = current;
  const reloads = lastReload;
  const opposites = lastOpposite;
  const tripId = panelTripId;
  const withOpposite = isFullscreen() && opposite !== null;
  boardArgs = { ...boardArgs, stopId: boardArgs.stopId ?? board.stop.stopId, stop: boardArgs.stop ?? board.stop.name };
  const args = { ...boardArgs, pageCursor: undefined };
  autoRefreshing = true;
  try {
    const [data, other, trip] = await Promise.all([
      callTool<DeparturesResult>(app, "departures", args, { background: true }),
      withOpposite
        ? callTool<DeparturesResult>(app, "departures", { ...args, arriveBy: !board.arriveBy, via: undefined }, { background: true })
        : undefined,
      tripId ? callTool<TripResult>(app, "trip_details", panelTripArgs, { background: true }) : undefined,
    ]);
    // another board, page, direction or trip asked meanwhile: what the user asked is shown
    if (current !== board || lastReload !== reloads || lastOpposite !== opposites || panelTripId !== tripId) return;
    boardCache.set(cacheKey(args), { data, at: Date.now() });
    boardLoadedAt = Date.now();
    if (other) {
      if (arrivalsLeft?.board === opposite) arrivalsLeft.board = other;
      opposite = other;
    }
    if (trip) panelTrip = trip;
    keepingScroll(() => show(data, false, false, false));
  } catch {
    // a warning in the status bar, not an error; the boards shown are kept, loaded again at the next check
    boardLoadedAt = Date.now();
  } finally {
    autoRefreshing = false;
  }
}

/** Runs [draw], the boards and the trip panel scrolled back to where they were (fullscreen, where they scroll). */
function keepingScroll(draw: () => void): void {
  const scrolled = () => [...content.querySelectorAll<HTMLElement>(".boards, .board-scroll, .trip-panel")];
  const before = scrolled().map((el) => el.scrollTop);
  draw();
  const after = scrolled();
  if (after.length === before.length) after.forEach((el, i) => (el.scrollTop = before[i]));
}

/** Number of the last board given by the host: the tabs loaded for the previous ones are ignored. */
let lastRender = 0;

/** The string array of an argument, if any. */
function stringsOf(value: unknown): string[] | undefined {
  return Array.isArray(value) ? value.filter((v): v is string => typeof v === "string") : undefined;
}

/**
 * Tabs of a board asked with modes or lines, which has not the lines of its station: they are asked for the whole
 * station (the trains of the station when the model asked for its metros).
 */
async function loadStationTabs(board: DeparturesResult, args: Args, rendering: number): Promise<void> {
  if (!board.stop.stopId) return;
  const { modes, lines, via: _via, pageCursor: _cursor, count: _count, ...rest } = args;
  // a board asked by the user meanwhile: what is shown is no longer the call of the host
  const reloads = lastReload;
  try {
    const whole = await callTool<DeparturesResult>(
      app,
      "departures",
      { stop: board.stop.name, ...rest, stopId: board.stop.stopId, station: true, count: 1 },
      { quiet: true },
    );
    if (rendering !== lastRender || !whole.stationLines) return;
    tabs = stationTabs(whole.stationLines);
    activeTab = tabOf(tabs, whole.stationLines, stringsOf(modes), stringsOf(lines)) ?? null;
    if (current?.kind === "departures") show(current, false, lastReload === reloads);
  } catch {
    // the board stays without tabs
  }
}

/**
 * Shows the departures of the station on the lines of [tab] (with the [changes] of the arguments, if any); false when
 * they could not be loaded. [resolved]: the tab chosen by the view for the board of the host, not by the user. [given]: its
 * board, given with the one of the host.
 */
function selectTab(tab: StationTab, changes: Args = {}, resolved = false, given?: LoadedBoard): Promise<boolean> {
  activeTab = tab;
  pagingModes = false;
  const board = reload({ ...changes, station: true, modes: tab.modes, lines: tab.lines, pageCursor: undefined }, false, tabPanel(), resolved, given);
  void loadOpposite();
  return board;
}

/** Number of the last request of the opposite board: the answers of the previous ones are ignored. */
let lastOpposite = 0;

/** Fullscreen: loads the board of the other direction (page [pageCursor]), shown beside the board. */
async function loadOpposite(pageCursor?: string): Promise<void> {
  if (!isFullscreen() || current?.kind !== "departures") return;
  const board = current;
  const request = ++lastOpposite;
  try {
    const data = await callTool<DeparturesResult>(app, "departures", {
      ...boardArgs,
      stopId: boardArgs.stopId ?? board.stop.stopId,
      stop: boardArgs.stop ?? board.stop.name,
      arriveBy: !board.arriveBy,
      // the station chosen is a destination of the departures, not where the arrivals come from
      via: undefined,
      pageCursor,
    });
    if (request !== lastOpposite || !isFullscreen()) return;
    if (board.arriveBy && current === board) {
      // the departures of the page asked become the board, the arrivals of its page the other board
      oppositePage = boardPage;
      boardPage = pageCursor;
      showDeparturesFirst(data, board);
      return;
    }
    opposite = data;
    oppositePage = pageCursor;
    if (current?.kind === "departures") showOpposite(current);
  } catch {
    // reported in the status bar
  }
}

/**
 * Fullscreen: the [departures] become the board of the toolbar, the [arrivals] shown beside them: the destination chosen
 * filters the departures, the arrivals left as they are (an origin chosen for them inline is left).
 */
function showDeparturesFirst(departures: DeparturesResult, arrivals: DeparturesResult): void {
  const origin = via();
  arrivalsLeft = { board: arrivals, via: origin, tab: tabKey() };
  // an arrivals board still loading (a page asked) is ignored
  lastReload++;
  boardArgs = { ...boardArgs, arriveBy: false, via: undefined };
  opposite = arrivals;
  destinationsByTab.clear();
  show(departures, false);
  // the arrivals of an origin chosen inline: all of them beside the departures
  if (origin) void loadOpposite();
}

/** Fullscreen entered from the arrivals: the board left, its origin and its tab, shown back inline. */
let arrivalsLeft: { board: DeparturesResult; via: string | undefined; tab: string } | null = null;

/**
 * Back inline from a fullscreen entered from the arrivals: the arrivals left, with their origin; those shown beside the
 * departures for another tab chosen meanwhile.
 */
function backToArrivals(): void {
  const left = arrivalsLeft;
  arrivalsLeft = null;
  if (!left || current?.kind !== "departures") return;
  const sameTab = left.tab === tabKey();
  const arrivals = sameTab ? left.board : opposite;
  boardArgs = { ...boardArgs, arriveBy: true, via: sameTab ? left.via : undefined };
  // a departures board still loading is ignored
  lastReload++;
  destinationsByTab.clear();
  if (arrivals) {
    current = arrivals;
    boardPage = oppositePage;
  } else void reload({});
}

// ─── Clock of the boards, in the time zone of the station ───────────────────────

const clock = document.createElement("span");
clock.className = "clock";
// first of the header after its titles, left of all its buttons
document.querySelector("header > .titles")?.after(clock);
let clockTimer: ReturnType<typeof setInterval> | undefined;
/** The station of the last board shown: its time is kept while one of its trips is shown. */
let clockStop: PlaceDto | undefined;

function tickClock(): void {
  clockTimer ??= setInterval(tickClock, 10_000);
  if (current?.kind === "departures") clockStop = current.stop;
  clock.textContent = time(new Date().toISOString(), clockStop?.tz);
  clock.title = clockStop ? t("localTime", { stop: clockStop.name }) : "";
  // a board of another time than now: the time asked in its subtitle, not the current one, which would be taken for it
  clock.hidden = askedMoment(boardArgs.time) !== undefined;
}

/**
 * Content under the tabs of the board shown (its toolbar and board, also without tabs): a tab, a page, a direction or a
 * destination loading is shown there, without the status bar above the view moving it down.
 */
const tabPanel = () => content.querySelector<HTMLElement>(".tab-panel");

/** Tabs of the tab bar shown: kept as they are by the boards drawn under it (its scroll, its focus). */
let shownTabs: StationTab[] | null = null;

/** Shows the tab bar of [tabs] at the top of the content, or keeps the one shown for them, the active tab selected. */
function placeTabBar(): void {
  const bar = content.querySelector<HTMLElement>(":scope > .tabs");
  if (bar && shownTabs === tabs) {
    selectTabButton(bar.querySelector(`button[data-tab="${tabs.indexOf(activeTab!)}"]`));
    return;
  }
  content.innerHTML = tabBar();
  shownTabs = tabs;
  content.querySelectorAll<HTMLButtonElement>("button[data-tab]").forEach((button) =>
    button.addEventListener("click", () => {
      selectTabButton(button);
      // the station chosen is one of the departures of the tab left, seldom of the lines of the other one
      void selectTab(tabs[Number(button.dataset.tab)], { via: undefined });
    }),
  );
}

/** The tab reached by Tab, the others being by the arrows (ARIA tabs): the active one, else the first one. */
const reachedTab = () => Math.max(activeTab ? tabs.indexOf(activeTab) : 0, 0);

/** Marks [selected] as the active tab; none for the departures of lines without a tab. */
function selectTabButton(selected: HTMLButtonElement | null): void {
  const buttons = [...content.querySelectorAll<HTMLButtonElement>("button[data-tab]")];
  const reached = selected ?? buttons[0];
  buttons.forEach((b) => {
    b.setAttribute("aria-selected", String(b === selected));
    b.tabIndex = b === reached ? 0 : -1;
  });
}

/** The arrows, Home and End move from a tab to another, opened as by a click. */
content.addEventListener("keydown", (e) => {
  const tab = (e.target as HTMLElement).closest<HTMLButtonElement>("button[data-tab]");
  if (!tab) return;
  const all = [...content.querySelectorAll<HTMLButtonElement>("button[data-tab]")];
  const forward = document.documentElement.dir === "rtl" ? -1 : 1;
  const steps: Record<string, number> = { ArrowRight: all.indexOf(tab) + forward, ArrowLeft: all.indexOf(tab) - forward, Home: 0, End: all.length - 1 };
  const next = steps[e.key];
  if (next === undefined) return;
  e.preventDefault();
  const button = all[(next + all.length) % all.length];
  button.focus();
  button.click();
});

/** Role and name of the panel below the tabs, empty without tabs; without name when no tab is active. */
function tabPanelAttributes(): string {
  if (!tabs.length) return "";
  return 'role="tabpanel"' + (activeTab ? ` aria-labelledby="tab-${tabs.indexOf(activeTab)}"` : "");
}

function tabBar(): string {
  if (!tabs.length) return "";
  const buttons = tabs
    .map((tab, i) => {
      const content = tab.pictogram ? `<span class="sncf-line">${tab.pictogram}</span>` : esc(tab.label);
      return `<button type="button" role="tab" id="tab-${i}" data-tab="${i}" aria-controls="tab-panel" tabindex="${i === reachedTab() ? 0 : -1}" aria-selected="${tab === activeTab}" title="${esc(tab.label)}" aria-label="${esc(tab.label)}">${content}</button>`;
    })
    .join("");
  return `<div class="tabs" role="tablist" aria-label="${t("departures.tabs")}">${buttons}</div>`;
}

/**
 * [board] with its estimated departures as in real time: some feeds give an expected time ([time] other than the scheduled
 * one) without saying that it is one. The scheduled time would be shown, "theoretical", out of the order of the list.
 */
function withEstimates(board: DeparturesResult): DeparturesResult {
  const estimated = (st: StopTimeDto) => !st.realTime && !st.cancelled && delayMinutes(st.time, st.scheduledTime) !== 0;
  if (!board.stopTimes.some(estimated)) return board;
  return { ...board, stopTimes: board.stopTimes.map((st) => (estimated(st) ? { ...st, realTime: true } : st)) };
}

/**
 * Shows [data]; [resolved]: the call of the host completed by the view (its tab), not a change of the user. [share]:
 * false for the same board loaded again, what the view shares left as it is.
 */
function show(shown: BoardData, push: boolean, resolved = false, share = true): void {
  const data = shown.kind === "departures" ? withEstimates(shown) : shown;
  if (push && current) history.push(current);
  current = data;
  tellBackDepth();
  if (data.kind === "departures") destinationsByTab.set(tabKey(), distinctStations([...destinations(), ...stationsOf(data)]));
  if (data.kind === "trip") renderTrip(data);
  else renderBoard(data);
  if (data.kind === "departures") startAutoRefresh();
  if (!share) return;
  // the board of its tab and direction, or the trip in its place
  if (data.kind === "trip") setShared("trip_details", tripArgs, resolved);
  else setShared("departures", sharedBoardArgs(), resolved);
}

/**
 * The arguments of the board for its page: without what the view adds for itself, the stop it fills in (its id may change
 * with the feed) and the trains of the later pages.
 */
function sharedBoardArgs(): Args {
  const { stopId, stop, modes, ...rest } = boardArgs;
  return {
    ...rest,
    ...(hostArgs.stop === undefined ? {} : { stop }),
    ...(hostArgs.stopId === undefined ? {} : { stopId }),
    ...(pagingModes ? {} : { modes }),
  };
}

/**
 * Time with its delay: "08:12 +3" in red, or green when on time in real time. A theoretical time is followed by
 * [theoreticalMark] when [markTheoretical].
 */
function timeCell(st: StopTimeDto, markTheoretical: boolean, tz?: string, dayShift = ""): string {
  const { time: actual, scheduledTime: scheduled } = st;
  const delay = delayMinutes(actual, scheduled);
  if (!st.realTime) {
    const mark = markTheoretical && !st.cancelled ? " " + theoreticalMark() : "";
    return `<span>${time(scheduled ?? actual, tz)}</span>${dayShift}${mark}`;
  }
  if (delay === 0) return `<span class="on-time" title="${t("departures.realTime")}">${time(actual, tz)}</span>${dayShift}`;
  const sign = delay > 0 ? "+" : "";
  return (
    `<span class="late" title="${t("departures.scheduled", { time: time(scheduled, tz) })}">${time(actual, tz)}</span>${dayShift}` +
    ` <span class="delay">${sign}${delay}</span> <div class="muted scheduled"><s>${time(scheduled, tz)}</s></div>`
  );
}

/**
 * Alerts of the departures of a board: those of a single departure are under its row, the others (of a line, of the
 * station...) under the banner of the board, only marked on their rows.
 */
interface BoardAlerts {
  table?: AlertDto[];
  /** Indexes of the alerts of a single departure. */
  own: Set<number>;
}

/** Most trains named in front of an alert of the banner: beyond, it is about a line, a station... */
const MAX_ALERT_TRAINS = 3;

/**
 * Numbers of the trains of the alert [index], when it is about a few trains only: the SNCF gives the same header to the
 * alerts of different trains ("Votre train est retardé."), they would be the same line under the banner.
 */
function alertTrains(stopTimes: StopTimeDto[], index: number): string | undefined {
  const concerned = stopTimes.filter((st) => st.alerts?.includes(index));
  const numbers = concerned.map((st) => st.train?.number);
  if (numbers.length > MAX_ALERT_TRAINS || numbers.some((n) => !n)) return undefined;
  return [...new Set(numbers)].join(", ");
}

/** Alerts of [st] marked on its row (shared with other departures), and those under it (its own). */
function rowAlerts(st: StopTimeDto, alerts: BoardAlerts): { mark: string; line: string } {
  const indexes = st.alerts ?? [];
  return {
    mark: alertMark(alertsOf(alerts.table, indexes.filter((i) => !alerts.own.has(i)))),
    line: alertLine(alertsOf(alerts.table, indexes.filter((i) => alerts.own.has(i)))),
  };
}

/**
 * Stations served by the departures of [data] after its station (before it for the arrivals): their stops, else the
 * headsign of a departure.
 */
function stationsOf(data: DeparturesResult): string[] {
  const own = plain(data.stop.name);
  return data.stopTimes
    .flatMap((st) => st.stops?.map((s) => s.name) ?? (data.arriveBy ? [] : [st.headsign]))
    .filter((name) => name && plain(name) !== own);
}

/**
 * Name of a station without accent nor punctuation, as the server matches it: the feeds write "Lyon-Part-Dieu" and
 * "Lyon Part Dieu".
 */
const plain = (name: string) => normalized(name).replace(/[^\p{L}\p{N}]+/gu, " ").trim();

/** The [names] of stations once each (the first spelling of a station), sorted. */
function distinctStations(names: string[]): string[] {
  const byName = new Map<string, string>();
  names.forEach((name) => byName.has(plain(name)) || byName.set(plain(name), name));
  return [...byName.values()].sort((a, b) => a.localeCompare(b));
}

/** Station the trains of the board go through (come from for the arrivals), chosen in the toolbar or by the model. */
const via = (): string | undefined => (typeof boardArgs.via === "string" && boardArgs.via.trim() ? boardArgs.via : undefined);

/** Choice of the station the trains of the board [data] go through, among the [destinations]. */
function destinationSelect(data: DeparturesResult): string {
  const chosen = via();
  const known = destinations();
  const names = chosen && !known.includes(chosen) ? [chosen, ...known] : known;
  if (!names.length) return "";
  const all = t(data.arriveBy ? "departures.allOrigins" : "departures.allDestinations");
  const options = names.map((name) => `<option value="${esc(name)}" ${name === chosen ? "selected" : ""}>${esc(name)}</option>`).join("");
  return `<select class="destination" data-action="via" aria-label="${t("departures.destination")}"><option value="">${all}</option>${options}</select>`;
}

/**
 * Fullscreen: shows the [opposite] board beside [data]. Already beside it, only its column is drawn again: the other
 * board and the trip panel are left as they are.
 */
function showOpposite(data: DeparturesResult): void {
  const boards = sideBySide(data);
  const index = opposite ? boards.indexOf(opposite) : -1;
  const column = content.querySelector(`.boards [data-board="${index}"] .board-scroll`);
  if (!opposite || !column || shownBoards.length !== boards.length) {
    renderBoard(data);
    return;
  }
  shownBoards = boards;
  column.innerHTML = boardHtml(opposite);
  mountCountryBoards(column);
}

/** Fullscreen: the departures and the arrivals side by side, once both are loaded. */
function sideBySide(data: DeparturesResult): DeparturesResult[] {
  if (!isFullscreen() || !opposite) return [data];
  return data.arriveBy ? [opposite, data] : [data, opposite];
}

function renderBoard(data: DeparturesResult): void {
  const tz = data.stop.tz;
  title.textContent = data.stop.name;
  const first = data.stopTimes[0]?.time;
  // the time asked, but on the next pages: they start at another one
  const start = (boardPage === undefined ? askedMoment(boardArgs.time, tz) : undefined) ?? (first ? day(first, tz) : "");
  const boards = sideBySide(data);
  const direction = (b: DeparturesResult) => t(b.arriveBy ? "departures.arrivals" : "departures.departures");
  const directions = boards.map(direction).join(" · ");
  subtitle.textContent = [directions, start].filter(Boolean).join(" · ");
  tickClock();
  if (!isFullscreen()) {
    renderToolbarAnd(data, boards, `<div data-board="0">${boardHtml(data)}</div>`);
    mountCountryBoards(content);
    placeTrains();
    return;
  }
  const columns = boards
    .map(
      (b, i) => `
      <section class="board-column" data-board="${i}" data-direction="${b.arriveBy ? "arrivals" : "departures"}">
        ${boards.length > 1 ? `<h2 class="board-head">${direction(b)}</h2>` : ""}
        <div class="board-scroll">${boardHtml(b)}</div>
      </section>`,
    )
    .join("");
  renderToolbarAnd(data, boards, `<div class="boards" data-shown="${narrowShown}" style="grid-template-columns: ${boardTracks(boards.length)}">${columns}${tripPanel()}</div>`);
  mountCountryBoards(content);
  placeTrains();
}

/**
 * Columns of the fullscreen boards: [count] boards, and the trip panel when open. `0px` rather than `0`: the
 * length is read back with its unit, as the browsers and jsdom 31 serialize it.
 */
const boardTracks = (count: number) =>
  [...Array.from({ length: count }, () => "minmax(0px, 1fr)"), ...(panelTripId ? ["minmax(260px, 340px)"] : [])].join(" ");

/** Board of [data]: like the ones of the railway stations of its country (see boards), else a generic one. */
function boardHtml(data: DeparturesResult): string {
  const tz = data.stop.tz;
  const through = data === opposite ? undefined : via();
  if (through && !data.stopTimes.length) return `<p class="muted">${t("departures.noneVia", { station: esc(through) })}</p>`;
  const all = data.stopTimes.map((st, index) => ({ st, index }));
  // no real time at all (e.g. a feed without it): said once, rather than on each departure
  const theoretical = data.stopTimes.filter((st) => !st.cancelled && !st.realTime).length;
  const allTheoretical = theoretical > 0 && !data.stopTimes.some((st) => st.realTime);
  const mark = theoretical > 0 && !allTheoretical;
  const theoreticalNote = allTheoretical ? `<p class="muted theoretical-note">${t("departures.theoretical.all")}</p>` : "";
  // the alerts of the departures shown (a tab shows some lines of the station): those of a single departure under it
  const counts = new Map<number, number>();
  data.stopTimes.flatMap((st) => st.alerts ?? []).forEach((i) => counts.set(i, (counts.get(i) ?? 0) + 1));
  const alerts: BoardAlerts = { table: data.alerts, own: new Set([...counts].filter(([, n]) => n === 1).map(([i]) => i)) };
  const shared = [...counts.keys()].filter((i) => !alerts.own.has(i)).filter((i) => data.alerts?.[i]);
  const note = alertBanner(alertsOf(data.alerts, shared), tz, shared.map((i) => alertTrains(data.stopTimes, i))) + theoreticalNote;
  const reference = boardDay(tz);
  const country = countryBoard(data);
  if (country) {
    // in the order of their scheduled times, shown on the board, as at the stations: a late train keeps its place
    const trains = all.filter(({ st }) => country.onBoard(st)).sort((a, b) => scheduledAt(a.st) - scheduledAt(b.st));
    const others = all.filter(({ st }) => !country.onBoard(st));
    const rows = trains
      .map(({ st, index }) => {
        const { mark: alertMark, line: alertLine } = rowAlerts(st, alerts);
        const classes = [pastClass(st), openClass(st)].filter(Boolean).join(" ");
        return country.row({ st, index, arriveBy: data.arriveBy, tz, classes, alertMark, alertLine, markTheoretical: mark, dayShift: dayShiftMark(st.scheduledTime ?? st.time, reference, tz) });
      })
      .join("");
    const otherLines = others.length ? `<h3>${t("departures.otherLines")}</h3>${boardTable(others, data.arriveBy, mark, tz, alerts, reference)}` : "";
    const header = country.header?.(data.arriveBy) ?? "";
    return `${note}<ol dir="ltr" class="${country.className} ${data.arriveBy ? "arrivals" : ""}">${header}${rows}</ol>${otherLines}`;
  }
  if (all.length) return note + boardTable(all, data.arriveBy, mark, tz, alerts, reference);
  return `<p class="muted">${t(data.arriveBy ? "departures.noneArrivals" : "departures.none")}</p>`;
}

/**
 * Day asked (`YYYY-MM-DD`) of a board: the one of the time of the call, in the local time of the station when without
 * offset, else today at the station. The departures of the other days are marked "J+1", "J-1"...
 */
const boardDay = (tz?: string): string => askedDay(boardArgs.time, tz);

/** Scheduled time of a departure in ms, its expected one without it (sorts the boards of the countries). */
const scheduledAt = (st: StopTimeDto) => Date.parse(st.scheduledTime ?? st.time ?? "") || 0;

/**
 * Class of a departure gone (an arrival made): the minute of its expected time, else of its theoretical one, is over.
 * The times are shown to the minute: a train due at 08:12 is not gone while the clock still says 08:12.
 */
const pastClass = (st: StopTimeDto) => (st.time && Date.parse(st.time) + 60_000 <= Date.now() ? "past" : "");

/** Class of the departure of the trip opened in the panel. */
const openClass = (st: StopTimeDto) => (panelTripId === st.tripId ? "open" : "");

/** Boards shown, by their index in `data-board`. */
let shownBoards: DeparturesResult[] = [];

/**
 * Generic board of the [departures], with their index in the result, and the [alerts] of the board. An arrival shows where
 * it comes from: its destination is often this station.
 */
function boardTable(
  departures: { st: StopTimeDto; index: number }[],
  arriveBy: boolean,
  markTheoretical: boolean,
  tz: string | undefined,
  alerts: BoardAlerts,
  reference: string | undefined,
): string {
  const rows = departures
    .map(({ st, index }) => ({ st, index, ...rowAlerts(st, alerts) }))
    .map(
      ({ st, index, mark, line }) => `
      <tr class="clickable ${pastClass(st)} ${openClass(st)}" data-index="${index}" tabindex="0">
        <td class="${st.cancelled ? "cancelled" : ""}">${timeCell(st, markTheoretical, tz, dayShiftMark(st.scheduledTime ?? st.time, reference, tz))}</td>
        <td>${lineBadge(st.mode, st.line, st.routeColor, st.routeTextColor, st.train)}</td>
        <td>${esc((arriveBy ? st.stops?.[0]?.name : undefined) ?? st.headsign)}${mark}${st.cancelled ? ` <strong class="late">${t("departures.cancelled")}</strong>` : ""}<div class="muted">${esc(st.agency)}</div>${line}</td>
        <td>${st.track ? `<span class="track">${t("track", { track: esc(st.track) })}</span>` : ""}</td>
      </tr>`,
    )
    .join("");
  return `<table class="board"><tbody>${rows}</tbody></table>`;
}

/**
 * Paging and departures / arrivals buttons, then the [board] html showing the [boards] (their index in `data-board`):
 * the departures / arrivals buttons are left out when both are shown.
 */
function renderToolbarAnd(data: DeparturesResult, boards: DeparturesResult[], board: string): void {
  const directions =
    boards.length > 1
      ? `<div class="segmented board-switch" role="group">
        <button type="button" data-board-switch="departures" aria-pressed="${narrowShown === "departures"}">${t("departures.departures")}</button>
        <button type="button" data-board-switch="arrivals" aria-pressed="${narrowShown === "arrivals"}">${t("departures.arrivals")}</button>
      </div>`
      : `<div class="segmented" role="group">
        <button type="button" data-action="departures" aria-pressed="${!data.arriveBy}">${t("departures.departures")}</button>
        <button type="button" data-action="arrivals" aria-pressed="${data.arriveBy}">${t("departures.arrivals")}</button>
      </div>`;
  shownBoards = boards;
  // the control used (a destination chosen, a page asked) keeps the focus in the board drawn again
  const focused = document.activeElement?.closest?.<HTMLElement>(".tab-panel [data-action]")?.dataset.action;
  // and the departure with the focus, when it is still on the board loaded again
  const focusedRow = document.activeElement?.closest?.<HTMLElement>(".tab-panel [data-index]")?.dataset.trip;
  placeTabBar();
  content.querySelector(":scope > .tab-panel")?.remove();
  content.insertAdjacentHTML(
    "beforeend",
    `<div id="tab-panel" class="tab-panel" ${tabPanelAttributes()}>
    <div class="toolbar">
      <div class="button-group">
        <button type="button" data-action="previous" ${data.previousPageCursor ? "" : "disabled"}>${chevronLeft}<span>${t("earlier")}</span></button>
        <button type="button" data-action="next" ${data.nextPageCursor ? "" : "disabled"}><span>${t("later")}</span>${chevronRight}</button>
      </div>
      ${destinationSelect(data)}
      <span class="spacer"></span>
      ${directions}
    </div>
    ${boardPage === undefined ? otherDayNotice(boardArgs.time, data.stopTimes[0]?.time, data.stop.tz) : ""}
    ${board}
    </div>`,
  );

  content.querySelectorAll<HTMLButtonElement>(".tab-panel button[data-action]").forEach((button) =>
    button.addEventListener("click", () => {
      const action = button.dataset.action;
      if (action === "close-trip") return;
      // the other board of the fullscreen pages along
      if (boards.length > 1 && (action === "previous" || action === "next"))
        void loadOpposite(action === "previous" ? opposite?.previousPageCursor : opposite?.nextPageCursor);
      if (action === "previous") void reload({ pageCursor: data.previousPageCursor }, false, tabPanel());
      // later departures of a station with a board of its country and other lines (buses, metros): its trains only,
      // to fill the board
      else if (action === "next" && !activeTab && fillsBoard(data)) {
        pagingModes = true;
        void reload({ pageCursor: data.nextPageCursor, modes: TRAIN_MODES }, false, tabPanel());
      }
      else if (action === "next") void reload({ pageCursor: data.nextPageCursor }, false, tabPanel());
      else {
        // the station chosen for the departures is not where the arrivals come from: chosen again among theirs
        destinationsByTab.clear();
        void reload({ arriveBy: action === "arrivals", via: undefined, pageCursor: undefined }, false, tabPanel());
      }
    }),
  );
  // fullscreen on a phone: the other board shown, both already loaded
  content.querySelectorAll<HTMLButtonElement>(".tab-panel button[data-board-switch]").forEach((button) =>
    button.addEventListener("click", () => {
      narrowShown = button.dataset.boardSwitch === "arrivals" ? "arrivals" : "departures";
      content.querySelectorAll<HTMLButtonElement>(".tab-panel button[data-board-switch]").forEach((other) =>
        other.setAttribute("aria-pressed", String(other === button)),
      );
      const shown = content.querySelector<HTMLElement>(".boards");
      if (shown) {
        shown.dataset.shown = narrowShown;
        shown.scrollTop = 0;
      }
    }),
  );
  content.querySelector<HTMLSelectElement>("select[data-action=via]")?.addEventListener("change", (e) => {
    const value = (e.target as HTMLSelectElement).value;
    void reload({ via: value || undefined, pageCursor: undefined }, false, tabPanel());
  });
  content.querySelectorAll<HTMLElement>(".tab-panel [data-board] [data-index]").forEach((row) => {
    const shown = boards[Number(row.closest<HTMLElement>("[data-board]")!.dataset.board)];
    row.dataset.trip = shown?.stopTimes[Number(row.dataset.index)]?.tripId ?? "";
  });
  if (focused) content.querySelector<HTMLElement>(`.tab-panel [data-action="${focused}"]:not(:disabled)`)?.focus();
  else if (focusedRow) [...content.querySelectorAll<HTMLElement>(".tab-panel [data-trip]")].find((row) => row.dataset.trip === focusedRow)?.focus({ preventScroll: true });
}

/** The station of [data] has a board of its country, and departures below it. */
function fillsBoard(data: DeparturesResult): boolean {
  const country = countryBoard(data);
  return !!country && data.stopTimes.some((st) => !country.onBoard(st));
}

/** Number of the last board request: the answers of the previous ones (another tab clicked meanwhile) are ignored. */
let lastReload = 0;

/** How long a board loaded is shown again without being asked again (a tab clicked back), in ms. */
const BOARD_CACHE_MS = 60_000;

/** A board and when it was loaded. */
interface LoadedBoard {
  data: DeparturesResult;
  at: number;
}

/** Boards loaded, by the arguments of their request, for [BOARD_CACHE_MS]: emptied by a new result of the host. */
const boardCache = new Map<string, LoadedBoard>();

/**
 * The board of [tab] given by the server with the one of the host, which saves a call: undefined for the board of another tab,
 * or loaded more than [BOARD_CACHE_MS] ago (a conversation opened again: the board of now is asked), by the clock of the
 * device (a wrong one only costs the call).
 */
function givenBoard(given: TabBoard | undefined, tab: StationTab): LoadedBoard | undefined {
  const sameLines = (a?: string[], b?: string[]) => JSON.stringify(a) === JSON.stringify(b);
  if (!given || !sameLines(given.modes, tab.modes) || !sameLines(given.lines, tab.lines)) return undefined;
  const at = Date.parse(given.loadedAt);
  return Math.abs(Date.now() - at) < BOARD_CACHE_MS ? { data: given.board, at } : undefined;
}

/** Key of the arguments of a request in [boardCache]: the same whatever the order of the arguments. */
const cacheKey = (args: Args) =>
  JSON.stringify(Object.keys(args).sort((a, b) => a.localeCompare(b)).map((key) => [key, args[key]]).filter(([, value]) => value !== undefined));

/**
 * Shows the board of the arguments of the board with [changes]: the one loaded less than [BOARD_CACHE_MS] ago, unless
 * [fresh]; false when it could not be loaded. Loading, the board is shown busy in [loadingIn] if given, else in the status
 * bar. [resolved]: the board of the call of the host, completed by the view (its tab), not a change of the user. [given]:
 * the board of these arguments, when it is already known.
 */
async function reload(changes: Args, fresh = false, loadingIn: HTMLElement | null = null, resolved = false, given?: LoadedBoard): Promise<boolean> {
  const { pageCursor, ...rest } = changes;
  const page = typeof pageCursor === "string" ? pageCursor : undefined;
  const stop = current?.kind === "departures" ? current.stop : undefined;
  // 'stop' is required by the schema of departures: a host may check the arguments of the calls of the views
  boardArgs = { ...boardArgs, ...rest, stopId: boardArgs.stopId ?? stop?.stopId, stop: boardArgs.stop ?? stop?.name };
  const request = ++lastReload;
  const args = { ...boardArgs, pageCursor };
  const key = cacheKey(args);
  if (given) boardCache.set(key, given);
  const cached = boardCache.get(key);
  if (!fresh && cached && Date.now() - cached.at < BOARD_CACHE_MS) {
    boardPage = page;
    boardLoadedAt = cached.at;
    show(cached.data, false, resolved);
    return true;
  }
  loadingIn?.setAttribute("aria-busy", "true");
  try {
    const data = await callTool<DeparturesResult>(app, "departures", args, { quiet: !!loadingIn });
    boardCache.set(key, { data, at: Date.now() });
    if (request === lastReload) {
      boardPage = page;
      boardLoadedAt = Date.now();
      show(data, false, resolved);
    }
    return true;
  } catch {
    // reported in the status bar
    return false;
  } finally {
    if (request === lastReload) loadingIn?.removeAttribute("aria-busy");
  }
}

/**
 * Opens a trip: in a panel beside the boards in fullscreen (loading in the panel, the boards left as they are), else
 * in place of the board.
 */
async function openTrip(tripId: string, realTimeTripId?: string): Promise<void> {
  // the trip of the other feed, if any, gives its real time
  const args = realTimeTripId ? { tripId, realTimeTripId } : { tripId };
  if (!isFullscreen() || current?.kind !== "departures") {
    try {
      const trip = await callTool<TripResult>(app, "trip_details", args);
      tripArgs = args;
      show(trip, true);
      // opened from the bottom of a long board: its top brought back into view, the view (sized to its content)
      // scrolling in the page of the host
      document.querySelector("header")?.scrollIntoView?.({ block: "nearest" });
    } catch {
      // reported in the status bar
    }
    return;
  }
  panelTripId = tripId;
  panelTripArgs = args;
  panelTrip = null;
  updateTripPanel();
  // on a phone, the panel above the boards, which scroll together: brought into view from a departure lower down
  content.querySelector(".trip-panel")?.scrollIntoView?.({ block: "nearest" });
  await loadPanelTrip(tripId, args);
}

/** Fullscreen: loads the trip [tripId] of the panel (shown loading, or the trip loaded before while refreshed). */
async function loadPanelTrip(tripId: string, args: Args): Promise<void> {
  try {
    const trip = await callTool<TripResult>(app, "trip_details", args, { quiet: true });
    // another trip clicked, or the panel closed, meanwhile
    if (panelTripId !== tripId) return;
    panelTrip = trip;
  } catch {
    // reported in the status bar; a trip shown is kept
    if (panelTripId === tripId && !panelTrip) closeTripPanel();
  }
  updateTripPanel();
}

/** The screens to go back to: the boards under a trip, those beside the trip panel in fullscreen. */
const tellBackDepth = (): void => setBackDepth(history.length + (panelTripId ? 1 : 0));

function closeTripPanel(): void {
  panelTrip = null;
  panelTripId = null;
}

/** Fullscreen: shows the trip panel, or removes it, and marks the departure of its trip, the boards left as they are. */
function updateTripPanel(): void {
  tellBackDepth();
  const boards = content.querySelector<HTMLElement>(".boards");
  if (!boards) return;
  boards.querySelector(".trip-panel")?.remove();
  boards.insertAdjacentHTML("beforeend", tripPanel());
  boards.style.gridTemplateColumns = boardTracks(shownBoards.length);
  placeTrains();
  boards.querySelectorAll<HTMLElement>("[data-board]").forEach((column) => {
    const board = shownBoards[Number(column.dataset.board)];
    column.querySelectorAll<HTMLElement>("[data-index]").forEach((row) => {
      row.classList.toggle("open", board?.stopTimes[Number(row.dataset.index)]?.tripId === panelTripId);
    });
  });
}

content.addEventListener("click", (e) => {
  const target = e.target as HTMLElement;
  if (target.closest("[data-action=close-trip]")) {
    closeTripPanel();
    updateTripPanel();
    return;
  }
  // a departure of a board (the columns of the fullscreen boards may be drawn again on their own)
  const row = target.closest<HTMLElement>("[data-board] [data-index]");
  const board = row ? shownBoards[Number(row.closest<HTMLElement>("[data-board]")!.dataset.board)] : undefined;
  const departure = board?.stopTimes[Number(row!.dataset.index)];
  if (!departure) return;
  tripFrom = { place: board!.stop, scheduledTime: departure.scheduledTime ?? departure.time, arriveBy: board!.arriveBy };
  void openTrip(departure.tripId, departure.realTimeTripId);
});

clickedByKeyboard(content, "[data-board] [data-index]");

/** Time of a stop of a trip (its departure, else its arrival), and its delay (advance when negative) in minutes. */
function stopTiming(stop: PlaceDto): { actual?: string; scheduled?: string } {
  const departure = stop.departure ?? stop.scheduledDeparture;
  const actual = departure ?? stop.arrival ?? stop.scheduledArrival;
  return { actual, scheduled: departure ? stop.scheduledDeparture : stop.scheduledArrival };
}

/** Stop of a trip: its time, marked after midnight (another day than the [reference]); the station of the board in bold. */
function stopRow(stop: PlaceDto, color: string, isEnd: boolean, isBoardStop: boolean, reference: string): string {
  const { actual, scheduled } = stopTiming(stop);
  const track = stop.track ? ` <span class="muted">${t("track", { track: esc(stop.track) })}</span>` : "";
  const classes = ["stop", stop.cancelled ? "cancelled" : "", isBoardStop ? "board-stop" : ""].filter(Boolean).join(" ");
  return `
    <li class="${classes}" style="--line:${esc(color)}">
      <span class="dot ${isEnd ? "end" : ""}"></span>
      <span class="time">${stopTimeHtml(actual, scheduled, stop.tz)}${dayShiftMark(actual, reference, stop.tz)}</span>
      <span class="name">${esc(stop.name)}${track}${stop.cancelled ? ` <span class="visually-hidden">${t("departures.cancelled")}</span>` : ""}</span>
    </li>`;
}

/** Icon of the train on the line of a trip, where it is now. */
const vehicle = () =>
  `<span class="vehicle" role="img" title="${t("departures.trainHere")}" aria-label="${t("departures.trainHere")}">${trainFront}</span>`;

/** Stops of the legs of a trip, in the order of their timelines. */
const legStops = (data: TripResult) =>
  data.itinerary.legs.filter((leg) => leg.tripId).map((leg) => ({ leg, stops: [leg.from, ...(leg.intermediateStops ?? []), leg.to] }));

/** Moves the train of the trips shown (the trip in place of the board, or in the panel) every minute. */
let trainTimer: ReturnType<typeof setInterval> | undefined;

/**
 * Puts the train of the trips shown where it is now: on the dot of its stop, or on the line between two stops. Only
 * the icon moves, the rest of the timelines left as they are (and the trip panel where it was scrolled to).
 */
function placeTrains(): void {
  const shown = [
    { root: current?.kind === "trip" ? content.querySelector(".trip") : null, trip: current?.kind === "trip" ? current : null },
    { root: content.querySelector(".trip-panel"), trip: panelTrip },
  ];
  const now = Date.now();
  let any = false;
  for (const { root, trip } of shown) {
    if (!root || !trip) continue;
    any = true;
    root.querySelectorAll(".vehicle, ol.timeline > li.between").forEach((el) => el.remove());
    root.querySelectorAll("li.stop.train-here").forEach((li) => li.classList.remove("train-here"));
    const timelines = root.querySelectorAll("ol.timeline");
    legStops(trip).forEach(({ stops }, i) => {
      const position = trainPosition(stops, now);
      const row = position && timelines[i]?.children[stops.indexOf("at" in position ? position.at : position.after)];
      if (!row) return;
      if ("at" in position) {
        row.classList.add("train-here");
        row.insertAdjacentHTML("afterbegin", vehicle());
      } else row.insertAdjacentHTML("afterend", `<li class="between">${vehicle()}</li>`);
    });
  }
  if (any) trainTimer ??= setInterval(placeTrains, 60_000);
  else {
    clearInterval(trainTimer);
    trainTimer = undefined;
  }
}

const ms = (iso?: string) => (iso ? Date.parse(iso) : Number.NaN);

/**
 * Where the train of the [stops] (of a leg) is at [now]: at a stop (between its arrival and its departure), or between
 * a stop and the next one; null before its departure from the first stop, from its arrival at the last one. The
 * cancelled stops are passed by.
 */
function trainPosition(stops: PlaceDto[], now: number): { at: PlaceDto } | { after: PlaceDto } | null {
  const served = stops.filter((s) => !s.cancelled);
  for (let i = 0; i < served.length; i++) {
    const stop = served[i];
    const arrival = ms(stop.arrival ?? stop.scheduledArrival);
    const departure = ms(stop.departure ?? stop.scheduledDeparture);
    if (i === served.length - 1) return null;
    if (i > 0 && arrival <= now && now < departure) return { at: stop };
    const next = served[i + 1];
    if (departure <= now && now < ms(next.arrival ?? next.scheduledArrival ?? next.departure ?? next.scheduledDeparture)) return { after: stop };
  }
  return null;
}

const normalized = (name: string) => name.normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase().trim();

/** Distance in km between two places (equirectangular: a few km at most). */
function distanceKm(a: PlaceDto, b: PlaceDto): number {
  const x = ((b.lon - a.lon) * Math.PI) / 180 * Math.cos((((a.lat + b.lat) / 2) * Math.PI) / 180);
  const y = ((b.lat - a.lat) * Math.PI) / 180;
  return Math.hypot(x, y) * 6371;
}

/**
 * Stop of the [stops] of a trip at the station of the board it was opened [from]. The stops of the trip may come from
 * another feed than the board (another id, the name of a hall): the one of the same id or name, or the nearest within
 * 1 km, the one at the scheduled time of the departure first (a trip through the station twice).
 */
function boardStopOf(stops: PlaceDto[], from: BoardStop): PlaceDto | undefined {
  const name = normalized(from.place.name);
  const named = (s: PlaceDto) => (!!s.stopId && s.stopId === from.place.stopId) || normalized(s.name) === name;
  const near = stops.filter((s) => named(s) || distanceKm(s, from.place) < 1);
  const at = ms(from.scheduledTime);
  const onTime = near.find((s) => ms(from.arriveBy ? s.scheduledArrival : s.scheduledDeparture) === at);
  const nearest = near.reduce<PlaceDto | undefined>((best, s) => (!best || distanceKm(s, from.place) < distanceKm(best, from.place) ? s : best), undefined);
  return onTime ?? near.find(named) ?? nearest;
}

/** Title and subtitle of a trip. */
function tripHeading(data: TripResult): { title: string; subtitle: string; cancelled: boolean } {
  const main = data.itinerary.legs.find((leg) => leg.tripId) ?? data.itinerary.legs[0];
  if (!main) return { title: data.tripId, subtitle: "", cancelled: false };
  const agency = main.agency ? ` · ${main.agency}` : "";
  const { mission, direction } = legDirection(main);
  return {
    title: route([main.line, mission].filter(Boolean).join(" "), direction),
    subtitle: `${day(main.startTime, main.from.tz)} · ${duration(data.itinerary.durationSeconds)}${agency}`,
    // all its stops: a train cancelled on a part of its trip has its other stops
    cancelled: legStops(data).flatMap(({ stops }) => stops).every((stop) => stop.cancelled),
  };
}

/** Mission code of the train of [leg] (its number in its title), if any, and where it goes. */
function legHeading(leg: LegDto): string {
  const { mission, direction } = legDirection(leg);
  const to = esc(direction);
  if (!mission) return `<span>${to}</span>`;
  const code = `<strong class="mission" title="${esc(leg.trainNumber)}">${esc(mission)}</strong>`;
  return `<span>${route(code, to)}</span>`;
}

/**
 * Stops of the legs of a trip, as a timeline in the color of their line: the station of the board it was opened from
 * in bold. The train is put on it once shown (see placeTrains).
 */
function tripTimeline(data: TripResult): string {
  const legs = legStops(data);
  // the day of the heading: the one the train starts
  const start = legs[0]?.leg;
  const reference = start ? askedDay(start.startTime, start.from.tz) : "";
  const boardStop = tripFrom ? boardStopOf(legs.flatMap(({ stops }) => stops), tripFrom) : undefined;
  return legs
    .map(({ leg, stops }) => {
      const color = leg.routeColor ?? "#888";
      const rows = stops.map((s, i) => stopRow(s, color, i === 0 || i === stops.length - 1, s === boardStop, reference));
      return `
        <div class="toolbar">${lineBadge(leg.mode, leg.line, leg.routeColor, leg.routeTextColor, leg.train)} ${legHeading(leg)}</div>
        ${alertList(alertsOf(data.alerts, leg.alerts), leg.from.tz)}
        <ol class="timeline" style="--line:${esc(color)}">${rows.join("")}</ol>`;
    })
    .join("");
}

/** Tells that the train of a trip is cancelled, if [cancelled]: its stops struck out in red would not say it to everyone. */
const cancelledBanner = (cancelled: boolean): string => (cancelled ? `<p class="trip-cancelled">${t("departures.cancelled")}</p>` : "");

function renderTrip(data: TripResult): void {
  const heading = tripHeading(data);
  title.textContent = heading.title;
  subtitle.textContent = heading.subtitle;
  shownTabs = null;
  content.innerHTML = `
    <div class="toolbar"><button type="button" id="back" ${history.length ? "" : "hidden"}>${arrowLeft}<span>${t("departures.backToBoard")}</span></button></div>
    ${cancelledBanner(heading.cancelled)}
    <div class="trip">${tripTimeline(data)}</div>`;
  placeTrains();
  document.getElementById("back")?.addEventListener("click", () => goBack(history.length - 1));
}

/** Back to the board a trip was opened from, by its button or by the browser: [depth] screens left to go back to. */
function goBack(depth: number): void {
  if (panelTripId && depth <= history.length) {
    closeTripPanel();
    updateTripPanel();
  }
  const previous = history[depth];
  if (!previous) return;
  history.length = depth;
  show(previous, false);
  void loadOpposite();
}

/** Fullscreen: panel of the trip opened from the boards (or loading), with a button to close it. */
function tripPanel(): string {
  if (!panelTripId) return "";
  const heading = panelTrip ? tripHeading(panelTrip) : { title: t("loading"), subtitle: "", cancelled: false };
  const close = `<button type="button" class="ghost icon" data-action="close-trip" title="${t("close")}" aria-label="${t("close")}">✕</button>`;
  return `
    <aside class="trip-panel" aria-label="${esc(heading.title)}" aria-busy="${!panelTrip}">
      <div class="trip-panel-head"><strong>${esc(heading.title)}</strong>${close}</div>
      ${panelTrip ? `<div class="muted">${esc(heading.subtitle)}</div>${cancelledBanner(heading.cancelled)}${tripTimeline(panelTrip)}` : ""}
    </aside>`;
}

const style = document.createElement("style");
style.textContent = `
  table.board { width: 100%; border-collapse: collapse; }
  table.board td { padding: 8px 6px; border-bottom: 1px solid var(--color-border-secondary); vertical-align: top; }
  table.board tr:last-child td { border-bottom: 0; }
  table.board tr.clickable { cursor: pointer; }
  table.board tr.clickable:hover td { background: var(--color-background-secondary); }
  /* the departures gone, before the time of the board: "earlier" pages back */
  table.board tr.past td { opacity: 0.5; }
  table.board td:first-child { white-space: nowrap; font-variant-numeric: tabular-nums; font-weight: 600; }
  table.board td:last-child { text-align: end; }
  table.board .scheduled { font-weight: 400; }
  /* a phone: columns of a set width, their texts on several lines (a long line name, "IC 16170/1 Karkonosze", would push
     the destination and the track out of the screen) */
  @media (max-width: 480px) {
    table.board { table-layout: fixed; }
    table.board td { padding: 8px 4px; overflow-wrap: anywhere; }
    table.board td:nth-child(1) { width: 21%; white-space: normal; }
    table.board td:nth-child(2) { width: 25%; }
    table.board td:nth-child(4) { width: 17%; }
    table.board .badge { max-width: 100%; box-sizing: border-box; padding: 1px 4px; font-size: 12px; white-space: normal; }
    table.board .badge.sncf-train { flex-wrap: wrap; }
    table.board .track { height: auto; min-height: 22px; padding: 1px 4px; white-space: normal; overflow-wrap: anywhere; text-align: center; }
  }
  .toolbar select.destination { min-width: 0; max-width: min(240px, 45vw); text-overflow: ellipsis; }
  .tabs { display: flex; gap: 2px; overflow-x: auto; border-bottom: 1px solid var(--color-border-secondary); scrollbar-width: none; }
  .tabs > button { flex: none; min-height: 36px; padding: 0 10px; border: 0; border-radius: 0; background: transparent;
    box-shadow: inset 0 -2px 0 transparent; color: var(--color-text-secondary); }
  .tabs > button:hover:not(:disabled) { background: transparent; color: var(--color-text-primary); box-shadow: inset 0 -2px 0 var(--color-border-primary); }
  .tabs > button[aria-selected="true"] { color: var(--color-text-primary); font-weight: 600; box-shadow: inset 0 -2px 0 var(--accent); }
  .tabs > button:focus-visible { box-shadow: inset 0 0 0 2px var(--accent-soft), inset 0 -2px 0 var(--accent); }
  /* the board under the tabs, laid out as the content (see #content), filling the fullscreen view */
  .tab-panel { display: flex; flex-direction: column; gap: 12px; flex: 1; min-height: 0; }
  .tab-panel[aria-busy="true"] { opacity: 0.5; cursor: progress; transition: opacity 0.2s 0.15s; }
  .tabs .sncf-line svg { width: 1.25rem; height: 1.25rem; }
  ol.timeline { list-style: none; margin: 0 0 8px; padding: 0; }
  ol.timeline .stop { display: grid; grid-template-columns: 18px 104px 1fr; align-items: center; min-height: 28px; position: relative; }
  ol.timeline .stop::before { content: ""; position: absolute; inset-inline-start: 7px; top: 0; bottom: 0; width: 4px; background: var(--line); }
  ol.timeline .stop:first-child::before { top: 50%; }
  ol.timeline .stop:last-child::before { bottom: 50%; }
  ol.timeline .dot { width: 10px; height: 10px; margin-inline-start: 4px; border-radius: 50%; background: var(--color-background-primary); border: 2px solid var(--line); z-index: 1; }
  ol.timeline .dot.end { width: 14px; height: 14px; margin-inline-start: 2px; }
  /* room for the train on the dot of its stop */
  ol.timeline .time { padding-inline-start: 6px; font-variant-numeric: tabular-nums; }
  ol.timeline .board-stop .name { font-weight: 700; }
  /* the train where it is now: on the dot of its stop, or on the line between two stops */
  ol.timeline .between { display: grid; grid-template-columns: 18px; min-height: 26px; align-items: center; position: relative; }
  ol.timeline .between::before { content: ""; position: absolute; inset-inline-start: 7px; top: 0; bottom: 0; width: 4px; background: var(--line); }
  ol.timeline .stop.train-here > .dot { display: none; }
  ol.timeline .vehicle { display: flex; align-items: center; justify-content: center; width: 22px; height: 22px; margin-inline-start: -2px; border-radius: 50%;
    background: var(--line); color: #fff; z-index: 1; box-shadow: 0 0 0 2px var(--color-background-primary); }
  .trip-panel ol.timeline .vehicle { box-shadow: 0 0 0 2px var(--color-background-secondary); }
  ol.timeline .vehicle svg { width: 15px; height: 15px; }

  .trip-cancelled { margin: 0; width: fit-content; padding: 3px 10px; border-radius: var(--border-radius-sm); background: #b93535; color: #fff; font-weight: 700; }
  .trip-cancelled::first-letter { text-transform: uppercase; }

  table.board tr.open td { background: var(--accent-soft); }

  .clock { font-size: var(--font-text-sm-size); font-weight: 600; font-variant-numeric: tabular-nums; white-space: nowrap; }

  /* fullscreen: the departures and the arrivals side by side, in bigger type, each scrolling on its own; the trip
     opened beside them; on a phone, one board at a time (a button switching them), the trip above it */
  :root[data-display-mode="fullscreen"] .clock { font-size: 20px; font-weight: 700; }
  .boards { display: grid; gap: 10px; flex: 1; min-height: 0; grid-template-rows: minmax(0, 1fr); }
  .board-column { display: flex; flex-direction: column; gap: 6px; min-height: 0; min-width: 0; }
  .board-head { margin: 0; font-size: var(--font-heading-sm-size); font-weight: 600; }
  .board-switch { display: none; }
  .board-scroll { flex: 1; min-height: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 12px; }
  .board-scroll > * { flex: none; }
  .board-scroll > p, .board-scroll > h3 { margin: 0; }
  .trip-panel { display: flex; flex-direction: column; gap: 8px; min-height: 0; overflow-y: auto; padding: 12px;
    border: 1px solid var(--color-border-secondary); border-radius: var(--border-radius-md); background: var(--color-background-secondary); }
  .trip-panel-head { display: flex; align-items: center; gap: 8px; }
  .trip-panel-head strong { flex: 1; min-width: 0; }
  .trip-panel ol.timeline .dot { background: var(--color-background-secondary); }
  :root[data-display-mode="fullscreen"] table.board { font-size: 15px; }
  :root[data-display-mode="fullscreen"] .trip { overflow-y: auto; min-height: 0; }
  @media (max-width: 640px) {
    :root[data-display-mode="fullscreen"] .boards { grid-template-columns: minmax(0, 1fr) !important; grid-template-rows: none;
      grid-auto-rows: max-content; overflow-y: auto; }
    :root[data-display-mode="fullscreen"] .board-scroll { overflow: visible; }
    /* no room for both boards: one of them, the other one a button away */
    :root[data-display-mode="fullscreen"] .board-switch { display: inline-flex; }
    :root[data-display-mode="fullscreen"] .board-head { display: none; }
    .boards[data-shown="departures"] .board-column[data-direction="arrivals"],
    .boards[data-shown="arrivals"] .board-column[data-direction="departures"] { display: none; }
    /* the destination filters the departures only */
    :root[data-display-mode="fullscreen"] .tab-panel:has(.boards[data-shown="arrivals"]) select.destination { visibility: hidden; }
    .trip-panel { order: -1; overflow: visible; }
  }
  ${countryBoardsCss}
`;
document.head.appendChild(style);
