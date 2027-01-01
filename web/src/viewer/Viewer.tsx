/**
 * Page of a view without an assistant (`/v/<view>?<arguments>`): a form of the arguments of its tool, the view of its
 * result, and what to share it (its link, its images, the code to embed it). With `embed=1`, the view only, for an
 * iframe of another site: its height is sent to the parent page (`errance:resize`). Opened by a URL with a search, the page
 * shows the view only too, its result at once: a button of the view shows the form (see [opensWithForm]).
 */
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type SubmitEvent } from "react";
import type { CallToolResult } from "@modelcontextprotocol/client";
import { DEFAULT_TITLE, loadConfig } from "../config";
import { language, resolveLanguage, t, useLanguage } from "../i18n";
import { LanguagePicker } from "../LanguagePicker";
import { McpAppView, type McpAppViewProps } from "../McpAppView";
import { callTool, connectMcp, resultText, type McpServer } from "../mcp";
import { ThemeButton } from "../ThemeButton";
import { useTheme } from "../theme";
import { DateTimeInput } from "./DateTimeInput";
import { PlaceInput } from "./PlaceInput";
import { toolErrorMessage } from "./toolErrors";
import { VIEWS, carriedArguments, complete, expectsCall, imageUrl, localDateTime, opensWithForm, pageTitle, permalink, placeName, query, replacedField, resultTimeZone, shareableArguments, subject, viewArguments, viewName, viewOfTool, withQuery, withoutViewArguments, type Field, type FieldType, type ViewDefinition } from "./views";

/** Parameter of the URL of a page opened without its form nor its options (`form=0`), or with them (`form=1`): see [opensWithForm]. */
export const FORM_PARAMETER = "form";

/** Message sent to the parent page of an embedded view when its height changes. */
export const RESIZE_MESSAGE = "errance:resize";

/** The page telling how to embed the views in a site (`/v/embed`, EmbedHelp.tsx). */
export const EMBED_HELP = "embed";
/** The page telling how to ask the Mastodon bot (BotHelp.tsx). */
export const BOT_HELP = "bot";

/** The page of the installation of the bot on one's own account (BotInstall.tsx): not a view. */
export const BOT_INSTALL = "bot-install";

/** The sources of the data of Transitous, to be linked by the sites using it (https://transitous.org/api/). */
export const TRANSITOUS_SOURCES = "https://transitous.org/sources/";

/** The source of the data of an embedded view: its name, and the page of its sources when there is one. */
export interface DataSource {
  name: string;
  url?: string;
}

/**
 * The source of the data of the MOTIS server at [baseUrl] (server_info): Transitous and its sources, else the host of
 * the server, as the footer of the images (SharedImages.sourceOf).
 */
export function dataSource(baseUrl: unknown): DataSource | null {
  if (typeof baseUrl !== "string") return null;
  const host = /^https?:\/\/([^/:]+)/.exec(baseUrl)?.[1]?.toLowerCase();
  if (!host) return null;
  return host === "transitous.org" || host.endsWith(".transitous.org") ? { name: "Transitous", url: TRANSITOUS_SOURCES } : { name: host };
}

/** The source of the data of [mcp], asked to its server_info tool; null without it. */
function useDataSource(mcp: McpServer | null, wanted: boolean): DataSource | null {
  const [source, setSource] = useState<DataSource | null>(null);
  useEffect(() => {
    if (!wanted || !mcp?.tools.has("server_info")) return;
    let active = true;
    void callTool(mcp, "server_info", {}).then((result) => {
      if (!active || result.isError) return;
      let info = result.structuredContent as { baseUrl?: unknown } | undefined;
      try {
        info ??= JSON.parse(resultText(result)) as { baseUrl?: unknown };
      } catch {
        return;
      }
      setSource(dataSource(info?.baseUrl));
    });
    return () => {
      active = false;
    };
  }, [mcp, wanted]);
  return source;
}

/** URL of the page of [view] with [params]: `/v/<view>`, or viewer.html?view= on the dev server. */
export function pageUrl(view: string, params: URLSearchParams): string {
  if (window.location.pathname.startsWith("/v/")) return withQuery(`/v/${view}`, params);
  const dev = new URLSearchParams(params);
  dev.set("view", view);
  return `${window.location.pathname}?${dev}`;
}

/** A call of the tool of a view, its result awaited: its view is loaded meanwhile. */
interface PendingCall {
  id: string;
  /** The view of the call: a call of another view (before the back button of the browser) is not shown. */
  view: string;
  args: Record<string, unknown>;
  /** The query of the URL the call was made from. */
  params: string;
}

interface Call extends PendingCall {
  result: CallToolResult;
}

/** The [call] when it is one of [view], null for the one of another view. */
const ofView = <C extends PendingCall>(call: C | null, view: string): C | null => (call?.view === view ? call : null);

/** What the view of a call shows now, told by the view (another destination, a line opened…): the page shares it. */
interface Shown {
  callId: string;
  view: string;
  args: Record<string, unknown>;
}

/** Text of the argument [name] of [args] in a URL; undefined when not in it. */
const argumentText = (args: Record<string, unknown>, name: string): string | undefined => query({ [name]: args[name] }).get(name) ?? undefined;

/**
 * Arguments resolved by the view that a change of the user needs: the modes or lines of a tab are those of the whole
 * station (station=true), not of the stop found for its name.
 */
