import { afterEach, describe, expect, it, vi } from "vitest";
import { GET } from "../app/catalog_proxy/[resource]/route";

const cachedRead = vi.hoisted(() => vi.fn());
vi.mock("next/cache", () => ({
  unstable_cache: (load: () => Promise<unknown>, keys: string[]) =>
    keys[0] === "public-room-list-v1" ? () => cachedRead(load) : load,
}));

const storedPayload = { success: true, data: [{ id: 1, typeName: "Standard", basePrice: 100 }] };
function stored(minutes: number) {
  return { readAt: Date.now() - minutes * 60_000, payload: storedPayload };
}
function getRooms() {
  return GET(new Request("http://localhost/catalog_proxy/room-types"), {
    params: Promise.resolve({ resource: "room-types" }),
  });
}

afterEach(() => {
  cachedRead.mockReset();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("public room catalog route", () => {
  it("keeps the first GET pending through a 142s wake and returns fresh rates just once", async () => {
    vi.useFakeTimers();
    const start = Date.now();
    cachedRead.mockResolvedValue(stored(7));
    const current = { id: 1, typeName: "Standard", basePrice: 175 };
    const origin = vi.fn(async (url: string) => {
      const elapsed = Date.now() - start;
      if (url.endsWith("/actuator/health/readiness")) {
        if (elapsed < 45_000) return new Response("<html>Starting</html>");
        return Response.json({ status: elapsed < 142_000 ? "DOWN" : "UP" });
      }
      if (elapsed < 142_000) {
        await new Promise(resolve => setTimeout(resolve, 12_000));
        throw new DOMException("Timed out", "TimeoutError");
      }
      return Response.json({ data: [current, { id: 2, active: false }] });
    });
    vi.stubGlobal("fetch", origin);
    const requests = Promise.all([getRooms(), getRooms()]);
    await vi.advanceTimersByTimeAsync(141_999);
    const reads = () => origin.mock.calls.filter(([url]) => url.endsWith("/api/room-types"));
    expect(reads()).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(38_001);
    for (const response of await requests) {
      expect(response.status).toBe(200);
      expect((await response.json()).data).toEqual([current]);
    }
    expect(reads()).toHaveLength(2);
    const count = origin.mock.calls.length;
    expect(count).toBeLessThan(14);
    await vi.advanceTimersByTimeAsync(600_000);
    expect(origin).toHaveBeenCalledTimes(count);
  });

  it("stops at the deadline without falling back to expired rates or continuing to ping", async () => {
    vi.useFakeTimers();
    cachedRead.mockResolvedValue(stored(9));
    const origin = vi.fn().mockRejectedValueOnce(new DOMException("Timed out", "TimeoutError"))
      .mockImplementation(async () => new Response(null, { status: 503 }));
    vi.stubGlobal("fetch", origin);
    const request = getRooms();
    await vi.advanceTimersByTimeAsync(180_000);
    const response = await request;
    expect(response.status).toBe(503);
    expect(response.headers.get("Cache-Control")).toBe("no-store");
    expect(await response.json()).not.toHaveProperty("data");
    const count = origin.mock.calls.length;
    await vi.advanceTimersByTimeAsync(600_000);
    expect(origin).toHaveBeenCalledTimes(count);
  });

  it("does not retry an upstream HTTP error or an unlisted resource", async () => {
    cachedRead.mockResolvedValue(stored(8));
    const origin = vi.fn().mockResolvedValue(new Response(null, { status: 503, headers: { "Retry-After": "30" } }));
    vi.stubGlobal("fetch", origin);
    const response = await getRooms();
    expect(response.status).toBe(503);
    expect(response.headers.get("Retry-After")).toBe("30");
    const unknown = await GET(new Request("http://localhost/catalog_proxy/constructor"), {
      params: Promise.resolve({ resource: "constructor" }),
    });
    expect(unknown.status).toBe(404);
    expect(origin).toHaveBeenCalledTimes(1);
  });

  it("stops waiting on disconnect without cancelling another catalog reader or ignoring Retry-After", async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    const origin = vi.fn()
      .mockResolvedValueOnce(new Response("starting", { headers: { "Content-Type": "text/html" } }))
      .mockRejectedValueOnce(new DOMException("Timed out", "TimeoutError"))
      .mockResolvedValueOnce(new Response(null, { status: 503, headers: { "Retry-After": "16" } }))
      .mockResolvedValueOnce(Response.json({ status: "UP" }))
      .mockResolvedValueOnce(Response.json({ data: [{ id: 42 }] }));
    vi.stubGlobal("fetch", origin);
    const read = (resource: string, signal?: AbortSignal) => GET(
      new Request("http://localhost/catalog_proxy/" + resource, { signal }), { params: Promise.resolve({ resource }) },
    );
    const cancelled = read("galleries", controller.signal);
    const remaining = read("facilities");
    await vi.advanceTimersByTimeAsync(1);
    controller.abort();
    expect((await cancelled).status).toBe(503);
    await vi.advanceTimersByTimeAsync(15_998);
    expect(origin).toHaveBeenCalledTimes(3);
    await vi.advanceTimersByTimeAsync(1);
    expect((await (await remaining).json()).data).toEqual([{ id: 42 }]);
    expect(origin.mock.calls[4][0]).toMatch(/\/api\/facilities$/);
    expect(origin.mock.calls[4][1].cache).toBe("no-store");
    expect(origin).toHaveBeenCalledTimes(5);
  });

  it("aborts a pending probe as soon as the last visitor leaves", async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    const origin = vi.fn().mockRejectedValueOnce(new DOMException("Timed out", "TimeoutError"))
      .mockImplementationOnce((_url: string, { signal }: RequestInit) =>
        new Promise((_resolve, reject) => signal!.addEventListener("abort", () => reject(signal!.reason))));
    vi.stubGlobal("fetch", origin);
    const response = GET(new Request("http://localhost/catalog_proxy/galleries", { signal: controller.signal }), {
      params: Promise.resolve({ resource: "galleries" }),
    });
    await vi.advanceTimersByTimeAsync(1);
    expect(origin).toHaveBeenCalledTimes(2);
    controller.abort();
    expect((await response).status).toBe(503);
    expect(origin.mock.calls[1][1].signal.aborted).toBe(true);
    await vi.advanceTimersByTimeAsync(600_000);
    expect(origin).toHaveBeenCalledTimes(2);
  });

  it("serves a recent snapshot without another origin request", async () => {
    cachedRead.mockResolvedValue(stored(2));
    const origin = vi.fn();
    vi.stubGlobal("fetch", origin);
    const response = await getRooms();
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(storedPayload);
    expect(origin).not.toHaveBeenCalled();
  });

  it("waits for fresh rates and shares the pending background read on an expired hit", async () => {
    let finish!: (response: Response) => void;
    const origin = vi.fn(() => new Promise<Response>((resolve) => { finish = resolve; }));
    vi.stubGlobal("fetch", origin);
    cachedRead.mockImplementation((refresh: () => Promise<unknown>) => {
      void refresh();
      return stored(7);
    });
    const requests = Promise.all([getRooms(), getRooms()]);
    await vi.waitFor(() => expect(origin).toHaveBeenCalled(), { interval: 1 });
    const current = { id: 1, typeName: "Standard", basePrice: 150 };
    finish(Response.json({ success: true, data: [current, { id: 2, active: false }] }));
    for (const response of await requests) {
      expect(response.status).toBe(200);
      expect(response.headers.get("Cache-Control")).toBe("no-store");
      expect((await response.json()).data).toEqual([current]);
    }
    expect(origin).toHaveBeenCalledTimes(1);
  });

  it("keeps real errors and Retry-After, then accepts an empty live catalog on recovery", async () => {
    cachedRead.mockResolvedValue(stored(7));
    vi.stubGlobal("fetch", vi.fn()
      .mockResolvedValueOnce(new Response(null, { status: 429, headers: { "Retry-After": "9" } }))
      .mockResolvedValueOnce(new Response("<html>Starting</html>"))
      .mockResolvedValueOnce(Response.json({ success: true, data: [] })));
    const limited = await getRooms();
    expect(limited.status).toBe(429);
    expect(limited.headers.get("Retry-After")).toBe("9");
    expect(await limited.json()).not.toHaveProperty("data");
    const invalid = await getRooms();
    expect(invalid.status).toBe(503);
    expect(await invalid.json()).not.toHaveProperty("data");
    const recovered = await getRooms();
    expect(recovered.status).toBe(200);
    expect((await recovered.json()).data).toEqual([]);
  });
});
