// Board of the French railway stations, like the ones of the SNCF stations (and of Carto Tchoo): the number of a train
// alternates with its state, its stops scroll, its destination (origin of an arrival) among them.
import { esc, lineBadge, boardTime } from "../shared/format";
import { t } from "../shared/i18n";
import { RAIL_MODES, linePictogram, trainLogo } from "../shared/sncf";
import type { StopTimeDto } from "../shared/types";
import { delayOf, theoreticalMark, tripEnd, type BoardRow, type CountryBoard } from "./row";

/** Logo of the brand (or brand name) of a train, or pictogram / badge of a line. */
function origin(st: StopTimeDto): string {
  const pictogram = linePictogram(st.train);
  if (pictogram) return `<span class="sncf-line ${st.train?.pictogram?.startsWith("T") ? "tram" : ""}">${pictogram}</span>`;
  const logo = trainLogo(st.train);
  if (logo) return logo;
  if (st.train?.brand) return `<span class="brand">${esc(st.train.brand)}</span>`;
  return lineBadge(st.mode, st.line, st.routeColor, st.routeTextColor, st.train);
}

/** State of a departure, alternating with its number: cancelled, late, on time (in real time only), else none. */
function stateOf(st: StopTimeDto, tz?: string): { state: string; status: string } {
  const delay = delayOf(st);
  if (st.cancelled) return { state: "deleted", status: `<span class="min deleted">${t("departures.cancelled")}</span>` };
  if (delay > 0) {
    const title = t("departures.expected", { time: boardTime(st.time, tz) });
    return { state: "delayed", status: `<span class="min" title="${title}">${t("departures.delay", { minutes: delay })}</span>` };
  }
  if (st.realTime) return { state: "", status: `<span class="on-time">${t("departures.onTime")}</span>` };
  return { state: "", status: "" };
}

const POINT = `<span class="point" aria-hidden="true"></span>`;

function row({ st, index, arriveBy, tz, classes, alertMark, alertLine, markTheoretical, dayShift }: BoardRow): string {
  const tr = st.train?.brand ? st.train : undefined;
  // the end of the trip (origin of an arrival) is the big label; the second line scrolls all the stops, it included
  const { label } = tripEnd(st, arriveBy);
  const stops = st.stops ?? [];
  // a RER or Transilien train: its mission code rather than its number, its line already shown by its pictogram
  const mission = st.train?.mission;
  const number = mission ?? tr?.number;
  const category = tr && !st.train?.pictogram && tr.brand !== number ? tr.brand : "";
  const via = stops.map((s) => `<span class="etape">${esc(s.name)}</span>`).join(POINT);
  const { state, status } = stateOf(st, tz);
  const theoretical = markTheoretical && !st.realTime && !st.cancelled ? theoreticalMark() : "";
  const numberTitle = mission && tr?.number ? ` title="${esc(tr.number)}"` : "";
  const ident = `<span class="ident"><span class="categorie">${esc(category)}</span><span class="numero"${numberTitle}>${esc(number)}</span></span>`;
  const alternates = status && (number || category);
  return `
    <li class="train ${state} ${classes}" data-index="${index}" tabindex="0">
      <span class="origine">${origin(st)}</span>
      <span class="repere ${alternates ? "alterne" : ""}">${number || category ? ident : ""}${status ? `<span class="etat">${status}</span>` : ""}</span>
      <div class="lines">
        <div class="main-line">
          <span class="heure">${boardTime(st.scheduledTime ?? st.time, tz)}${dayShift}</span>
          <span class="station-label"><span>${esc(label)}</span>${alertMark}${theoretical}</span>
        </div>
        <div class="second-line" title="${esc(stops.map((s) => `${s.name} ${boardTime(s.time, tz)}`).join(" • "))}">${
          via ? `<span class="ruban"><span class="defile">${via}${POINT}</span></span>` : ""
        }</div>
        ${alertLine}
      </div>
      <span class="platform ${st.track ? "" : "empty"}" title="${st.track ? t("track", { track: esc(st.track) }) : ""}">${esc(st.track)}</span>
    </li>`;
}

/** The title of the board, written down its right side as at the stations. */
const header = (arriveBy: boolean) =>
  `<li class="filigrane" aria-hidden="true">${t(arriveBy ? "departures.arrivals" : "departures.departures")}</li>`;

/** Speed of the stops scrolling, in pixels per second. */
const SCROLL_SPEED = 45;

