// @vitest-environment jsdom
import { afterEach, describe, expect, it } from "vitest";
import { shareLink, shareOrigin } from "./share";

const ORIGIN = "https://errance.example.org";

afterEach(() => document.getElementById("motis-share")?.remove());

function serverConfig(json: string) {
  const script = document.createElement("script");
  script.type = "application/json";
  script.id = "motis-share";
  script.textContent = json;
  document.head.append(script);
}

describe("shareOrigin", () => {
  it("is the public origin given by the server, none without it", () => {
    expect(shareOrigin()).toBeUndefined();
    serverConfig(`{"origin":"${ORIGIN}/"}`);
    expect(shareOrigin()).toBe(ORIGIN);
  });

  it("ignores a configuration that is not a web origin", () => {
    serverConfig(`{"origin":"javascript:alert(1)"}`);
    expect(shareOrigin()).toBeUndefined();
    document.getElementById("motis-share")!.textContent = "not json";
    expect(shareOrigin()).toBeUndefined();
  });
});

describe("shareLink", () => {
  it("opens the page of the view of the tool, its share panel open, in the language of the view", () => {
    expect(shareLink(ORIGIN, "departures", { stop: "Lyon Part-Dieu", arriveBy: true, count: 10 }, "fr")).toBe(
      `${ORIGIN}/v/departures?stop=Lyon+Part-Dieu&arriveBy=true&count=10&lang=fr&share=1`,
    );
    expect(shareLink(ORIGIN, "route_details", { routeIdx: 42 }, "en")).toBe(`${ORIGIN}/v/line?routeIdx=42&lang=en&share=1`);
    expect(shareLink(ORIGIN, "plan_journey", { from: "Paris", to: "Lyon", modes: ["RAIL", "BUS"] }, "en")).toBe(
      `${ORIGIN}/v/journey?from=Paris&to=Lyon&modes=RAIL%2CBUS&lang=en&share=1`,
    );
  });

  it("leaves out the position of the user, the bounds of an area and a page of results", () => {
    expect(shareLink(ORIGIN, "plan_journey", { from: "45.76,4.83", to: "Lyon Part-Dieu", position: "45.7,4.8", pageCursor: "abc" }, "en")).toBe(
      `${ORIGIN}/v/journey?to=Lyon+Part-Dieu&lang=en&share=1`,
    );
    expect(shareLink(ORIGIN, "rentals", { minLat: 45, minLon: 4, maxLat: 46, maxLon: 5 }, "en")).toBeUndefined();
  });

  it("keeps a false true by default, leaves out the other false and empty arguments", () => {
    expect(shareLink(ORIGIN, "rentals", { place: "Lyon", withVehicles: false, station: false, via: "" }, "en")).toBe(
      `${ORIGIN}/v/rentals?place=Lyon&withVehicles=false&lang=en&share=1`,
    );
  });

  it("has no link for a tool without page", () => {
    expect(shareLink(ORIGIN, "search_places", { text: "Lyon" }, "en")).toBeUndefined();
  });
});
