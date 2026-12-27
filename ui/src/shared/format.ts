import { hostLocale, t, tOptional } from "./i18n";
import { sncfBadge, sncfColor } from "./sncf";
import type { TrainDto } from "./types";

/** Escapes text inserted in HTML. */
export function esc(value: string | number | null | undefined): string {
  return String(value ?? "").replace(
    /[&<>"']/g,
    (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c] ?? c,
  );
}

/**
 * Clicks the element of [selector] with the focus when Enter or Space is pressed: the rows of the lists and boards are
 * opened by the keyboard as by the mouse.
 */
export function clickedByKeyboard(root: HTMLElement, selector: string): void {
  root.addEventListener("keydown", (e) => {
    const target = e.target as HTMLElement;
    if ((e.key !== "Enter" && e.key !== " ") || !target.matches(selector)) return;
    e.preventDefault();
    target.click();
  });
}

/** `HH:mm` of an ISO date, in the time zone of the place when known. */
export function time(iso: string | null | undefined, tz?: string | null, hour24 = false): string {
  if (!iso) return "--:--";
  const options: Intl.DateTimeFormatOptions = { hour: "2-digit", minute: "2-digit", ...(hour24 && { hourCycle: "h23" }) };
  try {
    return new Date(iso).toLocaleTimeString(hostLocale(), tz ? { ...options, timeZone: tz } : options);
  } catch {
    return new Date(iso).toLocaleTimeString(hostLocale(), options);
  }
}

/**
 * `HH:mm` of an ISO date on the boards in the style of an operator: 24-hour clock whatever the language, as on the
 * boards of the stations (the 12-hour clock of English would not fit in their time columns).
 */
export function boardTime(iso: string | null | undefined, tz?: string | null): string {
  return time(iso, tz, true);
}

/** Date (`YYYY-MM-DD`) of an ISO date in the time zone of the place when known. */
export function localDate(iso: string, tz?: string | null): string {
  const options: Intl.DateTimeFormatOptions = { year: "numeric", month: "2-digit", day: "2-digit" };
  try {
    return new Date(iso).toLocaleDateString("en-CA", tz ? { ...options, timeZone: tz } : options);
  } catch {
    return new Date(iso).toLocaleDateString("en-CA", options);
  }
}

/**
 * Mark of a time on a day other than the [reference] one (`YYYY-MM-DD`), e.g. "J+1" or "J-1" in French, its day in its
 * title; empty on the same day.
 */
export function dayShiftMark(iso: string | null | undefined, reference: string | undefined, tz?: string | null): string {
  if (!iso || !reference) return "";
  const days = Math.round((Date.parse(localDate(iso, tz)) - Date.parse(reference)) / 86_400_000);
  if (!days) return "";
  const shift = days > 0 ? `+${days}` : `−${-days}`;
  return `<sup class="day-shift" title="${esc(day(iso, tz))}">${esc(t("departures.dayShift", { shift }))}</sup>`;
}

/**
 * Day asked (`YYYY-MM-DD`) by the [asked] time of a search, in the time zone [tz] of the place when it has an offset;
 * without a time, today at the place (the search is from now: the next trains on Saturday are marked "J+3", not shown
 * as if of the day asked). The reference of [dayShiftMark].
 */
export function askedDay(asked: unknown, tz?: string | null): string {
  const date = typeof asked === "string" ? /^\d{4}-\d{2}-\d{2}/.exec(asked)?.[0] : undefined;
  if (typeof asked !== "string" || !date) return localDate(new Date().toISOString(), tz);
  // with an offset, the day of that instant at the place
  return /(Z|[+-]\d{2}:?\d{2})$/.test(asked) ? localDate(asked, tz) : date;
}

/**
 * Day and time asked by the [asked] time of a search, e.g. "Sat 26 Dec · 08:28": in the time zone [tz] of the place when it
 * has an offset, else as written, a local time of the place. Undefined without a time: the search is from now.
 */
export function askedMoment(asked: unknown, tz?: string | null): string | undefined {
  const local = typeof asked === "string" ? /^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2})/.exec(asked) : null;
  if (typeof asked !== "string" || !local || Number.isNaN(Date.parse(asked))) return undefined;
  const hasOffset = /(Z|[+-]\d{2}:?\d{2})$/.test(asked);
  const [iso, zone] = hasOffset ? [asked, tz] : [`${local[1]}T${local[2]}:00Z`, "UTC"];
  return `${day(iso, zone)} · ${time(iso, zone)}`;
}

