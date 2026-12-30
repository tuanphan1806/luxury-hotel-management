import { browserLocal, browserSession } from './browser-storage';
const guestTokenKey = (reservationId: string | number) => `guest_token_${reservationId}`;
const legacyGuestTokenKey = (reservationId: string | number) => `guest_reservation_${reservationId}_token`;

export const saveGuestReservationToken = (reservationId: string | number, token: string) => {
  browserSession.setItem(guestTokenKey(reservationId), token);
  browserLocal.removeItem(guestTokenKey(reservationId));
  browserLocal.removeItem(legacyGuestTokenKey(reservationId));
};

export const getGuestReservationToken = (reservationId: string | number) => {
  const current = browserSession.getItem(guestTokenKey(reservationId));
  if (current) return current;

  // Di chuyển token cũ sang sessionStorage một lần để giảm thời gian lưu capability token.
  const legacy = browserLocal.getItem(guestTokenKey(reservationId))
    || browserLocal.getItem(legacyGuestTokenKey(reservationId));
  if (legacy) {
    browserSession.setItem(guestTokenKey(reservationId), legacy);
    browserLocal.removeItem(guestTokenKey(reservationId));
    browserLocal.removeItem(legacyGuestTokenKey(reservationId));
  }
  return legacy;
};

export const clearGuestReservationToken = (reservationId: string | number) => {
  browserLocal.removeItem(guestTokenKey(reservationId));
  browserLocal.removeItem(legacyGuestTokenKey(reservationId));
  browserSession.removeItem(guestTokenKey(reservationId));
  browserSession.removeItem(legacyGuestTokenKey(reservationId));
};
