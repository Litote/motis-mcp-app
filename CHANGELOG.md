# Changelog

## [0.2.0](https://github.com/Litote/motis-mcp-app/compare/v0.1.0...v0.2.0) (2026-11-30)


### Features

* **infra:** a CloudWatch dashboard of the Lambda: calls, duration, cold starts and errors, in the free tier ([#222](https://github.com/Litote/motis-mcp-app/issues/222)) ([8431038](https://github.com/Litote/motis-mcp-app/commit/843103835e4d361b2c6b6d84596bc3ed39dc230a))
* plugin package ([#206](https://github.com/Litote/motis-mcp-app/issues/206)) ([1b09e7c](https://github.com/Litote/motis-mcp-app/commit/1b09e7c845816e03c8ae6d7f7cc580265deadd65))
* review metadata of the OpenAI plugin ([#208](https://github.com/Litote/motis-mcp-app/issues/208)) ([ee48e3e](https://github.com/Litote/motis-mcp-app/commit/ee48e3ec289301e56c1dbe8416651e770e3af13c))
* **web:** link previews of the hosted web chat ([#211](https://github.com/Litote/motis-mcp-app/issues/211)) ([ce6b1ad](https://github.com/Litote/motis-mcp-app/commit/ce6b1adf6ed5678a40cf7cab227aa731fd12c8d2))
* **web:** terms of use and privacy policy dedicated to the MCP apps ([#207](https://github.com/Litote/motis-mcp-app/issues/207)) ([125ccb8](https://github.com/Litote/motis-mcp-app/commit/125ccb82b5ac96349e8e6d3bfb3ce27d37ddf1f1))
* **web:** the page of Errance for Claude ([#219](https://github.com/Litote/motis-mcp-app/issues/219)) ([0bb5959](https://github.com/Litote/motis-mcp-app/commit/0bb5959c74b76b3079abfabeaebff60681ac43b3))


### Bug Fixes

* ChatGPT calls rentals for the shared bikes near a place ([#210](https://github.com/Litote/motis-mcp-app/issues/210)) ([79c1129](https://github.com/Litote/motis-mcp-app/commit/79c1129c1f5e600ea90e587e0254a5ff1358ff2c))
* **ci:** the hidden .well-known directory in the web dist artifact ([#209](https://github.com/Litote/motis-mcp-app/issues/209)) ([529461a](https://github.com/Litote/motis-mcp-app/commit/529461a6a9ff4b79478bad90276b7b389f3b9f63))
* **infra:** fix custom origins and endpoint - [#188](https://github.com/Litote/motis-mcp-app/issues/188) ([c05fcd7](https://github.com/Litote/motis-mcp-app/commit/c05fcd76f68938c01ac8611d6dd33306e5eda8ba))
* keep the data for the views only out of the model context ([#202](https://github.com/Litote/motis-mcp-app/issues/202)) ([908e818](https://github.com/Litote/motis-mcp-app/commit/908e818e19905d9a83e4637efec8eb35fc21af8a))
* **lambda:** the logo in the native image (serverInfo.icons), and a ChatGPT-sized logo ([#203](https://github.com/Litote/motis-mcp-app/issues/203)) ([87bb560](https://github.com/Litote/motis-mcp-app/commit/87bb560a196f4499f89d6c0f2cc1152e6d3a671e))
* **server:** a train ends at its announced destination, in departures and trip details ([#217](https://github.com/Litote/motis-mcp-app/issues/217)) ([b99a44f](https://github.com/Litote/motis-mcp-app/commit/b99a44fd8e8978bc0c03845d54ef202edd59727d))
* **server:** a train of two feeds kept once when its twins are on two pages of a station board ([#213](https://github.com/Litote/motis-mcp-app/issues/213)) ([883d751](https://github.com/Litote/motis-mcp-app/commit/883d7515f64d3ddfc8a8c78ad77e319980e3cb60))
* **server:** the departures of lines of a station asked without modes read the pages of their modes ([#220](https://github.com/Litote/motis-mcp-app/issues/220)) ([f0f372e](https://github.com/Litote/motis-mcp-app/commit/f0f372e5ad1dfe118dcb31411d7dc5873648cb44))
* the board of a station asked with modes or lines by the model keeps the tabs of the whole station ([#212](https://github.com/Litote/motis-mcp-app/issues/212)) ([42e7360](https://github.com/Litote/motis-mcp-app/commit/42e7360f653a422e7d8b7068593bbe341d53a5b8))
* **web:** at most 3 models asked to OpenRouter, the selected one and 2 fallbacks ([#223](https://github.com/Litote/motis-mcp-app/issues/223)) ([22e89d0](https://github.com/Litote/motis-mcp-app/commit/22e89d011e4e22696d534b91be9b50f63008d94d))
* **web:** serve a favicon ([#204](https://github.com/Litote/motis-mcp-app/issues/204)) ([4859061](https://github.com/Litote/motis-mcp-app/commit/4859061dbbf6d3431f60fbe80ae9875ac5b4ffc8))


### Performance Improvements

* **docker:** a Java runtime made with jlink and an AOT cache, the JVM warnings on stderr ([#189](https://github.com/Litote/motis-mcp-app/issues/189)) ([19886a4](https://github.com/Litote/motis-mcp-app/commit/19886a41235003e350c22a7d293635699d10ee50))

## 0.1.0 (2026-11-27)

First release of Errance: an [MCP server](https://modelcontextprotocol.io) and [MCP App](https://modelcontextprotocol.io/extensions/apps/overview) to explore the public transport data of a [MOTIS](https://github.com/motis-project/motis) server, by default [Transitous](https://transitous.org/), which aggregates open GTFS, GTFS-RT and GBFS feeds worldwide.

### Tools and views

Each tool with a view renders it in the hosts that support MCP Apps; the other hosts get the text.

* **Journeys** (`plan_journey`): the connections, their legs on the map in the colors of their lines, the detailed itinerary, earlier and later connections, and options (modes, transfers, walking, wheelchair, bike). Journeys between cities go from station to station, and an ambiguous city (Brest) is asked about.
* **Departure boards** (`departures`): departures and arrivals in real time (delays, cancellations, tracks), a tab per line or mode in railway stations, and the trains in the style of the boards of their operator (SNCF, SNCB, SBB, DB, NS, RFI, ADIF, National Rail).
* **Trips** (`trip_details`): the stops of a vehicle, their times and tracks, and its current position.
* **Area** (`explore_area`) and **lines** (`route_details`): the stops and lines around a place, the path of a line.
* **Isochrones** (`reachability`): the stops reachable within a travel time.
* **Shared mobility** (`rentals`): stations and free-floating bikes, scooters and cars, by provider.
* `search_places` and `server_info`, without a view.

### Data

The data come from the MOTIS server (Transitous by default). A few targeted complements fill its gaps, only where it has nothing:

* **SNCF real time**: the times, cancellations and tracks of the SNCF trains (TGV, Intercités, TER, those of the regional feeds included) without real time in Transitous, from the open data of the SNCF on [transport.data.gouv.fr](https://transport.data.gouv.fr/datasets/horaires-sncf) (GTFS-RT trip updates, SIRI Lite estimated timetable), matched by train number and scheduled time. Disabled with `MOTIS_SNCF_REALTIME=false`.
* **SNCF service alerts**: Transitous has none for the SNCF trains; they are taken from the SNCF GTFS-RT service alerts of the same source, and shown with the alerts of the feeds on the boards, trips and journeys.
* **Station names**: a railway station under the same name whatever the feed, its city in the language of the user ("Girona" → "Gérone"), from a table generated from the stations of [Trainline](https://github.com/trainline-eu/stations) (ODbL) and the labels of [Wikidata](https://www.wikidata.org/) (CC0).

### Views

* Maps drawn from Protomaps vector tiles, with the railways over them (IGN in France, OpenRailwayMap elsewhere).
* 20 languages, the language and the colors (light and dark themes) of the host, a fullscreen layout for each view, and a refresh button.

### Hosted instance and web chat

* The server hosted at `https://errance.litote.org/mcp` (Streamable HTTP, no account), with a rate limit of the tool calls per client.
* A static web chat at [errance.litote.org](https://errance.litote.org/): users bring their own OpenRouter account, the free model is chosen from a daily evaluation, and the conversation can be exported to describe a bug. Privacy policy and terms of use on the domain.

### Distribution

* Docker images `ghcr.io/litote/motis-mcp-app` (server) and `ghcr.io/litote/motis-mcp-app-web` (web chat), for `linux/amd64` and `linux/arm64`, with provenance and SBOM.
* Two entries in the [MCP registry](https://registry.modelcontextprotocol.io): `org.litote/motis-mcp-app` (the server, any MOTIS server) and `org.litote/errance` (the hosted instance).
* Self-hosting with Docker Compose, and the AWS deployment with Terraform: GraalVM native executable on Lambda behind CloudFront, stopped when the monthly budget is exceeded.

The full list of the changes: [the commits of 0.1.0](https://github.com/Litote/motis-mcp-app/commits/v0.1.0).
