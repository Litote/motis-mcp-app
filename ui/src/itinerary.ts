// Journey planner: itineraries (plan_journey) as a list, the selected one on a map.
import L from "leaflet";
import { callTool, callToolResult, setShared, setStatus, startView, updateModelContext, type Args } from "./shared/app";
import { askedDay, askedMoment, clickedByKeyboard, day, dayShiftMark, delayBadge, delayMinutes, distance, duration, esc, legColors, lineBadge, modeLabel, otherDayNotice, shownSeconds, stopTimeHtml, time, zoneMark } from "./shared/format";
import { language, route, t, transfers, type MessageKey } from "./shared/i18n";
import { alertList, alertMark, alertsOf } from "./shared/alerts";
import { check, chevronLeft, chevronRight, sliders } from "./shared/icons";
import { createMap, decode, fit, isStraight } from "./shared/map";
import { shareLink, shareOrigin } from "./shared/share";
import { legDirection, trainLogo } from "./shared/sncf";
import type { DeparturesResult, ItineraryDto, JourneyResult, LegDto, PlaceDto } from "./shared/types";

const title = document.getElementById("title")!;
const subtitle = document.getElementById("subtitle")!;
const content = document.getElementById("content")!;
/** Transport modes of the options panel: groups of MOTIS modes. */
const MODE_GROUPS: Record<string, string[]> = {
  train: ["RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"],
  metro: ["SUBWAY"],
  tram: ["TRAM"],
  bus: ["BUS", "COACH"],
  ferry: ["FERRY"],
  other: ["FUNICULAR", "AERIAL_LIFT", "AIRPLANE", "OTHER"],
};
const WALKING_SPEEDS = ["SLOW", "NORMAL", "FAST"];
const TRANSFER_MARGINS = ["NORMAL", "COMFORTABLE"];
const BIKES = ["NONE", "TO_STATION", "ON_BOARD"];

const choices = (name: string, values: string[]) =>
  values
    .map((v) => {
      const key = `options.${name}.${v}` as MessageKey;
      return `<option value="${v}" data-i18n="${key}">${t(key)}</option>`;
    })
    .join("");

const modeCheckbox = (group: string) => {
  const key = `options.mode.${group}` as MessageKey;
  return `<label class="chip-toggle"><input type="checkbox" name="mode" value="${group}" checked>${check}<span data-i18n="${key}">${t(key)}</span></label>`;
};

content.innerHTML = `
  <div class="toolbar">
    <div class="button-group">
      <button type="button" id="earlier">${chevronLeft}<span data-i18n="earlier">${t("earlier")}</span></button>
      <button type="button" id="later"><span data-i18n="later">${t("later")}</span>${chevronRight}</button>
    </div>
    <span class="spacer"></span>
    <button type="button" id="options-toggle" aria-expanded="false" aria-controls="options">${sliders}<span data-i18n="itinerary.options">${t("itinerary.options")}</span></button>
  </div>
  <form id="options" class="options" hidden>
    <div class="option-row">
      <div class="segmented">
        <label><input type="radio" name="arriveBy" value="false" checked><span data-i18n="options.leaveAt">${t("options.leaveAt")}</span></label>
        <label><input type="radio" name="arriveBy" value="true"><span data-i18n="options.arriveBy">${t("options.arriveBy")}</span></label>
      </div>
      <input type="datetime-local" name="time" aria-labelledby="options-time">
      <span id="options-time" class="muted" data-i18n="options.time">${t("options.time")}</span>
    </div>
    <fieldset>
      <legend data-i18n="options.modes">${t("options.modes")}</legend>
      <div class="option-row">${Object.keys(MODE_GROUPS).map(modeCheckbox).join("")}</div>
    </fieldset>
    <div class="option-grid">
      <label><span data-i18n="options.maxTransfers">${t("options.maxTransfers")}</span>
        <select name="maxTransfers">
          <option value="" data-i18n="options.anyTransfers">${t("options.anyTransfers")}</option>
          ${[0, 1, 2, 3, 4].map((n) => `<option value="${n}">${n}</option>`).join("")}
        </select></label>
      <label title="${t("options.maxWalkHint")}" data-i18n-title="options.maxWalkHint"><span data-i18n="options.maxWalk">${t("options.maxWalk")}</span>
        <input type="number" name="maxWalkMinutes" min="1" max="60" step="1"></label>
      <label><span data-i18n="options.walkingSpeed">${t("options.walkingSpeed")}</span>
        <select name="walkingSpeed">${choices("walkingSpeed", WALKING_SPEEDS)}</select></label>
      <label><span data-i18n="options.transferMargin">${t("options.transferMargin")}</span>
        <select name="transferMargin">${choices("transferMargin", TRANSFER_MARGINS)}</select></label>
      <label><span data-i18n="options.bike">${t("options.bike")}</span>
        <select name="bike">${choices("bike", BIKES)}</select></label>
      <label class="check"><input type="checkbox" name="wheelchair"> <span data-i18n="options.wheelchair">${t("options.wheelchair")}</span></label>
    </div>
    <div class="options-footer"><button type="submit" class="primary" data-i18n="options.search">${t("options.search")}</button></div>
  </form>
  <div id="notice"></div>
  <div class="journey">
    <ul id="itineraries" class="list"></ul>
    <div class="route">
      <div id="map" class="map"></div>
      <ol id="legs" class="legs"></ol>
    </div>
  </div>`;

const notice = document.getElementById("notice")!;
const list = document.getElementById("itineraries")!;
const legsList = document.getElementById("legs")!;
const earlier = document.getElementById("earlier") as HTMLButtonElement;
const later = document.getElementById("later") as HTMLButtonElement;
const optionsToggle = document.getElementById("options-toggle") as HTMLButtonElement;
const options = document.getElementById("options") as HTMLFormElement;
const themedMap = createMap(document.getElementById("map")!);
const { map, setTheme } = themedMap;
const layer = L.featureGroup().addTo(map);

let journey: JourneyResult | null = null;
let planArgs: Args = {};
/** Index of the itinerary shown on the map. */
let selected = -1;
/**
 * The itinerary to select in the result of the call of the host (`itinerary`, an argument of the view, not of the tool,
 * see [itineraryKey]), given by the link of a view where the user chose it.
 */
