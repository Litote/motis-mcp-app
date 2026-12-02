// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import { dataUrlBytes, fitJpeg } from "./jpeg";

/** A data URL of [bytes] bytes of the [type]. */
const dataUrl = (bytes: number, type = "image/jpeg") => `data:${type};base64,${"A".repeat(Math.ceil((bytes * 4) / 3))}`;

/** A canvas encoding a JPEG of the size given by [size] for each quality. */
const canvas = (size: (quality: number) => number, type = "image/jpeg") =>
  ({ width: 1000, height: 800, toDataURL: vi.fn((_: string, quality: number) => dataUrl(size(quality), type)) }) as unknown as HTMLCanvasElement;

describe("jpeg", () => {
  afterEach(() => vi.restoreAllMocks());

  it("measures the bytes of a data URL", () => {
    expect(dataUrlBytes("data:image/jpeg;base64,AAAAAAAA")).toBe(6);
  });

  it("lowers the quality until the image fits", () => {
    const source = canvas((quality) => (quality > 0.7 ? 400_000 : 250_000));
    expect(dataUrlBytes(fitJpeg(source, 300_000)!)).toBeLessThanOrEqual(300_000);
    expect(source.toDataURL).toHaveBeenLastCalledWith("image/jpeg", 0.65);
  });

  it("then lowers the size, drawing the image on a smaller canvas", () => {
    const drawImage = vi.fn();
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue({ drawImage } as unknown as CanvasRenderingContext2D);
    vi.spyOn(HTMLCanvasElement.prototype, "toDataURL").mockReturnValue(dataUrl(100_000));

    expect(fitJpeg(canvas(() => 400_000), 300_000)).toBe(dataUrl(100_000));
    expect(drawImage).toHaveBeenCalledWith(expect.anything(), 0, 0, 750, 600);
  });

  it("gives nothing when the image never fits, or the browser cannot encode a JPEG", () => {
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue(null);
    vi.spyOn(HTMLCanvasElement.prototype, "toDataURL").mockReturnValue(dataUrl(400_000));
    expect(fitJpeg(canvas(() => 400_000), 300_000)).toBeUndefined();
    vi.spyOn(HTMLCanvasElement.prototype, "toDataURL").mockReturnValue(dataUrl(1000, "image/png"));
    expect(fitJpeg(canvas(() => 1000, "image/png"), 300_000)).toBeUndefined();
  });
});
