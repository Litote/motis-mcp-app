// Capture of a view for a problem report: its DOM drawn into an image (modern-screenshot), the maps included. A view
// cannot take a real screenshot: it runs in a sandboxed frame of the host, without the screen capture API.
import { domToCanvas } from "modern-screenshot";

/** Largest image sent with a report (the server takes up to 500 kB): a few seconds of upload on a slow connection. */
export const MAX_SCREENSHOT_BYTES = 300_000;

/** Width of the image at most, in pixels: enough to read a departure board or a map. */
const MAX_WIDTH = 1280;

const QUALITIES = [0.8, 0.65, 0.5];
const SCALES = [1, 0.75, 0.5];

/** Size in bytes of the content of a base64 data URL. */
export const dataUrlBytes = (url: string): number => Math.floor(((url.length - url.indexOf(",") - 1) * 3) / 4);

/**
 * The [canvas] as a JPEG data URL of at most [maxBytes]: its quality then its size lowered until it fits, undefined if it
 * never does.
 */
export function fitJpeg(canvas: HTMLCanvasElement, maxBytes: number = MAX_SCREENSHOT_BYTES): string | undefined {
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

/** Height of the children of [node] left out of its image, each with the gap that follows it. */
function excludedHeight(node: HTMLElement, excluded: (node: Node) => boolean): number {
  const gap = Number.parseFloat(getComputedStyle(node).rowGap) || 0;
  return [...node.children]
    .filter((child) => excluded(child) && child.getBoundingClientRect().height > 0)
    .reduce((sum, child) => sum + child.getBoundingClientRect().height + gap, 0);
}

/**
 * Image of [node] without the nodes [excluded] (e.g. the report panel), as a JPEG data URL, or undefined when it cannot
 * be drawn. The images that cannot be loaded (map tiles without CORS…) are left blank.
 */
export async function captureNode(node: HTMLElement, excluded: (node: Node) => boolean): Promise<string | undefined> {
  const { width, height } = node.getBoundingClientRect();
  if (!width) return undefined;
  const canvas = await domToCanvas(node, {
    // without the height of the children left out (and the gap of the flex layout after each)
    height: height - excludedHeight(node, excluded),
    scale: Math.min(globalThis.devicePixelRatio || 1, MAX_WIDTH / width),
    backgroundColor: getComputedStyle(document.body).backgroundColor || "#ffffff",
    filter: (n) => !excluded(n),
    // the fonts of the host: often on its own origin, which the view cannot fetch
    font: false,
    timeout: 10_000,
  });
  return fitJpeg(canvas);
}
