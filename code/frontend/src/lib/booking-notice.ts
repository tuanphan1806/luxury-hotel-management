export function takeNoticeDestination() {
  const id = sessionStorage.getItem("booking-notice-after-login");
  sessionStorage.removeItem("booking-notice-after-login");
  return id && /^[1-9]\d{0,17}$/.test(id) ? "/booking/notice?id=" + id : "/";
}
