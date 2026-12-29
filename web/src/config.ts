/**
 * Runtime configuration, read from /config.json: written by Terraform in production (public/config.json is the dev
 * default), so that the same build runs against any deployment.
 */
export interface AppConfig {
  /** MCP endpoint of the motis-mcp-app server. */
  mcpUrl: string;
  /** sandbox.html of the view sandbox, on another origin than the app. */
  sandboxUrl: string;
  /** Origins of the app allowed to embed the sandbox. */
  hostOrigins: string[];
  /** Name of the instance, e.g. Errance: default {@link DEFAULT_TITLE}. */
  title?: string;
  /** Links to the privacy policies and the terms of use (privacy.html, chat/privacy.html, terms.html): those of the instance that wrote them. */
  legalPages?: boolean;
  /** The Mastodon bots of the instance (docs/MASTODON-BOT.md), shown on its page /v/bot: none when absent. */
  bot?: BotConfig | null;
}

/** The Mastodon bots of an instance. */
export interface BotConfig {
  /** URLs of the profiles of the bots, e.g. https://mastodon.social/@errance. */
  accounts: string[];
  /** Answers an hour to an account (mastodon_bot_requests_per_hour). */
  requestsPerHour?: number;
  /** Days after which the account deletes its replies (its automated post deletion on Mastodon), if it does. */
  repliesKeptDays?: number;
  /** Whether the bots take alerts: a train followed, a request answered every day (mastodon_bot_alerts). */
  alerts?: boolean;
  /** The installation of the bot on one's own account (page /v/bot-install), when the instance opens it. */
  selfService?: { maxBots: number };
}

/**
 * The address to mention of the bot of the profile [url] (`https://mastodon.social/@errance`: `@errance@mastodon.social`),
 * null when it is not the URL of a Mastodon profile.
 */
export function botHandle(url: string): string | null {
  const match = /^https:\/\/([^/\s]+)\/@([\w.-]+)\/?$/.exec(url.trim());
  return match ? `@${match[2]}@${match[1]}` : null;
}

/**
 * Name of the instance until config.json is loaded, or if it cannot be: the one of the build (SITE_TITLE, as in the HTML
 * of index.html), else MOTIS explorer. Never another name shown for an instant before the one of config.json.
 */
export const DEFAULT_TITLE: string = (import.meta.env.SITE_TITLE as string | undefined)?.trim() || "MOTIS explorer";

let config: Promise<AppConfig> | undefined;

/** Fetched once; fetched again after a failure (e.g. a network error), which would otherwise last until a reload. */
export function loadConfig(): Promise<AppConfig> {
  config ??= fetch("/config.json", { cache: "no-store" }).then((response) => {
    if (!response.ok) throw new Error(`config.json: HTTP ${response.status}`);
    return response.json() as Promise<AppConfig>;
  });
  config.catch(() => (config = undefined));
  return config;
}

/** Name of the instance, given to the services it calls: the one of config.json, else {@link DEFAULT_TITLE}. Never fails. */
export async function instanceTitle(): Promise<string> {
  const title = await loadConfig().then((loaded) => loaded.title, () => undefined);
  return title?.trim() || DEFAULT_TITLE;
}

/**
 * The address of a privacy policy, at its section in the language of the interface (written in English and in French): the
 * site and its widgets, or the web chat.
 */
export function privacyPolicy(page: "site" | "chat", language: string): string {
  return `${page === "chat" ? "/chat" : ""}/privacy.html#${language === "fr" ? "fr" : "en"}`;
}
