import { describe, expect, it } from "vitest";
import { dataUrlBytes, reportImage } from "./reportImage";

describe("reportImage", () => {
  it("measures the bytes of a data URL", () => {
    expect(dataUrlBytes("data:image/jpeg;base64,AAAAAAAA")).toBe(6);
  });

  it("refuses a file that is not an image", async () => {
    expect(await reportImage(new Blob(["text"], { type: "text/plain" }))).toBeUndefined();
  });
});
