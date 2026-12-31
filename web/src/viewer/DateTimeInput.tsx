/**
 * Field of a date and time, in two inputs: a `datetime-local` input without its time is not valid, and the picker of most
 * browsers only gives the day. The day alone is taken at the current time, the time alone today.
 */
import { useState } from "react";
import { language } from "../i18n";
import { localDateTime } from "./views";

/** What is typed for [value]: a part emptied stays so until the field is left. */
interface Draft {
  value: string;
  date: string;
  time: string;
}

/** [value]: `yyyy-MM-ddTHH:mm`, or empty; [tz]: the time zone of the place, once known, in which "now" is told. */
export function DateTimeInput({
  id,
  name,
  label,
  required,
  value,
  onChange,
  tz,
}: Readonly<{ id: string; name: string; label: string; required: boolean; value: string; onChange(value: string): void; tz?: string }>) {
  const [draft, setDraft] = useState<Draft | null>(null);
  const [date = "", time = ""] = value.split("T");
  // a draft of another value: changed since by the page (Back, the view)
  const shown = draft?.value === value ? draft : { date, time };

  const change = (part: Partial<Pick<Draft, "date" | "time">>) => {
    const next = { date: shown.date, time: shown.time, ...part };
    const [today, now] = localDateTime(new Date().toISOString(), tz).split("T");
    if (part.date && !next.time) next.time = now;
    if (part.time && !next.date) next.date = today;
    const nextValue = next.date ? `${next.date}T${next.time || now}` : "";
    setDraft({ value: nextValue, ...next });
    onChange(nextValue);
  };

  return (
    <div
      className="viewer-field"
      onBlur={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget)) setDraft(null);
      }}
    >
      <label htmlFor={id}>{label}</label>
      <div className="viewer-datetime">
        <input id={id} name={`${name}-date`} type="date" required={required} value={shown.date} onChange={(event) => change({ date: event.target.value })} />
        <input
          name={`${name}-time`}
          type="time"
          aria-label={new Intl.DisplayNames(language(), { type: "dateTimeField" }).of("hour")}
          value={shown.time}
          onChange={(event) => change({ time: event.target.value })}
        />
      </div>
    </div>
  );
}
