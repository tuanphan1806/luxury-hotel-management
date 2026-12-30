import { browserSession } from './browser-storage';
import { getPublicRoomTypes } from './public-catalog';

export function prepareCustomerReturn() {
  const id = browserSession.getItem("booking-notice-after-login");
  browserSession.removeItem("booking-notice-after-login");
  if (id && /^[1-9]\d{0,17}$/.test(id)) return "/booking/notice?id=" + id;

  // Start the public read alongside route loading. Home joins the same
  // request and owns its error UI. Sign-in never waits on the catalog.
  void getPublicRoomTypes().catch(() => undefined);
  return "/";
}
