/**
 * What the server writes of itself in its pages /v (core/…/render/PageServer.kt): its protocol, its tools and its view,
 * which the viewer would ask before its first tool call. Missing from the other pages (the chat, the dev server).
 */
import type { DiscoverResult, Resource, Tool } from "@modelcontextprotocol/client";

export interface PageServer {
  discover: DiscoverResult;
  tools: Tool[];
  resources: Resource[];
  /** The view of the tools: its resource, and where its HTML is read by a GET, kept by the browser. */
  view: { uri: string; url: string };
}

/** The server of the page, undefined when the page does not tell it. */
export function pageServer(): PageServer | undefined {
  if (typeof document === "undefined") return undefined;
  const text = document.getElementById("mcp-server")?.textContent;
  if (!text) return undefined;
  try {
    return JSON.parse(text) as PageServer;
  } catch {
    return undefined;
  }
}

/** The HTML of the view at [url]; undefined when it is no longer there (another version deployed since the page was written). */
export async function fetchView(url: string): Promise<string | undefined> {
  try {
    const response = await fetch(url);
    // not the page of an error, answered as a success by some static servers
    const isView = response.ok && response.headers.get("content-type")?.startsWith("text/plain");
    return isView ? await response.text() : undefined;
  } catch {
    return undefined;
  }
}
