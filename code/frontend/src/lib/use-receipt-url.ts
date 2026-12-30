"use client";

import { useEffect, useState } from "react";
import { apiClient, publicApiClient } from "@/lib/api";

export function useReceiptUrl(path?: string, guestToken?: string | null) {
  const [loaded, setLoaded] = useState<{ path: string; token?: string | null; url: string }>();
  const protectedPath = path?.match(/^\/api\/refund-proofs\/\d+$/)?.[0];
  useEffect(() => {
    if (!protectedPath) return;
    const abort = new AbortController();
    let objectUrl: string | undefined;
    const client = guestToken ? publicApiClient : apiClient;
    void client.get<Blob>(protectedPath, { responseType: "blob", signal: abort.signal,
      headers: guestToken ? { "X-Guest-Token": guestToken } : undefined,
    }).then(response => {
      if (abort.signal.aborted) return;
      objectUrl = URL.createObjectURL(response.data);
      setLoaded({ path: protectedPath, token: guestToken, url: objectUrl });
    }).catch(() => {
      if (!abort.signal.aborted) setLoaded({ path: protectedPath, token: guestToken, url: "" });
    });
    return () => { abort.abort(); if (objectUrl) URL.revokeObjectURL(objectUrl); };
  }, [protectedPath, guestToken]);
  if (!protectedPath) return path;
  return loaded?.path === protectedPath && loaded.token === guestToken ? loaded.url : undefined;
}
