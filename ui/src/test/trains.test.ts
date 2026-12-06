import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import type { TrainDto } from "../shared/types";
import { trainOf } from "./trains";

interface Case {
  mode: string;
  line?: string;
  agency?: string;
  trainNumber?: string;
  headsign?: string;
  end?: string;
  train?: TrainDto;
}

describe("trains of the fixtures", () => {
  it("are those of the server", () => {
    // written by TrainsTest (server/…/dto/TrainsTest.kt)
    const cases = JSON.parse(readFileSync(resolve("src/test/trains.json"), "utf8")) as Case[];
    expect(cases.length).toBeGreaterThan(10);
    for (const c of cases) {
      expect(trainOf(c.mode, c.line, c.agency, c.trainNumber, c.headsign, c.end), JSON.stringify(c)).toEqual(c.train);
    }
  });
});
