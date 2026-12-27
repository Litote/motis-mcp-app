/**
 * Place field of the page of a view: a text input suggesting the places matching the typed text (search_places), each with
 * the icon of its type (city or place, stop, address), a stop in the color of its main mode, and its type in a tooltip.
 * A list of its own (ARIA combobox) rather than a datalist, whose options are text only and drawn by each browser its way.
 */
import { useEffect, useLayoutEffect, useState } from "react";
import { language, t, type MessageKey } from "../i18n";
import { callTool, type McpServer } from "../mcp";

/** Types of the places found by search_places. */
export type PlaceType = "STOP" | "ADDRESS" | "PLACE";

/** A match of search_places, as the suggestions use it. */
export interface PlaceMatch {
  name: string;
  area?: string;
  lat?: number;
  lon?: number;
  type?: PlaceType;
  modes?: string[];
}

/**
 * A suggestion of a place field: [value], the text put in the field, [label], the area of the place, [place], the place
 * given to the tool, and the [type] and [modes] of the place, shown by its icon.
 */
export interface Suggestion {
  value: string;
  label?: string;
  place?: string;
  type?: PlaceType;
  modes?: string[];
}

/**
 * Suggestions of the [matches] of search_places: a place is suggested by its name, or by its name and its area when other
 * places have the same name (Versailles, Île-de-France and Versailles, Kentucky), the geocoder then telling them apart.
 */
export function suggestions(matches: PlaceMatch[]): Suggestion[] {
  const count = new Map<string, number>();
  matches.forEach((match) => count.set(match.name, (count.get(match.name) ?? 0) + 1));
  const found = new Map<string, Suggestion>();
  for (const { name, area, lat, lon, type, modes } of matches) {
    const value = (count.get(name) ?? 0) > 1 && area && area !== name ? `${name}, ${area}` : name;
    if (!found.has(value)) {
      found.set(value, {
        value,
        label: area && area !== name && value === name ? area : undefined,
        place: placeAt(name, lat, lon),
        type,
        modes: modes?.length ? modes : undefined,
      });
    }
  }
  return [...found.values()];
}

/**
 * The place [name] at its position (`Lyon@45.76,4.83`), found again by the server near it: its text with its area, searched
 * again, is not always found (`Lyon, Auvergne-Rhône-Alpes`, Lyon taken by the geocoder as the area, the region as the name).
 */
export function placeAt(name: string, lat: number | undefined, lon: number | undefined): string | undefined {
  return lat === undefined || lon === undefined ? undefined : `${name}@${Number(lat.toFixed(5))},${Number(lon.toFixed(5))}`;
}

/** Letters of a word each (kanji, kana, hangul): 東京 or 서울 is a whole name. */
const WORD_LETTERS = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u;

/** True when [text] is long enough to be searched: from 3 letters, from 2 in the scripts of [WORD_LETTERS]. */
const searchable = (text: string): boolean => text.length >= (WORD_LETTERS.test(text) ? 2 : 3);

/** Suggestions already searched, by text: each search is a tool call, counted by the rate limit of the server. */
const suggestionCache = new Map<string, Suggestion[]>();

/**
 * Places matching [text] (search_places), for the suggestions of a place field: only for a text typed in it, not for the
 * value of the URL (each search is a call to the server, counted by its rate limit, as the call of the view).
 */