/** Day of an ISO date, e.g. "Fri 9 Oct". */
export function day(iso: string | null | undefined, tz?: string | null): string {
  if (!iso) return "";
  const options: Intl.DateTimeFormatOptions = { weekday: "short", day: "numeric", month: "short" };
  try {
    return new Date(iso).toLocaleDateString(hostLocale(), tz ? { ...options, timeZone: tz } : options);
  } catch {
    return new Date(iso).toLocaleDateString(hostLocale(), options);
  }
}

/** Age of the first result, after or before the time asked, from which it is not of the search: a day, in ms. */
const OTHER_DAY_MS = 86_400_000;

/**
 * Notice of a search for the [asked] time whose [first] result is at least a day away: the server answers with the closest
 * ones, without telling that it has none for that day (a past date, a feed not loaded yet). Empty otherwise.
 */
export function otherDayNotice(asked: unknown, first: string | null | undefined, tz?: string | null): string {
  if (typeof asked !== "string" || !first || askedMoment(asked, tz) === undefined) return "";
  // both as local times of the place: a time without offset is one
  const hasOffset = /(Z|[+-]\d{2}:?\d{2})$/.test(asked);
  const from = hasOffset ? Date.parse(asked) : Date.parse(`${asked}Z`);
  const to = hasOffset ? Date.parse(first) : Date.parse(first) + zoneOffset(first, tz) * 60_000;
  if (Math.abs(to - from) < OTHER_DAY_MS) return "";
  const date = askedMoment(asked, tz)!.split(" · ")[0];
  return `<p class="other-day" role="status">${esc(t("notThatDay", { day: date }))}</p>`;
}

/** Offset from UTC of [iso] in the time zone [tz] (of the browser when unknown), in minutes. */
export function zoneOffset(iso: string, tz?: string | null): number {
  const date = new Date(iso);
  try {
    if (tz) return Math.round((Date.parse(`${date.toLocaleString("sv-SE", { timeZone: tz }).replace(" ", "T")}Z`) - date.getTime()) / 60_000);
  } catch {
    // a time zone the browser does not know
  }
  return -date.getTimezoneOffset();
}

/**
 * Offset of [iso] at a place of the time zone [tz] when it is not the one of the [start] of the journey: "UTC+0" after
 * "15:45", an arrival at an earlier time than its departure 40 min before. Empty in the same time.
 */
export function zoneMark(iso: string, tz: string | null | undefined, start: { iso: string; tz?: string | null }): string {
  if (!tz || !start.tz || zoneOffset(iso, tz) === zoneOffset(iso, start.tz)) return "";
  const offset = zoneOffset(iso, tz);
  const hours = Math.floor(Math.abs(offset) / 60);
  const minutes = Math.abs(offset) % 60;
  const text = minutes ? `${hours}:${String(minutes).padStart(2, "0")}` : String(hours);
  return `<span class="zone" title="${esc(tz)}">UTC${offset < 0 ? "−" : "+"}${text}</span>`;
}

/** Seconds from [start] to [end] as their times are shown, in whole minutes: "12:00 → 12:05" is 5 min, not 5 min 40 s rounded. */
export function shownSeconds(start: string, end: string): number {
  return (Math.floor(Date.parse(end) / 60_000) - Math.floor(Date.parse(start) / 60_000)) * 60;
}

/** Delay in whole minutes (positive = late), or 0. */
export function delayMinutes(actual?: string | null, scheduled?: string | null): number {
  if (!actual || !scheduled) return 0;
  return Math.round((Date.parse(actual) - Date.parse(scheduled)) / 60000);
}

/** Duration, e.g. "8 min" or "1 h 05". */
export function duration(seconds: number): string {
  const minutes = Math.round(seconds / 60);
  if (minutes < 60) return t("duration.minutes", { minutes });
  return t("duration.hours", { hours: Math.floor(minutes / 60), minutes: String(minutes % 60).padStart(2, "0") });
}

/** Distance in the units and number format of the locale, e.g. "562 m" or "1.2 km". */
export function distance(meters?: number | null): string {
  if (meters == null) return "";
  const [value, unit] = meters < 1000 ? [Math.round(meters), "meter"] : [meters / 1000, "kilometer"];
  return new Intl.NumberFormat(hostLocale(), { style: "unit", unit, maximumFractionDigits: 1 }).format(value);
}

export function modeLabel(mode: string): string {
  return tOptional(`mode.${mode}`) ?? mode.charAt(0) + mode.slice(1).toLowerCase().replaceAll("_", " ");
}

