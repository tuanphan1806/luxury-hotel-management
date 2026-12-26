import { PHASE_PRODUCTION_BUILD, PHASE_PRODUCTION_SERVER } from "next/constants";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

vi.mock("next/cache", () => ({ unstable_cache: (read: unknown) => read }));

beforeEach(() => {
  vi.resetModules();
  vi.stubEnv("BACKEND_INTERNAL_URL", "http://backend:8080");
  vi.stubEnv("NEXT_PHASE", PHASE_PRODUCTION_BUILD);
  vi.stubEnv("VERCEL", undefined);
  vi.stubEnv("HOTEL_OFFLINE_ROOM_BUILD", "1");
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

describe("room catalog during image assembly", () => {
  it("leaves the catalog unknown without looking up Compose DNS during the offline build", async () => {
    const origin = vi.fn().mockRejectedValue(new Error("backend is not running"));
    vi.stubGlobal("fetch", origin);
    const { getRoomPreviews } = await import("./room-catalog-server");
    await expect(getRoomPreviews()).resolves.toBeNull();
    expect(origin).not.toHaveBeenCalled();
  });

  it("reads active rooms at runtime even if the build flag is still present", async () => {
    vi.stubEnv("NEXT_PHASE", PHASE_PRODUCTION_SERVER);
    const origin = vi.fn().mockResolvedValue(Response.json({ data: [
      { id: 1, typeName: "Standard", basePrice: 100 },
      { id: 2, typeName: "Hidden", active: false },
    ] }));
    vi.stubGlobal("fetch", origin);
    const { getRoomPreviews } = await import("./room-catalog-server");
    const rooms = await getRoomPreviews();
    expect(origin).toHaveBeenCalledWith("http://backend:8080/api/room-types", expect.anything());
    expect(rooms).toMatchObject([{ id: 1, typeName: "Standard" }]);
    expect(rooms?.[0]).not.toHaveProperty("basePrice");
  });

  it.each(["configured", "vercel"])("keeps failures visible in a %s build", async (mode) => {
    if (mode === "vercel") vi.stubEnv("VERCEL", "1");
    else vi.stubEnv("HOTEL_OFFLINE_ROOM_BUILD", undefined);
    const origin = vi.fn().mockResolvedValue(new Response(null, { status: 403 }));
    vi.stubGlobal("fetch", origin);
    const { getRoomPreviews } = await import("./room-catalog-server");
    await expect(getRoomPreviews()).rejects.toMatchObject({ status: 403 });
    expect(origin).toHaveBeenCalledTimes(1);
  });
});