const NEEDED_WITH: Record<string, string[]> = { modes: ["station"], lines: ["station"] };

/**
 * The arguments [args] of the page with the changes of the user in its view: the arguments of [now] different from those
 * of [initial], the call of the page as the view first showed it (with what it resolved: a stop id, the modes of a
 * station…, left out of the URL). The position of the user is not taken from the view (the bounds of a map moved, a place
 * given as coordinates…): the page keeps its own value.
 */
export function withChanges(args: Record<string, unknown>, initialArgs: Record<string, unknown>, nowArgs: Record<string, unknown>): Record<string, unknown> {
  const changed = { ...args };
  const initial = shareableArguments(initialArgs);
  const now = shareableArguments(nowArgs);
  for (const name of new Set([...Object.keys(initial), ...Object.keys(now)])) {
    // a value of the view left out of the URL (a place given as coordinates): the page keeps its own
    if (nowArgs[name] !== undefined && !(name in now)) continue;
    if (argumentText(initial, name) === argumentText(now, name)) continue;
    if (argumentText(now, name) === undefined) delete changed[name];
    else setWithNeeded(changed, now, name);
  }
  return changed;
}

/** Sets the argument [name] of [now] in [changed], with the arguments resolved by the view that it needs ([NEEDED_WITH]). */
function setWithNeeded(changed: Record<string, unknown>, now: Record<string, unknown>, name: string): void {
  changed[name] = now[name];
  for (const needed of NEEDED_WITH[name] ?? []) if (argumentText(now, needed) !== undefined) changed[needed] = now[needed];
}

/** True when [a] and [b] have the same URL, in any order (an argument undefined or false by default is not in it). */
function sameArguments(a: Record<string, unknown>, b: Record<string, unknown>): boolean {
  const text = (args: Record<string, unknown>) => [...query(args)].map(([name, value]) => `${name}=${value}`).sort((x, y) => x.localeCompare(y)).join("&");
  return text(a) === text(b);
}

/** The candidates of a place given in [argument] ([input]), when the server found several (`_meta.ambiguous`). */
interface Ambiguity {
  input: string;
  argument: string;
  // place: the candidate at its position (Lyon@45.76,4.83), given instead of its text, which is not always found again
  candidates: { name: string; area?: string; text: string; place?: string }[];
}

/** The candidates of the error [result] of an ambiguous place; null for another result. */
export function ambiguity(result: CallToolResult): Ambiguity | null {
  const value = (result._meta as { ambiguous?: Ambiguity } | undefined)?.ambiguous;
  return result.isError && value && Array.isArray(value.candidates) && value.candidates.length > 0 ? value : null;
}

/** The server of the data unavailable (overloaded, rate limited, unreachable), when the server says so (`_meta.unavailable`). */
interface Unavailability {
  // Transitous, or MOTIS for another server
  server: string;
  // the time the server asked to wait, when known
  retryAfterSeconds?: number;
}

/** The server unavailable of the error [result]; null for another result. */
export function unavailability(result: CallToolResult): Unavailability | null {
  const value = (result._meta as { unavailable?: Unavailability } | undefined)?.unavailable;
  return result.isError && value && typeof value.server === "string" ? value : null;
}

/** Wait before calling again a server unavailable that did not say for how long, in seconds. */
export const DEFAULT_RETRY_SECONDS = 10;

/** Calls made again by themselves after an unavailable server, for the same URL: then only by the button. */
export const AUTOMATIC_RETRIES = 2;

/**
 * The server of the data unavailable, in the language of the page: called again by itself after the time it asked to
 * wait ([automatic]), else by its button.
 */
function UnavailableServer({ value, automatic, onRetry }: Readonly<{ value: Unavailability; automatic: boolean; onRetry(): void }>) {
  const wait = Math.max(1, Math.ceil(value.retryAfterSeconds ?? DEFAULT_RETRY_SECONDS));
  const [left, setLeft] = useState(wait);
  useEffect(() => {
    if (!automatic) return;
    const deadline = Date.now() + wait * 1000;
    const countdown = setInterval(() => setLeft(Math.max(0, Math.ceil((deadline - Date.now()) / 1000))), 1000);
    const timer = setTimeout(onRetry, wait * 1000);
    return () => {
      clearInterval(countdown);
      clearTimeout(timer);
    };
  }, [automatic, wait, onRetry]);
  return (
    <div className="tool-error viewer-unavailable" role="alert">
      <p>{t("viewer.overloaded", { server: value.server })}</p>
      {automatic && left > 0 && <p>{t("viewer.retryIn", { seconds: left })}</p>}
      <button type="button" onClick={onRetry}>
        {t("viewer.retry")}
      </button>
    </div>
  );
}

/** The error of an ambiguous place, in the language of the page: its candidates to choose from. */
function AmbiguousPlace({ value, onChoose }: Readonly<{ value: Ambiguity; onChoose(argument: string, text: string, place: string): void }>) {
  return (
    <div className="tool-error viewer-ambiguous" role="alert">
      <p>{t("viewer.ambiguous", { place: value.input })}</p>
      <ul>
        {value.candidates.map((candidate) => (
          <li key={candidate.text}>
            <button type="button" onClick={() => onChoose(value.argument, candidate.text, candidate.place ?? candidate.text)}>
              {candidate.text}
            </button>
          </li>
        ))}
      </ul>
      <p>{t("viewer.ambiguousHint", { example: value.candidates[0].text })}</p>
    </div>
  );
}

