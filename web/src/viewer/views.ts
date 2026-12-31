/**
 * Views without an assistant (`/v/<view>?<arguments>`): each one calls a tool of the server with the arguments of the URL
 * and shows its view, as the chat does after a tool call of the model. Same names as the pages of the server
 * (core/…/render/ViewPages.kt).
 */
import type { Tool } from "@modelcontextprotocol/client";
import type { MessageKey } from "../i18n";

export type FieldType = "place" | "number" | "datetime" | "checkbox";

/** A field of the form of a view: an argument of its tool. */
export interface Field {
  name: string;
  type: FieldType;
  label: MessageKey;
  required?: boolean;
  /** Arguments given instead of a required field, all of one group (e.g. the stop id of a stop). */
  alternatives?: string[][];
  /** Types of the places suggested for a place field (search_places), all of them by default. */
  placeTypes?: readonly ("STOP" | "ADDRESS" | "PLACE")[];
  min?: number;
  max?: number;
  step?: number;
}

export interface ViewDefinition {
  tool: string;
  title: MessageKey;
  fields: Field[];
  /** The server makes an image of its result (/img/<view>.png), of [maxImageRows] rows at most (its count). */
  image?: boolean;
  maxImageRows?: number;
  /** Its image reads a local `time` (without offset) in the time zone of the place, as the tool: else it is now. */
  imageLocalTime?: boolean;
  /** Shown in the navigation: the other views are opened from a link (a trip of a board, a line of a map). */
  listed: boolean;
  /**
   * Arguments of the URL for the view, not for its tool: what the user chose in it (the itinerary of a journey, by its
   * rank), given to the view with the arguments of the tool, and to its images.
   */
  viewArguments?: string[];
  /** Arguments chosen among the results of the place of the view, which mean nothing for another place (a destination of a board). */
  placeArguments?: string[];
}

const TIME: Field = { name: "time", type: "datetime", label: "viewer.field.time" };

/** The place of an area: its name, or its four bounds (explore_area, rentals). */
const AREA_PLACE: Field = {
  name: "place",
  type: "place",
  label: "viewer.field.place",
  required: true,
  alternatives: [["minLat", "minLon", "maxLat", "maxLon"]],
};

export const VIEWS: Record<string, ViewDefinition> = {
  departures: {
    tool: "departures",
    title: "viewer.view.departures",
    fields: [{ name: "stop", type: "place", label: "viewer.field.stop", required: true, alternatives: [["stopId"]], placeTypes: ["STOP"] }, TIME, { name: "arriveBy", type: "checkbox", label: "viewer.field.arrivals" }],
    image: true,
    imageLocalTime: true,
    placeArguments: ["via"],
    maxImageRows: 30,
    listed: true,
  },
  journey: {
    tool: "plan_journey",
    title: "viewer.view.journey",
    fields: [
      // the position of a URL written by hand (a link of the chat has none: PRIVATE_ARGUMENTS)
      { name: "from", type: "place", label: "viewer.field.from", required: true, alternatives: [["position"]] },
      { name: "to", type: "place", label: "viewer.field.to", required: true },
      TIME,
      { name: "arriveBy", type: "checkbox", label: "viewer.field.arriveBy" },
    ],
    image: true,
    maxImageRows: 10,
    imageLocalTime: true,
    listed: true,
    viewArguments: ["itinerary"],
  },
  area: {
    tool: "explore_area",
    title: "viewer.view.area",
    fields: [AREA_PLACE, { name: "radiusKm", type: "number", label: "viewer.field.radius", min: 0.1, max: 5, step: 0.1 }],
    listed: true,
  },
  reach: {
    tool: "reachability",
    title: "viewer.view.reach",
    fields: [
      { name: "place", type: "place", label: "viewer.field.place", required: true },
      { name: "maxTravelTimeMinutes", type: "number", label: "viewer.field.duration", min: 1, max: 240, step: 1 },
      TIME,
    ],
    listed: true,
  },
  rentals: {
    tool: "rentals",
    title: "viewer.view.rentals",
    fields: [AREA_PLACE, { name: "radiusKm", type: "number", label: "viewer.field.radius", min: 0.1, max: 2, step: 0.1 }],
    listed: true,
  },
  trip: { tool: "trip_details", title: "viewer.view.trip", fields: [], listed: false },
  line: { tool: "route_details", title: "viewer.view.line", fields: [], listed: false },
};

