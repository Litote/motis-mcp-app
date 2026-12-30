# Mastodon bot

A Mastodon account that answers its mentions asking for the next departures of a stop or for a journey, with the result
as text in reply to the mention, or its image ([Images to share](IMAGES.md)) and its text alternative for the accounts
that asked the images (`/image`). One deployment can run several bots, each on its own Mastodon server.

## Asking

Mention the bot with a request, one item per line (the Return key is on every keyboard of a phone), in any order:

```
@bot Paris
Avignon
demain 8h
```

- a place alone on its line: one for its departures, two (the first and the last) for a journey;
- a day or an hour alone (`demain`, `18h`, `maintenant`), with `A` after it for the arrivals, or a journey arriving by
  that time (`demain 18h A`, or `demain <18h`);
- `A` or `D` alone (arrivals, departures), or the word of departures or arrivals of the language;
- a line (`ligne 14`, `line 14`, `Linie S5`…) or the place where the departures go, where the arrivals come from
  (`> Gare du Nord`, `direction Gare du Nord`, `Richtung Spandau`…): only those departures of the place. A word that also
  gives a journey (`vers`, `to`, `nach`) is a destination only with a line, `A` or `D`: `Lille` then `vers Paris` is a
  journey. The help says it, with a sentence of a line and a direction in each language.

On one line, the short syntax is the same in every language:

| Request                                       | Answer                                    |
|-----------------------------------------------|-------------------------------------------|
| `@bot Avignon TGV` (or `@bot Avignon TGV,D`)  | the next departures of the stop           |
| `@bot Avignon TGV,A`                          | its next arrivals                         |
| `@bot Avignon TGV;demain 8h` (or `…,A`)       | its departures (arrivals) from that time  |
| `@bot Paris Gare de Lyon.Avignon`             | the next journeys                         |
| `@bot Paris Gare de Lyon.Avignon;demain 8h`   | the journeys leaving from that time       |
| `@bot Paris.Avignon;<18h` (or `;18h,A`)       | the journeys arriving before that time    |
| `@bot Montparnasse,D 4>Gare du Nord`         | the departures of line 4 to Gare du Nord  |
| `@bot Montparnasse,D 4`, `@bot Avignon TGV,D>Lyon` | those of a line, to a place         |
| `@bot Avignon TGV,A>Paris`                    | the arrivals coming from Paris            |
| `@bot /train 8414 Bordeaux`                   | the stops of the train 8414               |
| `@bot /train JILL Austerlitz`                 | the stops of the next RER C JILL          |
| `@bot /image` (or `/images`), `@bot /texte`   | the replies to the account with images from now on, or as text again |
| `@bot Avignon TGV,I`, `@bot Avignon TGV,DI`    | one reply with its image                  |
| `@bot Avignon TGV,T`, `@bot Avignon TGV,DT`    | one reply without image, after `/image`   |
| `@bot Montparnasse,ID 4>Gare du Nord`         | the flags combined after a single comma   |
| `@bot help`                                   | how to ask, and the link of the page `/v/bot` |

- The fields of one line: `Place[.Place][;Time][,Flags][ line][>place]`. All that follows the semicolon (or `；`, `؛`)
  is the time, never a place: written otherwise than the words of a time of the language (`Avignon;lundi`), the bot
  says it did not understand it. After a space, the words of a time are read too (`Paris.Avignon demain 8h`), as
  long as they are words of the language. A point separates the two places of a journey, with or without a space after it (the double space of a phone). The
  point of an abbreviation (`St. Gallen`) or of an hour (`8.30`) is tried last.
- `<` before an hour (`<18h`, `< 18h`) asks a journey arriving by that time, in every language and in the sentences
  too (`de Lille à Paris <9h30`): unlike `,A`, it is not the arrivals of a stop.
- `,A` (arrivals, or a journey arriving by its time) and `,D` (departures) come last, the same in every language. Any
  other comma stays in the name of the place (`Paris, Gare de Lyon`). With `,D`, a word that also gives a journey is a
  destination (`Montparnasse vers Gare du Nord,D`: departures); with `,A`, a journey arriving by its time (`Lille vers
  Paris 18h,A`).
