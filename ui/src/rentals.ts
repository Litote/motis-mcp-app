// Shared mobility (rentals): providers, stations and free-floating vehicles on a map.
import L from "leaflet";
import { callTool, setShared, startView, type Args } from "./shared/app";
import { distance, esc } from "./shared/format";
import { t, tOptional } from "./shared/i18n";
import { createMap, fit } from "./shared/map";
import type { RentalsResult } from "./shared/types";

type Station = RentalsResult["stations"][number];
type Vehicle = RentalsResult["vehicles"][number];

const title = document.getElementById("title")!;
const subtitle = document.getElementById("subtitle")!;
const content = document.getElementById("content")!;
content.innerHTML = `
  <div class="rentals">
    <aside class="side">
      <div id="providers" class="legend"></div>
      <section class="nearby fullscreen-only">
        <div class="nearby-head">
          <span class="muted" data-i18n="rentals.nearby">${t("rentals.nearby")}</span>
          <div class="segmented" role="group">
            <button type="button" data-sort="distance" aria-pressed="true" data-i18n="rentals.byDistance">${t("rentals.byDistance")}</button>
            <button type="button" data-sort="availability" aria-pressed="false" data-i18n="rentals.byAvailability">${t("rentals.byAvailability")}</button>
          </div>
        </div>
        <ul id="nearby" class="list"></ul>
      </section>
    </aside>
    <div id="map" class="map"></div>
  </div>`;

const providersEl = document.getElementById("providers")!;
const nearbyEl = document.getElementById("nearby")!;
const themedMap = createMap(document.getElementById("map")!);
const { map, setTheme } = themedMap;
const layer = L.featureGroup().addTo(map);

const PALETTE = ["#1c7ed6", "#e8590c", "#2f9e44", "#ae3ec9", "#f08c00", "#0c8599", "#c2255c", "#5f3dc4"];
const formFactor = (f: string): string => tOptional(`formFactor.${f}`) ?? f.toLowerCase();
const propulsion = (p: string): string => tOptional(`propulsion.${p}`) ?? p.toLowerCase();

let data: RentalsResult | null = null;
const hidden = new Set<string>();
/** Order of the nearby list (fullscreen). */
let sort: "distance" | "availability" = "distance";
/** Markers of the stations and vehicles shown, by key of the nearby list. */
const markers = new Map<string, L.CircleMarker>();
/** Key of the item of the nearby list shown on the map. */
let selectedKey: string | null = null;
/** Addresses found by reverse geocoding for the stations without name nor address, by station id (null: none found). */
const addresses = new Map<string, string | null>();

/** Arguments of the rentals call, for the refresh. */
let rentalsArgs: Args = {};

const app = startView("MOTIS shared mobility", {
  render: (result, args) => {
    data = result as unknown as RentalsResult;
    rentalsArgs = args;
    hidden.clear();
    selectedKey = null;
    render(true);
  },
  themeChanged: setTheme,
  refresh,
  fillsPage: true,
});

/**
 * Loads again the vehicles available in the area, the map, the providers hidden and the item selected left as they
 * are. The area of the result when the arguments of the call are unknown.
 */
async function refresh(): Promise<void> {
  const args = Object.keys(rentalsArgs).length || !data?.bbox ? rentalsArgs : { ...data.bbox };
  data = await callTool<RentalsResult>(app, "rentals", args);
  render(false);
}

/**
 * Shares the area with the providers left shown, when some are hidden: the page shows only them. All hidden: the call
 * shared before is kept, a link not telling "no provider" (all of them without the argument).
 */
function shareProviders(): void {
  if (!data) return;
  const shown = data.providers.map((p) => p.id).filter((id) => !hidden.has(id));
  if (hidden.size && !shown.length) return;
  setShared("rentals", hidden.size ? { ...rentalsArgs, providers: shown } : rentalsArgs);
}

function colors(result: RentalsResult): Map<string, string> {
  return new Map(result.providers.map((p, i) => [p.id, p.color ?? PALETTE[i % PALETTE.length]]));
}

/** Shows the providers and their stations and vehicles; [refit] the map on them. */
function render(refit: boolean): void {
  if (!data) return;
  const providerColors = colors(data);
  title.textContent = `${t("rentals.title")} · ${data.title}`;
  subtitle.textContent =
    [
      t("rentals.providers", { count: data.providers.length }),
      t("rentals.stations", { count: data.totalStations }),
      t("rentals.freeFloating", { count: data.totalVehicles }),
    ].join(" · ") +
    (data.stations.length < data.totalStations || data.vehicles.length < data.totalVehicles ? ` ${t("rentals.closestShown")}` : "");

  providersEl.innerHTML = data.providers.length
    ? data.providers.map((p) => providerLabel(p, providerColors)).join("")
    : `<span class="muted">${t("rentals.none")}</span>`;

  drawProviders(data, providerColors);
  if (refit) fit(themedMap, layer, data.bbox);
}

