# Views without an assistant

The views of the tools (departure boards, journeys, maps…) can be opened without an assistant, from a URL: the page
calls the tool with the arguments of the URL and shows its view, as the chat does after a tool call of the model. A form
changes the arguments, and the URL of the page is its permalink. No model is called, no account is needed.

```
https://errance.litote.org/v/departures?stop=Lyon%20Part-Dieu
https://errance.litote.org/v/journey?from=Lyon%20Part-Dieu&to=Grenoble
```

The same page can be embedded in another site with an iframe, and shared on social networks: its link preview is an
image of the result (see [Images of the results](IMAGES.md)).

## Views

| View         | Tool            | Arguments |
|--------------|-----------------|-----------|
| `departures` | `departures`    | `stop` (or `stopId`), `time`, `arriveBy`, `count`, `modes`, `station`, `lines`, `via` |
| `journey`    | `plan_journey`  | `from` (or `position`, `lat,lon`), `to`, `time`, `arriveBy`, `modes`, `maxTransfers`, `wheelchair`, `count`… |
| `area`       | `explore_area`  | `place`, `radiusKm` (or `minLat`, `minLon`, `maxLat`, `maxLon`), `modes` |
| `reach`      | `reachability`  | `place`, `maxTravelTimeMinutes`, `time`, `arriveBy`, `maxTransfers`, `modes` |
| `rentals`    | `rentals`       | `place`, `radiusKm` (or `minLat`, `minLon`, `maxLat`, `maxLon`), `providers`, `withVehicles` |
| `trip`       | `trip_details`  | `tripId` (given by a departure or a journey) |
| `line`       | `route_details` | `routeIdx` (given by an area) |

The arguments are those of the tool (see the [MCP server reference](MCP-SERVER.md)): booleans as `true`, lists
comma-separated (`modes=TRAM,BUS`), dates in ISO-8601, with an offset or in the local time of the place
(`time=2026-12-24T18:00`). An argument the tool does not know is ignored.

The page itself takes:

| Parameter | Default                    | Description |
|-----------|----------------------------|-------------|
| `lang`    | the language of the browser | Language of the texts and of the names of the places (`fr`, `de`, `ja`…). Not remembered. |
| `theme`   | the theme of the browser    | `light` or `dark`. Not remembered. |
| `embed`   | —                           | `1`: the view only, without the header and the form, for an iframe. |
| `form`    | `0` with a search in the URL | `0`: the result only, without the header, the form and the **Share** panel. `1`: with them. |

Without its required arguments (`stop` or `stopId`, `from` and `to`, `place` or the bounds of an area…), the page shows
only its form. With them, it shows only the result, with a button (a pen) to show the form, which also comes back with
an error or a place to choose, and stays once a search is made with it. A trip, a line and a page opened on its **Share**
panel (`share=1`) keep the header and the panel.

In any assistant (the web chat, Claude, ChatGPT…), the **Share** button of a view opens its page in a new tab, its
**Share** panel open (`share=1`): the page of what the view shows (a line opened on a map, another tab of a board…), with
the arguments of its tool call but the position of the user (`position`, any place given as `lat,lon` and the bounds of
an area), not shared. The button is shown when the server knows the public address of the web app (`MOTIS_PUBLIC_URL`),
not on the page itself, nor for a call without arguments left to share.

On its page, the view has no **Share** button: it tells the page what it shows (`ui/update-model-context`, structured
content `errance/shared`: `{ tool, args, initial }`), and the page follows what the user changes in it, without calling
the tool again. What the view resolves before the user acts (a stop id, the tab of a station…) is not in the URL. Another
destination or tab of a board, providers hidden: the URL and the form of the page, and its **Share** panel. A trip or a
line opened from the view: the **Share** panel only, the page staying the same view.

In the web chat (host context `errance/history`), the view tells how many screens it has to go back to (structured content
`errance/back`: 1 with a train opened in place of its board, or beside it in fullscreen), which the chat keeps in the history of the browser: Back
shows the board again (`errance/back` in the host context, the number of screens left).

## Share

The **Share** panel of a page gives its link, the code to embed it and, for a departures board or a journey, its images
and their text alternative.

