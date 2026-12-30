// Browsers may reject the getter, reads or individual writes. Keep a
// per-document fallback only for affected keys. Never cache data on the server.
function guardedStorage(kind: 'localStorage' | 'sessionStorage') {
  const fallback = new Map<string, string | null>();
  return {
    getItem(key: string) {
      if (typeof window === 'undefined') return null;
      if (fallback.has(key)) return fallback.get(key) ?? null;
      try { return window[kind].getItem(key); } catch { return null; }
    },
    setItem(key: string, value: string) {
      if (typeof window === 'undefined') return;
      try {
        window[kind].setItem(key, value);
        fallback.delete(key);
      } catch { fallback.set(key, value); }
    },
    removeItem(key: string) {
      if (typeof window === 'undefined') return;
      try {
        window[kind].removeItem(key);
        fallback.delete(key);
      } catch { fallback.set(key, null); }
    },
  };
}

export const browserLocal = guardedStorage('localStorage');
export const browserSession = guardedStorage('sessionStorage');
