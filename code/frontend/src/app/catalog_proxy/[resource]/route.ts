import { NextResponse } from "next/server";
import { CATALOG_PROXY_BUDGET_MS, ORIGIN_READ_TIMEOUT_MS, probeBackendReadiness, waitForBackendReadyOrTimeout } from "@/lib/backend-readiness";
import { CatalogLoadingPage, catalogOrigin, readPublicRoomCatalog, rejectCatalogLoadingPage, RoomCatalogError } from "@/lib/room-catalog-server";

const catalogResources = {
  "room-types": "/api/room-types",
  facilities: "/api/facilities",
  galleries: "/api/galleries",
} as const;

export const revalidate = 60;

async function pollOrigin(signal: AbortSignal, deadline: number) {
  for (let attempt = 1; !signal.aborted; attempt++) {
    const start = Date.now();
    if (start >= deadline) return false;
    const timeout = AbortSignal.timeout(Math.min(ORIGIN_READ_TIMEOUT_MS, deadline - start));
    const { ready, permanentFailure, serverDelay } = await probeBackendReadiness(catalogOrigin, AbortSignal.any([signal, timeout]));
    if (signal.aborted || permanentFailure || Date.now() >= deadline) return false;
    if (ready) return true;
    const next = Math.max(start + Math.min(5_000 * attempt, 20_000), Date.now() + Math.max(serverDelay, 1_000));
    if (next >= deadline) return false;
    await waitForBackendReadyOrTimeout(signal, next - Date.now());
  }
  return false;
}

// Share the whole wait, including backoff, across public GETs in this process.
// Stop scheduling probes as soon as the last waiting request disconnects.
let wakeup: { controller: AbortController; result: Promise<boolean>; readers: number } | undefined;
async function waitForOrigin(signal: AbortSignal, deadline: number) {
  if (signal.aborted || Date.now() >= deadline) return false;
  if (!wakeup) {
    const controller = new AbortController();
    const result = pollOrigin(controller.signal, deadline).finally(() => {
      if (wakeup?.controller === controller) wakeup = undefined;
    });
    wakeup = { controller, result, readers: 0 };
  }
  const current = wakeup;
  current.readers++;
  let leave!: () => void;
  const disconnected = new Promise<false>(resolve => { leave = () => resolve(false); });
  signal.addEventListener("abort", leave, { once: true });
  try {
    return await Promise.race([current.result, disconnected]) && !signal.aborted && Date.now() < deadline;
  } finally {
    signal.removeEventListener("abort", leave);
    if (--current.readers === 0 && current === wakeup) {
      wakeup = undefined;
      current.controller.abort();
    }
  }
}

function isColdRead(error: unknown) {
  if (error instanceof CatalogLoadingPage) return true;
  if (!(error instanceof Error)) return false;
  if (error.name === "TimeoutError" || error.name === "AbortError") return true;
  const cause = error.cause;
  return typeof cause === "object" && cause !== null && "code" in cause
    && (cause.code === "UND_ERR_CONNECT_TIMEOUT" || cause.code === "ETIMEDOUT");
}

export async function GET(
  request: Request,
  context: { params: Promise<{ resource: string }> },
) {
  const { resource } = await context.params;
  if (!Object.hasOwn(catalogResources, resource)) return NextResponse.json({ message: "Not found" }, { status: 404 });
  const endpoint = catalogResources[resource as keyof typeof catalogResources];

  async function readCatalog(fresh = false) {
    if (resource === "room-types") {
      const payload = await readPublicRoomCatalog();
      return NextResponse.json(payload, { headers: { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" } });
    }
    const upstream = await fetch(`${catalogOrigin}${endpoint}`, {
      headers: { Accept: "application/json" },
      ...(fresh ? { cache: "no-store" as const } : { next: { revalidate: 60 } }),
      signal: AbortSignal.timeout(ORIGIN_READ_TIMEOUT_MS),
    });
    rejectCatalogLoadingPage(upstream);
    const body = await upstream.text();

    return new Response(body, {
      status: upstream.status,
      headers: {
        "Content-Type": upstream.headers.get("content-type") || "application/json; charset=utf-8",
        "Cache-Control": upstream.ok
          ? "public, max-age=30, s-maxage=60, stale-while-revalidate=300"
          : "no-store",
        "X-Content-Type-Options": "nosniff",
        ...(upstream.headers.has("Retry-After") ? { "Retry-After": upstream.headers.get("Retry-After")! } : {}),
      },
    });
  }

  // Keep ISR and ordinary reads short. Only a cold public GET may wait for
  // readiness and read once more. Preserve upstream status and Retry-After.
  const deadline = Date.now() + CATALOG_PROXY_BUDGET_MS - ORIGIN_READ_TIMEOUT_MS;
  try {
    return await readCatalog().catch(async (error: unknown) => {
      if (!isColdRead(error) || !await waitForOrigin(request.signal, deadline)) throw error;
      return readCatalog(true);
    });
  } catch (error) {
    const status = error instanceof RoomCatalogError ? error.status : 503;
    const retryAfter = error instanceof RoomCatalogError ? error.retryAfter : "5";
    return NextResponse.json(
      { message: "Public catalog is temporarily unavailable" },
      { status, headers: { "Cache-Control": "no-store", ...(retryAfter ? { "Retry-After": retryAfter } : {}) } },
    );
  }
}
