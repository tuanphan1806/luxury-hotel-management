import { shouldConserveData } from "./lib/performance";
import { startRoomCatalog } from "./lib/public-catalog";

// Start the public read while React is hydrating. No background wakeups,
// prefetches of protected routes or additional reads on other screens.
if (document.visibilityState === "visible" && !shouldConserveData()) {
  startRoomCatalog(window.location.pathname);
}
