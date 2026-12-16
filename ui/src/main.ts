// The single page of the tools (app.html): the hosts limit the size of the views of an app, each view bundling the
// libraries again. Connected to its host, it loads the view of the tool it shows.
import { startApp } from "./shared/app";

startApp({
  explorer: () => import("./explorer"),
  departures: () => import("./departures"),
  itinerary: () => import("./itinerary"),
  rentals: () => import("./rentals"),
});
