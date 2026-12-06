# Changelog

## [0.3.0](https://github.com/Litote/motis-mcp-app/compare/v0.2.0...v0.3.0) (2026-12-06)


### Features

* an image with the problem reports: a capture of the view, or a screenshot attached in the chat ([#264](https://github.com/Litote/motis-mcp-app/issues/264)) ([859a22f](https://github.com/Litote/motis-mcp-app/commit/859a22f584cfabd59e273d11e505b0087a892e34))
* **infra:** the calls and duration by tool and by data source in the dashboard ([#266](https://github.com/Litote/motis-mcp-app/issues/266)) ([f2ce0cb](https://github.com/Litote/motis-mcp-app/commit/f2ce0cb8a18f45427fe894b577d0d5987aa13bef))
* **infra:** the requests by MCP method and the connections by client software in the dashboard ([#267](https://github.com/Litote/motis-mcp-app/issues/267)) ([b7c9478](https://github.com/Litote/motis-mcp-app/commit/b7c94787d298c5ead4446a8e872414cc9d09ec08))
* report a problem from the views and the web chat, privately and without an account ([#262](https://github.com/Litote/motis-mcp-app/issues/262)) ([8f89dc0](https://github.com/Litote/motis-mcp-app/commit/8f89dc00d541db9492384f63923104295046f6b7))
* **server:** the duration of each tool call and of its calls to the data sources in the logs ([#239](https://github.com/Litote/motis-mcp-app/issues/239)) ([59329ee](https://github.com/Litote/motis-mcp-app/commit/59329ee063520b7ad75ac0228e3faf7f7fc2ec12))
* **server:** the trips drawn straight follow the shape of another line serving their stops ([#235](https://github.com/Litote/motis-mcp-app/issues/235)) ([e713033](https://github.com/Litote/motis-mcp-app/commit/e7130338bf42ebd2a3df45c9e1674fd4fe34c76c))
* **server:** the URI of a view changes with its HTML, the previous ones are still read ([#232](https://github.com/Litote/motis-mcp-app/issues/232)) ([2007845](https://github.com/Litote/motis-mcp-app/commit/2007845b866041f0756d2d6775aa01e748383c03))
* the departure boards as images, to share them without an assistant ([#272](https://github.com/Litote/motis-mcp-app/issues/272)) ([50354f8](https://github.com/Litote/motis-mcp-app/commit/50354f861b44024af5d1e9c1dd381b05e62405d7))
* the departures board filtered by a destination, the SNCF board closer to the screens of the stations ([#238](https://github.com/Litote/motis-mcp-app/issues/238)) ([c5a4591](https://github.com/Litote/motis-mcp-app/commit/c5a4591f5e9b10e2dd235a4de49796b5db5322dd))
* the itineraries of a whole day in one call of plan_journey (until), with the fastest ones ([#271](https://github.com/Litote/motis-mcp-app/issues/271)) ([bebf3d6](https://github.com/Litote/motis-mcp-app/commit/bebf3d6f3dba67ba398773606a3a1894cadf235f))
* the mission codes of the RER and Transilien trains in place of their numbers, the stops of every train of the SNCF board scrolling ([#242](https://github.com/Litote/motis-mcp-app/issues/242)) ([5d246fc](https://github.com/Litote/motis-mcp-app/commit/5d246fc7280632af94fedee2b80dc4ebf7f0d95d))
* the views opened from a URL without an assistant, shared with a link preview or embedded in a site ([#285](https://github.com/Litote/motis-mcp-app/issues/285)) ([dba1c7e](https://github.com/Litote/motis-mcp-app/commit/dba1c7e92c69a676535eef257e04c06c83f7b0dc))
* translate the views and the chat into Arabic, written from right to left ([#253](https://github.com/Litote/motis-mcp-app/issues/253)) ([95487e6](https://github.com/Litote/motis-mcp-app/commit/95487e6850560b245e9e2be34c4747abcbca2c9c))
* translate the views and the chat into Chinese (simplified and traditional), Japanese and Korean ([#252](https://github.com/Litote/motis-mcp-app/issues/252)) ([7b3f3ef](https://github.com/Litote/motis-mcp-app/commit/7b3f3efd1954feabb51c5d5ea485c9509cbd1e46))
* **ui:** the destination among the scrolling stops of the SNCF board; the departures of another day than the one asked marked J+1, J-1 on every board ([#251](https://github.com/Litote/motis-mcp-app/issues/251)) ([2d11a33](https://github.com/Litote/motis-mcp-app/commit/2d11a3318da77183da3105437739f91064f7cbb6))
* **ui:** the destinations of the departures board chosen by tab, among the stations of its own lines ([#241](https://github.com/Litote/motis-mcp-app/issues/241)) ([80e5815](https://github.com/Litote/motis-mcp-app/commit/80e5815f3b7b71c2ec7c1d95c363b2be909b608b))
* **ui:** the times of a journey on another day than the one asked marked J+1, +1d…, as on the boards ([#255](https://github.com/Litote/motis-mcp-app/issues/255)) ([95e1029](https://github.com/Litote/motis-mcp-app/commit/95e10292b1c0974044d000b848ce37a373177b41))
* **ui:** the train numbers of the legs in the itinerary view ([#236](https://github.com/Litote/motis-mcp-app/issues/236)) ([a2d61f5](https://github.com/Litote/motis-mcp-app/commit/a2d61f563e88d6cafb80d05b1883dab552486081))


### Bug Fixes

* a bus through several stops of the station in a row shown once on its board, at the first one; again when back after a loop ([#260](https://github.com/Litote/motis-mcp-app/issues/260)) ([7444db5](https://github.com/Litote/motis-mcp-app/commit/7444db50d2ca5c5d67049f6b305cf266927c4d79))
* **feeds:** an SNCF feed answered with a 5xx downloaded once again 3 seconds later by the refresh ([#265](https://github.com/Litote/motis-mcp-app/issues/265)) ([4aa9c6c](https://github.com/Litote/motis-mcp-app/commit/4aa9c6caeb8d5cd2d0a7064bc01ce8f0bc068ce7))
* **lambda:** 1024 MB of memory and a heap capped at 60% of it; at 512 MB the heap of the native image went past the memory of the function, which froze until its timeout ([#256](https://github.com/Litote/motis-mcp-app/issues/256)) ([2393708](https://github.com/Litote/motis-mcp-app/commit/23937085622b659067b20316eecfab7a88e1fef0))
* **server:** the stdio server stops at the end of a short input, the AOT training of the Docker image no longer hangs ([#225](https://github.com/Litote/motis-mcp-app/issues/225)) ([f01a609](https://github.com/Litote/motis-mcp-app/commit/f01a6092a8a8c1c96e72eccb0676d1b5d9e6d726))
* **server:** the trips drawn straight borrow only the shapes of the lines on the same tracks, not drawn straight ([#237](https://github.com/Litote/motis-mcp-app/issues/237)) ([bb566b2](https://github.com/Litote/motis-mcp-app/commit/bb566b236b68349a3979c5074e97703315e2f13f))
* the nearby shapes cache kept compact and bounded by points ([#257](https://github.com/Litote/motis-mcp-app/issues/257)) ([cab5a5f](https://github.com/Litote/motis-mcp-app/commit/cab5a5ff19b1813e970bd6a5e959df070b6074d3))
* the stations of Japan in Latin letters, in English when the feed has no translation in the language ([#269](https://github.com/Litote/motis-mcp-app/issues/269)) ([06479b6](https://github.com/Litote/motis-mcp-app/commit/06479b636c428cc6915fcef02cebcbc77592463e))
* the TER BreizhGo trains readable on the SNCF board of a phone ([#270](https://github.com/Litote/motis-mcp-app/issues/270)) ([a49c915](https://github.com/Litote/motis-mcp-app/commit/a49c9153576766f025edec207b733c705d9de28c))
* **ui:** a delay of the SNCF board on two lines rather than cut (retard / 20 min) ([#254](https://github.com/Litote/motis-mcp-app/issues/254)) ([d0c6d55](https://github.com/Litote/motis-mcp-app/commit/d0c6d55326389166b976cd228944ced2492f4fa0))
* **ui:** a tab, a page, a direction or a destination of the board loaded under the tabs only; in fullscreen, the destination filters the departures ([#250](https://github.com/Litote/motis-mcp-app/issues/250)) ([602c781](https://github.com/Litote/motis-mcp-app/commit/602c781ed2356685e339a2faf1b9640637723b9b))
* **ui:** no empty track square on a cancelled train without a track on the SNCF board ([#263](https://github.com/Litote/motis-mcp-app/issues/263)) ([552ab6a](https://github.com/Litote/motis-mcp-app/commit/552ab6a9d7f12a4f079ad47bc30e1fbb9408a5ec))
* **ui:** the board of a station drawn once, with all the departures of its tab; a board loaded less than a minute ago shown again at once ([#243](https://github.com/Litote/motis-mcp-app/issues/243)) ([a884c8b](https://github.com/Litote/motis-mcp-app/commit/a884c8bbe20f9251aad7f953de4c5ab289ea3415))
* **ui:** the trip opened from a departure lower down the fullscreen board brought into view on a phone ([#268](https://github.com/Litote/motis-mcp-app/issues/268)) ([b29ccf9](https://github.com/Litote/motis-mcp-app/commit/b29ccf9eb47d27fb8cb7d9b9f383a815592a25ce))
* **ui:** without a time asked, the departures and journeys of another day than today marked J+3, …: the next trains on Saturday no longer shown as of the day asked ([#259](https://github.com/Litote/motis-mcp-app/issues/259)) ([8387fba](https://github.com/Litote/motis-mcp-app/commit/8387fbaf79e488eda815f9522fa00ed1f36ccc69))
* **web:** no more CSP violation in the console of the chat: zod no longer probes eval (jitless) ([#258](https://github.com/Litote/motis-mcp-app/issues/258)) ([5ca9d5f](https://github.com/Litote/motis-mcp-app/commit/5ca9d5f723984e2f6e2efdf586cb9896f71490ac))
* **web:** the Glama connector claim served at /mcp/.well-known/glama.json ([#227](https://github.com/Litote/motis-mcp-app/issues/227)) ([98d4ef9](https://github.com/Litote/motis-mcp-app/commit/98d4ef9575a19a3f4c263044d1349f7f2878154a))
* **web:** the text written under a view no longer scrolls it out of the chat: the question sent goes to the top, the answer is not followed ([#261](https://github.com/Litote/motis-mcp-app/issues/261)) ([f0d7f68](https://github.com/Litote/motis-mcp-app/commit/f0d7f687153d38ae07749dd1434d05fa9a15dfa0))


### Performance Improvements

* **server:** the real-time feeds served stale while downloaded again in the background, 16 calls at once to a data source ([#240](https://github.com/Litote/motis-mcp-app/issues/240)) ([661bc3f](https://github.com/Litote/motis-mcp-app/commit/661bc3f202af314e8356e5e61ed7cfa95b71279d))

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
