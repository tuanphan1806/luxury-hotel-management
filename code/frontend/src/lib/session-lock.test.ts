import { afterEach, describe, expect, it, vi } from 'vitest';
import { withDatabaseLock } from './session-lock';

// Exercise the transaction boundaries in Node. The browser scenarios also
// cover the real IndexedDB implementation in separate tabs.
function setup() {
  let held: { owner: string; expires: number } | undefined;
  const close = vi.fn();
  const db = {
    close,
    createObjectStore: vi.fn(),
    transaction: () => {
      const tx = {
        oncomplete: () => {},
        objectStore: () => ({
          get: () => {
            const request = { result: held, onsuccess: () => {} };
            queueMicrotask(() => { request.onsuccess(); tx.oncomplete(); });
            return request;
          },
          put: (next: typeof held) => { held = next; },
          delete: () => { held = undefined; },
        }),
      };
      return tx;
    },
  };
  vi.stubGlobal('window', {indexedDB: {
    open: () => {
      const request = {result: db, onupgradeneeded: () => {}, onsuccess: () => {}};
      queueMicrotask(() => { request.onupgradeneeded(); request.onsuccess(); });
      return request;
    },
  }});
  return { close, read: () => held, replace: () => { held = {owner:'next',expires:Date.now()+1000}; } };
}

describe('session lease', () => {
  afterEach(()=>vi.unstubAllGlobals());

  it('serializes callers, releases on failure and never stores their results', async () => {
    const lease = setup();
    let resume!: () => void;
    const wait = new Promise<void>(resolve => { resume=resolve; });
    const entered = vi.fn();
    const first = withDatabaseLock(async () => {
      expect(Object.keys(lease.read()!).sort()).toEqual(['expires', 'owner']);
      entered();
      await wait;
      return 'private';
    });
    await vi.waitFor(()=>expect(entered).toHaveBeenCalledOnce());
    const second = withDatabaseLock(async () => { entered(); throw new Error('offline'); });
    await Promise.resolve();
    expect(entered).toHaveBeenCalledOnce();
    resume();
    await expect(first).resolves.toBe('private');
    await expect(second).rejects.toThrow('offline');
    expect(entered).toHaveBeenCalledTimes(2);
    expect(lease.read()).toBeUndefined();
    expect(lease.close).toHaveBeenCalledTimes(2);
  });

  it('does not release another tab’s lease after a delayed response', async () => {
    const lease = setup();
    await withDatabaseLock(async () => lease.replace());
    expect(lease.read()?.owner).toBe('next');
    expect(lease.close).toHaveBeenCalledOnce();
  });
});
