import { describe, expect, it } from "vitest";
import type { Tool } from "@modelcontextprotocol/client";
import { VIEWS, complete, imageUrl, permalink, toolArguments, viewName, viewOfTool } from "./views";

const departures: Tool = {
  name: "departures",
  inputSchema: {
    type: "object",
    properties: {
      stop: { type: "string" },
      count: { type: "integer" },
      arriveBy: { type: "boolean" },
      modes: { type: "array", items: { type: "string" } },
      radiusKm: { type: "number" },
      language: { type: "string" },
    },
  },
};

describe("views without an assistant", () => {
  it("types the arguments of the URL by the input schema of the tool, without those of the page", () => {
    const params = new URLSearchParams("stop=Lyon%20Part-Dieu&count=3&arriveBy=true&modes=TRAM,BUS&radiusKm=0.5&lang=fr&embed=1&unknown=x&time=");
    expect(toolArguments(departures, params)).toEqual({ stop: "Lyon Part-Dieu", count: 3, arriveBy: true, modes: ["TRAM", "BUS"], radiusKm: 0.5 });
  });

  it("calls the tool only with its required arguments", () => {
    expect(complete(VIEWS.departures, departures, {})).toBe(false);
    expect(complete(VIEWS.departures, departures, { stop: "Lyon" })).toBe(true);
    // a trip: any argument given by the link that opened it
    const trip: Tool = { name: "trip_details", inputSchema: { type: "object", properties: { tripId: { type: "string" } } } };
    expect(complete(VIEWS.trip, trip, {})).toBe(false);
    expect(complete(VIEWS.trip, trip, { tripId: "t" })).toBe(true);
  });

  it("finds the view of the page and of a tool", () => {
    expect(viewName({ pathname: "/v/journey", search: "" })).toBe("journey");
    expect(viewName({ pathname: "/viewer.html", search: "?view=area" })).toBe("area");
    expect(viewOfTool("plan_journey")).toBe("journey");
    expect(viewOfTool("search_places")).toBeUndefined();
  });

  it("writes the permalink and the image URLs of the arguments", () => {
    const args = { stop: "Lyon Part-Dieu", modes: ["TRAM"], arriveBy: false, time: "2026-12-24T18:00:00Z" };
    expect(permalink("https://e.org", "departures", args, "fr")).toBe(
      "https://e.org/v/departures?stop=Lyon+Part-Dieu&modes=TRAM&time=2026-12-24T18%3A00%3A00Z&lang=fr",
    );
    expect(imageUrl("https://e.org", "departures", args, "card", "fr")).toBe(
      "https://e.org/img/departures.png?stop=Lyon+Part-Dieu&modes=TRAM&lang=fr&at=2026-12-24T18%3A00%3A00Z&layout=card",
    );
    // a local time is not an instant: the image of now
    expect(imageUrl("https://e.org", "departures", { stop: "X", time: "2026-12-24T18:00" }, "full", "en", "txt")).toBe(
      "https://e.org/img/departures.txt?stop=X&lang=en&layout=full",
    );
  });
});