/** Arguments of the URL that are not arguments of the tool: the display of the page. */
export const PAGE_PARAMETERS = new Set(["view", "lang", "theme", "embed", "share", "form"]);

/**
 * Arguments of a tool call of the model left out of its link: the position of the user is not shared, nor the bounds of
 * an area, which the model may draw around it.
 */
export const PRIVATE_ARGUMENTS = new Set(["position", "minLat", "minLon", "maxLat", "maxLon"]);

/** Arguments of a tool call of the model valid only at its time: a page of results (pageCursor), not for a link. */
const TRANSIENT_ARGUMENTS = new Set(["pageCursor"]);

/** A place given as `lat,lon`: the position of the user, given by the model as the place of a tool. */
const COORDINATES = /^\s*-?\d+(?:\.\d+)?\s*,\s*-?\d+(?:\.\d+)?\s*$/;

/** Boolean arguments true by default: their `false` is kept in a link. */
const TRUE_BY_DEFAULT = new Set(["withVehicles"]);

/**
 * The arguments of a tool call of the model that can be shared in a link: without the position of the user, in
 * `position` ([PRIVATE_ARGUMENTS]) or as the `lat,lon` of a place.
 */
export function shareableArguments(args: Record<string, unknown>): Record<string, unknown> {
  return Object.fromEntries(
    Object.entries(args).filter(
      ([name, value]) => !PRIVATE_ARGUMENTS.has(name) && !TRANSIENT_ARGUMENTS.has(name) && !(typeof value === "string" && COORDINATES.test(value)),
    ),
  );
}

/** The view of the tool [toolName], if it has a page. */
export function viewOfTool(toolName: string): string | undefined {
  return Object.entries(VIEWS).find(([, view]) => view.tool === toolName)?.[0];
}

/** The view of [location]: `/v/<view>`, or `?view=<view>` (viewer.html of the dev server). */
export function viewName(location: { pathname: string; search: string }): string | undefined {
  const match = /^\/v\/([a-z]+(?:-[a-z]+)*)\/?$/.exec(location.pathname);
  return match?.[1] ?? new URLSearchParams(location.search).get("view") ?? undefined;
}

type PropertySchema = { type?: string | string[]; items?: { type?: string } };

/**
 * The arguments of the tool from the URL [params], typed by the input schema of [tool]; the parameters that are not
 * arguments of the tool are left out.
 */
export function toolArguments(tool: Tool, params: URLSearchParams): Record<string, unknown> {
  const properties = (tool.inputSchema.properties ?? {}) as Record<string, PropertySchema>;
  const args: Record<string, unknown> = {};
  for (const [name, value] of params) {
    const property = properties[name];
    // a parameter given twice: its first value, as the form and the title of the page
    if (!property || name in args || PAGE_PARAMETERS.has(name) || value.trim() === "") continue;
    const argument = parseArgument(Array.isArray(property.type) ? property.type[0] : property.type, value);
    if (argument !== undefined) args[name] = argument;
  }
  return args;
}

/**
 * The arguments given to [view] from the URL [params]: those of its tool ([toolArguments]) and its own
 * ([ViewDefinition.viewArguments]), as text.
 */
export function viewArguments(view: ViewDefinition, tool: Tool, params: URLSearchParams): Record<string, unknown> {
  const args = toolArguments(tool, params);
  for (const name of view.viewArguments ?? []) {
    const value = params.get(name)?.trim();
    if (value) args[name] = withOffset(value);
  }
  return args;
}

/** The arguments of [args] for the tool of [view]: without those of the view itself ([ViewDefinition.viewArguments]). */
export function withoutViewArguments(view: ViewDefinition, args: Record<string, unknown>): Record<string, unknown> {
  return Object.fromEntries(Object.entries(args).filter(([name]) => !view.viewArguments?.includes(name)));
}

/** The value of an argument of the JSON schema type [type] from its text [value] in a URL; undefined if not a number. */
function parseArgument(type: string | undefined, value: string): unknown {
  switch (type) {
    case "integer":
      return finite(Number.parseInt(value, 10));
    case "number":
      return finite(Number.parseFloat(value));
    case "boolean":
      // as the images (/img) and the checkboxes of the form
      return value === "true";
    case "array":
      return value.split(",").map((item) => item.trim()).filter(Boolean);
    default:
      return withOffset(value.trim());
  }
}

