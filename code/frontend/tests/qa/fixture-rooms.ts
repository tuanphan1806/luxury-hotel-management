import type { QaRoom } from "./room-folio-stay";

export function orderedQaRooms(rooms: readonly QaRoom[]) {
  const ids = new Set<number>();
  for (const room of rooms) {
    if (room.status !== "AVAILABLE" || room.cleaningStatus !== "CLEAN"
      || !Number.isSafeInteger(room.id) || !Number.isSafeInteger(room.roomTypeId) || ids.has(room.id)) {
      throw new Error("Expected distinct, available and clean QA rooms with type and room IDs");
    }
    ids.add(room.id);
  }
  // The search endpoint has no ordering contract. Choose rates first, physical rooms second.
  return [...rooms].sort((a, b) => a.roomTypeId - b.roomTypeId || a.id - b.id);
}
