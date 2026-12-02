// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { reportImage } from "./reportImage";

const JPEG = "data:image/jpeg;base64,AAAA";

/** Image decoding of the browser, missing in jsdom: a PNG data URL loads as a 3200 × 1000 image, anything else fails. */
class FakeImage {
  onload?: () => void;
  onerror?: () => void;
  naturalWidth = 3200;
  naturalHeight = 1000;
  set src(url: string) {
    queueMicrotask(() => (url.startsWith("data:image/png") ? this.onload?.() : this.onerror?.()));
  }
}

describe("reportImage", () => {
  const context = { fillRect: vi.fn(), drawImage: vi.fn(), fillStyle: "" };
  beforeEach(() => {
    vi.stubGlobal("Image", FakeImage);
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue(context as unknown as CanvasRenderingContext2D);
    vi.spyOn(HTMLCanvasElement.prototype, "toDataURL").mockReturnValue(JPEG);
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("shrinks the image to 1600 px wide, on white, as a JPEG", async () => {
    expect(await reportImage(new File(["png"], "screen.png", { type: "image/png" }))).toBe(JPEG);
    expect(context.fillStyle).toBe("#ffffff");
    expect(context.drawImage).toHaveBeenCalledWith(expect.any(FakeImage), 0, 0, 1600, 500);
  });

  it("refuses a file that is not an image, or that cannot be decoded", async () => {
    expect(await reportImage(new Blob(["text"], { type: "text/plain" }))).toBeUndefined();
    expect(await reportImage(new File(["x"], "broken.jpg", { type: "image/jpeg" }))).toBeUndefined();
  });

  it("gives nothing without a 2D canvas", async () => {
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue(null);
    expect(await reportImage(new File(["png"], "screen.png", { type: "image/png" }))).toBeUndefined();
  });
});
