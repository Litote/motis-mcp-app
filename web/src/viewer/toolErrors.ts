/** The errors of the tools of a view, in the language of the page: those a user can meet with the form or an old link. */
import { locale, t } from "../i18n";

/** `2026-11-22 00:00` of a MOTIS message as a day, the last one ([exclusive]) being the day before. */
function dayOf(text: string, exclusive = false): string {
  const time = Date.parse(`${text.replace(" ", "T")}:00Z`) - (exclusive ? 60_000 : 0);
  return new Date(time).toLocaleDateString(locale(), { timeZone: "UTC", day: "numeric", month: "long", year: "numeric" });
}

/**
 * The message of the error [text] of a tool (written in English, for a model), in the language of the page; the text
 * itself for the errors not known.
 */
export function toolErrorMessage(text: string): string {
  const notFound = /No place found for "([^"]*)"/.exec(text);
  if (notFound) return t("viewer.error.placeNotFound", { place: notFound[1] });
  const window = /outside of loaded timetable window \[(\d{4}-\d\d-\d\d \d\d:\d\d), (\d{4}-\d\d-\d\d \d\d:\d\d)/.exec(text);
  if (window) return t("viewer.error.outsideTimetable", { from: dayOf(window[1]), to: dayOf(window[2], true) });
  if (/unknown feed id/i.test(text)) return t("viewer.error.noStop");
  // not a period too long ("'until' must be at most 24 h after 'time'"), whose dates are valid
  if (/Invalid argument: '(time|until)' must be an ISO-8601/.test(text)) return t("viewer.error.time");
  // the request did not reach the server, or its gateway gave up: not an answer of the tool
  if (/^Tool call failed: (.*(fetch|network|load failed)|Error POSTing to endpoint|Internal error)/i.test(text)) return t("viewer.error.unreachable");
  return text;
}
