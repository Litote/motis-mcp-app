// Examples of the views of the home page, in a country of each language (a place of its own, a journey, a map...): each
// checked to give a result with the data of Transitous when written. A view without example in a language has no data
// near its places (shared mobility, mostly).

/** An example of a view: its label and the arguments of its tool (the query of its page /v). */
export interface HomeExample {
  label: string;
  args: Record<string, unknown>;
}

export type HomeView = "departures" | "journey" | "area" | "reach" | "rentals";

const stop = (name: string): HomeExample => ({ label: name, args: { stop: name } });
const journey = (from: string, to: string): HomeExample => ({ label: `${from} → ${to}`, args: { from, to } });
const place = (name: string): HomeExample => ({ label: name, args: { place: name } });
/** The places reachable in 30 minutes. */
const reach = (name: string): HomeExample => ({ label: `${name}, 30 min`, args: { place: name, maxTravelTimeMinutes: 30 } });

const EXAMPLES: Record<string, Partial<Record<HomeView, HomeExample>>> = {
  en: {
    departures: stop("London Kings Cross"),
    journey: journey("London Kings Cross", "Edinburgh"),
    area: place("Greenwich, London"),
    reach: reach("London Waterloo"),
    rentals: place("Vancouver"),
  },
  fr: {
    departures: stop("Lyon Part-Dieu"),
    journey: journey("Paris Gare de Lyon", "Avignon TGV"),
    area: place("Place Bellecour, Lyon"),
    reach: reach("Lyon Part-Dieu"),
    rentals: place("Châtelet, Paris"),
  },
  de: {
    departures: stop("Berlin Hbf"),
    journey: journey("Berlin Hbf", "München Hbf"),
    area: place("Alexanderplatz, Berlin"),
    reach: reach("Berlin Hbf"),
    rentals: place("Alexanderplatz, Berlin"),
  },
  es: {
    departures: stop("Madrid-Puerta de Atocha"),
    journey: journey("Madrid-Puerta de Atocha", "Barcelona Sants"),
    area: place("Puerta del Sol, Madrid"),
    reach: reach("Madrid-Puerta de Atocha"),
    rentals: place("Zócalo, Ciudad de México"),
  },
  it: {
    departures: stop("Milano Centrale"),
    journey: journey("Roma Termini", "Napoli Centrale"),
    area: place("Piazza del Duomo, Milano"),
    reach: reach("Milano Centrale"),
    rentals: place("Lugano"),
  },
  nl: {
    departures: stop("Amsterdam Centraal"),
    journey: journey("Amsterdam Centraal", "Utrecht Centraal"),
    area: place("Dam, Amsterdam"),
    reach: reach("Amsterdam Centraal"),
    rentals: place("Brussel-Centraal"),
  },
  "pt-PT": {
    departures: stop("Lisboa Oriente"),
    journey: journey("Lisboa Santa Apolónia", "Porto Campanhã"),
    area: place("Rossio, Lisboa"),
    reach: reach("Lisboa Oriente"),
  },
  pt: {
    departures: stop("Central do Brasil, Rio de Janeiro"),
    journey: journey("Central do Brasil, Rio de Janeiro", "Praça XV, Rio de Janeiro"),
    area: place("Cinelândia, Rio de Janeiro"),
    reach: reach("Central do Brasil, Rio de Janeiro"),
  },
  pl: {
    departures: stop("Warszawa Centralna"),
    journey: journey("Warszawa Centralna", "Kraków Główny"),
    area: place("Plac Zamkowy, Warszawa"),
    reach: reach("Warszawa Centralna"),
    rentals: place("Wrocław Główny"),
  },
  cs: {
    departures: stop("Praha hl.n."),
    journey: journey("Praha hl.n.", "Brno hl.n."),
    area: place("Václavské náměstí, Praha"),
    reach: reach("Praha hl.n."),
  },
  da: {
    departures: stop("København H"),
    journey: journey("København H", "Aarhus H"),
    area: place("Rådhuspladsen, København"),
    reach: reach("København H"),
  },
  nb: {
    departures: stop("Oslo S"),
    journey: journey("Oslo S", "Bergen stasjon"),
    area: place("Karl Johans gate, Oslo"),
    reach: reach("Oslo S"),
    rentals: place("Bergen stasjon"),
  },
  sv: {
    departures: stop("Stockholm Centralstation"),
    journey: journey("Stockholm Centralstation", "Göteborg Centralstation"),
    area: place("Sergels torg, Stockholm"),
    reach: reach("Stockholm Centralstation"),
  },
  fi: {
    departures: stop("Helsingin päärautatieasema"),
    journey: journey("Helsingin päärautatieasema", "Tampereen rautatieasema"),
    area: place("Senaatintori, Helsinki"),
    reach: reach("Helsingin päärautatieasema"),
    rentals: place("Senaatintori, Helsinki"),
  },
  hu: {
    departures: stop("Budapest-Keleti"),
    journey: journey("Budapest-Keleti", "Debrecen"),
    area: place("Deák Ferenc tér, Budapest"),
    reach: reach("Budapest-Keleti"),
    rentals: place("Deák Ferenc tér, Budapest"),
  },
  ro: {
    departures: stop("București Nord"),
    journey: journey("București Nord", "Brașov"),
    area: place("Piața Unirii, București"),
    reach: reach("București Nord"),
  },
  el: {
    departures: stop("Σύνταγμα, Αθήνα"),
    journey: journey("Αθήνα", "Θεσσαλονίκη"),
    area: place("Σύνταγμα, Αθήνα"),
    reach: reach("Σύνταγμα, Αθήνα"),
  },
  tr: {
    departures: stop("Taksim, İstanbul"),
    journey: journey("Taksim, İstanbul", "Kadıköy, İstanbul"),
    area: place("Kızılay, Ankara"),
    reach: reach("Kızılay, Ankara"),
  },
  ru: {
    departures: stop("Курский вокзал, Москва"),
    journey: journey("Курский вокзал, Москва", "Красная площадь, Москва"),
    area: place("Красная площадь, Москва"),
    reach: reach("Курский вокзал, Москва"),
  },
  uk: {
    departures: stop("Київ-Пасажирський"),
    journey: journey("Київ", "Львів"),
    area: place("Майдан Незалежності, Київ"),
    reach: reach("Київ-Пасажирський"),
  },
  ar: {
    departures: stop("Casablanca Voyageurs"),
    journey: journey("Casablanca", "Rabat"),
  },
  ja: {
    departures: stop("新宿駅"),
    journey: journey("新宿駅", "新大阪駅"),
    area: place("渋谷駅"),
    reach: reach("新宿駅"),
  },
  ko: {
    departures: stop("서울역"),
    journey: journey("서울역", "부산역"),
    area: place("명동, 서울"),
    reach: reach("서울역"),
  },
  "zh-Hans": {
    departures: stop("北京西站"),
    journey: journey("北京西站", "北京南站"),
    area: place("Marina Bay, Singapore"),
    reach: reach("Raffles Place, Singapore"),
  },
  "zh-Hant": {
    departures: stop("台北車站"),
    journey: journey("台北車站", "高雄車站"),
    area: place("台北101/世貿"),
    reach: reach("台北車站"),
  },
};

/** The examples of the views in [language] (those in English for a language without its own). */
export const homeExamples = (language: string): Partial<Record<HomeView, HomeExample>> => EXAMPLES[language] ?? EXAMPLES.en;

/** The languages with examples, for the tests. */
export const exampleLanguages = () => Object.keys(EXAMPLES);
