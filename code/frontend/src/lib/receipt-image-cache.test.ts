import { NextRequest } from "next/server";
import { describe, expect, it } from "vitest";
import { middleware } from "../middleware";

const run = (source: string) => {
  const request = new URL("https://hotel.example.test/_next/image");
  request.searchParams.set("url", source);
  return middleware(new NextRequest(request));
};

describe("shared image cache", () => {
  it.each([
    "/backend_proxy/api/refund-proofs/42",
    "/uploads/refund_proofs/receipt.png",
    "https://cdn.example.test/hotel-media/refund_proofs/receipt.png",
  ])("keeps receipt paths outside the shared cache", source => {
    const reply = run(source);
    expect(reply.status).toBe(404);
    expect(reply.headers.get("Cache-Control")).toContain("no-store");
  });

  it("keeps public room images available for optimization", () => {
    expect(run("/backend_proxy/uploads/rooms/room.png").headers.get("x-middleware-next")).toBe("1");
  });
});