- After `,D` or `,A` (the letter right after the comma), a line, then `>` and a place: departures of that line, through
  that place (after the stop; before it for arrivals). The words of the language work there too (`Montparnasse,D vers
  Gare du Nord`, `Montparnasse,D ligne 4 direction Gare du Nord`). The line is looked for among all the stops of the station
  (within 200 m), as the station names it or as written without its mode (`14` for `M14`, `rer a` for `RER A`); the
  place as a name of a stop, or as words of it (`Saint-Lazare` for `Gare Saint-Lazare`) when nothing else matches. When
  none of the next departures (four pages of results) matches, the reply is a text listing their destinations and
  lines, with the link of the whole board.
- `/train <number> <station>`, then a day or an hour if any (`/train 8414 Bordeaux demain 17h`): the stops of a train
  by its number, or by the mission code of an Île-de-France RER or Transilien train, in capitals (`/train JILL
  Austerlitz`: its headsign in the feed of Île-de-France Mobilités; either of the two numbers of a RER changing them on
  its way, `147238-147239`, works too). MOTIS does not search a trip by its number: the trains of the station (within 200 m) are read, in the
  next hours around the time asked (now by default), then the rest of the day, and filtered by their number; the station
  is required. Several runs of the number: the one closest in time to the time asked; other trains of that number
  (another operator or destination) are listed in a line after its stops. The reply is a text, without image, linked to
  the page of the trip (`/v/trip?tripId=…`), the same run whenever it is opened. The `trip_details` tool takes the same
  `train` and `stop`.
- The replies are text by default: the result as text, its image not drawn. `/image` (or `/images`) asks the image for
  every reply to the account, until `/texte` (or `/text`); the choice is kept a year after it was made
  (`pref#image#<bot>#<account>` in the table of the bot state). `,I`, at the end or before or after `,A` and `,D`, or with
  them after a single comma in any order (`Paris.Avignon;18h,I`, `Châtelet,D,I`, `Châtelet,DI`, `Montparnasse,ID 4`), asks the image of one reply, whatever the choice of the account; `,T` one
  reply without image (both: without). The same in every language.
- A time (`8h`, `8:15`, `8.30`, `8am`, `kl. 8`, `8時30分`, `20 heures`) is in the time zone of the place. A time already
  past there by more than an hour is the next day's. `tomorrow`, `demain`, `morgen`… and the dates (`2026-12-24`, `24/12`, `24/12/2026`;
  day and month in the order of the language, the other one when only it gives a date: `12/24`; without year, the next
  one to come) give the day; `now`, `maintenant`, `jetzt`… the current time, as without time.

The bot speaks the languages of motis-mcp-app: English, French, German, Spanish, Italian, Dutch, Portuguese, Polish, Czech,
Danish, Swedish, Norwegian, Finnish, Hungarian, Romanian, Turkish, Greek, Russian, Ukrainian, Arabic, Japanese, Korean
and Chinese (simplified, and traditional for `zh-TW`, `zh-HK`). It answers in the language of the post, else in English.
Their sentences are understood too (the language of the post, else each of them is tried): `departures Paris Gare de
Lyon`, `départs Montparnasse ligne 4 vers Gare du Nord`, `de Lille à Paris demain 8h`, `from Lille to Paris arrive by 9:30`, `从北京到上海明天8点`, `東京から大阪まで`, and
the arrows `→`, `->`, `=>`, `>` between two places. When a sentence can be cut in several ways (`Aix à Port à Binson`),
each cut is tried until both places are found. Two limits of these sentences, not of the short syntax:
- the languages that decline the names of places (`z Krakowa do Warszawy`, `из Москвы в Тверь`) give them to the search
  as written, which may not find them;
- in Finnish, Hungarian and Turkish, the origin and the destination are endings of the names (`Budapestről
  Debrecenbe`): only the short syntax and the arrows give a journey.

The reply tells the first three results (the next departures or arrivals, the first itineraries) above the image, with
the link of the embedded view; without image, the whole text alternative. It is posted with the visibility of the
mention: a direct message gets a direct answer, a public post an unlisted one. The bot links the page of the result (`/v/…`) when `MOTIS_PUBLIC_URL` is set.

The bot ignores:
- the accounts marked as bots, so two bots never answer each other in a loop;
- its own posts;
- the notifications that are not mentions.

