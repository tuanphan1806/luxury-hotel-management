export type RoomPhysicalStatus = "AVAILABLE" | "BOOKED" | "CHECKED_IN" | "MAINTENANCE";
export type RoomCleaningStatus = "CLEAN" | "DIRTY" | "IN_PROGRESS";

export type RoomOperationalState =
  | "READY"
  | "NEEDS_CLEANING"
  | "CLEANING"
  | "RESERVED"
  | "OCCUPIED"
  | "SUSPENDED"
  | "MAINTENANCE";

export interface RoomOperationalSource {
  status: RoomPhysicalStatus;
  sellable?: boolean;
  decommissionedAt?: string | null;
  cleaningStatus?: RoomCleaningStatus | null;
}

export interface RoomOperationalSummary {
  total: number;
  suspended: number;
  sellable: number;
  ready: number;
  needsCleaning: number;
  cleaning: number;
  reserved: number;
  occupied: number;
  maintenance: number;
  attention: number;
}

/**
 * Legacy room rows may not have a housekeeping value. The backend already
 * treats those rows as requiring attention and room assignment requires an
 * explicit CLEAN value, so every room-board control must use the same safe
 * fallback instead of presenting an unknown room as clean.
 */
export function getEffectiveRoomCleaningStatus(
  room: Pick<RoomOperationalSource, "cleaningStatus">,
): RoomCleaningStatus {
  return room.cleaningStatus ?? "DIRTY";
}

export function isRoomSuspended(room: RoomOperationalSource): boolean {
  return room.sellable === false || !!room.decommissionedAt;
}

export function roomsForView<T extends RoomOperationalSource>(rooms: T[], view: "floor" | "list"): T[] {
  return view === "floor" ? rooms.filter(room => !isRoomSuspended(room)) : rooms;
}

/** Unknown housekeeping needs inspection and must not be certified clean in bulk. */
export function dirtyRoomsOnPlan<T extends RoomOperationalSource & { id: number }>(rooms: T[]): T[] {
  return roomsForView(rooms, "floor")
    .filter(room => room.cleaningStatus === "DIRTY")
    .sort((a, b) => a.id - b.id);
}

/** Sales, occupancy and housekeeping are independent. Only a room passing all three is ready. */
export function getRoomOperationalState(room: RoomOperationalSource): RoomOperationalState {
  if (isRoomSuspended(room)) return "SUSPENDED";
  if (room.status === "MAINTENANCE") return "MAINTENANCE";
  if (room.status === "CHECKED_IN") return "OCCUPIED";
  if (room.status === "BOOKED") return "RESERVED";
  const cleaningStatus = getEffectiveRoomCleaningStatus(room);
  if (cleaningStatus === "IN_PROGRESS") return "CLEANING";
  if (cleaningStatus === "CLEAN") return "READY";

  // Legacy rows can still have a null cleaning status because the original
  // PostgreSQL baseline allowed it. Assignment already requires CLEAN, so an
  // unknown value must never be presented as ready on the room board.
  return "NEEDS_CLEANING";
}

export function isRoomReady(room: RoomOperationalSource): boolean {
  return getRoomOperationalState(room) === "READY";
}

export function summarizeRoomOperations(rooms: RoomOperationalSource[]): RoomOperationalSummary {
  const summary: RoomOperationalSummary = {
    total: rooms.length,
    suspended: 0,
    sellable: 0,
    ready: 0,
    needsCleaning: 0,
    cleaning: 0,
    reserved: 0,
    occupied: 0,
    maintenance: 0,
    attention: 0,
  };

  for (const room of rooms) {
    const state = getRoomOperationalState(room);
    switch (state) {
      case "SUSPENDED":
        summary.suspended += 1;
        break;
      case "READY":
        summary.ready += 1;
        break;
      case "NEEDS_CLEANING":
        summary.needsCleaning += 1;
        summary.attention += 1;
        break;
      case "CLEANING":
        summary.cleaning += 1;
        summary.attention += 1;
        break;
      case "RESERVED":
        summary.reserved += 1;
        break;
      case "OCCUPIED":
        summary.occupied += 1;
        break;
      case "MAINTENANCE":
        summary.maintenance += 1;
        summary.attention += 1;
        break;
    }
  }

  summary.sellable = summary.total - summary.maintenance - summary.suspended;
  return summary;
}
