import { describe, expect, it } from "vitest";
import {
  getEffectiveRoomCleaningStatus,
  dirtyRoomsOnPlan,
  getRoomOperationalState,
  isRoomReady,
  roomsForView,
  summarizeRoomOperations,
  type RoomOperationalSource,
} from "./room-operational-state";

describe("room operational state", () => {
  it("treats a missing legacy housekeeping value as dirty everywhere", () => {
    expect(getEffectiveRoomCleaningStatus({ cleaningStatus: null })).toBe("DIRTY");
    expect(getEffectiveRoomCleaningStatus({})).toBe("DIRTY");
    expect(getEffectiveRoomCleaningStatus({ cleaningStatus: "CLEAN" })).toBe("CLEAN");
  });

  it("only presents an available and clean room as ready", () => {
    expect(getRoomOperationalState({ status: "AVAILABLE", cleaningStatus: "CLEAN" })).toBe("READY");
    expect(getRoomOperationalState({ status: "AVAILABLE", cleaningStatus: "DIRTY" })).toBe("NEEDS_CLEANING");
    expect(getRoomOperationalState({ status: "AVAILABLE", cleaningStatus: "IN_PROGRESS" })).toBe("CLEANING");
    expect(getRoomOperationalState({ status: "AVAILABLE", cleaningStatus: null })).toBe("NEEDS_CLEANING");
    expect(isRoomReady({ status: "AVAILABLE", cleaningStatus: "DIRTY" })).toBe(false);
    expect(isRoomReady({ status: "AVAILABLE" })).toBe(false);
  });

  it("keeps reservation, stay and maintenance states above housekeeping presentation", () => {
    expect(getRoomOperationalState({ status: "BOOKED", cleaningStatus: "DIRTY" })).toBe("RESERVED");
    expect(getRoomOperationalState({ status: "CHECKED_IN", cleaningStatus: "DIRTY" })).toBe("OCCUPIED");
    expect(getRoomOperationalState({ status: "MAINTENANCE", cleaningStatus: "CLEAN" })).toBe("MAINTENANCE");
  });

  it("summarizes the room board without counting dirty rooms as ready", () => {
    const rooms: RoomOperationalSource[] = [
      { status: "AVAILABLE", cleaningStatus: "CLEAN" },
      { status: "AVAILABLE", cleaningStatus: "DIRTY" },
      { status: "AVAILABLE", cleaningStatus: "IN_PROGRESS" },
      { status: "BOOKED", cleaningStatus: "CLEAN" },
      { status: "CHECKED_IN", cleaningStatus: "CLEAN" },
      { status: "MAINTENANCE", cleaningStatus: "DIRTY" },
    ];

    expect(summarizeRoomOperations(rooms)).toEqual({
      total: 6,
      suspended: 0,
      sellable: 5,
      ready: 1,
      needsCleaning: 1,
      cleaning: 1,
      reserved: 1,
      occupied: 1,
      maintenance: 1,
      attention: 3,
    });
  });

  it("keeps suspended rooms out of sales, transfers and readiness", () => {
    const clean = { status: "AVAILABLE", cleaningStatus: "CLEAN" } as const;
    const suspended = { ...clean, sellable: false };
    expect(isRoomReady(suspended)).toBe(false);
    expect(getRoomOperationalState({ ...clean, decommissionedAt: "2026-12-30T12:00:00" })).toBe("SUSPENDED");
    expect(summarizeRoomOperations([clean, suspended, { ...suspended, status: "MAINTENANCE" }]))
      .toMatchObject({ total: 3, ready: 1, suspended: 2, sellable: 1, maintenance: 0, attention: 0 });
    expect(isRoomReady({ ...suspended, sellable: true, cleaningStatus: "DIRTY" })).toBe(false);
  });

  it("only selects rooms explicitly marked dirty on the active floor plan, independent of occupancy", () => {
    const base = { status: "AVAILABLE", cleaningStatus: "DIRTY" } as const;
    const dirty = dirtyRoomsOnPlan([
      { ...base, id: 302, status: "MAINTENANCE" },
      { ...base, id: 202, status: "CHECKED_IN" },
      { ...base, id: 101 },
      { ...base, id: 102, cleaningStatus: null },
      { ...base, id: 103, cleaningStatus: "CLEAN" },
      { ...base, id: 104, cleaningStatus: "IN_PROGRESS" },
      { ...base, id: 105, sellable: false },
      { ...base, id: 106, decommissionedAt: "2026-12-30T12:00" },
    ]);
    expect(dirty.map(room => room.id)).toEqual([101, 202, 302]);
  });

  it("hides suspended rooms before floor grouping and search, while retaining the original list for reactivation", () => {
    const floor = [
      { roomName: "105", floor: 1, status: "MAINTENANCE" },
      { roomName: "106", floor: 1, status: "AVAILABLE", sellable: false },
      { roomName: "201", floor: 2, status: "AVAILABLE", decommissionedAt: "2026-12-30T14:00" },
    ] satisfies (RoomOperationalSource & { roomName: string; floor: number })[];
    expect(roomsForView(floor, "floor").map(room => room.roomName)).toEqual(["105"]);
    expect(roomsForView(floor, "list")).toHaveLength(3);
    const restored = floor.map(room => room.roomName === "106" ? { ...room, sellable: true } : room);
    expect(roomsForView(restored, "floor").map(room => room.roomName)).toEqual(["105", "106"]);
  });
});
