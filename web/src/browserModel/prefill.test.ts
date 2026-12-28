import { describe, expect, it } from "vitest";
import { passEnds } from "./prefill";

describe("passEnds", () => {
  it("cuts the prompt in passes of a bounded size, up to its last token", () => {
    expect(passEnds(0, 600, 256)).toEqual([256, 512, 600]);
    expect(passEnds(100, 400, 256)).toEqual([356, 400]);
  });

  it("makes no pass of zero token", () => {
    expect(passEnds(0, 512, 256)).toEqual([256, 512]);
    expect(passEnds(0, 10, 256)).toEqual([10]);
    expect(passEnds(10, 10, 256)).toEqual([]);
  });
});
