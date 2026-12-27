# Images of the results

The HTTP server (and the Lambda) makes images of the results of the tools, without an assistant: to attach them to a
post (e.g. on Mastodon), or as the preview of a link. An image comes with its text alternative, for the people who cannot
see it.

```
GET /img/departures.png?stop=Lyon%20Part-Dieu&lang=fr      the image (PNG)
GET /img/departures.txt?stop=Lyon%20Part-Dieu&lang=fr      its text alternative (plain text, UTF-8)
GET /img/journey.png?from=Paris&to=Frankfurt&lang=fr       the itineraries of a journey
```

The departures board and the journeys have an image; the other views will follow.

## Departures

A railway station is drawn like the boards of the stations of its country, as in the view, with its trains only (in
the order of their scheduled times):

- France (SNCF): blue for the departures, green for the arrivals, the logo of the brand or the pictogram of the
  Île-de-France line, the number of the train (the mission code of a RER train) or its state when late or cancelled,
  the stops of the trip, the track in a box;
- Germany (DB): black on yellow (on white for the arrivals), the long-distance trains in red, the stops with their times;
- Switzerland (SBB): white on blue under "Départ Abfahrt Partenza", the pictogram of the category, the remarks in yellow;
- Belgium (SNCB / NMBS): white on blue, the delays in yellow ("+5'"), the track in a white box;
- the Netherlands (NS): white on blue, the track on yellow, the type of train and its operator;
- Italy (RFI): the column labels on yellow, the rows pale yellow and grey, the brand of the train (Frecciarossa, Italo);
- Spain (Adif): "Salidas DEPARTURES", the bilingual column labels in green, the operator over the product ("renfe" over
  "AVE");
- the United Kingdom (National Rail): navy on white, "On time" in green, the expected time or "Cancelled" in red.

The other stops (and a station without trains among its departures) have the generic board of the views.