/** Default colors by mode, used when the route has no color. */
const MODE_COLORS: Record<string, string> = {
  WALK: "#8a8f98",
  BIKE: "#2f9e44",
  RENTAL: "#2f9e44",
  CAR: "#495057",
  TRAM: "#e8590c",
  SUBWAY: "#1c7ed6",
  METRO: "#1c7ed6",
  BUS: "#7048e8",
  COACH: "#5f3dc4",
  FERRY: "#0c8599",
  AIRPLANE: "#343a40",
  HIGHSPEED_RAIL: "#c92a2a",
  LONG_DISTANCE: "#c92a2a",
  NIGHT_RAIL: "#364fc7",
};

export function modeColor(mode: string, routeColor?: string | null): string {
  return routeColor ?? MODE_COLORS[mode] ?? "#2b8a3e";
}

/** Color of a line: that of its badge (see [lineBadge]), so that its line on a map matches its badge. */
export function lineColor(mode: string, color?: string | null, train?: TrainDto | null): string {
  return sncfColor(train) ?? modeColor(mode, color);
}

/** [hex] color mixed with white (positive [amount]) or black (negative), [amount] in -1..1. */
export function shade(hex: string, amount: number): string {
  const value = hex.replace("#", "");
  const full = value.length === 3 ? [...value].map((c) => c + c).join("") : value;
  if (!/^[0-9a-f]{6}$/i.test(full)) return hex;
  const target = amount > 0 ? 255 : 0;
  const channels = [0, 2, 4].map((i) => Number.parseInt(full.slice(i, i + 2), 16));
  return "#" + channels.map((c) => Math.round(c + (target - c) * Math.abs(amount)).toString(16).padStart(2, "0")).join("");
}

/**
 * Colors of the [legs] of a journey, each that of its badge; a vehicle of the same color as the previous one (two ICE in a
 * row) is shaded, lighter or darker when already light, so that the change of vehicle shows on the map.
 */
export function legColors(
  legs: { mode: string; routeColor?: string | null; tripId?: string | null; train?: TrainDto | null }[],
): string[] {
  let previous: { base: string; shaded: boolean } | undefined;
  return legs.map((leg) => {
    const base = lineColor(leg.mode, leg.routeColor, leg.train);
    if (!leg.tripId) return base;
    const shaded = previous?.base.toLowerCase() === base.toLowerCase() && !previous.shaded;
    previous = { base, shaded };
    if (!shaded) return base;
    return shade(base, textOn(base) === "#111" ? -0.3 : 0.35);
  });
}

/** Delay badge (advance when negative), empty on time. */
export function delayBadge(delay: number): string {
  if (delay === 0) return "";
  const sign = delay > 0 ? "+" : "";
  return ` <span class="delay">${sign}${delay}</span>`;
}

/**
 * Time of a stop in real time: the [scheduled] one struck out then the [actual] one when they differ ("+50" next to a
 * time is read as the time, or as a duration), only the time else.
 */
export function stopTimeHtml(actual: string | null | undefined, scheduled: string | null | undefined, tz?: string | null): string {
  if (delayMinutes(actual, scheduled) === 0) return time(actual ?? scheduled, tz);
  return `<s class="scheduled-time">${time(scheduled, tz)}</s> <span class="late">${time(actual, tz)}</span>`;
}

/** Readable text color on [background]. */
export function textOn(background: string, textColor?: string | null): string {
  if (textColor && textColor.toLowerCase() !== background.toLowerCase()) return textColor;
  const hex = background.replace("#", "");
  if (hex.length !== 6) return "#fff";
  const [r, g, b] = [0, 2, 4].map((i) => Number.parseInt(hex.slice(i, i + 2), 16));
  return 0.299 * r + 0.587 * g + 0.114 * b > 160 ? "#111" : "#fff";
}

/** Line badge, colored like the route, or with the pictogram of the SNCF trains and Île-de-France lines. */
export function lineBadge(
  mode: string,
  line?: string | null,
  color?: string | null,
  textColor?: string | null,
  train?: TrainDto | null,
): string {
  const sncf = sncfBadge(line, train);
  if (sncf) return sncf;
  const bg = modeColor(mode, color);
  return `<span class="badge" style="background:${esc(bg)};color:${esc(textOn(bg, textColor))}" title="${esc(modeLabel(mode))}">${esc(line || modeLabel(mode))}</span>`;
}
