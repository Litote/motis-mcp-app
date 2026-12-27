import { t } from "./i18n";
import { chooseTheme, nextTheme, useThemeChoice } from "./theme";

const ICONS = { system: "◐", light: "☀︎", dark: "☾" } as const;

/** Button switching the theme of the chat and of its views: system, light, dark. */
export function ThemeButton() {
  const choice = useThemeChoice();
  const current = choice ?? "system";
  const label = t("theme.title", { theme: t(`theme.${current}`) });
  return (
    <button
      type="button"
      className="theme-button"
      onClick={() => chooseTheme(nextTheme(choice))}
      aria-label={label}
      title={label}
    >
      {ICONS[current]}
    </button>
  );
}