let wantedItinerary: string | undefined;
/** True when the itineraries shown are another page ('earlier', 'later') than the one of the link: not in it. */
let otherPage = false;
/** Lines of the legs of the selected itinerary, by index of leg, with their weight. */
let legLines: { line: L.Polyline; weight: number }[] = [];
/** Mode groups checked when the options were filled: unchanged, the modes of the call are kept as they are. */
let initialModeGroups = "";

const app = startView("MOTIS journey planner", {
  render: (data, args) => {
    const { itinerary, ...toolArgs } = args;
    planArgs = { ...toolArgs, pageCursor: undefined };
    wantedItinerary = typeof itinerary === "string" ? itinerary : undefined;
    otherPage = false;
    render(data as unknown as JourneyResult);
    fillOptions(planArgs);
  },
  themeChanged: (theme) => {
    setTheme(theme);
    // the lines are drawn in the colors of the page: drawn again once the host variables of the theme are applied
    queueMicrotask(() => {
      if (journey && selected >= 0) select(selected, false);
    });
  },
  refresh,
});

/** Plans the journey again, leaving now: the time asked (a departure or an arrival) and the end of its window are left out. */
async function refresh(): Promise<void> {
  const { time: _time, arriveBy: _arriveBy, until: _until, pageCursor: _pageCursor, ...rest } = planArgs;
  const args: Args = {
    ...rest,
    from: planArgs.from ?? (journey ? `${journey.from.lat},${journey.from.lon}` : undefined),
    to: planArgs.to ?? (journey ? `${journey.to.lat},${journey.to.lon}` : undefined),
  };
  const { data, text } = await callToolResult<JourneyResult>(app, "plan_journey", args);
  planArgs = args;
  otherPage = false;
  setShared("plan_journey", planArgs);
  render(data);
  fillOptions(planArgs);
  await updateModelContext(app, `The user refreshed the journey planner view for now: plan_journey was called again with ${JSON.stringify(args)}.\n${text}`);
}

/** Name of a place: the ends of a journey given as coordinates, named `START` and `END` by MOTIS, are translated. */
function placeName(place: PlaceDto): string {
  if (!place.stopId && place.name === "START") return t("itinerary.start");
  if (!place.stopId && place.name === "END") return t("itinerary.end");
  return place.name;
}

/** Name of an end of the journey, with its area when the name does not tell it: `Saint Michel (Bordeaux)`. */
function endName(place: PlaceDto): string {
  const name = placeName(place);
  const area = place.area && !name.toLowerCase().includes(place.area.toLowerCase()) ? place.area : undefined;
  return area ? `${name} (${area})` : name;
}

/** All the itineraries: public transport ones, then direct ones (walk, bike...). */
const allItineraries = (j: JourneyResult): ItineraryDto[] => [...j.itineraries, ...j.direct];

/** Day asked of the journeys shown: the times of the other days are marked "+1", "J+1"… */
let reference: string | undefined;

/** [iso] time in the time zone [tz], marked when on another day than the one asked. */
const timeOfDay = (iso: string | null | undefined, tz?: string | null) =>
  `${time(iso, tz)}${dayShiftMark(iso, reference, tz)}`;

/**
 * Time zones of the ends of [it]: those of the places of the journey, else of its own first and last stops. An address or
 * a city has no time zone: without the one of the stop, its time would be shown in the time zone of the browser.
 */
function endTimeZones(data: JourneyResult, it: ItineraryDto | undefined): { from?: string; to?: string } {
  const zones = (it?.legs ?? []).flatMap((leg) => [leg.from.tz, leg.to.tz]).filter(Boolean);
  return { from: data.from.tz ?? zones[0], to: data.to.tz ?? zones.at(-1) };
}

/** The start and the end are the same place: only a walk of no distance is found. */
function samePlaceNotice(data: JourneyResult): string {
  const [walk] = data.direct;
  const same = !data.itineraries.length && walk?.legs.every((leg) => !leg.tripId && (leg.distanceMeters ?? 0) < 1);
  return same ? `<p class="other-day" role="status">${esc(t("itinerary.samePlace"))}</p>` : "";
}

/** Time of [it] compared to the one asked: its arrival for a search by arrival, else its departure. */
const askedEnd = (it: ItineraryDto | undefined): string | undefined => (planArgs.arriveBy === true ? it?.endTime : it?.startTime);

function render(data: JourneyResult): void {
  journey = data;
  title.textContent = route(endName(data.from), endName(data.to));
  const first = data.itineraries[0] ?? data.direct[0];
  const tz = endTimeZones(data, first).from;
  reference = askedDay(planArgs.time, tz);
  // the time asked, but on the next pages: a first train after midnight is then on another day than the header
  subtitle.textContent = (otherPage ? undefined : askedMoment(planArgs.time, tz)) ?? (first ? day(first.startTime, tz) : "");
  notice.innerHTML = otherPage ? "" : samePlaceNotice(data) || otherDayNotice(planArgs.time, askedEnd(first), tz);
  earlier.disabled = !data.previousPageCursor;
  later.disabled = !data.nextPageCursor;

  const itineraries = allItineraries(data);
  list.innerHTML = itineraries.length
    ? itineraries
        .map((it, i) => {
          const transit = it.legs.filter((l) => l.tripId || l.line);
          const badges = (transit.length ? transit : it.legs)
            .map((l) => lineBadge(l.mode, l.line ?? modeLabel(l.mode), l.routeColor, l.routeTextColor, l.train))
            .join(" ");
          const zones = endTimeZones(data, it);
          const alerts = alertsOf(data.alerts, [...new Set(it.legs.flatMap((l) => l.alerts ?? []))]);
          return `
          <li class="clickable" data-index="${i}" tabindex="0">
            <div class="trip-head"><strong>${route(timeOfDay(it.startTime, zones.from), timeOfDay(it.endTime, zones.to) + zoneMark(it.endTime, zones.to, { iso: it.startTime, tz: zones.from }))}</strong>
              <span class="muted">${duration(shownSeconds(it.startTime, it.endTime))} · ${i >= data.itineraries.length ? t("itinerary.direct") : transfers(it.transfers)}</span></div>
            <div class="badges">${badges}${alertMark(alerts)}</div>
          </li>`;
        })
        .join("")
    : `<li class="muted">${t("itinerary.none")}</li>`;
  // the itinerary of the link, looked for in this result only
  const wanted = wantedIndex(data);
  if (itineraries.length) select(Math.max(0, wanted));
  else {
    layer.clearLayers();
    legsList.innerHTML = "";
  }
}