| Argument   | Default | Description |
|------------|---------|-------------|
| `stop`     | —       | Stop name, resolved by geocoding as in the `departures` tool. |
| `stopId`   | —       | Exact stop id, instead of `stop`. |
| `at`       | now     | Time of the board, an ISO-8601 instant (`2026-12-05T13:05:00Z`). A URL with `at` gives the same image for an hour, a minute when `at` is close to now (see [Answers](#answers)). |
| `time`     | —       | Instead of `at`, a local date-time without offset (`2026-12-24T18:00`), read in the time zone of the stop as the tool does. |
| `arriveBy` | `false` | `true`: the arrivals instead of the departures. |
| `layout`   | `card`  | `card`: 1200×630, the first 5 departures in big type, for a link preview. `full`: 1280 wide, all the departures asked, to attach to a post. |
| `count`    | 10      | Departures of a `full` image (1 to 30). |
| `theme`    | `light` | `light` or `dark`: the colors of the views in that theme. The boards of the countries keep the colors of their stations. |
| `station`, `lines`, `modes`, `via` | — | As the arguments of the `departures` tool (`lines`, `modes`: comma-separated). |
| `lang`     | `en`    | Language of the texts: one of the views written in Latin, Greek or Cyrillic letters (`fr`, `de`, `es`, `it`, `nl`, `pt`, `ru`, `uk`…). Arabic, Chinese, Japanese and Korean fall back to English: the embedded font has not their letters. |

## Journeys

The itineraries of `plan_journey`, as in the list of the view: their times, duration and transfers, the badges of their
lines. The `full` image adds the detail of the first one: its stops, tracks and legs, beside their paths (the map of the
view without its background).

| Argument   | Default | Description |
|------------|---------|-------------|
| `from`, `to` | —     | The two places, as the arguments of the `plan_journey` tool: names, stop ids or `lat,lon`. |
| `position` | —       | Position of the user, `lat,lon`: the origin without `from`, as in the tool. |
| `at`       | now     | Time of the departure (of the arrival with `arriveBy`), an ISO-8601 instant. |
| `time`     | —       | Instead of `at`, a local date-time without offset (`2026-12-24T18:00`), read in the time zone of the origin as the tool does. |
| `arriveBy` | `false` | `true`: `at` (`time`) is the latest arrival. |
| `modes`    | —       | Allowed transit modes, comma-separated, as in the tool. |
| `until`, `maxTransfers`, `maxWalkMinutes`, `walkingSpeed`, `wheelchair`, `transferMargin`, `bike` | — | As the arguments of the `plan_journey` tool: the itineraries of the image are those of the page. |
| `layout`   | `card`  | `card`: 1200×630, the first 4 itineraries. `full`: 1280 wide, the itineraries and the detail of the first one. |
| `count`    | 5       | Itineraries of a `full` image (1 to 10). |
| `theme`    | `light` | `light` or `dark`, as for the departures. |
| `lang`     | `en`    | As for the departures. |

## Answers

The answer is cached a minute: every Mastodon server fetches the preview of a link by itself, within
seconds of the post. An invalid argument is a `400`, an unknown stop or place a `404`, with the message of the tool, cached a
minute. A failure of MOTIS is a `502` or a `503`, not cached: the next request may work.

A time fixed by the URL (`at`, or the local `time`, read in the time zone of the place) keeps the answer an hour, unless
it is in the hours of the real time, from an hour before now to 3 hours after it: their delays, cancellations and tracks
change within minutes, the answer is then cached a minute. A time to come is kept until it enters them (half an hour for a
time 3 hours and a half from now).

The result of the tool is kept as long as the answer, by its arguments: the image, the text alternative and the two
themes of a URL describe the same result, and not two answers of MOTIS that its real time made differ, also when two
Lambda instances answer them (the shared cache of the Lambda).

The embedded fonts have the Latin, Greek and Cyrillic letters only: a board or journey with a name in other letters (Chinese,
Japanese, Arabic…) has no image, a `422`, rather than blank names; as a link preview (asked with `layout=card`, as the pages `/v` do), a redirection
(`302`) to the image of the site. Its text alternative works.

## Mastodon

- **Attached to a post**: download the image with `layout=full`, attach it, and paste its text alternative as the
  description of the image. Mastodon takes up to 4 images by post, of at most 16 MB and 3840×2160 pixels.
- **Link preview**: Mastodon shows the `og:image` of the first link of a post, shrunk to about 640×360: the `card`
  layout is made for it, and is the preview of the page of a board or journey (`/v/departures?stop=…`, see
  [Views without an assistant](EMBED.md)). A post with an image attached has no link preview.

The preview stays on each Mastodon server for about two weeks: the time of the data is written on the image.

A [Mastodon bot](MASTODON-BOT.md) answers the mentions of its account with these images.

## How they are made

The tool is called in the process, with the arguments of the URL (`render/SharedImages.kt`). Its result is drawn in SVG
by Kotlin (`render/DeparturesImage.kt`, the boards of the countries in `render/SncfBoard.kt` and
`render/CountryBoardImage.kt` with a file a board, `render/JourneyImage.kt`), with the embedded Noto Sans fonts (whose widths lay out the texts), and
rasterized by [resvg](https://github.com/linebender/resvg) through the Foreign Function and Memory API
(`render/Resvg.kt`), into a PNG (`render/Png.kt`). The texts are the translations of the views
(`ui/src/shared/locales`), with their plural forms. The paths of the legs of a journey are those of its view, in the
`_meta` of the result of the tool.

The board of a station and what is shown of its trains (brand, number, logo, pictogram, mission code) are computed once
by the server (`dto/Trains.kt`), in the results of the tools (`board`, `train`): the views and the images draw them the
same way. The SNCF board (`render/SncfBoard.kt`) embeds the logos and pictograms of the views (`ui/src/shared/sncf`,
GPL v3, copied in the resources of the server).

resvg is a native library, `libresvg.so`, built from its release archive by [native/resvg](../native/resvg/Dockerfile)
(Docker, for the platform of the build):

```shell
./gradlew :core:buildResvg        # native/build/<arch>/libresvg.so, used by the tests
make -C infra resvg                 # the same, for the architecture of the Lambda
```

The server looks for it at `MOTIS_RESVG_LIBRARY`, else as `libresvg.so` in the library path (`lib/` of the Lambda zip).
Without it, the server works and the images answer `503` (the text alternatives still work). The Docker image of the
server includes it.