/** The `+` of the offset of a date-time written as is in a URL, decoded as a space (`2026-12-24T18:00 01:00`). */
function withOffset(value: string): string {
  return value.replace(/(T\d\d:\d\d(?::\d\d(?:\.\d+)?)?) (\d\d:\d\d)$/, "$1+$2");
}

/**
 * Value of a date and time field (`yyyy-MM-ddTHH:mm`) for the date-time [value] of a URL: its local time as written (the time of the place
 * with its offset), an instant in UTC (`Z`) at the local time of the browser; empty if not a date-time. With the time zone
 * [tz] of the place, known from its result, a date-time with an offset is at the local time of the place.
 */
export function localDateTime(value: string, tz?: string): string {
  const text = withOffset(value.trim());
  const written = /^(\d{4}-\d\d-\d\dT\d\d:\d\d)(?::\d\d(?:\.\d+)?)?([+-]\d\d:\d\d)?$/.exec(text);
  if (written && !(tz && written[2])) return written[1];
  if (!written && !/[zZ]$/.test(text)) return "";
  const date = new Date(text);
  if (Number.isNaN(date.getTime())) return "";
  // "2026-12-24 01:00:00", the format of Swedish
  if (tz) return date.toLocaleString("sv-SE", { timeZone: tz }).slice(0, 16).replace(" ", "T");
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

const finite = (number: number): number | undefined => (Number.isFinite(number) ? number : undefined);

/** True when one of the alternatives of [field] is given by [params] (e.g. the stop id of a stop): the field can stay empty. */
export function replacedField(field: Field, params: URLSearchParams): boolean {
  return (field.alternatives ?? []).some((group) => group.every((name) => params.get(name)?.trim()));
}

/** True when [args] has the required arguments of [view] (or one of their alternatives): the tool can be called. */
export function complete(view: ViewDefinition, tool: Tool, args: Record<string, unknown>): boolean {
  const given = (name: string) => args[name] !== undefined;
  const fields = view.fields.filter((field) => field.required);
  const required = (tool.inputSchema.required ?? []).filter((name) => !fields.some((field) => field.name === name));
  // a trip or a line: their id, given by the link that opened them
  if (fields.length === 0 && required.length === 0) return Object.keys(args).length > 0;
  return (
    required.every(given) &&
    fields.every((field) => given(field.name) || (field.alternatives ?? []).some((group) => group.every(given)))
  );
}

/** Arguments of a page URL that are not those of its tool (view: the page of the dev server). */
const PAGE_PARAMS = new Set(["lang", "embed", "theme", "share", "view", "form"]);

/**
 * True when the URL [params] gives what [view] needs to call its tool (before the tools of the server are known, as
 * [complete] after): the page shows it loading while it connects to the server, not its form hint.
 */
export function expectsCall(view: ViewDefinition, params: URLSearchParams): boolean {
  const fields = view.fields.filter((field) => field.required);
  // a trip or a line: their id, given by the link that opened them
  if (fields.length === 0) return [...params.keys()].some((name) => !PAGE_PARAMS.has(name));
  return fields.every((field) => params.get(field.name)?.trim() || replacedField(field, params));
}

/**
 * True when the page of [view] opens with its form and its options (header, share panel) for the URL [params]: as asked
 * by `form` (`1`, or `0` without them), else without a search to show at once, with its share panel asked (`share=1`), or
 * for a view without form (a trip, a line).
 */
export function opensWithForm(view: ViewDefinition, params: URLSearchParams): boolean {
  const form = params.get("form");
  if (form === "0" || form === "1") return form === "1";
  return params.get("share") === "1" || view.fields.length === 0 || !expectsCall(view, params);
}

/** Time zone of the place of the result [data] of a view (the stop of a board, the origin of a journey), if known by the browser. */
export function resultTimeZone(data: unknown): string | undefined {
  type Place = { tz?: string };
  type Data = { stop?: Place; from?: Place; itineraries?: { legs?: { from?: Place }[] }[] };
  const { stop, from, itineraries } = (data ?? {}) as Data;
  const tz = stop?.tz ?? from?.tz ?? itineraries?.[0]?.legs?.[0]?.from?.tz;
  try {
    if (tz) new Intl.DateTimeFormat("en", { timeZone: tz });
    return tz;
  } catch {
    return undefined;
  }
}

/**
 * The arguments of the URL [params] kept from the view [from] to the view [to] chosen in the navigation: the place already
 * chosen (the origin of a journey as the stop of a board), and its time. The language of the URL is kept by the page.
 */
export function carriedArguments(from: string, to: string, params: URLSearchParams): URLSearchParams {
  const next = new URLSearchParams();
  const target = VIEWS[to];
  const place = VIEWS[from]?.fields.filter((field) => field.type === "place").map((field) => params.get(field.name)?.trim()).find(Boolean);
  const field = target?.fields.find((candidate) => candidate.type === "place");
  if (place && field) next.set(field.name, place);
  const time = params.get("time")?.trim();
  if (time && target?.fields.includes(TIME)) next.set("time", time);
  return next;
}

/** The query of the URL of [args] (arrays comma-separated), with the language [lang]. */
export function query(args: Record<string, unknown>, lang?: string): URLSearchParams {
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(args)) {
    if (value === undefined || value === null || value === "" || (value === false && !TRUE_BY_DEFAULT.has(name))) continue;
    params.set(name, argumentText(value));
  }
  if (lang) params.set("lang", lang);
  return params;
}