On Mastodon (and the other sites reading [Open Graph](https://ogp.me/)), the link of a page shows a preview:

- a departures board, a journey: its image (`/img/departures.png?…&layout=card`, `/img/journey.png?…`) at the time of
  the post, rounded to 5 minutes (or at the `time` of the URL, when it is an instant; for a journey, a local `time`
  too, read in the time zone of its origin), dark when the URL asks the dark theme (`theme=dark`);
- the other views, a board without stop, a journey without its two places, a name in a script the images cannot draw
  (Chinese, Arabic…), a server without the native library of the images: the image of the site, for now.

A post with an image attached has no link preview: attach the image of the board or journey instead (`layout=full`),
with its text alternative as its description.

## Embed in a site

```html
<iframe
  src="https://errance.litote.org/v/departures?stop=Lyon%20Part-Dieu&embed=1&lang=fr"
  title="Departures from Lyon Part-Dieu"
  width="100%" height="600" style="border: 0"
  loading="lazy"></iframe>
```

The embedded page shows the view and, under it, a credit line: a link to its full page (**View on Errance**) and the
source of the data (**Data Transitous**, linked to https://transitous.org/sources/ as the
[usage policy of Transitous](https://transitous.org/api/) requires; the host of the MOTIS server for another one, given
by its `server_info` tool). The images write the source the same way in their footer (`data Transitous`, in their
language). The view itself runs in a sandboxed frame of another origin, as in the chat: it cannot reach the embedding
site, which cannot reach it either.

The page `/v/embed` ([errance.litote.org/v/embed](https://errance.litote.org/v/embed)) tells the sites how to embed
the views, in every language of the web app, with the address of the server (`web/src/viewer/EmbedHelp.tsx`): it is
linked from the **Share** panel, under the embed code, and from the footer of the home page of the chat (**Embed in your
site**).

### Height

The height of a view depends on its result (a board of 20 departures is longer than one of 5). The embedded page sends
its height to the embedding page as a message, `{ type: "errance:resize", height }` (in CSS pixels), each time it
changes. To follow it:

```html
<iframe id="departures" src="https://errance.litote.org/v/departures?stop=Lyon%20Part-Dieu&embed=1"
  title="Departures" width="100%" height="600" style="border: 0"></iframe>
<script>
  window.addEventListener("message", (event) => {
    if (event.origin !== "https://errance.litote.org" || event.data?.type !== "errance:resize") return;
    const frame = document.getElementById("departures");
    if (event.source === frame.contentWindow) frame.height = String(event.data.height);
  });
</script>
```

The message is sent to the origin of the embedding page only, known from the browser, or else from the referrer: with
`referrerpolicy="no-referrer"` on the iframe, it is not sent in Firefox.

Without it, the iframe keeps its height and the view scrolls inside it.

### Content Security Policy

A site with a Content Security Policy allows the frame with `frame-src https://errance.litote.org`. The pages `/v` can
be embedded by any site (`frame-ancestors *`); the chat itself cannot be embedded.

## How it works

The page `/v/<view>` is written by the MCP server (`core/…/render/ViewPages.kt`): its title and its link preview
(`og:*` tags) come from the arguments of the URL, without calling the tool, and its script is the viewer of the web app
(`web/src/viewer/`, built at the stable path `/viewer/viewer.js`). The viewer connects to the MCP endpoint, calls the
tool, and shows its view in the sandbox of the chat (`McpAppView`).

The page also tells its viewer what it would ask the MCP server first (`core/…/render/PageServer.kt`): its tools and its view.
The tool is then called without handshake, and the HTML of the view is read at `/v/app/<version>.html`, kept by the browser for
good. The viewer and the MCP server of the page must be the same instance (`MCP_URL`, `MCP_UPSTREAM`).

| Deployment                     | Pages `/v` and images `/img`                                                       |
|--------------------------------|------------------------------------------------------------------------------------|
| AWS ([infra/](../infra/))      | CloudFront to the Lambda, cached a minute by query string (`infra/web.tf`)          |
| Docker ([self-hosting](SELF-HOSTING.md)) | nginx of the web image to the MCP server (`MCP_UPSTREAM`), with the `X-Forwarded-Host` and `X-Forwarded-Proto` of a reverse proxy in front of it |
| Development                    | `npm run dev` in `web/`, then http://localhost:5173/viewer.html?view=departures&stop=… (the link of the chat opens it) |
