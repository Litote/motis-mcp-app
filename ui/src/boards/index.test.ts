import { describe, expect, it } from "vitest";
import type { DeparturesResult } from "../shared/types";
import { countryBoard } from ".";

/** A result at a stop of [country] (time zone [tz]) with departures of [modes], and the [board] of the server if any. */
function result(modes: string[], stop: { country?: string; tz?: string }, board?: string): DeparturesResult {
  return {
    kind: "departures",
    stop: { name: "Station", lat: 0, lon: 0, ...stop },
    stopTimes: modes.map((mode) => ({ mode, line: "1", headsign: "Somewhere", agency: "Agency" })),
    board,
  } as unknown as DeparturesResult;
}

describe("countryBoard", () => {
  it("is the board chosen by the server", () => {
    expect(countryBoard(result(["HIGHSPEED_RAIL", "BUS"], { country: "FR", tz: "Europe/Paris" }, "db"))?.name).toBe("db");
  });

  it("is none for departures without trains, the bus tab of a railway station among them", () => {
    expect(countryBoard(result(["BUS", "SUBWAY"], { country: "FR", tz: "Europe/Paris" }, "sncf"))).toBeUndefined();
  });

  it("is the board of the country, else of the time zone, of a result stored before the server chose it", () => {
    expect(countryBoard(result(["HIGHSPEED_RAIL"], { country: "FR", tz: "Europe/Brussels" }))?.name).toBe("sncf");
    expect(countryBoard(result(["REGIONAL_RAIL"], { tz: "Europe/Berlin" }))?.name).toBe("db");
    expect(countryBoard(result(["REGIONAL_RAIL"], { country: "AT", tz: "Europe/Vienna" }))).toBeUndefined();
    expect(countryBoard(result(["BUS"], { country: "FR", tz: "Europe/Paris" }))).toBeUndefined();
  });
});
