// Lifted to a root-level context (2026-11-19) so the theme class is applied on every
// route, not just whichever page happens to mount the old per-component hook — a direct
// load/refresh of /dba previously rendered dark because nothing on that page ever ran
// the effect that adds the "light" class to <html>. In-memory only, no localStorage/
// sessionStorage (CLAUDE.md §5) — resets to light on a full page reload, same rule the
// /dba operator token already follows.
import { createContext, createElement, useContext, useEffect, useState, type ReactNode } from "react";

type Theme = "dark" | "light";
type ThemeContextValue = { theme: Theme; toggle: () => void };

const ThemeContext = createContext<ThemeContextValue | null>(null);

export function ThemeProvider({ children }: { children: ReactNode }) {
  const [theme, setTheme] = useState<Theme>("light");

  useEffect(() => {
    document.documentElement.classList.toggle("light", theme === "light");
  }, [theme]);

  const value: ThemeContextValue = {
    theme,
    toggle: () => setTheme((t) => (t === "dark" ? "light" : "dark")),
  };

  return createElement(ThemeContext.Provider, { value }, children);
}

export function useTheme(): ThemeContextValue {
  const ctx = useContext(ThemeContext);
  if (!ctx) throw new Error("useTheme must be used within <ThemeProvider>");
  return ctx;
}