/**
 * The name of the itinerary at [index] of [data] in a link (`itinerary`), as the server (ChosenItinerary): one by public
 * transport by its rank, from 1 (a link leaving now shows the itinerary of this rank when opened, not a train gone since);
 * a direct one (walk, bike…) by its mode, its times being those of the request.
 */
function itineraryKey(data: JourneyResult, index: number): string {
  if (index < data.itineraries.length) return String(index + 1);
  return data.direct[index - data.itineraries.length]?.legs[0]?.mode ?? "";
}

/**
 * The scheduled departure of the first leg and arrival of the last one of [itinerary], in milliseconds: how the links
 * made before the ranks named an itinerary by public transport (an ISO-8601 interval).
 */
function scheduledTimes(itinerary: ItineraryDto): number[] {
  const departure = itinerary.legs[0]?.scheduledStartTime ?? itinerary.startTime;
  const arrival = itinerary.legs.at(-1)?.scheduledEndTime ?? itinerary.endTime;
  return [Date.parse(departure), Date.parse(arrival)];
}

/** Index in the itineraries of [data] of the one asked by the link ([wantedItinerary]), used once; -1 when none or not found. */
function wantedIndex(data: JourneyResult): number {
  const wanted = wantedItinerary?.trim();
  wantedItinerary = undefined;
  if (!wanted) return -1;
  if (/^[A-Z_]+$/.test(wanted)) {
    const index = data.direct.findIndex((it) => it.legs[0]?.mode === wanted);
    return index < 0 ? -1 : data.itineraries.length + index;
  }
  if (/^[1-9]\d{0,2}$/.test(wanted)) {
    const rank = Number(wanted);
    return rank <= data.itineraries.length ? rank - 1 : -1;
  }
  // a link made before the ranks: the times with an offset ('+' read as a space in a URL)
  const [departure, arrival, ...rest] = wanted.split("/").map((time) => Date.parse(time.replace(/ (\d\d:\d\d)$/, "+$1")));
  if (rest.length || Number.isNaN(departure) || Number.isNaN(arrival)) return -1;
  return data.itineraries.findIndex((it) => {
    const [d, a] = scheduledTimes(it);
    return d === departure && a === arrival;
  });
}

list.addEventListener("click", (e) => {
  const li = (e.target as HTMLElement).closest<HTMLElement>("li[data-index]");
  if (!li || !journey) return;
  const index = Number(li.dataset.index);
  select(index);
  // the itinerary chosen, in the link and the images of the journey; on another page, the link would not show it
  const it = allItineraries(journey)[index];
  if (it && !otherPage) setShared("plan_journey", { ...planArgs, itinerary: itineraryKey(journey, index) });
});

clickedByKeyboard(list, "li[data-index]");

/** Time of an intermediate stop: its arrival, else its departure. */
const stopTime = (stop: PlaceDto) => stop.arrival ?? stop.departure;

/** Delay (advance when negative) of an intermediate stop, in minutes. */
/**
 * Intermediate stop of a leg: its time, the scheduled one struck out before it when late or early in [realTime], struck
 * out when cancelled.
 */
function intermediateStop(stop: PlaceDto, realTime: boolean): string {
  const at = realTime ? stopTimeHtml(stopTime(stop), stop.scheduledArrival ?? stop.scheduledDeparture, stop.tz) : time(stopTime(stop), stop.tz);
  return `<li class="${stop.cancelled ? "cancelled" : ""}"><span class="time">${at}${dayShiftMark(stopTime(stop), reference, stop.tz)}</span><span>${esc(stop.name)}</span></li>`;
}

/** Intermediate stops of a [leg], each with its time in real time. */
function intermediateStops(leg: LegDto): string {
  return (leg.intermediateStops ?? []).map((stop) => intermediateStop(stop, Boolean(leg.realTime))).join("");
}

/** Modes without trip number for the riders. */
const CITY_MODES = new Set(["BUS", "TRAM", "SUBWAY", "METRO", "FERRY", "FUNICULAR"]);

/** The number of a train beside its line; none for the vehicles of a city, where it is an internal one ("91 50551343" of a bus). */
const riderNumber = (leg: LegDto): string | undefined => (CITY_MODES.has(leg.mode) ? undefined : extraNumber(leg));

/**
 * Train number (or mission code) of a [leg] next to its badge, when the badge does not already show it: in the SNCF
 * badges (logo and number) or in the name of the line ("TER 847459").
 */
function numberOf(leg: LegDto): string {
  const { mission } = legDirection(leg);
  if (mission) return ` <span class="train-number" title="${esc(leg.trainNumber)}">${esc(mission)}</span>`;
  const number = riderNumber(leg);
  // the SNCF badges show the number with the logo
  return number && !trainLogo(leg.train) ? ` <span class="train-number">${esc(number)}</span>` : "";
}

/**
 * Train number of a [leg] without the words already in the name of its line ("703" of the "ICE 703" of the line "ICE"),
 * or undefined when the line names it entirely (the "ICE 703" of the DB feeds).
 */
function extraNumber(leg: LegDto): string | undefined {
  const lineWords = new Set(leg.line?.trim().split(/\s+/) ?? []);
  const rest = (leg.trainNumber?.trim().split(/\s+/) ?? []).filter((w) => w && !lineWords.has(w));
  return rest.length ? rest.join(" ") : undefined;
}

