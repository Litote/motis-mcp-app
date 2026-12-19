/**
 * The page of the installation of the Mastodon bot on one's own account (`/v/bot-install`), when the instance opens it
 * (docs/MASTODON-BOT.md, `MASTODON_BOT_SELF_SERVICE`): why, the account to prepare, the form posting the server to
 * `/bot/install` (the bot function), what the instance receives, how to uninstall, the limits; and the outcome of an
 * installation, told by the function in the URL (`?installed=@name@domain`, or `?error=<code>`). Else the page of the
 * bot ([BotHelp]).
 */
import { useEffect, useState } from "react";
import { DEFAULT_TITLE, botHandle, loadConfig } from "../config";
import { t, useLanguage, type MessageKey } from "../i18n";
import { BOT_PRIVACY, BotHelp } from "./BotHelp";
import { HelpHeader, rich } from "./EmbedHelp";
import { BOT_HELP, pageUrl } from "./Viewer";

/** Where the form posts: the first step of the installation, by the bot function (SelfService.INSTALL_PATH). */
export const INSTALL_PATH = "/bot/install";

/** Bots installed on one server at most (SelfService.MAX_PER_SERVER). */
const PER_SERVER = 5;

/** The refusals of the installation, by their code (SelfService.Refusal). */
const ERRORS: Record<string, MessageKey> = {
  server: "botInstall.error.server",
  version: "botInstall.error.version",
  full: "botInstall.error.full",
  "server-full": "botInstall.error.serverFull",
  "not-bot": "botInstall.error.notBot",
  operator: "botInstall.error.operator",
  denied: "botInstall.error.denied",
  expired: "botInstall.error.expired",
  rate: "botInstall.error.rate",
  failed: "botInstall.error.failed",
};

interface Install {
  site: string;
  /** The bot of the instance, to mention, and the URL of its profile. */
  handle: string;
  profile?: string;
  /** Bots in self-service at most: undefined while the configuration loads, null when the instance does not open it. */
  maxBots?: number | null;
  legalPages: boolean;
}

function useInstall(): Install {
  const [install, setInstall] = useState<Install>({ site: DEFAULT_TITLE, handle: "@bot", legalPages: false });
  useEffect(() => {
    loadConfig().then(
      (config) => {
        const profile = config.bot?.accounts.find((url) => botHandle(url) !== null);
        setInstall({
          site: config.title?.trim() || DEFAULT_TITLE,
          handle: (profile && botHandle(profile)) || "@bot",
          profile,
          maxBots: config.bot?.selfService?.maxBots ?? null,
          legalPages: config.legalPages === true,
        });
      },
      () => setInstall((current) => ({ ...current, maxBots: null })),
    );
  }, []);
  return install;
}

/** The outcome of an installation in the URL: the account installed, or the refusal. */
function outcome(): { installed?: string; error?: MessageKey } {
  const params = new URLSearchParams(window.location.search);
  const installed = params.get("installed");
  if (installed) return { installed };
  const error = params.get("error");
  return error === null ? {} : { error: ERRORS[error] ?? "botInstall.error.failed" };
}

export function BotInstall() {
  const install = useInstall();
  const lang = useLanguage();
  const [result] = useState(outcome);
  useEffect(() => {
    if (install.maxBots !== null) document.title = `${t("viewer.view.botInstall")} — ${install.site}`;
  }, [install.site, install.maxBots, lang]);

  // not opened by the instance: the page of its bot
  if (install.maxBots === null) return <BotHelp />;

  const { site } = install;
  // isolated: in a page written from right to left, the @ of the address stays at its start
  const account = <bdi>{install.profile ? <a href={install.profile}>{install.handle}</a> : <code>{install.handle}</code>}</bdi>;
  const help = <a href={pageUrl(BOT_HELP, new URLSearchParams({ lang }))}>{t("botInstall.helpLink")}</a>;
  const quoted = (key: MessageKey) => <q>{t(key)}</q>;

  return (
    <div className="viewer embed-help">
      <HelpHeader site={site} />
      <main>
        <h1>{t("botInstall.title", { site })}</h1>
        {result.installed !== undefined && (
          <output className="bot-install-outcome">
            {rich("botInstall.installed", { handle: <bdi>{result.installed}</bdi>, help })}
          </output>
        )}
        {result.error !== undefined && (
          <p className="bot-install-outcome bot-install-error" role="alert">
            {t("botInstall.notInstalled")} {rich(result.error, { label: quoted("botInstall.automatedLabel"), site })}
          </p>
        )}
        <p>{rich("botInstall.intro", { account, site })}</p>

        <h2>{t("botInstall.whyTitle")}</h2>
        <p>{rich("botInstall.why", { account })}</p>

        <h2>{t("botInstall.beforeTitle")}</h2>
        <ol>
          <li>{t("botInstall.step.account")}</li>
          <li>{rich("botInstall.step.automated", { label: quoted("botInstall.automatedLabel") })}</li>
          <li>{t("botInstall.step.authorize", { site })}</li>
        </ol>

        <form className="bot-install-form" method="post" action={INSTALL_PATH}>
          <label htmlFor="bot-install-server">{t("botInstall.server")}</label>
          <input
            id="bot-install-server"
            name="server"
            type="text"
            required
            autoComplete="off"
            autoCapitalize="none"
            spellCheck={false}
            placeholder={t("botInstall.serverPlaceholder")}
          />
          <button type="submit">{t("botInstall.submit")}</button>
        </form>

        <h2>{t("botInstall.grantedTitle", { site })}</h2>
        <p>
          {t("botInstall.granted")}
          {install.legalPages && (
            <>
              {" "}
              {rich("botHelp.privacyMore", {
                policy: <a href={`${BOT_PRIVACY}#${lang === "fr" ? "install-fr" : "install"}`}>{t("botHelp.privacyPolicy")}</a>,
              })}
            </>
          )}
        </p>

        <h2>{t("botInstall.uninstallTitle")}</h2>
        <p>{rich("botInstall.uninstall", { apps: quoted("botInstall.authorizedApps"), site })}</p>

        <h2>{t("botInstall.limitsTitle")}</h2>
        <p>{rich("botInstall.limits", { account, count: String(install.maxBots ?? ""), perServer: String(PER_SERVER) })}</p>
      </main>
    </div>
  );
}
