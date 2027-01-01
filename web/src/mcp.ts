/**
 * MCP client of the motis-mcp-app server, from the browser (Streamable HTTP; the Lambda endpoint is stateless and allows
 * any origin). One connection per page, shared by the agent loop and the views.
 */
import type { McpUiResourceCsp, McpUiResourcePermissions } from "@modelcontextprotocol/ext-apps/app-bridge";
import {
  Client,
  StreamableHTTPClientTransport,
  type CallToolResult,
  type Implementation,
  type Resource,
  type Tool,
} from "@modelcontextprotocol/client";
import { instanceTitle, loadConfig } from "./config";
import { RESOURCE_MIME_TYPE, isAppOnlyTool, toolUiResourceUri } from "./mcp-apps";
import type { ChatTool } from "./openrouter";
import { fetchView, pageServer, type PageServer } from "./pageServer";

export interface McpServer {
  client: Client;
  /** What the app says it is, to the server and to the views: the name of the instance. */
  implementation: Implementation;
  /** Instructions of the server, for the system prompt. */
  instructions: string;
  tools: Map<string, Tool>;
  resources: Map<string, Resource>;
}

export interface ViewResource {
  html: string;
  csp?: McpUiResourceCsp;
  permissions?: McpUiResourcePermissions;
}

let server: Promise<McpServer> | undefined;

/** Pauses before each new try of a request throttled by the Lambda (429), in ms, without a `Retry-After`. */
const THROTTLE_RETRY_DELAYS = [300, 1_000, 2_500];
/** Longest pause asked by a `Retry-After` that is waited for: beyond, the 429 is given back. */
const MAX_RETRY_AFTER_MS = 5_000;

const wait = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

/**
 * [fetch] trying again a request answered by a 429: the Lambda throttled it (its reserved concurrency reached, by a
 * burst of cold starts, e.g. several views of a page opening their connection at once), so it did not run and sending
 * it again is safe. The MCP endpoint answers no 429 of its own (its rate limit gives tool errors).
 */
export function retryingFetch(
  fetchImpl: typeof fetch = (input, init) => fetch(input, init),
  delays: readonly number[] = THROTTLE_RETRY_DELAYS,
  sleep: (ms: number) => Promise<void> = wait,
): typeof fetch {
  const send = async (input: Parameters<typeof fetch>[0], init: RequestInit | undefined, attempt: number): Promise<Response> => {
    const response = await fetchImpl(input, init);
    if (response.status !== 429 || attempt >= delays.length || init?.signal?.aborted) return response;
    const retryAfter = Number(response.headers.get("retry-after")) * 1000;
    const delay = retryAfter > 0 ? retryAfter : delays[attempt];
    if (delay > MAX_RETRY_AFTER_MS) return response;
    await response.body?.cancel();
    await sleep(delay);
    return send(input, init, attempt + 1);
  };
  return (input, init) => send(input, init, 0);
}

/**
 * [fetch] without the stream of the notifications of the server, asked by the client after its connection (`GET`): the
 * server is stateless and has none, its 405 being an error in the console of the browser at each page. Answered here.
 */
export function withoutNotifications(fetchImpl: typeof fetch): typeof fetch {
  return (input, init) =>
    (init?.method ?? "GET").toUpperCase() === "GET" ? Promise.resolve(new Response(null, { status: 405 })) : fetchImpl(input, init);
}

export function connectMcp(): Promise<McpServer> {
  server ??= (async () => {
    const { mcpUrl } = await loadConfig();
    const implementation: Implementation = { name: await instanceTitle(), version: "1.0.0" };
    const transport = () => new StreamableHTTPClientTransport(new URL(mcpUrl), { fetch: withoutNotifications(retryingFetch()) });
    const page = pageServer();
    const { client, tools, resources } = (page && (await adopt(page, implementation, transport()))) ?? (await ask(implementation, transport()));
    return {
      client,
      implementation,
      instructions: client.getInstructions() ?? "",
      tools: new Map(tools.map((tool) => [tool.name, tool])),
      resources: new Map(resources.map((resource) => [resource.uri, resource])),
    };
  })();
  server.catch(() => (server = undefined));
  return server;
}

interface Connection {
  client: Client;
  tools: Tool[];
  resources: Resource[];
}

/** The connection to the server told by the [page], without any request; undefined when this client does not speak its protocol. */
async function adopt({ discover, tools, resources }: PageServer, implementation: Implementation, transport: StreamableHTTPClientTransport): Promise<Connection | undefined> {
  try {
    const client = new Client(implementation);
    await client.connect(transport, { prior: { kind: "modern", discover } });
    return { client, tools, resources };
  } catch {
    return undefined;
  }
}

