# Images of the results

The HTTP server (and the Lambda) makes images of the results of the tools, without an assistant: to attach them to a
post (e.g. on Mastodon), or as the preview of a link. An image comes with its text alternative, for the people who cannot
see it.

```
GET /img/departures.png?stop=Lyon%20Part-Dieu&lang=fr      the image (PNG)
GET /img/departures.txt?stop=Lyon%20Part-Dieu&lang=fr      its text alternative (plain text, UTF-8)
```

The departures board is the first view with an image; the others will follow. A French railway station is drawn like
the boards of the SNCF stations, as in the view: blue for the departures, green for the arrivals, the logo of the brand
or the pictogram of the Île-de-France line, the number of the train (the mission code of a RER train) or its state when
late or cancelled, the stops of the trip, the track in a box. The other stations have the generic board of the views.

## Arguments

| Argument   | Default | Description |
|------------|---------|-------------|
| `stop`     | —       | Stop name, resolved by geocoding as in the `departures` tool. |
| `stopId`   | —       | Exact stop id, instead of `stop`. |
| `at`       | now     | Time of the board, an ISO-8601 instant (`2026-12-05T13:05:00Z`). A URL with `at` always gives the same image. |
| `arriveBy` | `false` | `true`: the arrivals instead of the departures. |
| `layout`   | `card`  | `card`: 1200×630, the first 5 departures in big type, for a link preview. `full`: 1280 wide, all the departures asked, to attach to a post. |
| `count`    | 10      | Departures of a `full` image (1 to 30). |
| `station`, `lines`, `modes`, `via` | — | As the arguments of the `departures` tool (`lines`, `modes`: comma-separated). |
| `lang`     | `en`    | Language of the texts: one of the views written in Latin, Greek or Cyrillic letters (`fr`, `de`, `es`, `it`, `nl`, `pt`, `ru`, `uk`…). Arabic, Chinese, Japanese and Korean fall back to English: the embedded font has not their letters. |

The answer is cached a minute (an hour with `at`): every Mastodon server fetches the preview of a link by itself, within
seconds of the post. An invalid argument is a `400`, an unknown stop a `404`, with the message of the tool, cached a
minute. A failure of MOTIS is a `502` or a `503`, not cached: the next request may work.

The embedded fonts have the Latin, Greek and Cyrillic letters only: a board with a name in other letters (Chinese,
Japanese, Arabic…) has no image, a `422`, rather than blank names; as a link preview (asked with `layout=card`, as the pages `/v` do), a redirection
(`302`) to the image of the site. Its text alternative works.

## Mastodon

- **Attached to a post**: download the image with `layout=full`, attach it, and paste its text alternative as the
  description of the image. Mastodon takes up to 4 images by post, of at most 16 MB and 3840×2160 pixels.
- **Link preview**: Mastodon shows the `og:image` of the first link of a post, shrunk to about 640×360: the `card`
  layout is made for it, and is the preview of the page of a board (`/v/departures?stop=…`, see
  [Views without an assistant](EMBED.md)). A post with an image attached has no link preview.

The preview stays on each Mastodon server for about two weeks: the time of the data is written on the image.

## How they are made

The tool is called in the process, with the arguments of the URL (`render/SharedImages.kt`). Its result is drawn in SVG
by Kotlin (`render/DeparturesImage.kt`), with the embedded Noto Sans fonts (whose widths lay out the texts), and
rasterized by [resvg](https://github.com/linebender/resvg) through the Foreign Function and Memory API
(`render/Resvg.kt`), into a PNG (`render/Png.kt`). The texts are the translations of the views
(`ui/src/shared/locales`).

The board of a station and what is shown of its trains (brand, number, logo, pictogram, mission code) are computed once
by the server (`dto/Trains.kt`), in the results of the tools (`board`, `train`): the views and the images draw them the
same way. The SNCF board (`render/SncfBoard.kt`) embeds the logos and pictograms of the views (`ui/src/shared/sncf`,
GPL v3, copied in the resources of the server).

resvg is a native library, `libresvg.so`, built from its release archive by [native/resvg](../native/resvg/Dockerfile)
(Docker, for the platform of the build):

```shell
./gradlew :server:buildResvg        # native/build/<arch>/libresvg.so, used by the tests
make -C infra resvg                 # the same, for the architecture of the Lambda
```

The server looks for it at `MOTIS_RESVG_LIBRARY`, else as `libresvg.so` in the library path (`lib/` of the Lambda zip).
Without it, the server works and the images answer `503` (the text alternatives still work). The Docker image of the
server includes it.
