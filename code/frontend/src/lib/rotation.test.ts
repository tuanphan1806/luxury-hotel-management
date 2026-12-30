import axios, { AxiosError, type InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { apiClient, authSession, withSessionLock } from './api';

const adapter = apiClient.defaults.adapter;
const deadlines = new Map<string, string>();

function rejected(config: InternalAxiosRequestConfig) {
  return new AxiosError('Unauthorized', 'ERR_BAD_REQUEST', config, undefined, {
    status: 401, statusText: 'Unauthorized', data: {}, headers: {}, config,
  });
}

beforeEach(() => {
  authSession.clear();
  deadlines.clear();
  vi.useFakeTimers();
  vi.stubGlobal('document', { cookie: '' });
  vi.stubGlobal('navigator', { locks: { request: (_: string, run: () => unknown) => run() } });
  vi.stubGlobal('window', {
    location: { pathname: '/dashboard' },
    localStorage: {
      setItem: (key: string, value: string) => deadlines.set(key, value),
      removeItem: (key: string) => deadlines.delete(key),
      getItem: (key: string) => deadlines.get(key) ?? null,
    },
  });
  apiClient.defaults.adapter = async config => { throw rejected(config); };
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  apiClient.defaults.adapter = adapter;
  authSession.clear();
});

it('keeps the rotation deadline when unloading interrupts a keepalive refresh before a response', async () => {
  const interrupted = new AxiosError('Navigation', 'ERR_NETWORK');
  vi.spyOn(axios, 'post').mockRejectedValue(interrupted);
  await expect(apiClient.get('/api/user/me')).rejects.toBe(interrupted);
  const nextDocument = vi.fn(async () => true);
  const restore = withSessionLock(nextDocument);
  await vi.advanceTimersByTimeAsync(100);
  expect(nextDocument).not.toHaveBeenCalled();
  await vi.advanceTimersByTimeAsync(2900);
  await expect(restore).resolves.toBe(true);
  expect(nextDocument).toHaveBeenCalledTimes(1);
});

it('releases the rotation deadline on a definitive response', async () => {
  vi.spyOn(axios, 'post').mockRejectedValue(rejected({} as InternalAxiosRequestConfig));
  await expect(apiClient.get('/api/user/me')).rejects.toMatchObject({ response: { status: 401 } });
  expect(deadlines.has('hotel:rotating-until')).toBe(false);
});