function usePlaceSuggestions(mcp: McpServer | null, text: string | null, types: readonly string[] | undefined, near: string | undefined): Suggestion[] {
  const [found, setFound] = useState<Suggestion[]>([]);
  const typesKey = types?.join(",") ?? "";
  useEffect(() => {
    const key = `${language()}:${typesKey}:${near ?? ""}:${text?.trim().toLowerCase()}`;
    if (!mcp || text === null || !searchable(text.trim())) {
      setFound([]);
      return;
    }
    const cached = suggestionCache.get(key);
    if (cached) {
      setFound(cached);
      return;
    }
    let active = true;
    const timer = setTimeout(() => {
      void callTool(mcp, "search_places", { text, limit: 6, language: language(), ...(typesKey && { types: typesKey.split(",") }), ...(near && { near }) }).then((result) => {
        if (result.isError) return;
        const matches = (result.structuredContent as { matches?: PlaceMatch[] } | undefined)?.matches ?? [];
        const places = suggestions(matches);
        suggestionCache.set(key, places);
        if (active) setFound(places);
      });
    }, 500);
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [mcp, text, typesKey, near]);
  return found;
}

/** Colors of the modes, as in the views (MODE_COLORS of ui/src/shared/format.ts), which are built apart. */
const MODE_COLORS: Record<string, string> = {
  TRAM: "#e8590c",
  SUBWAY: "#1c7ed6",
  METRO: "#1c7ed6",
  BUS: "#7048e8",
  COACH: "#5f3dc4",
  FERRY: "#0c8599",
  AIRPLANE: "#343a40",
  HIGHSPEED_RAIL: "#c92a2a",
  LONG_DISTANCE: "#c92a2a",
  NIGHT_RAIL: "#364fc7",
};

/** Color of a stop: that of its main mode, the first one given by the server. */
export const stopColor = (modes: string[] | undefined): string => (modes?.[0] && MODE_COLORS[modes[0]]) || "#2b8a3e";

/** Name of [mode] in the language of the page, else the mode itself (Cable car for CABLE_CAR). */
function modeName(mode: string): string {
  const key = `mode.${mode}` as MessageKey;
  const name = t(key);
  return name === key ? mode.charAt(0) + mode.slice(1).toLowerCase().replaceAll("_", " ") : name;
}

/** Type of a suggestion in the language of the page, with the modes of a stop: "Stop · Subway, Tram, Bus". */
export function typeName(suggestion: Suggestion): string | undefined {
  if (!suggestion.type) return undefined;
  const type = t(`viewer.placeType.${suggestion.type}`);
  const modes = [...new Set(suggestion.modes?.map(modeName))];
  return modes.length > 0 ? `${type} · ${modes.join(", ")}` : type;
}

/** Icon of the type of a suggestion, its type in its tooltip and for the screen readers. */
function PlaceIcon({ suggestion }: Readonly<{ suggestion: Suggestion }>) {
  const name = typeName(suggestion);
  if (!name) return <span className="place-icon" aria-hidden="true" />;
  return (
    <span className="place-icon" role="img" aria-label={name} title={name}>
      <svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
        {suggestion.type === "STOP" && (
          <>
            <rect x="7.25" y="9" width="1.5" height="6.5" rx="0.5" fill="currentColor" />
            <rect x="2.5" y="0.5" width="11" height="9" rx="2" fill={stopColor(suggestion.modes)} />
            <rect x="5" y="4" width="6" height="2" rx="1" fill="#fff" />
          </>
        )}
        {suggestion.type === "ADDRESS" && (
          <path d="M8 15s5-4.8 5-8.5a5 5 0 0 0-10 0C3 10.2 8 15 8 15Zm0-6.5a2 2 0 1 0 0-4 2 2 0 0 0 0 4Z" fill="currentColor" fillRule="evenodd" />
        )}
        {suggestion.type === "PLACE" && (
          <path d="M1 15V7l4-2v-3h5v5l5 2v6h-1.5v-5L10 8.5V15H8.5V3.5h-2V15H5V6.7L2.5 8V15Z" fill="currentColor" />
        )}
      </svg>
    </span>
  );
}

/**
 * Text input of a place, suggesting the places matching the typed text: chosen by a click, or by the arrows and Enter;
 * Escape closes the suggestions.
 */
export function PlaceInput({
  id,
  name,
  required,
  value,
  onChange,
  mcp,
  types,
  near,
}: Readonly<{
  id: string;
  name: string;
  required: boolean;
  value: string;
  /** The text of the field changed: typed, or a suggestion chosen, then with its [place] (see [Suggestion]). */
  onChange(value: string, place?: string): void;
  mcp: McpServer | null;
  /** Types of the suggested places (search_places), all of them by default. */
  types?: readonly string[];
  /** Position (`lat,lon`) the places are suggested near: the origin chosen of a journey, for its destination. */
  near?: string;
}>) {
  const [typed, setTyped] = useState<string | null>(null);
  const found = usePlaceSuggestions(mcp, typed, types, near);
  const [open, setOpen] = useState(false);
  const [active, setActive] = useState(-1);
  // before the new suggestions are shown: a key pressed right after would be lost with an effect run later
  useLayoutEffect(() => setActive(-1), [found]);
  const listId = `${id}-list`;
  const shown = open && found.length > 0;
  const choose = (suggestion: Suggestion) => {
    onChange(suggestion.value, suggestion.place);
    // the chosen place is not searched again
    setTyped(null);
    setOpen(false);
  };
  return (
    <div className="place-input">
      <input
        id={id}
        name={name}
        type="text"
        required={required}
        value={value}
        autoComplete="off"
        role="combobox"
        aria-autocomplete="list"
        aria-expanded={shown}
        aria-controls={listId}
        aria-activedescendant={shown && active >= 0 ? `${id}-option-${active}` : undefined}
        onChange={(event) => {
          setTyped(event.target.value);
          setOpen(true);
          onChange(event.target.value);
        }}
        onBlur={() => setOpen(false)}
        onKeyDown={(event) => {
          if (event.key === "ArrowDown" || event.key === "ArrowUp") {
            if (found.length === 0) return;
            event.preventDefault();
            setOpen(true);
            const step = event.key === "ArrowDown" ? 1 : -1;
            setActive((current) => (current < 0 && step < 0 ? found.length - 1 : (current + step + found.length) % found.length));
          } else if (event.key === "Enter" && shown && active >= 0) {
            // the place chosen, not the form submitted
            event.preventDefault();
            choose(found[active]);
          } else if (event.key === "Enter") {
            // the form submitted with the text typed: the suggestions, even those still searched, would hide its result
            setTyped(null);
            setOpen(false);
          } else if (event.key === "Escape" && shown) {
            event.preventDefault();
            setOpen(false);
          }
        }}
      />
      <ul id={listId} role="listbox" className="place-suggestions" hidden={!shown}>
        {found.map((suggestion, index) => (
          <li
            key={suggestion.value}
            id={`${id}-option-${index}`}
            role="option"
            aria-selected={index === active}
            aria-label={[suggestion.value, suggestion.label, typeName(suggestion)].filter(Boolean).join(", ")}
            // before the blur of the input, which closes the list
            onMouseDown={(event) => {
              event.preventDefault();
              choose(suggestion);
            }}
            onMouseEnter={() => setActive(index)}
          >
            <PlaceIcon suggestion={suggestion} />
            <span className="place-name">{suggestion.value}</span>
            {suggestion.label && <span className="place-area">{suggestion.label}</span>}
          </li>
        ))}
      </ul>
    </div>
  );
}
