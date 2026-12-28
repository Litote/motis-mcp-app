import { Suspense, useEffect, useState, type SubmitEvent } from "react";
import { completeLogin, getKey, setKey as storeKey, setSelectedModel, startLogin } from "./openrouter";
import { BROWSER_MODEL, BROWSER_MODEL_MB, chooseBrowserOnly, isBrowserOnly, useBrowserModelSupport } from "./browserModel";
import { DEFAULT_TITLE, botHandle, loadConfig, privacyPolicy } from "./config";
import { language, locale, t, useLanguage, type MessageKey } from "./i18n";
import { LanguagePicker } from "./LanguagePicker";
import { lazyRetry } from "./lazyRetry";
import { ReportButton } from "./ReportDialog";
import { homeExamples, type HomeView } from "./homeExamples";
import { ThemeButton } from "./ThemeButton";
import { devLink, permalink } from "./viewer/views";

// The chat (assistant-ui, MCP client, markdown) is loaded after the login only
const Chat = lazyRetry(() => import("./Chat").then((module) => module.default));

interface Instance {
  title: string;
  legalPages: boolean;
  /** The Mastodon bot of the instance, if any: its address to mention and its profile. */
  bot?: { handle: string; profile: string };
}

/** Name of the instance and its legal pages (config.json): the defaults until loaded, or if it cannot be. */
function useInstance(): Instance {
  const [instance, setInstance] = useState<Instance>({ title: DEFAULT_TITLE, legalPages: false });
  useEffect(() => {
    loadConfig().then(
      (config) =>
        setInstance({
          title: config.title?.trim() || DEFAULT_TITLE,
          legalPages: config.legalPages === true,
          bot: config.bot?.accounts
            .map((profile) => ({ handle: botHandle(profile), profile }))
            .find((bot): bot is { handle: string; profile: string } => bot.handle !== null),
        }),
      () => {},
    );
  }, []);
  useEffect(() => {
    document.title = instance.title;
  }, [instance.title]);
  return instance;
}

/** The views of the pages /v shown on the home page. */
const HOME_VIEWS: { view: HomeView; title: MessageKey; description: MessageKey }[] = [
  { view: "departures", title: "viewer.view.departures", description: "home.view.departures" },
  { view: "journey", title: "viewer.view.journey", description: "home.view.journey" },
  { view: "area", title: "viewer.view.area", description: "home.view.area" },
  { view: "reach", title: "viewer.view.reach", description: "home.view.reach" },
  { view: "rentals", title: "viewer.view.rentals", description: "home.view.rentals" },
];

/** Link of a page /v (of the dev server under Vite, which has none), in the language of the page. */
const viewLink = (view: string, args: Record<string, unknown> = {}) =>
  (import.meta.env.DEV ? devLink : permalink)(window.location.origin, view, args, language());

/** Context of a problem report outside of the conversation: the page ([where] in it), the language and the browser. */
const pageReportContext = (where: string): string =>
  [`page: ${window.location.origin}${window.location.pathname} (${where})`, `language: ${locale()}`, `browser: ${navigator.userAgent}`].join("\n");

const homeReportContext = (): string => pageReportContext("home");
const crashReportContext = (): string => pageReportContext("crashed");

/** Report offered when the rendering of the page failed: what the user was doing, the error being sent by itself. */
export const CrashReport = () => <ReportButton context={crashReportContext} />;

/**
 * The sentence telling to mention the bot, its address linking its profile. Isolated by <bdi> rather than by the
 * characters FSI…PDI, which would be copied with it: in a text written from right to left, its @ stays at its start.
 */
function MastodonIntro({ handle, profile }: Readonly<{ handle: string; profile: string }>) {
  const [before, after = ""] = t("home.mastodon.intro").split("{account}");
  return (
    <>
      {before}
      <bdi>
        <a href={profile}>{handle}</a>
      </bdi>
      {after}
    </>
  );
}

