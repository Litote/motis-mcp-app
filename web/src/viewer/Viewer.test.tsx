// @vitest-environment jsdom
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { useEffect, useLayoutEffect } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { CallToolResult, Tool } from "@modelcontextprotocol/client";

const mocks = vi.hoisted(() => ({
  connectMcp: vi.fn(),
  callTool: vi.fn(),
  loadConfig: vi.fn(),
  // the call shown by the view, told to its page
  onShared: undefined as ((tool: string, args: Record<string, unknown>, initial: boolean) => void) | undefined,
  // the view asks its page to show the form again
  onShowForm: undefined as (() => void) | undefined,
  // the user shows the form as soon as the view is shown
  showsForm: false,
  /** Number of views mounted. */
  viewsMounted: 0,
}));

vi.mock("../mcp", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../mcp")>()),
  connectMcp: mocks.connectMcp,
  callTool: mocks.callTool,
}));
vi.mock("../config", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../config")>()),
  loadConfig: mocks.loadConfig,
}));
vi.mock("../McpAppView", () => ({
  McpAppView: ({
    toolName,
    args,
    result,
    loadingLabel,
    page,
    onShared,
    formHidden,
    onShowForm,
  }: {
    toolName: string;
    args: Record<string, unknown>;
    result?: CallToolResult;
    loadingLabel?: string;
    page?: boolean;
    onShared?: typeof mocks.onShared;
    formHidden?: boolean;
    onShowForm?: () => void;
  }) => {
    mocks.onShared = onShared;
    mocks.onShowForm = onShowForm;
    useLayoutEffect(() => {
      if (mocks.showsForm && formHidden) onShowForm?.();
    }, [formHidden, onShowForm]);
    useEffect(() => {
      mocks.viewsMounted += 1;
    }, []);
    // loaded while its tool runs, under its loader
    if (!result) return <output aria-label={loadingLabel} />;
    return (
    <p>
      view of {toolName} {JSON.stringify(args)} {page ? "on its page" : "embedded"}{formHidden ? " without its form" : ""}
    </p>
    );
  },
}));

const { TRANSITOUS_SOURCES, Viewer, dataSource, parentOrigin, withChanges } = await import("./Viewer");
const { suggestions, typeName } = await import("./PlaceInput");
const { chooseLanguage } = await import("../i18n");

const tool = (name: string, properties: Tool["inputSchema"]["properties"], required?: string[]): Tool => ({
  name,
  inputSchema: { type: "object", properties, required },
});

const TOOLS = new Map<string, Tool>([
  ["departures", tool("departures", { stop: { type: "string" }, stopId: { type: "string" }, time: { type: "string" }, arriveBy: { type: "boolean" }, via: { type: "string" }, language: { type: "string" } })],
  ["trip_details", tool("trip_details", { tripId: { type: "string" } })],
  ["plan_journey", tool("plan_journey", { from: { type: "string" }, to: { type: "string" }, time: { type: "string" }, position: { type: "string" } }, ["to"])],
  ["search_places", tool("search_places", { text: { type: "string" } })],
]);

const result = (text: string): CallToolResult => ({ content: [{ type: "text", text }], structuredContent: {} });

/** The suggestions of the stop field: the other options of the page are those of its language picker. */
const suggested = () => [...document.querySelectorAll("#field-stop-list [role=option]")];

function open(url: string) {
  window.history.replaceState(null, "", url);
  return render(<Viewer />);
}

/** The page of [url], whose form is shown by the button of its view. */
function openWithForm(url: string) {
  mocks.showsForm = true;
  return open(url);
}

beforeEach(() => {
  mocks.showsForm = false;
  mocks.loadConfig.mockResolvedValue({ title: "Errance" });
  mocks.connectMcp.mockResolvedValue({ client: {}, instructions: "", tools: TOOLS, resources: new Map() });
  globalThis.fetch = vi.fn().mockResolvedValue({ ok: true, text: () => Promise.resolve("Departures from Lyon") }) as typeof fetch;
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.useRealTimers();
});