Two limits, set in `terraform.tfvars`:
- **By account**: `mastodon_bot_requests_per_hour` answers an hour (30 by default, GitHub variable
  `MASTODON_BOT_REQUESTS_PER_HOUR` for the deploys of the CI). The next request gets a notice, and
  the ones after it are ignored until the next hour. Nobody can call the tools, and Transitous behind them, in a loop
  through the bot.
- **By bot**: `mastodon_bot_images_per_30_minutes` images in 30 minutes (25 by default), all replies together. Beyond
  that, the replies give the result as text. A reply as text (by default, or `,T`) does not count. A Mastodon server limits the media uploads of an account (30 in 30 minutes
  by default): without this limit, the replies past it would fail. Lower it if the server of the bot is stricter.

The words of each language are in `mastodon-bot/src/main/resources/bot/grammar/<language>.json`. Adding a language takes
one such file, added to `Lexicon.LANGUAGES`, without other code (`spaced: false` for a language written without spaces).

## Alerts

The bots of the operator can write by themselves to an account that asked it, off by default: the GitHub variable
`MASTODON_BOT_ALERTS` (`true`), else `mastodon_bot_alerts` in `terraform.tfvars`; `MOTIS_BOT_ALERTS=true` in Docker.
**Before turning them on, tell the operator of the MOTIS server**: the bot then calls it without anyone asking at that
moment, which Transitous asks to coordinate. The page `/v/bot` then tells how to ask them: Terraform writes `bot.alerts` in
`config.json`; in Docker, add `"alerts": true` to `WEB_BOT`. The bots installed in self-service answer that they do not offer them.

| Request                                    | Effect                                                              |
|--------------------------------------------|---------------------------------------------------------------------|
| `@bot /suivre 8414 Bordeaux` (`/follow`)   | the train 8414 followed until Bordeaux, where the person gets off   |
| `@bot /suivre 8414 Paris.Bordeaux;demain`  | the same tomorrow, its departure from Paris watched too             |
| `@bot /alerte 8h Montparnasse,D 4` (`/alert`) | these departures sent at 8:00, Monday to Friday                  |
| `@bot /alerte 8h 7/7 Paris.Avignon`        | these journeys sent at 8:00, every day                              |
| `@bot /alertes` (`/alerts`)                | the list of the alerts, in a private message only                   |
| `@bot /stop 2`, `@bot /stop`               | the second alert of the list stopped, or all of them                |

- A train followed is told late from 5 minutes, then at each change of 5 minutes (back on time included), at the station
  where it is taken until it leaves it, then where the person gets off; cancelled, or no longer stopping there, which
  ends the alert; and arriving, 10 minutes before. A train
  running without real time (three checks in a row, the MOTIS server not answering included) is told once, as its
  delays cannot be; its arrival is then the last one known, or the one of the timetable, and the message says so. 10 messages at most.
- Any request of departures or of a journey can be sent each day, its hour first, in the time zone of its place; it is
  answered once when it is asked, and not kept if it cannot be, nor with a date (`;24/12`). Not answered at its hour, it is
  tried again every 5 minutes for 30 minutes, the last try telling the failure. It ends after six months, which the last message says.
- **The messages are always private** (direct), whatever the visibility of the request: they tell where someone is.
  Mastodon hides the private messages of an account one does not follow, unless they reply to a private message of
  one's own: they reply to the request, and the confirmation of a request that was not private says to follow the bot.
- A message refused by Mastodon is tried again every 5 minutes (each minute near the arrival), until the alert expires. One
  whose tick was cut while sending it is sent again: twice at worst, rather than never.
- 5 alerts by account, 200 in all (`AlertLimits`).

Every minute, EventBridge Scheduler calls the bot function with `{"alerts":true}` (a loop in Docker), which reads the
alerts due in the table `<name>-bot-alerts` (`AlertRunner`) and decides what to tell (`TripWatch`). A train is checked
from an hour before its departure, every 5 minutes, every 2 minutes in the last 20 (and in the 10 before it leaves the
station where it is taken, when given), once for all the accounts following it. The timetable of an SNCF train is asked to MOTIS once and kept in the shared cache, its delays read in
the table of the SNCF feeds; another train is asked to MOTIS at each check (`MotisGateway.trackedTrip`). When its trip is
gone from the timetables, imported again every day, it is found again by its number at its station.

