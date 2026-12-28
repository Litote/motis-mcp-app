/**
 * The page telling the sites how to embed the views (`/v/embed`): the iframe, the arguments of the views and of the page,
 * the height of the frame, its Content Security Policy and the link preview, with the address of this server. The
 * developer's side (how the pages are served) stays in docs/EMBED.md.
 */
import { Fragment, useEffect, useState, type ReactNode } from "react";
import { DEFAULT_TITLE, loadConfig, privacyPolicy } from "../config";
import { t, useLanguage, type MessageKey } from "../i18n";
import { LanguagePicker } from "../LanguagePicker";
import { ThemeButton } from "../ThemeButton";
import { CopyButton, RESIZE_MESSAGE, pageUrl } from "./Viewer";
import { VIEWS } from "./views";

/**
 * The text of [key], its `{name}` placeholders replaced by the elements of [parts] (code, links…). Each piece is keyed by
 * its text and its occurrence: the same text may come twice between placeholders (` و` in Arabic, `、` in Japanese).
 */
export function rich(key: MessageKey, parts: Record<string, ReactNode>): ReactNode {
  const seen = new Map<string, number>();
  return t(key)
    .split(/(\{\w+\})/)
    .filter((piece) => piece !== "")
    .map((piece) => {
      const name = /^\{(\w+)\}$/.exec(piece)?.[1];
      const occurrence = (seen.get(piece) ?? 0) + 1;
      seen.set(piece, occurrence);
      return <Fragment key={`${piece}#${occurrence}`}>{name && name in parts ? parts[name] : piece}</Fragment>;
    });
}

const code = (text: string) => <code>{text}</code>;

/** Arguments of a view in its row of the table: names of arguments, or notes (an alternative, where it comes from). */
type Argument = string | { or: string } | { note: MessageKey };

/** The views of the table, with their main arguments (all of them: docs/MCP-SERVER.md). */
const ROWS: { view: string; shows: MessageKey; args: Argument[]; more?: boolean }[] = [
  { view: "departures", shows: "embedHelp.view.departures", args: ["stop", { or: "stopId" }, "time", "arriveBy", "count", "modes", "station", "lines", "via"] },
  { view: "journey", shows: "embedHelp.view.journey", args: ["from", { or: "position" }, "to", "time", "arriveBy", "modes", "maxTransfers", "wheelchair", "count"], more: true },
  { view: "area", shows: "embedHelp.view.area", args: ["place", "radiusKm", { or: "minLat, minLon, maxLat, maxLon" }, "modes"] },
  { view: "reach", shows: "embedHelp.view.reach", args: ["place", "maxTravelTimeMinutes", "time", "arriveBy", "maxTransfers", "modes"] },
  { view: "rentals", shows: "embedHelp.view.rentals", args: ["place", "radiusKm", { note: "embedHelp.orBounds" }, "providers", "withVehicles"] },
  { view: "trip", shows: "embedHelp.view.trip", args: ["tripId", { note: "embedHelp.givenByTrip" }] },
  { view: "line", shows: "embedHelp.view.line", args: ["routeIdx", { note: "embedHelp.givenByLine" }] },
];

/** The arguments of a row: `stop (or stopId), time, …`, a note in parentheses after the argument it is about. */
function argumentList(args: Argument[], more: boolean | undefined): ReactNode {
  const items: ReactNode[] = [];
  // the key of an item: the argument, the alternative or the note, each one once in a row
  for (const arg of args) {
    if (typeof arg === "string") {
      if (items.length > 0) items.push(", ");
      items.push(<code key={arg}>{arg}</code>);
    } else if ("or" in arg) {
      items.push(<Fragment key={`or ${arg.or}`}> ({rich("embedHelp.or", { parameter: code(arg.or) })})</Fragment>);
    } else {
      items.push(<Fragment key={arg.note}> ({t(arg.note)})</Fragment>);
    }
  }
  if (more) items.push("…");
  return items;
}

/** A block of code, with its copy button. */
export function CodeBlock({ text }: Readonly<{ text: string }>) {
  return (
    <div className="embed-help-code">
      <pre>
        <code>{text}</code>
      </pre>
      <CopyButton text={text} label={t("embedHelp.copy")} />
    </div>
  );
}

/** The header of a page of help: the name of the site, the views, the theme and the language. */
export function HelpHeader({ site }: Readonly<{ site: string }>) {
  return (
    <header className="viewer-header">
      <a className="viewer-home" href="/">
        <img src="/logo.svg" alt="" width={28} height={28} />
        <span>{site}</span>
      </a>
      <nav className="viewer-nav" aria-label={t("viewer.views")}>
        {Object.entries(VIEWS)
          .filter(([, definition]) => definition.listed)
          .map(([key, definition]) => (
            <a key={key} className="viewer-nav-link" href={pageUrl(key, new URLSearchParams())}>
              {t(definition.title)}
            </a>
          ))}
      </nav>
      <ThemeButton />
      <LanguagePicker />
    </header>
  );
}

