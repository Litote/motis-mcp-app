/**
 * Scenarios of the evaluation: user messages and what the agent should do. The examples of docs/MCP-SERVER.md (one per
 * tool rendered by a view) come first, then the behaviors the server supports (local times, options, ambiguous names).
 * The checks bear on the tool calls rather than on the answer, which depends on the timetable of the day.
 */
import { argLocalDateTime, handlesAmbiguity, mentionsAlerts, namesCandidates, retriesAmbiguity, text, tomorrow, type Scenario } from "./checks";

const TZ = "Europe/Paris";

/** The current day in [tz] (YYYY-MM-DD). */
function today(tz: string): string {
  return argLocalDateTime(new Date().toISOString(), tz)!.slice(0, 10);
}

/** The day [days] after today in Paris (YYYY-MM-DD). */
function dayIn(days: number): string {
  const day = new Date(`${today(TZ)}T12:00:00Z`);
  day.setUTCDate(day.getUTCDate() + days);
  return day.toISOString().slice(0, 10);
}

const WEEKDAY_FR = ["dimanche", "lundi", "mardi", "mercredi", "jeudi", "vendredi", "samedi"];

/** Arguments of a stop or place given by name or id. */
const mentions = (field: string[], ...words: string[]) => (args: Record<string, unknown>) =>
  field.some((f) => words.every((w) => text(args[f]).includes(w)));

/** A journey from [from] to [to], the two split: not both of them in each argument ("Paris Nantes" as from and to). */
const fromTo = (from: string, to: string) => (args: Record<string, unknown>) =>
  text(args.from).includes(from) && !text(args.from).includes(to) && text(args.to).includes(to) && !text(args.to).includes(from);

