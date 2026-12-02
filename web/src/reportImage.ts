/**
 * Image attached to a problem report in the chat (a screenshot chosen or pasted by the user): shrunk to a JPEG of at most
 * {@link MAX_IMAGE_BYTES}, as the views do with their capture (ui/src/shared/screenshot.ts). Read as a data URL: the CSP
 * of the chat allows `data:` images, not `blob:` ones.
 */

/** Largest image sent with a report (the server takes up to 500 kB). */
export const MAX_IMAGE_BYTES = 300_000;

/** Width of the image at most, in pixels: a screenshot stays readable. */
const MAX_WIDTH = 1600;

const QUALITIES = [0.8, 0.65, 0.5];
const SCALES = [1, 0.75, 0.5];

/** Size in bytes of the content of a base64 data URL. */
export const dataUrlBytes = (url: string): number => Math.floor(((url.length - url.indexOf(",") - 1) * 3) / 4);

/** The [canvas] as a JPEG data URL of at most [maxBytes]: its quality then its size lowered until it fits. */
export function fitJpeg(canvas: HTMLCanvasElement, maxBytes: number = MAX_IMAGE_BYTES): string | undefined {
  for (const scale of SCALES) {
    let source = canvas;
    if (scale < 1) {
      source = document.createElement("canvas");
      source.width = Math.max(1, Math.round(canvas.width * scale));
      source.height = Math.max(1, Math.round(canvas.height * scale));
      source.getContext("2d")?.drawImage(canvas, 0, 0, source.width, source.height);
    }
    for (const quality of QUALITIES) {
      const url = source.toDataURL("image/jpeg", quality);
      if (url.startsWith("data:image/jpeg") && dataUrlBytes(url) <= maxBytes) return url;
    }
  }
  return undefined;
}

function readDataUrl(file: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(reader.error ?? new Error("unreadable file"));
    reader.readAsDataURL(file);
  });
}

function loadImage(url: string): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const image = new Image();
    image.onload = () => resolve(image);
    image.onerror = () => reject(new Error("not an image"));
    image.src = url;
  });
}

/** The image [file] as a JPEG data URL fit for a report (white under its transparent parts), or undefined. */
export async function reportImage(file: Blob): Promise<string | undefined> {
  if (!file.type.startsWith("image/")) return undefined;
  try {
    const image = await loadImage(await readDataUrl(file));
    const scale = Math.min(1, MAX_WIDTH / image.naturalWidth);
    const canvas = document.createElement("canvas");
    canvas.width = Math.max(1, Math.round(image.naturalWidth * scale));
    canvas.height = Math.max(1, Math.round(image.naturalHeight * scale));
    const context = canvas.getContext("2d");
    if (!context) return undefined;
    context.fillStyle = "#ffffff";
    context.fillRect(0, 0, canvas.width, canvas.height);
    context.drawImage(image, 0, 0, canvas.width, canvas.height);
    return fitJpeg(canvas);
  } catch {
    return undefined;
  }
}
