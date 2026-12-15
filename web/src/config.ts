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
  /** Links to the privacy policy and the terms of use (privacy.html, terms.html): those of the instance that wrote them. */
  legalPages?: boolean;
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