/**
 * The chat with the model in the browser, without an account: the first choice where the browser can run it, with what
 * it does not do and the model of OpenRouter that can back it up.
 */
function BrowserModelChoice({ onChoose }: Readonly<{ onChoose(): void }>) {
  return (
    <div className="home-browser-model">
      <button type="button" className="primary" onClick={onChoose}>
        {t("login.browserModel")}
      </button>
      <p>{t("home.browserModel", { mb: BROWSER_MODEL_MB })}</p>
      <p>{t("home.browserModel.limits")}</p>
      <p>{t("home.browserModel.backup", { button: t("browserModel.addOpenRouter") })}</p>
    </div>
  );
}

function Login({ error, instance, onBrowserModel }: Readonly<{ error: string | null; instance: Instance; onBrowserModel(): void }>) {
  const [pasted, setPasted] = useState("");
  const [invalid, setInvalid] = useState<string | null>(null);
  const support = useBrowserModelSupport();
  const browserModel = support === "supported";
  const submit = (event: SubmitEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!pasted.trim()) return;
    try {
      storeKey(pasted);
      window.location.reload();
    } catch (e) {
      setInvalid(e instanceof Error ? e.message : String(e));
    }
  };
  const message = invalid ?? error;
  // the main landmark of the page, for the screen readers
  return (
    <main className="login">
      <div className="login-settings">
        <ThemeButton />
        <LanguagePicker />
      </div>
      <h1 className="home-title">
        <img className="home-logo" src="/logo.svg" alt="" width={40} height={40} />
        <span>{instance.title}</span>
      </h1>
      <p className="home-tagline">{t("home.tagline")}</p>
      <p>
        {t("home.intro.before")}
        <a href="https://transitous.org/">Transitous</a>
        {t("home.intro.and")}
        <a href="https://github.com/motis-project/motis">MOTIS</a>
        {t("home.intro.after")}
      </p>

      <p className="home-quick-title">{t("home.quick.title")}</p>
      <ul className="home-quick">
        {HOME_VIEWS.map(({ view, title }) => {
          const example = homeExamples(language())[view];
          return (
            example && (
              <li key={view}>
                <span className="home-quick-view">{t(title)}</span>
                {/* with its form, to show that the example can be changed */}
                <a href={viewLink(view, { ...example.args, form: 1 })}>{example.label}</a>
              </li>
            )
          );
        })}
      </ul>

      {/* side by side on a wide screen, one under the other on a phone */}
      <div className="home-sections">
        <section>
          <h2>{t("home.views.title")}</h2>
          <p>{t("home.views.intro")}</p>
          <details className="home-more">
            <summary>{t("home.views.more")}</summary>
            <ul className="home-views">
              {HOME_VIEWS.map(({ view, title, description }) => {
                const example = homeExamples(language())[view];
                return (
                  <li key={view}>
                    <a className="home-view-title" href={viewLink(view)}>
                      {t(title)}
                    </a>
                    <span>{t(description)}</span>
                    {example && (
                      <span className="home-view-example">
                        {t("home.views.example")} <a href={viewLink(view, example.args)}>{example.label}</a>
                      </span>
                    )}
                  </li>
                );
              })}
            </ul>
          </details>
        </section>
        <section>
          <h2>{t("home.assistant.title")}</h2>
          <p>{t("home.assistant.intro")}</p>
          <div>
            <p>{t("home.assistant.forExample")}</p>
            <ul className="home-examples">
              <li>{t("home.example.departures")}</li>
              <li>{t("home.example.journey")}</li>
              <li>{t("home.example.reachable")}</li>
            </ul>
          </div>
          {browserModel && <BrowserModelChoice onChoose={onBrowserModel} />}
          {/* why the local bot is not offered here, although it is elsewhere */}
          {support === "no-webgpu" && <p>{t("home.browserModel.noWebGpu")}</p>}
          {support === "unsuitable-gpu" && <p>{t("home.browserModel.unsuitableGpu")}</p>}
          {/* open with a login error, which is shown in it */}
          <details className="home-more" open={message !== null || undefined}>
            <summary>{t(browserModel ? "home.assistant.remote" : "home.assistant.more")}</summary>
            {/* the screenshot shows the English interface */}
            {language() === "en" && (
              <img className="home-screenshot" src="/home-journey.png" alt={t("home.screenshotAlt")} width={669} height={864} />
            )}
            <ol className="home-steps">
              <li>
                {t("home.step1.before")}
                <a href="https://openrouter.ai/">OpenRouter</a>
                {t("home.step1.after", { button: t("login.button") })}
              </li>
              <li>{t("home.step2")}</li>
              <li>{t("home.step3")}</li>
            </ol>
            <p>
              {t("home.privacy")}
              {instance.legalPages && (
                <>
                  {" "}
                  <a href={privacyPolicy("chat", language())}>{t("legal.privacy")}</a>
                </>
              )}
            </p>
            {message && <p className="login-error">{message}</p>}
            <button type="button" className={browserModel ? undefined : "primary"} onClick={() => void startLogin()}>
              {t("login.button")}
            </button>
            <form onSubmit={submit} className="login-key">
              <input
                type="password"
                placeholder={t("login.keyPlaceholder")}
                value={pasted}
                onChange={(e) => setPasted(e.target.value)}
                autoComplete="off"
              />
              <button type="submit">{t("login.useKey")}</button>
            </form>
          </details>
        </section>
        {instance.bot && (
          <section>
            <h2>{t("home.mastodon.title")}</h2>
            <p>
              <MastodonIntro {...instance.bot} />{" "}
              <a href={`/v/bot?lang=${language()}`}>{t("home.mastodon.more")}</a>
            </p>
          </section>
        )}
      </div>
      <p className="home-attribution">
        {t("home.attribution.before")}
        <a href="https://transitous.org/sources/">{t("home.attribution.sources")}</a>
        {t("home.attribution.osm")}
        <a href="https://www.openstreetmap.org/copyright">{t("home.attribution.osmLink")}</a>
        {t("home.attribution.after")}
      </p>
      <p className="login-legal">
        {instance.legalPages && (
          <>
            <a href={privacyPolicy("site", language())}>{t("legal.privacy")}</a> · <a href="/terms.html">{t("legal.terms")}</a> ·{" "}
          </>
        )}
        {/* the page telling the sites how to embed the views (web/src/viewer/EmbedHelp.tsx) */}
        <a href="/v/embed">{t("legal.embed")}</a> ·{" "}
        <a href="https://github.com/Litote/motis-mcp-app">{t("legal.source")}</a> ·{" "}
        <ReportButton link context={homeReportContext} />
      </p>
    </main>
  );
}

export function App() {
  // the texts of the whole page follow the language chosen
  useLanguage();
  const [key, setKey] = useState(getKey);
  // the model in the browser chosen without an OpenRouter account
  const [browserOnly, setBrowserOnly] = useState(isBrowserOnly);
  const [error, setError] = useState<string | null>(null);
  const instance = useInstance();

  useEffect(() => {
    completeLogin().then(
      (loggedIn) => loggedIn && setKey(getKey()),
      (e) => setError(e instanceof Error ? e.message : String(e)),
    );
  }, []);

  const chooseBrowserModel = () => {
    chooseBrowserOnly();
    setSelectedModel(BROWSER_MODEL);
    setBrowserOnly(true);
  };
  return key || browserOnly ? (
    <Suspense fallback={<div className="loading">{t("loading")}</div>}>
      <Chat apiKey={key} title={instance.title} legalPages={instance.legalPages} loginError={error} />
    </Suspense>
  ) : (
    <Login error={error} instance={instance} onBrowserModel={chooseBrowserModel} />
  );
}
