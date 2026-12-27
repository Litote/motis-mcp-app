import { describe, expect, it } from "vitest";
import { askedMoment, boardTime, day, distance, legColors, lineColor, shade, time } from "./format";
import { setLocale } from "./i18n";
import { SNCF_BOARD_BLUE } from "./sncf";

describe("colors of the lines", () => {
  it("colors a line like its badge", () => {
    // logo of the brand on the blue of the SNCF boards, not the red of the high-speed trains
    expect(lineColor("HIGHSPEED_RAIL", null, { brand: "TGV INOUI", logo: "inoui" })).toBe(SNCF_BOARD_BLUE);
    // pictogram of an Île-de-France line
    expect(lineColor("SUBURBAN", null, { pictogram: "B" })).toBe("#5291ce");
    // color of the route, else of the mode
    expect(lineColor("HIGHSPEED_RAIL", "#ec0016", { brand: "ICE" })).toBe("#ec0016");
    expect(lineColor("HIGHSPEED_RAIL", null, { brand: "ICE" })).toBe("#c92a2a");
  });

  it("shades a color towards white or black", () => {
    expect(shade("#000000", 0.5)).toBe("#808080");
    expect(shade("#fff", -0.5)).toBe("#808080");
    expect(shade("not a color", 0.5)).toBe("not a color");
  });

  it("shades a vehicle of the same color as the previous one", () => {
    const ice = { mode: "HIGHSPEED_RAIL", routeColor: "#ec0016", tripId: "t" };
    const walk = { mode: "WALK" };
    const [first, , second, third, , ter] = legColors([
      ice,
      walk,
      ice,
      ice,
      { mode: "HIGHSPEED_RAIL", tripId: "t", train: { brand: "TGV INOUI", logo: "inoui" } },
      { mode: "REGIONAL_RAIL", routeColor: "#ec0016", tripId: "t" },
    ]);
    expect(first).toBe("#ec0016");
    expect(second).not.toBe("#ec0016");
    expect(third).toBe("#ec0016");
    // after a train of another color
    expect(ter).toBe("#ec0016");
  });
});

describe("times", () => {
  it("gives the day and the time asked, at the place", () => {
    expect(askedMoment("2026-12-26T08:28", "Asia/Tokyo")).toBe("Sat, Dec 26 · 08:28 AM");
    expect(askedMoment("2026-12-26T23:30:00Z", "Europe/Paris")).toBe("Sun, Dec 27 · 12:30 AM");
    expect(askedMoment(undefined, "Europe/Paris")).toBeUndefined();
    expect(askedMoment("2026-12-26")).toBeUndefined();
    expect(askedMoment("2026-99-99T08:28")).toBeUndefined();
  });

  it("shows the boards in the style of an operator with the 24-hour clock, whatever the language", () => {
    setLocale("en-US");
    try {
      expect(time("2026-11-27T13:05:00Z", "UTC")).toBe("01:05 PM");
      expect(boardTime("2026-11-27T13:05:00Z", "UTC")).toBe("13:05");
      expect(boardTime("2026-11-27T00:05:00Z", "UTC")).toBe("00:05");
      expect(boardTime(null)).toBe("--:--");
    } finally {
      setLocale(undefined);
    }
  });
});

describe("locale of the host", () => {
  it("formats the dates of a host giving its locale in the POSIX form (en_US) instead of failing", () => {
    setLocale("en_US");
    try {
      expect(day("2026-12-13T09:04:00Z", "Europe/Warsaw")).toBe("Sun, Dec 13");
      expect(time("2026-12-13T09:04:00Z", "Europe/Warsaw")).toBe("10:04 AM");
      expect(distance(1500)).toBe("1.5 km");
    } finally {
      setLocale(undefined);
    }
  });
});
