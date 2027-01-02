import { BACKEND_RECOVERY_WINDOW_MS, CATALOG_PROXY_BUDGET_MS, nextBackendReadySignal, retryAfterMs, waitForBackendReadyOrTimeout } from "./backend-readiness";

const CATALOG_TTL_MS = 30_000;
const ROOM_TYPES_URL = "/catalog_proxy/room-types";
// A Free backend can take over two minutes to wake. Keep readers pending long
// enough to recover, without polling forever or retrying any write operation.
const CATALOG_REQUEST_TIMEOUT_MS = CATALOG_PROXY_BUDGET_MS + 10_000;
const RETRYABLE_STATUSES = new Set([408, 429, 502, 503, 504]);
const catalogCache = new Map<string, { expiresAt: number; data: unknown[] }>();
const catalogRequestsInFlight = new Map<string, Promise<unknown[]>>();
const pendingRequests = new Set<string>();
const failedRequests = new Set<string>();
const listeners = new Set<() => void>();
type CatalogConnectionState = "idle" | "loading" | "unavailable";
let connectionState: CatalogConnectionState = "idle";

export const getCatalogConnectionState = () => connectionState;
export const getServerCatalogConnectionState = (): CatalogConnectionState => "idle";
export const subscribeCatalogConnection = (listener: () => void) => {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
};

function publishConnectionState() {
  const next = failedRequests.size ? "unavailable" : pendingRequests.size ? "loading" : "idle";
  if (next === connectionState) return;
  connectionState = next;
  listeners.forEach((listener) => listener());
}

async function fetchCatalog(url: string): Promise<unknown[]> {
  // Only these read-only catalog requests are retried. Never retry a booking
  // or payment mutation when the server's response is uncertain.
  const deadline = Date.now() + BACKEND_RECOVERY_WINDOW_MS;
  for (let attempt = 0; ; attempt += 1) {
    const readySignal = nextBackendReadySignal();
    let failure: unknown;
    let serverDelay = 0;
    try {
      const response = await fetch(url, {
        headers: { Accept: "application/json" },
        signal: AbortSignal.timeout(Math.max(1, Math.min(CATALOG_REQUEST_TIMEOUT_MS, deadline - Date.now()))),
      });
      if (!response.ok) {
        failure = new Error(`Public catalog request failed with status ${response.status}`);
        if (!RETRYABLE_STATUSES.has(response.status)) throw failure;
        serverDelay = retryAfterMs(response.headers?.get("Retry-After"));
      } else {
        const payload = await response.json() as { success?: boolean; data?: unknown };
        if (payload?.success === false || !Array.isArray(payload?.data)) throw new Error("Invalid public catalog response");
        return payload.data;
      }
    } catch (error) {
      const transient = error instanceof TypeError || (error instanceof DOMException
        && ["TimeoutError", "AbortError"].includes(error.name));
      if (!transient) throw error;
      failure = error;
    }

    const delayMs = Math.max(Math.min((attempt + 1) * 5_000, 20_000), serverDelay);
    if (Date.now() + delayMs >= deadline) throw failure;
    // Readiness may interrupt our own backoff, but never the origin's Retry-After.
    if (serverDelay) await new Promise((resolve) => setTimeout(resolve, serverDelay));
    await waitForBackendReadyOrTimeout(readySignal, delayMs - serverDelay);
    // A background tab may resume long after its timer was scheduled.
    if (Date.now() >= deadline) throw failure;
  }
}

function freshList<T>(url: string): T[] | null {
  const cached = catalogCache.get(url);
  return cached && cached.expiresAt > Date.now() ? cached.data as T[] : null;
}

export const cachedPublicRoomTypes = <T>() => freshList<T>(ROOM_TYPES_URL);

const getPublicList = async <T>(url: string): Promise<T[]> => {
  const cached = freshList<T>(url);
  if (cached) return cached;

  const currentRequest = catalogRequestsInFlight.get(url);
  if (currentRequest) return currentRequest as Promise<T[]>;

  pendingRequests.add(url);
  failedRequests.delete(url);
  publishConnectionState();
  const request = fetchCatalog(url)
    .then((data) => {
      if (catalogRequestsInFlight.get(url) === request) {
        catalogCache.set(url, { data, expiresAt: Date.now() + CATALOG_TTL_MS });
      }
      return data;
    })
    .catch((error: unknown) => {
      if (catalogRequestsInFlight.get(url) === request) failedRequests.add(url);
      throw error;
    })
    .finally(() => {
      if (catalogRequestsInFlight.get(url) !== request) return;
      catalogRequestsInFlight.delete(url);
      pendingRequests.delete(url);
      publishConnectionState();
    });

  catalogRequestsInFlight.set(url, request);
  return request as Promise<T[]>;
};

// Keep the first result until the page subscribes. In particular, a fast HTTP
// error before hydration must not trigger a second request on mount.
let initialRooms: { request: Promise<unknown[]>; expiresAt: number } | undefined;

export function startRoomCatalog(pathname: string) {
  if (initialRooms || !/^\/(?:rooms(?:\/[^/]+)?\/?)?$/.test(pathname)) return;
  const request = getPublicList(ROOM_TYPES_URL);
  initialRooms = { request, expiresAt: Date.now() + CATALOG_TTL_MS };
  // The existing page consumer handles the actual rejection and renders recovery.
  void request.catch(() => undefined);
}

/**
 * Chia sẻ cùng một request RoomType giữa các component/page public.
 * Việc giữ promise đang chạy cũng chặn request kép do React Strict Mode ở dev.
 */
export const getPublicRoomTypes = async <T>(): Promise<T[]> => {
  const initial = initialRooms;
  initialRooms = undefined;
  if (initial && Date.now() < initial.expiresAt) return initial.request as Promise<T[]>;
  return getPublicList<T>(ROOM_TYPES_URL);
};

export function invalidatePublicRoomTypes() {
  initialRooms = undefined;
  catalogCache.delete(ROOM_TYPES_URL);
  catalogRequestsInFlight.delete(ROOM_TYPES_URL);
  pendingRequests.delete(ROOM_TYPES_URL);
  failedRequests.delete(ROOM_TYPES_URL);
  publishConnectionState();
}

export const getPublicFacilities = <T>() => getPublicList<T>("/catalog_proxy/facilities");

export const getPublicGalleries = <T>() => getPublicList<T>("/catalog_proxy/galleries");
