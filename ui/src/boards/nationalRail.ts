// Board of the British railway stations, like the live departures of National Rail: navy on white, the columns Time,
// Destination, Plat, Expected ("On time" in green, the expected time or "Cancelled" in red), the stops and the operator
// below the destination.
import { esc, boardTime } from "../shared/format";
import { t } from "../shared/i18n";
import { RAIL_MODES } from "../shared/sncf";
import { delayOf, theoreticalMark, tripEnd, type BoardRow, type CountryBoard } from "./row";

function row({ st, index, arriveBy, tz, classes, alertMark, alertLine, markTheoretical, dayShift }: BoardRow): string {
  const end = tripEnd(st, arriveBy);
  const stops = end.via.map((s) => esc(s.name)).join(", ");
  let expected = "";
  if (st.cancelled) expected = `<span class="cancelled">${t("departures.cancelled")}</span>`;
  else if (delayOf(st) > 0) expected = `<span class="late" title="${t("departures.expected", { time: boardTime(st.time, tz) })}">${boardTime(st.time, tz)}</span>`;
  else if (st.realTime) expected = `<span class="on-time">${t("departures.onTime")}</span>`;
  else if (markTheoretical) expected = theoreticalMark();
  return `
    <li class="train ${st.cancelled ? "deleted" : ""} ${classes}" data-index="${index}" tabindex="0">
      <span class="time">${boardTime(st.scheduledTime ?? st.time, tz)}${dayShift}</span>
      <div class="destination">
        <div class="name"><span>${esc(end.label)}</span>${alertMark}</div>
        <div class="calling" title="${esc(stops)}">${stops}</div>
        <div class="operator">${esc(st.agency)}</div>
        ${alertLine}
      </div>
      <span class="plat" title="${st.track ? t("track", { track: esc(st.track) }) : ""}">${esc(st.track)}</span>
      <span class="expected">${expected}</span>
    </li>`;
}

const css = `
  ol.nr-board { --navy: #14284b; --ink: #1b1f2a; --grey: #5a6275; --green: #0a7a35; --red: #c8102e; list-style: none; margin: 0; padding: 0 10px;
    background: #fff; color: var(--ink); border: 1px solid #d5d9e2; border-top: 6px solid var(--navy); border-radius: var(--border-radius-sm); overflow: hidden; }
  ol.nr-board .train { display: grid; grid-template-columns: 3rem minmax(0, 1fr) 2rem 4.75rem; gap: 8px; align-items: start; padding: 7px 0;
    border-bottom: 1px solid #d5d9e2; cursor: pointer; }
  ol.nr-board .train:last-child { border-bottom: 0; }
  ol.nr-board .train:hover { background: #f2f4f8; }
  ol.nr-board .train.past > * { opacity: 0.5; }
  ol.nr-board .train.open { box-shadow: inset 0 0 0 2px var(--navy); }
  ol.nr-board .time { color: var(--navy); font-weight: 700; font-variant-numeric: tabular-nums; }
  ol.nr-board .destination { min-width: 0; }
  ol.nr-board .name { display: flex; align-items: center; min-width: 0; font-weight: 700; }
  ol.nr-board .name > span:first-child { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  ol.nr-board .deleted .name > span:first-child { text-decoration: line-through; }
  ol.nr-board .calling, ol.nr-board .operator { color: var(--grey); font-size: 0.72rem; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  ol.nr-board .calling:empty, ol.nr-board .operator:empty { display: none; }
  ol.nr-board .plat { color: var(--navy); font-weight: 700; text-align: center; white-space: nowrap; overflow: hidden; }
  ol.nr-board .expected { font-weight: 700; text-align: right; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  ol.nr-board .expected > span:first-letter { text-transform: uppercase; }
  ol.nr-board .expected .on-time { color: var(--green); }
  ol.nr-board .expected .late, ol.nr-board .expected .cancelled { color: var(--red); }
  ol.nr-board .expected .theoretical { color: var(--grey); font-size: 0.7rem; font-weight: 400; }
  ol.nr-board .alert-mark, ol.nr-board .alert-line { color: #b25e00; }
  ol.nr-board .alert-mark.severe, ol.nr-board .alert-line.severe { color: var(--red); }
  /* a phone: the destination on several lines rather than cut */
  @media (max-width: 480px) {
    ol.nr-board .train { grid-template-columns: 3rem minmax(0, 1fr) 1.6rem minmax(3rem, max-content); gap: 6px; }
    ol.nr-board .name > span:first-child { white-space: normal; overflow-wrap: anywhere; }
  }
  :root[data-display-mode="fullscreen"] ol.nr-board { font-size: 17px; }
  :root[data-display-mode="fullscreen"] ol.nr-board .train { grid-template-columns: 3.6rem minmax(0, 1fr) 2.5rem 5.75rem; padding: 9px 0; }
`;

/** British railway stations, not the bus, tram or Underground stops; the trains on the board. */
export const nationalRailBoard: CountryBoard = {
  className: "nr-board",
  name: "nationalRail",
  onBoard: (st) => RAIL_MODES.has(st.mode),
  row,
  css,
};
