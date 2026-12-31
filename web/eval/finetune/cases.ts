/**
 * Questions of the fine-tuning data and the tool calls expected for them, written from templates (no teacher model):
 * the calls the small models miss (arriveBy, until over a day, an ambiguous place the question tells) and the common
 * ones (a journey now, wheelchair, a mode at a stop: else the model learns to always add arriveBy or until), in several
 * languages, the language of the question independent of the country of the places. The places and the names are not those of the scenarios of the evaluation (its test set).
 */

export type Lang = "fr" | "en" | "de" | "es" | "it" | "nl" | "pt";

export interface ExpectedCall {
  tool: string;
  args: Record<string, unknown>;
}

export interface Case {
  id: string;
  kind:
    | "arrive_by"
    | "depart_at"
    | "journey"
    | "wheelchair"
    | "whole_day"
    | "last_evening"
    | "period"
    | "departures"
    | "departures_mode"
    | "ambiguous_city"
    | "ambiguous_ask"
    | "ambiguous_journey"
    | "explore_area"
    | "explore_modes"
    | "route_details"
    | "reachability"
    | "trip_details"
    | "rentals"
    | "search_places"
    | "data_sources"
    | "server_info"
    | "follow_up"
    | "ask_trip"
    | "trip_sentence"
    | "ambiguous_reply";
  /** The language of the question, and of the answer. */
  lang: Lang;
  /**
   * The language of the user interface (questionContext), set by [cases]: that of the question and of the answer (the
   * answer in the language of the interface, see systemPrompt), also given to the tools by the app.
   */
  ui?: Lang;
  /** A question without words of a language (two city names): answered in the language of the interface. */
  bare?: boolean;
  /** An earlier question of the conversation, and its call: [prompt] follows it (follow_up). */
  /**
   * An earlier question of the conversation, and its call: [prompt] follows it (follow_up); or the question of the
   * model instead of a call ([answer], ask_trip: "je pars de Paris", "Où voulez-vous aller ?").
   */
  before?: { prompt: string; call?: ExpectedCall; answer?: string };
  prompt: string;
  /** Current date and time given to the model (system prompt). */
  now: Date;
  call: ExpectedCall;
  /**
   * An ambiguous place: [city] given in the question (the candidate of that area retried), or none (the user asked).
   * The prompt of `ambiguous_city` is written once the candidates are known (see [ambiguousCityPrompt]).
   */
  ambiguous?: { name: string; city?: string };
  /**
   * The prompt of a question told from the result of the first call (route_details: a line of explore_area,
   * trip_details: a departure), written once it is known.
   */
  promptOf?: (values: Record<string, string>) => string;
  /**
   * The reply of the user once the model asked which place (ambiguous_reply: "à Lyon"), written once the candidate is
   * chosen among those the model named.
   */
  replyOf?: (values: Record<string, string>) => string;
  /** A follow-up asking later ("plus tard"): its time set from the itineraries of the journey it follows. */
  later?: boolean;
}