/** The name of a place given at its position (`Lyon@45.76,4.83`, a suggestion chosen), else the [place] itself. */
export function placeName(place: string): string {
  return /^(.*\S)\s*@\s*-?\d{1,2}(\.\d+)?\s*,\s*-?\d{1,3}(\.\d+)?\s*$/.exec(place)?.[1] ?? place;
}

/** What a page shows, from its URL (the stop of a board, the places of a journey…), in its title: as the server (ViewPages.kt). */
export function subject(view: string, params: URLSearchParams): string | undefined {
  const text = (name: string) => placeName(params.get(name)?.trim() ?? "") || undefined;
  switch (view) {
    case "departures":
      return text("stop");
    case "journey": {
      const places = [text("from"), text("to")].filter(Boolean);
      return places.length > 0 ? places.join(" → ") : undefined;
    }
    case "area":
    case "reach":
    case "rentals":
      return text("place");
    default:
      return undefined;
  }
}

/** Title of a page of [view] with the arguments [params]: a board of arrivals is not one of departures. As the server (ViewPages.kt). */
export function pageTitle(view: string, params: URLSearchParams): MessageKey {
  return view === "departures" && params.get("arriveBy") === "true" ? "viewer.field.arrivals" : VIEWS[view].title;
}

/** Text of an argument in a URL: a list comma-separated, an object (not given by the forms) in JSON. */
function argumentText(value: unknown): string {
  if (Array.isArray(value)) return value.join(",");
  return typeof value === "object" ? JSON.stringify(value) : String(value as string | number | boolean);
}

/** [path] with the query [search], if any. */
export function withQuery(path: string, search: URLSearchParams | string): string {
  const text = search.toString();
  return text ? `${path}?${text}` : path;
}

/** Permalink of [view] with [args]: `<origin>/v/<view>?<args>`. */
export function permalink(origin: string, view: string, args: Record<string, unknown>, lang?: string): string {
  return withQuery(`${origin}/v/${view}`, query(args, lang));
}

/** Link of [view] on the dev server (Vite), which has no pages /v: `<origin>/viewer.html?view=<view>&<args>`. */
export function devLink(origin: string, view: string, args: Record<string, unknown>, lang?: string): string {
  const params = query(args, lang);
  return `${origin}/viewer.html?${new URLSearchParams([["view", view], ...params])}`;
}

/**
 * URL of the image of [view] for [args] (`card`: preview of a link, `full`: the whole result), in the [theme] (the light
 * one by default, without parameter), and of its text alternative (the same in both themes).
 */
export function imageUrl(origin: string, view: string, args: Record<string, unknown>, layout: "card" | "full", lang: string, extension: "png" | "txt" = "png", theme: "light" | "dark" = "light"): string {
  const params = query(args, lang);
  const fixed = typeof args.time === "string" && /(?:[zZ]|[+-]\d\d:\d\d)$/.test(args.time);
  // a time with its offset is given as `at`; a local one only to the images that read it
  if (fixed || !VIEWS[view]?.imageLocalTime) params.delete("time");
  // a longer result: its first rows (SharedImages.MAX_FULL_ROWS, MAX_JOURNEY_ROWS of the server)
  const maxRows = VIEWS[view]?.maxImageRows;
  if (maxRows && typeof args.count === "number" && args.count > maxRows) params.set("count", String(maxRows));
  if (fixed) params.set("at", args.time as string);
  params.set("layout", layout);
  if (theme === "dark" && extension === "png") params.set("theme", theme);
  return `${origin}/img/${view}.${extension}?${params}`;
}