/**
 * Draws the stations and vehicles of the providers shown, on the map and in the nearby list: the list keeps its scroll
 * (a provider hidden or shown), its selected item when still shown.
 */
function drawProviders(result: RentalsResult, providerColors: Map<string, string>): void {
  layer.clearLayers();
  markers.clear();
  drawStations(result, providerColors);
  drawVehicles(result, providerColors);
  if (selectedKey && !markers.has(selectedKey)) selectedKey = null;
  const scroll = nearbyEl.scrollTop;
  renderNearby(result, providerColors);
  nearbyEl.scrollTop = scroll;
}

interface NearbyItem {
  key: string;
  name: string;
  detail: string;
  color: string;
  station: boolean;
  /** Distance to the center of the area in meters, when known. */
  meters?: number;
  /** Vehicles available. */
  available: number;
}

/** Center of the area asked: the stations are at their distance from it (distanceKm), the vehicles measured from it. */
function center(result: RentalsResult): L.LatLng | null {
  return result.bbox ? L.latLng((result.bbox.minLat + result.bbox.maxLat) / 2, (result.bbox.minLon + result.bbox.maxLon) / 2) : null;
}

function nearbyItems(result: RentalsResult, providerColors: Map<string, string>): NearbyItem[] {
  const names = providerNames(result);
  const from = center(result);
  const stations: NearbyItem[] = result.stations
    .filter((s) => !hidden.has(s.providerId))
    .map((s) => ({
      key: `station:${s.id}`,
      name: stationName(s, names),
      detail:
        `${names.get(s.providerId) ?? ""} · ${t("rentals.vehicles", { count: s.vehiclesAvailable })}` +
        (s.docksAvailable != null ? ` · ${t("rentals.docks", { count: s.docksAvailable })}` : ""),
      color: providerColors.get(s.providerId) ?? "",
      station: true,
      meters: s.distanceKm != null ? s.distanceKm * 1000 : from?.distanceTo([s.lat, s.lon]),
      available: s.isRenting ? s.vehiclesAvailable : 0,
    }));
  const vehicles: NearbyItem[] = result.vehicles
    .filter((v) => !hidden.has(v.providerId))
    .map((v) => ({
      key: `vehicle:${v.id}`,
      name: `${names.get(v.providerId) ?? ""} · ${formFactor(v.formFactor)}`,
      detail: [propulsion(v.propulsion), ...(v.available ? [] : [t("rentals.unavailable")])].join(" · "),
      color: providerColors.get(v.providerId) ?? "",
      station: false,
      meters: from?.distanceTo([v.lat, v.lon]),
      available: v.available ? 1 : 0,
    }));
  const byDistance = (a: NearbyItem, b: NearbyItem) => (a.meters ?? Infinity) - (b.meters ?? Infinity);
  const byAvailability = (a: NearbyItem, b: NearbyItem) => Number(b.available > 0) - Number(a.available > 0) || byDistance(a, b);
  return [...stations, ...vehicles].sort(sort === "distance" ? byDistance : byAvailability);
}

/** List of the stations and vehicles shown on the map, closest (or available) first: shown in fullscreen. */
function renderNearby(result: RentalsResult, providerColors: Map<string, string>): void {
  nearbyEl.innerHTML = nearbyItems(result, providerColors)
    .map(
      (item) => `
      <li class="clickable ${item.key === selectedKey ? "selected" : ""}" data-key="${esc(item.key)}" tabindex="0">
        <i class="${item.station ? "station" : ""}" style="background:${esc(item.color)}"></i>
        <span class="what"><strong>${esc(item.name)}</strong><span class="muted">${esc(item.detail)}</span></span>
        <span class="muted">${item.meters == null ? "" : distance(item.meters)}</span>
      </li>`,
    )
    .join("");
}

/** Shows the station or vehicle of the item [key] of the nearby list on the map. */
function showItem(key: string): void {
  const marker = markers.get(key);
  if (!marker) return;
  selectedKey = key;
  nearbyEl.querySelectorAll<HTMLElement>("li").forEach((li) => li.classList.toggle("selected", li.dataset.key === key));
  map.setView(marker.getLatLng(), Math.max(map.getZoom(), 17));
  marker.closeTooltip();
  marker.openPopup();
  const station = key.startsWith("station:") ? data?.stations.find((s) => `station:${s.id}` === key) : undefined;
  if (station) void findAddress(station);
}

