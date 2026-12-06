// What the server adds to the results of the tools for the views (server/…/dto/Trains.kt): the train of the departures
// and legs, the board of a station. The fixtures of the tests get it here, as from the server; trains.test.ts checks this
// copy against the cases computed by the server (trains.json, written by TrainsTest).
import type { AreaResult, DeparturesResult, ItineraryDto, JourneyResult, TrainDto, TripResult } from "../shared/types";

const RAIL_MODES = new Set(["RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"]);
const IDF_LINES = new Set(["A", "B", "C", "D", "E", "H", "J", "K", "L", "N", "P", "R", "U", "V", "T1", "T2", "T3a", "T3b", "T4", "T5", "T6", "T7", "T8", "T9", "T10", "T11"]);
const IDF_AGENCIES = /\b(RER|Transilien|SNCF|RATP)\b/i;
const BRANDS: { logo: string; line?: RegExp; lineAgency?: RegExp; agency?: RegExp }[] = [
  { logo: "inoui", line: /^TGV\s*INOUI\b/i },
  { logo: "ouigo", line: /^OUIGO/i },
  { logo: "lyria", line: /^(TGV\s*)?LYRIA\b/i },
  { logo: "thalys", line: /^THALYS\b/i },
  { logo: "eurostar", line: /^(EST|EUROSTAR)\b/i, agency: /^Eurostar$/i },
  { logo: "frecciarossa", line: /^(FR|FRECCIAROSSA)$/i },
  { logo: "intercites", line: /^(IC|INTERCIT[EÉ]S)$/i, lineAgency: /^(SNCF\b.*)?$/i },
];
const TER_LINE_CODE = /^[A-Z]{1,2}\d{1,3}$/;
const REGIONAL_MODES = new Set(["REGIONAL_FAST_RAIL", "REGIONAL_RAIL"]);

const trailingDigits = (value?: string | null) => /(\d+)\s*$/.exec(value ?? "")?.[1];

function brandOf(mode: string, line?: string | null, agency?: string | null, trainNumber?: string | null): TrainDto | null {
  if (!RAIL_MODES.has(mode) || !line?.trim()) return null;
  const number = trailingDigits(trainNumber) ?? (trainNumber?.trim() || undefined);
  const match = /^(.*\S)\s+(\d+)$/.exec(line.trim());
  const lineBrand = match && (!number || match[2] === number) ? match[1] : line.trim();
  const ter = REGIONAL_MODES.has(mode) && (/^TER\b/i.test(agency ?? "") || (/^SNCF\b/i.test(agency ?? "") && TER_LINE_CODE.test(lineBrand)));
  const brand = ter ? "TER" : lineBrand;
  const logo = BRANDS.find(
    (b) => (b.line?.test(brand) && (!b.lineAgency || (agency != null && b.lineAgency.test(agency)))) || (!!agency && b.agency?.test(agency)),
  )?.logo;
  return clean({ brand, number: number ?? match?.[2], logo });
}

function pictogramOf(mode: string, line?: string | null, agency?: string | null): string | undefined {
  const name = line?.trim();
  if (!name || !IDF_LINES.has(name) || !agency || !IDF_AGENCIES.test(agency)) return undefined;
  return (name.startsWith("T") ? mode === "TRAM" : RAIL_MODES.has(mode)) ? name : undefined;
}

const clean = (train: TrainDto): TrainDto => Object.fromEntries(Object.entries(train).filter(([, v]) => v !== undefined)) as TrainDto;

/** The train as the server computes it (trainOf of Trains.kt). */
export function trainOf(
  mode: string,
  line?: string | null,
  agency?: string | null,
  trainNumber?: string | null,
  headsign?: string | null,
  end?: string | null,
): TrainDto | undefined {
  const pictogram = pictogramOf(mode, line, agency);
  const brand = brandOf(mode, line, agency, trainNumber);
  const code = headsign?.trim();
  const mission = code && pictogram && !pictogram.startsWith("T") && /^\p{L}{4}$/u.test(code) && code !== end?.trim() ? code.toUpperCase() : undefined;
  if (!brand && !pictogram) return undefined;
  return clean({ ...brand, pictogram, mission });
}

const BOARDS: [string, string, string][] = [
  ["sncf", "FR", "Europe/Paris"],
  ["db", "DE", "Europe/Berlin"],
  ["rfi", "IT", "Europe/Rome"],
  ["adif", "ES", "Europe/Madrid"],
  ["sncb", "BE", "Europe/Brussels"],
  ["nationalRail", "GB", "Europe/London"],
  ["sbb", "CH", "Europe/Zurich"],
  ["ns", "NL", "Europe/Amsterdam"],
];

/** The board of a station, as the server chooses it. */
export function boardOf(data: DeparturesResult): string | undefined {
  if (!data.stopTimes.some((st) => RAIL_MODES.has(st.mode))) return undefined;
  return BOARDS.find(([, country, tz]) => (data.stop.country ? data.stop.country === country : data.stop.tz === tz))?.[0];
}

function itinerary(it: ItineraryDto): ItineraryDto {
  return {
    ...it,
    legs: it.legs.map((leg) => ("train" in leg ? leg : { ...leg, train: trainOf(leg.mode, leg.line, leg.agency ?? "", leg.trainNumber, leg.headsign, leg.terminus ?? leg.to.name) })),
  };
}

/** [result] with what the server adds to it for the views; what a test gives already is kept. */
export function withTrains<T>(result: T): T {
  const data = result as { kind?: string } | null;
  switch (data?.kind) {
    case "departures": {
      const d = data as DeparturesResult;
      const stopTimes = d.stopTimes.map((st) => {
        if ("train" in st) return st;
        const end = (d.arriveBy ? st.stops?.[0] : st.stops?.at(-1))?.name ?? st.headsign;
        return { ...st, train: trainOf(st.mode, st.line, st.agency, st.trainNumber, st.headsign, end) };
      });
      const stationLines = d.stationLines?.map((l) => {
        if ("train" in l) return l;
        const pictogram = trainOf(l.mode, l.line, l.agency)?.pictogram;
        return { ...l, train: pictogram ? { pictogram } : undefined };
      });
      const enriched = { ...d, stopTimes, stationLines };
      return { ...enriched, board: "board" in d ? d.board : boardOf(enriched) } as T;
    }
    case "trip":
      return { ...(data as TripResult), itinerary: itinerary((data as TripResult).itinerary) } as T;
    case "journey": {
      const j = data as JourneyResult;
      return { ...j, itineraries: j.itineraries.map(itinerary), direct: (j.direct ?? []).map(itinerary) } as T;
    }
    case "area":
    case "routeDetails": {
      const a = data as AreaResult;
      return { ...a, routes: a.routes.map((r) => ("train" in r ? r : { ...r, train: trainOf(r.mode, r.names.join(" / ")) })) } as T;
    }
    default:
      return result;
  }
}
