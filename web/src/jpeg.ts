// JPEG of a canvas within a size, for the images of the problem reports. Same file in ui/src/shared/jpeg.ts: the views and
// the chat are built apart (excluded from the duplication check of Sonar).

const QUALITIES = [0.8, 0.65, 0.5];
const SCALES = [1, 0.75, 0.5];

/** Size in bytes of the content of a base64 data URL. */
export const dataUrlBytes = (url: string): number => Math.floor(((url.length - url.indexOf(",") - 1) * 3) / 4);

/** [canvas] drawn at [scale] on a new canvas. */
function scaled(canvas: HTMLCanvasElement, scale: number): HTMLCanvasElement {
  if (scale === 1) return canvas;
  const target = document.createElement("canvas");
  target.width = Math.max(1, Math.round(canvas.width * scale));
  target.height = Math.max(1, Math.round(canvas.height * scale));
  target.getContext("2d")?.drawImage(canvas, 0, 0, target.width, target.height);
  return target;
}

/**
 * The [canvas] as a JPEG data URL of at most [maxBytes]: its quality then its size lowered until it fits, undefined if it
 * never does (or the browser cannot encode a JPEG).
 */
export function fitJpeg(canvas: HTMLCanvasElement, maxBytes: number): string | undefined {
  for (const scale of SCALES) {
    const source = scaled(canvas, scale);
    for (const quality of QUALITIES) {
      const url = source.toDataURL("image/jpeg", quality);
      if (url.startsWith("data:image/jpeg") && dataUrlBytes(url) <= maxBytes) return url;
    }
  }
  return undefined;
}