function transitDescription(leg: LegDto, index: number): string {
  const intermediate = leg.intermediateStops ?? [];
  const track = leg.from.track ? ` · ${t("track", { track: esc(leg.from.track) })}` : "";
  const agency = leg.agency ? ` · ${esc(leg.agency)}` : "";
  // the intermediate stops, those unfolded: the arrival is the next step of the timeline
  const stops = intermediate.length ? t("itinerary.stops", { count: intermediate.length }) : t("itinerary.nonstop");
  const info = `${stops}${track}${agency}`;
  // the intermediate stops unfold under the leg, without moving the map
  const detail = intermediate.length
    ? `<details class="stops"><summary class="detail">${chevronRight}<span>${info}</span></summary>` +
      `<ol>${intermediateStops(leg)}</ol></details>`
    : `<div class="detail">${info}</div>`;
  const badge = lineBadge(leg.mode, leg.line, leg.routeColor, leg.routeTextColor, leg.train) + numberOf(leg);
  // the other departures to the same stop (if this one is missed), loaded when unfolded
  const others = leg.from.stopId
    ? `<details class="departures" data-departures="${index}"><summary class="detail">${chevronRight}` +
      `<span>${t("itinerary.otherDepartures", { stop: esc(leg.to.name) })}</span></summary><ol class="other-departures"></ol></details>`
    : "";
  return (
    `<div class="what">${route(badge, esc(legDirection(leg).direction))}</div>` +
    detail +
    others +
    alertList(alertsOf(journey?.alerts, leg.alerts), leg.from.tz)
  );
}

/** The other departures are listed from just before the one of the leg: it first, then the next ones if it is missed. */
const OTHER_DEPARTURES_BEFORE_MS = 60_000;
const OTHER_DEPARTURES_COUNT = 6;
/** Rows of the other departures of each leg, loaded once. */
const otherDeparturesOf = new WeakMap<LegDto, Promise<string>>();

/**
 * Departures of the boarding stop of a [leg] through its arrival stop, from a little before its own departure, as rows
 * of time, line and direction: the trip of the leg marked. Loaded once, again after a failure.
 */
function otherDepartures(leg: LegDto): Promise<string> {
  let rows = otherDeparturesOf.get(leg);
  if (!rows) {
    rows = loadOtherDepartures(leg);
    otherDeparturesOf.set(leg, rows);
    rows.catch(() => otherDeparturesOf.delete(leg));
  }
  return rows;
}

async function loadOtherDepartures(leg: LegDto): Promise<string> {
  const from = Date.parse(leg.scheduledStartTime ?? leg.startTime) - OTHER_DEPARTURES_BEFORE_MS;
  const result = await callTool<DeparturesResult>(
    app,
    "departures",
    { stopId: leg.from.stopId, stop: leg.from.name, time: new Date(from).toISOString(), count: OTHER_DEPARTURES_COUNT, via: leg.to.name },
    { quiet: true },
  );
  const tz = result.stop.tz ?? leg.from.tz;
  const rows = result.stopTimes.map((st) => {
    const at = st.realTime ? stopTimeHtml(st.time, st.scheduledTime, tz) : time(st.time ?? st.scheduledTime, tz);
    const classes = [st.tripId === leg.tripId ? "current" : "", st.cancelled ? "cancelled" : ""].filter(Boolean).join(" ");
    return (
      `<li class="${classes}"><span class="time">${at}${dayShiftMark(st.time ?? st.scheduledTime, reference, tz)}</span>` +
      `<span>${lineBadge(st.mode, st.line, st.routeColor, st.routeTextColor, st.train)}</span><span>${esc(st.headsign)}</span></li>`
    );
  });
  return rows.join("") || `<li class="muted">${t("itinerary.noOtherDeparture")}</li>`;
}

/**
 * Fills the [list] with the other departures of [leg], a message while loading or on failure; then a link to the whole
 * board of the stop at that time, on the web app.
 */
async function showOtherDepartures(list: HTMLElement, leg: LegDto): Promise<void> {
  list.innerHTML = `<li class="muted">${t("explorer.loadingDepartures")}</li>`;
  try {
    list.innerHTML = await otherDepartures(leg);
  } catch (e) {
    list.innerHTML = `<li class="muted">${esc(e instanceof Error ? e.message : String(e))}</li>`;
  }
  const url = boardLink(leg);
  if (!url) return;
  const item = list.appendChild(document.createElement("li"));
  item.className = "full-board";
  item.innerHTML = `<button type="button">${esc(t("itinerary.fullBoard"))}${chevronRight}</button>`;
  // opened by the host: the sandbox of the view may block it
  item.querySelector("button")!.addEventListener("click", () => {
    app.openLink({ url }).catch(() => window.open(url, "_blank", "noopener"));
  });
}

/**
 * Page of the board of the boarding stop of [leg] on the web app, without its share panel: undefined when the server
 * gives no public origin.
 */
function boardLink(leg: LegDto): string | undefined {
  const origin = shareOrigin();
  const link = origin ? shareLink(origin, "departures", boardArgs(leg), language()) : undefined;
  if (!link) return undefined;
  const url = new URL(link);
  url.searchParams.delete("share");
  return url.href;
}

/**
 * Arguments of the board of the boarding stop of [leg] from the time of its other departures: the local time of the
 * stop (the board reads a time without offset in it), else an instant.
 */
function boardArgs(leg: LegDto): Args {
  const from = new Date(Date.parse(leg.scheduledStartTime ?? leg.startTime) - OTHER_DEPARTURES_BEFORE_MS).toISOString();
  const tz = validTimeZone(leg.from.tz ?? undefined);
  return { stop: leg.from.name, stopId: leg.from.stopId, time: tz ? localDateTime(from, tz) : from };
}

/** Start of the itinerary shown and its time zone: the times of the places of another one are marked (see [zoneMark]). */
function startOfShown(): { iso: string; tz?: string } {
  const it = journey && selected >= 0 ? allItineraries(journey)[selected] : undefined;
  return { iso: it?.startTime ?? "", tz: it?.legs.map((leg) => leg.from.tz ?? leg.to.tz).find(Boolean) };
}

/** Leg [index] of the itinerary shown. */
const shownLeg = (index: number): LegDto | undefined => (journey && selected >= 0 ? allItineraries(journey)[selected]?.legs[index] : undefined);

/** A leg in the street: its mode, distance and duration; a change in the same station, between two vehicles, with its wait. */
function streetDescription(leg: LegDto, index: number): string {
  const [before, after] = [shownLeg(index - 1), shownLeg(index + 1)];
  if ((leg.distanceMeters ?? 0) < 1 && before?.tripId && after?.tripId) return `${esc(t("itinerary.transfer"))} · ${duration(shownSeconds(before.endTime, after.startTime))}`;
  return `${esc(modeLabel(leg.mode))} ${distance(leg.distanceMeters)} (${duration(shownSeconds(leg.startTime, leg.endTime))})`;
}

