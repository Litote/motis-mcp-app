// The unexpected errors of the scripts of the web chat and of its pages /v (exceptions not caught, promises rejected
// without handler, errors of React rendering), sent without the user to the server tool report_error (reserved to the
// views and the chat): once each, at most MAX_SENT a page, without what the user wrote nor the arguments of the tools.
// The errors of the views shown in the chat are sent by the views themselves (ui/src/shared/errors.ts).
import { language } from "./i18n";
import { callTool, connectMcp } from "./mcp";
import { pageError, SentErrors } from "./pageError";

export const ERROR_TOOL = "report_error";

/** Sends the error report [args]: by default to the MCP server of the chat. */
export type ErrorSender = (args: Record<string, unknown>) => Promise<unknown>;

const sendToServer: ErrorSender = async (args) => callTool(await connectMcp(), ERROR_TOOL, args);

let sender: ErrorSender = sendToServer;
let source = "web";
let sending = false;
const sent = new SentErrors();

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
  const described = pageError(error, message);
  if (!described || !sent.admit(described)) return;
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

/** For the tests: the state of a new page. */
export function resetErrors(): void {
  sender = sendToServer;
  source = "web";
  sending = false;
  sent.clear();
}
