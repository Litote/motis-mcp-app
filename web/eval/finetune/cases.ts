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
    | "departures"
    | "departures_mode"
    | "ambiguous_city"
    | "ambiguous_ask";
  lang: Lang;
  prompt: string;
  /** Current date and time given to the model (system prompt). */
  now: Date;
  call: ExpectedCall;
  /**
   * An ambiguous place: [city] given in the question (the candidate of that area retried), or none (the user asked).
   * The prompt of `ambiguous_city` is written once the candidates are known (see [ambiguousCityPrompt]).
   */
  ambiguous?: { name: string; city?: string };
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
];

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

const DEPARTURES: Record<Lang, string[]> = {
  fr: ["Prochains départs à {stop}", "Quels trains partent bientôt de {stop} ?"],
  en: ["Next departures from {stop}", "What leaves {stop} soon?"],
  de: ["Nächste Abfahrten ab {stop}"],
  es: ["Próximas salidas en {stop}"],
  it: ["Prossime partenze da {stop}"],
  nl: ["Volgende vertrekken vanaf {stop}"],
  pt: ["Próximas partidas em {stop}"],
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

export function ambiguousCityPrompt(lang: Lang, stop: string, city: string): string {
  return AMBIGUOUS_CITY[lang].replace("{stop}", stop).replace("{city}", city);
}

const fill = (template: string, values: Record<string, string>) =>
  template.replace(/\{(\w+)\}/g, (_, key: string) => values[key] ?? `{${key}}`);

/** `YYYY-MM-DD` of [date] in [tz], and its day of the week. */
function localDay(date: Date, tz: string): { iso: string; weekday: number } {
  const iso = date.toLocaleDateString("sv", { timeZone: tz });
  return { iso, weekday: new Date(`${iso}T12:00:00Z`).getUTCDay() };
}

const addDays = (iso: string, days: number) => {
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
    ["arrive_by", 0.12],
    ["depart_at", 0.14],
    ["journey", 0.12],
    ["wheelchair", 0.06],
    ["whole_day", 0.1],
    ["last_evening", 0.06],
    ["departures", 0.12],
    ["departures_mode", 0.08],
    ["ambiguous_city", 0.12],
    ["ambiguous_ask", 0.08],
  ];
  const kindOf = () => {
    let r = rnd();
    for (const [kind, weight] of kinds) if ((r -= weight) < 0) return kind;
    return kinds[0][0];
  };
  return Array.from({ length: count }, (_, i) => {
    const kind = kindOf();
    const lang = pick(rnd, LANGS);
    // the current date: from now to 2 days later, between 06:00 and 20:00 UTC
    const now = new Date(start.getTime() + Math.floor(rnd() * 3) * 86_400_000);
    now.setUTCHours(6 + Math.floor(rnd() * 14), Math.floor(rnd() * 60), 0, 0);
    const journey = pick(rnd, JOURNEYS);
    const today = localDay(now, journey.tz);
    // tomorrow, or a day of the week 2 to 6 days later
    const inDays = rnd() < 0.6 ? 1 : 2 + Math.floor(rnd() * 5);
    const dayIso = addDays(today.iso, inDays);
    const dayText = inDays === 1 ? TOMORROW[lang] : onWeekday(lang, (today.weekday + inDays) % 7);
    const hour = 7 + Math.floor(rnd() * 14);
    const values = { from: journey.from, to: journey.to, day: dayText, hour: hourText(lang, hour) };
    const id = `${String(i).padStart(4, "0")}-${kind}-${lang}`;
    const journeyArgs = { from: journey.from, to: journey.to, language: lang };
    switch (kind) {
      case "arrive_by":
        return { id, kind, lang, now, prompt: fill(pick(rnd, ARRIVE_BY[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${dayIso}T${pad(hour)}:00`, arriveBy: true } } };
      case "depart_at":
        return { id, kind, lang, now, prompt: fill(pick(rnd, DEPART_AT[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${dayIso}T${pad(hour)}:00` } } };
      case "journey":
        return { id, kind, lang, now, prompt: fill(pick(rnd, JOURNEY[lang]), values), call: { tool: "plan_journey", args: journeyArgs } };
      case "wheelchair":
        return { id, kind, lang, now, prompt: fill(pick(rnd, WHEELCHAIR[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, wheelchair: true } } };
      case "whole_day":
        return { id, kind, lang, now, prompt: fill(pick(rnd, WHOLE_DAY[lang]), values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${dayIso}T04:00`, until: `${dayIso}T23:59` } } };
      case "last_evening": {
        const tomorrow = addDays(today.iso, 1);
        return { id, kind, lang, now, prompt: fill(LAST_EVENING[lang], values), call: { tool: "plan_journey", args: { ...journeyArgs, time: `${tomorrow}T18:00`, until: `${tomorrow}T23:59` } } };
      }
      case "departures": {
        const stop = pick(rnd, STATIONS);
        return { id, kind, lang, now: start, prompt: fill(pick(rnd, DEPARTURES[lang]), { stop }), call: { tool: "departures", args: { stop, language: lang } } };
      }
      case "departures_mode": {
        const mode = pick(rnd, ["SUBWAY", "TRAM", "BUS"] as const);
        const stop = pick(rnd, MODE_STOPS[mode]);
        const prompt = fill(DEPARTURES_MODE[lang][mode], { stop });
        return { id, kind, lang, now: start, prompt, call: { tool: "departures", args: { stop, modes: [mode], language: lang } } };
      }
      case "ambiguous_city":
      case "ambiguous_ask": {
        const stop = pick(rnd, AMBIGUOUS);
        const prompt = kind === "ambiguous_ask" ? fill(pick(rnd, DEPARTURES[lang]), { stop }) : "";
        return { id, kind, lang, now: start, prompt, call: { tool: "departures", args: { stop, language: lang } }, ambiguous: { name: stop } };
      }
    }
  });
}
