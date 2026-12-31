# MCP server reference

Reference of the motis-mcp-app MCP server: tools, installation, configuration and MCP clients.
See the [README](../README.md) for an overview, the AWS Lambda deployment, the web chat and the development.

## Tools

| Tool             | MOTIS API                | View                                                                   | Example prompt                                              |
|------------------|--------------------------|------------------------------------------------------------------------|-------------------------------------------------------------|
| `search_places`  | geocode, reverse-geocode | —                                                                      | "What is the stop id of Lyon Part-Dieu?"                    |
| `server_info`    | health, map/initial      | — (not on `/mcp/chatgpt` and `/mcp/claude`)                            | "Which timetable data does the server use?"                 |
| `explore_area`   | map/stops, map/routes    | map of the stops and lines of an area                                  | "Which lines run around Place Bellecour in Lyon?"           |
| `route_details`  | map/route-details        | map of a line and its stops                                            | "Show me the route of tram T1 in Lyon"                      |
| `reachability`   | one-to-all               | map of the reachable stops (isochrone)                                 | "Where can I go in 30 minutes by transit from Lyon Part-Dieu?" |
| `departures`     | stoptimes                | departure/arrival board (real time), by line tab in railway stations  | "Next departures at Lyon Part-Dieu"                         |
| `trip_details`   | trip                     | trip timeline                                                          | "Which stops does the next TGV from Lyon Part-Dieu to Paris serve?" |
| `plan_journey`   | plan                     | itineraries list and map                                               | "How to go from Paris Gare de Lyon to Versailles?"          |
| `rentals`        | map/rentals              | shared bikes, scooters and cars map                                    | "Shared bikes near Châtelet, Paris"                         |
| `data_sources`   | map/stops, stoptimes, map/rentals | —                                                             | "Where does the timetable data of Lyon come from?"         |

Each tool has a readable title, the `readOnlyHint`, `destructiveHint`, `idempotentHint` and `openWorldHint` annotations,
an `outputSchema` generated from the serializer of its result (without the fields for the views only, see
`OutputSchema`; the tests check every result against it), and the status shown by ChatGPT while it runs
(`openai/toolInvocation/invoking` and `invoked`, with the pictogram of the tool). Its description starts with when to
use it, in the words of the user, and says what it is not for. `server_info` describes the server: the dedicated
endpoints of the assistants (`/mcp/chatgpt`, `/mcp/claude`) leave it out, with its line of the server instructions.
`data_sources`, on every endpoint, says where the data comes from: the MOTIS server (Transitous and its list of feeds
with their licenses), the geocoding (OpenStreetMap), the SNCF real time and the maps of the views; with a place, also
the feeds of its stops (the prefix of the MOTIS stop ids, e.g. `fr-lyon-tcl`), the operators of the departures of the
main stop of the first feeds (a sample: one stoptimes call per feed, at most 6) and the shared mobility providers.

`departures`, `trip_details` and `plan_journey` give the service alerts of the feeds (GTFS-RT: disruptions, works,
closed elevators...) active at the time of each departure or leg: those of its line or trip and of the stops where the
vehicle is boarded and left, as plain text (the HTML of some feeds removed). The feeds attach every alert of a line to
its trips, the planned ones included: only the alerts whose impact period covers the departure or leg are kept. The
views mark the departures and itineraries with alerts (those of the SNCF trains included, see below), red when the service is interrupted (`NO_SERVICE`), and list
them; the text for the model numbers them. MOTIS does not route around the alerts.

`plan_journey` walks up to 25 minutes to the first stop and from the last stop (`maxWalkMinutes`, MOTIS default:
15 minutes). Transfers on foot come from the timetable, not routed on the streets (`useRoutedTransfers=false`): the
server caps the routed ones (about 15 minutes), which drops walks between nearby stations such as Paris Gare de Lyon
and Austerlitz.