/** Name of a station: its address when its name is an internal id of the provider, else "Spot of <provider>". */
function stationName(s: Station, names: Map<string, string>): string {
  return s.unnamed ? (s.address ?? t("rentals.spot", { provider: names.get(s.providerId) ?? "" })) : s.name;
}

function providerNames(result: RentalsResult): Map<string, string> {
  return new Map(result.providers.map((p) => [p.id, p.name]));
}

/**
 * Address shown under the name of a station: the one of the feed when the station has a real name, the one found on
 * click when it is named by its provider (an unnamed station with an address is named by it).
 */
function addressUnderName(s: Station): string | null | undefined {
  if (!s.unnamed) return s.address;
  if (s.address) return undefined;
  return addresses.get(s.id);
}

function stationHtml(s: Station, names: Map<string, string>): string {
  const address = addressUnderName(s);
  return (
    `<strong>${esc(stationName(s, names))}</strong>` +
    (address ? `<br>${esc(address)}` : "") +
    `<br>${esc(
      [
        names.get(s.providerId) ?? "",
        t("rentals.vehicles", { count: s.vehiclesAvailable }),
        ...(s.docksAvailable != null ? [t("rentals.docks", { count: s.docksAvailable })] : []),
        ...(s.distanceKm != null ? [t("rentals.fromCenter", { distance: distance(s.distanceKm * 1000) })] : []),
      ].join(" · "),
    )}` +
    (s.isRenting ? "" : `<br>${t("rentals.notRenting")}`)
  );
}

function vehicleHtml(v: Vehicle, names: Map<string, string>): string {
  const details = [formFactor(v.formFactor), propulsion(v.propulsion), ...(v.available ? [] : [t("rentals.unavailable")])].join(", ");
  return `<strong>${esc(names.get(v.providerId) ?? "")}</strong><br>${esc(details)}`;
}

/**
 * Finds the address of a station without name nor address by the reverse geocoding of MOTIS (search_places with its
 * 'lat,lon'): the closest address, shown in its popup and tooltip. Once per station; nothing shown when it fails.
 */
async function findAddress(s: Station): Promise<void> {
  if (!s.unnamed || s.address || addresses.has(s.id)) return;
  addresses.set(s.id, null);
  try {
    const result = await app.callServerTool({ name: "search_places", arguments: { text: `${s.lat},${s.lon}`, limit: 10 } });
    const matches = (result.structuredContent as { matches?: { name: string; type: string }[] } | undefined)?.matches ?? [];
    const address = matches.find((m) => m.type === "ADDRESS")?.name;
    if (!address) return;
    addresses.set(s.id, address);
    const marker = markers.get(`station:${s.id}`);
    if (marker && data) {
      const html = stationHtml(s, providerNames(data));
      marker.setPopupContent(html).setTooltipContent(html);
    }
  } catch {
    // no address: the popup keeps the name of the provider
  }
}

const itemKey = (e: Event) => (e.target as HTMLElement).closest<HTMLElement>("li[data-key]")?.dataset.key;
nearbyEl.addEventListener("click", (e) => {
  const key = itemKey(e);
  if (key) showItem(key);
});
nearbyEl.addEventListener("keydown", (e) => {
  const key = itemKey(e);
  if (key && (e.key === "Enter" || e.key === " ")) {
    e.preventDefault();
    showItem(key);
  }
});

content.querySelectorAll<HTMLButtonElement>("button[data-sort]").forEach((button) =>
  button.addEventListener("click", () => {
    sort = button.dataset.sort === "availability" ? "availability" : "distance";
    content.querySelectorAll("button[data-sort]").forEach((b) => b.setAttribute("aria-pressed", String(b === button)));
    if (data) renderNearby(data, colors(data));
  }),
);

function providerLabel(p: RentalsResult["providers"][number], providerColors: Map<string, string>): string {
  const formFactors = p.formFactors.map(formFactor).join(", ");
  const counts = [
    ...(p.formFactors.length ? [formFactors] : []),
    ...(p.stations ? [t("rentals.stations", { count: p.stations }), t("rentals.atStations", { count: p.stationVehicles ?? 0 })] : []),
    ...(p.vehicles ? [t("rentals.freeFloating", { count: p.vehicles })] : []),
    ...(p.areaVehicles ? [t("rentals.areaVehicles", { count: p.areaVehicles })] : []),
  ];
  return `
      <label class="chip-toggle" title="${esc(p.operator ?? "")}">
        <input type="checkbox" data-provider="${esc(p.id)}" ${hidden.has(p.id) ? "" : "checked"} />
        <i style="background:${esc(providerColors.get(p.id))}"></i>${esc(p.name)}
        <span class="muted">${esc(counts.join(" · "))}</span>
      </label>`;
}