/** Pseudo-random numbers from [seed] (mulberry32): the same data for the same seed. */
export function random(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const pick = <T>(rnd: () => number, values: readonly T[]): T => values[Math.floor(rnd() * values.length)];

/** Journeys: origin and destination as a user would name them, and the time zone of the places. */
const JOURNEYS: { from: string; to: string; tz: string }[] = [
  { from: "Lyon Perrache", to: "Saint-Étienne Châteaucreux", tz: "Europe/Paris" },
  { from: "Paris Bercy", to: "Nevers", tz: "Europe/Paris" },
  { from: "Marseille Saint-Charles", to: "Nice Ville", tz: "Europe/Paris" },
  { from: "Bordeaux Saint-Jean", to: "Toulouse Matabiau", tz: "Europe/Paris" },
  { from: "Lille Flandres", to: "Arras", tz: "Europe/Paris" },
  { from: "Nantes", to: "Rennes", tz: "Europe/Paris" },
  { from: "Strasbourg", to: "Colmar", tz: "Europe/Paris" },
  { from: "Paris Montparnasse", to: "Le Mans", tz: "Europe/Paris" },
  { from: "Grenoble", to: "Chambéry", tz: "Europe/Paris" },
  { from: "Tours", to: "Orléans", tz: "Europe/Paris" },
  { from: "Berlin Hbf", to: "Hamburg Hbf", tz: "Europe/Berlin" },
  { from: "Köln Hbf", to: "Düsseldorf Hbf", tz: "Europe/Berlin" },
  { from: "Frankfurt (Main) Hbf", to: "Mainz Hbf", tz: "Europe/Berlin" },
  { from: "Stuttgart Hbf", to: "Ulm Hbf", tz: "Europe/Berlin" },
  { from: "Rotterdam Centraal", to: "Den Haag Centraal", tz: "Europe/Amsterdam" },
  { from: "Bern", to: "Basel SBB", tz: "Europe/Zurich" },
  { from: "Lausanne", to: "Genève", tz: "Europe/Zurich" },
  { from: "Barcelona Sants", to: "Girona", tz: "Europe/Madrid" },
  { from: "Madrid Chamartín", to: "Segovia", tz: "Europe/Madrid" },
  { from: "Roma Termini", to: "Napoli Centrale", tz: "Europe/Rome" },
  { from: "Bologna Centrale", to: "Firenze Santa Maria Novella", tz: "Europe/Rome" },
  { from: "Gent-Sint-Pieters", to: "Brugge", tz: "Europe/Brussels" },
  { from: "Porto Campanhã", to: "Braga", tz: "Europe/Lisbon" },
  { from: "Bruxelles-Central", to: "Namur", tz: "Europe/Brussels" },
  { from: "Liège-Guillemins", to: "Maastricht", tz: "Europe/Brussels" },
  { from: "Zürich HB", to: "Luzern", tz: "Europe/Zurich" },
  { from: "Genève Cornavin", to: "Annecy", tz: "Europe/Zurich" },
  { from: "Luxembourg Gare Centrale", to: "Metz", tz: "Europe/Luxembourg" },
  { from: "München Hbf", to: "Salzburg Hbf", tz: "Europe/Berlin" },
  { from: "Wien Hauptbahnhof", to: "Graz Hauptbahnhof", tz: "Europe/Vienna" },
  { from: "Milano Centrale", to: "Torino Porta Nuova", tz: "Europe/Rome" },
  // names with "de", "du", "d'" (also the word of "from" in French): the whole name in the argument
  { from: "Paris Gare de l'Est", to: "Reims", tz: "Europe/Paris" },
  { from: "Paris Gare d'Austerlitz", to: "Orléans", tz: "Europe/Paris" },
  { from: "Paris Gare du Nord", to: "Creil", tz: "Europe/Paris" },
  { from: "Lyon Gare de Vaise", to: "Villefranche-sur-Saône", tz: "Europe/Paris" },
  { from: "Gare de Lille Europe", to: "Douai", tz: "Europe/Paris" },
  { from: "Aéroport Charles de Gaulle 2 TGV", to: "Marne-la-Vallée Chessy", tz: "Europe/Paris" },
  { from: "Place de la Concorde", to: "Porte de Clignancourt", tz: "Europe/Paris" },
  { from: "Gare de Toulon", to: "Hyères", tz: "Europe/Paris" },
  { from: "Saint-Germain-en-Laye", to: "Paris Gare Saint-Lazare", tz: "Europe/Paris" },
  { from: "Bordeaux Gare Saint-Jean", to: "Arcachon", tz: "Europe/Paris" },
  { from: "Gare de Rennes", to: "Saint-Malo", tz: "Europe/Paris" },
  { from: "Mont-de-Marsan", to: "Dax", tz: "Europe/Paris" },
];

/**
 * Cities named alone, by country, for the journeys asked in a few words ("un Paris Nantes", "Lyon → Marseille"): two
 * cities of a country, as the user names them in the arguments. Many pairs, so that the model learns to split any two
 * names, not the pairs it saw.
 */
const PAIR_CITIES: { tz: string; names: string[] }[] = [
  {
    tz: "Europe/Paris",
    names: [
      "Paris", "Lyon", "Marseille", "Lille", "Bordeaux", "Toulouse", "Nantes", "Rennes", "Strasbourg", "Montpellier", "Nice",
      "Dijon", "Grenoble", "Tours", "Orléans", "Reims", "Metz", "Nancy", "Amiens", "Rouen", "Caen", "Le Mans", "Angers",
      "Brest", "Poitiers", "Limoges", "Clermont-Ferrand", "Besançon", "Avignon", "Nîmes", "Perpignan", "La Rochelle",
      "Annecy", "Mulhouse", "Le Havre", "Saint-Étienne", "Valence", "Toulon", "Arras", "Calais", "Quimper", "Vannes",
      "Chambéry", "Pau", "Bayonne", "Troyes", "Saint-Malo", "Lorient", "Colmar", "Cherbourg",
    ],
  },
  { tz: "Europe/Berlin", names: ["Berlin", "Hamburg", "München", "Köln", "Frankfurt", "Stuttgart", "Düsseldorf", "Leipzig", "Dresden", "Hannover", "Nürnberg", "Bremen", "Bonn", "Augsburg", "Mainz"] },
  { tz: "Europe/Zurich", names: ["Zürich", "Bern", "Basel", "Genève", "Lausanne", "Luzern"] },
  { tz: "Europe/Rome", names: ["Roma", "Milano", "Napoli", "Torino", "Firenze", "Bologna", "Venezia", "Verona"] },
  { tz: "Europe/Madrid", names: ["Madrid", "Barcelona", "Valencia", "Sevilla", "Zaragoza", "Toledo"] },
  { tz: "Europe/Brussels", names: ["Bruxelles", "Liège", "Gent", "Antwerpen", "Namur", "Brugge"] },
  { tz: "Europe/Amsterdam", names: ["Amsterdam", "Utrecht", "Rotterdam", "Den Haag", "Eindhoven"] },
  { tz: "Europe/Lisbon", names: ["Lisboa", "Porto", "Coimbra", "Braga"] },
];

/** The pairs of cities of the evaluation (its test set), in either direction: not in the data. */
const EVAL_PAIRS = new Set(["Lille Amiens", "Lyon Dijon", "Paris Nantes", "Caen Rouen", "Lyon Grenoble", "Paris Lille", "Bordeaux Toulouse", "Paris Lyon", "Brest Strasbourg", "Nantes Rennes"].flatMap((pair) => [pair, pair.split(" ").reverse().join(" ")]));

/** Two cities of a country, the countries weighted by their number of cities, not a pair of the evaluation. */
export function cityPair(rnd: () => number): { from: string; to: string; tz: string } {
  const all = PAIR_CITIES.flatMap(({ tz, names }) => names.map((name) => ({ tz, name })));
  for (;;) {
    const { tz, name: from } = pick(rnd, all);
    const to = pick(rnd, PAIR_CITIES.find((country) => country.tz === tz)!.names);
    if (to !== from && !EVAL_PAIRS.has(`${from} ${to}`)) return { from, to, tz };
  }
}

/** The questions of [cityPair], by kind: a journey now, at an hour, over a whole day. */
const COMPACT: Record<"journey" | "depart_at" | "whole_day", Record<Lang, string[]>> = {
  journey: {
    fr: ["Un {from} {to}, comment faire ?", "{from} → {to}, comment y aller ?", "{from} {to} en train ?", "{from}-{to} en transports", "Je cherche un {from} {to}", "Comment faire un {from} {to} ?"],
    en: ["{from} to {to} by train?", "{from} → {to}, how?", "{from}-{to} by public transport"],
    de: ["{from} - {to} mit dem Zug?", "{from} → {to}, wie?"],
    es: ["¿{from} - {to} en tren?", "{from} → {to}, ¿cómo?"],
    it: ["{from} - {to} in treno?", "{from} → {to}, come?"],
    nl: ["{from} - {to} met de trein?", "{from} → {to}, hoe?"],
    pt: ["{from} - {to} de comboio?", "{from} → {to}, como?"],
  },
  depart_at: {
    fr: ["Un {from} {to} {day} vers {hour} ?", "{from} → {to} {day} à {hour}", "{from} {to} {day} {hour}", "{from} {to} {day} à {hour}"],
    en: ["{from} → {to} {day} around {hour}?", "{from}-{to} {day} at {hour}", "{from} {to} {day} {hour}"],
    de: ["{from} - {to} {day} gegen {hour}?", "{from} {to} {day} {hour}"],
    es: ["¿{from} - {to} {day} sobre las {hour}?", "{from} {to} {day} a las {hour}"],
    it: ["{from} - {to} {day} verso le {hour}?", "{from} {to} {day} alle {hour}"],
    nl: ["{from} - {to} {day} rond {hour}?", "{from} {to} {day} {hour}"],
    pt: ["{from} - {to} {day} por volta das {hour}?", "{from} {to} {day} às {hour}"],
  },
  whole_day: {
    // a day without an hour ("paris nantes demain"): the itineraries of the whole day
    fr: ["Le {from} {to} le plus rapide {day}, sur toute la journée ?", "Le trajet le plus rapide pour un {from} {to} {day}", "Quel est le trajet le plus rapide {day} sur la journée pour un {from} {to} ?", "{from} {to} {day}", "{from} {to} {day} ?", "Un {from} {to} {day}", "{from} → {to} {day}"],
    en: ["Fastest {from} → {to} {day}, over the whole day?", "The quickest {from}-{to} {day}, all day long?", "{from} {to} {day}", "{from} to {to} {day}?"],
    de: ["Schnellste Verbindung {from} - {to} {day}, den ganzen Tag?", "{from} {to} {day}"],
    es: ["¿El {from} - {to} más rápido {day}, en todo el día?", "{from} {to} {day}"],
    it: ["Il {from} - {to} più veloce {day}, in tutta la giornata?", "{from} {to} {day}"],
    nl: ["Snelste {from} - {to} {day}, over de hele dag?", "{from} {to} {day}"],
    pt: ["O {from} - {to} mais rápido {day}, ao longo do dia?", "{from} {to} {day}"],
  },
};

/**
 * Parts of the day, from one hour to another: those of a journey asked in a few words ("paris lille ce soir",
 * "lyon grenoble demain matin"), told today or tomorrow.
 */
const PERIODS = { morning: [6, "11:59"], noon: [11, "13:59"], afternoon: [14, "17:59"], evening: [18, "23:59"] } as const;

/** A part of the day ([PERIODS]) in [lang]: today, tomorrow. */
const PERIOD_WORDS: Record<keyof typeof PERIODS, Record<Lang, [string, string]>> = {
  morning: {
    fr: ["ce matin", "demain matin"],
    en: ["this morning", "tomorrow morning"],
    de: ["heute Morgen", "morgen früh"],
    es: ["esta mañana", "mañana por la mañana"],
    it: ["stamattina", "domani mattina"],
    nl: ["vanochtend", "morgenochtend"],
    pt: ["esta manhã", "amanhã de manhã"],
  },
  noon: {
    fr: ["ce midi", "demain midi"],
    en: ["today at noon", "tomorrow at noon"],
    de: ["heute Mittag", "morgen Mittag"],
    es: ["hoy a mediodía", "mañana a mediodía"],
    it: ["oggi a mezzogiorno", "domani a mezzogiorno"],
    nl: ["vandaag rond de middag", "morgen rond de middag"],
    pt: ["hoje ao meio-dia", "amanhã ao meio-dia"],
  },
  afternoon: {
    fr: ["cet après-midi", "demain après-midi"],
    en: ["this afternoon", "tomorrow afternoon"],
    de: ["heute Nachmittag", "morgen Nachmittag"],
    es: ["esta tarde", "mañana por la tarde"],
    it: ["oggi pomeriggio", "domani pomeriggio"],
    nl: ["vanmiddag", "morgenmiddag"],
    pt: ["esta tarde", "amanhã à tarde"],
  },
  evening: {
    fr: ["ce soir", "demain soir"],
    en: ["tonight", "tomorrow evening"],
    de: ["heute Abend", "morgen Abend"],
    es: ["esta noche", "mañana por la noche"],
    it: ["stasera", "domani sera"],
    nl: ["vanavond", "morgenavond"],
    pt: ["esta noite", "amanhã à noite"],
  },
};

/** The journeys of a part of the day ({period}) between two cities, in a few words. */
const COMPACT_PERIOD: Record<Lang, string[]> = {
  fr: ["{from} {to} {period}", "{from} {to} {period} ?", "Un {from} {to} {period}", "{from} → {to} {period}"],
  en: ["{from} {to} {period}", "{from} to {to} {period}?"],
  de: ["{from} {to} {period}", "{from} - {to} {period}?"],
  es: ["{from} {to} {period}", "¿{from} - {to} {period}?"],
  it: ["{from} {to} {period}", "{from} - {to} {period}?"],
  nl: ["{from} {to} {period}", "{from} - {to} {period}?"],
  pt: ["{from} {to} {period}", "{from} - {to} {period}?"],
};

/** The questions of [cityPair] without words of a language: the language of the interface tells that of the answer. */
/**
 * Two city names alone: separated by a space in 4 of 7 of them, as typed most often ("lille amiens"; tools11 took
 * "Lille Amiens" for a stop, the stops of two words alone being departures: "Porto Campanhã").
 */
const BARE = ["{from} {to}", "{from} {to}", "{from} {to}", "{from} {to} ?", "{from} → {to}", "{from} - {to}", "{from}-{to}?"];

/**
 * A trip told in two messages: the origin ("je pars de Paris"), the model asking the destination, then its name alone
 * ("Lyon"); or the destination first, then the origin.
 */
const TRIP_FROM: Record<Lang, string[]> = {
  fr: ["Je pars de {from}", "je pars de {from}", "Départ de {from}", "Je suis à {from}"],
  en: ["I'm leaving from {from}", "I'm in {from}", "Leaving from {from}"],
  de: ["Ich fahre{when} von {from} ab", "Ich bin in {from}"],
  es: ["Salgo de {from}", "Estoy en {from}"],
  it: ["Parto da {from}", "Sono a {from}"],
  nl: ["Ik vertrek uit {from}", "Ik ben in {from}"],
  pt: ["Parto de {from}", "Estou em {from}"],
};
const ASK_TO: Record<Lang, string> = {
  fr: "Où voulez-vous aller depuis {from} ?",
  en: "Where do you want to go from {from}?",
  de: "Wohin möchten Sie von {from} aus fahren?",
  es: "¿Adónde quiere ir desde {from}?",
  it: "Dove vuole andare da {from}?",
  nl: "Waar wilt u naartoe vanaf {from}?",
  pt: "Para onde quer ir a partir de {from}?",
};
const TRIP_TO: Record<Lang, string[]> = {
  fr: ["Je vais à {to}", "je vais à {to}", "Je veux aller à {to}"],
  en: ["I'm going to {to}", "I want to go to {to}"],
  de: ["Ich will nach {to}", "Ich fahre nach {to}"],
  es: ["Voy a {to}", "Quiero ir a {to}"],
  it: ["Vado a {to}", "Voglio andare a {to}"],
  nl: ["Ik wil naar {to}", "Ik ga naar {to}"],
  pt: ["Vou para {to}", "Quero ir para {to}"],
};
const ASK_FROM: Record<Lang, string> = {
  fr: "D'où partez-vous pour aller à {to} ?",
  en: "Where are you leaving from to go to {to}?",
  de: "Von wo fahren Sie nach {to} ab?",
  es: "¿Desde dónde sale para ir a {to}?",
  it: "Da dove parte per andare a {to}?",
  nl: "Vanaf waar vertrekt u naar {to}?",
  pt: "De onde parte para ir para {to}?",
};

/** The reply of the user to [ASK_FROM]: the origin alone, or with a word ("de Paris"). */
const FROM_REPLY: Record<Lang, string[]> = {
  fr: ["{from}", "{from}", "de {from}", "depuis {from}", "Je pars de {from}"],
  en: ["{from}", "{from}", "from {from}", "From {from}"],
  de: ["{from}", "{from}", "von {from}", "ab {from}"],
  es: ["{from}", "{from}", "desde {from}", "de {from}"],
  it: ["{from}", "{from}", "da {from}"],
  nl: ["{from}", "{from}", "vanuit {from}", "van {from}"],
  pt: ["{from}", "{from}", "de {from}", "a partir de {from}"],
};

/** The reply of the user to [ASK_TO]: the destination alone, or with a word ("à Lyon"). */
const TO_REPLY: Record<Lang, string[]> = {
  fr: ["{to}", "{to}", "à {to}", "vers {to}", "Je vais à {to}"],
  en: ["{to}", "{to}", "to {to}", "To {to}"],
  de: ["{to}", "{to}", "nach {to}"],
  es: ["{to}", "{to}", "a {to}"],
  it: ["{to}", "{to}", "a {to}"],
  nl: ["{to}", "{to}", "naar {to}"],
  pt: ["{to}", "{to}", "para {to}"],
};

/**
 * A journey told in a sentence, the origin and the destination in any order ("je pars de Brest, je vais à
 * Strasbourg"): a journey, not the origin alone of [TRIP_FROM]. {when} is a day, an hour or a part of the day, or
 * nothing (see [WHEN_HOUR], [PERIOD_WORDS]).
 */
const TRIP_SENTENCE: Record<Lang, string[]> = {
  fr: [
    "je pars de {from}, je vais à {to}{when}", "Je pars de {from} et je vais à {to}{when}", "Je suis à {from}, je veux aller à {to}{when}",
    "je suis à {from} et je dois aller à {to}{when}", "Je vais à {to} depuis {from}{when}", "Je voudrais aller de {from} à {to}{when}",
    "Pour aller de {from} à {to}{when} ?", "Je dois aller à {to}{when}, je pars de {from}", "de {from} à {to}{when}",
    "J'aimerais me rendre à {to} en partant de {from}{when}", "je veux aller de {from} à {to}{when}", "Départ {from}, arrivée {to}{when}",
  ],
  en: [
    "I'm leaving from {from}, going to {to}{when}", "I'm in {from} and want to go to {to}{when}", "I need to get to {to}{when} from {from}",
    "Going from {from} to {to}{when}", "from {from} to {to}{when}", "I want to go from {from} to {to}{when}",
  ],
  de: ["Ich fahre von {from} nach {to}{when}", "Ich bin in {from} und will nach {to}{when}", "von {from} nach {to}{when}", "Ich muss{when} von {from} nach {to}"],
  es: ["Salgo de {from} y voy a {to}{when}", "Estoy en {from} y quiero ir a {to}{when}", "de {from} a {to}{when}", "Quiero ir a {to} desde {from}{when}"],
  it: ["Parto da {from} e vado a {to}{when}", "Sono a {from} e voglio andare a {to}{when}", "da {from} a {to}{when}", "Devo andare a {to} da {from}{when}"],
  nl: ["Ik vertrek uit {from} en ga naar {to}{when}", "Ik ben in {from} en wil naar {to}{when}", "van {from} naar {to}{when}"],
  pt: ["Parto de {from} e vou para {to}{when}", "Estou em {from} e quero ir para {to}{when}", "de {from} para {to}{when}"],
};

/** A day and an hour ({day} {hour}) in [lang]: "demain à 8h". */
const WHEN_HOUR: Record<Lang, string[]> = {
  fr: ["{day} à {hour}", "{day} {hour}", "{day} vers {hour}"],
  en: ["{day} at {hour}", "{day} around {hour}"],
  de: ["{day} um {hour}", "{day} gegen {hour}"],
  es: ["{day} a las {hour}"],
  it: ["{day} alle {hour}"],
  nl: ["{day} om {hour}"],
  pt: ["{day} às {hour}"],
};

/** The reply of the user once the model asked which place, by the city of its candidate. */
const AMBIGUITY_REPLY: Record<Lang, string[]> = {
  fr: ["{city}", "à {city}", "Celui de {city}", "c'est à {city}", "{city} !"],
  en: ["{city}", "in {city}", "The one in {city}"],
  de: ["{city}", "in {city}", "Die in {city}"],
  es: ["{city}", "en {city}", "La de {city}"],
  it: ["{city}", "a {city}", "Quella di {city}"],
  nl: ["{city}", "in {city}", "Die in {city}"],
  pt: ["{city}", "em {city}", "A de {city}"],
};

/** Cities named alone ("Lyon"): the user asked which station (ambiguous_ask), not those of the evaluation. */
const ALONE_CITIES = PAIR_CITIES.flatMap(({ names }) => names).filter((name) => name !== "Lyon");

/** A stop or a station named alone ("Gare de Lyon", "gare de lyon"): its departures. */
const BARE_STOP = ["{stop}", "{stop} ?", "{stop}?"];

/**
 * A question following a journey in a word or two, the same journey then: "demain" (the whole day), "demain 8h" (at
 * an hour), "demain soir" (a part of the day, see PERIOD_WORDS).
 */
const SHORT_FOLLOW_UP: Record<Lang, string[]> = {
  fr: ["{when}", "{when} ?", "Et {when} ?"],
  en: ["{when}", "{when}?", "And {when}?"],
  de: ["{when}", "{when}?", "Und {when}?"],
  es: ["{when}", "¿{when}?", "¿Y {when}?"],
  it: ["{when}", "{when}?", "E {when}?"],
  nl: ["{when}", "{when}?", "En {when}?"],
  pt: ["{when}", "{when}?", "E {when}?"],
};

/** A question following a journey: later than the itineraries given (the same journey after the last one). */
const LATER: Record<Lang, string[]> = {
  fr: ["plus tard", "Plus tard ?", "Et plus tard ?", "Il y a plus tard ?", "Un peu plus tard ?"],
  en: ["later", "Later?", "Anything later?"],
  de: ["später", "Später?", "Gibt es später etwas?"],
  es: ["más tarde", "¿Más tarde?"],
  it: ["più tardi", "Più tardi?"],
  nl: ["later", "Later?"],
  pt: ["mais tarde", "Mais tarde?"],
};

/** A question following a journey of a day: arriving by an hour that day. */
const ARRIVE_FOLLOW_UP: Record<Lang, string[]> = {
  fr: ["en arrivant avant {hour}", "Pour arriver avant {hour} ?", "Et pour être là-bas à {hour} ?", "je dois arriver à {hour}"],
  en: ["arriving by {hour}", "To arrive before {hour}?", "I need to be there by {hour}"],
  de: ["Ankunft vor {hour}", "Um vor {hour} anzukommen?"],
  es: ["llegando antes de las {hour}", "¿Para llegar antes de las {hour}?"],
  it: ["arrivando prima delle {hour}", "Per arrivare entro le {hour}?"],
  nl: ["aankomst voor {hour}", "Om voor {hour} aan te komen?"],
  pt: ["chegando antes das {hour}", "Para chegar antes das {hour}?"],
};

/** A question following a journey: the way back, at a time ("et le retour demain soir ?"). */
const BACK_WHEN: Record<Lang, string[]> = {
  fr: ["et le retour {when} ?", "Et le retour {when} ?", "retour {when}", "Et pour revenir {when} ?"],
  en: ["and back {when}?", "The way back {when}?"],
  de: ["und zurück {when}?", "Rückfahrt {when}?"],
  es: ["¿y la vuelta {when}?", "vuelta {when}"],
  it: ["e il ritorno {when}?", "ritorno {when}"],
  nl: ["en terug {when}?", "terugreis {when}"],
  pt: ["e o regresso {when}?", "regresso {when}"],
};

/** A question following a journey: the same one tomorrow morning, the other way, tomorrow at an hour. */
const FOLLOW_UP: Record<"morning" | "back" | "hour", Record<Lang, string[]>> = {
  morning: {
    fr: ["Et demain matin ?", "Et pour demain matin ?"],
    en: ["And tomorrow morning?", "What about tomorrow morning?"],
    de: ["Und morgen früh?"],
    es: ["¿Y mañana por la mañana?"],
    it: ["E domani mattina?"],
    nl: ["En morgenochtend?"],
    pt: ["E amanhã de manhã?"],
  },
  back: {
    fr: ["Et dans l'autre sens ?", "Et le retour ?"],
    en: ["And the other way?", "And back?"],
    de: ["Und zurück?", "Und in die andere Richtung?"],
    es: ["¿Y la vuelta?"],
    it: ["E il ritorno?"],
    nl: ["En terug?"],
    pt: ["E o regresso?"],
  },
  hour: {
    fr: ["Et demain vers {hour} ?"],
    en: ["And tomorrow around {hour}?"],
    de: ["Und morgen gegen {hour}?"],
    es: ["¿Y mañana sobre las {hour}?"],
    it: ["E domani verso le {hour}?"],
    nl: ["En morgen rond {hour}?"],
    pt: ["E amanhã por volta das {hour}?"],
  },
};

/** Stations for their departures. */
const STATIONS = [
  "Lyon Perrache", "Paris Gare du Nord", "Paris Montparnasse", "Marseille Saint-Charles", "Bordeaux Saint-Jean",
  "Toulouse Matabiau", "Lille Flandres", "Gare de Nantes", "Gare de Strasbourg", "Gare de Grenoble", "Berlin Hbf", "Hamburg Hbf",
  "Köln Hbf", "Frankfurt (Main) Hbf", "Rotterdam Centraal", "Amsterdam Zuid", "Bern Bahnhof", "Basel SBB", "Barcelona Sants",
  "Roma Termini", "Milano Porta Garibaldi", "Gent-Sint-Pieters", "Porto Campanhã", "Antwerpen-Centraal",
  "Bruxelles-Central", "Liège-Guillemins", "Zürich HB", "Genève Cornavin", "Luxembourg Gare Centrale", "München Hbf",
  "Wien Hauptbahnhof", "Lisboa Oriente",
];

/** Transit modes asked at a stop, and stops served by them. */
const MODE_STOPS: Record<"SUBWAY" | "TRAM" | "BUS", string[]> = {
  SUBWAY: ["Lille Flandres", "Marseille Saint-Charles", "Toulouse Matabiau", "Barcelona Sants", "Roma Termini",
    "Milano Centrale", "Berlin Alexanderplatz", "Lisboa Oriente", "Wien Hauptbahnhof", "Rotterdam Centraal"],
  TRAM: ["Strasbourg Homme de Fer", "Gare de Grenoble", "Bordeaux Saint-Jean", "Montpellier Comédie", "Nantes Commerce",
    "Amsterdam Centraal", "Basel Barfüsserplatz", "Zürich HB", "Den Haag Centraal", "Porto Trindade"],
  BUS: ["Rennes République", "Tours Jean Jaurès", "Dijon Darcy", "Brugge Station", "Genève Cornavin",
    "Luxembourg Hamilius", "Orléans Gare", "Gare du Mans"],
};

/** Stop names of several cities: ambiguous without the city. */
const AMBIGUOUS = ["Victor Hugo", "République", "Hôtel de Ville", "Jean Jaurès", "Gambetta", "Liberté", "Gare Centrale", "Rathaus", "Bahnhof", "Saint-Charles"];

const WEEKDAYS: Record<Lang, string[]> = {
  fr: ["dimanche", "lundi", "mardi", "mercredi", "jeudi", "vendredi", "samedi"],
  en: ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"],
  de: ["Sonntag", "Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag"],
  es: ["domingo", "lunes", "martes", "miércoles", "jueves", "viernes", "sábado"],
  it: ["domenica", "lunedì", "martedì", "mercoledì", "giovedì", "venerdì", "sabato"],
  nl: ["zondag", "maandag", "dinsdag", "woensdag", "donderdag", "vrijdag", "zaterdag"],
  pt: ["domingo", "segunda-feira", "terça-feira", "quarta-feira", "quinta-feira", "sexta-feira", "sábado"],
};

const TOMORROW: Record<Lang, string> = { fr: "demain", en: "tomorrow", de: "morgen", es: "mañana", it: "domani", nl: "morgen", pt: "amanhã" };

/** The day after tomorrow, in [lang]. */
const DAY_AFTER_TOMORROW: Record<Lang, string> = {
  fr: "après-demain", en: "the day after tomorrow", de: "übermorgen", es: "pasado mañana", it: "dopodomani", nl: "overmorgen", pt: "depois de amanhã",
};

/** "le 3 janvier" in [lang], the day [iso] (YYYY-MM-DD): a date told without its year (the next one, in January). */
function onDate(lang: Lang, iso: string): string {
  const day = Number(iso.slice(8, 10));
  const month = new Date(`${iso}T12:00:00Z`).toLocaleDateString(lang, { month: "long", timeZone: "UTC" });
  return { fr: `le ${day} ${month}`, en: `on ${month} ${day}`, de: `am ${day}. ${month}`, es: `el ${day} de ${month}`, it: `il ${day} ${month}`, nl: `op ${day} ${month}`, pt: `a ${day} de ${month}` }[lang];
}

/** "on Saturday" in [lang]. */
function onWeekday(lang: Lang, day: number): string {
  const name = WEEKDAYS[lang][day];
  return { fr: name, en: `on ${name}`, de: `am ${name}`, es: `el ${name}`, it: name, nl: `op ${name}`, pt: `na ${name}` }[lang];
}

/** Hour as said in [lang]: 9h, 9 am / 5 pm, 9 Uhr, las 9, le 9, 9 uur, 9h. */
function hourText(lang: Lang, hour: number): string {
  if (lang === "en") return hour < 12 ? `${hour} am` : hour === 12 ? "noon" : `${hour - 12} pm`;
  return { fr: `${hour}h`, de: `${hour} Uhr`, es: `${hour}`, it: `${hour}`, nl: `${hour} uur`, pt: `${hour}h` }[lang];
}

const ARRIVE_BY: Record<Lang, string[]> = {
  fr: ["Je dois être à {to} {day} à {hour}, en partant de {from}. Quand partir ?", "Comment arriver à {to} avant {hour} {day} depuis {from} ?"],
  en: ["I need to be at {to} by {hour} {day}, leaving from {from}. When should I leave?", "Get me to {to} by {hour} {day} from {from}."],
  de: ["Ich muss {day} um {hour} in {to} sein, ab {from}. Wann muss ich los?", "Wie bin ich {day} bis {hour} in {to}, von {from} aus?"],
  es: ["Tengo que estar en {to} {day} a las {hour}, saliendo de {from}. ¿Cuándo salgo?", "¿Cómo llego a {to} antes de las {hour} {day} desde {from}?"],
  it: ["Devo essere a {to} {day} alle {hour}, partendo da {from}. Quando devo partire?", "Come arrivo a {to} entro le {hour} {day} da {from}?"],
  nl: ["Ik moet {day} om {hour} in {to} zijn, vanaf {from}. Wanneer moet ik vertrekken?"],
  pt: ["Preciso de estar em {to} {day} às {hour}, saindo de {from}. A que horas parto?"],
};

const DEPART_AT: Record<Lang, string[]> = {
  fr: ["Comment aller de {from} à {to} {day} à {hour} ?", "Itinéraire {from} → {to} {day}, départ vers {hour}"],
  en: ["How do I get from {from} to {to} {day} at {hour}?", "Trains from {from} to {to} {day} around {hour}"],
  de: ["Wie komme ich {day} um {hour} von {from} nach {to}?"],
  es: ["¿Cómo voy de {from} a {to} {day} a las {hour}?"],
  it: ["Come vado da {from} a {to} {day} alle {hour}?"],
  nl: ["Hoe kom ik {day} om {hour} van {from} naar {to}?"],
  pt: ["Como vou de {from} para {to} {day} às {hour}?"],
};

const WHOLE_DAY: Record<Lang, string[]> = {
  fr: ["Quel est le trajet le plus rapide {day} sur la journée entre {from} et {to} ?", "Tous les trains de {from} à {to} {day}, sur toute la journée"],
  en: ["What is the fastest connection {day} over the whole day from {from} to {to}?", "All the trains from {from} to {to} {day}, the whole day"],
  de: ["Was ist die schnellste Verbindung {day} über den ganzen Tag von {from} nach {to}?"],
  es: ["¿Cuál es el trayecto más rápido {day} en todo el día de {from} a {to}?"],
  it: ["Qual è il viaggio più veloce {day} in tutta la giornata da {from} a {to}?"],
  nl: ["Wat is de snelste verbinding {day} over de hele dag van {from} naar {to}?"],
  pt: ["Qual é a viagem mais rápida {day} ao longo do dia de {from} para {to}?"],
};

const LAST_EVENING: Record<Lang, string> = {
  fr: "Quel est le dernier train demain soir de {from} à {to} ?",
  en: "What is the last train tomorrow evening from {from} to {to}?",
  de: "Was ist der letzte Zug morgen Abend von {from} nach {to}?",
  es: "¿Cuál es el último tren mañana por la noche de {from} a {to}?",
  it: "Qual è l'ultimo treno domani sera da {from} a {to}?",
  nl: "Wat is de laatste trein morgenavond van {from} naar {to}?",
  pt: "Qual é o último comboio amanhã à noite de {from} para {to}?",
};

const JOURNEY: Record<Lang, string[]> = {
  fr: ["Comment aller de {from} à {to} ?", "Je veux aller à {to} depuis {from}", "Trajet {from} {to}"],
  en: ["How do I get from {from} to {to}?", "Route from {from} to {to}", "I want to go to {to} from {from}"],
  de: ["Wie komme ich von {from} nach {to}?", "Verbindung von {from} nach {to}"],
  es: ["¿Cómo voy de {from} a {to}?", "Quiero ir de {from} a {to}"],
  it: ["Come vado da {from} a {to}?", "Percorso da {from} a {to}"],
  nl: ["Hoe kom ik van {from} naar {to}?", "Reis van {from} naar {to}"],
  pt: ["Como vou de {from} para {to}?", "Quero ir de {from} para {to}"],
};

const WHEELCHAIR: Record<Lang, string[]> = {
  fr: ["Itinéraire accessible en fauteuil roulant de {from} à {to}", "Je suis en fauteuil : comment aller de {from} à {to} ?"],
  en: ["Wheelchair accessible route from {from} to {to}", "I use a wheelchair: how do I get from {from} to {to}?"],
  de: ["Rollstuhlgerechte Verbindung von {from} nach {to}"],
  es: ["Ruta accesible en silla de ruedas de {from} a {to}"],
  it: ["Percorso accessibile in sedia a rotelle da {from} a {to}"],
  nl: ["Rolstoeltoegankelijke route van {from} naar {to}"],
  pt: ["Percurso acessível em cadeira de rodas de {from} para {to}"],
};

/** "the next trams at {stop}", by mode. */
const DEPARTURES_MODE: Record<Lang, Record<keyof typeof MODE_STOPS, string>> = {
  fr: { SUBWAY: "Prochains métros à {stop}", TRAM: "Prochains trams à {stop}", BUS: "Prochains bus à {stop}" },
  en: { SUBWAY: "Next metros at {stop}", TRAM: "Next trams at {stop}", BUS: "Next buses at {stop}" },
  de: { SUBWAY: "Nächste U-Bahnen ab {stop}", TRAM: "Nächste Straßenbahnen ab {stop}", BUS: "Nächste Busse ab {stop}" },
  es: { SUBWAY: "Próximos metros en {stop}", TRAM: "Próximos tranvías en {stop}", BUS: "Próximos autobuses en {stop}" },
  it: { SUBWAY: "Prossime metro a {stop}", TRAM: "Prossimi tram a {stop}", BUS: "Prossimi autobus a {stop}" },
  nl: { SUBWAY: "Volgende metro's bij {stop}", TRAM: "Volgende trams bij {stop}", BUS: "Volgende bussen bij {stop}" },
  pt: { SUBWAY: "Próximos metros em {stop}", TRAM: "Próximos elétricos em {stop}", BUS: "Próximos autocarros em {stop}" },
};

/** The whole board of a stop: no mode nor line in the arguments (the user named none). */
const DEPARTURES: Record<Lang, string[]> = {
  fr: ["Prochains départs à {stop}", "Quels trains partent bientôt de {stop} ?", "Quels sont les prochains départs de {stop} ?", "Tableau des départs de {stop}", "Qu'est-ce qui part de {stop} maintenant ?"],
  en: ["Next departures from {stop}", "What leaves {stop} soon?", "What are the next departures at {stop}?", "Departure board of {stop}", "Show me the departures from {stop}"],
  de: ["Nächste Abfahrten ab {stop}", "Was fährt als Nächstes ab {stop}?", "Abfahrtstafel von {stop}"],
  es: ["Próximas salidas en {stop}", "¿Qué sale pronto de {stop}?", "Panel de salidas de {stop}"],
  it: ["Prossime partenze da {stop}", "Cosa parte adesso da {stop}?", "Tabellone delle partenze di {stop}"],
  nl: ["Volgende vertrekken vanaf {stop}", "Wat vertrekt er straks van {stop}?", "Vertrekbord van {stop}"],
  pt: ["Próximas partidas em {stop}", "O que sai agora de {stop}?", "Painel de partidas de {stop}"],
};

const AMBIGUOUS_CITY: Record<Lang, string> = {
  fr: "Prochains départs à l'arrêt {stop} à {city}",
  en: "Next departures at the {stop} stop in {city}",
  de: "Nächste Abfahrten an der Haltestelle {stop} in {city}",
  es: "Próximas salidas en la parada {stop} en {city}",
  it: "Prossime partenze alla fermata {stop} a {city}",
  nl: "Volgende vertrekken bij halte {stop} in {city}",
  pt: "Próximas partidas na paragem {stop} em {city}",
};

/** Stop names of the cities of a country, for a journey between two of them in one city. */
const JOURNEY_NAMES = [
  ["Victor Hugo", "République", "Hôtel de Ville", "Jean Jaurès", "Gambetta", "Liberté", "Gare", "Mairie", "Saint-Charles", "Pasteur", "Foch", "Carnot"],
  ["Rathaus", "Bahnhof", "Marktplatz", "Hauptbahnhof", "Post", "Kirche", "Schillerplatz", "Goetheplatz", "Bismarckplatz", "Friedhof"],
];

/** A journey between two stops of a city, the origin a name of several cities: the city told after them. */
const AMBIGUOUS_JOURNEY: Record<Lang, string[]> = {
  fr: ["Comment aller de {from} à {to} à {city} ?", "Trajet de {from} à {to}, à {city}"],
  en: ["How do I get from {from} to {to} in {city}?", "Route from {from} to {to}, in {city}"],
  de: ["Wie komme ich in {city} von {from} nach {to}?"],
  es: ["¿Cómo voy de {from} a {to} en {city}?"],
  it: ["Come vado da {from} a {to} a {city}?"],
  nl: ["Hoe kom ik in {city} van {from} naar {to}?"],
  pt: ["Como vou de {from} para {to} em {city}?"],
};

export function ambiguousCityPrompt(lang: Lang, stop: string, city: string): string {
  return AMBIGUOUS_CITY[lang].replace("{stop}", stop).replace("{city}", city);
}

/** [template] with [values] ("de le Capitole" said "du Capitole"). */
const fill = (template: string, values: Record<string, string>) =>
  template
    .replace(/\{(\w+)\}/g, (_, key: string) => values[key] ?? `{${key}}`)
    .replace(/\b(de|à) le /g, (_, word: string) => (word === "de" ? "du " : "au "));

/**
 * Cities of the questions about an area (not those of the evaluation): a place in the center and the modes of their
 * lines (for route_details and the lines of a mode).
 */
const CITIES: { city: string; spots: string[]; modes: ("TRAM" | "SUBWAY" | "BUS")[] }[] = [
  { city: "Strasbourg", spots: ["la place Kléber", "Homme de Fer", "la gare de Strasbourg"], modes: ["TRAM", "BUS"] },
  { city: "Montpellier", spots: ["la place de la Comédie", "Corum", "la gare Saint-Roch"], modes: ["TRAM", "BUS"] },
  { city: "Bordeaux", spots: ["la place de la Victoire", "Quinconces", "la gare Saint-Jean"], modes: ["TRAM", "BUS"] },
  { city: "Nantes", spots: ["Commerce", "la place Royale", "la gare de Nantes"], modes: ["TRAM", "BUS"] },
  { city: "Grenoble", spots: ["la place Victor Hugo", "Notre-Dame Musée", "la gare de Grenoble"], modes: ["TRAM", "BUS"] },
  { city: "Toulouse", spots: ["le Capitole", "Jean Jaurès", "la gare Matabiau"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Lille", spots: ["la Grand-Place", "Rihour", "la gare Lille Flandres"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Marseille", spots: ["le Vieux-Port", "Castellane", "la gare Saint-Charles"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Nice", spots: ["la place Masséna", "Jean Médecin", "la gare de Nice Ville"], modes: ["TRAM", "BUS"] },
  { city: "Rennes", spots: ["République", "Sainte-Anne", "la gare de Rennes"], modes: ["SUBWAY", "BUS"] },
  { city: "Berlin", spots: ["Alexanderplatz", "Potsdamer Platz", "Hackescher Markt"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "München", spots: ["Marienplatz", "Stachus", "Odeonsplatz"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Amsterdam", spots: ["Dam", "Leidseplein", "Museumplein"], modes: ["TRAM", "SUBWAY", "BUS"] },
  { city: "Bruxelles", spots: ["la Grand-Place", "la Bourse", "Porte de Namur"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Barcelona", spots: ["Plaça de Catalunya", "Sagrada Família", "Passeig de Gràcia"], modes: ["SUBWAY", "BUS"] },
  { city: "Milano", spots: ["Piazza del Duomo", "Cadorna", "Porta Venezia"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Wien", spots: ["Stephansplatz", "Karlsplatz", "Schwedenplatz"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Zürich", spots: ["Paradeplatz", "Bellevue", "Central"], modes: ["TRAM", "BUS"] },
  { city: "Lisboa", spots: ["Rossio", "Marquês de Pombal", "Cais do Sodré"], modes: ["SUBWAY", "TRAM", "BUS"] },
  { city: "Porto", spots: ["Avenida dos Aliados", "Trindade", "São Bento"], modes: ["SUBWAY", "BUS"] },
  { city: "Genève", spots: ["Plainpalais", "Bel-Air", "Cornavin"], modes: ["TRAM", "BUS"] },
  { city: "Köln", spots: ["Neumarkt", "Dom/Hbf", "Rudolfplatz"], modes: ["TRAM", "BUS"] },
];

/** A spot of a city without its French article, as a name: "la place Kléber" → "Place Kléber". */
const bare = (spot: string) => {
  const name = spot.replace(/^(la |le |l')/, "");
  return name.charAt(0).toUpperCase() + name.slice(1);
};

/** Names of the modes in the questions, by language: singular and plural. */
const MODE_NAMES: Record<Lang, Record<"TRAM" | "SUBWAY" | "BUS", [string, string]>> = {
  fr: { TRAM: ["tram", "tram"], SUBWAY: ["métro", "métro"], BUS: ["bus", "bus"] },
  en: { TRAM: ["tram", "tram"], SUBWAY: ["metro", "metro"], BUS: ["bus", "bus"] },
  de: { TRAM: ["Straßenbahn", "Straßenbahn"], SUBWAY: ["U-Bahn", "U-Bahn"], BUS: ["Bus", "Bus"] },
  es: { TRAM: ["tranvía", "tranvía"], SUBWAY: ["metro", "metro"], BUS: ["autobús", "autobús"] },
  it: { TRAM: ["tram", "tram"], SUBWAY: ["metro", "metropolitana"], BUS: ["autobus", "autobus"] },
  nl: { TRAM: ["tram", "tram"], SUBWAY: ["metro", "metro"], BUS: ["bus", "bus"] },
  pt: { TRAM: ["elétrico", "elétrico"], SUBWAY: ["metro", "metro"], BUS: ["autocarro", "autocarro"] },
};

const EXPLORE_AREA: Record<Lang, string[]> = {
  fr: ["Quelles lignes passent autour de {spot} à {city} ?", "Quels arrêts et quelles lignes y a-t-il près de {spot}, à {city} ?", "Montre-moi les transports autour de {spot} à {city}"],
  en: ["Which lines run around {bare} in {city}?", "What stops and lines are there near {bare}, {city}?", "Show me the public transport around {bare} in {city}"],
  de: ["Welche Linien fahren rund um {bare} in {city}?", "Welche Haltestellen und Linien gibt es bei {bare} in {city}?"],
  es: ["¿Qué líneas pasan cerca de {bare} en {city}?", "¿Qué paradas y líneas hay alrededor de {bare}, en {city}?"],
  it: ["Quali linee passano intorno a {bare} a {city}?", "Quali fermate e linee ci sono vicino a {bare}, a {city}?"],
  nl: ["Welke lijnen rijden rond {bare} in {city}?", "Welke haltes en lijnen zijn er bij {bare} in {city}?"],
  pt: ["Que linhas passam perto de {bare} em {city}?", "Que paragens e linhas há à volta de {bare}, em {city}?"],
};

/** The lines of a mode around a place: with a radius ({km}) or not. */
const EXPLORE_MODES: Record<Lang, [string, string]> = {
  fr: ["Quelles lignes de {mode} passent à moins de {km} km de {spot} à {city} ?", "Quels arrêts de {mode} y a-t-il près de {spot}, à {city} ?"],
  en: ["Which {mode} lines run within {km} km of {bare} in {city}?", "Which {mode} stops are there near {bare}, {city}?"],
  de: ["Welche {mode}linien fahren im Umkreis von {km} km um {bare} in {city}?", "Welche {mode}haltestellen gibt es bei {bare} in {city}?"],
  es: ["¿Qué líneas de {mode} pasan a menos de {km} km de {bare} en {city}?", "¿Qué paradas de {mode} hay cerca de {bare}, en {city}?"],
  it: ["Quali linee di {mode} passano entro {km} km da {bare} a {city}?", "Quali fermate di {mode} ci sono vicino a {bare}, a {city}?"],
  nl: ["Welke {mode}lijnen rijden binnen {km} km van {bare} in {city}?", "Welke {mode}haltes zijn er bij {bare} in {city}?"],
  pt: ["Que linhas de {mode} passam a menos de {km} km de {bare} em {city}?", "Que paragens de {mode} há perto de {bare}, em {city}?"],
};

/** A line of a mode ({mode} {line}) in a city: explore_area of the mode, then route_details of the line. */
const ROUTE_DETAILS: Record<Lang, string[]> = {
  fr: ["Montre-moi la ligne {line} du {mode} de {city} sur une carte", "Par où passe le {mode} {line} à {city} ?", "Quels arrêts dessert la ligne {line} du {mode} à {city} ?"],
  en: ["Show me {mode} line {line} in {city} on a map", "Where does the {line} {mode} go in {city}?", "Which stops does {mode} line {line} serve in {city}?"],
  de: ["Zeig mir die {mode} {line} in {city} auf der Karte", "Welche Haltestellen hat die {mode} {line} in {city}?"],
  es: ["Muéstrame la línea {line} del {mode} de {city} en un mapa", "¿Por dónde pasa el {mode} {line} en {city}?"],
  it: ["Mostrami la linea {line} del {mode} di {city} sulla mappa", "Dove passa il {mode} {line} a {city}?"],
  nl: ["Laat {mode}lijn {line} in {city} op de kaart zien", "Welke haltes heeft {mode} {line} in {city}?"],
  pt: ["Mostra-me a linha {line} do {mode} de {city} no mapa", "Por onde passa o {mode} {line} em {city}?"],
};

const REACHABILITY: Record<Lang, string[]> = {
  fr: ["Où peut-on aller en {min} minutes en transports depuis {spot} à {city} ?", "Jusqu'où puis-je aller en {min} min depuis {spot}, à {city} ?"],
  en: ["Where can I go in {min} minutes by public transport from {bare} in {city}?", "How far can I get within {min} min from {bare}, {city}?"],
  de: ["Wohin komme ich in {min} Minuten mit den Öffis von {bare} in {city}?", "Wie weit komme ich in {min} Minuten ab {bare} in {city}?"],
  es: ["¿Adónde puedo ir en {min} minutos en transporte público desde {bare} en {city}?"],
  it: ["Dove posso arrivare in {min} minuti con i mezzi da {bare} a {city}?"],
  nl: ["Waar kom ik in {min} minuten met het OV vanaf {bare} in {city}?"],
  pt: ["Onde posso ir em {min} minutos de transportes desde {bare} em {city}?"],
};

/** The stops of the next train from a station to a destination: departures, then trip_details of its trip. */
const TRIP_DETAILS: Record<Lang, string[]> = {
  fr: ["Quels arrêts dessert le prochain {train} de {stop} vers {dest} ?", "Où s'arrête le prochain {train} pour {dest} au départ de {stop} ?", "Par où passe le prochain {train} {stop} → {dest} ?"],
  en: ["Which stops does the next {train} from {stop} to {dest} serve?", "Where does the next {train} to {dest} from {stop} stop?"],
  de: ["Wo hält der nächste {train} von {stop} nach {dest}?"],
  es: ["¿En qué paradas para el próximo {train} de {stop} a {dest}?"],
  it: ["Dove ferma il prossimo {train} da {stop} per {dest}?"],
  nl: ["Waar stopt de volgende {train} van {stop} naar {dest}?"],
  pt: ["Onde para o próximo {train} de {stop} para {dest}?"],
};

/** "train" in each language: a train of no known type (TGV, TER, ICE). */
export const TRAIN_WORD: Record<Lang, string> = { fr: "train", en: "train", de: "Zug", es: "tren", it: "treno", nl: "trein", pt: "comboio" };

const RENTALS: Record<Lang, string[]> = {
  fr: ["Vélos en libre-service près de {spot} à {city}", "Y a-t-il des trottinettes à louer autour de {spot}, à {city} ?", "Où trouver un vélo partagé près de {spot} à {city} ?"],
  en: ["Shared bikes near {bare} in {city}", "Are there scooters to rent around {bare}, {city}?", "Where can I find a shared bike near {bare} in {city}?"],
  de: ["Leihräder in der Nähe von {bare} in {city}", "Gibt es E-Scooter zum Mieten bei {bare} in {city}?"],
  es: ["Bicicletas compartidas cerca de {bare} en {city}", "¿Hay patinetes de alquiler cerca de {bare}, en {city}?"],
  it: ["Bici in condivisione vicino a {bare} a {city}", "Ci sono monopattini a noleggio vicino a {bare}, a {city}?"],
  nl: ["Deelfietsen bij {bare} in {city}", "Zijn er deelsteps te huur bij {bare} in {city}?"],
  pt: ["Bicicletas partilhadas perto de {bare} em {city}", "Há trotinetes para alugar perto de {bare}, em {city}?"],
};

/**
 * Places searched themselves: a stop or a station ({stop}), the stations of a city ({city}). Not their ids: the
 * answer never gives them (systemPrompt), the user would learn nothing from them.
 */
const SEARCH_PLACES: Record<Lang, [string[], string[]]> = {
  fr: [["Où se trouve l'arrêt {stop} ?", "Trouve la gare {stop}", "Cherche l'arrêt {stop}", "Coordonnées de {stop}"],
    ["Quelles gares y a-t-il à {city} ?", "Liste les gares de {city}"]],
  en: [["Where is the {stop} stop?", "Find the station {stop}", "Search the stop {stop}", "Coordinates of {stop}"],
    ["Which stations are there in {city}?", "List the stations of {city}"]],
  de: [["Wo ist die Haltestelle {stop}?", "Suche den Bahnhof {stop}"], ["Welche Bahnhöfe gibt es in {city}?"]],
  es: [["¿Dónde está la parada {stop}?", "Busca la estación {stop}"], ["¿Qué estaciones hay en {city}?"]],
  it: [["Dov'è la fermata {stop}?", "Cerca la stazione {stop}"], ["Quali stazioni ci sono a {city}?"]],
  nl: [["Waar is halte {stop}?", "Zoek station {stop}"], ["Welke stations zijn er in {city}?"]],
  pt: [["Onde fica a paragem {stop}?", "Procura a estação {stop}"], ["Que estações há em {city}?"]],
};

const DATA_SOURCES: Record<Lang, string[]> = {
  fr: ["Qui fournit les données de transport à {city} ?", "Sous quelle licence sont les horaires des transports de {city} ?", "Quels opérateurs et quelles sources de données couvrent {city} ?",
    "D'où viennent les horaires des bus de {city}, et qui gère le réseau ?", "Qui exploite les transports en commun de {city} ?", "Quelle compagnie fait rouler les trams de {city}, et d'où viennent ses horaires ?"],
  en: ["Who provides the transit data in {city}?", "Under which license are the timetables of {city}?", "Which operators and data feeds cover {city}?",
    "Where do the bus timetables of {city} come from, and who runs the network?", "Who operates public transport in {city}?"],
  de: ["Woher kommen die Fahrplandaten in {city}?", "Welche Verkehrsbetriebe und Datenquellen decken {city} ab?", "Wer betreibt den Nahverkehr in {city}, und woher kommen die Fahrpläne?"],
  es: ["¿De dónde vienen los datos de transporte de {city}?", "¿Qué operadores y fuentes de datos cubren {city}?", "¿Quién gestiona el transporte público de {city}?"],
  it: ["Da dove vengono i dati dei trasporti di {city}?", "Quali operatori e fonti di dati coprono {city}?", "Chi gestisce i trasporti pubblici di {city}?"],
  nl: ["Waar komen de OV-gegevens van {city} vandaan?", "Welke vervoerders en databronnen dekken {city}?", "Wie exploiteert het openbaar vervoer in {city}?"],
  pt: ["De onde vêm os dados de transportes de {city}?", "Que operadores e fontes de dados cobrem {city}?", "Quem gere os transportes públicos de {city}?"],
};

const SERVER_INFO: Record<Lang, string[]> = {
  fr: ["Le serveur a-t-il des données en temps réel ?", "Ce serveur MOTIS donne-t-il les vélos partagés ?", "Quelles sont les limites de ce serveur ?"],
  en: ["Does the server have real-time data?", "Which MOTIS version runs here, and does it have shared mobility?", "What are the limits of this server?"],
  de: ["Hat der Server Echtzeitdaten?", "Welche MOTIS-Version läuft auf dem Server?"],
  es: ["¿El servidor tiene datos en tiempo real?", "¿Qué versión de MOTIS usa el servidor?"],
  it: ["Il server ha dati in tempo reale?", "Quale versione di MOTIS usa il server?"],
  nl: ["Heeft de server realtimegegevens?", "Welke MOTIS-versie draait de server?"],
  pt: ["O servidor tem dados em tempo real?", "Que versão do MOTIS usa o servidor?"],
};

/** `YYYY-MM-DD` of [date] in [tz], and its day of the week. */
function localDay(date: Date, tz: string): { iso: string; weekday: number } {
  const iso = date.toLocaleDateString("sv", { timeZone: tz });
  return { iso, weekday: new Date(`${iso}T12:00:00Z`).getUTCDay() };
}

/** The day [days] after [iso] (YYYY-MM-DD). */
export const addDays = (iso: string, days: number) => {
  const d = new Date(`${iso}T12:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
};

const pad = (n: number) => String(n).padStart(2, "0");

/** The languages, French and English more often (most users), each with the others. */
const LANGS: Lang[] = ["fr", "fr", "fr", "en", "en", "de", "es", "it", "nl", "pt"];

/**
 * [count] cases from [seed], their dates from [start] (the current date of each one is up to 2 days later, at a random
 * hour: the dates told relative to it).
 */
export function cases(count: number, seed: number, start: Date = new Date()): Case[] {
  const rnd = random(seed);
  const kinds: [Case["kind"], number][] = [
    // the questions of plan_journey and departures (the most common), then those of the other tools; weights relative
    // to their sum: a new kind does not take the share of the others (fewer journeys of two cities alone, the model
    // calls departures for "Lille Amiens")
    ["arrive_by", 0.06],
    ["depart_at", 0.06],
    // raised again with the kinds of #529 (trip_sentence, ask_trip, ambiguous_reply): tools11 called departures for
    // "Lille Amiens", "Lyon Dijon"
    ["journey", 0.14],
    ["wheelchair", 0.04],
    ["whole_day", 0.05],
    ["last_evening", 0.04],
    ["period", 0.05],
    ["departures", 0.07],
    ["departures_mode", 0.03],
    ["ambiguous_city", 0.05],
    ["ambiguous_ask", 0.05],
    ["ambiguous_journey", 0.06],
    ["explore_area", 0.05],
    ["explore_modes", 0.04],
    ["route_details", 0.04],
    ["reachability", 0.05],
    ["trip_details", 0.06],
    ["rentals", 0.04],
    ["search_places", 0.04],
    ["data_sources", 0.03],
    ["server_info", 0.01],
    // a journey, then a question following it
    ["follow_up", 0.07],
    // the origin, then the destination when the model asks it (or the reverse)
    ["ask_trip", 0.07],
    // a journey told in a sentence ("je pars de Brest, je vais à Strasbourg demain")
    ["trip_sentence", 0.07],
    // a journey between two stops of several cities: the model asks which one (naming them), then the journey
    ["ambiguous_reply", 0.04],
  ];
  const total = kinds.reduce((sum, [, weight]) => sum + weight, 0);
  const kindOf = () => {
    let r = rnd() * total;
    for (const [kind, weight] of kinds) if ((r -= weight) < 0) return kind;
    return kinds[0][0];
  };
  /** The language of the interface of [c]: that of its question (and of its answer). */
  const withInterface = (c: Case): Case => ({ ...c, ui: c.lang });
  return Array.from({ length: count }, (_, i) => withInterface(caseOf(i)));

  function caseOf(i: number): Case {
    const kind = kindOf();
    const lang = pick(rnd, LANGS);
    // the current date: from now to 6 days later (each day of the week: else the model learns the days of the week of
    // the dates of the data, not those of the context), between 06:00 and 20:00 UTC
    // the last day of a month in 3 of 10 of them when there is one: "demain" in the next month, or year (tools10 gave
    // 2026-12-31 for tomorrow on December 31)
    const days = Array.from({ length: 7 }, (_, d) => new Date(start.getTime() + d * 86_400_000));
    const monthEnd = days.find((day) => new Date(day.getTime() + 86_400_000).getUTCDate() === 1);
    const now = new Date(monthEnd && rnd() < 0.3 ? monthEnd : pick(rnd, days));
    now.setUTCHours(6 + Math.floor(rnd() * 14), Math.floor(rnd() * 60), 0, 0);
    // half of the journeys at an hour or over a day asked in a few words, between two cities ("paris nantes demain");
    // 7 of 10 of the journeys now (two city names alone in 7 of 10 of them, see BARE)
    const compactShare = kind === "journey" ? 0.7 : 0.5;
    const compact =
      kind === "period" || kind === "ask_trip" || kind === "trip_sentence" || ((kind === "journey" || kind === "depart_at" || kind === "whole_day" || kind === "follow_up") && rnd() < compactShare)
        ? kind
        : undefined;
    const picked = compact ? cityPair(rnd) : pick(rnd, JOURNEYS);
    // a third of the questions in a few words at an hour or over a day typed in lower case, given so in the arguments
    const lower = compact !== undefined && kind !== "journey" && rnd() < 0.35;
    const journey = lower ? { ...picked, from: picked.from.toLowerCase(), to: picked.to.toLowerCase() } : picked;
    const today = localDay(now, journey.tz);
    // tomorrow, or a day of the week 2 to 6 days later
    // tomorrow, the day after tomorrow, or a day 2 to 6 days later: by its weekday ("samedi") or its date ("le 3
    // janvier", into the next month or year)
    const r = rnd();
    const inDays = r < 0.45 ? 1 : r < 0.6 ? 2 : 2 + Math.floor(rnd() * 5);
    const dayIso = addDays(today.iso, inDays);
    const said = rnd();
    const dayText =
      inDays === 1 ? TOMORROW[lang] : inDays === 2 && said < 0.4 ? DAY_AFTER_TOMORROW[lang] : said < 0.7 ? onWeekday(lang, (today.weekday + inDays) % 7) : onDate(lang, dayIso);
    const hour = 7 + Math.floor(rnd() * 14);
    const values = { from: journey.from, to: journey.to, day: dayText, hour: hourText(lang, hour) };
    const id = `${String(i).padStart(4, "0")}-${kind}-${lang}`;
    const journeyArgs = { from: journey.from, to: journey.to, language: lang };
    /**
     * When a trip is asked, in a few words, and its window: nothing (now), a day (the whole day), a day and an hour, a
     * part of the day (today while it is not over, else tomorrow).
     */
    const whenOf = (): { text: string; window: { time?: string; until?: string } } => {
      const form = pick(rnd, ["none", "day", "hour", "period"] as const);
      if (form === "none") return { text: "", window: {} };
      if (form === "day") return { text: dayText, window: { time: `${dayIso}T04:00`, until: `${dayIso}T23:59` } };
      if (form === "hour") return { text: fill(pick(rnd, WHEN_HOUR[lang]), { day: dayText, hour: hourText(lang, hour) }), window: { time: `${dayIso}T${pad(hour)}:00` } };
      const period = pick(rnd, Object.keys(PERIODS) as (keyof typeof PERIODS)[]);
      const [start, end] = PERIODS[period];
      const localHour = Number(now.toLocaleTimeString("sv", { timeZone: journey.tz }).slice(0, 2));
      const todayToo = localHour < Number(end.slice(0, 2)) && rnd() < 0.5;
      const day = todayToo ? today.iso : addDays(today.iso, 1);
      return { text: PERIOD_WORDS[period][lang][todayToo ? 0 : 1], window: { time: `${day}T${pad(start)}:00`, until: `${day}T${end}` } };
    };
    switch (kind) {
      case "arrive_by":
        return { id, kind, lang, now, prompt: fill(pick(rnd, ARRIVE_BY[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${dayIso}T${pad(hour)}:00`, arriveBy: true } } };
      case "depart_at":
        return { id, kind, lang, now, prompt: fill(pick(rnd, compact ? COMPACT.depart_at[lang] : DEPART_AT[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${dayIso}T${pad(hour)}:00` } } };
      case "journey": {
        const bare = compact !== undefined && rnd() < 0.7;
        const templates = bare ? BARE : compact ? COMPACT.journey[lang] : JOURNEY[lang];
        if (bare) {
          // in the language of the interface, French in 4 of 10 of them (the most common there); half of them typed in
          // lower case ("paris marseille"), given so in the arguments
          const ui: Lang = rnd() < 0.4 ? "fr" : lang;
          const lower = rnd() < 0.5;
          const named = lower ? { ...values, from: values.from.toLowerCase(), to: values.to.toLowerCase() } : values;
          const args = { from: named.from, to: named.to, language: ui };
          return { id, kind, lang: ui, now, bare, prompt: fill(pick(rnd, templates), named), call: { tool: "plan_journey", args } };
        }
        return { id, kind, lang, now, bare, prompt: fill(pick(rnd, templates), values), call: { tool: "plan_journey", args: journeyArgs } };
      }
      case "follow_up": {
        const first = { prompt: fill(pick(rnd, compact ? COMPACT.journey[lang] : JOURNEY[lang]), values), call: { tool: "plan_journey", args: journeyArgs } };
        const tomorrow = addDays(today.iso, 1);
        const which = pick(rnd, ["morning", "back", "hour", "short", "short", "later", "arrive", "back_when"] as const);
        if (which === "later") {
          // the time of the call: after the last itinerary given (set by the generation from the result)
          const prompt = fill(pick(rnd, LATER[lang]), values);
          return { id, kind, lang, now, prompt, before: first, later: true, call: { tool: "plan_journey", args: journeyArgs } };
        }
        if (which === "arrive") {
          // a journey of tomorrow, then arriving by an hour that day
          const day = { prompt: fill(pick(rnd, COMPACT.whole_day[lang]), { ...values, day: TOMORROW[lang] }), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${tomorrow}T04:00`, until: `${tomorrow}T23:59` } } };
          const prompt = fill(pick(rnd, ARRIVE_FOLLOW_UP[lang]), values);
          return { id, kind, lang, now, prompt, before: day, call: { tool: "plan_journey", args: { ...journeyArgs, time: `${tomorrow}T${pad(hour)}:00`, arriveBy: true } } };
        }
        if (which === "back_when") {
          // the other way, tomorrow at an hour or at a part of the day
          const period = pick(rnd, Object.keys(PERIODS) as (keyof typeof PERIODS)[]);
          const [start, end] = PERIODS[period];
          const atHour = rnd() < 0.4;
          const when = atHour ? fill(pick(rnd, WHEN_HOUR[lang]), { day: TOMORROW[lang], hour: hourText(lang, hour) }) : PERIOD_WORDS[period][lang][1];
          const window = atHour ? { time: `${tomorrow}T${pad(hour)}:00` } : { time: `${tomorrow}T${pad(start)}:00`, until: `${tomorrow}T${end}` };
          const prompt = fill(pick(rnd, BACK_WHEN[lang]), { when });
          return { id, kind, lang, now, prompt, before: first, call: { tool: "plan_journey", args: { from: journey.to, to: journey.from, language: lang, ...window } } };
        }
        if (which === "short") {
          // in a word or two: tomorrow (the whole day), tomorrow at an hour, tomorrow at a part of the day
          const form = pick(rnd, ["day", "hour", "period"] as const);
          const period = pick(rnd, Object.keys(PERIODS) as (keyof typeof PERIODS)[]);
          const [start, end] = PERIODS[period];
          const when =
            form === "day" ? TOMORROW[lang] : form === "hour" ? `${TOMORROW[lang]} ${hourText(lang, hour)}` : PERIOD_WORDS[period][lang][1];
          const window =
            form === "day"
              ? { time: `${tomorrow}T04:00`, until: `${tomorrow}T23:59` }
              : form === "hour"
                ? { time: `${tomorrow}T${pad(hour)}:00` }
                : { time: `${tomorrow}T${pad(start)}:00`, until: `${tomorrow}T${end}` };
          const lower = rnd() < 0.5;
          const prompt = fill(pick(rnd, SHORT_FOLLOW_UP[lang]), { when: lower ? when.toLowerCase() : when });
          return { id, kind, lang, now, prompt, before: first, call: { tool: "plan_journey", args: { ...journeyArgs, ...window } } };
        }
        const prompt = fill(pick(rnd, FOLLOW_UP[which][lang]), values);
        const args =
          which === "back"
            ? { from: journey.to, to: journey.from, language: lang }
            : { ...journeyArgs, time: `${tomorrow}T${which === "morning" ? "08" : pad(hour)}:00` };
        return { id, kind, lang, now, prompt, before: first, call: { tool: "plan_journey", args } };
      }
      case "ask_trip": {
        // the reply as typed (a third of them in lower case), alone or with a word ("de Paris"); the other city as in
        // the first message, with the day or the hour it tells ("je veux aller à Lyon demain"), kept in the call
        const originFirst = rnd() < 0.5;
        const typed = (name: string) => (rnd() < 0.35 ? name.toLowerCase() : name);
        const from = originFirst ? journey.from : typed(journey.from);
        const to = originFirst ? typed(journey.to) : journey.to;
        const when = rnd() < 0.5 ? whenOf() : { text: "", window: {} };
        // the day or the hour at its place in the sentence ("Ich fahre morgen von Bremen ab"), else at its end
        const template = pick(rnd, originFirst ? TRIP_FROM[lang] : TRIP_TO[lang]);
        const said = when.text ? ` ${when.text}` : "";
        const first = fill(template, { ...values, when: said }) + (template.includes("{when}") ? "" : said);
        const before = { prompt: first, answer: fill(originFirst ? ASK_TO[lang] : ASK_FROM[lang], values) };
        const prompt = fill(pick(rnd, originFirst ? TO_REPLY[lang] : FROM_REPLY[lang]), { from, to });
        return { id, kind, lang, now, prompt, before, call: { tool: "plan_journey", args: { from, to, language: lang, ...when.window } } };
      }
      case "trip_sentence": {
        const when = whenOf();
        const prompt = fill(pick(rnd, TRIP_SENTENCE[lang]), { ...values, when: when.text ? ` ${when.text}` : "" });
        return { id, kind, lang, now, prompt, call: { tool: "plan_journey", args: { ...journeyArgs, ...when.window } } };
      }
      case "wheelchair":
        return { id, kind, lang, now, prompt: fill(pick(rnd, WHEELCHAIR[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, wheelchair: true } } };
      case "whole_day":
        return { id, kind, lang, now, prompt: fill(pick(rnd, compact ? COMPACT.whole_day[lang] : WHOLE_DAY[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${dayIso}T04:00`, until: `${dayIso}T23:59` } } };
      case "last_evening": {
        const tomorrow = addDays(today.iso, 1);
        return { id, kind, lang, now, prompt: fill(LAST_EVENING[lang], values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${tomorrow}T18:00`, until: `${tomorrow}T23:59` } } };
      }
      case "period": {
        // today while the part of the day is not over (local time), else tomorrow: from its start to its end, the
        // itineraries of what is left of it among them
        const period = pick(rnd, Object.keys(PERIODS) as (keyof typeof PERIODS)[]);
        const [from, until] = PERIODS[period];
        // the evening asked late too (21:00-22:59 in Paris in winter): still tonight
        if (period === "evening" && rnd() < 0.3) now.setUTCHours(20 + Math.floor(rnd() * 2), Math.floor(rnd() * 60));
        const localHour = Number(now.toLocaleTimeString("sv", { timeZone: journey.tz }).slice(0, 2));
        const todayToo = localHour < Number(until.slice(0, 2)) && rnd() < 0.5;
        const day = todayToo ? today.iso : addDays(today.iso, 1);
        const prompt = fill(pick(rnd, COMPACT_PERIOD[lang]), { ...values, period: PERIOD_WORDS[period][lang][todayToo ? 0 : 1] });
        return { id, kind, lang, now, prompt, call: { tool: "plan_journey", args: { ...journeyArgs, time: `${day}T${pad(from)}:00`, until: `${day}T${until}` } } };
      }
      case "departures": {
        const station = pick(rnd, STATIONS);
        // a third of them the stop named alone, a third of those in lower case, given so in the arguments
        const bare = rnd() < 0.35;
        const stop = bare && rnd() < 0.35 ? station.toLowerCase() : station;
        const prompt = fill(pick(rnd, bare ? BARE_STOP : DEPARTURES[lang]), { stop });
        return { id, kind, lang, now: start, bare, prompt, call: { tool: "departures", args: { stop, language: lang } } };
      }
      case "departures_mode": {
        const mode = pick(rnd, ["SUBWAY", "TRAM", "BUS"] as const);
        const stop = pick(rnd, MODE_STOPS[mode]);
        const prompt = fill(DEPARTURES_MODE[lang][mode], { stop });
        return { id, kind, lang, now: start, prompt, call: { tool: "departures", args: { stop, modes: [mode], language: lang } } };
      }
      case "ambiguous_city":
      case "ambiguous_ask": {
        // a third of the questions a city named alone ("Lyon", "lyon"): which station, the user asked
        const alone = kind === "ambiguous_ask" && rnd() < 0.33;
        const city = pick(rnd, ALONE_CITIES);
        const stop = alone ? (rnd() < 0.35 ? city.toLowerCase() : city) : pick(rnd, AMBIGUOUS);
        const prompt = alone ? pick(rnd, ["{stop}", "{stop} ?"]).replace("{stop}", stop) : kind === "ambiguous_ask" ? fill(pick(rnd, DEPARTURES[lang]), { stop }) : "";
        return { id, kind, lang, now: start, bare: alone, prompt, call: { tool: "departures", args: { stop, language: lang } }, ambiguous: { name: stop } };
      }
    }
    if (kind === "ambiguous_reply") {
      // two stops of several cities, the city not told: the model asks which one, the user tells its city
      const names = pick(rnd, JOURNEY_NAMES);
      const from = pick(rnd, names);
      const to = pick(rnd, names.filter((name) => name !== from));
      const reply = pick(rnd, AMBIGUITY_REPLY[lang]);
      return {
        id, kind, lang, now: start, prompt: fill(pick(rnd, JOURNEY[lang]), { from, to }), call: { tool: "plan_journey", args: { from, to, language: lang } },
        ambiguous: { name: from }, replyOf: (values) => fill(reply, values),
      };
    }
    if (kind === "ambiguous_journey") {
      // the destination searched near the origin: the one of its city once the origin is the right one
      const names = pick(rnd, JOURNEY_NAMES);
      const from = pick(rnd, names);
      const to = pick(rnd, names.filter((name) => name !== from));
      const template = pick(rnd, AMBIGUOUS_JOURNEY[lang]);
      return {
        id, kind, lang, now: start, prompt: "", call: { tool: "plan_journey", args: { from, to, language: lang } }, ambiguous: { name: from },
        promptOf: (values) => fill(template, { from, to, city: values.city }),
      };
    }
    const area = pick(rnd, CITIES);
    const spot = pick(rnd, area.spots);
    // the place as an argument: the spot and its city (the spot alone is ambiguous)
    const place = `${bare(spot)}, ${area.city}`;
    const at = { spot: lang === "fr" ? spot : bare(spot), bare: bare(spot), city: area.city };
    switch (kind) {
      case "explore_area":
        return { id, kind, lang, now: start, prompt: fill(pick(rnd, EXPLORE_AREA[lang]), at), call: { tool: "explore_area", args: { place, language: lang } } };
      case "explore_modes": {
        const mode = pick(rnd, area.modes);
        const km = pick(rnd, [1, 2, 3, 5]);
        const radius = rnd() < 0.6;
        const prompt = fill(EXPLORE_MODES[lang][radius ? 0 : 1], { ...at, mode: MODE_NAMES[lang][mode][1], km: String(km) });
        return { id, kind, lang, now: start, prompt, call: { tool: "explore_area", args: { place, ...(radius ? { radiusKm: km } : {}), modes: [mode], language: lang } } };
      }
      case "route_details": {
        const mode = pick(rnd, area.modes.filter((m) => m !== "BUS"));
        const template = pick(rnd, ROUTE_DETAILS[lang]);
        return {
          id, kind, lang, now: start, prompt: "",
          call: { tool: "explore_area", args: { place: area.city, radiusKm: 5, modes: [mode], language: lang } },
          promptOf: (values) => fill(template, { city: area.city, mode: MODE_NAMES[lang][mode][0], line: values.line }),
        };
      }
      case "reachability": {
        const min = pick(rnd, [10, 15, 20, 30, 45, 60]);
        const prompt = fill(pick(rnd, REACHABILITY[lang]), { ...at, min: String(min) });
        return { id, kind, lang, now: start, prompt, call: { tool: "reachability", args: { place, maxTravelTimeMinutes: min, language: lang } } };
      }
      case "trip_details": {
        const stop = pick(rnd, STATIONS);
        const template = pick(rnd, TRIP_DETAILS[lang]);
        return {
          id, kind, lang, now: start, prompt: "", call: { tool: "departures", args: { stop, language: lang } },
          promptOf: (values) => fill(template, { stop, dest: values.dest, train: values.train || TRAIN_WORD[lang] }),
        };
      }
      case "rentals":
        return { id, kind, lang, now: start, prompt: fill(pick(rnd, RENTALS[lang]), at), call: { tool: "rentals", args: { place, language: lang } } };
      case "search_places": {
        const station = rnd() < 0.7;
        const text = station ? pick(rnd, STATIONS) : area.city;
        const prompt = fill(pick(rnd, SEARCH_PLACES[lang][station ? 0 : 1]), { stop: text, city: text });
        return { id, kind, lang, now: start, prompt, call: { tool: "search_places", args: { text, language: lang } } };
      }
      case "data_sources":
        return { id, kind, lang, now: start, prompt: fill(pick(rnd, DATA_SOURCES[lang]), at), call: { tool: "data_sources", args: { place: area.city } } };
      case "server_info":
        return { id, kind, lang, now: start, prompt: pick(rnd, SERVER_INFO[lang]), call: { tool: "server_info", args: {} } };
    }
    throw new Error(`no case of ${kind}`);
  }
}
