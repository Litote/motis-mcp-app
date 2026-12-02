/**
 * Image attached to a problem report in the chat (a screenshot chosen or pasted by the user): shrunk to a JPEG of at most
 * {@link MAX_IMAGE_BYTES}, as the views do with their capture (ui/src/shared/screenshot.ts). Read as a data URL: the CSP
 * of the chat allows `data:` images, not `blob:` ones.
 */
import { fitJpeg } from "./jpeg";

/** Largest image sent with a report (the server takes up to 500 kB). */
export const MAX_IMAGE_BYTES = 300_000;

/** Width of the image at most, in pixels: a screenshot stays readable. */
const MAX_WIDTH = 1600;

function readDataUrl(file: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => (typeof reader.result === "string" ? resolve(reader.result) : reject(new Error("unreadable file")));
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
    return fitJpeg(canvas, MAX_IMAGE_BYTES);
  } catch {
    return undefined;
  }
}
