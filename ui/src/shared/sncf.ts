// SNCF pictograms: logos of the train brands and pictograms of the Île-de-France lines (see sncf/README.md), drawn from
// the train of a departure or a leg as the server describes it (TrainDto, server/…/dto/Trains.kt).
import eurostar from "./sncf/eurostar.svg?raw";
import frecciarossa from "./sncf/frecciarossa.svg?raw";
import inoui from "./sncf/inoui.svg?raw";
import intercites from "./sncf/intercites.svg?raw";
import lyria from "./sncf/lyria.svg?raw";
import ouigo from "./sncf/ouigo.svg?raw";
import thalys from "./sncf/thalys.svg?raw";
import { esc } from "./format";
import type { LegDto, TrainDto } from "./types";

const linePictograms: Record<string, string> = Object.fromEntries(
  Object.entries(import.meta.glob<string>("./sncf/line-*.svg", { query: "?raw", import: "default", eager: true })).map(
    ([path, svg]) => [path.replace(/^.*line-(.*)\.svg$/, "$1"), svg.trim()],
  ),
);

/** Logos of the brands, by the name the server gives them (TrainDto.logo). */
const LOGOS: Record<string, string> = Object.fromEntries(
  Object.entries({ eurostar, frecciarossa, inoui, intercites, lyria, ouigo, thalys }).map(([name, svg]) => [name, svg.trim()]),
);

export const RAIL_MODES = new Set([
  "RAIL",
  "HIGHSPEED_RAIL",
  "LONG_DISTANCE",
  "NIGHT_RAIL",
  "REGIONAL_FAST_RAIL",
  "REGIONAL_RAIL",
  "SUBURBAN",
]);

/** Filter of the trains in a query: RAIL also includes the metros for MOTIS. */
export const TRAIN_MODES = [...RAIL_MODES].filter((mode) => mode !== "RAIL");

/** Logo (SVG) of the brand of a train, if known. */
export const trainLogo = (train?: TrainDto | null): string | undefined => (train?.logo ? LOGOS[train.logo] : undefined);

/** Pictogram (SVG) of a RER, Transilien or tram line of Île-de-France, or null. */
export const linePictogram = (train?: TrainDto | null): string | null => (train?.pictogram ? (linePictograms[train.pictogram] ?? null) : null);

/**
 * Mission code of the train of a [leg] (its train), and where it goes: its terminus for a RER train with a mission code
 * (the end of the leg for a server without it), else its headsign.
 */
export function legDirection(leg: LegDto): { mission: string | null; direction: string } {
  const end = leg.terminus ?? leg.to.name;
  const mission = leg.train?.mission ?? null;
  return { mission, direction: mission ? end : (leg.headsign ?? leg.to.name) };
}

/** Blue of the SNCF departures boards, behind the logos of the brands (`.badge.sncf-train` in style.css). */
export const SNCF_BOARD_BLUE = "#103e7d";

/** Color of the pictogram of a line: its first fill other than the white or black of the number. */
function pictogramColor(svg: string): string | null {
  return [...svg.matchAll(/fill="(#[0-9a-f]{3,6})"/gi)].map((m) => m[1]).find((c) => !/^#(f{3}|f{6}|0{3}|0{6})$/i.test(c)) ?? null;
}

/** Color of the badge of an SNCF train or Île-de-France line (see [sncfBadge]), or null when it has none. */
export function sncfColor(train?: TrainDto | null): string | null {
  const pictogram = linePictogram(train);
  if (pictogram) return pictogramColor(pictogram);
  return trainLogo(train) ? SNCF_BOARD_BLUE : null;
}

/** Badge of an SNCF train or Île-de-France line ([line]) with its pictogram, or null when there is none. */
export function sncfBadge(line?: string | null, train?: TrainDto | null): string | null {
  const pictogram = linePictogram(train);
  if (pictogram) return `<span class="sncf-line ${train!.pictogram!.startsWith("T") ? "tram" : ""}" title="${esc(line)}">${pictogram}</span>`;
  const logo = trainLogo(train);
  if (!logo) return null;
  const numberSpan = train!.number ? `<span>${esc(train!.number)}</span>` : "";
  return `<span class="badge sncf-train" title="${esc(line)}">${logo}${numberSpan}</span>`;
}
