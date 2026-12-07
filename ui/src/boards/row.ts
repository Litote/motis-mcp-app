// What the boards of the railway stations of a country (see index.ts) are given to draw a departure.
import { delayMinutes } from "../shared/format";
import { t } from "../shared/i18n";
import type { StopTimeDto } from "../shared/types";

/** A departure (or an arrival) of a board, and what the view knows about it. */
export interface BoardRow {
  st: StopTimeDto;
  /** Index of the departure in the result, in `data-index`. */
  index: number;
  arriveBy: boolean;
  /** Time zone of the station. */
  tz?: string;
  /** Classes of the departure gone (`past`) and of the one of the trip opened (`open`). */
  classes: string;
  /** Mark of the alerts it shares with other departures (listed under the banner of the board). */
  alertMark: string;
  /** Its own alerts, under it. */
  alertLine: string;
  /** Marks its time when theoretical: the board mixes real and theoretical times. */
  markTheoretical: boolean;
  /** Mark of its time on a day after the one asked (see dayShiftMark), after its time. */
  dayShift: string;
}

/** Board of the railway stations of a country, like the ones at its stations. */
export interface CountryBoard {
  /** Class of the `<ol>` of the board (with `arrivals` for the arrivals). */
  className: string;
  /** Name of the board, given by the server to the railway stations of its country (DeparturesResult.board). */
  name: string;
  /** The departure is on the board: the others (buses, metros...) are listed below it, on the generic board. */
  onBoard(st: StopTimeDto): boolean;
  /** `<li>` of a departure, with `data-index`. */
  row(row: BoardRow): string;
  /** `<li>` heading the departures (or the arrivals), if any: its title, its column labels. */
  header?(arriveBy: boolean): string;
  /** Animates the boards under [root], once in the page (drawn again on each call). */
  mount?(root: ParentNode): void;
  /** Style of the board. */
  css: string;
}

/** Delay of a departure in minutes, in real time; 0 without it. */
export const delayOf = (st: StopTimeDto) => (st.realTime ? delayMinutes(st.time, st.scheduledTime) : 0);

/**
 * Category and number of a train: "ICE" and "546" for the line "ICE 546", the line ("RE2", "C4a") when it is not
 * followed by the number (see TrainDto, computed by the server).
 */
export function trainName(st: StopTimeDto): { category: string; number?: string } | null {
  return st.train?.brand ? { category: st.train.brand, number: st.train.number } : null;
}

/** Long-distance trains (high speed, intercity, night trains). */
export const LONG_DISTANCE_MODES = new Set(["HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL"]);

/** A theoretical time (no real time) cannot be told from an on-time one: marked on a board mixing both. */
export const theoreticalMark = () =>
  `<span class="muted theoretical" title="${t("departures.theoretical.title")}">${t("departures.theoretical")}</span>`;

/**
 * The end of the trip of a departure (its origin for an arrival), the big label of a board, and the stops in between
 * (from the station, or to it for an arrival); the headsign when the stops are unknown. A stop of a blank name (a bad
 * feed) is left out: the end of a departure is then its headsign (without the time of the stop), the origin of an arrival
 * its first stop with a name (its headsign is where it goes, the station itself: none when no stop has a name). As the
 * image of the board (CountryBoardImage.tripEnd).
 */
export function tripEnd(st: StopTimeDto, arriveBy: boolean): { label: string; time?: string; via: { name: string; time?: string }[] } {
  const stops = st.stops ?? [];
  const named = (stop: { name: string }) => stop.name.trim() !== "";
  const origin = stops.findIndex(named);
  const end = arriveBy ? stops[origin] : stops.at(-1);
  // the origin of an arrival is a stop with a name; the last stop of a departure may have none
  const endName = end && named(end) ? end.name : undefined;
  const fallback = arriveBy && stops.length > 0 ? "" : st.headsign;
  const label = endName ?? fallback;
  const via = (arriveBy ? stops.slice(origin + 1) : stops.slice(0, -1)).filter(named);
  return { label, time: endName === undefined ? undefined : end?.time, via };
}