Between two places geocoded as cities (e.g. "Paris" to "Nantes", not an address nor a point of interest), the
long-distance itineraries go from station to station, without the local legs to/from the city centers. The stations of
a pair of cities are discovered from a first search between the city centers (the first station of each long-distance
itinerary in the city of departure, the last one in the city of arrival, within 25 km of the center, or a known
outer station such as Marne-la-Vallée – Chessy for Paris: e.g. Paris Montparnasse and Massy TGV to Nantes), kept (in memory; on AWS, shared by the instances in DynamoDB, see [AWS deployment](AWS-DEPLOYMENT.md#storage-of-the-function)), then searched from each station to
each station (at most 4 pairs) and merged. The search between the centers is done again after 7 days, and for one
journey in 100: the stations it finds are added to the known ones, first; the page cursor gathers the cursors of every pair. With one city only, the
itineraries are only cut at its stations. Its options, set by the model
from the request or in the **Options** panel of the itineraries view:

| Argument          | Values                              | MOTIS                                                           |
|-------------------|-------------------------------------|-----------------------------------------------------------------|
| `time`, `arriveBy`| date-time, leave at / arrive by     | `time`, `arriveBy`                                              |
| `until`           | date-time, latest departure (≤ 24 h after `time`, not with `arriveBy`) | `searchWindow`, `maxItineraries` (40) |
| `modes`           | transit modes (panel: train, metro, tram, bus, ferry, other) | `transitModes`                         |
| `maxTransfers`    | 0–10                                | `maxTransfers`                                                  |
| `maxWalkMinutes`  | 1–60 (default 25)                   | `maxPreTransitTime`, `maxPostTransitTime`                       |
| `walkingSpeed`    | `SLOW` (0.8 m/s), `NORMAL`, `FAST` (1.6 m/s) | `pedestrianSpeed`                                      |
| `wheelchair`      | boolean                             | `pedestrianProfile=WHEELCHAIR`                                  |
| `transferMargin`  | `NORMAL`, `COMFORTABLE` (+5 min per transfer) | `additionalTransferTime`                              |
| `bike`            | `NONE`, `TO_STATION`, `ON_BOARD`    | `preTransitModes`, `postTransitModes`, `directModes`, `requireBikeTransport` |

With `until`, one call gives every itinerary leaving between `time` and `until` (e.g. the fastest train of the day), not
one call and one view per page: the itineraries MOTIS adds after `until` are left out, and the text for the model numbers
the fastest ones (and those with the fewest transfers when the fastest have more). The pages and the refresh of the view
leave `until` out.

With a bike, the ends ridden by bike are sent as coordinates (MOTIS only rides from/to coordinates). `ON_BOARD` only
uses trips allowing bikes: feeds without this information (e.g. Île-de-France) give no itinerary. When the options are
changed in the view, the view tells the model what it shows (`ui/update-model-context`).

Places can be given by name (geocoded, best match), stop id (checked with `stoptimes`, as the geocoder does not search
ids) or `lat,lon`. A name is an error listing the candidates when another place, more than 10 km away, matches almost
as well (e.g. "Saint-Michel"): the model retries with an id or coordinates. The area (city) of a place asked by name is
given with the ends of the journey (`area`), and shown when the name does not tell it: "Saint Michel (Bordeaux)".
`plan_journey` takes the current position of the user (`position`, `lat,lon`): it favors the origins near it, and is
the origin when `from` is missing; the destination is searched near the origin. The schemas declare `from`
(`plan_journey`) and `stop` (`departures`) required, though `position` or `stopId` alone are still accepted: with a
constrained decoding of the tool calls, a small model can no longer leave them out. A model knowing no origin then writes
one: `from` saying the position of the user ("here", "ma position", "aquí"…) is `position`, or an error asking the user
for the origin when there is none, rather than a place of that name searched anywhere. The views call the tools
themselves for navigation: departures of a stop clicked on the map, line details, trip of a departure, earlier/later
pages; they give the name of the stop with its id to `departures`.

Data volume is bounded before being sent to the views: route variants are grouped by line, route shapes are clipped to
the explored area, and the number of stops, vehicles and reachable places is capped (rental stations and vehicles:
the closest to the center of the area). Rental "stations" holding more than 200 vehicles are area-wide virtual stations
of free-floating operators (all their vehicles of a city at one point): they are reported per provider, not shown as
stations.

## Installation

### Docker

Each release publishes a multi-architecture image (`linux/amd64`, `linux/arm64`) on the GitHub Container Registry:

```bash
docker pull ghcr.io/litote/motis-mcp-app:latest   # or a version: ghcr.io/litote/motis-mcp-app:<version>
```

Requirements: Docker only (the image includes the Java runtime).

### From source

Requirements: JDK 25, Node.js 26+ (npm on the `PATH`, or `-Pnpm=/path/to/npm`).

```bash
./gradlew :docker:installDist    # bundles the views (ui/) and builds docker/build/install/motis-mcp-app
./gradlew :docker:shadowJar      # single jar: docker/build/libs/docker-main-SNAPSHOT-all.jar
```

## Usage

The [Transitous usage policy](https://transitous.org/api/) requires a way of contact in the `User-Agent`:
`MOTIS_APP_CONTACT` (e-mail address or website URL) is mandatory with Transitous. With another MOTIS server
(`MOTIS_BASE_URL`), it is optional: the website of the project is sent instead.

The server spares the MOTIS server: at most 16 requests to it at once, 2 of them routing (`plan`, `one-to-all`), the
same journey asked once a minute, and when
it asks to slow down, no request to it for the time of its `Retry-After` (10 min at most): to the same endpoint after a
429 (rate limit, 10 s without `Retry-After`), to all of them after a 503 with a `Retry-After` (overloaded, 30 s with 0),
the tool calls failing at once with an error asking to retry (`_meta.unavailable` of the error: the name of the server,
and `retryAfterSeconds` when known). Each failed request and each pause is logged as a warning, with the
markers `UPSTREAM_ERROR` and `UPSTREAM_PAUSED`.

```bash
# stdio (Claude Desktop, Claude Code…)
docker run -i --rm -e MOTIS_APP_CONTACT=you@example.org ghcr.io/litote/motis-mcp-app

# Streamable HTTP, endpoint http://127.0.0.1:3001/mcp
docker run --rm -p 127.0.0.1:3001:3001 -e MOTIS_APP_CONTACT=you@example.org ghcr.io/litote/motis-mcp-app \
  --http --host 0.0.0.0
```

From source, the same options apply to `docker/build/install/motis-mcp-app/bin/motis-mcp-app`:

```bash
MOTIS_APP_CONTACT=you@example.org docker/build/install/motis-mcp-app/bin/motis-mcp-app --stdio

# Streamable HTTP, endpoint http://127.0.0.1:3001/mcp
MOTIS_APP_CONTACT=you@example.org docker/build/install/motis-mcp-app/bin/motis-mcp-app --http --port 3001
```

| Variable                 | Default                                          |                                              |
|--------------------------|--------------------------------------------------|----------------------------------------------|
| `MOTIS_APP_CONTACT`      | —                                                | required with Transitous                     |
| `MOTIS_BASE_URL`         | `https://api.transitous.org/`                    | any MOTIS 2 server                           |
| `MOTIS_APP_TITLE`        | `MOTIS explorer`                                 | title of the instance shown by the clients (`serverInfo`), e.g. `Errance` |
| `MOTIS_APP_VERSION`      | version of the build                             | version announced by the server (`serverInfo`, User-Agent); set by Terraform on the Lambda. Not the image tag of compose.yaml (`MOTIS_MCP_APP_VERSION`) |
| `MOTIS_APP_WEBSITE_URL`  | `https://github.com/Litote/motis-mcp-app`        | website of the instance shown by the clients (`serverInfo`) |
| `MOTIS_LOG_LEVEL`        | `NONE`                                           | Ktor client logs (`INFO`, `HEADERS`, `ALL`…) |
| `MOTIS_ERROR_REPORTS`    | none                                             | `log`: the unexpected errors of the server, of the views and of the web chat also logged as reports (`ERROR_REPORT`, one JSON line each), as the problems reported by the users |
| `MOTIS_TILE_URL`         | `https://tile.openstreetmap.org/{z}/{x}/{y}.png` | raster tiles of the maps                     |
| `MOTIS_TILE_ATTRIBUTION` | OpenStreetMap contributors                       | attribution of the tiles (HTML)              |
| `MOTIS_VECTOR_TILE_URL`  | none                                             | vector tiles of the Protomaps basemap, replacing the raster tiles (see below) |
| `MOTIS_VECTOR_TILE_ATTRIBUTION` | Protomaps, OpenStreetMap                  | attribution of the vector tiles (HTML)       |
| `MOTIS_RAIL_OVERLAY`     | none                                             | railways drawn over the maps: `ign`, `openrailwaymap` (see below) |
| `MOTIS_VIEW_DOMAIN_<HOST>` | default sandbox origin of the host             | dedicated origin of the views (see below)    |
| `MCP_ALLOWED_HOSTS`      | localhost only                                   | host names accepted in HTTP mode             |
| `MOTIS_SNCF_REALTIME`    | `true`                                           | SNCF real time overlay and alerts (see below) |
| `MOTIS_SNCF_FEED_BASE_URL` | `https://proxy.transport.data.gouv.fr/resource/` | base URL of the SNCF feeds (a mirror, tests) |
| `MOTIS_TRENITALIA_REALTIME` | `true`                                        | real time of the Trenitalia trains in France (see below) |
| `MOTIS_RENFE_REALTIME`   | `true`                                           | real time of the long distance trains of Renfe (see below) |
| `MOTIS_REPAIR_SHAPES`    | `true`                                           | repair of the detours of the shapes of the journeys (see below) |
| `MOTIS_RESVG_LIBRARY`    | `libresvg.so` in the library path                | resvg library rendering the [images of the results](IMAGES.md) (`/img`); without it, no image |
| `MOTIS_PUBLIC_URL`       | the host of the request (or its `X-Forwarded-Host`) | public origin of the web app, in the links of the [pages of the views](EMBED.md) (`/v`); without it, the views have no Share button |
| `MOTIS_BOT_CONFIG_DIR`   | `/var/lib/motis-bots`                            | configurations of the [Mastodon bots](MASTODON-BOT.md#in-docker) (`bot-<id>.json`, written by `motis-mcp-app enroll`), answering in HTTP mode; none, no bot |
| `MOTIS_BOT_REQUESTS_PER_HOUR`, `MOTIS_BOT_IMAGES_PER_30_MINUTES`, `MOTIS_BOT_TIME_ZONE` | `30`, `25`, `Europe/Paris` | limits and time zone of the bots |
| `MOTIS_BOT_ALERTS`       | `false`                                          | the [alerts](MASTODON-BOT.md#alerts) of the bots, kept in memory |

The views and the web chat have a "Report a problem" button: a form where the user describes the problem, may give an
e-mail address, and checks and edits what is sent with it (the view, the arguments of its last tool call, the language,
the host, the browser). A view attaches an image of itself (its DOM drawn by `modern-screenshot`, shown in the form, the
user may uncheck it), the chat an image chosen or pasted by the user: a JPEG of at most 300 kB (the server takes JPEG,
PNG or WebP up to 500 kB). It calls the tool `report_problem`, reserved to the views (`_meta.ui.visibility` `["app"]`, not
offered to the model), which adds the version of the server, the MOTIS server and the time. The views show the button only
when the host lets them call the tools of the server (capability `serverTools`). The report is logged (one
JSON line at the WARN level, without the image); on AWS, it is written to an S3 bucket instead, with its image (see
[AWS deployment](AWS-DEPLOYMENT.md#storage-of-the-function)). Each report also
logs a `PROBLEM_REPORT` line without its content, for an alarm. At most 30 reports an hour are kept by a process, and on
AWS 5 an hour by client (`RequestGuard`).

The unexpected errors are reported the same way, without the user: the exceptions logged as errors by the server
(`server-error`, `bot-error`, `feeds-error`), and the errors of the scripts of the views, of the web chat and of the
pages /v (exceptions not caught, promises rejected without handler), sent to the tool `report_error`, reserved to the
views too (`<view>-error`, `web-error`, `viewer-error`: the error, its stack, the view and its last tool without its
arguments, the language, the host, the browser). The same error is kept once an hour, 20 errors an hour at most by a
process (3 a page, and on AWS 10 an hour by client); each logs an `ERROR_REPORT` line, counted by the same alarm. On
AWS they are written under `errors/` in the bucket, deleted after 14 days; a self-hosted server only logs the error,
unless `MOTIS_ERROR_REPORTS=log`.

When MOTIS has no real time for the SNCF trains (feed `fr-horaires-sncf` of Transitous, or regional feeds of TER such
as ZOU !), the departures take their
times from the open [SNCF GTFS-RT trip updates](https://transport.data.gouv.fr/datasets/horaires-sncf) and their tracks
from the SIRI Lite estimated timetable of the SNCF, matched by train number and scheduled time (`realTimeSource` of the
stop times). The feeds are downloaded at most once a minute (GTFS-RT, ~1 MB) and every 3 minutes (SIRI, ~14 MB), only
when a departures board has such trains; then, until 3 and 10 minutes old, they are served while downloaded again in the
background, so that a departures board waits for them only after a while without calls. On AWS,
the feeds and the alerts are read from an S3 bucket instead, where they are refreshed out of the tool calls (see
[AWS deployment](AWS-DEPLOYMENT.md#sncf-real-time-feeds)). They cover the trains of the next hour or so, and the tracks are only known
shortly before the departure.

Transitous has no service alerts for the SNCF trains: they are taken from the open
[SNCF GTFS-RT service alerts](https://transport.data.gouv.fr/datasets/horaires-sncf) (~700 kB, downloaded at most every
2 minutes, only for results with SNCF trains, served up to 30 minutes old while downloaded again in the background) and added to their departures, trips and legs, matched by train number, in
the language asked (fr, en, de, es, it, nl; else French). The stops named by an alert are not matched (the stop ids of
Transitous are not those of the SNCF): the alert goes with the whole trip, its text names the stations. An alert of
stations only (a ticket office closed, a storm) goes with the SNCF trains of the board of these stations, and with the legs
starting or ending there, the station being known by its UIC code from its position.
The feed names the trains without their day: an alert only saying "Train supprimé" is given to the trains of the last day
of its period, which starts when the alert is published, often the day before,
and to a train that the real time cancels.
This feed gives the reason of most cancellations, but of few delays: the reasons read in SNCF Connect are often missing.
`MOTIS_SNCF_REALTIME=false` disables the real time and the alerts of the SNCF.

Transitous loses the real time of two other operators, taken from their own open feeds the same way (some kB, downloaded
at most once a minute, only for results with their trains; `realTimeSource` too, and only the delays are read, applied to
the scheduled times of MOTIS):

- the Trenitalia trains in France, from the
  [GTFS-RT feed of Trenitalia France](https://transport.data.gouv.fr/datasets/horaires-des-trains-trenitalia-france),
  matched by train number, date and scheduled time. A train without delay is said on time from the hour of its departure
  only: the feed has all the trains of the next day too. `MOTIS_TRENITALIA_REALTIME=false` disables it;
- the high speed and long distance trains of Renfe, in Spain and to France, from the
  [GTFS-RT feed of Renfe](https://data.renfe.com/dataset/horarios-viaje-alta-velocidad-larga-media-distancia), matched by
  train number: Renfe renames its trips every night, after their import by Transitous
  ([transitous#2432](https://github.com/public-transport/transitous/issues/2432)). The delay of the train now is the one
  of all its stops to come; a train missing from the feed stays without real time.
  `MOTIS_RENFE_REALTIME=false` disables it.

A train published by two feeds (e.g. the Frecciarossa between Paris, Lyon and Milan: numbered in the Italian feed of
Trenitalia, which has no real time in France, and with real time in the French one) is shown once, with the number of
one and the real time of the other; its stops are matched by scheduled time. `trip_details` takes its `realTimeTripId`
to give the real time of the whole trip. A train never departs before its scheduled time: some feeds (Trenitalia) give
the early arrival at a stop as its departure.

The shapes of the transit legs (from the `shapes.txt` of the feeds, or matched by MOTIS on the OpenStreetMap rails) are
sometimes wrong: e.g. the RER A drawn around Paris through Saint-Denis. A part of a shape between two stops that passes
more than 500 m from them, or is longer than 3 times their distance plus 1.5 km, is replaced by a straight line between
them. Each repaired part is logged as a warning, once a day per line and stops, e.g.
`Shape repaired: A (…_IDFM:C01742) Châtelet - Les Halles -> Auber: 14.2 km drawn for 1.7 km` (without the trip, which
would tell the time of a journey searched): a burst of these
warnings signals a regression of a feed. `MOTIS_REPAIR_SHAPES=false` keeps the shapes of MOTIS as they are.

The default OpenStreetMap tiles are subject to the [tile usage policy](https://operations.osmfoundation.org/policies/tiles/):
for an intensive use, configure another tile provider. The tile origins are declared in the CSP of the views.

`MOTIS_VECTOR_TILE_URL` replaces the raster tiles by vector tiles of the
[Protomaps basemap](https://docs.protomaps.com/basemaps/layers) (`…/{z}/{x}/{y}.mvt`, up to zoom 15, zoomed in beyond),
drawn on canvas by [protomaps-leaflet](https://github.com/protomaps/protomaps-leaflet) in the theme (light or dark
flavor) and the language of the host:

- the [Protomaps hosted API](https://protomaps.com/api): `https://api.protomaps.com/tiles/v4/{z}/{x}/{y}.mvt?key=<key>`,
  free for non-commercial use, with a key whose allowed origins (CORS) are the ones of the views (see below);
- or your own deployment of a [Protomaps daily build](https://docs.protomaps.com/basemaps/downloads) (PMTiles).

The vector maps draw the main railways in the open as a plain line (black in light theme, light grey in dark theme),
without the subway, the tramways, the tunnels and the service tracks, from zoom 12 (no railway below in the tiles).
Below, the `ign` rail overlay draws the railways of Europe in the same color; the `openrailwaymap` one (colors and
labels) is not used over the vector maps.

`MOTIS_RAIL_OVERLAY` draws the railways over the maps (transparent raster tiles, comma-separated list):

| Value            | Source                                                                                              | Coverage                     |
|------------------|-----------------------------------------------------------------------------------------------------|------------------------------|
| `ign`            | railways of the [IGN](https://geoservices.ign.fr/) Géoplateforme (open data, no key): EuroGlobalMap, BD TOPO in France | Europe zoom 6 to 12, France zoom 6 and more |
| `openrailwaymap` | [OpenRailwayMap](https://www.openrailwaymap.org/), volunteer servers: light use by public free applications only, see its [usage policy](https://wiki.openstreetmap.org/wiki/OpenRailwayMap/API) | the world |

With both (`ign,openrailwaymap`), a map tile entirely in metropolitan France or in Corsica takes the IGN one, the others
the OpenRailwayMap one. In dark theme, the IGN tiles are inverted like the map.

The views run in a sandbox iframe of the host, on an origin of the host (e.g. `web-sandbox.oaiusercontent.com`), shared
by every app by default: a tile provider cannot tell your requests from the others' (`Referer`). The views can request a
dedicated origin (`_meta.ui.domain`), to allowlist at the tile provider. Its format is defined by each host, so each
host has its endpoint (HTTP mode), with its own value:

| Endpoint       | Host                   | `_meta.ui.domain`                                                                  |
|----------------|------------------------|------------------------------------------------------------------------------------|
| `/mcp`         | any                    | none: default sandbox origin of the host                                           |
| `/mcp/chatgpt` | ChatGPT                | `MOTIS_VIEW_DOMAIN_CHATGPT`: an origin unique to the app, e.g. `https://motis.example.org`, served as a subdomain of `oaiusercontent.com` (required to publish an app with views) |
| `/mcp/claude`  | Claude                 | `MOTIS_VIEW_DOMAIN_CLAUDE`, default `<hash>.claudemcpcontent.com`: first 32 hexadecimal characters of the SHA-256 of the endpoint URL, as registered in Claude (`https://…/mcp/claude`) |

The other hosts (e.g. Mistral Le Chat) use `/mcp`. The tools and views are the same on every endpoint. The Claude
default is computed from the URL of the request: set `MOTIS_VIEW_DOMAIN_CLAUDE` when the public URL differs (reverse
proxy; the [AWS deployment](AWS-DEPLOYMENT.md) sets it from its custom domain).

Environment variables are passed to the container with `-e`.

### Claude Code

```bash
claude mcp add errance -- docker run -i --rm -e MOTIS_APP_CONTACT=you@example.org ghcr.io/litote/motis-mcp-app
```

### Claude Desktop

```json
{
  "mcpServers": {
    "errance": {
      "command": "docker",
      "args": ["run", "-i", "--rm", "-e", "MOTIS_APP_CONTACT=you@example.org", "ghcr.io/litote/motis-mcp-app"]
    }
  }
}
```

### ChatGPT

ChatGPT connects to a remote HTTPS endpoint only, e.g. the Lambda function URL of the
[AWS deployment](AWS-DEPLOYMENT.md) (`https://<id>.lambda-url.<region>.on.aws/mcp/chatgpt`); the views are rendered
(MCP Apps).

1. In ChatGPT (web), **Plugins** → **+** → **Add a custom MCP server** (developer mode: depending on the plan, enable it
   first in the settings).
2. URL of the endpoint, authentication **None**. Icon (at least 256×256, under 10 KB):
   [`web/public/logo-256.png`](../web/public/logo-256.png).
3. In a new conversation, enable the plugin (`+` of the composer, or `@<name>`).

After a deployment changing the tools or the views, select **Refresh** on the plugin and start a new conversation. The
plugin is private to the account: a publication in the ChatGPT directory requires a review by OpenAI.

### Testing the views

The [basic-host](https://github.com/modelcontextprotocol/ext-apps/tree/main/examples/basic-host) of the ext-apps
repository renders the views of a server running in HTTP mode on `http://localhost:3001/mcp`.
[MCP Inspector](https://github.com/modelcontextprotocol/inspector) shows the raw tools and resources.