/** The connection to a server not known yet: its handshake, then its tools and resources. */
async function ask(implementation: Implementation, transport: StreamableHTTPClientTransport): Promise<Connection> {
  const client = new Client(implementation);
  await client.connect(transport);
  const [{ tools }, { resources }] = await Promise.all([client.listTools(), client.listResources()]);
  return { client, tools, resources };
}

/** Tools offered to the model: the ones reserved to the views (visibility app-only) are excluded. */
export function modelTools(mcp: McpServer): ChatTool[] {
  return [...mcp.tools.values()]
    .filter((tool) => !isAppOnlyTool(tool))
    .map((tool) => ({
      type: "function",
      function: { name: tool.name, description: tool.description, parameters: withoutLanguage(tool.inputSchema) },
    }));
}

type ObjectSchema = { properties?: Record<string, unknown>; required?: string[] };

/**
 * [schema] without the parameter `language`: given by the app ([withLanguage]), the language of the interface, not by
 * the model (a small model sends the wrong one, e.g. English for "Lille Amiens" in a French interface).
 */
function withoutLanguage<S>(schema: S): S {
  const { properties, required } = schema as ObjectSchema;
  if (!properties || !("language" in properties)) return schema;
  const { language: _language, ...others } = properties;
  return { ...schema, properties: others, ...(required ? { required: required.filter((name) => name !== "language") } : {}) };
}

/** [args] of the tool [name] with the language of the interface [lang], when the tool has the parameter. */
export function withLanguage(mcp: McpServer, name: string, args: Record<string, unknown>, lang: string): Record<string, unknown> {
  const { properties } = (mcp.tools.get(name)?.inputSchema ?? {}) as ObjectSchema;
  return properties && "language" in properties ? { ...args, language: lang } : args;
}

/**
 * `_meta` of a tool call whose arguments the tool does not have are refused by the server, not ignored: for the
 * evaluation and the fine-tuning data, where a made-up argument (`day` for `time`) is a mistake of the model.
 */
export const STRICT_ARGUMENTS = { "org.litote.motis/strictArguments": true };

/** Calls a tool: failures, and cancellations by [signal], become error results. [meta]: the `_meta` of the request. */
export async function callTool(
  mcp: McpServer,
  name: string,
  args: Record<string, unknown>,
  signal?: AbortSignal,
  meta?: Record<string, unknown>,
): Promise<CallToolResult> {
  if (!mcp.tools.has(name)) {
    return { content: [{ type: "text", text: `Unknown tool: ${name}. The tools: ${[...mcp.tools.keys()].join(", ")}.` }], isError: true };
  }
  try {
    return (await mcp.client.callTool({ name, arguments: args, ...(meta ? { _meta: meta } : {}) }, { signal })) as CallToolResult;
  } catch (e) {
    return { content: [{ type: "text", text: `Tool call failed: ${e instanceof Error ? e.message : e}` }], isError: true };
  }
}

/** Text of a tool result, as given back to the model. */
export function resultText(result: CallToolResult): string {
  return result.content
    .map((part) => (part.type === "text" ? part.text : `[${part.type}]`))
    .join("\n");
}

const viewCache = new Map<string, Promise<ViewResource>>();

/** View (`ui://` resource) rendering the results of [toolName], if any. */
export function toolView(mcp: McpServer, toolName: string): Promise<ViewResource> | undefined {
  const tool = mcp.tools.get(toolName);
  const uri = tool && toolUiResourceUri(tool);
  if (!uri) return undefined;
  let view = viewCache.get(uri);
  if (!view) {
    view = readView(mcp, uri);
    viewCache.set(uri, view);
    view.catch(() => viewCache.delete(uri));
  }
  return view;
}

type UiMeta = { ui?: { csp?: McpUiResourceCsp; permissions?: McpUiResourcePermissions } };

async function readView(mcp: McpServer, uri: string): Promise<ViewResource> {
  const listed = (mcp.resources.get(uri)?._meta as UiMeta | undefined)?.ui;
  const given = pageServer()?.view;
  const kept = given?.uri === uri ? await fetchView(given.url) : undefined;
  if (kept !== undefined) return { html: kept, csp: listed?.csp, permissions: listed?.permissions };
  const { contents } = await mcp.client.readResource({ uri });
  const content = contents[0];
  if (content?.mimeType !== RESOURCE_MIME_TYPE) throw new Error(`Not an MCP App view: ${uri}`);
  const html = "blob" in content ? atob(content.blob) : content.text;
  // _meta of the content first, of the resource listing otherwise
  const ui = (content._meta as UiMeta | undefined)?.ui ?? listed;
  return { html, csp: ui?.csp, permissions: ui?.permissions };
}
