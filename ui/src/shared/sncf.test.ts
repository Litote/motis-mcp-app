import { describe, expect, it } from "vitest";
import { legDirection, linePictogram, sncfBadge, sncfColor, trainLogo } from "./sncf";
import type { LegDto } from "./types";

describe("SNCF pictograms", () => {
  it("draws the logos of the brands named by the server", () => {
    for (const logo of ["inoui", "ouigo", "lyria", "thalys", "eurostar", "frecciarossa", "intercites"]) {
      expect(trainLogo({ logo }), logo).toContain("<svg");
    }
    expect(trainLogo({ brand: "ICE" })).toBeUndefined();
    expect(trainLogo(undefined)).toBeUndefined();
  });

  it("draws the pictograms of the Île-de-France lines named by the server", () => {
    expect(linePictogram({ pictogram: "A" })).toContain("<svg");
    expect(linePictogram({ pictogram: "V" })).toContain("#9f9825");
    expect(linePictogram({ pictogram: "T3a" })).toContain("<svg");
    expect(linePictogram({ pictogram: "Z" })).toBeNull();
    expect(linePictogram(null)).toBeNull();
  });

  it("makes badges with the pictograms", () => {
    expect(sncfBadge("TGV INOUI 6633", { brand: "TGV INOUI", number: "6633", logo: "inoui" })).toMatch(
      /^<span class="badge sncf-train" title="TGV INOUI 6633"><svg.*<span>6633<\/span><\/span>$/s,
    );
    expect(sncfBadge("OUIGO", { brand: "OUIGO", logo: "ouigo" })).not.toContain("<span>");
    expect(sncfBadge("T4", { pictogram: "T4" })).toMatch(/^<span class="sncf-line tram" title="T4"><svg/);
    expect(sncfBadge("B", { brand: "B", pictogram: "B" })).toMatch(/^<span class="sncf-line " title="B"><svg/);
    expect(sncfBadge("TER 891001", { brand: "TER", number: "891001" })).toBeNull();
    expect(sncfColor({ pictogram: "A" })).toBe("#e3051c");
    expect(sncfColor({ logo: "inoui" })).toBe("#103e7d");
    expect(sncfColor({ brand: "TER" })).toBeNull();
  });

  it("goes to the terminus of a RER train with a mission code, else to the headsign", () => {
    const leg = { to: { name: "Gare de Lyon" }, headsign: "JUJU", terminus: "Juvisy", train: { mission: "JUJU", pictogram: "C" } } as LegDto;
    expect(legDirection(leg)).toEqual({ mission: "JUJU", direction: "Juvisy" });
    expect(legDirection({ ...leg, train: { brand: "TER" } })).toEqual({ mission: null, direction: "JUJU" });
  });
});
