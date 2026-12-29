/**
 * The page telling how to ask the Mastodon bot of the instance (`/v/bot`), linked from its help reply: the requests, one
 * item a line or on one line, the sentences, the trains by their number, the replies with images, the alerts when the
 * instance opens them, the limits and the data kept. The developer's side (deployment, parsing) stays in docs/MASTODON-BOT.md.
 */
import { useEffect, useState, type ReactNode } from "react";
import { DEFAULT_TITLE, botHandle, loadConfig } from "../config";
import { t, useLanguage, type MessageKey } from "../i18n";
import { CodeBlock, HelpHeader, rich } from "./EmbedHelp";
import { BOT_INSTALL, pageUrl } from "./Viewer";

/** The privacy policy of the bot, its sections in English (#en) and in French (#fr). */
export const BOT_PRIVACY = "/bot/privacy.html";

/** The address mentioned in the examples when the instance gives none (a development server). */
const DEFAULT_HANDLE = "@bot";

const code = (text: string) => <code>{text}</code>;

/** Each item of the list [text] (`a, b, c`) in code, separated as in the text. */
const codes = (text: string): ReactNode =>
  text.split(", ").map((item, i) => (
    <span key={item}>
      {i > 0 && ", "}
      {code(item)}
    </span>
  ));

interface Bot {
  site: string;
  /** The address to mention and the URL of its profile, if the instance has a bot. */
  handle: string;
  profile?: string;
  requestsPerHour?: number;
  repliesKeptDays?: number;
  legalPages: boolean;
  /** Whether the bot takes alerts (/follow, /alert). */
  alerts: boolean;
  /** Whether anyone may install the bot on their own account (BotInstall.tsx). */
  selfService: boolean;
}

function useBot(): Bot {
  const [bot, setBot] = useState<Bot>({ site: DEFAULT_TITLE, handle: DEFAULT_HANDLE, legalPages: false, alerts: false, selfService: false });
  useEffect(() => {
    loadConfig().then((config) => {
      // the first account that is a Mastodon profile
      const profile = config.bot?.accounts.find((url) => botHandle(url) !== null);
      setBot({
        site: config.title?.trim() || DEFAULT_TITLE,
        handle: (profile && botHandle(profile)) || DEFAULT_HANDLE,
        profile,
        requestsPerHour: config.bot?.requestsPerHour,
        repliesKeptDays: config.bot?.repliesKeptDays,
        legalPages: config.legalPages === true,
        alerts: config.bot?.alerts === true,
        selfService: config.bot?.selfService !== undefined,
      });
    }, () => {});
  }, []);
  return bot;
}

/** The commands of the alerts: in French or in English, both read in every language. */
const alertCommands = (lang: string) =>
  lang === "fr"
    ? { follow: "/suivre", alert: "/alerte", list: "/alertes", hour: "8h" }
    : { follow: "/follow", alert: "/alert", list: "/alerts", hour: "8:00" };

/** The requests on one line, without the mention: their text and what they answer. */
function shortRows(): { request: string; answer: MessageKey }[] {
  return [
    { request: "Avignon TGV", answer: "botHelp.short.departures" },
    { request: "Avignon TGV,A", answer: "botHelp.short.arrivals" },
    { request: "Paris Gare de Lyon.Avignon", answer: "botHelp.short.journey" },
    { request: `Paris Gare de Lyon.Avignon;${t("botHelp.example.tomorrow")}`, answer: "botHelp.short.journeyTime" },
    { request: `Paris.Avignon;<${t("botHelp.example.evening")}`, answer: "botHelp.short.arriveBy" },
    { request: "Montparnasse,D 4>Gare du Nord", answer: "botHelp.short.line" },
    { request: "Avignon TGV,A>Paris", answer: "botHelp.short.from" },
    { request: "/train 8414 Bordeaux", answer: "botHelp.short.train" },
    { request: "/train JILL Austerlitz", answer: "botHelp.short.mission" },
    { request: "/image", answer: "botHelp.short.imagesAlways" },
    { request: t("botHelp.example.textCommand"), answer: "botHelp.short.textAgain" },
    { request: "Avignon TGV,DI", answer: "botHelp.short.image" },
    { request: "Avignon TGV,T", answer: "botHelp.short.text" },
    { request: t("botHelp.example.help"), answer: "botHelp.short.help" },
  ];
}