export function EmbedHelp() {
  const [site, setSite] = useState(DEFAULT_TITLE);
  const [legalPages, setLegalPages] = useState(false);
  useEffect(() => {
    loadConfig().then(
      (config) => {
        setSite(config.title?.trim() || DEFAULT_TITLE);
        setLegalPages(config.legalPages === true);
      },
      () => {},
    );
  }, []);
  const lang = useLanguage();
  useEffect(() => {
    document.title = `${t("viewer.view.embed")} — ${site}`;
  }, [site, lang]);

  const origin = window.location.origin;
  const stop = "Lyon Part-Dieu";
  const departures = `${origin}/v/departures?stop=${encodeURIComponent(stop)}`;
  const journey = `${origin}/v/journey?from=${encodeURIComponent(stop)}&to=Grenoble`;
  const iframe = [
    "<iframe",
    `  src="${departures}&embed=1&lang=${lang}"`,
    `  title="${t("embedHelp.frameTitle", { stop })}"`,
    '  width="100%" height="600" style="border: 0"',
    '  allowfullscreen loading="lazy"></iframe>',
  ].join("\n");
  const resize = [
    `<iframe id="departures" src="${departures}&embed=1"`,
    `  title="${t("viewer.view.departures")}" width="100%" height="600" style="border: 0" allowfullscreen></iframe>`,
    "<script>",
    '  window.addEventListener("message", (event) => {',
    `    if (event.origin !== "${origin}" || event.data?.type !== "${RESIZE_MESSAGE}") return;`,
    '    const frame = document.getElementById("departures");',
    "    if (event.source === frame.contentWindow) frame.height = String(event.data.height);",
    "  });",
    "</script>",
  ].join("\n");

  return (
    <div className="viewer embed-help">
      <HelpHeader site={site} />
      <main>
        <h1>{t("embedHelp.title", { site })}</h1>
        <p>{t("embedHelp.intro", { site })}</p>
        <p>{t("embedHelp.examples")}</p>
        <CodeBlock text={`${departures}\n${journey}`} />
        <p>{rich("embedHelp.share", { share: <strong>{t("viewer.share")}</strong> })}</p>

        <h2>{t("embedHelp.addTitle")}</h2>
        <CodeBlock text={iframe} />
        <p>{rich("embedHelp.embedParameter", { embed: code("embed=1") })}</p>
        <p>{t("embedHelp.credit", { site })}</p>
        <p>{t("embedHelp.isolated")}</p>

        <h2>{t("embedHelp.viewsTitle")}</h2>
        <div className="embed-help-table">
          <table>
            <thead>
              <tr>
                <th>{t("embedHelp.column.view")}</th>
                <th>{t("embedHelp.column.shows")}</th>
                <th>{t("embedHelp.column.parameters")}</th>
              </tr>
            </thead>
            <tbody>
              {ROWS.map((row) => (
                <tr key={row.view}>
                  <td>{code(row.view)}</td>
                  <td>{t(row.shows)}</td>
                  <td>{argumentList(row.args, row.more)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <p>{t("embedHelp.formatTitle")}</p>
        <ul>
          <li>{rich("embedHelp.formatBoolean", { example: code("true") })}</li>
          <li>{rich("embedHelp.formatList", { example: code("modes=TRAM,BUS") })}</li>
          <li>{rich("embedHelp.formatDate", { example: code("time=2026-12-24T18:00") })}</li>
          <li>{t("embedHelp.formatUnknown")}</li>
        </ul>
        <p>{t("embedHelp.required")}</p>
        <p>{t("embedHelp.pageParameters")}</p>
        <div className="embed-help-table">
          <table>
            <thead>
              <tr>
                <th>{t("embedHelp.column.parameter")}</th>
                <th>{t("embedHelp.column.default")}</th>
                <th>{t("embedHelp.column.role")}</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td>{code("lang")}</td>
                <td>{t("embedHelp.langDefault")}</td>
                <td>{rich("embedHelp.langRole", { examples: <>{code("fr")}, {code("de")}, {code("ja")}…</> })}</td>
              </tr>
              <tr>
                <td>{code("theme")}</td>
                <td>{t("embedHelp.themeDefault")}</td>
                <td>{rich("embedHelp.themeRole", { light: code("light"), dark: code("dark") })}</td>
              </tr>
              <tr>
                <td>{code("embed")}</td>
                <td>—</td>
                <td>{rich("embedHelp.embedRole", { value: code("1") })}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <h2>{t("embedHelp.heightTitle")}</h2>
        <p>{t("embedHelp.height")}</p>
        <p>{rich("embedHelp.heightMessage", { message: code(`{ type: "${RESIZE_MESSAGE}", height }`) })}</p>
        <CodeBlock text={resize} />
        <p>{rich("embedHelp.heightReferrer", { attribute: code('referrerpolicy="no-referrer"') })}</p>

        <h2>{t("embedHelp.cspTitle")}</h2>
        <p>{rich("embedHelp.csp", { directive: code(`frame-src ${origin}`) })}</p>

        <h2>{t("embedHelp.socialTitle")}</h2>
        <p>{t("embedHelp.social")}</p>
        <ul>
          <li>{t("embedHelp.socialImage")}</li>
          <li>{t("embedHelp.socialSite")}</li>
        </ul>
        {legalPages && (
          <p>
            <a href={privacyPolicy("site", lang)}>{t("legal.privacy")}</a>
          </p>
        )}
      </main>
    </div>
  );
}
