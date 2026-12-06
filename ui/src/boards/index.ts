// Boards of the railway stations of some countries, like the ones at their stations: the other stops get the generic
// board. A country is added with a CountryBoard (see row.ts) in COUNTRY_BOARDS.
import { RAIL_MODES } from "../shared/sncf";
import type { DeparturesResult } from "../shared/types";
import { adifBoard } from "./adif";
import { dbBoard } from "./db";
import { nationalRailBoard } from "./nationalRail";
import { nsBoard } from "./ns";
import { rfiBoard } from "./rfi";
import type { CountryBoard } from "./row";
import { sbbBoard } from "./sbb";
import { sncbBoard } from "./sncb";
import { sncfBoard } from "./sncf";

export { theoreticalMark, type BoardRow, type CountryBoard } from "./row";

/** France, Germany, Italy, Spain, Belgium, the United Kingdom, Switzerland and the Netherlands. */
const COUNTRY_BOARDS: CountryBoard[] = [sncfBoard, dbBoard, rfiBoard, adifBoard, sncbBoard, nationalRailBoard, sbbBoard, nsBoard];

/** Country (ISO 3166-1 alpha-2) and time zone of each board, for a result without its board (see [countryBoard]). */
const COUNTRIES: Record<string, { country: string; tz: string }> = {
  sncf: { country: "FR", tz: "Europe/Paris" },
  db: { country: "DE", tz: "Europe/Berlin" },
  rfi: { country: "IT", tz: "Europe/Rome" },
  adif: { country: "ES", tz: "Europe/Madrid" },
  sncb: { country: "BE", tz: "Europe/Brussels" },
  nationalRail: { country: "GB", tz: "Europe/London" },
  sbb: { country: "CH", tz: "Europe/Zurich" },
  ns: { country: "NL", tz: "Europe/Amsterdam" },
};

/**
 * Board of the station of [data] like the ones of its country, if any: the one chosen by the server
 * (DeparturesResult.board), only with trains among the departures shown (not on the bus tab of a railway station). A
 * result without it (stored before the server chose it) gets the board of its country, else of its time zone, as the
 * server chooses it (server/…/dto/Trains.kt).
 */
export function countryBoard(data: DeparturesResult): CountryBoard | undefined {
  if (!data.stopTimes.some((st) => RAIL_MODES.has(st.mode))) return undefined;
  if (data.board) return COUNTRY_BOARDS.find((board) => board.name === data.board);
  const { country, tz } = data.stop;
  return COUNTRY_BOARDS.find((board) => (country ? COUNTRIES[board.name]?.country === country : COUNTRIES[board.name]?.tz === tz));
}

/** Animates the boards of the countries under [root], once in the page. */
export const mountCountryBoards = (root: ParentNode) => COUNTRY_BOARDS.forEach((board) => board.mount?.(root));

/** Style of the boards of the countries. */
export const countryBoardsCss = COUNTRY_BOARDS.map((board) => board.css).join("");
