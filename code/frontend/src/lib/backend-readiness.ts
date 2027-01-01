// Each confirmed wake-up releases only readers that were already pending.
export const BACKEND_RECOVERY_WINDOW_MS = 210_000;
export const CATALOG_PROXY_BUDGET_MS = 180_000;
export const ORIGIN_READ_TIMEOUT_MS = 12_000;
const RETRYABLE_STATUSES = new Set([408, 425, 429, 500, 502, 503, 504]);
let nextReady = new AbortController();

export const nextBackendReadySignal = () => nextReady.signal;

export function retryAfterMs(header: unknown) {
  if (typeof header !== "string" || !header.trim()) return 0;
  const value = header.trim();
  if (/^\d+$/.test(value)) return Number(value) * 1000;
  const date = Date.parse(value);
  return Number.isFinite(date) ? Math.max(0, date - Date.now()) : 0;
}

// A platform loading page may return 200 before the application can serve data.
export async function probeBackendReadiness(origin: string, signal: AbortSignal) {
  try {
    const response = await fetch(`${origin}/actuator/health/readiness`, {
      method: "GET", cache: "no-store", credentials: "omit",
      headers: { Accept: "application/json" }, signal,
    });
    if (!response.ok) {
      return {
        ready: false, permanentFailure: !RETRYABLE_STATUSES.has(response.status),
        serverDelay: retryAfterMs(response.headers.get("Retry-After")),
      };
    }
    const body: unknown = await response.json();
    const ready = typeof body === "object" && body !== null && "status" in body && body.status === "UP";
    return { ready, permanentFailure: false, serverDelay: 0 };
  } catch {
    return { ready: false, permanentFailure: false, serverDelay: 0 };
  }
}

export function notifyBackendReady() {
  const waiting = nextReady;
  nextReady = new AbortController();
  waiting.abort();
}

export function waitForBackendReadyOrTimeout(signal: AbortSignal, delayMs: number) {
  if (signal.aborted || delayMs <= 0) return Promise.resolve();
  return new Promise<void>((resolve) => {
    const finish = () => {
      clearTimeout(timer);
      signal.removeEventListener("abort", finish);
      resolve();
    };
    const timer = setTimeout(finish, delayMs);
    signal.addEventListener("abort", finish, { once: true });
  });
}
