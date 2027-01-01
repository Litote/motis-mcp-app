// structuredContent of the tools (see core/.../dto/Dtos.kt).
import type { Bbox, Polyline } from "./map";

/** Service alert active during a leg or at a stop time (plain text); [effect] and [cause] are GTFS-RT values. */
export interface AlertDto {
  header: string;
  description?: string;
  url?: string;
  effect?: string;
  cause?: string;
  /** End of its impact, when known. */
  end?: string;
  /** Text of its [url] when it ends the description ("veuillez cliquer sur :"), else the link is "more information". */
  linkText?: string;
}

export interface PlaceDto {
  name: string;
  lat: number;
  lon: number;
  stopId?: string;
  modes?: string[];
  track?: string;
  arrival?: string;
  departure?: string;
  scheduledArrival?: string;
  scheduledDeparture?: string;
  cancelled?: boolean;
  tz?: string;
  /** City or region of a place asked by name. */
  area?: string;
  /** Country of the railway station of a departures board (ISO 3166-1 alpha-2, e.g. "NL"), which chooses its board. */
  country?: string;
}

/**
 * What the views show of a train or of an Île-de-France line, as at the stations, computed by the server
 * (core/…/dto/Trains.kt): [logo] and [pictogram] name the pictograms of ./sncf (`<logo>.svg`, `line-<pictogram>.svg`).
 */
export interface TrainDto {
  /** Brand or category: "TGV INOUI", "TER", "ICE". */
  brand?: string;
  number?: string;
  logo?: string;
  pictogram?: string;
  /** Mission code of a RER or Transilien train (e.g. JUJU), shown in place of its number. */
  mission?: string;
}

export interface RouteDto {
  routeIdx: number;
  mode: string;
  names: string[];
  color?: string;
  textColor?: string;
  numStops: number;
  /** Brand or pictogram of the line. */
  train?: TrainDto;
}

export interface AreaResult {
  kind: "area" | "routeDetails";
  title: string;
  bbox: Bbox;
  zoom: number;
  stops: PlaceDto[];
  routes: RouteDto[];
  polylines: { polyline: Polyline; color?: string; routeIdx: number[] }[];
  totalStops: number;
  totalRoutes: number;
  zoomFiltered: boolean;
}

export interface ReachabilityResult {
  kind: "reachability";
  origin: PlaceDto;
  maxTravelTimeMinutes: number;
  places: { name: string; lat: number; lon: number; stopId?: string; durationMinutes?: number; transfers?: number }[];
  totalPlaces: number;
}

export interface StopTimeDto {
  time?: string;
  scheduledTime?: string;
  realTime: boolean;
  cancelled: boolean;
  mode: string;
  line: string;
  headsign: string;
  routeColor?: string;
  routeTextColor?: string;
  track?: string;
  agency: string;
  tripId: string;
  /** Train number or mission code. */
  trainNumber?: string;
  /** Trip of the same train in another feed that gives its real time, for trip_details. */
  realTimeTripId?: string;
  /** Next stops of the trip for a departure, previous stops for an arrival. */
  stops?: { name: string; time?: string }[];
  /** Indexes of its alerts in the alerts of the result. */
  alerts?: number[];
  train?: TrainDto;
}

export interface DeparturesResult {
  kind: "departures";
  stop: PlaceDto;
  arriveBy: boolean;
  stopTimes: StopTimeDto[];
  nextPageCursor?: string;
  previousPageCursor?: string;
  /** Lines of the station of the stop, on the first page of a railway station. */
  stationLines?: StationLineDto[];
  /** Alerts of the stop times, referenced by their index. */
  alerts?: AlertDto[];
  /** Board of the station like the ones of its country (sncf, db…), for a railway station of one of them. */
  board?: string;
  /** The board of the first tab of a railway station, shown without asking it (see TabBoard in core/.../Dtos.kt). */
  firstTab?: TabBoard;
}

/** The board of a tab, as the departures tool gives it for its modes and lines, loaded at [loadedAt]. */
export interface TabBoard {
  modes: string[];
  lines?: string[];
  loadedAt: string;
  board: DeparturesResult;
}

/** Line with departures at a station: train brand ("TGV INOUI") for the long-distance trains. */
export interface StationLineDto {
  mode: string;
  line: string;
  agency: string;
  routeColor?: string;
  routeTextColor?: string;
  /** Pictogram of an Île-de-France line. */
  train?: TrainDto;
}

export interface LegDto {
  mode: string;
  from: PlaceDto;
  to: PlaceDto;
  startTime: string;
  endTime: string;
  scheduledStartTime: string;
  scheduledEndTime: string;
  durationSeconds: number;
  realTime: boolean;
  distanceMeters?: number;
  line?: string;
  headsign?: string;
  /** Last stop of the trip, when the headsign is not its name (the mission code of a RER train). */
  terminus?: string;
  routeColor?: string;
  routeTextColor?: string;
  agency?: string;
  tripId?: string;
  /** Train number or mission code. */
  trainNumber?: string;
  intermediateStops?: PlaceDto[];
  polyline: Polyline;
  /** Indexes of its alerts in the alerts of the result. */
  alerts?: number[];
  train?: TrainDto;
}

export interface ItineraryDto {
  startTime: string;
  endTime: string;
  durationSeconds: number;
  transfers: number;
  legs: LegDto[];
}

export interface TripResult {
  kind: "trip";
  tripId: string;
  itinerary: ItineraryDto;
  /** Alerts of the legs, referenced by their index. */
  alerts?: AlertDto[];
}

export interface JourneyResult {
  kind: "journey";
  from: PlaceDto;
  to: PlaceDto;
  itineraries: ItineraryDto[];
  direct: ItineraryDto[];
  nextPageCursor?: string;
  previousPageCursor?: string;
  /** Alerts of the legs, referenced by their index. */
  alerts?: AlertDto[];
  /** Maximum walk (or bike ride) to the first stop and from the last one used by the search, in minutes. */
  maxWalkMinutes?: number;
}

export interface RentalProviderDto {
  id: string;
  name: string;
  groupId: string;
  operator?: string;
  url?: string;
  color?: string;
  formFactors: string[];
  /** Docking stations, or parking spots of free-floating operators. */
  stations: number;
  /** Free-floating vehicles. */
  vehicles: number;
  /** Vehicles available at the stations of the area. */
  stationVehicles?: number;
  /** Vehicles reported for the whole service area of the provider, not located. */
  areaVehicles?: number;
}

export interface RentalsResult {
  kind: "rentals";
  title: string;
  bbox?: Bbox;
  providers: RentalProviderDto[];
  stations: {
    id: string;
    name: string;
    lat: number;
    lon: number;
    providerId: string;
    /** Address of the station, when the provider reports one. */
    address?: string;
    /** The name is an internal id or note of the provider ("id_47388", "updated"), not to be shown. */
    unnamed?: boolean;
    vehiclesAvailable: number;
    /** Free docks, when the provider reports them. */
    docksAvailable?: number;
    formFactors: string[];
    isRenting: boolean;
    distanceKm?: number;
  }[];
  vehicles: { id: string; lat: number; lon: number; providerId: string; formFactor: string; propulsion: string; available: boolean }[];
  totalStations: number;
  totalVehicles: number;
}
