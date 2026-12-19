# Changelog

## [0.3.0](https://github.com/Litote/motis-mcp-app/compare/v0.2.0...v0.3.0) (2026-12-19)


### ⚠ BREAKING CHANGES

* the state of the SNCF trains written kept in their DynamoDB table, the feeds bucket removed ([#327](https://github.com/Litote/motis-mcp-app/pull/327))
* the AWS code in the Lambda only, the process server in a docker module, the shared server in core ([#315](https://github.com/Litote/motis-mcp-app/pull/315))

### Features

* "direct" rather than "0 transfers" for an itinerary without transfer ([#403](https://github.com/Litote/motis-mcp-app/pull/403)) ([a08dcaa](https://github.com/Litote/motis-mcp-app/commit/a08dcaa38b18cdca7d63238fe743bb4ea463b40b))
* a Mastodon bot answering its mentions with the image of the departures or arrivals of a stop or of the journeys between two places ([#358](https://github.com/Litote/motis-mcp-app/pull/358)) ([b4653d9](https://github.com/Litote/motis-mcp-app/commit/b4653d9266f876ae8dcf701ca9cc558661173d00))
* a share button in the views, opening their page with its share panel ([#301](https://github.com/Litote/motis-mcp-app/pull/301)) ([47df798](https://github.com/Litote/motis-mcp-app/commit/47df79835143571c3e7ee77bde9a42c96dce5a7c))
* an image with the problem reports: a capture of the view, or a screenshot attached in the chat ([#264](https://github.com/Litote/motis-mcp-app/pull/264)) ([859a22f](https://github.com/Litote/motis-mcp-app/commit/859a22f584cfabd59e273d11e505b0087a892e34))
* **bot:** /train &lt;number&gt; &lt;station&gt;, the stops of a train by its number (or the mission code of a RER) at a station, the run closest in time ([#387](https://github.com/Litote/motis-mcp-app/pull/387)) ([3bcc8f9](https://github.com/Litote/motis-mcp-app/commit/3bcc8f96d1c99b63059a89f1db1eb290fb5f40b4))
* **bot:** &lt; before an hour asks a journey arriving by that time (Paris.Avignon &lt;18h), not confused with the arrivals of a stop (,A) ([#394](https://github.com/Litote/motis-mcp-app/pull/394)) ([c3bc6fe](https://github.com/Litote/motis-mcp-app/commit/c3bc6fe5b0bcc681fe3f0d79362a02adbddb2d88))
* **bot:** 30 answers an hour to an account, set by the GitHub variable MASTODON_BOT_REQUESTS_PER_HOUR ([#386](https://github.com/Litote/motis-mcp-app/pull/386)) ([95cccd5](https://github.com/Litote/motis-mcp-app/commit/95cccd5b627ac110be4f68af1d838a222f1340e9))
* **bot:** a reply without image, asked by ,T in a mention or for an account by /texte until /image ([#389](https://github.com/Litote/motis-mcp-app/pull/389)) ([1362a3c](https://github.com/Litote/motis-mcp-app/commit/1362a3c88d7ab83e4ff989c1d4076ca8c150ffe9))
* **bot:** the date after a semicolon, never a place, the dates as 24/12, and the flags together after one comma (,ID) ([#420](https://github.com/Litote/motis-mcp-app/pull/420)) ([5640380](https://github.com/Litote/motis-mcp-app/commit/56403808f3d2cd1d2a2be4ecf266c5756b0e1324))
* **bot:** the link of a reply opens the embedded view, and the post tells the first result (next departure or arrival, first itinerary) ([#383](https://github.com/Litote/motis-mcp-app/pull/383)) ([6198850](https://github.com/Litote/motis-mcp-app/commit/61988501859d08e2376a3a5227ac547dd2271bb4))
* **bot:** the Mastodon bot in the Docker image ([#400](https://github.com/Litote/motis-mcp-app/pull/400)) ([3baa903](https://github.com/Litote/motis-mcp-app/commit/3baa90377faa9157e22a8b142002ebf211b041d2))
* **bot:** the next departures of a line and/or towards a place ([#384](https://github.com/Litote/motis-mcp-app/pull/384)) ([153446a](https://github.com/Litote/motis-mcp-app/commit/153446a0076abec621990020d5142acad7f870c7))
* **bot:** the replies as text by default, with images by ,I for one reply or /image for the account until /texte ([#419](https://github.com/Litote/motis-mcp-app/pull/419)) ([6e838ae](https://github.com/Litote/motis-mcp-app/commit/6e838ae8ae22ce4897a72a8383baddccd7530f73))
* **infra:** the alarms origin-rejected, rate-limited and upstream-paused merged into one, abuse: 10 alarms, within the free tier of CloudWatch (was 12) ([#409](https://github.com/Litote/motis-mcp-app/pull/409)) ([209f6cb](https://github.com/Litote/motis-mcp-app/commit/209f6cb6f93e34a6be4a0021ba1e9256ff77e745))
* **infra:** the calls and duration by tool and by data source in the dashboard ([#266](https://github.com/Litote/motis-mcp-app/pull/266)) ([f2ce0cb](https://github.com/Litote/motis-mcp-app/commit/f2ce0cb8a18f45427fe894b577d0d5987aa13bef))
* **infra:** the capacity of the SNCF trains table on the dashboard, overall and by feed, with an alarm before the throttling ([#330](https://github.com/Litote/motis-mcp-app/pull/330)) ([1088463](https://github.com/Litote/motis-mcp-app/commit/1088463602d4d65d2a2afaac52cb9feb8cd09142))
* **infra:** the requests by MCP method and the connections by client software in the dashboard ([#267](https://github.com/Litote/motis-mcp-app/pull/267)) ([b7c9478](https://github.com/Litote/motis-mcp-app/commit/b7c94787d298c5ead4446a8e872414cc9d09ec08))
* one view for all the tools (app.html, ~1 MB)  ([#406](https://github.com/Litote/motis-mcp-app/pull/406)) ([76e9a42](https://github.com/Litote/motis-mcp-app/commit/76e9a429f0707f4d34dd8afe612aa36aa46723ba))
* other departures of the boarding stop of a journey leg, and its full board ([#303](https://github.com/Litote/motis-mcp-app/pull/303)) ([76ded3c](https://github.com/Litote/motis-mcp-app/commit/76ded3ca4b6e57d56db64ef1e3f62f7c8a8628f7))
* **plugins:** the listing of the ChatGPT plugin in Arabic, Japanese, Korean and Chinese (simplified and traditional), the 5 languages of the web app it lacked ([#414](https://github.com/Litote/motis-mcp-app/pull/414)) ([1466445](https://github.com/Litote/motis-mcp-app/commit/1466445558bbfe5280de84528ce2d066bbea6b2f))
* report a problem from the views and the web chat, privately and without an account ([#262](https://github.com/Litote/motis-mcp-app/pull/262)) ([8f89dc0](https://github.com/Litote/motis-mcp-app/commit/8f89dc00d541db9492384f63923104295046f6b7))
* **server:** the duration of each tool call and of its calls to the data sources in the logs ([#239](https://github.com/Litote/motis-mcp-app/pull/239)) ([59329ee](https://github.com/Litote/motis-mcp-app/commit/59329ee063520b7ad75ac0228e3faf7f7fc2ec12))
* **server:** the geocodings of public places and the countries of the stations shared by the instances in DynamoDB ([#310](https://github.com/Litote/motis-mcp-app/pull/310)) ([7ebb11a](https://github.com/Litote/motis-mcp-app/commit/7ebb11a47be984337b025ea181045547c08fc426))
* **server:** the real time of the SNCF read train by train from DynamoDB by the tool calls, rather than whole feeds ([#322](https://github.com/Litote/motis-mcp-app/pull/322)) ([fcc151a](https://github.com/Litote/motis-mcp-app/commit/fcc151a7d8d06747b406d138e8580c0c2bda12c8))
* **server:** the real time of the SNCF written train by train to DynamoDB by the refresh of the feeds, in shadow ([#319](https://github.com/Litote/motis-mcp-app/pull/319)) ([2d0d855](https://github.com/Litote/motis-mcp-app/commit/2d0d855cf2c731cad7e1d22059d6c0043e2e5ecc))
* **server:** the trips drawn straight follow the shape of another line serving their stops ([#235](https://github.com/Litote/motis-mcp-app/pull/235)) ([e713033](https://github.com/Litote/motis-mcp-app/commit/e7130338bf42ebd2a3df45c9e1674fd4fe34c76c))
* **server:** the URI of a view changes with its HTML, the previous ones are still read ([#232](https://github.com/Litote/motis-mcp-app/pull/232)) ([2007845](https://github.com/Litote/motis-mcp-app/commit/2007845b866041f0756d2d6775aa01e748383c03))
* stop of departures and from of plan_journey required in the schemas, for the small models ([#296](https://github.com/Litote/motis-mcp-app/pull/296)) ([8dad497](https://github.com/Litote/motis-mcp-app/commit/8dad49717b8f6d031e667f01c9c2d3eb5c698d88))
* the board of a British railway station navy on white, like the live departures of National Rail, "On time" in green, a delay and "Cancelled" in red (no longer amber on black) ([#402](https://github.com/Litote/motis-mcp-app/pull/402)) ([4fb9b26](https://github.com/Litote/motis-mcp-app/commit/4fb9b26d34de14f2272c14c7d5216dba5a2eed10))
* the boards of the railway stations of the countries in the images ([#299](https://github.com/Litote/motis-mcp-app/pull/299)) ([bf85788](https://github.com/Litote/motis-mcp-app/commit/bf85788e68e0417514e7b502dc172fa8817ba54e))
* the calls to MOTIS paused when it answers 429 or 503, its requests and failures counted and alarmed, the rate limit of a client raised to 100 ([#339](https://github.com/Litote/motis-mcp-app/pull/339)) ([ec6f111](https://github.com/Litote/motis-mcp-app/commit/ec6f11132ef850251da27d143b34d5ba83dd97cd))
* the clock of the departures shown also inline, left of all the buttons of the header, the local time of the station in its tooltip ([#340](https://github.com/Litote/motis-mcp-app/pull/340)) ([e2c3c89](https://github.com/Litote/motis-mcp-app/commit/e2c3c899c5889856c1df4eb27618ca13165d338a))
* the departure boards as images, to share them without an assistant ([#272](https://github.com/Litote/motis-mcp-app/pull/272)) ([50354f8](https://github.com/Litote/motis-mcp-app/commit/50354f861b44024af5d1e9c1dd381b05e62405d7))
* the departures board filtered by a destination, the SNCF board closer to the screens of the stations ([#238](https://github.com/Litote/motis-mcp-app/pull/238)) ([c5a4591](https://github.com/Litote/motis-mcp-app/commit/c5a4591f5e9b10e2dd235a4de49796b5db5322dd))
* the departures boards from now loaded again every minute while the view is seen, where they were scrolled to ([#372](https://github.com/Litote/motis-mcp-app/pull/372)) ([b6cfcb2](https://github.com/Litote/motis-mcp-app/commit/b6cfcb2403011e825567b53b32337509c200d673))
* the fullscreen of a view embedded in another site filling the screen rather than its frame (Fullscreen API), or opening its page in a tab when the site does not allow it, and allowfullscreen in the codes to embed ([#359](https://github.com/Litote/motis-mcp-app/pull/359)) ([0682676](https://github.com/Litote/motis-mcp-app/commit/0682676fbec6e5db24bcb38ea801607ee4874a7f))
* the home page found by the search engines: its top in the HTML before the JavaScript, Litote named in its footer, robots.txt and sitemap.xml, and the Google Search Console verification file ([#363](https://github.com/Litote/motis-mcp-app/pull/363)) ([103bca9](https://github.com/Litote/motis-mcp-app/commit/103bca97150cbc82f3d8a3658930bf104dfab79f))
* the images of the departures and of the journeys in the dark theme (theme=dark) ([#350](https://github.com/Litote/motis-mcp-app/pull/350)) ([af87001](https://github.com/Litote/motis-mcp-app/commit/af87001976e7ccc18a0272a3024e7e08f3ed14c0))
* the images of the journeys ([#297](https://github.com/Litote/motis-mcp-app/pull/297)) ([7f13780](https://github.com/Litote/motis-mcp-app/commit/7f13780df50596e68b89286d91bd1cbad686b1dc))
* the itineraries of a whole day in one call of plan_journey (until), with the fastest ones ([#271](https://github.com/Litote/motis-mcp-app/pull/271)) ([bebf3d6](https://github.com/Litote/motis-mcp-app/commit/bebf3d6f3dba67ba398773606a3a1894cadf235f))
* the itinerary chosen in a journey and the destination of a board, in their links and images ([#314](https://github.com/Litote/motis-mcp-app/pull/314)) ([1458335](https://github.com/Litote/motis-mcp-app/commit/1458335074198023224b5bb96859d5ba19a95e32))
* the mission codes of the RER and Transilien trains in place of their numbers, the stops of every train of the SNCF board scrolling ([#242](https://github.com/Litote/motis-mcp-app/pull/242)) ([5d246fc](https://github.com/Litote/motis-mcp-app/commit/5d246fc7280632af94fedee2b80dc4ebf7f0d95d))
* the page /v/embed telling the sites how to embed the views, in every language, and the source of the data credited under an embedded view and in the footer of the images (data Transitous) ([#353](https://github.com/Litote/motis-mcp-app/pull/353)) ([1685523](https://github.com/Litote/motis-mcp-app/commit/168552307c382a1dce51d8be93920f5cb08ba9b3))
* the page of a view follows what the user changes in it, in its URL and its share panel ([#308](https://github.com/Litote/motis-mcp-app/pull/308)) ([5df399b](https://github.com/Litote/motis-mcp-app/commit/5df399b968bb2efcdb55e14764b9755e14df8c30))
* the page of a view shown without its form nor its options (form=0), full width, the form asked back from a button of the view ([#337](https://github.com/Litote/motis-mcp-app/pull/337)) ([c9e15db](https://github.com/Litote/motis-mcp-app/commit/c9e15dbedab1783dc032a44bbaa100f44750852b))
* the shared vehicles with their stations named by their address or their provider, the point clicked zoomed on with its details, and the departures of a reachable stop clicked ([#356](https://github.com/Litote/motis-mcp-app/pull/356)) ([6159594](https://github.com/Litote/motis-mcp-app/commit/6159594a52ed2fd1ceaef712124e4566e779a9c1))
* the SNCF board in the images, the trains computed by the server ([#293](https://github.com/Litote/motis-mcp-app/pull/293)) ([68f7933](https://github.com/Litote/motis-mcp-app/commit/68f79335b84187032ec1815dd7aec507584e464b))
* the unexpected errors of the server, the views and the web chat reported automatically, as the problems reported by the users ([#411](https://github.com/Litote/motis-mcp-app/pull/411)) ([30dc8cb](https://github.com/Litote/motis-mcp-app/commit/30dc8cb16bdcb78dd75c80edc952d486ef4f284d))
* the views of a map filling the height of their page /v down to the bottom of the window (Lignes disponibles, Lieux atteignables, Libre-service) ([#357](https://github.com/Litote/motis-mcp-app/pull/357)) ([0537f88](https://github.com/Litote/motis-mcp-app/commit/0537f88599a4d7229200dad47afc331fe7e6a4cf))
* the views opened from a URL without an assistant, shared with a link preview or embedded in a site ([#285](https://github.com/Litote/motis-mcp-app/pull/285)) ([dba1c7e](https://github.com/Litote/motis-mcp-app/commit/dba1c7e92c69a676535eef257e04c06c83f7b0dc))
* translate the views and the chat into Arabic, written from right to left ([#253](https://github.com/Litote/motis-mcp-app/pull/253)) ([95487e6](https://github.com/Litote/motis-mcp-app/commit/95487e6850560b245e9e2be34c4747abcbca2c9c))
* translate the views and the chat into Chinese (simplified and traditional), Japanese and Korean ([#252](https://github.com/Litote/motis-mcp-app/pull/252)) ([7b3f3ef](https://github.com/Litote/motis-mcp-app/commit/7b3f3efd1954feabb51c5d5ea485c9509cbd1e46))
* **ui:** the destination among the scrolling stops of the SNCF board; the departures of another day than the one asked marked J+1, J-1 on every board ([#251](https://github.com/Litote/motis-mcp-app/pull/251)) ([2d11a33](https://github.com/Litote/motis-mcp-app/commit/2d11a3318da77183da3105437739f91064f7cbb6))
* **ui:** the destinations of the departures board chosen by tab, among the stations of its own lines ([#241](https://github.com/Litote/motis-mcp-app/pull/241)) ([80e5815](https://github.com/Litote/motis-mcp-app/commit/80e5815f3b7b71c2ec7c1d95c363b2be909b608b))
* **ui:** the failures of the calls of the views shown in their language, a failed automatic refresh as a warning ([#377](https://github.com/Litote/motis-mcp-app/pull/377)) ([730d057](https://github.com/Litote/motis-mcp-app/commit/730d057c4deb7ad1624e035342306c1d0d0e7747))
* **ui:** the providers left shown in the share link of the shared mobility view ([#307](https://github.com/Litote/motis-mcp-app/pull/307)) ([bc02d46](https://github.com/Litote/motis-mcp-app/commit/bc02d46d4e3e08065a8ab0f7bb9aaa5a54dd83ea))
* **ui:** the times of a journey on another day than the one asked marked J+1, +1d…, as on the boards ([#255](https://github.com/Litote/motis-mcp-app/pull/255)) ([95e1029](https://github.com/Litote/motis-mcp-app/commit/95e10292b1c0974044d000b848ce37a373177b41))
* **ui:** the train numbers of the legs in the itinerary view ([#236](https://github.com/Litote/motis-mcp-app/pull/236)) ([a2d61f5](https://github.com/Litote/motis-mcp-app/commit/a2d61f563e88d6cafb80d05b1883dab552486081))
* **web:** a shorter home page, the examples first, the views and the bot folded ([#312](https://github.com/Litote/motis-mcp-app/pull/312)) ([ef7a14d](https://github.com/Litote/motis-mcp-app/commit/ef7a14d441afb5f61750245a3d39f9b9047b2898))
* **web:** the home page over the width of a wide screen ([#404](https://github.com/Litote/motis-mcp-app/pull/404)) ([d1343de](https://github.com/Litote/motis-mcp-app/commit/d1343dede5a64361f2d78d2039b31fb11e2879b7))
* **web:** the page /v/bot telling how to ask the Mastodon bot, linked from its help and the home page ([#395](https://github.com/Litote/motis-mcp-app/pull/395)) ([42d80d3](https://github.com/Litote/motis-mcp-app/commit/42d80d3d0b1c20e556d3c1c5ddf7939f3896c203))
* **web:** the pages of the views, the help pages and the legal pages in the sitemap, and the JSON-LD of the home page ([#405](https://github.com/Litote/motis-mcp-app/pull/405)) ([bc27562](https://github.com/Litote/motis-mcp-app/commit/bc2756258328b8af87c8049e17f4d7d585f65447))
* **web:** the type of the suggested places by an icon, in the place fields of the pages of the views ([#318](https://github.com/Litote/motis-mcp-app/pull/318)) ([cc7b961](https://github.com/Litote/motis-mcp-app/commit/cc7b961cfde39dd066999db09ada7eda7cd24820))
* **web:** the views first on the home page, with examples in the country of the language ([#300](https://github.com/Litote/motis-mcp-app/pull/300)) ([fe8fdbb](https://github.com/Litote/motis-mcp-app/commit/fe8fdbb6a11db6920afc949e161bfcc9a1698265))


### Bug Fixes

* a 429 of Transitous no longer pauses all the calls of an instance for 30 s, the pages /v telling the servers overloaded in their language ([#345](https://github.com/Litote/motis-mcp-app/pull/345)) ([9de598d](https://github.com/Litote/motis-mcp-app/commit/9de598d2588a5afcd0eddd18d022329d9fc300f0))
* a bus through several stops of the station in a row shown once on its board, at the first one; again when back after a loop ([#260](https://github.com/Litote/motis-mcp-app/pull/260)) ([7444db5](https://github.com/Litote/motis-mcp-app/commit/7444db50d2ca5c5d67049f6b305cf266927c4d79))
* a city told by its country, no longer by its region (Amsterdam, Pays-Bas, not Hollande-Septentrionale), its region only between two homonyms of the same country, the country shared by the two ends of a journey not repeated ([#351](https://github.com/Litote/motis-mcp-app/pull/351)) ([fce60bb](https://github.com/Litote/motis-mcp-app/commit/fce60bb016b946511edcacba404c597fd18ad96c))
* a departure whose next stops are all cancelled shown cancelled on the departures boards ([#375](https://github.com/Litote/motis-mcp-app/pull/375)) ([5b09931](https://github.com/Litote/motis-mcp-app/commit/5b0993112e7837cf1239f3a85770158eb7e2b53f))
* a journey asked from a station starts with its train, not with a walk from the metro stop of the station to its hall (Paris Gare de Lyon → Hall 1 - 2) ([#399](https://github.com/Litote/motis-mcp-app/pull/399)) ([cde6bf1](https://github.com/Litote/motis-mcp-app/commit/cde6bf17aa3086132df72eada1888bc55f5c798e))
* a Mastodon bot enrolled when its server sends the id of the push subscription as a number (mastodon.social) ([#380](https://github.com/Litote/motis-mcp-app/pull/380)) ([f612e9d](https://github.com/Litote/motis-mcp-app/commit/f612e9d39897e08eeea4bfea281dfb50df0c25fa))
* a request to MOTIS answered within its 50 s, no longer failed when MOTIS takes more than the 10 s of the read timeout of OkHttp to answer (its response coming at the end of its search) ([#347](https://github.com/Litote/motis-mcp-app/pull/347)) ([10030eb](https://github.com/Litote/motis-mcp-app/commit/10030ebbb372b2ea81b51532eb9f4d784783ba79))
* a train numbered with its category in one feed and without in another is shown once ("ICE 225" and "225" at Amsterdam Centraal), the twin with the most stops and its track kept ([#401](https://github.com/Litote/motis-mcp-app/pull/401)) ([25de634](https://github.com/Litote/motis-mcp-app/commit/25de6341ef31643711f333a05249c8e0d295caa0))
* a train split between two feeds is one itinerary, not a second one with a made-up transfer (the Trenitalia FR 6147 Paris → Avignon TGV via Lyon-St-Exupéry) ([#398](https://github.com/Litote/motis-mcp-app/pull/398)) ([4698ff1](https://github.com/Litote/motis-mcp-app/commit/4698ff1ade090b367e8ad2d12671512441705fd6))
* an internal reference of a feed as trip short name is not shown as the number of the trip ("REF~250426~181226~Itinéraire nominal complet" of the metro B of Lyon) ([#390](https://github.com/Litote/motis-mcp-app/pull/390)) ([b448312](https://github.com/Litote/motis-mcp-app/commit/b448312197c7129eb87237d9873be354fa916a16))
* **bot:** "vers" with ,D gives the departures towards a place, the help tells how to ask a line and a direction, and the reply tells the first three results ([#388](https://github.com/Litote/motis-mcp-app/pull/388)) ([2de5ee7](https://github.com/Litote/motis-mcp-app/commit/2de5ee78ca0d28040e45ac4b2770ef73cf107bad))
* **bot:** a place alone that is not a stop tried as a journey ("paris nantes"), its failures in the language of the reader ([#382](https://github.com/Litote/motis-mcp-app/pull/382)) ([7e46239](https://github.com/Litote/motis-mcp-app/commit/7e46239ca555220b86f33c08b8d9932bc9317517))
* **bot:** a request with a day answered instead of failing, and the replies to a request not answered telling what the bot read ([#408](https://github.com/Litote/motis-mcp-app/pull/408)) ([f0d985a](https://github.com/Litote/motis-mcp-app/commit/f0d985a6bc1f463a298d088f3ffa9cf52067f626))
* **ci:** the Mastodon bots deployed from the GitHub variable MASTODON_BOTS, and rel="me" links for the verified site of their profile ([#379](https://github.com/Litote/motis-mcp-app/pull/379)) ([91d13f2](https://github.com/Litote/motis-mcp-app/commit/91d13f2638defe22e70f9cb77e876e941ae40fe9))
* **feeds:** an SNCF feed answered with a 5xx downloaded once again 3 seconds later by the refresh ([#265](https://github.com/Litote/motis-mcp-app/pull/265)) ([4aa9c6c](https://github.com/Litote/motis-mcp-app/commit/4aa9c6caeb8d5cd2d0a7064bc01ce8f0bc068ce7))
* **lambda:** 1024 MB of memory and a heap capped at 60% of it; at 512 MB the heap of the native image went past the memory of the function, which froze until its timeout ([#256](https://github.com/Litote/motis-mcp-app/pull/256)) ([2393708](https://github.com/Litote/motis-mcp-app/commit/23937085622b659067b20316eecfab7a88e1fef0))
* **lambda:** a failed invocation no longer ends the loop of the runtime, the function timing out at 60 s ([#324](https://github.com/Litote/motis-mcp-app/pull/324)) ([dbd45f0](https://github.com/Litote/motis-mcp-app/commit/dbd45f059151c8e9fc0cf1204e5730a4e005edd0))
* **lambda:** ping answered by the native image, and the view of the tools minified again ([#416](https://github.com/Litote/motis-mcp-app/pull/416)) ([7d1a615](https://github.com/Litote/motis-mcp-app/commit/7d1a6159ef24e020849a084e2c832159f4eec269))
* **lambda:** resources/templates/list and the JSON-RPC errors answered by the native image, their serializers in its metadata ([#415](https://github.com/Litote/motis-mcp-app/pull/415)) ([3bd570e](https://github.com/Litote/motis-mcp-app/commit/3bd570ed04c684bc5df9bd27c47a8c005b31826a))
* RAIL the trains only in the departures and the journeys, not the metros MOTIS includes in it (the metro B of Lyon among the trains of Part-Dieu) ([#325](https://github.com/Litote/motis-mcp-app/pull/325)) ([f603bd3](https://github.com/Litote/motis-mcp-app/commit/f603bd3823de69306365843c010e82201d807b70))
* **server:** the stdio server stops at the end of a short input, the AOT training of the Docker image no longer hangs ([#225](https://github.com/Litote/motis-mcp-app/pull/225)) ([f01a609](https://github.com/Litote/motis-mcp-app/commit/f01a6092a8a8c1c96e72eccb0676d1b5d9e6d726))
* **server:** the trips drawn straight borrow only the shapes of the lines on the same tracks, not drawn straight ([#237](https://github.com/Litote/motis-mcp-app/pull/237)) ([bb566b2](https://github.com/Litote/motis-mcp-app/commit/bb566b236b68349a3979c5074e97703315e2f13f))
* the area of a place without its own name, in the suggestions of the pages of the views (Versailles, Île-de-France) ([#320](https://github.com/Litote/motis-mcp-app/pull/320)) ([b62f054](https://github.com/Litote/motis-mcp-app/commit/b62f054f2ed47d1f5abbde4ee988a423e2b76cab))
* the Claude page no longer says read-only, it describes report_problem, the tool of the views that sends a problem report ([#410](https://github.com/Litote/motis-mcp-app/pull/410)) ([6c96c19](https://github.com/Litote/motis-mcp-app/commit/6c96c19c4acb7d1eb09031566cb62f0ef393e4e4))
* the delays and cancellations of the SNCF real time in the trip details too, not only in the departures (TER 886710) ([#323](https://github.com/Litote/motis-mcp-app/pull/323)) ([672eb8d](https://github.com/Litote/motis-mcp-app/commit/672eb8d11dc5daf8b97dedf617969c9651d5eca3))
* the homonyms of a place told by their region, in the suggestions and the error of the pages of the views ([#316](https://github.com/Litote/motis-mcp-app/pull/316)) ([f34b828](https://github.com/Litote/motis-mcp-app/commit/f34b828894f46194332be6e5eb64fd6265962513))
* the IGN railways drawn over all of Europe below zoom 13, no longer cut at the edges of the map tiles crossing the bounding box of France (no railway north of Bremen nor east of Brunswick at zoom 6) ([#349](https://github.com/Litote/motis-mcp-app/pull/349)) ([fd15843](https://github.com/Litote/motis-mcp-app/commit/fd158434567769a656d59baa0691288bf4ac2863))
* the image and the text alternative of a URL describe the same result of the tool; a fixed time close to now is cached a minute ([#392](https://github.com/Litote/motis-mcp-app/pull/392)) ([637856e](https://github.com/Litote/motis-mcp-app/commit/637856e3fa5b88dc9ba14527027800d9a8f2027f))
* the image of the departures of a railway station draws its first tab, as the view opens on it (the TGV of Paris Gare de Lyon, not its RER) ([#381](https://github.com/Litote/motis-mcp-app/pull/381)) ([5bed586](https://github.com/Litote/motis-mcp-app/commit/5bed5861ae2a57321621d1063d9eff04e3d66c5d))
* the itinerary chosen in a journey view named in its link by its rank (itinerary=2), no longer by its times: a link leaving now showed a train gone since, the links with times still read ([#348](https://github.com/Litote/motis-mcp-app/pull/348)) ([7455c2b](https://github.com/Litote/motis-mcp-app/commit/7455c2b8030e04ea75f3725d1f21c588038e4050))
* the lines of an area only those that go through it, not those whose bounding box meets it (the RER A in Versailles) ([#317](https://github.com/Litote/motis-mcp-app/pull/317)) ([e3b3c49](https://github.com/Litote/motis-mcp-app/commit/e3b3c4923dbc4e67ef76485ae6411b1bb320499c))
* the nearby shapes cache kept compact and bounded by points ([#257](https://github.com/Litote/motis-mcp-app/pull/257)) ([cab5a5f](https://github.com/Litote/motis-mcp-app/commit/cab5a5ff19b1813e970bd6a5e959df070b6074d3))
* the pages /v calling their tool before being painted, the loader no longer replaced for an instant by the hint of the form between the connection to the server and the call (test of the loader no longer flaky) ([#352](https://github.com/Litote/motis-mcp-app/pull/352)) ([a20584e](https://github.com/Litote/motis-mcp-app/commit/a20584e796d8c9d2adeb9fc12abe6e91c0cf6cb8))
* the pages /v of the views without the link to the chat under the view (Ask the Errance bot) ([#354](https://github.com/Litote/motis-mcp-app/pull/354)) ([8e0fedf](https://github.com/Litote/motis-mcp-app/commit/8e0fedf8dd8adeeef2ec3ed9bb16d3c389a47295))
* the place chosen in a field of the pages of the views given at its position, not searched again by its text (Lyon, Auvergne-Rhône-Alpes) ([#321](https://github.com/Litote/motis-mcp-app/pull/321)) ([67ddb79](https://github.com/Litote/motis-mcp-app/commit/67ddb793f4061a7bb9af58a9a7927ddcf98677b3))
* the query of the SNCF trains written by feed on the dashboard accepted by Logs Insights, the field parsed from the deferred writes no longer named as the column of their sum ([#336](https://github.com/Litote/motis-mcp-app/pull/336)) ([f5d0a7d](https://github.com/Litote/motis-mcp-app/commit/f5d0a7d6bcaf8be93b0898bbfee2cdda12e19faf))
* the SNCF feeds read with a server silent up to 20 s (10 s by default in OkHttp, the SIRI Lite feed pausing longer since 8 December), their download failed early (network error, body cut) done again within 25 s of the start of the refresh, and each failed download logged with its progress ([#346](https://github.com/Litote/motis-mcp-app/pull/346)) ([de44ab5](https://github.com/Litote/motis-mcp-app/commit/de44ab58383202325435a77eb4990f8c380259c6))
* the stations of a city completed by those of the map around it named after it (Paris Gare de Lyon and Montparnasse, Lille Flandres and Europe), and a station of two feeds found by name listed once (Paris Nord) ([#333](https://github.com/Litote/motis-mcp-app/pull/333)) ([fcc1873](https://github.com/Litote/motis-mcp-app/commit/fcc1873987ddb4e6ab97e67d1fa25a884b7e9236))
* the stations of Japan in Latin letters, in English when the feed has no translation in the language ([#269](https://github.com/Litote/motis-mcp-app/pull/269)) ([06479b6](https://github.com/Litote/motis-mcp-app/commit/06479b636c428cc6915fcef02cebcbc77592463e))
* the stop of a city is one of its railway stations, not a stop of that name elsewhere (Lyon: Part-Dieu or Perrache, not a bus stop of Ottawa) ([#331](https://github.com/Litote/motis-mcp-app/pull/331)) ([0ba7aed](https://github.com/Litote/motis-mcp-app/commit/0ba7aedb21aeb55dba7815aab57ba91f8a111951))
* the TER BreizhGo trains readable on the SNCF board of a phone ([#270](https://github.com/Litote/motis-mcp-app/pull/270)) ([a49c915](https://github.com/Litote/motis-mcp-app/commit/a49c9153576766f025edec207b733c705d9de28c))
* the times of the structured results given with the offset of the time zone of their place, no longer in UTC: a model reading 17:35Z took it for the local time (departures of Porchefontaine said already gone at 18:33 in Paris) ([#342](https://github.com/Litote/motis-mcp-app/pull/342)) ([8627b78](https://github.com/Litote/motis-mcp-app/commit/8627b78282ca6d69cc32788cb60eb10d92858184))
* the tracks of the image of an SNCF board end before the legs of the letters of the title down its side (the "p" of "Départs") ([#391](https://github.com/Litote/motis-mcp-app/pull/391)) ([fb69c21](https://github.com/Litote/motis-mcp-app/commit/fb69c216932b2c03a91e84a347b1f345c6466c0f))
* the trains of the railway board image of a stop served by many buses ([#304](https://github.com/Litote/motis-mcp-app/pull/304)) ([7035634](https://github.com/Litote/motis-mcp-app/commit/7035634421e162bab852ba59c8166338ac98c8fb))
* the view of the tools no longer minified (1.6 MB), for the Claude directory review that refuses scrambled code ([#412](https://github.com/Litote/motis-mcp-app/pull/412)) ([807d5e1](https://github.com/Litote/motis-mcp-app/commit/807d5e105555f63fc31361adcc605d7255626301))
* the view of the tools no longer minified (1.6 MB), for the Claude directory review that refuses scrambled code ([#417](https://github.com/Litote/motis-mcp-app/pull/417)) ([7e6c21c](https://github.com/Litote/motis-mcp-app/commit/7e6c21ce398d32bc789093c8a98f10bc2ca90ff6))
* the views in a host giving its locale in the POSIX form (en_US, as ChatGPT on iOS), no longer failing to show their result, and the locale of the host in the problem reports ([#361](https://github.com/Litote/motis-mcp-app/pull/361)) ([e59d076](https://github.com/Litote/motis-mcp-app/commit/e59d0765b419034faa8d551c071e88fe1df9d907))
* the views on a phone: one fullscreen board at a time, the long line badges cut, the operators above their counts, a line titled in the language of the view ([#360](https://github.com/Litote/motis-mcp-app/pull/360)) ([d94b4d3](https://github.com/Litote/motis-mcp-app/commit/d94b4d3329b34c61e69f310afadb70f807e064d2))
* the views opened together on a cold Lambda no longer throttled: a reserved concurrency of 30, and the requests of the web client throttled (429) sent again ([#362](https://github.com/Litote/motis-mcp-app/pull/362)) ([1d2e91e](https://github.com/Litote/motis-mcp-app/commit/1d2e91eb7bc27a926597c70ee44ccb6643afd880))
* the writes deferred of the SNCF trains on the dashboard the most left by one refresh, not their sum counting a write again at each refresh until written ([#341](https://github.com/Litote/motis-mcp-app/pull/341)) ([8744d7d](https://github.com/Litote/motis-mcp-app/commit/8744d7da067ebbd180dd3ad0561605347a16698f))
* **ui:** a delay of the SNCF board on two lines rather than cut (retard / 20 min) ([#254](https://github.com/Litote/motis-mcp-app/pull/254)) ([d0c6d55](https://github.com/Litote/motis-mcp-app/commit/d0c6d55326389166b976cd228944ced2492f4fa0))
* **ui:** a tab, a page, a direction or a destination of the board loaded under the tabs only; in fullscreen, the destination filters the departures ([#250](https://github.com/Litote/motis-mcp-app/pull/250)) ([602c781](https://github.com/Litote/motis-mcp-app/commit/602c781ed2356685e339a2faf1b9640637723b9b))
* **ui:** no empty track square on a cancelled train without a track on the SNCF board ([#263](https://github.com/Litote/motis-mcp-app/pull/263)) ([552ab6a](https://github.com/Litote/motis-mcp-app/commit/552ab6a9d7f12a4f079ad47bc30e1fbb9408a5ec))
* **ui:** the board of a station drawn once, with all the departures of its tab; a board loaded less than a minute ago shown again at once ([#243](https://github.com/Litote/motis-mcp-app/pull/243)) ([a884c8b](https://github.com/Litote/motis-mcp-app/commit/a884c8bbe20f9251aad7f953de4c5ab289ea3415))
* **ui:** the trip opened from a departure lower down the fullscreen board brought into view on a phone ([#268](https://github.com/Litote/motis-mcp-app/pull/268)) ([b29ccf9](https://github.com/Litote/motis-mcp-app/commit/b29ccf9eb47d27fb8cb7d9b9f383a815592a25ce))
* **ui:** the web addresses written in the description of an alert are links ([#376](https://github.com/Litote/motis-mcp-app/pull/376)) ([81d0708](https://github.com/Litote/motis-mcp-app/commit/81d07083c0cfce8534c1504cdd20dbe88a6472af))
* **ui:** without a time asked, the departures and journeys of another day than today marked J+3, …: the next trains on Saturday no longer shown as of the day asked ([#259](https://github.com/Litote/motis-mcp-app/pull/259)) ([8387fba](https://github.com/Litote/motis-mcp-app/commit/8387fbaf79e488eda815f9522fa00ed1f36ccc69))
* **web:** a loader in the pages of the views while they connect and load their data ([#313](https://github.com/Litote/motis-mcp-app/pull/313)) ([2eba15a](https://github.com/Litote/motis-mcp-app/commit/2eba15a36a98ef51e22b51bc1b52a2a8734178c2))
* **web:** a main landmark on the home page, the chat and the views /v, for the screen readers (PageSpeed) ([#407](https://github.com/Litote/motis-mcp-app/pull/407)) ([ddfd435](https://github.com/Litote/motis-mcp-app/commit/ddfd43536eb6e8cd11f0452cb960e4c612e270df))
* **web:** no more CSP violation in the console of the chat: zod no longer probes eval (jitless) ([#258](https://github.com/Litote/motis-mcp-app/pull/258)) ([5ca9d5f](https://github.com/Litote/motis-mcp-app/commit/5ca9d5f723984e2f6e2efdf586cb9896f71490ac))
* **web:** no more CSP violation in the console: jitless set before zod is evaluated ([#373](https://github.com/Litote/motis-mcp-app/pull/373)) ([1af539f](https://github.com/Litote/motis-mcp-app/commit/1af539f1a90e3db9365b5b04fe0b1ae742498572))
* **web:** the credit of an embedded view at the bottom of its frame while the view loads, no longer in the middle ([#418](https://github.com/Litote/motis-mcp-app/pull/418)) ([7e3b32a](https://github.com/Litote/motis-mcp-app/commit/7e3b32a2b55dfabeb5f792d76d6a0f01111c4908))
* **web:** the Glama connector claim served at /mcp/.well-known/glama.json ([#227](https://github.com/Litote/motis-mcp-app/pull/227)) ([98d4ef9](https://github.com/Litote/motis-mcp-app/commit/98d4ef9575a19a3f4c263044d1349f7f2878154a))
* **web:** the MCP endpoint out of the crawl (robots.txt), a missing file of the site answered 404 rather than 403 ([#413](https://github.com/Litote/motis-mcp-app/pull/413)) ([a4df940](https://github.com/Litote/motis-mcp-app/commit/a4df9404ee19ec408657d2cbd750068a50ec8285))
* **web:** the name of the instance shown from the start, and in the header of the chat ([#378](https://github.com/Litote/motis-mcp-app/pull/378)) ([ce4b415](https://github.com/Litote/motis-mcp-app/commit/ce4b415e3cb1f6162c28ee215206ad67fdcbf1df))
* **web:** the text written under a view no longer scrolls it out of the chat: the question sent goes to the top, the answer is not followed ([#261](https://github.com/Litote/motis-mcp-app/pull/261)) ([f0d7f68](https://github.com/Litote/motis-mcp-app/commit/f0d7f687153d38ae07749dd1434d05fa9a15dfa0))


### Performance Improvements

* **server:** the real-time feeds served stale while downloaded again in the background, 16 calls at once to a data source ([#240](https://github.com/Litote/motis-mcp-app/pull/240)) ([661bc3f](https://github.com/Litote/motis-mcp-app/commit/661bc3f202af314e8356e5e61ed7cfa95b71279d))
* **server:** the SNCF feeds loaded when a Lambda instance starts, and served stale while read again from the store ([#305](https://github.com/Litote/motis-mcp-app/pull/305)) ([5350164](https://github.com/Litote/motis-mcp-app/commit/53501640a60473bd09269cd9f0a70a4de4ef454f))


### Code Refactoring

* the AWS code in the Lambda only, the process server in a docker module, the shared server in core ([#315](https://github.com/Litote/motis-mcp-app/pull/315)) ([0624f85](https://github.com/Litote/motis-mcp-app/commit/0624f85edc6792d41abe31dd9b0bebf780e89fa6))
* the state of the SNCF trains written kept in their DynamoDB table, the feeds bucket removed ([#327](https://github.com/Litote/motis-mcp-app/pull/327)) ([ba7e14c](https://github.com/Litote/motis-mcp-app/commit/ba7e14cfacaccc389f16824089c1cc36efa1806a))

## [0.2.0](https://github.com/Litote/motis-mcp-app/compare/v0.1.0...v0.2.0) (2026-11-30)


### Features

* **infra:** a CloudWatch dashboard of the Lambda: calls, duration, cold starts and errors, in the free tier ([#222](https://github.com/Litote/motis-mcp-app/pull/222)) ([8431038](https://github.com/Litote/motis-mcp-app/commit/843103835e4d361b2c6b6d84596bc3ed39dc230a))
* plugin package ([#206](https://github.com/Litote/motis-mcp-app/pull/206)) ([1b09e7c](https://github.com/Litote/motis-mcp-app/commit/1b09e7c845816e03c8ae6d7f7cc580265deadd65))
* review metadata of the OpenAI plugin ([#208](https://github.com/Litote/motis-mcp-app/pull/208)) ([ee48e3e](https://github.com/Litote/motis-mcp-app/commit/ee48e3ec289301e56c1dbe8416651e770e3af13c))
* **web:** link previews of the hosted web chat ([#211](https://github.com/Litote/motis-mcp-app/pull/211)) ([ce6b1ad](https://github.com/Litote/motis-mcp-app/commit/ce6b1adf6ed5678a40cf7cab227aa731fd12c8d2))
* **web:** terms of use and privacy policy dedicated to the MCP apps ([#207](https://github.com/Litote/motis-mcp-app/pull/207)) ([125ccb8](https://github.com/Litote/motis-mcp-app/commit/125ccb82b5ac96349e8e6d3bfb3ce27d37ddf1f1))
* **web:** the page of Errance for Claude ([#219](https://github.com/Litote/motis-mcp-app/pull/219)) ([0bb5959](https://github.com/Litote/motis-mcp-app/commit/0bb5959c74b76b3079abfabeaebff60681ac43b3))


### Bug Fixes

* ChatGPT calls rentals for the shared bikes near a place ([#210](https://github.com/Litote/motis-mcp-app/pull/210)) ([79c1129](https://github.com/Litote/motis-mcp-app/commit/79c1129c1f5e600ea90e587e0254a5ff1358ff2c))
* **ci:** the hidden .well-known directory in the web dist artifact ([#209](https://github.com/Litote/motis-mcp-app/pull/209)) ([529461a](https://github.com/Litote/motis-mcp-app/commit/529461a6a9ff4b79478bad90276b7b389f3b9f63))
* **infra:** fix custom origins and endpoint - [#188](https://github.com/Litote/motis-mcp-app/pull/188) ([c05fcd7](https://github.com/Litote/motis-mcp-app/commit/c05fcd76f68938c01ac8611d6dd33306e5eda8ba))
* keep the data for the views only out of the model context ([#202](https://github.com/Litote/motis-mcp-app/pull/202)) ([908e818](https://github.com/Litote/motis-mcp-app/commit/908e818e19905d9a83e4637efec8eb35fc21af8a))
* **lambda:** the logo in the native image (serverInfo.icons), and a ChatGPT-sized logo ([#203](https://github.com/Litote/motis-mcp-app/pull/203)) ([87bb560](https://github.com/Litote/motis-mcp-app/commit/87bb560a196f4499f89d6c0f2cc1152e6d3a671e))
* **server:** a train ends at its announced destination, in departures and trip details ([#217](https://github.com/Litote/motis-mcp-app/pull/217)) ([b99a44f](https://github.com/Litote/motis-mcp-app/commit/b99a44fd8e8978bc0c03845d54ef202edd59727d))
* **server:** a train of two feeds kept once when its twins are on two pages of a station board ([#213](https://github.com/Litote/motis-mcp-app/pull/213)) ([883d751](https://github.com/Litote/motis-mcp-app/commit/883d7515f64d3ddfc8a8c78ad77e319980e3cb60))
* **server:** the departures of lines of a station asked without modes read the pages of their modes ([#220](https://github.com/Litote/motis-mcp-app/pull/220)) ([f0f372e](https://github.com/Litote/motis-mcp-app/commit/f0f372e5ad1dfe118dcb31411d7dc5873648cb44))
* the board of a station asked with modes or lines by the model keeps the tabs of the whole station ([#212](https://github.com/Litote/motis-mcp-app/pull/212)) ([42e7360](https://github.com/Litote/motis-mcp-app/commit/42e7360f653a422e7d8b7068593bbe341d53a5b8))
* **web:** at most 3 models asked to OpenRouter, the selected one and 2 fallbacks ([#223](https://github.com/Litote/motis-mcp-app/pull/223)) ([22e89d0](https://github.com/Litote/motis-mcp-app/commit/22e89d011e4e22696d534b91be9b50f63008d94d))
* **web:** serve a favicon ([#204](https://github.com/Litote/motis-mcp-app/pull/204)) ([4859061](https://github.com/Litote/motis-mcp-app/commit/4859061dbbf6d3431f60fbe80ae9875ac5b4ffc8))


### Performance Improvements

* **docker:** a Java runtime made with jlink and an AOT cache, the JVM warnings on stderr ([#189](https://github.com/Litote/motis-mcp-app/pull/189)) ([19886a4](https://github.com/Litote/motis-mcp-app/commit/19886a41235003e350c22a7d293635699d10ee50))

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
