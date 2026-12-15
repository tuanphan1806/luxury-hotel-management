import { browserSession } from './browser-storage';
export function takeNoticeDestination() {
  const id = browserSession.getItem("booking-notice-after-login");
  browserSession.removeItem("booking-notice-after-login");
  return id && /^[1-9]\d{0,17}$/.test(id) ? "/booking/notice?id=" + id : "/";
}