function legDescription(leg: LegDto, index: number, color: string): string {
  const transit = Boolean(leg.tripId);
  const delay = delayMinutes(leg.startTime, leg.scheduledStartTime);
  const delayText = leg.realTime ? delayBadge(delay) : "";
  const what = transit
    ? transitDescription(leg, index)
    : `<div class="what">${streetDescription(leg, index)}</div>`;
  return legRow(leg.startTime, leg.from, transit ? "" : "street", color, what, delayText, index);
}

/**
 * Step of the timeline of the legs: time, rail in the [color] of the leg (dotted in the street), place and leg. A leg
 * (its [index]) is highlighted on the map when hovered, and shown entirely when clicked.
 */
function legRow(at: string, place: PlaceDto, kind: string, color = "", what = "", delayText = "", index?: number): string {
  const leg = index === undefined ? "" : ` data-leg="${index}" tabindex="0"`;
  return `
    <li class="${kind}" style="--leg:${esc(color)}"${leg}>
      <span class="time">${timeOfDay(at, place.tz)}${zoneMark(at, place.tz, startOfShown())}${delayText}</span>
      <span class="rail"></span>
      <div class="body"><div class="place">${esc(placeName(place))}</div> ${what}</div>
    </li>`;
}

function select(index: number, refit = true): void {
  if (!journey) return;
  selected = index;
  const it = allItineraries(journey)[index];
  list.querySelectorAll("li").forEach((li) => {
    const chosen = li.dataset.index === String(index);
    li.classList.toggle("selected", chosen);
    if (chosen) li.setAttribute("aria-current", "true");
    else li.removeAttribute("aria-current");
  });
  layer.clearLayers();
  // the lines are drawn in the colors of the page, to stay readable over the roads in both themes
  const colors = getComputedStyle(document.body);
  for (const leg of it.legs) drawCasing(leg, colors.backgroundColor);
  const legColor = legColors(it.legs);
  legLines = it.legs.map((leg, i) => drawLeg(leg, legColor[i]!));
  drawEnds(it.legs, colors.backgroundColor, colors.color);
  const last = it.legs.at(-1);
  legsList.innerHTML = it.legs.map((leg, i) => legDescription(leg, i, legColor[i]!)).join("") + (last ? legRow(last.endTime, last.to, "end") : "");
  if (refit) fit(themedMap, layer);
}

/** Casing under the line of [leg], in the [background] color. */
function drawCasing(leg: LegDto, background: string): void {
  const weight = leg.tripId ? 11 : 9;
  L.polyline(decode(leg.polyline), { color: background, weight, opacity: 1, interactive: false }).addTo(layer);
}

/** Dashes of the line of a leg: round dots in the street, dashes for a transit leg drawn straight (its path unknown). */
function legDashes(transit: boolean, points: L.LatLngExpression[], leg: LegDto): string | undefined {
  if (!transit) return "0 9";
  return isStraight(points, (leg.intermediateStops?.length ?? 0) + 2) ? "10 8" : undefined;
}

/**
 * Line of [leg] in its [color], with its stops on board; in the street round dots, not to be taken for the railways of the
 * map.
 */
function drawLeg(leg: LegDto, color: string): { line: L.Polyline; weight: number } {
  const transit = Boolean(leg.tripId);
  const weight = transit ? 6 : 5;
  const points = decode(leg.polyline);
  const line = L.polyline(points, {
    color,
    weight,
    opacity: transit ? 0.95 : 1,
    dashArray: legDashes(transit, points, leg),
    lineCap: "round",
    lineJoin: "round",
  })
    .bindTooltip(transit ? `${esc([leg.line, riderNumber(leg)].filter(Boolean).join(" "))} → ${esc(leg.headsign ?? "")}` : esc(modeLabel(leg.mode)), { sticky: true })
    .addTo(layer);
  if (transit) {
    // the boarding stop last, on top of the arrival of the previous leg: its other departures shown when clicked
    for (const stop of [leg.to, leg.from]) {
      const marker = L.circleMarker([stop.lat, stop.lon], { radius: 5, color: "#fff", weight: 2, fillColor: color, fillOpacity: 1 })
        .bindTooltip(esc(stop.name))
        .addTo(layer);
      if (stop === leg.from && stop.stopId) marker.on("click", () => void openStop(marker, leg));
    }
  }
  return { line, weight };
}

/** Popup of the boarding stop of [leg] with its other departures. */
async function openStop(marker: L.CircleMarker, leg: LegDto): Promise<void> {
  // an element, filled in place: the popup would draw a text content again when updated
  const content = document.createElement("div");
  content.innerHTML = `<strong>${esc(leg.from.name)}</strong><div class="muted">${t("itinerary.otherDepartures", { stop: esc(leg.to.name) })}</div>`;
  const list = content.appendChild(document.createElement("ol"));
  list.className = "other-departures";
  marker.bindPopup(content, { maxWidth: 320 }).openPopup();
  await showOtherDepartures(list, leg);
  marker.getPopup()?.update();
}

/** Highlights the leg [index] on the map: thicker, the other legs faded; none when undefined. */
function highlightLeg(index?: number): void {
  legLines.forEach(({ line, weight }, i) => {
    const highlighted = i === index;
    line.setStyle({ weight: highlighted ? weight + 4 : weight, opacity: index === undefined || highlighted ? 1 : 0.35 });
    if (highlighted) line.bringToFront();
  });
}

/** Shows the leg [index] entirely on the map, highlighted. */
function showLeg(index: number): void {
  const leg = legLines[index];
  if (!leg) return;
  highlightLeg(index);
  const b = leg.line.getBounds();
  if (b.isValid()) themedMap.show(b);
}

