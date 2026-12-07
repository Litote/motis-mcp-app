// Pages of the web app (`/v/<view>?<arguments>`, see web/src/viewer/views.ts) opened from the views, e.g. the whole
// departure board of a stop of a journey.
import type { App } from "@modelcontextprotocol/ext-apps";
import { language } from "./i18n";
import type { Args } from "./app";

/** What a view shows, as a page of the web app: its name (`departures`, `journey`…) and the arguments of its tool. */
export interface SharedView {
  view: string;
  args: Args;
}

/**
 * Arguments left out of a link: the position of the user, the bounds of an area (which the model may draw around it), a
 * page of results (valid only at its time), and the language (the one of the page). As web/src/viewer/views.ts.
 */
const LEFT_OUT = new Set(["position", "minLat", "minLon", "maxLat", "maxLon", "pageCursor", "language"]);

/** A place given as `lat,lon`: the position of the user, given by the model as the place of a tool. */
const COORDINATES = /^\s*-?\d+(?:\.\d+)?\s*,\s*-?\d+(?:\.\d+)?\s*$/;

/** Boolean arguments true by default: their `false` is kept in a link. */
const TRUE_BY_DEFAULT = new Set(["withVehicles"]);

/** Public origin of the web app, given by the server (`<script type="application/json" id="motis-site">`), if any. */
export function siteUrl(): string | undefined {
  const json = document.getElementById("motis-site")?.textContent;
  if (!json) return undefined;
  try {
    const url = (JSON.parse(json) as { publicUrl?: unknown }).publicUrl;
    return typeof url === "string" && /^https?:\/\//.test(url) ? url.replace(/\/+$/, "") : undefined;
  } catch {
    return undefined;
  }
}

/** Text of an argument in a URL: a list comma-separated, an object in JSON. */
function argumentText(value: unknown): string {
  if (Array.isArray(value)) return value.join(",");
  return typeof value === "object" ? JSON.stringify(value) : String(value as string | number | boolean);
}

/** Link to the page of [shared] at [origin], in the language [lang]: without the position of the user. */
export function shareLink(origin: string, shared: SharedView, lang: string): string {
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(shared.args)) {
    if (LEFT_OUT.has(name) || value === undefined || value === null || value === "") continue;
    if (value === false && !TRUE_BY_DEFAULT.has(name)) continue;
    if (Array.isArray(value) && value.length === 0) continue;
    if (typeof value === "string" && COORDINATES.test(value)) continue;
    params.set(name, argumentText(value));
  }
  params.set("lang", lang);
  return `${origin}/v/${shared.view}?${params}`;
}

/** The pages of the web app can be opened: the server gives their public origin, the host opens the links. */
export const canOpenShared = (app: App): boolean => Boolean(siteUrl() && app.getHostCapabilities()?.openLinks);

/** Opens the page of [shared] on the web app, by the host (see [canOpenShared]). */
export function openShared(app: App, shared: SharedView): void {
  const origin = siteUrl();
  if (!origin) return;
  const url = shareLink(origin, shared, language());
  app.openLink({ url }).catch(() => window.open(url, "_blank", "noopener"));
}
