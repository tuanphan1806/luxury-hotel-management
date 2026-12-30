import { describe, expect, it } from "vitest";
import { orderedQaRooms } from "./fixture-rooms";

const room = (id: number, roomTypeId: number) => ({
  id, roomTypeId, roomName: String(id), status: "AVAILABLE", cleaningStatus: "CLEAN",
});

describe("QA room selection", () => {
  it("chooses the same physical rooms and rates regardless of search order", () => {
    const rooms = [room(5, 10), room(12, 2), room(1, 10), room(7, 2)];
    for (const list of [rooms, [...rooms].reverse(), [...rooms.slice(2), ...rooms.slice(0, 2)]]) {
      const ordered = orderedQaRooms(Object.freeze(list));
      expect(ordered.map(r => r.id)).toEqual([7, 12, 1, 5]);
      expect(ordered.slice(0, 3).map(r => r.roomTypeId)).toEqual([2, 2, 10]);
    }
  });

  it("fails before booking if the search repeats a physical room or returns a non-ready room", () => {
    expect(() => orderedQaRooms([room(8, 1), room(8, 2)])).toThrow();
    expect(() => orderedQaRooms([{ ...room(8, 1), cleaningStatus: "DIRTY" }])).toThrow();
    expect(() => orderedQaRooms([{ ...room(8, 1), status: "OCCUPIED" }])).toThrow();
  });
});