const legIndex = (e: Event) => {
  // the alerts, the stops and the other departures of a leg unfold, without moving the map
  if ((e.target as HTMLElement).closest(".alerts, .stops, .departures")) return undefined;
  const li = (e.target as HTMLElement).closest<HTMLElement>("li[data-leg]");
  return li ? Number(li.dataset.leg) : undefined;
};
legsList.addEventListener("mouseover", (e) => highlightLeg(legIndex(e)));
legsList.addEventListener("mouseleave", () => highlightLeg());
legsList.addEventListener("focusin", (e) => highlightLeg(legIndex(e)));
legsList.addEventListener("focusout", () => highlightLeg());
legsList.addEventListener("click", (e) => {
  const index = legIndex(e);
  if (index !== undefined) showLeg(index);
});
// the other departures of a leg loaded when unfolded ('toggle' does not bubble)
legsList.addEventListener(
  "toggle",
  (e) => {
    const details = e.target as HTMLDetailsElement;
    const leg = details.open && details.dataset.departures !== undefined ? shownLeg(Number(details.dataset.departures)) : undefined;
    const list = details.querySelector<HTMLElement>(".other-departures");
    if (leg && list && !list.childElementCount) void showOtherDepartures(list, leg);
  },
  true,
);
legsList.addEventListener("keydown", (e) => {
  const index = legIndex(e);
  if (index !== undefined && (e.key === "Enter" || e.key === " ")) {
    e.preventDefault();
    showLeg(index);
  }
});

/** Start of the [legs] as a ring, end as a target, in the [background] and [text] colors of the page. */
function drawEnds(legs: LegDto[], background: string, text: string): void {
  const start = legs[0]?.from;
  const end = legs.at(-1)?.to;
  if (!start || !end) return;
  L.circleMarker([start.lat, start.lon], { radius: 7, color: text, weight: 3, fillColor: background, fillOpacity: 1 })
    .bindTooltip(esc(placeName(start)))
    .addTo(layer);
  L.circleMarker([end.lat, end.lon], { radius: 9, color: background, weight: 2, fillColor: text, fillOpacity: 1 })
    .bindTooltip(esc(placeName(end)))
    .addTo(layer);
  L.circleMarker([end.lat, end.lon], { radius: 3, stroke: false, fillColor: background, fillOpacity: 1, interactive: false }).addTo(layer);
}

async function page(pageCursor?: string): Promise<void> {
  if (!pageCursor) return;
  // the cursor goes on from the itineraries shown, whatever their departure window ('until', refused with a cursor)
  const { until: _until, ...args } = planArgs;
  try {
    const data = await callTool<JourneyResult>(app, "plan_journey", { ...args, pageCursor });
    // another page, not the one of the link: no itinerary chosen any more
    otherPage = true;
    render(data);
    setShared("plan_journey", planArgs);
  } catch {
    // reported in the status bar
  }
}

// ─── Options panel ─────────────────────────────────────────────────────────────

const field = <T extends HTMLInputElement | HTMLSelectElement>(name: string) => options.elements.namedItem(name) as T;
const modeBoxes = () => [...options.querySelectorAll<HTMLInputElement>("input[name=mode]")];
const checkedModeGroups = () =>
  modeBoxes()
    .filter((box) => box.checked)
    .map((box) => box.value)
    .join(",");

/**
 * Time zone of the origin of the journey shown, in which plan_journey reads a time without offset: undefined when
 * unknown (the place of the result has none from station to station, its first stop has one).
 */
const originTimeZone = (): string | undefined => journey?.from.tz ?? journey?.itineraries[0]?.legs[0]?.from.tz ?? undefined;

/** [tz] when the browser knows it. */
function validTimeZone(tz: string | undefined): string | undefined {
  if (!tz) return undefined;
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: tz });
    return tz;
  } catch {
    return undefined;
  }
}

/** Value of the time field when it was filled, and its time zone (undefined: the one of the browser). */
let initialTime = "";
let timeFieldZone: string | undefined;

/**
 * `<input type="datetime-local">` value of an ISO-8601 date-time: as it is without offset (the local time of the
 * origin for plan_journey), else in the time zone [tz] (of the browser when undefined).
 */
function localDateTime(iso: unknown, tz: string | undefined): string {
  if (typeof iso !== "string" || !iso) return "";
  const local = /^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})(:\d{2}(\.\d+)?)?$/.exec(iso.trim());
  if (local) return `${local[1]}T${local[2]}`;
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return "";
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: tz,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  }).formatToParts(date);
  const part = (type: Intl.DateTimeFormatPartTypes) => parts.find((p) => p.type === type)?.value ?? "";
  return `${part("year")}-${part("month")}-${part("day")}T${part("hour")}:${part("minute")}`;
}

/**
 * 'time' of plan_journey from the time field: the one of the call when not changed; else the local time of the origin
 * (without offset) when the field is in its time zone, an instant from the time zone of the browser otherwise.
 */
function timeArg(value: string): unknown {
  if (value === initialTime) return planArgs.time;
  if (!value) return undefined;
  return timeFieldZone ? value : new Date(value).toISOString();
}

/** 'maxWalkMinutes' of plan_journey: the one of the call when not changed (the default of the server when missing). */
function maxWalkArg(value: string): unknown {
  if (value === initialMaxWalk) return planArgs.maxWalkMinutes;
  return value ? Number(value) : undefined;
}

/** Value of the walk field when it was filled. */
let initialMaxWalk = "";

/** Text of a scalar argument, "" when missing or not a scalar. */
const scalar = (value: unknown): string => (typeof value === "string" || typeof value === "number" ? String(value) : "");

function modesOf(value: unknown): string[] {
  const modes = Array.isArray(value) ? value.map(scalar) : scalar(value).split(",");
  return modes.map((m) => m.trim().toUpperCase()).filter(Boolean);
}

const choice = (value: unknown, values: string[], fallback: string) => {
  const upper = scalar(value).toUpperCase();
  return values.includes(upper) ? upper : fallback;
};