export function BotHelp() {
  const bot = useBot();
  const lang = useLanguage();
  useEffect(() => {
    document.title = `${t("viewer.view.bot")} — ${bot.site}`;
  }, [bot.site, lang]);

  const { handle } = bot;
  // isolated: in a page written from right to left, the @ of the address stays at its start
  const account = <bdi>{bot.profile ? <a href={bot.profile}>{handle}</a> : code(handle)}</bdi>;
  const arrivals = code("A");
  const departures = code("D");
  const tomorrow = t("botHelp.example.tomorrow");
  const alerts = alertCommands(lang);
  const textCommand = t("botHelp.example.textCommand");
  const sentences = t("botHelp.example.sentences")
    .split("\n")
    .map((sentence) => `${handle} ${sentence}`)
    .join("\n");

  return (
    <div className="viewer embed-help">
      <HelpHeader site={bot.site} />
      <main>
        <h1>{t("botHelp.title", { site: bot.site })}</h1>
        <p>{rich("botHelp.intro", { account })}</p>
        <p>{t("botHelp.noAi")}</p>
        {bot.selfService && (
          <p>
            {rich("botHelp.selfService", {
              site: bot.site,
              link: <a href={pageUrl(BOT_INSTALL, new URLSearchParams({ lang }))}>{t("botHelp.selfServiceLink")}</a>,
            })}
          </p>
        )}

        <h2>{t("botHelp.askTitle")}</h2>
        <p>{t("botHelp.ask")}</p>
        <CodeBlock text={`${handle} Paris\nAvignon\n${tomorrow}`} />
        <ul>
          <li>{t("botHelp.ask.place")}</li>
          <li>{rich("botHelp.ask.time", { examples: codes(t("botHelp.example.times")), arrivals, before: code("<") })}</li>
          <li>{rich("botHelp.ask.mode", { arrivals, departures })}</li>
          <li>
            {rich("botHelp.ask.filter", { line: code(t("botHelp.example.line")), direction: code(t("botHelp.example.direction")) })}
          </li>
          {/* a word giving both a journey and a direction: none in some languages (an ending, another word) */}
          {t("botHelp.example.towards") !== "" && (
            <li>{rich("botHelp.ask.towards", { word: code(t("botHelp.example.towards")), arrivals, departures })}</li>
          )}
        </ul>
        <p>{rich("botHelp.afterMention", { account: code(handle) })}</p>
        <CodeBlock text={`${t("botHelp.example.beforeMention")} ${handle} Paris Gare de Lyon.Avignon`} />

        <h2>{t("botHelp.shortTitle")}</h2>
        <p>{rich("botHelp.short.intro", { account: code(handle) })}</p>
        <div className="embed-help-table">
          <table>
            <thead>
              <tr>
                <th>{t("botHelp.column.request")}</th>
                <th>{t("botHelp.column.answer")}</th>
              </tr>
            </thead>
            <tbody>
              {shortRows().map((row) => (
                <tr key={row.answer}>
                  <td>{code(row.request)}</td>
                  <td>{t(row.answer)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <ul>
          <li>{rich("botHelp.note.point", { abbreviation: code("St. Gallen"), hour: code("8.30") })}</li>
          <li>{rich("botHelp.note.comma", { arrivals: code(",A"), departures: code(",D"), image: code(",I"), text: code(",T"), combined: code(",DI"), example: code("Paris, Gare de Lyon") })}</li>
          <li>{rich("botHelp.note.line", { short: code("14"), long: code("M14") })}</li>
          <li>{t("botHelp.note.time")}</li>
        </ul>

        <h2>{t("botHelp.sentencesTitle")}</h2>
        <p>{t("botHelp.sentences")}</p>
        <CodeBlock text={sentences} />
        <p>{rich("botHelp.arrows", { arrows: codes("→, ->") })}</p>
        <p>{t("botHelp.sentencesLimit")}</p>

        <h2>{t("botHelp.trainTitle")}</h2>
        <p>{rich("botHelp.train", { command: code("/train") })}</p>
        <CodeBlock text={`${handle} /train 8414 Bordeaux ${tomorrow}`} />
        <p>{rich("botHelp.trainMission", { example: code("/train JILL Austerlitz") })}</p>
        <p>{t("botHelp.trainStation")}</p>

        <h2>{t("botHelp.imageTitle")}</h2>
        <p>{rich("botHelp.image", { short: code(",I"), always: code("/image"), text: code(textCommand), once: code(",T") })}</p>

        {bot.alerts && (
          <>
            <h2>{t("botHelp.alertsTitle")}</h2>
            <p>{rich("botHelp.follow", { command: code(alerts.follow), example: code(`${alerts.follow} 8414 Paris.Bordeaux`) })}</p>
            <CodeBlock text={`${handle} ${alerts.follow} 8414 Bordeaux`} />
            <p>{rich("botHelp.alert", { command: code(alerts.alert), everyDay: code("7/7") })}</p>
            <CodeBlock text={`${handle} ${alerts.alert} ${alerts.hour} Montparnasse,D 4\n${handle} ${alerts.alert} ${alerts.hour} 7/7 Paris.Avignon`} />
            <p>{rich("botHelp.alertsManage", { list: code(alerts.list), stopOne: code("/stop 1"), stopAll: code("/stop") })}</p>
            <p>{rich("botHelp.alertsPrivate", { account })}</p>
            <p>{t("botHelp.alertsRealTime")}</p>
          </>
        )}

        <h2>{t("botHelp.replyTitle")}</h2>
        <p>{t("botHelp.replyContent")}</p>
        <p>{t("botHelp.replyVisibility")}</p>

        <h2>{t("botHelp.limitsTitle")}</h2>
        <ul>
          <li>
            {bot.requestsPerHour === undefined
              ? t("botHelp.limitAccount")
              : t("botHelp.limitAccountCount", { count: bot.requestsPerHour })}
          </li>
          <li>{t("botHelp.limitImages")}</li>
          <li>{t("botHelp.limitBots")}</li>
        </ul>

        <h2>{t("botHelp.privacyTitle")}</h2>
        <p>
          {t("botHelp.privacy")}
          {bot.repliesKeptDays !== undefined && <> {t("botHelp.repliesKept", { count: bot.repliesKeptDays })}</>}
        </p>
        {bot.alerts && <p>{rich("botHelp.alertsPrivacy", { stop: code("/stop") })}</p>}
        {bot.legalPages && (
          <p>
            {rich("botHelp.privacyMore", {
              policy: <a href={`${BOT_PRIVACY}#${lang === "fr" ? "fr" : "en"}`}>{t("botHelp.privacyPolicy")}</a>,
            })}
          </p>
        )}
      </main>
    </div>
  );
}
