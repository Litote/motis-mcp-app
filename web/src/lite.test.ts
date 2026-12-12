import { describe, expect, it } from "vitest";
import { BROWSER_PROFILE, cutText, liteResult } from "./lite";

describe("liteResult", () => {
  const options = { ...BROWSER_PROFILE, resultChars: 300 };

  it("keeps a short result", () => {
    expect(liteResult("From A to B: 1 itinerary(ies).", options)).toBe("From A to B: 1 itinerary(ies).");
  });

  it("keeps the summary, the items and the fastest before the alerts and the details", () => {
    const items = Array.from({ length: 4 }, (_, i) => [`${i + 1}. A → B: 0${i}:10 → 0${i}:50, 40 min, 0 transfer(s)`, `  0${i}:10 A — RAIL TER → B — 0${i}:50 B`]);
    const text = ["From A to B: 4 itinerary(ies).", ...items.flat(), "Fastest: 3 (40 min).", "Service alerts:", `[1] Works: ${"x".repeat(300)}`].join("\n");

    const cut = liteResult(text, options);

    expect(cut).toContain("From A to B: 4 itinerary(ies).");
    expect(cut).toContain("4. A → B: 03:10 → 03:50");
    expect(cut).toContain("Fastest: 3 (40 min).");
    expect(cut).not.toContain("[1] Works");
    expect(cut.length).toBeLessThanOrEqual(300 + 40);
    expect(cut).toMatch(/\[… \d+ lines left out\]$/);
  });
});

describe("cutText", () => {
  it("does not cut a character in two", () => {
    expect(cutText("ab🚆cd", 3)).toBe("ab");
    expect(cutText("ab🚆cd", 4)).toBe("ab🚆");
    expect(cutText("abc", 5)).toBe("abc");
  });

  it("keeps whole the characters of the long lines of a result", () => {
    const text = ["Summary", ..."x".repeat(40).split("").map(() => "a".repeat(199) + "🚆 end")].join("\n");
    const lite = liteResult(text, BROWSER_PROFILE);
    expect(JSON.parse(JSON.stringify(lite))).toBe(lite);
    expect(/[\uD800-\uDBFF](?![\uDC00-\uDFFF])/.test(lite)).toBe(false);
  });
});