describe("Viewer", () => {
  const nav = (name: string) => fireEvent.click(screen.getByRole("navigation").querySelector(`button:nth-child(${["Departures", "Journey"].indexOf(name) + 1})`)!);

  it("keeps the place and the time from a view to another, and the search of a view left", async () => {
    mocks.callTool.mockResolvedValue(result("journeys"));
    openWithForm("/v/journey?from=Lille&to=Lyon&time=2026-12-24T10:00&lang=en");
    await screen.findByText(/view of plan_journey/);

    nav("Departures");
    expect(window.location.search).toBe("?stop=Lille&time=2026-12-24T10%3A00&lang=en");
    await screen.findByText(/view of departures/);
    nav("Journey");
    expect(new URLSearchParams(window.location.search).get("to")).toBe("Lyon");
    await screen.findByText(/view of plan_journey/);
    // the view shown: its empty form
    nav("Journey");
    expect(window.location.search).toBe("?lang=en");
  });

  it("asks its view again in the language chosen, given by its URL", async () => {
    mocks.callTool.mockResolvedValue(result("board"));
    open("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    await act(async () => chooseLanguage("fr"));
    try {
      await waitFor(() => expect(mocks.callTool).toHaveBeenLastCalledWith(expect.anything(), "departures", { stop: "Lyon", language: "fr" }, expect.any(AbortSignal)));
      expect(window.location.search).toBe("?stop=Lyon&lang=fr");
      expect(mocks.callTool).toHaveBeenCalledTimes(2);
      expect(document.title).toBe("Départs · Lyon — Errance");
    } finally {
      await act(async () => chooseLanguage(undefined));
    }
  });

  it("asks a stop again when only spaces are typed", async () => {
    open("/v/departures");
    const field = await screen.findByLabelText<HTMLInputElement>("Stop or station");
    const reportValidity = vi.spyOn(field, "reportValidity");
    fireEvent.change(field, { target: { value: "   " } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(reportValidity).toHaveBeenCalled());
    expect(field.value).toBe("");
    expect(mocks.callTool).not.toHaveBeenCalledWith(expect.anything(), "departures", expect.anything(), expect.anything());
  });

  it("shows a time given with its offset at the local time of the place of the result", async () => {
    mocks.callTool.mockResolvedValue({ ...result("board"), structuredContent: { stop: { tz: "Europe/Paris" } } });
    openWithForm("/v/departures?stop=Toulouse&time=2026-12-24T09:00%2B09:00");
    // the hour awaited: the date is the same before the result
    await waitFor(() => expect(screen.getByLabelText<HTMLInputElement>("hour").value).toBe("01:00"));
    expect(screen.getByLabelText<HTMLInputElement>("Date and time").value).toBe("2026-12-24");
    // unchanged: the time of the URL
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
    expect(mocks.callTool.mock.lastCall![2]).toMatchObject({ time: "2026-12-24T09:00+09:00" });
  });

  it("suggests the destination of a journey near its origin", async () => {
    mocks.callTool.mockResolvedValue(result("journeys"));
    open("/v/journey?from=Invercargill@-46.41,168.35");
    await waitFor(() => expect(screen.getByText<HTMLButtonElement>("Show").disabled).toBe(false));
    fireEvent.change(screen.getByLabelText("To"), { target: { value: "Bluff" } });
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "search_places", expect.objectContaining({ text: "Bluff", near: "-46.41,168.35" })));
  });

  it("calls the tool with the arguments of the URL and shows its view, with what to share it", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&arriveBy=true");

    expect(await screen.findByText(/view of departures/)).toBeDefined();
    expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "departures", { stop: "Lyon", arriveBy: true, language: "en" }, expect.any(AbortSignal));
    expect(screen.getByLabelText<HTMLInputElement>("Stop or station").value).toBe("Lyon");
    expect(document.title).toBe("Arrivals · Lyon — Errance");
    // the form and the view in the main landmark, the header out of it
    expect(screen.getByRole("main").textContent).toContain("view of departures");
    expect(screen.getByRole("main").contains(screen.getByRole("navigation"))).toBe(false);
    // the text of the image (another call of the tool) only once the panel is opened
    expect(fetch).not.toHaveBeenCalled();

    fireEvent.click(screen.getByText("Share"));
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/departures?stop=Lyon&arriveBy=true&lang=en`);
    expect(await screen.findByText("Departures from Lyon")).toBeDefined();
    expect(vi.mocked(fetch).mock.calls[0][0].toString()).toBe(
      `${window.location.origin}/img/departures.txt?stop=Lyon&arriveBy=true&lang=en&layout=full`,
    );
    expect(screen.getByLabelText<HTMLTextAreaElement>("Embed code").value).toContain("embed=1");
    expect(screen.getByLabelText<HTMLTextAreaElement>("Embed code").value).toContain('title="Arrivals"');
    // no suggestion for the place of the URL: only for a typed one
    expect(mocks.callTool).not.toHaveBeenCalledWith(expect.anything(), "search_places", expect.anything());
  });

  it("tells an overloaded server in the language of the page, and calls it again by itself, then by its button", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      const overloaded = (retryAfterSeconds?: number): CallToolResult => ({
        content: [{ type: "text", text: "Transitous servers overloaded, they asked to slow down: retry in 3 s" }],
        isError: true,
        _meta: { unavailable: { server: "Transitous", retryAfterSeconds } },
      });
      mocks.callTool.mockResolvedValueOnce(overloaded(3)).mockResolvedValueOnce(overloaded()).mockResolvedValueOnce(overloaded()).mockResolvedValue(result("journeys"));
      open("/v/journey?from=Lyon&to=Paris");

      expect(await screen.findByText("The Transitous servers are overloaded: retry in a moment.")).toBeDefined();
      expect(screen.getByText("New try in 3 s…")).toBeDefined();
      expect(screen.queryByText(/asked to slow down/)).toBeNull();

      // after the time asked, then the default one
      await act(async () => vi.advanceTimersByTimeAsync(3000));
      await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
      expect(await screen.findByText("New try in 10 s…")).toBeDefined();
      await act(async () => vi.advanceTimersByTimeAsync(10_000));
      await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(3));

      // no longer by itself
      await screen.findByRole("button", { name: "Retry" });
      expect(screen.queryByText(/New try/)).toBeNull();
      await act(async () => vi.advanceTimersByTimeAsync(30_000));
      expect(mocks.callTool).toHaveBeenCalledTimes(3);
      fireEvent.click(screen.getByRole("button", { name: "Retry" }));
      expect(await screen.findByText(/view of plan_journey/)).toBeDefined();
    } finally {
      vi.useRealTimers();
    }
  });

  it("offers the candidates of an ambiguous place in the language of the page, the view of the one chosen", async () => {
    const ambiguous: CallToolResult = {
      content: [{ type: "text", text: "\"Versailles\" ('from') is ambiguous" }],
      isError: true,
      _meta: {
        ambiguous: {
          input: "Versailles",
          argument: "from",
          candidates: [
            { name: "Versailles", area: "Île-de-France", text: "Versailles, Île-de-France" },
            { name: "Versailles", area: "Kentucky", text: "Versailles, Kentucky", place: "Versailles@38.05,-84.73" },
          ],
        },
      },
    };
    mocks.callTool.mockResolvedValueOnce(ambiguous).mockResolvedValue(result("journeys"));
    openWithForm("/v/journey?from=Versailles&to=Paris");

    expect(await screen.findByText("Several places are named “Versailles”: which one?")).toBeDefined();
    expect(screen.getByText("You can also give it more precisely in the form, e.g. “Versailles, Île-de-France”.")).toBeDefined();
    expect(screen.queryByText(/is ambiguous/)).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: "Versailles, Kentucky" }));
    expect(await screen.findByText(/view of plan_journey/)).toBeDefined();
    // given at its position, its text shown
    expect(mocks.callTool).toHaveBeenLastCalledWith(expect.anything(), "plan_journey", { from: "Versailles@38.05,-84.73", to: "Paris" }, expect.any(AbortSignal));
    expect(new URLSearchParams(window.location.search).get("from")).toBe("Versailles@38.05,-84.73");
    expect(screen.getByLabelText<HTMLInputElement>("From").value).toBe("Versailles, Kentucky");
    expect(document.title).toBe("Journey · Versailles → Paris — Errance");
  });

  it("opens its share panel when asked by the share button of a view, which it hides", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en&share=1");

    expect(await screen.findByText(/view of departures .* on its page/)).toBeDefined();
    expect(screen.getByText("Share").closest("details")?.open).toBe(true);
    // the link shared, without share=1
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/departures?stop=Lyon&lang=en`);
  });

  it("follows the changes of the user in the view in its URL, its form and its share panel, without calling the tool again", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en&share=1");
    await screen.findByText(/view of departures/);

    // the call of the page as the view shows it, with what it resolved (a stop id): not in the URL
    act(() => mocks.onShared!("departures", { stop: "Lyon", language: "en" }, true));
    // a tab chosen by the view: still before the user acts
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", modes: ["RAIL"], via: undefined, pageCursor: undefined, language: "en" }, true));
    expect(window.location.search).toBe("?stop=Lyon&lang=en&share=1");
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/departures?stop=Lyon&lang=en`);

    // a destination chosen in the board
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", modes: ["RAIL"], via: "Grenoble", language: "en" }, false));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&via=Grenoble&lang=en"));
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/departures?stop=Lyon&via=Grenoble&lang=en`);
    expect(screen.getByText("Share").closest("details")?.open).toBe(true);
    expect(mocks.callTool).toHaveBeenCalledOnce();

    // a trip opened from the board: shared, at its own address, the form of the page left as it is
    act(() => mocks.onShared!("trip_details", { tripId: "t1", language: "en" }, false));
    await waitFor(() => expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/trip?tripId=t1&lang=en`));
    expect(window.location.pathname + window.location.search).toBe("/v/trip?tripId=t1&lang=en");
    expect(screen.getByLabelText<HTMLInputElement>("Stop or station").value).toBe("Lyon");
    // a tool without page: nothing shared
    act(() => mocks.onShared!("search_places", { text: "Lyon" }, false));
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/trip?tripId=t1&lang=en`);

    // back to all the destinations: the URL of the page
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", modes: ["RAIL"], language: "en" }, false));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&lang=en"));

    // the form submitted: the board called again
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", modes: ["RAIL"], via: "Grenoble", language: "en" }, false));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&via=Grenoble&lang=en"));
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
    expect(mocks.callTool).toHaveBeenLastCalledWith(expect.anything(), "departures", { stop: "Lyon", via: "Grenoble", language: "en" }, expect.any(AbortSignal));
  });

  it("gives a train opened from a board its address: Back shows the board, as the button of the view", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));
    const entries = window.history.length;

    // the button of the view: the board shown already, not asked again
    act(() => mocks.onShared!("trip_details", { tripId: "t1" }, false));
    expect(window.location.pathname + window.location.search).toBe("/v/trip?tripId=t1&lang=en");
    expect(window.history.length).toBe(entries + 1);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, false));
    await waitFor(() => expect(window.location.pathname + window.location.search).toBe("/v/departures?stop=Lyon&lang=en"));
    expect(mocks.callTool).toHaveBeenCalledOnce();

    // another train, then Back in the browser: the board asked again
    act(() => mocks.onShared!("trip_details", { tripId: "t2" }, false));
    expect(window.location.search).toBe("?tripId=t2&lang=en");
    act(() => window.history.back());
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
    expect(window.location.pathname + window.location.search).toBe("/v/departures?stop=Lyon&lang=en");
    expect(mocks.callTool).toHaveBeenLastCalledWith(expect.anything(), "departures", { stop: "Lyon", language: "en" }, expect.any(AbortSignal));
  });

  it("shares a view opened from the view without the position of the user, and the page when nothing is left", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en&share=1");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));

    act(() => mocks.onShared!("trip_details", { tripId: "t1", position: "45.76,4.86", minLat: 45 }, false));
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/trip?tripId=t1&lang=en`);
    act(() => mocks.onShared!("trip_details", { position: "45.76,4.86" }, false));
    expect(screen.getByLabelText<HTMLInputElement>("Link").value).toBe(`${window.location.origin}/v/departures?stop=Lyon&lang=en`);
  });

  it("takes the first call told by the view as the one of the page, the resolved arguments out of the URL", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);

    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", modes: ["RAIL"] }, false));
    expect(window.location.search).toBe("?stop=Lyon&lang=en");
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", modes: ["RAIL"], via: "Grenoble" }, false));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&via=Grenoble&lang=en"));
  });

  it("shares the itinerary chosen in a journey, in its URL and its images, given to the view and not to the tool", async () => {
    mocks.callTool.mockResolvedValue(result("journeys"));
    openWithForm("/v/journey?from=Paris&to=Avignon&lang=en");
    await screen.findByText(/view of plan_journey/);

    act(() => mocks.onShared!("plan_journey", { from: "Paris", to: "Avignon" }, true));
    // the second itinerary chosen by the user
    act(() => mocks.onShared!("plan_journey", { from: "Paris", to: "Avignon", itinerary: "2" }, false));
    await waitFor(() => expect(window.location.search).toBe("?from=Paris&to=Avignon&itinerary=2&lang=en"));
    fireEvent.click(screen.getByText("Share"));
    expect(screen.getByText("Image (whole board)").getAttribute("href")).toBe(
      `${window.location.origin}/img/journey.png?from=Paris&to=Avignon&itinerary=2&lang=en&layout=full`,
    );
    expect(mocks.callTool).toHaveBeenCalledOnce();

    // the link opened: the view selects it, the tool is called without it
    cleanup();
    mocks.callTool.mockClear();
    openWithForm("/v/journey?from=Paris&to=Avignon&itinerary=WALK");
    expect(await screen.findByText(/view of plan_journey .*"itinerary":"WALK"/)).toBeDefined();
    expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "plan_journey", { from: "Paris", to: "Avignon" }, expect.any(AbortSignal));
  });

  it("leaves out the itinerary chosen in a journey when the user searches another one, not when the same one is refreshed", async () => {
    mocks.callTool.mockResolvedValue(result("journeys"));
    openWithForm("/v/journey?from=Paris&to=Avignon&itinerary=WALK&lang=en");
    await screen.findByText(/view of plan_journey/);

    // the same search: refreshed, the itinerary kept
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
    expect(window.location.search).toBe("?from=Paris&to=Avignon&itinerary=WALK&lang=en");

    fireEvent.change(screen.getByLabelText<HTMLInputElement>("To"), { target: { value: "Dijon" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(window.location.search).toBe("?from=Paris&to=Dijon&lang=en"));
  });

  it("keeps what the user typed in the form, not submitted, when the URL follows the view", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));

    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Grenoble" } });
    act(() => mocks.onShared!("departures", { stop: "Lyon", arriveBy: true }, false));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&arriveBy=true&lang=en"));
    expect(screen.getByLabelText<HTMLInputElement>("Stop or station").value).toBe("Grenoble");
    expect(screen.getByRole<HTMLInputElement>("checkbox", { name: "Arrivals" }).checked).toBe(true);
  });

  it("does not follow the view of a call no longer asked, while the next one is loading", async () => {
    mocks.callTool.mockResolvedValueOnce(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));

    let answer: (value: CallToolResult) => void = () => undefined;
    mocks.callTool.mockReturnValueOnce(new Promise<CallToolResult>((resolve) => (answer = resolve)));
    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Grenoble" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
    expect(window.location.search).toBe("?stop=Grenoble&lang=en");

    // a destination chosen in the board of Lyon, still shown
    act(() => mocks.onShared!("departures", { stop: "Lyon", via: "Marseille" }, false));
    expect(window.location.search).toBe("?stop=Grenoble&lang=en");
    await act(async () => answer(result("2 departures")));
    expect(screen.getByLabelText<HTMLInputElement>("Stop or station").value).toBe("Grenoble");
  });

  it("follows two changes of the view told before the page is drawn again", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));

    act(() => {
      mocks.onShared!("departures", { stop: "Lyon", via: "Grenoble" }, false);
      mocks.onShared!("departures", { stop: "Lyon" }, false);
    });
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&lang=en"));
  });

  it("does not follow the view while the board is refreshed with the same arguments", async () => {
    mocks.callTool.mockResolvedValueOnce(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));

    let answer: (value: CallToolResult) => void = () => undefined;
    mocks.callTool.mockReturnValueOnce(new Promise<CallToolResult>((resolve) => (answer = resolve)));
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));

    act(() => mocks.onShared!("departures", { stop: "Lyon", via: "Grenoble" }, false));
    expect(window.location.search).toBe("?stop=Lyon&lang=en");
    await act(async () => answer(result("2 departures")));
  });

  it("follows the view on the dev server without calling the tool again", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/viewer.html?view=departures&stop=Lyon&lang=en");
    await screen.findByText(/view of departures/);
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));

    act(() => mocks.onShared!("departures", { stop: "Lyon", via: "Grenoble" }, false));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon&via=Grenoble&lang=en&view=departures"));
    expect(mocks.callTool).toHaveBeenCalledOnce();
  });

  it("asks the text of the image again only when the link of the panel changes", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en&share=1");
    await screen.findByText(/view of departures/);
    await waitFor(() => expect(fetch).toHaveBeenCalledOnce());

    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1" }, true));
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", position: "45.7,4.8" }, false));
    act(() => mocks.onShared!("departures", { stop: "Lyon", stopId: "s1", via: "Grenoble" }, false));
    await waitFor(() => expect(fetch).toHaveBeenCalledTimes(2));
    expect(vi.mocked(fetch).mock.calls[1][0].toString()).toContain("via=Grenoble");
  });

  it("hides its form and options, the view only, until the view asks for the form again, without calling the tool again", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&share=1");
    await screen.findByText(/view of departures/);

    // still hidden when the page is loaded again
    fireEvent.click(screen.getByRole("button", { name: "Hide the form" }));
    expect(window.location.search).toBe("?stop=Lyon&share=1&form=0");
    expect(screen.getByText(/without its form/)).toBeDefined();
    expect(screen.getByRole("main").textContent).toContain("without its form");
    expect(screen.queryByLabelText("Stop or station")).toBeNull();
    expect(screen.queryByText("Share")).toBeNull();
    expect(screen.queryByRole("navigation")).toBeNull();

    // the URL followed by the view keeps the page without its form
    act(() => mocks.onShared!("departures", { stop: "Lyon" }, true));
    act(() => mocks.onShared!("departures", { stop: "Lyon", via: "Grenoble" }, false));
    expect(new URLSearchParams(window.location.search).get("form")).toBe("0");

    act(() => mocks.onShowForm!());
    expect(window.location.search).toBe("?stop=Lyon&via=Grenoble");
    expect(screen.getByLabelText<HTMLInputElement>("Stop or station").value).toBe("Lyon");
    expect(screen.queryByText(/without its form/)).toBeNull();
    expect(mocks.callTool).toHaveBeenCalledTimes(1);
  });

  it("shows the result of a search of its URL without its form, which stays once shown, out of its URL", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon");
    expect(await screen.findByText(/without its form/)).toBeDefined();
    expect(screen.queryByRole("navigation")).toBeNull();

    act(() => mocks.onShowForm!());
    expect(window.location.search).toBe("?stop=Lyon");
    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Lille" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await screen.findByText(/view of departures .*Lille/);
    expect(window.location.search).toBe("?stop=Lille");
    expect(screen.getByLabelText("Stop or station")).toBeDefined();

    fireEvent.click(screen.getByRole("button", { name: "Hide the form" }));
    expect(window.location.search).toBe("?stop=Lille");
    expect(screen.queryByLabelText("Stop or station")).toBeNull();
    expect(mocks.callTool).toHaveBeenCalledTimes(2);
  });

  it("keeps its form after a search made with it, on a page opened without search or shown by an error", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures");
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));
    const search = async (stop: string) => {
      fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: stop } });
      fireEvent.submit(screen.getByText("Show").closest("form")!);
      await screen.findByText(/view of departures/);
      expect(window.location.search).toBe(`?stop=${stop}`);
      expect(screen.getByLabelText("Stop or station")).toBeDefined();
    };
    await search("Lyon");
    cleanup();

    mocks.callTool.mockResolvedValueOnce({ ...result("No stop found"), isError: true });
    open("/v/departures?stop=Nowhere&form=0");
    await screen.findByText("No stop found");
    await search("Lille");
  });

  it("opens without its form when asked by its URL, the form shown with an error of the tool", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&form=0");
    expect(await screen.findByText(/without its form/)).toBeDefined();
    expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "departures", { stop: "Lyon", language: "en" }, expect.any(AbortSignal));
    expect(screen.queryByLabelText("Stop or station")).toBeNull();
    cleanup();

    mocks.callTool.mockResolvedValue({ ...result("No stop found"), isError: true });
    open("/v/departures?stop=Nowhere&form=0");
    expect(await screen.findByText("No stop found")).toBeDefined();
    expect(screen.getByLabelText("Stop or station")).toBeDefined();
  });

  it("applies the changes of the user to the arguments of the page", () => {
    // another tab of a station: its modes are those of the whole station
    expect(withChanges({ stop: "Lyon" }, { stop: "Lyon", station: true, modes: ["RAIL"] }, { stop: "Lyon", station: true, modes: ["BUS"] })).toEqual({ stop: "Lyon", station: true, modes: ["BUS"] });
    // a place chosen as coordinates (a point of a map): the page keeps its own
    expect(withChanges({ place: "Paris" }, { place: "Paris" }, { place: "48.85,2.35" })).toEqual({ place: "Paris" });
    expect(withChanges({ stop: "Lyon" }, { stop: "Lyon", stopId: "s1" }, { stop: "Lyon", stopId: "s1", via: "Grenoble" })).toEqual({ stop: "Lyon", via: "Grenoble" });
    expect(withChanges({ stop: "Lyon", via: "Grenoble" }, { stop: "Lyon", via: "Grenoble" }, { stop: "Lyon", via: undefined })).toEqual({ stop: "Lyon" });
    // the bounds of a map moved: not shared
    expect(withChanges({ place: "Paris" }, { place: "Paris" }, { place: "Paris", minLat: 48.8 })).toEqual({ place: "Paris" });
    expect(withChanges({ place: "Paris", providers: ["a", "b"] }, { place: "Paris", providers: ["a", "b"] }, { place: "Paris", providers: ["a", "b"] })).toEqual({ place: "Paris", providers: ["a", "b"] });
  });

  it("calls the tool with the stop id instead of the stop name", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stopId=s1");
    expect(await screen.findByText(/view of departures/)).toBeDefined();
    expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "departures", { stopId: "s1", language: "en" }, expect.any(AbortSignal));
  });

  it("shows the form only without the required arguments, then calls the tool with those submitted", async () => {
    mocks.callTool.mockResolvedValue(result("journeys"));
    open("/v/journey?from=Paris");

    expect(await screen.findByText("Fill in the form to show the view: its address can then be shared.")).toBeDefined();
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));
    expect(mocks.callTool).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("To"), { target: { value: "Lyon" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);

    expect(await screen.findByText(/view of plan_journey/)).toBeDefined();
    expect(window.location.pathname + window.location.search).toBe("/v/journey?from=Paris&to=Lyon");
    expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "plan_journey", { from: "Paris", to: "Lyon" }, expect.any(AbortSignal));
  });

  it("replaces the alternatives of a field by its submitted value", async () => {
    mocks.callTool.mockResolvedValue(result("departures"));
    openWithForm("/v/departures?stopId=s1");
    await screen.findByText(/view of departures/);
    // the stop id stands for the stop: its field can stay empty
    expect(screen.getByLabelText<HTMLInputElement>("Stop or station").required).toBe(false);

    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Lyon" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);

    await waitFor(() => expect(window.location.search).toBe("?stop=Lyon"));
  });

  it("suggests the places matching a typed text", async () => {
    mocks.callTool.mockImplementation((_mcp, name: string) =>
      Promise.resolve(name === "search_places" ? { content: [], structuredContent: { matches: [{ name: "Lyon Part-Dieu", type: "STOP", modes: ["SUBWAY", "BUS"] }, { name: "Lyon", type: "PLACE" }] } } : result("x")),
    );
    const { container } = open("/v/departures");
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));

    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Lyo" } });
    await waitFor(() => expect(suggested()).toHaveLength(2), { timeout: 2000 });
    // the stops only: the field of the departures is a stop (the railway stations of a city first, by the server)
    expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "search_places", { text: "Lyo", limit: 6, language: "en", types: ["STOP"] });
    // the type of each place by its icon, in its tooltip and the name of its option
    expect(screen.getByRole("option", { name: "Lyon Part-Dieu, Stop · Metro, Bus" }).querySelector("[title]")?.getAttribute("title")).toBe("Stop · Metro, Bus");
    expect(screen.getByRole("option", { name: "Lyon, City or place" })).toBeTruthy();

    // too short: no suggestion
    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Ly" } });
    await waitFor(() => expect(suggested()).toHaveLength(0));
    expect(container.querySelector("datalist")).toBeNull();
  });

  it("suggests all the types of places for the other place fields", async () => {
    mocks.callTool.mockImplementation((_mcp, name: string) =>
      Promise.resolve(name === "search_places" ? { content: [], structuredContent: { matches: [{ name: "Lyon", type: "PLACE" }] } } : result("x")),
    );
    open("/v/journey");
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));

    fireEvent.change(screen.getByLabelText("From"), { target: { value: "Lyon" } });
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "search_places", { text: "Lyon", limit: 6, language: "en" }), { timeout: 2000 });
  });

  it("gives the suggested place chosen at its position, its text kept in the form, the text typed after as typed", async () => {
    // "Lyon, Auvergne-Rhône-Alpes" searched again: Lyon taken as the area by the geocoder, the region as the name
    mocks.callTool.mockImplementation((_mcp, name: string) =>
      Promise.resolve(
        name === "search_places"
          ? { content: [], structuredContent: { matches: [{ name: "Lyon", area: "Auvergne-Rhône-Alpes", lat: 45.757814, lon: 4.832011, type: "PLACE" }, { name: "Lyon", area: "Achicourt", lat: 50.27, lon: 2.75, type: "STOP" }] } }
          : result("x"),
      ),
    );
    open("/v/departures");
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));
    const input = screen.getByRole<HTMLInputElement>("combobox", { name: "Stop or station" });

    fireEvent.change(input, { target: { value: "Lyon" } });
    await waitFor(() => expect(suggested()).toHaveLength(2), { timeout: 2000 });
    fireEvent.mouseDown(screen.getByRole("option", { name: "Lyon, Auvergne-Rhône-Alpes, City or place" }));
    fireEvent.submit(screen.getByText("Show").closest("form")!);

    await waitFor(() => expect(mocks.callTool).toHaveBeenLastCalledWith(expect.anything(), "departures", { stop: "Lyon@45.75781,4.83201", language: "en" }, expect.any(AbortSignal)));
    await screen.findByText(/view of departures/);
    const field = () => screen.getByRole<HTMLInputElement>("combobox", { name: "Stop or station" });
    expect(new URLSearchParams(window.location.search).get("stop")).toBe("Lyon@45.75781,4.83201");
    expect(field().value).toBe("Lyon, Auvergne-Rhône-Alpes");
    expect(document.title).toBe("Departures · Lyon — Errance");

    // unchanged: the same place, refreshed
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    expect(new URLSearchParams(window.location.search).get("stop")).toBe("Lyon@45.75781,4.83201");
    await screen.findByText(/view of departures/);

    // the text changed: searched as typed
    fireEvent.change(field(), { target: { value: "Lyon, Rhône" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    expect(new URLSearchParams(window.location.search).get("stop")).toBe("Lyon, Rhône");
  });

  it("shows a place of the URL given at its position by its name", async () => {
    mocks.callTool.mockResolvedValue(result("board"));
    openWithForm("/v/departures?stop=Lyon%4045.75781%2C4.83201");

    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "departures", { stop: "Lyon@45.75781,4.83201", language: "en" }, expect.any(AbortSignal)));
    expect((await screen.findByRole<HTMLInputElement>("combobox", { name: "Stop or station" })).value).toBe("Lyon");
  });

  it("leaves the destination of a board out of the search of another stop, not of another time", async () => {
    mocks.callTool.mockResolvedValue(result("departures"));
    openWithForm("/v/departures?stop=Lille&via=Dunkerque");
    await screen.findByText(/view of departures/);

    fireEvent.change(screen.getByLabelText("Date and time"), { target: { value: "2026-12-24" } });
    fireEvent.change(screen.getByLabelText("hour"), { target: { value: "14:00" } });
    fireEvent.click(screen.getByText("Show"));
    await waitFor(() => expect(window.location.search).toBe("?stop=Lille&via=Dunkerque&time=2026-12-24T14%3A00"));

    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Marseille" } });
    fireEvent.click(screen.getByText("Show"));
    await waitFor(() => expect(window.location.search).toBe("?stop=Marseille&time=2026-12-24T14%3A00"));
  });

  it("closes the suggestions when the typed text is submitted by Enter", async () => {
    mocks.callTool.mockImplementation((_mcp: unknown, name: string) =>
      Promise.resolve(name === "search_places" ? { content: [], structuredContent: { matches: [{ name: "Nice-Ville" }] } } : result("departures")),
    );
    open("/v/departures");
    const input = screen.getByLabelText<HTMLInputElement>("Stop or station");
    await waitFor(() => expect(mocks.connectMcp).toHaveBeenCalled());
    fireEvent.change(input, { target: { value: "Nice" } });
    await waitFor(() => expect(suggested()).toHaveLength(1), { timeout: 2000 });

    fireEvent.keyDown(input, { key: "Enter" });
    expect(suggested()).toHaveLength(0);
    expect(document.querySelector<HTMLElement>("#field-stop-list")!.hidden).toBe(true);
  });

  it("suggests the places of a name of two ideograms, not of two Latin letters", async () => {
    mocks.callTool.mockResolvedValue({ content: [], structuredContent: { matches: [{ name: "東京" }] } });
    open("/v/departures");
    const input = screen.getByLabelText<HTMLInputElement>("Stop or station");
    await waitFor(() => expect(mocks.connectMcp).toHaveBeenCalled());
    fireEvent.change(input, { target: { value: "東京" } });
    await waitFor(() => expect(suggested()).toHaveLength(1), { timeout: 2000 });

    fireEvent.change(input, { target: { value: "To" } });
    await waitFor(() => expect(suggested()).toHaveLength(0));
  });

  it("chooses a suggested place by the keyboard, not submitting the form", async () => {
    mocks.callTool.mockImplementation((_mcp, name: string) =>
      Promise.resolve(name === "search_places" ? { content: [], structuredContent: { matches: [{ name: "Lyon Part-Dieu" }, { name: "Lyon Perrache" }] } } : result("x")),
    );
    open("/v/departures");
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));
    const input = screen.getByRole<HTMLInputElement>("combobox", { name: "Stop or station" });

    fireEvent.change(input, { target: { value: "Lyon P" } });
    await waitFor(() => expect(suggested()).toHaveLength(2), { timeout: 2000 });
    fireEvent.keyDown(input, { key: "ArrowDown" });
    fireEvent.keyDown(input, { key: "ArrowDown" });
    expect(input.getAttribute("aria-activedescendant")).toBe("field-stop-option-1");
    fireEvent.keyDown(input, { key: "Enter" });

    expect(input.value).toBe("Lyon Perrache");
    expect(suggested()).toHaveLength(0);
    expect(window.location.search).toBe("");
  });

  it("does not show the result of a call replaced by the opening of another view", async () => {
    let finish: (value: CallToolResult) => void = () => undefined;
    mocks.callTool.mockImplementationOnce(() => new Promise<CallToolResult>((resolve) => (finish = resolve)));
    open("/v/departures?stop=Lyon&form=1");
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(1));
    const signal = mocks.callTool.mock.calls[0][3] as AbortSignal;

    fireEvent.click(screen.getByRole("button", { name: "Journey" }));
    expect(window.location.pathname).toBe("/v/journey");
    expect(signal.aborted).toBe(true);
    finish(result("late departures"));

    expect(await screen.findByText("Fill in the form to show the view: its address can then be shared.")).toBeDefined();
    expect(screen.queryByText(/view of departures/)).toBeNull();
  });

  it("refreshes the view when the form is submitted unchanged", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon");
    await screen.findByText(/view of departures/);

    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledTimes(2));
    expect(window.location.search).toBe("?stop=Lyon");
  });

  it("shows the time of the URL in the form, and keeps it with its offset when unchanged", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&time=2026-12-24T18:00:00%2B01:00");
    await screen.findByText(/view of departures/);
    expect(screen.getByLabelText<HTMLInputElement>("Date and time").value).toBe("2026-12-24");
    expect(screen.getByLabelText<HTMLInputElement>("hour").value).toBe("18:00");

    fireEvent.change(screen.getByLabelText("Stop or station"), { target: { value: "Grenoble" } });
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(new URLSearchParams(window.location.search).get("time")).toBe("2026-12-24T18:00:00+01:00"));
    expect(new URLSearchParams(window.location.search).get("stop")).toBe("Grenoble");
  });

  it("takes a day chosen without its time at the current time", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon");
    await screen.findByText(/view of departures/);
    const date = screen.getByLabelText<HTMLInputElement>("Date and time");
    const time = screen.getByLabelText<HTMLInputElement>("hour");

    fireEvent.change(date, { target: { value: "2027-03-05" } });
    expect(time.value).toMatch(/^\d\d:\d\d$/);
    // emptied, it stays so while the field is edited, then the current time again
    fireEvent.change(time, { target: { value: "" } });
    expect(time.value).toBe("");
    fireEvent.blur(time);
    expect(time.value).toMatch(/^\d\d:\d\d$/);
    const chosen = time.value;
    fireEvent.submit(screen.getByText("Show").closest("form")!);
    await waitFor(() => expect(new URLSearchParams(window.location.search).get("time")).toBe(`2027-03-05T${chosen}`));
  });

  it("takes a time chosen without its day today, and no time once the day is emptied", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon");
    await screen.findByText(/view of departures/);
    const date = screen.getByLabelText<HTMLInputElement>("Date and time");
    const time = screen.getByLabelText<HTMLInputElement>("hour");

    fireEvent.change(time, { target: { value: "08:30" } });
    expect(date.value).toMatch(/^\d{4}-\d\d-\d\d$/);
    expect(time.value).toBe("08:30");
    fireEvent.change(date, { target: { value: "" } });
    expect(time.value).toBe("08:30");
    fireEvent.blur(date);
    expect(time.value).toBe("");
  });

  it("keeps what was typed before the server connected", async () => {
    let connect: (server: unknown) => void = () => undefined;
    mocks.connectMcp.mockReturnValue(new Promise((resolve) => (connect = resolve)));
    mocks.callTool.mockResolvedValue(result("journeys"));
    open("/v/journey");

    fireEvent.change(screen.getByLabelText("From"), { target: { value: "Paris" } });
    connect({ client: {}, instructions: "", tools: TOOLS, resources: new Map() });
    await waitFor(() => expect((screen.getByText("Show") as HTMLButtonElement).disabled).toBe(false));
    expect(screen.getByLabelText<HTMLInputElement>("From").value).toBe("Paris");
  });

  it("does not show the result of another view after the back button of the browser", async () => {
    mocks.callTool.mockImplementation((_mcp, name: string) =>
      name === "plan_journey" ? Promise.resolve(result("journeys")) : new Promise<CallToolResult>(() => undefined),
    );
    open("/v/journey?from=Paris&to=Lyon");
    expect(await screen.findByText(/view of plan_journey/)).toBeDefined();

    window.history.pushState(null, "", "/v/departures?stop=Lyon");
    fireEvent.popState(window);

    await waitFor(() => expect(mocks.callTool).toHaveBeenCalledWith(expect.anything(), "departures", expect.anything(), expect.anything()));
    expect(screen.queryByText(/view of/)).toBeNull();
    expect(screen.queryByText("Share")).toBeNull();
  });

  it("shows the error of the tool", async () => {
    mocks.callTool.mockResolvedValue({ content: [{ type: "text", text: "Unknown stop" }], isError: true });
    open("/v/departures?stop=Nowhere");
    expect(await screen.findByText("Unknown stop")).toBeDefined();
    expect(screen.queryByText("Share")).toBeNull();
  });

  it("says when the server is unavailable", async () => {
    mocks.connectMcp.mockRejectedValue(new Error("HTTP 502"));
    open("/v/departures?stop=Lyon");
    expect(await screen.findByText("Server unavailable: HTTP 502")).toBeDefined();
  });

  it("says when the view is unknown", () => {
    open("/v/unknown");
    expect(screen.getByText("Unknown view: unknown")).toBeDefined();
  });

  it("shows the view only when embedded, with a link to its full page", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&embed=1&lang=en");

    // its share button shares its page
    expect(await screen.findByText(/view of departures .* embedded/)).toBeDefined();
    expect(screen.queryByText("Show")).toBeNull();
    expect(screen.getByRole("link", { name: "View on Errance ↗" }).getAttribute("href")).toBe("/v/departures?stop=Lyon&lang=en");
    expect(screen.getByRole("main").textContent).toContain("embedded");
  });

  it("shows a loader while it connects to the server and calls the tool, not the hint of its form", async () => {
    let connected!: (server: unknown) => void;
    mocks.connectMcp.mockReturnValue(new Promise((resolve) => (connected = resolve)));
    let answer!: (result: CallToolResult) => void;
    // the page as soon as the tool is called (a microtask later): no rendering without the loader between the
    // connection and the call, which showed the hint of the form for an instant
    let loaderAtCall: boolean | undefined;
    let hintAtCall: boolean | undefined;
    mocks.callTool.mockImplementation(() => {
      void Promise.resolve().then(() => {
        loaderAtCall = screen.queryByRole("status", { name: "Loading…" }) !== null;
        hintAtCall = screen.queryByText(/Fill in the form/) !== null;
      });
      return new Promise((resolve) => (answer = resolve));
    });
    open("/v/departures?stop=Lyon&lang=en");

    expect(screen.getByRole("status", { name: "Loading…" })).toBeDefined();
    expect(screen.queryByText(/Fill in the form/)).toBeNull();
    connected({ client: {}, instructions: "", tools: TOOLS, resources: new Map() });
    await waitFor(() => expect(loaderAtCall).toBeDefined());
    expect(loaderAtCall).toBe(true);
    expect(hintAtCall).toBe(false);
    expect(screen.getByRole("status", { name: "Loading…" })).toBeDefined();
    answer(result("3 departures"));
    expect(await screen.findByText(/view of departures/)).toBeDefined();
    expect(screen.queryByRole("status", { name: "Loading…" })).toBeNull();
  });

  it("loads the view while the tool runs, the same one given the result, removed by an error", async () => {
    let answer: (value: CallToolResult) => void = () => undefined;
    mocks.callTool.mockImplementation(() => new Promise<CallToolResult>((resolve) => (answer = resolve)));
    const before = mocks.viewsMounted;
    const { unmount } = open("/v/departures?stop=Lyon");
    await waitFor(() => expect(mocks.viewsMounted).toBe(before + 1));
    expect(screen.queryByText(/view of/)).toBeNull();
    await act(async () => answer(result("12:04")));
    expect(screen.getByText(/view of departures/)).toBeDefined();
    expect(mocks.viewsMounted).toBe(before + 1);
    unmount();

    open("/v/departures?stop=Nowhere");
    await waitFor(() => expect(mocks.viewsMounted).toBe(before + 2));
    await act(async () => answer({ ...result("No stop"), isError: true }));
    expect(screen.queryByText(/view of/)).toBeNull();
    expect(screen.getByText("No stop")).toBeDefined();
  });

  it("shows no loader without the arguments its tool needs", async () => {
    mocks.connectMcp.mockReturnValue(new Promise(() => undefined));
    open("/v/journey?from=Paris");
    expect(screen.queryByRole("status")).toBeNull();
    expect(screen.getByText(/Fill in the form/)).toBeDefined();
  });

  it("credits the source of the data of an embedded view, Transitous linked to its sources", async () => {
    const tools = new Map(TOOLS).set("server_info", tool("server_info", {}));
    mocks.connectMcp.mockResolvedValue({ client: {}, instructions: "", tools, resources: new Map() });
    mocks.callTool.mockImplementation((_mcp: unknown, name: string) =>
      Promise.resolve(name === "server_info" ? { content: [{ type: "text", text: '{"baseUrl":"https://api.transitous.org/"}' }] } : result("3 departures")),
    );
    open("/v/departures?stop=Lyon&embed=1&lang=en");

    const data = await screen.findByRole("link", { name: "Data Transitous" });
    expect(data.getAttribute("href")).toBe(TRANSITOUS_SOURCES);
    expect(screen.getByRole("link", { name: "View on Errance ↗" })).toBeDefined();
  });

  it("asks the source of the data only for an embedded view", async () => {
    const tools = new Map(TOOLS).set("server_info", tool("server_info", {}));
    mocks.connectMcp.mockResolvedValue({ client: {}, instructions: "", tools, resources: new Map() });
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/v/departures?stop=Lyon&lang=en");

    expect(await screen.findByText(/view of departures/)).toBeDefined();
    expect(mocks.callTool).not.toHaveBeenCalledWith(expect.anything(), "server_info", expect.anything());
  });

  it("links the page telling how to embed a view from its share panel", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    openWithForm("/v/departures?stop=Lyon&lang=en");

    expect(await screen.findByText(/view of departures/)).toBeDefined();
    expect(screen.getByRole("link", { name: "How to embed it?" }).getAttribute("href")).toBe("/v/embed?lang=en");
  });

  it("opens a view of the dev server from viewer.html", async () => {
    mocks.callTool.mockResolvedValue(result("3 departures"));
    open("/viewer.html?view=departures&stop=Lyon&embed=1");
    expect(await screen.findByText(/view of departures/)).toBeDefined();
    expect(screen.getByRole("link", { name: "View on Errance ↗" }).getAttribute("href")).toBe("/viewer.html?view=departures&stop=Lyon");
  });
});

describe("parentOrigin", () => {
  afterEach(() => {
    Object.defineProperty(document, "referrer", { value: "", configurable: true });
  });

  it("is the origin of the referrer, without one null", () => {
    expect(parentOrigin()).toBeNull();
    Object.defineProperty(document, "referrer", { value: "https://blog.example/post?id=1", configurable: true });
    expect(parentOrigin()).toBe("https://blog.example");
    Object.defineProperty(document, "referrer", { value: "not a url", configurable: true });
    expect(parentOrigin()).toBeNull();
    // a sandboxed page: an opaque origin
    Object.defineProperty(document, "referrer", { value: "about:blank", configurable: true });
    expect(parentOrigin()).toBeNull();
  });
});

describe("suggestions", () => {
  it("tells the places of the same name by their area, the others by their name", () => {
    expect(
      suggestions([
        { name: "Versailles", area: "Île-de-France" },
        { name: "Versailles", area: "Kentucky" },
        { name: "Versailles", area: "Kentucky" },
        { name: "Versailles Chantiers", area: "Versailles" },
        { name: "Lyon", area: "Lyon" },
      ]),
    ).toEqual([
      { value: "Versailles, Île-de-France" },
      { value: "Versailles, Kentucky" },
      { value: "Versailles Chantiers", label: "Versailles" },
      { value: "Lyon", label: undefined },
    ]);
  });

  it("gives each place at its position, when known", () => {
    expect(suggestions([{ name: "Lyon", area: "Auvergne-Rhône-Alpes", lat: 45.757814, lon: 4.832011 }, { name: "Paris" }])).toEqual([
      { value: "Lyon", label: "Auvergne-Rhône-Alpes", place: "Lyon@45.75781,4.83201" },
      { value: "Paris" },
    ]);
  });

  it("keeps the type and the modes of the places", () => {
    expect(suggestions([{ name: "Versailles", area: "Nozay", type: "STOP", modes: ["BUS"] }, { name: "Paris", type: "PLACE", modes: [] }])).toEqual([
      { value: "Versailles", label: "Nozay", type: "STOP", modes: ["BUS"] },
      { value: "Paris", type: "PLACE" },
    ]);
  });

  it("names the type of a place, with the modes of a stop", () => {
    expect(typeName({ value: "Gare", type: "STOP", modes: ["REGIONAL_RAIL", "REGIONAL_FAST_RAIL", "BUS"] })).toBe("Stop · Regional, Bus");
    expect(typeName({ value: "Rue", type: "ADDRESS" })).toBe("Address");
    expect(typeName({ value: "?" })).toBeUndefined();
  });
});

describe("dataSource", () => {
  it("is Transitous, linked to its sources, for its servers, else the host of the MOTIS server", () => {
    expect(dataSource("https://api.transitous.org/")).toEqual({ name: "Transitous", url: TRANSITOUS_SOURCES });
    expect(dataSource("https://motis.example.org:8080/api")).toEqual({ name: "motis.example.org" });
    expect(dataSource("not a url")).toBeNull();
    expect(dataSource(undefined)).toBeNull();
  });
});