/**
 * The stops of the departures under [root] scroll from right to left, in a loop, as on the screens of the stations:
 * their copy follows them, each one at least as wide as the line so that the loop has no hole. Done again on each call,
 * the width of the board having changed.
 */
function mount(root: ParentNode): void {
  root.querySelectorAll<HTMLElement>("ol.sncf-board .second-line").forEach((line) => {
    const ribbon = line.querySelector<HTMLElement>(".ruban");
    if (!ribbon) return;
    ribbon.querySelectorAll(".defile.copie").forEach((copy) => copy.remove());
    ribbon.classList.remove("actif");
    const stops = ribbon.querySelector<HTMLElement>(".defile")!;
    ribbon.style.setProperty("--cadre", `${line.clientWidth}px`);
    ribbon.classList.add("actif");
    const copy = stops.cloneNode(true) as HTMLElement;
    copy.classList.add("copie");
    copy.setAttribute("aria-hidden", "true");
    ribbon.append(copy);
    ribbon.style.setProperty("--duree", `${Math.max(4, Math.max(stops.scrollWidth, line.clientWidth) / SCROLL_SPEED).toFixed(1)}s`);
  });
}

let resizeTimer: ReturnType<typeof setTimeout> | undefined;
globalThis.addEventListener?.("resize", () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => mount(document), 200);
});

