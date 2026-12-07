// Link of the page of what a view shows (/v/<view>?<arguments of its tool>), opened by its share button: the page has
// the share panel (link, images, text alternative, code to embed it). The same rules as the links of the web app
// (web/src/viewer/views.ts), which is built apart.

type Args = Record<string, unknown>;

/** The page of each tool with a view. */
const VIEW_OF_TOOL: Record<string, string> = {
  departures: "departures",
  plan_journey: "journey",
  explore_area: "area",
  reachability: "reach",
  rentals: "rentals",
  trip_details: "trip",
  route_details: "line",
};

/**
 * Arguments left out of a link: the position of the user is not shared, nor the bounds of an area, which the model may
 * draw around it (PRIVATE_ARGUMENTS of the web app); a page of results is valid only at its time.
 */
const LEFT_OUT = new Set(["position", "minLat", "minLon", "maxLat", "maxLon", "pageCursor"]);

/** A place given as `lat,lon`: the position of the user, given by the model as the place of a tool. */
const COORDINATES = /^\s*-?\d+(?:\.\d+)?\s*,\s*-?\d+(?:\.\d+)?\s*$/;

/** Boolean arguments true by default: their `false` is kept in a link. */
const TRUE_BY_DEFAULT = new Set(["withVehicles"]);

/** Public origin of the web app (MOTIS_PUBLIC_URL), given by the server (`<script type="application/json" id="motis-share">`). */
export function shareOrigin(): string | undefined {
  const json = document.getElementById("motis-share")?.textContent;
  if (!json) return undefined;
  try {
    const origin = (JSON.parse(json) as { origin?: unknown }).origin;
    if (typeof origin !== "string" || !/^https?:\/\//.test(origin)) return undefined;
    let end = origin.length;
    while (end > 0 && origin[end - 1] === "/") end--;
    return origin.slice(0, end);
  } catch {
    return undefined;
  }
}

/**
 * Link of the page of the call of [tool] with [args] on [origin], in the language [lang], its share panel open; undefined
 * for a tool without page, or without the arguments left once the private ones are out (a journey from the position of
 * the user only).
 */
export function shareLink(origin: string, tool: string, args: Args, lang: string): string | undefined {
  const view = VIEW_OF_TOOL[tool];
  if (!view) return undefined;
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(args)) {
    if (LEFT_OUT.has(name) || value === undefined || value === null || value === "") continue;
    if (value === false && !TRUE_BY_DEFAULT.has(name)) continue;
    if (typeof value === "string" && COORDINATES.test(value)) continue;
    params.set(name, text(value));
  }
  if ([...params.keys()].length === 0) return undefined;
  params.set("lang", lang);
  params.set("share", "1");
  return `${origin}/v/${view}?${params}`;
}

/** Text of an argument in a URL: a list comma-separated, an object in JSON. */
function text(value: unknown): string {
  if (Array.isArray(value)) return value.join(",");
  return typeof value === "object" ? JSON.stringify(value) : String(value as string | number | boolean);
}