/** Fills the options panel with the arguments of the plan_journey call. */
function fillOptions(args: Args): void {
  (options.elements.namedItem("arriveBy") as RadioNodeList).value = String(args.arriveBy === true || args.arriveBy === "true");
  timeFieldZone = validTimeZone(originTimeZone());
  initialTime = localDateTime(args.time, timeFieldZone);
  field<HTMLInputElement>("time").value = initialTime;
  const modes = modesOf(args.modes);
  const all = modes.length === 0 || modes.includes("TRANSIT");
  for (const box of modeBoxes()) box.checked = all || MODE_GROUPS[box.value].some((m) => modes.includes(m));
  initialModeGroups = checkedModeGroups();
  const transfers = scalar(args.maxTransfers);
  const maxTransfers = field<HTMLSelectElement>("maxTransfers");
  if (transfers && ![...maxTransfers.options].some((o) => o.value === transfers)) maxTransfers.add(new Option(transfers, transfers));
  maxTransfers.value = transfers;
  // the walk of the search: the server gives its default when the call has none
  initialMaxWalk = scalar(args.maxWalkMinutes) || (journey?.maxWalkMinutes == null ? "" : String(journey.maxWalkMinutes));
  field<HTMLInputElement>("maxWalkMinutes").value = initialMaxWalk;
  field<HTMLSelectElement>("walkingSpeed").value = choice(args.walkingSpeed, WALKING_SPEEDS, "NORMAL");
  field<HTMLSelectElement>("transferMargin").value = choice(args.transferMargin, TRANSFER_MARGINS, "NORMAL");
  field<HTMLSelectElement>("bike").value = choice(args.bike, BIKES, "NONE");
  field<HTMLInputElement>("wheelchair").checked = args.wheelchair === true || args.wheelchair === "true";
}

/** 'modes' of plan_journey for the checked mode groups: unchanged when not edited, left out when all are checked. */
function modesArg(groups: string): unknown {
  if (groups === initialModeGroups) return planArgs.modes;
  if (groups === Object.keys(MODE_GROUPS).join(",")) return undefined;
  return groups.split(",").flatMap((g) => MODE_GROUPS[g]);
}

/** Arguments of plan_journey from the options panel: the default values are left out. */
function optionArgs(): Args | null {
  const groups = checkedModeGroups();
  if (!groups) return null;
  const time = field<HTMLInputElement>("time").value;
  const maxTransfers = field<HTMLSelectElement>("maxTransfers").value;
  const walkingSpeed = field<HTMLSelectElement>("walkingSpeed").value;
  const transferMargin = field<HTMLSelectElement>("transferMargin").value;
  const bike = field<HTMLSelectElement>("bike").value;
  const arriveBy = (options.elements.namedItem("arriveBy") as RadioNodeList).value === "true" || undefined;
  const args: Args = {
    from: planArgs.from ?? (journey ? `${journey.from.lat},${journey.from.lon}` : undefined),
    to: planArgs.to ?? (journey ? `${journey.to.lat},${journey.to.lon}` : undefined),
    // the names of the places are resolved near it: without it, 'from' may be another place
    position: planArgs.position,
    count: planArgs.count,
    language: planArgs.language,
    time: timeArg(time),
    arriveBy,
    // the departure window of the call is kept while its time is
    until: !arriveBy && timeArg(time) === planArgs.time ? planArgs.until : undefined,
    modes: modesArg(groups),
    maxTransfers: maxTransfers === "" ? undefined : Number(maxTransfers),
    maxWalkMinutes: maxWalkArg(field<HTMLInputElement>("maxWalkMinutes").value),
    walkingSpeed: walkingSpeed === "NORMAL" ? undefined : walkingSpeed,
    wheelchair: field<HTMLInputElement>("wheelchair").checked || undefined,
    transferMargin: transferMargin === "NORMAL" ? undefined : transferMargin,
    bike: bike === "NONE" ? undefined : bike,
  };
  return Object.fromEntries(Object.entries(args).filter(([, v]) => v !== undefined));
}

fillOptions({});

optionsToggle.addEventListener("click", () => {
  options.hidden = !options.hidden;
  optionsToggle.setAttribute("aria-expanded", String(!options.hidden));
});

options.addEventListener("submit", async (e) => {
  e.preventDefault();
  const args = optionArgs();
  if (!args) {
    setStatus(t("options.noMode"), "error");
    // above the options: out of the screen of a phone
    document.getElementById("status")?.scrollIntoView?.({ block: "nearest" });
    return;
  }
  try {
    const { data, text } = await callToolResult<JourneyResult>(app, "plan_journey", args);
    planArgs = args;
    otherPage = false;
    setShared("plan_journey", planArgs);
    // the fields are now those of the call
    initialModeGroups = checkedModeGroups();
    initialTime = field<HTMLInputElement>("time").value;
    initialMaxWalk = field<HTMLInputElement>("maxWalkMinutes").value;
    render(data);
    await updateModelContext(
      app,
      `The user changed the options in the journey planner view: plan_journey was called again with ${JSON.stringify(args)}.\n${text}`,
    );
  } catch {
    // reported in the status bar
  }
});

earlier.addEventListener("click", () => page(journey?.previousPageCursor));
later.addEventListener("click", () => page(journey?.nextPageCursor));

