import { describe, expect, it, vi } from "vitest";
import { $, FakeApp, fixture, loadApp } from "./test/host";
import { viewOf } from "./shared/app";

describe("page of the tools", () => {
  it("loads the view of the tool of the host context, which renders the result received meanwhile", async () => {
    FakeApp.nextTool = "explore_area";
    const app = await loadApp();
    await app.toolResult({ place: "45.7605,4.8597" }, fixture("area"));

    await vi.waitFor(() => expect($("#subtitle").textContent).toBe("12 stops · 4 routes"));
    expect($("#title").textContent).toBe("45.7605,4.8597 (0.5 km)");
    expect($("#title").dataset.i18n).toBe("explorer.title");
    // one App for the page and its view
    expect(FakeApp.last).toBe(app);
    expect(app.connect).toHaveBeenCalledTimes(1);
  });

  it("loads the view of the kind of the result when the host does not give the tool", async () => {
    const app = await loadApp();
    await app.toolResult({ place: "Paris" }, fixture("rentals"));

    await vi.waitFor(() => expect($("#title").dataset.i18n).toBe("rentals.title"));
    await vi.waitFor(() => expect($("#status").hidden).toBe(true));
  });

  it("shows a failure of an unknown tool without a view", async () => {
    const app = await loadApp();
    app.ontoolresult?.({ content: [{ type: "text", text: "MOTIS error: down" }], isError: true });

    expect($("#status").textContent).toBe("The request failed (MOTIS error: down)");
    expect($("#title").textContent).toBe("MOTIS");
  });

  it("chooses the view of each tool, else of the kind of its result", () => {
    expect(viewOf("trip_details", undefined)).toBe("departures");
    expect(viewOf("plan_journey", "rentals")).toBe("itinerary");
    expect(viewOf(undefined, "routeDetails")).toBe("explorer");
    expect(viewOf("search_places", "journey")).toBe("itinerary");
    expect(viewOf(undefined, undefined)).toBeUndefined();
  });
});