An alert is deleted when it is over or stopped: a train followed a day after its arrival at the latest, a request sent
each day a day after its six months. The logs never name an account, and leave out the arguments and the results of the
tools called for the bots; only the error of a call that failed may name a train or a place. In Docker, the alerts are kept in memory: a restart loses them.

## How it works

1. The Mastodon server of the account sends a [Web Push](https://docs.joinmastodon.org/methods/push/) request for each
   mention to the endpoint of the bot, `https://<function URL>/bot/push/<id>`.
2. The bot function (`lambda/bot/…/BotLambda.kt`, the same executable as the MCP function with the handler `bot`) handles the
   request:
   - it checks that the server of the bot signed it (VAPID, RFC 8292), otherwise it answers 401 without any work;
   - it decrypts it (RFC 8291) and reads the mention;
   - it parses the mention (`mastodon-bot/…/grammar/QueryParser.kt`, its lines kept by `StatusText`), with no LLM involved;
   - it calls the tool in the process and draws the image (`SharedImages.attachment`);
   - it posts the reply and dismisses the notification.
3. Every 15 minutes, a sweep reads the mentions not dismissed yet and answers them. This covers a push that was lost, a
   server that was down and a reply that failed. A mention older than two hours is dismissed without answer: the first
   sweep does not answer the mentions received before the bot.
4. Each mention is taken in the table `<name>-bot-state` before it is answered, so the pushes and the sweep answer it
   only once. A reply that fails, whatever the failure, gives the mention back without dismissing it, and the next sweep
   tries it again.

The keys, token and VAPID key of the server are the secrets of each bot. They are stored in the SSM SecureString
parameter `/<name>/bot/<id>` and never in the Terraform state.

## Adding a bot

1. On its Mastodon server (4.4 or later, for the standard Web Push encryption):
   - create the account and tick *This is an automated account* in its profile;
   - in *Preferences → Development*, create an application with the scopes `profile read:notifications
     write:statuses write:media write:notifications push` and no other (`profile`: its own account only, enough to know
     its id; the redirect URI left at `urn:ietf:wg:oauth:2.0:oob`), and copy its token.
2. For the first bot only, create the bot function: add its id to `mastodon_bots` and deploy, in the GitHub variable
   `MASTODON_BOTS` for the deploys of the CI (a JSON list, e.g. `["errance"]`), else in `terraform.tfvars`
   (`mastodon_bots = ["errance"]`). Before it, apply `infra/bootstrap/` (its roles and boundaries). The next bots need
   neither: the function serves every parameter `/<name>/bot/<id>` (steps 3 and 4). The endpoint of a bot is the
   output `bot_push_url`, followed by `bot/push/<id>`.
3. Enrol the account. This generates its keys, subscribes it to its mentions and writes its configuration to
   `bot-<id>.json`, readable by you only:
   ```sh
   MASTODON_TOKEN=<token> ./gradlew :mastodon-bot:run --args="--bot errance --server mastodon.example --endpoint <bot_push_url>bot/push/errance"
   ```
4. Store the configuration, then delete the file:
   ```sh
   aws ssm put-parameter --type SecureString --name /<name>/bot/errance --value file://bot-errance.json --overwrite
   rm bot-errance.json
   ```
   The function reads the configurations while it runs: at each sweep, and for a push to a bot it does not know, once
   a minute at most whatever the ids pushed to. Until then, such a push is answered 503, which its server sends again
   (a 4xx would make it drop the subscription): the bot answers within a minute, its mentions received before at the
   next sweep (within 15 minutes). A configuration enrolled again (new keys) is taken at the next sweep. An id of
   `mastodon_bots` without parameter is reported (`Bot failure`), and stops only itself. A configuration that cannot be
   read is reported by its name only, never its content (secret).

To show the bot on the site, with the page telling how to ask it (`/v/bot`, `web/src/viewer/BotHelp.tsx`, linked from the
home page and from the help of the bot), put the URL of its profile in the GitHub variable `MASTODON_BOT_ACCOUNTS` (a
JSON list, e.g. `["https://mastodon.social/@errance"]`), else in `terraform.tfvars` (`mastodon_bot_accounts`): it is
written in `config.json`, with the answers an hour of an account. When the account deletes its posts after some days
(*Preferences → Automated post deletion* on Mastodon), put that number in `MASTODON_BOT_REPLIES_KEPT_DAYS`
(`mastodon_bot_replies_kept_days`): the page tells it.

To show the site of the instance as verified on the profile of the bot, put its URL in a field of the profile, and the
URL of the profile in the GitHub variable `WEB_ME_LINKS` (`rel="me"` links of the web chat, at the next deploy).

To remove a bot, delete its parameter (it stops at the next sweep), revoke the application on its server, and remove its
id from `mastodon_bots` (or `MASTODON_BOTS`) if it is there.

## Installing on one's own account (self-service)

Anyone can turn their own Mastodon account into a bot of the instance, without the operator: no token copied, no
parameter written by hand, no deploy. Off by default: the GitHub variable `MASTODON_BOT_SELF_SERVICE` (`true`), else
`mastodon_bot_self_service` in `terraform.tfvars`, with a bot function (`mastodon_bots`) and the custom domain
(`domain_name`, the redirect URI of the OAuth applications). At most `MASTODON_BOT_SELF_SERVICE_MAX` bots
(`mastodon_bot_self_service_max`, 50 by default).

1. The person creates the account on its server (4.4 or later) and ticks *This is an automated account*.
2. The form of the page `/v/bot-install` posts the name of the server (or the address of the account,
   `@name@server`) to `/bot/install`. The bot function checks it is a domain name whose addresses are all public
   (checked again at each connection, by the installation and by the bots installed: it calls no private network for
   whoever types its name, even one whose answers change), that it is Mastodon 4.4 or later (`/api/v2/instance`; for an
   account on a domain whose Mastodon runs on another, `example.com` for `social.example.com`, the one WebFinger
   gives, after its redirect if any), registers the OAuth application of the instance on that server for the redirect URI
   (`/api/v1/apps`, the scopes of the bots, kept 12 hours in the table of the bot state, Mastodon deleting after a day
   an application without token; and in the configuration of each bot: its token is revoked with it), and redirects to its authorisation page, with PKCE and `force_login` (the login of the account of the bot asked again: not the personal
   account open in the browser by mistake).
3. The server sends back to `/bot/install/callback`. The authorisation (kept 10 minutes, used once) gives the token of
   the account, which must be marked as a bot (no loop between bots) and not be a bot of the operator (`MOTIS_BOTS`,
   matched by its account). The account is enrolled as by hand (its keys, its subscription to its mentions on
   `<function URL>bot/push/<id>`), under an id `s-<20 random characters>` (not derived from the account: the endpoint of
   another bot cannot be guessed; `enroll` refuses the ids starting with `s-` for the bots of the operator), and its configuration written in the SSM parameter `/<name>/bot/s-…`: the function
   may write there only. The page tells the outcome (`?installed=@name@domain`, the domain of the accounts of
   the server, or `?error=<code>`).
4. The bot answers its mentions at once, the function reading its configuration again, without a deploy ([How it
   works](#how-it-works)); another instance of the function, its previous keys loaded, reads it again on the first
   push it cannot decrypt (answered 503 until it may, for its server to send it again). An account installed again
   keeps its id, its previous token revoked, even when the most bots are installed. A token refused (not a
   bot, an account of the operator, too many bots), or of an installation that fails after it, is revoked at once, its
   subscription removed if made. Two installations of the same account, or two new bots, are not made at the same time.

Both paths come through CloudFront only (`/bot/install*`, the function URL called directly is refused with 403), a
client (an IPv4 address, an IPv6 /64 network) starting 10 installations an hour at most. The responses of the servers
are read up to 64 KB, each step taking 15 seconds at most (5 by call, 3 for the resolution of a name): a slow server
does not hold the function, shared with the pushes of the bots. The bots installed are bounded too: 20 seconds a call,
1 MB a response. A token issued by a server answering after the 5 seconds of its call is not read, so left valid: the
one known limit. Each server has 5 bots at most: one person controlling a server does not take every place.

Once installed, each bot in self-service (`s-…`, never those of the operator) is checked once an hour by the sweep or
by a push (`verify_credentials`, whatever the instance, through the table of the bot state):
- **uninstalled** when its token is refused (401): the person revokes the application on its server (*Authorized
  apps*), its configuration is removed within the hour (`ssm:DeleteParameter`, on `bot/s-*` only);
- **paused** while its account is no longer marked as a bot: its mentions ignored (no loop between bots), answered
  again once it is;
- **purged** after six months without a mention answered: its subscription removed, its token revoked, its
  configuration removed.

The person who installed it is told on the account of the bot, by a post seen by that account alone (a direct message
mentioning no one), in the language of its posts: when it is paused, and a month before its purge (a mention then
keeps it).

Their answers are counted together, `MASTODON_BOT_SELF_SERVICE_REQUESTS_PER_HOUR` an hour at most
(`mastodon_bot_self_service_requests_per_hour`, 600 by default; the bots of the operator not counted): the MOTIS server
is a shared service. Beyond, their mentions are ignored until the next hour. The sweep runs 8 bots at a time, the
function 4 at a time (`reserved_concurrent_executions`).

The page `/v/bot-install` (`web/src/viewer/BotInstall.tsx`) tells, in the 25 languages of the site, why a bot on one's
own server (the mentions and the replies without the trip between two servers), the account to prepare (the labels of
Mastodon quoted as its interface writes them in that language), what the instance receives, how to uninstall, the
limits, and the outcome of an installation. Terraform opens it with the installation (`bot.selfService.maxBots` in
`config.json`), and the page of the bot (`/v/bot`) then links to it; else it shows the page of the bot.

## In Docker

The MCP server of the Docker image ([Self-hosting](SELF-HOSTING.md)) runs the bots too, in HTTP mode: their pushes on
`/bot/push/<id>`, and a sweep of their mentions at its start, then every 15 minutes. Without a bot enrolled, nothing
changes.

The Mastodon server pushes to an HTTPS endpoint only: the origin of the web chat (`APP_ORIGIN`), which proxies
`/bot/push/` to the MCP server, must be public in HTTPS, behind your reverse proxy (or the path `/bot/push/` of the port
3001, if it is the one exposed). It is up to you: the bot does nothing until its server reaches it.

1. Create the account and its application on its Mastodon server, as above (*Adding a bot*, step 1).
2. Enrol it, from the image: its configuration (secret) is written in the volume `bots` of `compose.yaml`
   (`MOTIS_BOT_CONFIG_DIR`, `/var/lib/motis-bots`), readable by the server only, and never on the host:
   ```sh
   docker compose run --rm -e MASTODON_TOKEN=<token> mcp enroll --bot errance --server mastodon.example \
     --endpoint https://<APP_ORIGIN>/bot/push/errance
   ```
   The server reads the files `bot-<id>.json` of the directory while it runs, without restart, as the Lambda reads its
   parameters (above). One whose endpoint is not HTTPS, or of another id than its name, is left out.
3. To show the bot on the home page and on `/v/bot`, set `WEB_BOT` in `.env`
   (`{"accounts": ["https://mastodon.example/@errance"], "requestsPerHour": 30}`, with `"alerts": true` when they are on).

The limits are `MOTIS_BOT_REQUESTS_PER_HOUR`, `MOTIS_BOT_IMAGES_PER_30_MINUTES` and `MOTIS_BOT_TIME_ZONE` in `.env`.
The state of the bots (the mentions taken, the counts of the limits, the choice of `/texte`) is kept in memory: a
restart forgets it, the accounts that asked replies without image get images again. The mentions already answered are
dismissed on Mastodon, and not answered twice.

To remove a bot, delete its file (`docker compose run --rm --entrypoint rm mcp /var/lib/motis-bots/bot-errance.json`),
and revoke the application on its server: it stops at the next sweep.

## Monitoring

The alarm `<name>-bot-failures` fires after 3 failures in 30 minutes, i.e. 3 lines with `Bot failure` in the logs of
`/aws/lambda/<name>-bot`. Common causes are a revoked token, an unreachable server, or a reply refused by the server.
The kill switch of the budget stops the bot function along with the others.
