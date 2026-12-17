// The unexpected errors of the scripts of the web chat and of its pages /v (exceptions not caught, promises rejected
// without handler, errors of React rendering), sent without the user to the server tool report_error (reserved to the
// views and the chat): once each, at most MAX_SENT a page, without what the user wrote nor the arguments of the tools.
// The errors of the views shown in the chat are sent by the views themselves (ui/src/shared/errors.ts).
import { language } from "./i18n";
import { callTool, connectMcp } from "./mcp";

export const ERROR_TOOL = "report_error";

/** Bounds of the fields, those of the server tool (core/.../tools/ReportTools.kt). */
const MAX_MESSAGE_LENGTH = 500;
const MAX_STACK_LENGTH = 8000;

/** Errors sent by a page at most: a loop failing sends a few, the server keeps each once an hour anyway. */
export const MAX_SENT = 3;

/** Errors of the browser, not of the chat: an error of a script of another origin, the ResizeObserver loop. */
const IGNORED = [/^Script error\.?$/, /ResizeObserver loop/];

/** Sends the error report [args]: by default to the MCP server of the chat. */
export type ErrorSender = (args: Record<string, unknown>) => Promise<unknown>;

const sendToServer: ErrorSender = async (args) => callTool(await connectMcp(), ERROR_TOOL, args);

let sender: ErrorSender = sendToServer;
let source = "web";
let sending = false;
const sent = new Set<string>();

/**
 * Sends the unexpected errors of [target] from [pageSource] (`web` for the chat, `viewer` for the pages /v), with
 * [send] (the MCP server of the chat by default).
 */
export function trackErrors(pageSource: string = "web", target: Window = window, send: ErrorSender = sendToServer): void {
  source = pageSource;
  sender = send;
  target.addEventListener("error", (event) => reportError(event.error, event.message));
  target.addEventListener("unhandledrejection", (event) => reportError(event.reason));
}

/** Reports an error, of an exception [error] or of its [message] only. */
export function reportError(error: unknown, message?: string): void {
  // an error of the sending itself is not sent again
  if (sending) return;
  const described = describe(error, message);
  if (!described || IGNORED.some((re) => re.test(described.message))) return;
  const firstFrame = described.stack?.split("\n").find((line) => line.trim() && line.trim() !== described.message) ?? "";
  const key = `${described.message}\n${firstFrame}`;
  if (sent.has(key) || sent.size >= MAX_SENT) return;
  sent.add(key);
  sending = true;
  try {
    sender({
      source,
      message: described.message,
      stack: described.stack,
      context: [
        typeof location === "undefined" ? undefined : `page: ${location.pathname}`,
        `language: ${language()}`,
        typeof navigator === "undefined" ? undefined : `browser: ${navigator.userAgent}`,
      ]
        .filter(Boolean)
        .join("\n"),
      language: language(),
    }).catch(() => {
      // not sent (server unreachable, limit): the error stays in the console of the browser
    });
  } catch {
    // never an error of its own: the error stays in the console of the browser
  } finally {
    sending = false;
  }
}

/**
 * An error of the rendering (options `onCaughtError` and `onUncaughtError` of `createRoot`, the former for the errors
 * caught by CrashBoundary): logged as React does without the options, and reported.
 */
export function reportRenderError(error: unknown): void {
  console.error(error);
  reportError(error);
}

function describe(error: unknown, message?: string): { message: string; stack?: string } | undefined {
  if (error instanceof Error) {
    return { message: `${error.name}: ${error.message}`.slice(0, MAX_MESSAGE_LENGTH), stack: error.stack?.slice(0, MAX_STACK_LENGTH) };
  }
  const text = textOf(error, message);
  return text ? { message: text.slice(0, MAX_MESSAGE_LENGTH) } : undefined;
}

/** The text of a value thrown that is not an Error: a string, else its JSON (an object, a number), else [message]. */
function textOf(value: unknown, message?: string): string | undefined {
  if (value === undefined || value === null) return message;
  if (typeof value === "string") return value;
  try {
    return JSON.stringify(value) ?? message;
  } catch {
    // a cycle: its type at least
    return Object.prototype.toString.call(value);
  }
}

/** For the tests: the state of a new page. */
export function resetErrors(): void {
  sender = sendToServer;
  source = "web";
  sending = false;
  sent.clear();
}