/**
 * Binds the details of a station or vehicle to its marker: a tooltip on hover, a popup on click, which also zooms on it
 * and selects it in the nearby list.
 */
function bindDetails(marker: L.CircleMarker, key: string, html: string): void {
  marker
    .bindTooltip(html)
    .bindPopup(html, { closeButton: false })
    .on("mouseover", () => {
      if (marker.isPopupOpen()) marker.closeTooltip();
    })
    .on("click", () => showItem(key));
  markers.set(key, marker);
}

function drawStations(data: RentalsResult, providerColors: Map<string, string>): void {
  const names = providerNames(data);
  for (const s of data.stations) {
    if (hidden.has(s.providerId)) continue;
    const marker = L.circleMarker([s.lat, s.lon], {
      radius: 4 + Math.min(8, Math.sqrt(s.vehiclesAvailable) * 1.5),
      color: providerColors.get(s.providerId),
      weight: 2,
      fillColor: providerColors.get(s.providerId),
      fillOpacity: s.vehiclesAvailable > 0 ? 0.6 : 0.1,
    }).addTo(layer);
    bindDetails(marker, `station:${s.id}`, stationHtml(s, names));
  }
}

function drawVehicles(data: RentalsResult, providerColors: Map<string, string>): void {
  const names = providerNames(data);
  for (const v of data.vehicles) {
    if (hidden.has(v.providerId)) continue;
    const marker = L.circleMarker([v.lat, v.lon], {
      radius: 3,
      stroke: false,
      fillColor: providerColors.get(v.providerId),
      fillOpacity: v.available ? 0.9 : 0.3,
    }).addTo(layer);
    bindDetails(marker, `vehicle:${v.id}`, vehicleHtml(v, names));
  }
}

providersEl.addEventListener("change", (e) => {
  const input = e.target as HTMLInputElement;
  const id = input.dataset.provider;
  if (!id) return;
  if (input.checked) hidden.delete(id);
  else hidden.add(id);
  shareProviders();
  // the providers are left as they are (the checkbox keeps the focus): only their stations and vehicles change
  if (data) drawProviders(data, colors(data));
});

const style = document.createElement("style");
style.textContent = `
  .rentals { display: flex; flex-direction: column; gap: 12px; }
  .rentals .side { display: contents; }
  :root[data-fill-page] .rentals { flex: 1; }

  /* fullscreen: the providers and the nearby list in a side bar, the map beside it; on a phone, the map above */
  :root[data-display-mode="fullscreen"] .rentals { flex: 1; min-height: 0; display: grid; gap: 10px;
    grid-template-columns: minmax(260px, 320px) minmax(0, 1fr); grid-template-rows: minmax(0, 1fr); }
  :root[data-display-mode="fullscreen"] .rentals .side { display: flex; flex-direction: column; gap: 10px; min-height: 0; }
  :root[data-display-mode="fullscreen"] #providers { flex-direction: column; align-items: stretch; flex-wrap: nowrap;
    max-height: 40%; overflow-y: auto; padding: 1px; }
  :root[data-display-mode="fullscreen"] #providers .chip-toggle { flex: none; border-radius: var(--border-radius-md); flex-wrap: wrap; }
  .nearby { display: flex; flex-direction: column; gap: 8px; flex: 1; min-height: 0; }
  .nearby-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 6px; }
  .nearby .list { overflow-y: auto; padding: 1px; }
  .nearby .list > li { display: grid; grid-template-columns: 10px minmax(0, 1fr) auto; align-items: center; gap: 10px; padding: 8px 10px; }
  .nearby .list > li:focus-visible { outline: none; box-shadow: var(--focus-ring); }
  .nearby i { width: 10px; height: 10px; border-radius: 50%; }
  .nearby i.station { border-radius: 3px; }
  .nearby .what { display: flex; flex-direction: column; min-width: 0; }
  .nearby .what > * { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  @media (max-width: 640px) {
    :root[data-display-mode="fullscreen"] .rentals { grid-template-columns: minmax(0, 1fr); grid-template-rows: minmax(0, 55fr) minmax(0, 45fr); }
    :root[data-display-mode="fullscreen"] .rentals .side { order: 1; }
    /* a long name of an operator above its counts rather than squeezed beside them */
    #providers .chip-toggle { border-radius: var(--border-radius-md); flex-wrap: wrap; }
  }
`;
document.head.appendChild(style);
