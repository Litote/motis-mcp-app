/**
 * Scenarios of the evaluation: user messages and what the agent should do. The examples of docs/MCP-SERVER.md (one per
 * tool rendered by a view) come first, then the behaviors the server supports (local times, options, ambiguous names).
 * The checks bear on the tool calls rather than on the answer, which depends on the timetable of the day.
 */
import { argLocalDateTime, mentionsAlerts, text, tomorrow, type Scenario } from "./checks";

const TZ = "Europe/Paris";

/** Arguments of a stop or place given by name or id. */
const mentions = (field: string[], ...words: string[]) => (args: Record<string, unknown>) =>
  field.some((f) => words.every((w) => text(args[f]).includes(w)));

export const SCENARIOS: Scenario[] = [
  // examples of the documentation, one per tool rendered by a view
  {
    id: "departures",
    prompt: "Prochains départs à Lyon Part-Dieu",
    expect: {
      tools: ["get_departures"],
      args: [
        { tool: "get_departures", label: "Part-Dieu", check: (a) => a.stopId !== undefined || mentions(["stop"], "part")(a) },
        // the board of the station has tabs for its trains, metros and buses: no filter unless asked
        { tool: "get_departures", label: "whole board", check: (a) => a.modes === undefined && a.lines === undefined },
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
    expect: {
      tools: ["get_route"],
      args: [{ tool: "get_route", label: "T1 in Lyon", check: (a) => a.routeIdx !== undefined || (mentions(["line"], "t1")(a) && mentions(["place"], "lyon")(a)) }],
    },
  },
  {
    id: "reachability",
    prompt: "Où peut-on aller en 30 minutes en transports depuis Lyon Part-Dieu ?",
    expect: {
      tools: ["get_reachable_area"],
      args: [
        { tool: "get_reachable_area", label: "30 min", check: (a) => a.maxTravelTimeMinutes === 30 || a.maxTravelTimeMinutes === undefined },
        { tool: "get_reachable_area", label: "from Part-Dieu", check: mentions(["place"], "part") },
      ],
    },
  },
  {
    id: "trip_details",
    prompt: "Quels arrêts dessert le prochain TGV de Lyon Part-Dieu vers Paris ?",
    expect: { tools: ["get_departures", "get_trip"] },
  },
  {
    id: "rentals",
    prompt: "Vélos en libre-service près de Châtelet, à Paris",
    expect: {
      tools: ["find_rentals"],
      args: [{ tool: "find_rentals", label: "around Châtelet", check: (a) => mentions(["place"], "ch")(a) || a.minLat !== undefined }],
    },
  },
  // tools without a view
  {
    id: "search_places",
    prompt: "Quel est l'identifiant de l'arrêt Lyon Part-Dieu dans MOTIS ?",
    expect: { tools: ["search_places"] },
  },
  {
    id: "data_sources",
    prompt: "D'où viennent les horaires des transports à Lyon, et qui les exploite ?",
    expect: {
      tools: ["list_data_sources"],
      args: [{ tool: "list_data_sources", label: "Lyon", check: (a) => mentions(["place"], "lyon")(a) || a.minLat !== undefined }],
    },
  },
  {
    id: "server_info",
    prompt: "Quelle version de MOTIS utilise le serveur, et a-t-il du temps réel ?",
    expect: { tools: ["get_server_info"], answer: [{ label: "version", check: (a) => /\d+\.\d+/.test(a) }] },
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
      tools: ["get_departures"],
      allowToolErrors: true,
      answer: [{ label: "asks which one or names the city", check: (a) => a.includes("?") || /paris|bordeaux|marseille/i.test(a) }],
    },
  },
  {
    // the RER A and the lines of Île-de-France often have alerts: told when the tools give some
    id: "alerts",
    prompt: "Comment aller de Paris Gare de Lyon à La Défense ?",
    expect: {
      tools: ["plan_journey"],
      run: [{ label: "tells the alerts given by the tools", check: mentionsAlerts }],
    },
  },
  {
    // a big station with metros and buses: its whole board, not the metros (seen with ChatGPT)
    id: "station board",
    prompt: "What are the next departures from Paris Gare de Lyon?",
    expect: {
      tools: ["get_departures"],
      args: [{ tool: "get_departures", label: "whole board", check: (a) => a.modes === undefined && a.lines === undefined }],
    },
  },
  {
    id: "station line",
    prompt: "Prochains métros de la ligne 14 à Gare de Lyon, à Paris",
    expect: {
      tools: ["get_departures"],
      run: [
        {
          label: "asks for the line 14 or the metros",
          check: (r) => r.calls.some((c) => c.tool === "get_departures" && (text(c.args.lines).includes("14") || text(c.args.modes).includes("subway"))),
        },
      ],
    },
  },
  {
    id: "english",
    prompt: "Next departures at Bruxelles-Midi",
    expect: {
      tools: ["get_departures"],
      // answer in the language of the user, not of the place names
      answer: [{ label: "in English", check: (a) => /\b(the|next|departures?|train)\b/i.test(a) && !/\bprochains?\b/i.test(a) }],
    },
  },
];