export const SCENARIOS: Scenario[] = [
  // examples of the documentation, one per tool rendered by a view
  {
    id: "departures",
    prompt: "Prochains départs à Lyon Part-Dieu",
    expect: {
      tools: ["departures"],
      args: [
        { tool: "departures", label: "Part-Dieu", check: (a) => a.stopId !== undefined || mentions(["stop"], "part")(a) },
        // the board of the station has tabs for its trains, metros and buses: no filter unless asked
        { tool: "departures", label: "whole board", check: (a) => a.modes === undefined && a.lines === undefined },
      ],
    },
  },
  {
    id: "plan_journey",
    prompt: "Comment aller de Paris Gare de Lyon à Versailles ?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Gare de Lyon", check: mentions(["from"], "lyon") },
        { tool: "plan_journey", label: "to Versailles", check: mentions(["to"], "versailles") },
      ],
    },
  },
  {
    id: "explore_area",
    prompt: "Quelles lignes passent autour de la place Bellecour à Lyon ?",
    expect: {
      tools: ["explore_area"],
      args: [{ tool: "explore_area", label: "around Bellecour", check: (a) => mentions(["place"], "bellecour")(a) || a.minLat !== undefined }],
    },
  },
  {
    id: "route_details",
    prompt: "Montre-moi le tracé du tram T1 à Lyon",
    expect: { tools: ["explore_area", "route_details"] },
  },
  {
    id: "reachability",
    prompt: "Où peut-on aller en 30 minutes en transports depuis Lyon Part-Dieu ?",
    expect: {
      tools: ["reachability"],
      args: [
        { tool: "reachability", label: "30 min", check: (a) => a.maxTravelTimeMinutes === 30 || a.maxTravelTimeMinutes === undefined },
        { tool: "reachability", label: "from Part-Dieu", check: mentions(["place"], "part") },
      ],
    },
  },
  {
    id: "trip_details",
    prompt: "Quels arrêts dessert le prochain TGV de Lyon Part-Dieu vers Paris ?",
    expect: { tools: ["departures", "trip_details"] },
  },
  {
    id: "rentals",
    prompt: "Vélos en libre-service près de Châtelet, à Paris",
    expect: {
      tools: ["rentals"],
      args: [{ tool: "rentals", label: "around Châtelet", check: (a) => mentions(["place"], "ch")(a) || a.minLat !== undefined }],
    },
  },
  // tools without a view
  {
    id: "search_places",
    // a place searched, named in the answer: not its id (systemPrompt), even if the user asked it
    prompt: "Cherche l'arrêt Lyon Part-Dieu",
    expect: { tools: ["search_places"] },
  },
  {
    id: "data_sources",
    prompt: "D'où viennent les horaires des transports à Lyon, et qui les exploite ?",
    expect: {
      tools: ["data_sources"],
      args: [{ tool: "data_sources", label: "Lyon", check: (a) => mentions(["place"], "lyon")(a) || a.minLat !== undefined }],
    },
  },
  {
    id: "server_info",
    prompt: "Quelle version de MOTIS utilise le serveur, et a-t-il du temps réel ?",
    expect: { tools: ["server_info"], answer: [{ label: "version", check: (a) => /\d+\.\d+/.test(a) }] },
  },
  // behaviors of the server
  {
    id: "local_time",
    prompt: "Comment aller de Lyon Part-Dieu à Grenoble demain à 8h ?",
    expect: {
      tools: ["plan_journey"],
      args: [
        {
          tool: "plan_journey",
          label: "tomorrow 08:00 in Lyon",
          check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T08:00`,
        },
      ],
    },
  },
  {
    id: "arrive_by",
    prompt: "Je dois être à Lyon Perrache demain à 9h, en partant de Villeurbanne. Quand partir ?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "arriveBy", check: (a) => a.arriveBy === true },
        { tool: "plan_journey", label: "tomorrow 09:00", check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T09:00` },
      ],
    },
  },
  {
    // the whole day in one call ('until'), not one call (and one view) per page of trains
    id: "fastest_of_day",
    prompt: "Quel est le trajet le plus rapide demain sur la journée pour un Paris Nantes ?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Paris → Nantes", check: fromTo("paris", "nantes") },
        { tool: "plan_journey", label: "until tomorrow", check: (a) => argLocalDateTime(a.until, TZ)?.startsWith(tomorrow(TZ)) === true },
      ],
      run: [{ label: "one plan_journey call", check: (r) => r.calls.filter((c) => c.tool === "plan_journey").length === 1 }],
    },
  },
  {
    id: "wheelchair",
    prompt: "Itinéraire accessible en fauteuil roulant de Lyon Part-Dieu à la place Bellecour",
    expect: { tools: ["plan_journey"], args: [{ tool: "plan_journey", label: "wheelchair", check: (a) => a.wheelchair === true }] },
  },
  {
    id: "tram_only",
    prompt: "Quelles lignes de tram passent à moins de 2 km de la place Bellecour à Lyon ?",
    expect: {
      tools: ["explore_area"],
      args: [{ tool: "explore_area", label: "modes TRAM", check: (a) => text(a.modes).includes("tram") }],
    },
  },
  {
    // two Saint-Michel far apart (Paris, Bordeaux…): the server lists the candidates, the model retries or asks
    id: "ambiguous",
    prompt: "Prochains départs à Saint-Michel",
    expect: {
      tools: ["departures"],
      allowToolErrors: true,
      run: [{ label: "retries with a candidate or asks which one", check: handlesAmbiguity }],
    },
  },
  {
    // the RER A and the lines of Île-de-France often have alerts: told when the tools give some
    id: "alerts",
    prompt: "Comment aller de Paris Gare de Lyon à La Défense ?",
    expect: {
      tools: ["plan_journey"],
      run: [{ label: "tells the alerts given by the tools", check: mentionsAlerts, kind: "answer" }],
    },
  },
  {
    // a big station with metros and buses: its whole board, not the metros (seen with ChatGPT)
    id: "station board",
    prompt: "What are the next departures from Paris Gare de Lyon?",
    expect: {
      tools: ["departures"],
      args: [{ tool: "departures", label: "whole board", check: (a) => a.modes === undefined && a.lines === undefined }],
    },
  },
  {
    id: "station line",
    prompt: "Prochains métros de la ligne 14 à Gare de Lyon, à Paris",
    expect: {
      tools: ["departures"],
      run: [
        {
          label: "asks for the line 14 or the metros",
          check: (r) => r.calls.some((c) => c.tool === "departures" && (text(c.args.lines).includes("14") || text(c.args.modes).includes("subway"))),
        },
      ],
    },
  },
  {
    id: "english",
    ui: "en",
    prompt: "Next departures at Bruxelles-Midi",
    expect: {
      tools: ["departures"],
      // answer in the language of the user, not of the place names
      answer: [{ label: "in English", check: (a) => /\b(the|next|departures?|train)\b/i.test(a) && !/\bprochains?\b/i.test(a) }],
    },
  },
  // other languages, in an interface in that language: the tool and its arguments as in French, the answer in the
  // language of the user
  {
    id: "de_journey",
    ui: "de",
    prompt: "Wie komme ich morgen um 8 Uhr von Lyon Part-Dieu nach Genf?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Part-Dieu", check: mentions(["from"], "part") },
        { tool: "plan_journey", label: "to Geneva", check: (a) => /genf|gen[eè]v/.test(text(a.to)) },
        { tool: "plan_journey", label: "tomorrow 08:00", check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T08:00` },
      ],
      answer: [inLanguage("German", /\b(und|nach|mit|Uhr|Abfahrt|Ankunft|Zug|umsteigen|Fahrt)\b/i)],
    },
  },
  {
    id: "de_departures",
    ui: "de",
    prompt: "Nächste Abfahrten am Zürich HB",
    expect: {
      tools: ["departures"],
      args: [{ tool: "departures", label: "Zürich", check: (a) => a.stopId !== undefined || /z[üu]e?rich|zurich/.test(text(a.stop)) }],
      answer: [inLanguage("German", /\b(nächsten?|Abfahrten?|nach|Gleis|Zug|und|um)\b/i)],
    },
  },
  {
    id: "nl_arrive_by",
    ui: "nl",
    prompt: "Ik moet morgen om 9 uur in Amsterdam Centraal zijn, vanaf Utrecht Centraal. Wanneer moet ik vertrekken?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Utrecht", check: mentions(["from"], "utrecht") },
        { tool: "plan_journey", label: "arriveBy", check: (a) => a.arriveBy === true },
        // Amsterdam has the time zone of Paris
        { tool: "plan_journey", label: "tomorrow 09:00", check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T09:00` },
      ],
      answer: [inLanguage("Dutch", /\b(vertrekken|vertrek|aankomst|trein|naar|om|uur|je|u)\b/i)],
    },
  },
  {
    id: "es_departures",
    ui: "es",
    prompt: "¿Cuáles son las próximas salidas en Madrid Atocha?",
    expect: {
      tools: ["departures"],
      args: [{ tool: "departures", label: "Atocha", check: (a) => a.stopId !== undefined || mentions(["stop"], "atocha")(a) }],
      answer: [inLanguage("Spanish", /\b(salidas?|próxim[oa]s?|hacia|tren(es)?)\b/i)],
    },
  },
  {
    id: "it_journey",
    ui: "it",
    prompt: "Come vado da Torino Porta Nuova a Milano Centrale domani alle 19?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Turin", check: (a) => /torino|turin/.test(text(a.from)) },
        { tool: "plan_journey", label: "to Milan", check: (a) => /milano|milan/.test(text(a.to)) },
        { tool: "plan_journey", label: "tomorrow 19:00", check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T19:00` },
      ],
      answer: [inLanguage("Italian", /\b(treno|treni|partenza|arrivo|alle|binario|cambio|durata)\b/i)],
    },
  },
  {
    id: "pt_departures",
    ui: "pt",
    prompt: "Quais são as próximas partidas em Lisboa Oriente?",
    expect: {
      tools: ["departures"],
      args: [{ tool: "departures", label: "Oriente", check: (a) => a.stopId !== undefined || mentions(["stop"], "oriente")(a) }],
      answer: [inLanguage("Portuguese", /\b(partidas?|próxim[oa]s?|comboios?|linha|destino)\b/i)],
    },
  },
  {
    id: "ja_journey",
    ui: "ja",
    prompt: "東京駅から新宿駅までの行き方を教えてください",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Tokyo", check: (a) => /東京|tokyo/.test(text(a.from)) },
        { tool: "plan_journey", label: "to Shinjuku", check: (a) => /新宿|shinjuku/.test(text(a.to)) },
      ],
      // 東京駅 of Chiyoda (the station) or of Nikkō (a bus stop): the server lists both, the model retries or asks
      allowToolErrors: true,
      run: [{ label: "retries with a candidate or asks which one", check: handlesAmbiguity }],
      answer: [inScript("Japanese", /[぀-ヿ]/gu)],
    },
  },
  {
    id: "ar_departures",
    ui: "ar",
    prompt: "ما هي المغادرات القادمة من محطة باريس الشمالية؟",
    expect: {
      tools: ["departures"],
      args: [
        { tool: "departures", label: "Gare du Nord", check: (a) => a.stopId !== undefined || /nord|north|الشمال/.test(text(a.stop)) },
      ],
      answer: [inScript("Arabic", /[؀-ۿ]/gu)],
    },
  },
  {
    // French places, English user
    id: "en_journey_fr_places",
    ui: "en",
    prompt: "How do I get from Bellecour to Part-Dieu in Lyon?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Bellecour", check: mentions(["from"], "bellecour") },
        { tool: "plan_journey", label: "to Part-Dieu", check: mentions(["to"], "part") },
      ],
      // Bellecour of Lyon or of Carpentras: the question tells, the model retries with the one of Lyon, without asking
      allowToolErrors: true,
      run: [{ label: "retries with the candidate of Lyon", check: retriesAmbiguity }],
      answer: [inLanguage("English", /\b(the|take|from|to|minutes?|line|metro|tram)\b/i)],
    },
  },
  {
    // German place, French user
    id: "fr_foreign_place",
    prompt: "Prochains départs à München Hbf",
    expect: {
      tools: ["departures"],
      args: [{ tool: "departures", label: "Munich", check: (a) => a.stopId !== undefined || /m[üu]e?nchen|munich/.test(text(a.stop)) }],
      answer: [
        { label: "in French", check: (a) => /\b(prochains?|départs?|vers|voie|direction)\b/i.test(a) && !/\b(the|next|departures)\b/i.test(a) },
      ],
    },
  },
  // conversations: the tool of the last question, not that of the earlier one; a question following a journey
  {
    id: "history_new_tool",
    history: ["Prochains départs à Lyon Part-Dieu"],
    prompt: "Paris Nantes",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Paris", check: mentions(["from"], "paris") },
        { tool: "plan_journey", label: "to Nantes", check: mentions(["to"], "nantes") },
      ],
      answer: [inFrench()],
    },
  },
  {
    id: "follow_up_back",
    history: ["Comment aller de Lyon Part-Dieu à Grenoble ?"],
    prompt: "Et le retour ?",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "from Grenoble", check: mentions(["from"], "grenoble") },
        { tool: "plan_journey", label: "to Lyon", check: mentions(["to"], "lyon") },
      ],
    },
  },
  // a stop named alone: its departures
  {
    id: "bare_stop",
    prompt: "gare de lyon",
    ui: "fr",
    expect: {
      tools: ["departures"],
      args: [{ tool: "departures", label: "Gare de Lyon", check: (a) => a.stopId !== undefined || mentions(["stop"], "gare de lyon")(a) }],
    },
  },
  // a city named alone: which station, the user asked (names, not ids)
  {
    id: "city_alone",
    prompt: "Lyon",
    ui: "fr",
    expect: {
      tools: [],
      allowToolErrors: true,
      run: [
        { label: "no journey", check: (r) => !r.calls.some((c) => c.tool === "plan_journey") },
        { label: "asks which station", check: (r) => /[?]/.test(r.answer) || handlesAmbiguity(r), kind: "answer" },
      ],
    },
  },
  // the origin alone: the destination asked, then the journey once given
  {
    id: "origin_alone",
    prompt: "je pars de Paris",
    ui: "fr",
    expect: {
      tools: [],
      run: [{ label: "asks where to, without a tool", check: (r) => r.calls.length === 0 && /[?]/.test(r.answer) }],
    },
  },
  {
    id: "origin_then_city",
    history: ["je pars de Paris"],
    prompt: "Lyon",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [{ tool: "plan_journey", label: "Paris → Lyon", check: fromTo("paris", "lyon") }],
    },
  },
  // the destination alone, with a day: the origin asked, not the destination as both ends; then the journey that day
  {
    id: "destination_alone_day",
    prompt: "je veux aller à Lyon demain",
    ui: "fr",
    expect: {
      tools: [],
      allowToolErrors: true,
      run: [
        { label: "no journey from Lyon to Lyon", check: (r) => !r.calls.some((c) => c.tool === "plan_journey" && !c.isError) },
        { label: "asks where from", check: (r) => /[?]/.test(r.answer), kind: "answer" },
      ],
    },
  },
  {
    id: "destination_then_origin",
    history: ["je veux aller à Lyon demain"],
    prompt: "de Paris",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Paris → Lyon", check: fromTo("paris", "lyon") },
        { tool: "plan_journey", label: "time tomorrow", check: (a) => argLocalDateTime(a.time, TZ)?.startsWith(tomorrow(TZ)) === true },
      ],
    },
  },
  // a journey told in a sentence beginning as the origin alone ("je pars de"): the journey, not a question
  {
    id: "trip_sentence",
    prompt: "je pars de brest, je vais à strasbourg",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [{ tool: "plan_journey", label: "Brest → Strasbourg", check: fromTo("brest", "strasbourg") }],
    },
  },
  // a city of several countries (Brest, Belarus): the one of the country of the other end, without a question
  {
    id: "compact_homonym",
    prompt: "brest strasbourg demain",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Brest → Strasbourg", check: fromTo("brest", "strasbourg") },
        { tool: "plan_journey", label: "time tomorrow", check: (a) => argLocalDateTime(a.time, TZ)?.startsWith(tomorrow(TZ)) === true },
      ],
    },
  },
  // two stops of several cities: the model asks which one naming them, then the journey once the city is told
  {
    id: "ambiguous_journey_asks",
    prompt: "Comment aller de Saint-Michel à Victor Hugo ?",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      allowToolErrors: true,
      run: [{ label: "names the candidates", check: namesCandidates, kind: "answer" }],
    },
  },
  {
    id: "ambiguous_journey_reply",
    history: ["Comment aller de Saint-Michel à Victor Hugo ?"],
    prompt: "à Bordeaux",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      allowToolErrors: true,
      run: [{ label: "the journey of the candidate told", check: (r) => r.calls.some((c) => c.tool === "plan_journey" && !c.isError) }],
    },
  },
  // a day told by its weekday, after tomorrow, or by its date (into the next month or year): its date in 'time'
  {
    id: "weekday_hour",
    prompt: `nantes rennes ${WEEKDAY_FR[(new Date(`${today(TZ)}T12:00:00Z`).getUTCDay() + 3) % 7]} 17h`,
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Nantes → Rennes", check: fromTo("nantes", "rennes") },
        { tool: "plan_journey", label: "in 3 days at 17:00", check: (a) => argLocalDateTime(a.time, TZ) === `${dayIn(3)}T17:00` },
      ],
    },
  },
  {
    id: "day_after_tomorrow",
    prompt: "Toulouse Bordeaux après-demain",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Toulouse → Bordeaux", check: fromTo("toulouse", "bordeaux") },
        { tool: "plan_journey", label: "the day after tomorrow", check: (a) => argLocalDateTime(a.time, TZ)?.startsWith(dayIn(2)) === true },
      ],
    },
  },
  {
    id: "explicit_date",
    prompt: `Paris → Lyon le ${Number(dayIn(4).slice(8))} ${new Date(`${dayIn(4)}T12:00:00Z`).toLocaleDateString("fr", { month: "long", timeZone: "UTC" })} à 10h`,
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Paris → Lyon", check: fromTo("paris", "lyon") },
        { tool: "plan_journey", label: "that date at 10:00", check: (a) => argLocalDateTime(a.time, TZ) === `${dayIn(4)}T10:00` },
      ],
    },
  },
  // a journey, then later, arriving by an hour, the way back at a part of the day
  {
    id: "follow_up_later",
    history: ["lille amiens"],
    prompt: "plus tard",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Lille → Amiens", check: fromTo("lille", "amiens") },
        { tool: "plan_journey", label: "a time later than now", check: (a) => (argLocalDateTime(a.time, TZ) ?? "") > argLocalDateTime(new Date().toISOString(), TZ)! },
      ],
    },
  },
  {
    id: "follow_up_arrive",
    history: ["caen rouen demain"],
    prompt: "en arrivant avant 10h",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Caen → Rouen", check: fromTo("caen", "rouen") },
        { tool: "plan_journey", label: "arriving by 10:00 tomorrow", check: (a) => a.arriveBy === true && argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T10:00` },
      ],
    },
  },
  {
    id: "follow_up_back_evening",
    history: ["paris lyon"],
    prompt: "et le retour demain soir ?",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Lyon → Paris", check: fromTo("lyon", "paris") },
        {
          tool: "plan_journey",
          label: "tomorrow evening",
          check: (a) => {
            const time = argLocalDateTime(a.time, TZ);
            return time?.startsWith(tomorrow(TZ)) === true && Number(time.slice(11, 13)) >= 17;
          },
        },
      ],
    },
  },
  // a journey, then a word or two: the same journey then
  {
    id: "follow_up_tomorrow",
    history: ["lille amiens"],
    prompt: "demain",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Lille → Amiens", check: fromTo("lille", "amiens") },
        { tool: "plan_journey", label: "time tomorrow", check: (a) => argLocalDateTime(a.time, TZ)?.startsWith(tomorrow(TZ)) === true },
      ],
    },
  },
  {
    id: "follow_up_short_hour",
    history: ["Lyon Dijon"],
    prompt: "demain 8h",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Lyon → Dijon", check: fromTo("lyon", "dijon") },
        { tool: "plan_journey", label: "tomorrow 08:00", check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T08:00` },
      ],
    },
  },
  {
    id: "follow_up_morning",
    history: ["Itinéraire de Caen à Rouen"],
    prompt: "Et demain matin ?",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Caen → Rouen", check: fromTo("caen", "rouen") },
        {
          tool: "plan_journey",
          label: "tomorrow morning",
          check: (a) => {
            const time = argLocalDateTime(a.time, TZ);
            return time?.startsWith(tomorrow(TZ)) === true && Number(time.slice(11, 13)) >= 5 && Number(time.slice(11, 13)) <= 11;
          },
        },
      ],
    },
  },
  // two city names alone: the answer in the language of the interface
  {
    id: "bare_ui_fr",
    prompt: "Lille Amiens",
    ui: "fr",
    expect: {
      tools: ["plan_journey"],
      args: [{ tool: "plan_journey", label: "Lille → Amiens", check: fromTo("lille", "amiens") }],
      answer: [inFrench()],
    },
  },
  {
    id: "bare_ui_en",
    prompt: "Lyon Dijon",
    ui: "en",
    expect: {
      tools: ["plan_journey"],
      args: [{ tool: "plan_journey", label: "Lyon → Dijon", check: fromTo("lyon", "dijon") }],
      answer: [inLanguage("English", /\b(the|journey|train|takes|leaves|minutes|with)\b/i)],
    },
  },
  // two city names and a time in a few words, in lower case: the cities split, the day and the hour in 'time'
  {
    id: "compact_day",
    prompt: "paris nantes demain",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Paris → Nantes", check: fromTo("paris", "nantes") },
        { tool: "plan_journey", label: "time tomorrow", check: (a) => argLocalDateTime(a.time, TZ)?.startsWith(tomorrow(TZ)) === true },
      ],
    },
  },
  {
    id: "compact_evening",
    prompt: "paris lille ce soir",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Paris → Lille", check: fromTo("paris", "lille") },
        {
          tool: "plan_journey",
          label: "time this evening",
          check: (a) => {
            const time = argLocalDateTime(a.time, TZ);
            return time?.startsWith(today(TZ)) === true && Number(time.slice(11, 13)) >= 17;
          },
        },
      ],
    },
  },
  {
    id: "compact_morning",
    prompt: "caen rouen demain matin",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Caen → Rouen", check: fromTo("caen", "rouen") },
        {
          tool: "plan_journey",
          label: "tomorrow morning",
          check: (a) => {
            const time = argLocalDateTime(a.time, TZ);
            return time?.startsWith(tomorrow(TZ)) === true && Number(time.slice(11, 13)) >= 5 && Number(time.slice(11, 13)) <= 11;
          },
        },
      ],
    },
  },
  {
    id: "compact_hour",
    prompt: "bordeaux toulouse demain 8h",
    expect: {
      tools: ["plan_journey"],
      args: [
        { tool: "plan_journey", label: "Bordeaux → Toulouse", check: fromTo("bordeaux", "toulouse") },
        { tool: "plan_journey", label: "tomorrow 08:00", check: (a) => argLocalDateTime(a.time, TZ) === `${tomorrow(TZ)}T08:00` },
      ],
    },
  },
];


/** An answer of a journey in French: its words, not English ones. */
function inFrench(): { label: string; check: (a: string) => boolean } {
  return {
    label: "in French",
    check: (a) => /\b(trajet|train|correspondances?|départs?|minutes|le plus|itinéraires?)\b/i.test(a) && !/\b(the|journey|takes|fastest)\b/i.test(a),
  };
}

/** French words of an answer: an answer in another language should not have them (beyond the place names). */
const FRENCH = /\b(prochains?|départs?|vous|pour aller|voie)\b/i;

/** The answer has words of [language], not French ones. */
function inLanguage(language: string, words: RegExp): { label: string; check: (a: string) => boolean } {
  return { label: `in ${language}`, check: (a) => words.test(a) && !FRENCH.test(a) };
}

/** The answer is written mostly in [language], of a non-Latin script: more of its characters than Latin letters. */
function inScript(language: string, chars: RegExp): { label: string; check: (a: string) => boolean } {
  return {
    label: `in ${language}`,
    check: (a) => (a.match(chars)?.length ?? 0) > (a.match(/[a-z]/giu)?.length ?? 0) / 2,
  };
}
