import { describe, expect, it } from "vitest";
import type { Tool } from "@modelcontextprotocol/client";
import { VIEWS, expectsCall, replacedField, subject, localDateTime, opensWithForm, complete, devLink, imageUrl, permalink, query, shareableArguments, toolArguments, viewName, viewOfTool } from "./views";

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

  it("reads the offset of a date-time written as is in a URL", () => {
    const time: Tool = { name: "departures", inputSchema: { type: "object", properties: { time: { type: "string" } } } };
    expect(toolArguments(time, new URLSearchParams("time=2026-12-24T18:00:00+01:00"))).toEqual({ time: "2026-12-24T18:00:00+01:00" });
    expect(toolArguments(time, new URLSearchParams("time=2026-12-24T18:00-05:00"))).toEqual({ time: "2026-12-24T18:00-05:00" });
    // given twice: the first one, as the form and the title
    expect(toolArguments(departures, new URLSearchParams("stop=Bordeaux&stop=Nantes"))).toEqual({ stop: "Bordeaux" });
  });

  it("shows a date-time of a URL in the date and time field", () => {
    expect(localDateTime("2026-12-24T18:00:00+01:00")).toBe("2026-12-24T18:00");
    expect(localDateTime("2026-12-24T18:00 01:00")).toBe("2026-12-24T18:00");
    expect(localDateTime("2026-12-24T18:05")).toBe("2026-12-24T18:05");
    const instant = new Date("2026-12-24T17:00:00Z");
    expect(localDateTime("2026-12-24T17:00:00Z")).toBe(
      `2026-12-24T${String(instant.getHours()).padStart(2, "0")}:${String(instant.getMinutes()).padStart(2, "0")}`,
    );
    expect(localDateTime("tomorrow")).toBe("");
    expect(localDateTime("not a dateZ")).toBe("");
  });

  it("calls the tool only with its required arguments", () => {
    expect(complete(VIEWS.departures, departures, {})).toBe(false);
    expect(complete(VIEWS.departures, departures, { stop: "Lyon" })).toBe(true);
    // a trip: any argument given by the link that opened it
    const trip: Tool = { name: "trip_details", inputSchema: { type: "object", properties: { tripId: { type: "string" } } } };
    expect(complete(VIEWS.trip, trip, {})).toBe(false);
    expect(complete(VIEWS.trip, trip, { tripId: "t" })).toBe(true);
  });

  it("calls the tool with the alternatives of a required argument", () => {
    expect(complete(VIEWS.departures, departures, { stopId: "id" })).toBe(true);
    const area: Tool = { name: "explore_area", inputSchema: { type: "object", properties: {} } };
    expect(complete(VIEWS.area, area, { minLat: 1, minLon: 2, maxLat: 3 })).toBe(false);
    expect(complete(VIEWS.area, area, { minLat: 1, minLon: 2, maxLat: 3, maxLon: 4 })).toBe(true);
    const journey: Tool = { name: "plan_journey", inputSchema: { type: "object", properties: {}, required: ["to"] } };
    expect(complete(VIEWS.journey, journey, { position: "45.7,4.8" })).toBe(false);
    expect(complete(VIEWS.journey, journey, { position: "45.7,4.8", to: "Lyon" })).toBe(true);
  });

  it("lets a required field empty when one of its alternatives is in the URL", () => {
    const [stop] = VIEWS.departures.fields;
    expect(replacedField(stop, new URLSearchParams("stopId=s1"))).toBe(true);
    expect(replacedField(stop, new URLSearchParams("stopId="))).toBe(false);
    expect(replacedField(VIEWS.area.fields[0], new URLSearchParams("minLat=1&minLon=2&maxLat=3"))).toBe(false);
  });

  it("shares neither the position of the user nor the false arguments, except those true by default", () => {
    expect(shareableArguments({ from: "Lyon", position: "45.7,4.8", to: "Paris" })).toEqual({ from: "Lyon", to: "Paris" });
    expect(shareableArguments({ place: "45.76041, 4.85969", radiusKm: 1 })).toEqual({ radiusKm: 1 });
    expect(shareableArguments({ from: "Paris", to: "Lyon", pageCursor: "c1" })).toEqual({ from: "Paris", to: "Lyon" });
    // bounds drawn around the user
    expect(shareableArguments({ minLat: 48.85, minLon: 2.34, maxLat: 48.86, maxLon: 2.35, withVehicles: false })).toEqual({ withVehicles: false });
    expect(query({ place: "Lyon", withVehicles: false, arriveBy: false }).toString()).toBe("place=Lyon&withVehicles=false");
  });

  it("titles a page with what it shows", () => {
    expect(subject("departures", new URLSearchParams("stop=Lyon"))).toBe("Lyon");
    expect(subject("journey", new URLSearchParams("from=Paris&to=Lyon"))).toBe("Paris → Lyon");
    expect(subject("journey", new URLSearchParams("to=Lyon"))).toBe("Lyon");
    expect(subject("rentals", new URLSearchParams("place=%20"))).toBeUndefined();
    expect(subject("trip", new URLSearchParams("tripId=t"))).toBeUndefined();
  });

  it("finds the view of the page and of a tool", () => {
    expect(viewName({ pathname: "/v/journey", search: "" })).toBe("journey");
    expect(viewName({ pathname: "/v/bot-install/", search: "" })).toBe("bot-install");
    expect(viewName({ pathname: "/v/bot-", search: "" })).toBeUndefined();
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
    expect(devLink("http://localhost:5173", "departures", { stop: "Lyon" }, "fr")).toBe("http://localhost:5173/viewer.html?view=departures&stop=Lyon&lang=fr");
    // a longer board: the first rows the images can draw
    expect(imageUrl("https://e.org", "departures", { stop: "X", count: 50 }, "full", "en")).toBe("https://e.org/img/departures.png?stop=X&count=30&lang=en&layout=full");
    // the itineraries of a journey: 10 at most
    expect(imageUrl("https://e.org", "journey", { from: "A", to: "B", count: 20 }, "full", "en")).toBe("https://e.org/img/journey.png?from=A&to=B&count=10&lang=en&layout=full");
    // the local time of a journey: read by its image in the time zone of its origin
    expect(imageUrl("https://e.org", "journey", { position: "48.87,2.35", to: "B", time: "2026-12-24T18:00", wheelchair: true }, "card", "en")).toBe(
      "https://e.org/img/journey.png?position=48.87%2C2.35&to=B&time=2026-12-24T18%3A00&wheelchair=true&lang=en&layout=card",
    );
    // the local time of a board: read by its image in the time zone of its stop
    expect(imageUrl("https://e.org", "departures", { stop: "X", time: "2026-12-24T18:00" }, "full", "en", "txt")).toBe(
      "https://e.org/img/departures.txt?stop=X&time=2026-12-24T18%3A00&lang=en&layout=full",
    );
    // the dark theme: the image only, its text alternative is the same in both themes
    expect(imageUrl("https://e.org", "departures", { stop: "X" }, "card", "en", "png", "dark")).toBe("https://e.org/img/departures.png?stop=X&lang=en&layout=card&theme=dark");
    expect(imageUrl("https://e.org", "departures", { stop: "X" }, "card", "en", "txt", "dark")).toBe("https://e.org/img/departures.txt?stop=X&lang=en&layout=card");
  });
});

