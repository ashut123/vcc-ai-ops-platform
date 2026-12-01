// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.
import { useEffect, useState } from "react";

export function useClock() {
  const [time, setTime] = useState(() => new Date());
  useEffect(() => {
    const id = setInterval(() => setTime(new Date()), 1000);
    return () => clearInterval(id);
  }, []);
  return time;
}
