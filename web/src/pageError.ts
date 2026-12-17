// The unexpected errors of a page, as sent to the server tool report_error: their text, the errors of the browser left
// out, and the errors already sent. Same file in ui/src/shared/pageError.ts: the views and the chat are built apart (excluded
// from the duplication check of Sonar).

/** Bounds of the fields, those of the server tool (core/.../tools/ReportTools.kt). */
const MAX_MESSAGE_LENGTH = 500;
const MAX_STACK_LENGTH = 8000;

/** Errors sent by a page at most: a loop failing sends a few, the server keeps each once an hour anyway. */
export const MAX_SENT = 3;

/** Errors of the browser, not of the page: an error of a script of another origin, the ResizeObserver loop. */
const IGNORED = [/^Script error\.?$/, /ResizeObserver loop/];

/** An error of the page, as sent. */
export interface PageError {
  message: string;
  stack?: string;
}

/**
 * The error of an exception [error], else of a value thrown, else of its [message] only; undefined without text, or for
 * an error of the browser.
 */
export function pageError(error: unknown, message?: string): PageError | undefined {
  const described = describe(error, message);
  return described && !IGNORED.some((re) => re.test(described.message)) ? described : undefined;
}

function describe(error: unknown, message?: string): PageError | undefined {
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

/** The errors sent by the page: each once (its message and its first frame), [MAX_SENT] at most. */
export class SentErrors {
  private readonly keys = new Set<string>();

  /** Whether [error] is to be sent: not sent yet, within the bound. */
  admit(error: PageError): boolean {
    const firstFrame = error.stack?.split("\n").find((line) => line.trim() && line.trim() !== error.message) ?? "";
    const key = `${error.message}\n${firstFrame}`;
    if (this.keys.has(key) || this.keys.size >= MAX_SENT) return false;
    this.keys.add(key);
    return true;
  }

  clear(): void {
    this.keys.clear();
  }
}
