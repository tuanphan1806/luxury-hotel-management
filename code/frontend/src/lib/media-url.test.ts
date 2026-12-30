import { describe, expect, it } from "vitest";
import { resolveMediaSource } from "./media-url";

describe("seeded room photos", () => {
  it.each([
    "http://localhost:19080",
    "http://127.0.0.1:19080",
    "http://backend:8080",
    "http://localhost:8080",
  ])("routes %s through the configured backend", (origin) => {
    const path = "/room_types/room-standard-main.webp?v=2";
    expect(resolveMediaSource(origin + path)).toBe("/backend_proxy" + path);
  });

  it.each([
    "https://res.cloudinary.com/example/image/upload/room.webp",
    "http://example.org:19080/room.webp",
    "http://localhost:3000/room.webp",
    "/media/room.webp",
  ])("preserves %s", (source) => {
    expect(resolveMediaSource(source)).toBe(source);
  });
});
