/**
 * Views without an assistant (`/v/<view>?<arguments>`): each one calls a tool of the server with the arguments of the URL
 * and shows its view, as the chat does after a tool call of the model. Same names as the pages of the server
 * (server/…/render/ViewPages.kt).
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
  min?: number;
  max?: number;
  step?: number;
}

export interface ViewDefinition {
  tool: string;
  title: MessageKey;
  fields: Field[];
  /** The server makes an image of its result (/img/<view>.png). */
  image?: boolean;
  /** Shown in the navigation: the other views are opened from a link (a trip of a board, a line of a map). */
  listed: boolean;
}

const TIME: Field = { name: "time", type: "datetime", label: "viewer.field.time" };

export const VIEWS: Record<string, ViewDefinition> = {
  departures: {
    tool: "departures",
    title: "viewer.view.departures",
    fields: [{ name: "stop", type: "place", label: "viewer.field.stop", required: true }, TIME, { name: "arriveBy", type: "checkbox", label: "viewer.field.arrivals" }],
    image: true,
    listed: true,
  },
  journey: {
    tool: "plan_journey",
    title: "viewer.view.journey",
    fields: [
      { name: "from", type: "place", label: "viewer.field.from", required: true },
      { name: "to", type: "place", label: "viewer.field.to", required: true },
      TIME,
      { name: "arriveBy", type: "checkbox", label: "viewer.field.arriveBy" },
    ],
    listed: true,
  },
  area: {
    tool: "explore_area",
    title: "viewer.view.area",
    fields: [
      { name: "place", type: "place", label: "viewer.field.place", required: true },
      { name: "radiusKm", type: "number", label: "viewer.field.radius", min: 0.1, max: 5, step: 0.1 },
    ],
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
    fields: [
      { name: "place", type: "place", label: "viewer.field.place", required: true },
      { name: "radiusKm", type: "number", label: "viewer.field.radius", min: 0.1, max: 2, step: 0.1 },
    ],
    listed: true,
  },
  trip: { tool: "trip_details", title: "viewer.view.trip", fields: [], listed: false },
  line: { tool: "route_details", title: "viewer.view.line", fields: [], listed: false },
};

/** Arguments of the URL that are not arguments of the tool: the display of the page. */
export const PAGE_PARAMETERS = new Set(["view", "lang", "theme", "embed"]);

/** The view of the tool [toolName], if it has a page. */
export function viewOfTool(toolName: string): string | undefined {
  return Object.entries(VIEWS).find(([, view]) => view.tool === toolName)?.[0];
}

/** The view of [location]: `/v/<view>`, or `?view=<view>` (viewer.html of the dev server). */
export function viewName(location: { pathname: string; search: string }): string | undefined {
  const match = /^\/v\/([a-z]+)\/?$/.exec(location.pathname);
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
    if (!property || PAGE_PARAMETERS.has(name) || value.trim() === "") continue;
    const type = Array.isArray(property.type) ? property.type[0] : property.type;
    if (type === "integer") {
      const number = Number.parseInt(value, 10);
      if (Number.isFinite(number)) args[name] = number;
    } else if (type === "number") {
      const number = Number.parseFloat(value);
      if (Number.isFinite(number)) args[name] = number;
    } else if (type === "boolean") {
      args[name] = value === "true" || value === "1";
    } else if (type === "array") {
      args[name] = value.split(",").map((item) => item.trim()).filter(Boolean);
    } else {
      args[name] = value.trim();
    }
  }
  return args;
}

/** True when [args] has the required arguments of [view]: the tool can be called. */
export function complete(view: ViewDefinition, tool: Tool, args: Record<string, unknown>): boolean {
  const required = [...(tool.inputSchema.required ?? []), ...view.fields.filter((field) => field.required).map((field) => field.name)];
  // a trip or a line: their id, given by the link that opened them
  return required.length > 0 ? required.every((name) => args[name] !== undefined) : Object.keys(args).length > 0;
}

/** The query of the URL of [args] (arrays comma-separated), with the language [lang]. */
export function query(args: Record<string, unknown>, lang?: string): URLSearchParams {
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(args)) {
    if (value === undefined || value === null || value === "" || value === false) continue;
    params.set(name, Array.isArray(value) ? value.join(",") : String(value));
  }
  if (lang) params.set("lang", lang);
  return params;
}

/** Permalink of [view] with [args]: `<origin>/v/<view>?<args>`. */
export function permalink(origin: string, view: string, args: Record<string, unknown>, lang?: string): string {
  const search = query(args, lang).toString();
  return `${origin}/v/${view}${search ? `?${search}` : ""}`;
}

/** URL of the image of [view] for [args] (`card`: preview of a link, `full`: the whole result), and of its text alternative. */
export function imageUrl(origin: string, view: string, args: Record<string, unknown>, layout: "card" | "full", lang: string, extension: "png" | "txt" = "png"): string {
  const params = query(args, lang);
  params.delete("time");
  if (typeof args.time === "string" && /[zZ]|[+-]\d\d:\d\d$/.test(args.time)) params.set("at", args.time);
  params.set("layout", layout);
  return `${origin}/img/${view}.${extension}?${params}`;
}