const style = document.createElement("style");
style.textContent = `
  .journey { display: grid; grid-template-columns: minmax(220px, 1fr) 2fr; gap: 10px; }
  @media (max-width: 640px) { .journey { grid-template-columns: 1fr; } }
  #itineraries { max-height: calc(var(--map-height) + 200px); overflow-y: auto; }
  .journey > * { min-width: 0; }

  /* fullscreen: itineraries | map | legs, each column scrolling on its own; on a phone, the itineraries in a row above
     the map, the legs below it */
  :root[data-display-mode="fullscreen"] .journey { flex: 1; min-height: 0;
    grid-template-columns: minmax(220px, 300px) minmax(0, 1fr) minmax(260px, 340px); grid-template-rows: minmax(0, 1fr); }
  :root[data-display-mode="fullscreen"] .journey .route { display: contents; }
  :root[data-display-mode="fullscreen"] #itineraries { max-height: none; padding: 1px; }
  :root[data-display-mode="fullscreen"] .legs { margin: 0; overflow-y: auto; }
  @media (max-width: 640px) {
    :root[data-display-mode="fullscreen"] .journey { grid-template-columns: minmax(0, 1fr);
      grid-template-rows: auto minmax(0, 5fr) minmax(0, 2fr); }
    :root[data-display-mode="fullscreen"] #itineraries { flex-direction: row; overflow-x: auto; overflow-y: hidden; }
    :root[data-display-mode="fullscreen"] #itineraries > li { flex: none; }
    :root[data-display-mode="fullscreen"] #itineraries .badges { display: none; }
  }
  #itineraries .trip-head { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 2px 8px; }
  #itineraries .trip-head strong { font-variant-numeric: tabular-nums; }
  #itineraries .badges { margin-top: 6px; display: flex; flex-wrap: wrap; gap: 4px; }

  /* legs of the selected itinerary, as a timeline: plain rail on board, dotted in the street */
  /* the times in one column, as wide as the widest (12-hour clocks: "上午08:45", "08:45 AM") */
  .legs { display: grid; grid-template-columns: minmax(48px, max-content) 16px minmax(0, 1fr); column-gap: 10px; list-style: none;
    margin: 14px 0 0; padding: 0 2px; }
  .legs > li { grid-column: 1 / -1; display: grid; grid-template-columns: subgrid; border-radius: var(--border-radius-sm); }
  .legs > li[data-leg] { cursor: pointer; }
  .legs > li[data-leg]:hover { background: var(--color-background-secondary); }
  .legs > li[data-leg]:focus-visible { outline: none; box-shadow: var(--focus-ring); }
  .legs .time { font-weight: 600; font-variant-numeric: tabular-nums; line-height: 20px; white-space: nowrap; }
  .legs .time .delay { display: block; width: 0; margin-top: 2px; } /* overflows under the rail, not widening the column */
  .legs .rail { position: relative; }
  .legs .rail::before { content: ""; position: absolute; z-index: 1; top: 4px; inset-inline-start: 2px; width: 12px; height: 12px;
    border: 3px solid var(--leg); border-radius: 50%; background: var(--color-background-primary); }
  .legs .rail::after { content: ""; position: absolute; top: 16px; bottom: -4px; inset-inline-start: 6px; width: 4px; border-radius: 2px; background: var(--leg); }
  .legs .street .rail::after { inset-inline-start: 6.5px; width: 0; border-radius: 0; background: none; border-inline-start: 3px dotted var(--leg); }
  .legs .end .rail::after { display: none; }
  .legs .end .rail::before { border-color: var(--color-text-primary); background: var(--color-text-primary);
    box-shadow: inset 0 0 0 2px var(--color-background-primary); }
  .legs .body { min-width: 0; padding-bottom: 16px; }
  .legs .place { font-weight: 600; line-height: 20px; }
  .legs .what { margin-top: 4px; }
  .legs .street .what { margin-top: 1px; color: var(--color-text-secondary); font-size: var(--font-text-sm-size); }
  .legs .detail { margin-top: 2px; color: var(--color-text-secondary); font-size: var(--font-text-sm-size); }
  .legs :is(.stops, .departures) > summary { display: flex; align-items: center; gap: 2px; width: max-content; max-width: 100%; cursor: pointer;
    list-style: none; color: var(--color-text-primary); text-decoration: underline dotted; text-underline-offset: 3px; }
  .legs :is(.stops, .departures) > summary::-webkit-details-marker { display: none; }
  .legs :is(.stops, .departures) > summary:hover { text-decoration-style: solid; }
  .legs :is(.stops, .departures) > summary:focus-visible { outline: none; box-shadow: var(--focus-ring); border-radius: var(--border-radius-sm); }
  .legs :is(.stops, .departures) > summary .icon { flex: none; width: 14px; height: 14px; margin-inline-start: -2px; transition: transform var(--ease); }
  .legs :is(.stops, .departures)[open] > summary .icon { transform: rotate(90deg); }
  .legs .stops ol { list-style: none; margin: 6px 0 0; padding: 0; font-size: var(--font-text-sm-size); }
  .legs .stops li { display: flex; gap: 8px; padding: 2px 0; }
  .legs .stops .time { flex: none; min-width: 40px; font-weight: 400; line-height: inherit; color: var(--color-text-secondary); }
  .legs .departures { margin-top: 2px; }
  /* other departures of a leg: time, line and direction in columns, the trip of the leg in bold */
  .other-departures { display: grid; grid-template-columns: auto auto minmax(0, 1fr); gap: 4px 8px; align-items: center;
    list-style: none; margin: 6px 0 0; padding: 0; font-size: var(--font-text-sm-size); font-variant-numeric: tabular-nums; }
  .other-departures li { display: contents; }
  .other-departures li.muted, .other-departures li.full-board { display: block; grid-column: 1 / -1; }
  .other-departures .full-board button { display: inline-flex; align-items: center; gap: 2px; padding: 0; border: 0; background: none;
    color: var(--color-text-primary); font: inherit; cursor: pointer; text-decoration: underline; text-underline-offset: 3px; }
  .other-departures .full-board .icon { width: 14px; height: 14px; }
  .other-departures .time { min-width: 0; white-space: nowrap; }
  .other-departures li.current > span { font-weight: 600; color: var(--color-text-primary); }
  .other-departures li.cancelled > span:not(:nth-child(2)) { text-decoration: line-through; color: var(--color-text-secondary); }

  .options { display: flex; flex-direction: column; gap: 14px; padding: 14px; border: 1px solid var(--color-border-secondary);
    border-radius: var(--border-radius-md); background: var(--color-background-secondary); font-size: var(--font-text-sm-size); }
  .options[hidden] { display: none; }
  .options fieldset { border: 0; margin: 0; padding: 0; }
  .options legend, .option-grid label:not(.check) > span { padding: 0; margin-bottom: 6px; font-size: 11px; font-weight: 600;
    letter-spacing: 0.04em; text-transform: uppercase; color: var(--color-text-secondary); }
  .option-row { display: flex; flex-wrap: wrap; gap: 6px 8px; align-items: center; }
  .option-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(170px, 1fr)); gap: 12px; align-items: end; }
  .option-grid label:not(.check) { display: flex; flex-direction: column; }
  .option-grid label:not(.check) > span { margin-bottom: 4px; }
  .option-grid label.check { display: inline-flex; align-items: center; gap: 8px; min-height: var(--control-height); }
  .options-footer { display: flex; justify-content: flex-end; padding-top: 12px; border-top: 1px solid var(--color-border-secondary); }
`;
document.head.appendChild(style);
