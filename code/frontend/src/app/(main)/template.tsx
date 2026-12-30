"use client";

import { Suspense } from "react";
import { useSelectedLayoutSegments } from "next/navigation";
import GuestMotionController from "@/components/guest/GuestMotionController";
import GuestRouteLoading from "@/components/guest/GuestRouteLoading";

export default function MainRouteTemplate({ children }: Readonly<{ children: React.ReactNode }>) {
  // The layout tree is shared by the server and browser even when a cached
  // HTML request was rewritten. Keep the two public previews outside Suspense
  // so their contents also render before JavaScript is ready.
  const segments = (useSelectedLayoutSegments() ?? []).filter(segment => !segment.startsWith("("));
  const hasPrerenderedCatalog = segments.length === 0 || (segments.length === 1 && segments[0] === "rooms");
  return (
    <div className="guest-route-enter min-w-0">
      <GuestMotionController />
      {hasPrerenderedCatalog ? children : <Suspense fallback={<GuestRouteLoading />}>{children}</Suspense>}
    </div>
  );
}