/** Colors of the SNCF boards: blue for the departures, green for the arrivals. */
const css = `
  ol.sncf-board { --bright: #2b67b0; --dark: #103a78; --yellow: #fde68a; --via: #c3cdf2; --mark: rgba(160, 196, 240, 0.55);
    position: relative; list-style: none; margin: 0; padding: 0; background: var(--bright); color: #fff;
    border-radius: var(--border-radius-sm); overflow: hidden; }
  ol.sncf-board.arrivals { --bright: #24842b; --dark: #0d5f13; --via: #c9ecc4; --mark: rgba(170, 225, 170, 0.5); }
  ol.sncf-board .filigrane { position: absolute; z-index: 1; top: 0.25rem; right: 0.3rem; writing-mode: vertical-rl; color: var(--mark);
    font-size: 3.2rem; font-weight: 800; line-height: 1; letter-spacing: 0.05em; white-space: nowrap; pointer-events: none; user-select: none; }
  ol.sncf-board .train { position: relative; display: flex; align-items: flex-start; gap: 8px; padding: 6px 8px; cursor: pointer; }
  ol.sncf-board .train > * { position: relative; z-index: 2; }
  ol.sncf-board .train:nth-child(2n of .train):not(.deleted) { background: var(--dark); }
  ol.sncf-board .train.deleted { background: #b93535; }
  ol.sncf-board .train:hover { filter: brightness(1.15); }
  ol.sncf-board .train.past > * { opacity: 0.5; }
  ol.sncf-board .origine { flex: none; width: 2.5rem; height: 1.6rem; display: flex; align-items: center; font-size: 0.55rem; font-weight: 700; text-transform: uppercase; overflow: hidden; }
  ol.sncf-board .origine > svg { max-width: 2.5rem; max-height: 1.25rem; width: 2.5rem; }
  ol.sncf-board .origine .brand { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  ol.sncf-board .origine .sncf-line svg { width: 1.25rem; height: 1.25rem; }
  ol.sncf-board .repere { flex: none; display: grid; width: 4rem; height: 1.6rem; align-items: center; font-weight: 700; white-space: nowrap; overflow: hidden; }
  ol.sncf-board .repere > * { grid-area: 1 / 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; }
  ol.sncf-board .ident { display: flex; flex-direction: column; line-height: 1.05; }
  ol.sncf-board .categorie { font-size: 0.55rem; font-weight: 600; }
  ol.sncf-board .categorie:empty { display: none; }
  ol.sncf-board .numero { font-size: 0.72rem; overflow: hidden; text-overflow: ellipsis; }
  /* "retard 20 min" on two lines rather than cut */
  ol.sncf-board .etat { font-size: 0.65rem; line-height: 1.05; white-space: normal; }
  ol.sncf-board .alterne > .ident { animation: sncf-ident 6s steps(1, end) infinite; }
  ol.sncf-board .alterne > .etat { animation: sncf-etat 6s steps(1, end) infinite; }
  @keyframes sncf-ident { 0% { visibility: visible; } 50% { visibility: hidden; } }
  @keyframes sncf-etat { 0% { visibility: hidden; } 50% { visibility: visible; } }
  ol.sncf-board .on-time { color: #d8fbdf; }
  ol.sncf-board.arrivals .on-time { color: #eafff0; }
  ol.sncf-board .min { color: #ffa24d; }
  ol.sncf-board .min.deleted { color: #fff; }
  ol.sncf-board .lines { flex: 1; min-width: 0; }
  ol.sncf-board .main-line { display: flex; align-items: center; gap: 0.6rem; min-width: 0; height: 1.6rem; }
  ol.sncf-board .heure { flex: none; color: var(--yellow); font-size: 1.15em; font-weight: 700; font-variant-numeric: tabular-nums; }
  ol.sncf-board .station-label { display: flex; align-items: center; gap: 0.25rem; min-width: 0; font-size: 1.15em; font-weight: 500; }
  ol.sncf-board .station-label > span:first-child { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  ol.sncf-board .theoretical { flex: none; color: #cdd5e0; font-size: 0.7rem; font-weight: 400; white-space: nowrap; }
  ol.sncf-board .second-line { margin-top: 1px; color: var(--via); font-size: 0.9em; white-space: nowrap; overflow: hidden; }
  ol.sncf-board .second-line:empty { display: none; }
  ol.sncf-board .ruban { display: inline-flex; }
  ol.sncf-board .defile { display: inline-flex; align-items: center; flex: none; }
  ol.sncf-board .point { display: inline-block; width: 0.45em; height: 0.45em; margin: 0 0.35em; border-radius: 50%; background: var(--yellow); }
  ol.sncf-board .ruban:not(.actif) .defile > .point:last-child { display: none; }
  ol.sncf-board .ruban.actif .defile { min-width: var(--cadre, 0px); }
  ol.sncf-board .ruban.actif { animation: sncf-defile var(--duree, 10s) linear infinite; }
  @keyframes sncf-defile { from { transform: translateX(0); } to { transform: translateX(-50%); } }
  ol.sncf-board .alert-line { color: var(--yellow); font-size: 0.7rem; }
  ol.sncf-board .platform { flex: none; display: flex; align-items: center; justify-content: center; min-width: 1.8rem; height: 1.8rem; padding: 0 0.15rem;
    box-sizing: border-box; border: 2px solid #fff; border-radius: 6px; color: #fff; font-size: 1.15rem; font-weight: 700; white-space: nowrap; }
  ol.sncf-board .platform.empty { border-color: transparent; }
  ol.sncf-board .deleted .platform:not(.empty) { color: #ffc9c9; border-color: #ffc9c9; }
  ol.sncf-board .train.open { box-shadow: inset 0 0 0 3px var(--yellow); }
  @media (prefers-reduced-motion: reduce) {
    ol.sncf-board .ruban.actif { animation: none; }
    ol.sncf-board .alterne > .ident, ol.sncf-board .alterne > .etat { animation: none; }
    ol.sncf-board .train:not(.delayed):not(.deleted) .alterne > .etat, ol.sncf-board :is(.delayed, .deleted) .alterne > .ident { visibility: hidden; }
  }
  /* on a phone, no room beside the departures: the title would cover their destination and stops */
  @media (max-width: 480px) {
    ol.sncf-board .filigrane { display: none; }
    /* the destination on several lines, "scheduled" below it, rather than cut to a letter */
    ol.sncf-board .main-line { height: auto; min-height: 1.6rem; gap: 0.4rem; }
    ol.sncf-board .station-label { flex-wrap: wrap; gap: 0 0.35rem; }
    ol.sncf-board .station-label > span:first-child { white-space: normal; overflow-wrap: anywhere; }
  }
  :root[data-display-mode="fullscreen"] ol.sncf-board { font-size: 17px; }
  :root[data-display-mode="fullscreen"] ol.sncf-board .train { padding: 8px 10px; }
  :root[data-display-mode="fullscreen"] ol.sncf-board .filigrane { font-size: 4.5rem; }
  :root[data-display-mode="fullscreen"] ol.sncf-board .platform { min-width: 2.4rem; height: 2.4rem; font-size: 1.5rem; }
`;

/** French railway stations, not the bus or metro stops; the trains and Île-de-France trams on the board. */
export const sncfBoard: CountryBoard = {
  className: "sncf-board",
  name: "sncf",
  onBoard: (st) => RAIL_MODES.has(st.mode) || !!st.train?.pictogram,
  row,
  header,
  mount,
  css,
};