/** Type of the input of a field (the other types have their own input). */
const INPUT_TYPES: Record<Exclude<FieldType, "checkbox" | "place" | "datetime">, string> = { number: "number" };

function FieldInput({
  field,
  value,
  onChange,
  mcp,
  replaced,
  near,
  tz,
}: Readonly<{ field: Field; value: string; onChange(value: string, place?: string): void; mcp: McpServer | null; replaced: boolean; near?: string; tz?: string }>) {
  const id = `field-${field.name}`;
  if (field.type === "checkbox") {
    return (
      <label className="viewer-check">
        <input type="checkbox" checked={value === "true"} onChange={(event) => onChange(event.target.checked ? "true" : "")} />
        {t(field.label)}
      </label>
    );
  }
  const required = Boolean(field.required) && !replaced;
  if (field.type === "place") {
    // the suggestions out of the label: their text is not the name of the field
    return (
      <div className="viewer-field">
        <label htmlFor={id}>{t(field.label)}</label>
        <PlaceInput id={id} name={field.name} required={required} value={value} onChange={onChange} mcp={mcp} types={field.placeTypes} near={near} />
      </div>
    );
  }
  if (field.type === "datetime") {
    return <DateTimeInput id={id} name={field.name} label={t(field.label)} required={required} value={value} onChange={onChange} tz={tz} />;
  }
  return (
    <label className="viewer-field" htmlFor={id}>
      <span>{t(field.label)}</span>
      <input
        id={id}
        name={field.name}
        type={INPUT_TYPES[field.type]}
        required={required}
        min={field.min}
        max={field.max}
        step={field.step}
        value={value}
        onChange={(event) => onChange(event.target.value)}
      />
    </label>
  );
}

/** A place chosen in a field (a suggestion, a candidate of an ambiguous place): its [text] shown, its [place] given to the tool. */
interface ChosenPlace {
  text: string;
  place: string;
}

/** Position (`lat,lon`) of a [place] given at its position (`Lyon@45.76,4.83`); undefined for a name. */
function positionOf(place: string | null | undefined): string | undefined {
  return /@\s*(-?\d{1,2}(?:\.\d+)?)\s*,\s*(-?\d{1,3}(?:\.\d+)?)\s*$/.exec(place ?? "")?.slice(1, 3).join(",");
}

/**
 * For the field of the destination of a journey, the position of its origin: the one of the place [chosen] for it while its
 * text is still the one typed, else the one of the URL. Undefined for the other fields, and the other views.
 */
function originPosition(view: string, field: Field, typed: string | undefined, chosen: ChosenPlace | undefined, params: URLSearchParams): string | undefined {
  if (view !== "journey" || field.name !== "to") return undefined;
  return positionOf(chosen && chosen.text === typed ? chosen.place : params.get("from"));
}

/** Text of a place field for the argument [value]: the text of the place chosen for it, else its name (without its position). */
function placeText(value: string, chosen: ChosenPlace | undefined): string {
  return chosen?.place === value ? chosen.text : placeName(value);
}

/**
 * Values of the form from the arguments of the URL, the places [chosen] in the fields shown by their text, a time with its
 * offset in the time zone [tz] of the place once known.
 */
function formValues(view: ViewDefinition, params: URLSearchParams, chosen: Record<string, ChosenPlace> = {}, tz?: string): Record<string, string> {
  return Object.fromEntries(
    view.fields.map((field) => {
      const value = params.get(field.name) ?? "";
      if (field.type === "datetime") return [field.name, localDateTime(value, tz)];
      return [field.name, field.type === "place" ? placeText(value, chosen[field.name]) : value];
    }),
  );
}

/**
 * The arguments of the URL [params] with the [values] of the form of [view]. Those that are still the ones [shown] keep the
 * value of the URL: a date-time with its offset, shown in local time, a place at its position.
 */
function submittedParams(
  view: ViewDefinition,
  params: URLSearchParams,
  values: Record<string, string>,
  shown: Record<string, string>,
  chosen: Record<string, ChosenPlace>,
): URLSearchParams {
  const next = new URLSearchParams(params);
  for (const field of view.fields) {
    const value = values[field.name]?.trim();
    if (!value) {
      next.delete(field.name);
      continue;
    }
    if (value === shown[field.name] && params.get(field.name)) continue;
    // a place chosen, by its position: its text, searched again, is not always found (Lyon, Auvergne-Rhône-Alpes)
    const place = chosen[field.name];
    next.set(field.name, place?.text === value ? place.place : value);
    // the field replaces its alternatives (the stop id, the bounds of an area…), used before it by the tool, and a place
    // what was chosen among the results of the previous one
    const replaced = [...(field.alternatives?.flat() ?? []), ...(field.type === "place" ? (view.placeArguments ?? []) : [])];
    replaced.forEach((name) => next.delete(name));
  }
  return next;
}

export function CopyButton({ text, label }: Readonly<{ text: string; label: string }>) {
  const [copied, setCopied] = useState(false);
  return (
    <button
      type="button"
      onClick={() =>
        void navigator.clipboard?.writeText(text).then(() => {
          setCopied(true);
          setTimeout(() => setCopied(false), 2000);
        })
      }
    >
      {copied ? t("viewer.copied") : label}
    </button>
  );
}