describe("opensWithForm", () => {
  const opens = (view: string, search: string) => opensWithForm(VIEWS[view], new URLSearchParams(search));

  it("is false for a search to show at once, unless its form or its share panel is asked", () => {
    expect(opens("departures", "stop=Lyon&lang=fr")).toBe(false);
    expect(opens("departures", "stop=Lyon&form=1")).toBe(true);
    expect(opens("departures", "stop=Lyon&share=1")).toBe(true);
    expect(opens("departures", "stop=Lyon&share=1&form=0")).toBe(false);
  });

  it("is true without a search, or for a view without form", () => {
    expect(opens("departures", "lang=fr")).toBe(true);
    expect(opens("journey", "from=Paris")).toBe(true);
    expect(opens("trip", "tripId=t1")).toBe(true);
    expect(opens("trip", "tripId=t1&form=0")).toBe(false);
  });
});

describe("expectsCall", () => {
  it("is true when the URL gives the required fields of the view, or their alternatives", () => {
    expect(expectsCall(VIEWS.departures, new URLSearchParams("stop=Lyon&lang=fr"))).toBe(true);
    expect(expectsCall(VIEWS.departures, new URLSearchParams("stopId=s1"))).toBe(true);
    expect(expectsCall(VIEWS.departures, new URLSearchParams("stop=%20&lang=fr"))).toBe(false);
    expect(expectsCall(VIEWS.journey, new URLSearchParams("from=Paris"))).toBe(false);
  });

  it("is true for a view without required fields when the URL has an argument of its tool", () => {
    expect(expectsCall(VIEWS.trip, new URLSearchParams("tripId=t1"))).toBe(true);
    expect(expectsCall(VIEWS.trip, new URLSearchParams("lang=fr&embed=1&view=trip"))).toBe(false);
  });
});