/** The share panel of a page, open when asked by its URL (`share=1`: the share button of a view). */
function SharePanel({ name, view, args, initiallyOpen }: Readonly<{ name: string; view: ViewDefinition; args: Record<string, unknown>; initiallyOpen: boolean }>) {
  const origin = window.location.origin;
  const lang = language();
  // the images in the theme the page is shown in
  const theme = useTheme();
  const link = permalink(origin, name, args, lang);
  const embedUrl = `${link}${link.includes("?") ? "&" : "?"}embed=1`;
  const iframe = `<iframe src="${embedUrl}" title="${t(pageTitle(name, query(args)))}" width="100%" height="600" style="border:0" allowfullscreen></iframe>`;
  const [altText, setAltText] = useState<string | null>(null);
  // the text of the image calls the tool again: only once the panel is opened
  const [open, setOpen] = useState(initiallyOpen);
  const panel = useRef<HTMLDetailsElement>(null);
  useEffect(() => {
    if (initiallyOpen) panel.current?.scrollIntoView?.({ block: "nearest" });
  }, [initiallyOpen]);
  // the text of the image of this page: asked again only when its URL changes, not for each change of the view
  const textUrl = view.image ? imageUrl(origin, name, args, "full", lang, "txt") : null;
  useEffect(() => {
    setAltText(null);
    if (!textUrl || !open) return;
    let active = true;
    // at its own origin
    const url = new URL(textUrl);
    if (url.origin !== window.location.origin) return;
    fetch(url)
      .then((response) => (response.ok ? response.text() : null))
      .then((text) => active && setAltText(text))
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, [textUrl, open]);
  return (
    <details ref={panel} className="viewer-share" open={open} onToggle={(event) => setOpen(event.currentTarget.open)}>
      <summary>{t("viewer.share")}</summary>
      <div className="viewer-share-row">
        <input readOnly value={link} aria-label={t("viewer.link")} onFocus={(event) => event.target.select()} />
        <CopyButton text={link} label={t("viewer.copyLink")} />
      </div>
      {view.image && (
        <>
          <p className="viewer-share-images">
            <a href={imageUrl(origin, name, args, "card", lang, "png", theme)} target="_blank" rel="noreferrer">
              {t("viewer.imageCard")}
            </a>
            {" · "}
            <a href={imageUrl(origin, name, args, "full", lang, "png", theme)} target="_blank" rel="noreferrer">
              {t("viewer.imageFull")}
            </a>
          </p>
          {altText && (
            <div className="viewer-share-row">
              <textarea readOnly rows={4} value={altText} aria-label={t("viewer.altText")} />
              <CopyButton text={altText} label={t("viewer.copyAltText")} />
            </div>
          )}
        </>
      )}
      <div className="viewer-share-row">
        <textarea readOnly rows={3} value={iframe} aria-label={t("viewer.embed")} />
        <CopyButton text={iframe} label={t("viewer.copyEmbed")} />
      </div>
      <p className="viewer-share-help">
        <a href={pageUrl(EMBED_HELP, new URLSearchParams({ lang }))} target="_blank" rel="noreferrer">{t("viewer.embedHelp")}</a>
      </p>
    </details>
  );
}

/**
 * Origin of the page embedding this one: given by the browser (ancestorOrigins), else by the referrer; null when the
 * embedding page sends no referrer.
 */
export function parentOrigin(): string | null {
  let origin: string | undefined = window.location.ancestorOrigins?.[0];
  try {
    origin ??= document.referrer ? new URL(document.referrer).origin : undefined;
  } catch {
    return null;
  }
  // an opaque origin ("null": a sandboxed page) cannot be the target of a message
  return origin && /^https?:\/\//.test(origin) ? origin : null;
}

/** In an iframe of another site: the height of the page sent to it (only to it), as it changes. */
function useParentResize(embedded: boolean) {
  useEffect(() => {
    const target = embedded && window.parent !== window ? parentOrigin() : null;
    if (!target) return;
    // the height of the content, not of the page: the page fills the iframe, its credit at the bottom (viewer.css)
    const root = document.getElementById("root")!;
    const parts = [...(root.querySelector(".viewer-embedded")?.children ?? [root])];
    const send = () => {
      const height = parts.reduce((sum, part) => sum + part.getBoundingClientRect().height, 0);
      try {
        window.parent.postMessage({ type: RESIZE_MESSAGE, height: Math.ceil(height) }, target);
      } catch {
        // a target the browser refuses: the iframe keeps its height
      }
    };
    const observer = new ResizeObserver(send);
    parts.forEach((part) => observer.observe(part));
    send();
    return () => observer.disconnect();
  }, [embedded]);
}

/** Copies the parameters [names] of the URL [from], those it has, to [to]. */
function copyParameters(names: string[], from: URLSearchParams, to: URLSearchParams): void {
  for (const name of names) {
    const value = from.get(name);
    if (value) to.set(name, value);
  }
}

/** Time zone of the place shown by the [call], undefined without a result. */
const callTimeZone = (call: Call | null): string | undefined => (call && !call.result.isError ? resultTimeZone(call.result.structuredContent) : undefined);

/** The calls made again by themselves after an unavailable server, for the URL of query [params]. */
interface Retries {
  params: string;
  count: number;
}

interface CallErrorProps {
  call: Call;
  retries: Retries;
  onChoose(argument: string, text: string, place: string): void;
  onRetry(): void;
}

/** The error of a [call]: the candidates of an ambiguous place, the server unavailable, else its message. */
function CallError({ call, retries, onChoose, onRetry }: Readonly<CallErrorProps>) {
  const ambiguous = ambiguity(call.result);
  if (ambiguous) return <AmbiguousPlace value={ambiguous} onChoose={onChoose} />;
  const unavailable = unavailability(call.result);
  if (unavailable) {
    const retried = retries.params === call.params ? retries.count : 0;
    return <UnavailableServer key={call.id} value={unavailable} automatic={retried < AUTOMATIC_RETRIES} onRetry={onRetry} />;
  }
  return <div className="tool-error" role="alert">{toolErrorMessage(resultText(call.result))}</div>;
}

interface CallViewProps extends Omit<CallErrorProps, "call"> {
  call: Call | null;
  /** The call in progress. */
  pending: PendingCall | null;
  /** A call is in progress, or awaits the connection to the server. */
  loading: boolean;
  /** What the view is given, whatever its call. */
  view: Omit<McpAppViewProps, "toolCallId" | "args" | "result" | "onMessage" | "loadingLabel">;
}

/**
 * The view of the [call], or its error. The view of a [pending] call is loaded from its start, under its own loader until
 * the result; the one of the call before stays shown while it is refreshed.
 */
function CallView({ call, pending, loading, view, ...errorProps }: Readonly<CallViewProps>) {
  if (call?.result.isError) return <CallError call={call} {...errorProps} />;
  const displayed = call ?? pending;
  const label = t("viewer.running");
  if (!displayed) return loading ? <output className="view view-loading" aria-label={label} /> : null;
  return (
    <McpAppView
      {...view}
      key={displayed.id}
      toolCallId={displayed.id}
      args={displayed.args}
      result={call?.result}
      loadingLabel={label}
      onMessage={() => undefined}
    />
  );
}

export function Viewer() {
  const shownLanguage = useLanguage();
  const [location, setLocation] = useState(() => ({ pathname: window.location.pathname, search: window.location.search }));
  const params = useMemo(() => new URLSearchParams(location.search), [location.search]);
  const name = viewName(location) ?? "departures";
  const view = VIEWS[name];
  const embedded = params.get("embed") === "1";
  // the view only, without the form nor the options, as the page was opened: until the view asks for its form, or a search
  // is made with it. Not in the URL, the one of the result, unless the page would not open again the same (displayForm)
  const [formHidden, setFormHidden] = useState(() => view !== undefined && !opensWithForm(view, params));
  const [title, setTitle] = useState(DEFAULT_TITLE);
  const [mcp, setMcp] = useState<McpServer | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [values, setValues] = useState<Record<string, string>>(() => (view ? formValues(view, params) : {}));
  // the places chosen in the fields, by field: given to the tool at their position while their text is not changed
  const [chosen, setChosen] = useState<Record<string, ChosenPlace>>({});
  const chosenRef = useRef(chosen);
  chosenRef.current = chosen;
  const [lastCall, setLastCall] = useState<Call | null>(null);
  const call = ofView(lastCall, name);
  const [pending, setPending] = useState<PendingCall | null>(null);
  const running = pending !== null;
  // the calls made again by themselves after an unavailable server, by URL (see AUTOMATIC_RETRIES)
  const retries = useRef<Retries>({ params: "", count: 0 });
  // the call in progress: aborted by the next one, so that its result is not shown in another view
  const current = useRef<AbortController | null>(null);
  const calls = useRef(0);
  // a call of the tool in progress: the view shown is no longer the one of the URL (another call, or a refresh)
  const inFlight = useRef(false);
  // the last URL of each view left by the navigation: shown again when the user comes back to it
  const searches = useRef(new Map<string, URLSearchParams>());
  const [lastShown, setLastShown] = useState<Shown | null>(null);
  const shown = lastShown && lastShown.callId === call?.id ? lastShown : null;
  // the URL written for what the view shows: its call is not made again
  const followed = useRef<string | null>(null);
  // the call of the page as its view first showed it: what the user changes after
  const initial = useRef<{ callId: string; args: Record<string, unknown> } | null>(null);
  // the address of a train shown in place of its board, an entry of the history of its own: Back shows the board again
  const openedTrip = useRef<string | null>(null);
  // the entry of the train left by the button of the view, which shows the board already
  const leavingTrip = useRef(false);
  const embeddedRef = useRef(embedded);
  embeddedRef.current = embedded;
  const state = useRef({ call, name, params, mcp });
  state.current = { call, name, params, mcp };
  useParentResize(embedded);
  const source = useDataSource(mcp, embedded);

  const runRef = useRef<((server: McpServer, callView: string, definition: ViewDefinition, urlParams: URLSearchParams) => Promise<void>) | null>(null);
  useEffect(() => {
    loadConfig().then((config) => setTitle(config.title?.trim() || DEFAULT_TITLE), () => {});
    connectMcp().then(setMcp, (e: unknown) => setError(t("viewer.unavailable", { error: e instanceof Error ? e.message : String(e) })));
    const onPop = () => {
      if (leavingTrip.current) {
        leavingTrip.current = false;
        return;
      }
      const { name: currentView, params: currentParams, mcp: server } = state.current;
      const fromTrip = openedTrip.current !== null;
      openedTrip.current = null;
      const samePage = viewName(window.location) === currentView && new URLSearchParams(window.location.search).toString() === currentParams.toString();
      // back from a train to its board: the page is the same, its board is asked again
      if (fromTrip && samePage && server && VIEWS[currentView]) void runRef.current?.(server, currentView, VIEWS[currentView], currentParams);
      followed.current = samePage ? currentParams.toString() : null;
      setLocation({ pathname: window.location.pathname, search: window.location.search });
    };
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  // as the title written by the server, in the language shown
  const heading = view ? [t(pageTitle(name, params)), subject(name, params)].filter(Boolean).join(" · ") : "";
  useEffect(() => {
    if (heading) document.title = `${heading} — ${title}`;
  }, [heading, title, shownLanguage]);

  // the tool called with the arguments of the URL, at the opening of the page and when they change
  const run = useCallback(
    async (server: McpServer, callView: string, definition: ViewDefinition, urlParams: URLSearchParams) => {
      current.current?.abort();
      const controller = new AbortController();
      current.current = controller;
      const tool = server.tools.get(definition.tool);
      // the arguments of the view too (the itinerary chosen…), not given to the tool
      const args = tool ? viewArguments(definition, tool, urlParams) : {};
      const toolArgs = withoutViewArguments(definition, args);
      if (!tool || !complete(definition, tool, toolArgs)) {
        inFlight.current = false;
        setPending(null);
        setLastCall(null);
        return;
      }
      const withLanguage = "language" in (tool.inputSchema.properties ?? {}) && toolArgs.language === undefined ? { ...toolArgs, language: language() } : toolArgs;
      calls.current += 1;
      const started: PendingCall = { id: `viewer-${calls.current}`, view: callView, args, params: urlParams.toString() };
      setPending(started);
      setError(null);
      inFlight.current = true;
      const result = await callTool(server, definition.tool, withLanguage, controller.signal);
      if (controller.signal.aborted) return;
      inFlight.current = false;
      setPending(null);
      setLastCall({ ...started, result });
    },
    [],
  );

  runRef.current = run;

  // the form of the URL: not when the server connects, which would erase what was typed meanwhile
  // nor when the URL follows the view: only the fields it changed (in follow), what was typed in the others kept
  useEffect(() => {
    if (view && params.toString() !== followed.current) setValues(formValues(view, params, chosenRef.current));
  }, [view, params]);

  // before the page is painted: the loader (running) rendered with the server connected, not a rendering without it
  // (and with the hint of the form) between the connection and the call
  useLayoutEffect(() => {
    if (view && mcp && params.toString() !== followed.current) void run(mcp, name, view, params);
  }, [mcp, name, view, params, run]);

  // a time given with its offset: in the form, the local time of the place of the result, unless it was changed meanwhile
  const timeZone = callTimeZone(call);
  useEffect(() => {
    const time = params.get("time");
    if (!timeZone || !time) return;
    setValues((previous) => (previous.time === localDateTime(time) ? { ...previous, time: localDateTime(time, timeZone) } : previous));
  }, [timeZone, params]);

  // another language chosen: in the URL when it gives one (else it would come back when the page is loaded again), and the
  // view asked again, its names and the texts of the server being in the language of its call
  const calledLanguage = useRef(shownLanguage);
  useEffect(() => {
    if (calledLanguage.current === shownLanguage) return;
    calledLanguage.current = shownLanguage;
    if (openedTrip.current !== null) {
      // the board is asked again: its address in place of the one of the train
      openedTrip.current = null;
      window.history.replaceState(null, "", pageUrl(state.current.name, state.current.params));
    }
    const { name: currentView, params: currentParams, mcp: server } = state.current;
    let next = currentParams;
    if (currentParams.has("lang") && resolveLanguage(currentParams.get("lang")!) !== shownLanguage) {
      next = new URLSearchParams(currentParams);
      next.set("lang", shownLanguage);
      window.history.replaceState(null, "", pageUrl(currentView, next));
      next = new URLSearchParams(window.location.search);
      followed.current = next.toString();
      state.current = { ...state.current, params: next };
      setLocation({ pathname: window.location.pathname, search: window.location.search });
    }
    const definition = VIEWS[currentView];
    if (server && definition) void run(server, currentView, definition, next);
  }, [shownLanguage, run]);

  // the call of the URL made again, after an unavailable server
  const retry = useCallback(() => {
    const { name: currentView, params: currentParams, mcp: server } = state.current;
    const definition = VIEWS[currentView];
    if (!server || !definition) return;
    const key = currentParams.toString();
    retries.current = { params: key, count: retries.current.params === key ? retries.current.count + 1 : 1 };
    void run(server, currentView, definition, currentParams);
  }, [run]);

  /** The address of the train of [args], opened from the board of the page [pageParams]: an entry of the history, one for all the trains. */
  const openTripAddress = useCallback((args: Record<string, unknown>, pageParams: URLSearchParams) => {
    const trip = query(args, pageParams.get("lang") ?? undefined);
    copyParameters(["theme"], pageParams, trip);
    const url = pageUrl("trip", trip);
    if (openedTrip.current === null) window.history.pushState(null, "", url);
    else window.history.replaceState(null, "", url);
    openedTrip.current = url;
  }, []);

  /** Back from a train to its board by the button of the view: the entry of the train left too, unless the board changes the URL ([unchanged] false). */
  const leaveTripAddress = useCallback((unchanged: boolean) => {
    if (openedTrip.current === null) return;
    openedTrip.current = null;
    if (!unchanged) return;
    leavingTrip.current = true;
    window.history.back();
  }, []);

  /**
   * The view shows the result of [tool] called with [args]: the share panel shares what the user changed in it and, in the
   * same view, the URL and the form follow it, without calling the tool again. [isInitial]: the call of the page as the view
   * shows it before the user acts, which the changes are compared to.
   */
  const follow = useCallback((tool: string, args: Record<string, unknown>, isInitial: boolean) => {
    const { call: current, name: currentView, params: currentParams, mcp: server } = state.current;
    const target = viewOfTool(tool);
    if (!current || !target || inFlight.current) return;
    // a view of a call no longer asked by the URL (a form submitted, a page back, still loading): not followed
    const pageQuery = currentParams.toString();
    if (pageQuery !== current.params && pageQuery !== followed.current) return;
    // the language given to the tool by the page, not asked by its URL; a page of results, valid only at its time
    const shownArgs = Object.fromEntries(
      Object.entries(args).filter(([key]) => key !== "pageCursor" && (key !== "language" || currentParams.has("language"))),
    );
    // the first call told by the view is the one of the page as it shows it, whatever it says
    if (isInitial || initial.current?.callId !== current.id) {
      initial.current = { callId: current.id, args: shownArgs };
      setLastShown(null);
      return;
    }
    if (target !== currentView) {
      // without the position of the user; nothing left to share: the page itself
      const shareable = shareableArguments(shownArgs);
      setLastShown(query(shareable).toString() ? { callId: current.id, view: target, args: shareable } : null);
      // a train of a board: its address, whose Back is the board; not in the page of another site
      if (target === "trip" && shareable.tripId && !embeddedRef.current) openTripAddress(shareable, currentParams);
      return;
    }
    const changed = withChanges(current.args, initial.current?.callId === current.id ? initial.current.args : current.args, shownArgs);
    setLastShown({ callId: current.id, view: target, args: changed });
    const definition = server?.tools.get(tool);
    const unchanged = !definition || sameArguments(viewArguments(VIEWS[currentView], definition, currentParams), changed);
    leaveTripAddress(unchanged);
    if (unchanged) return;
    const next = query(changed, currentParams.get("lang") ?? undefined);
    copyParameters(["theme", FORM_PARAMETER], currentParams, next);
    window.history.replaceState(null, "", pageUrl(currentView, next));
    // the query as written (with the view of the dev server, viewer.html?view=…)
    const written = new URLSearchParams(window.location.search);
    followed.current = written.toString();
    // the next message of the view, before the next rendering, compared to this URL
    state.current = { ...state.current, params: written };
    // the fields changed by the view, what the user typed in the others kept
    const before = formValues(VIEWS[currentView], currentParams);
    const changedFields = Object.entries(formValues(VIEWS[currentView], written)).filter(([field, value]) => before[field] !== value);
    if (changedFields.length > 0) setValues((values) => ({ ...values, ...Object.fromEntries(changedFields) }));
    setLocation({ pathname: window.location.pathname, search: window.location.search });
  }, [openTripAddress, leaveTripAddress]);

  /** Shows the form of the page ([shown]), or hides it: the view only. The same view, without calling its tool again. */
  const displayForm = useCallback(
    (shown: boolean) => {
      setFormHidden(!shown);
      const next = new URLSearchParams(state.current.params);
      next.delete(FORM_PARAMETER);
      // hidden on a page opening with it (a trip, share=1): still hidden when the page is loaded again
      if (!shown && opensWithForm(VIEWS[state.current.name], next)) next.set(FORM_PARAMETER, "0");
      window.history.replaceState(null, "", pageUrl(state.current.name, next));
      const written = new URLSearchParams(window.location.search);
      // the call of the view is the same: its URL changed only by the display of the page
      followed.current = written.toString();
      state.current = { ...state.current, params: written };
      setLocation({ pathname: window.location.pathname, search: window.location.search });
    },
    [],
  );
  const showForm = useCallback(() => displayForm(true), [displayForm]);

  if (!view) return <p className="message-error">{t("viewer.unknown", { view: name })}</p>;

  const submit = (event: SubmitEvent<HTMLFormElement>) => {
    event.preventDefault();
    // spaces only: an empty field for the tool, not for the browser, which tells it once emptied
    const blank = view.fields.find((field) => field.required && !replacedField(field, params) && !values[field.name]?.trim());
    if (blank) {
      setValues((previous) => ({ ...previous, [blank.name]: "" }));
      setTimeout(() => (document.getElementById(`field-${blank.name}`) as HTMLInputElement | null)?.reportValidity());
      return;
    }
    const shown = formValues(view, params, chosen, timeZone);
    const next = submittedParams(view, params, values, shown, chosen);
    next.delete("pageCursor");
    // a search made with the form (shown by an error on a page without it): it stays
    setFormHidden(false);
    if (next.get(FORM_PARAMETER) === "0") next.delete(FORM_PARAMETER);
    // the same arguments: the view refreshed (a board some minutes later)
    if (next.toString() === params.toString()) {
      if (mcp) void run(mcp, name, view, next);
      return;
    }
    // another search: what the user chose in the view (the itinerary of a journey) was in the previous result
    view.viewArguments?.forEach((argument) => next.delete(argument));
    followed.current = null;
    openedTrip.current = null;
    window.history.pushState(null, "", pageUrl(name, next));
    setLocation({ pathname: window.location.pathname, search: window.location.search });
  };

  /** The candidate of an ambiguous place chosen for [argument], its [text] shown, its [place] given: the view of that place. */
  const choose = (argument: string, text: string, place: string) => {
    if (place !== text) setChosen((previous) => ({ ...previous, [argument]: { text, place } }));
    const next = new URLSearchParams(params);
    next.set(argument, place);
    view.fields.find((field) => field.name === argument)?.alternatives?.flat().forEach((name) => next.delete(name));
    next.delete("pageCursor");
    followed.current = null;
    openedTrip.current = null;
    window.history.pushState(null, "", pageUrl(name, next));
    setLocation({ pathname: window.location.pathname, search: window.location.search });
  };

  const navigate = (target: string) => {
    // the navigation, shown by an error on a page without it: it stays
    setFormHidden(false);
    followed.current = null;
    openedTrip.current = null;
    if (target !== name) searches.current.set(name, params);
    // the search left in this view before, else the place and the time of this one; the view shown: its empty form
    const next = target === name ? new URLSearchParams() : new URLSearchParams(searches.current.get(target) ?? carriedArguments(name, target, params));
    next.delete("lang");
    if (params.get("lang")) next.set("lang", params.get("lang")!);
    window.history.pushState(null, "", pageUrl(target, next));
    setLastCall(null);
    setLocation({ pathname: window.location.pathname, search: window.location.search });
  };

  // the call of the view, running or awaiting the connection to the server
  const loading = !call && !error && (running || (!mcp && expectsCall(view, params)));

  // the page of the same URL, without embed
  const fullParams = new URLSearchParams(params);
  fullParams.delete("embed");
  const fullPageUrl = pageUrl(name, fullParams);
  const viewPart = (
    <>
      {error && <p className="message-error" role="alert">{error}</p>}
      <CallView
        call={call}
        pending={ofView(pending, name)}
        loading={loading}
        retries={retries.current}
        onChoose={choose}
        onRetry={retry}
        view={{
          toolName: view.tool,
          title: heading,
          // embedded in another site, the view shares its page
          page: !embedded,
          onShared: follow,
          formHidden,
          onShowForm: showForm,
          embeddedFullPageUrl: embedded ? fullPageUrl : undefined,
        }}
      />
    </>
  );

  if (embedded) {
    return (
      <main className="viewer viewer-embedded">
        <div>{viewPart}</div>
        <p className="viewer-credit">
          <a href={fullPageUrl} target="_blank" rel="noreferrer">
            {t("viewer.creditSite", { site: title })} ↗
          </a>
          {source && (
            <>
              {" · "}
              {source.url ? (
                <a href={source.url} target="_blank" rel="noreferrer">
                  {t("viewer.creditData", { source: source.name })}
                </a>
              ) : (
                t("viewer.creditData", { source: source.name })
              )}
            </>
          )}
        </p>
      </main>
    );
  }

  // the view only while it is shown (or loading): an error, a place to choose, a form to fill are shown with the form
  if (formHidden && (loading || (call && !call.result.isError))) {
    return <main className="viewer viewer-form-hidden">{viewPart}</main>;
  }

  return (
    <div className="viewer">
      <header className="viewer-header">
        <a className="viewer-home" href="/">
          <img src="/logo.svg" alt="" width={28} height={28} />
          <span>{title}</span>
        </a>
        <nav className="viewer-nav" aria-label={t("viewer.views")}>
          {Object.entries(VIEWS)
            .filter(([key, definition]) => definition.listed || key === name)
            .map(([key, definition]) => (
              <button key={key} type="button" className={key === name ? "active" : ""} aria-current={key === name ? "page" : undefined} onClick={() => navigate(key)}>
                {t(definition.title)}
              </button>
            ))}
        </nav>
        {call && !call.result.isError && (
          <button type="button" title={t("viewer.hideFormTitle")} onClick={() => displayForm(false)}>
            {t("viewer.hideForm")}
          </button>
        )}
        <ThemeButton />
        <LanguagePicker />
      </header>
      {/* the main landmark of the page, for the screen readers: the form and the view, after the header */}
      <main>
        {view.fields.length > 0 && (
          <form className="viewer-form" onSubmit={submit}>
            {view.fields.map((field) => (
              <FieldInput
                key={field.name}
                field={field}
                mcp={mcp}
                // given by an alternative of the URL (a stop id, the bounds of an area…): can stay empty
                replaced={replacedField(field, params)}
                value={values[field.name] ?? ""}
                tz={timeZone}
                // the destination of a journey near its origin: Bluff of New Zealand from Invercargill, not Red Bluff
                near={originPosition(name, field, values.from, chosen.from, params)}
                onChange={(value, place) => {
                  setValues((previous) => ({ ...previous, [field.name]: value }));
                  if (place) setChosen((previous) => ({ ...previous, [field.name]: { text: value, place } }));
                }}
              />
            ))}
            <button type="submit" className="primary" disabled={!mcp || running}>
              {running ? t("viewer.running") : t("viewer.show")}
            </button>
          </form>
        )}
        {!call && !loading && !error && view.fields.length > 0 && <p className="viewer-hint">{t("viewer.hint")}</p>}
        {call && !call.result.isError && (
          <SharePanel
            name={shown?.view ?? name}
            view={VIEWS[shown?.view ?? name]}
            args={shown?.args ?? call.args}
            initiallyOpen={params.get("share") === "1"}
          />
        )}
        {viewPart}
      </main>
    </div>
  );
}

