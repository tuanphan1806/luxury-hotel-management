import { withDatabaseLock } from './session-lock';
import { browserLocal } from './browser-storage';
import { clearChatSession, getChatStorage } from './chat-session';
import axios, { AxiosError, type AxiosRequestConfig, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios';
import { deleteCookie } from './cookie-helper';
import { invalidatePublicRoomTypes } from './public-catalog';

export const API_BASE_URL = process.env.NEXT_PUBLIC_API_URL || '/backend_proxy';
let accessToken: string | null = null;
let deskOperator: string | null = null;
let operatorChanged = false;
let sessionGeneration = 0;

function rotationDeadline(value?: number): number {
  const key = 'hotel:rotating-until';
  try {
    if (value === 0) browserLocal.removeItem(key);
    else if (value) browserLocal.setItem(key, String(value));
    else return Number(browserLocal.getItem(key)) || 0;
  } catch {
    // Private browsing can disable storage. Web Locks still serialize live requests.
  }
  return 0;
}

// Staff sessions have a single rotating HttpOnly cookie shared by all tabs.
// Keep the first authenticated retry inside the lock. Never persist or broadcast bearer tokens.
export async function withSessionLock<T>(action: () => Promise<T>): Promise<T> {
  if (typeof window === 'undefined' || typeof navigator === 'undefined') return action();
  const run = async () => {
    // A navigation releases Web Locks before a keepalive response installs its cookie.
    // Only wait for an interrupted rotation, never for an ordinary page transition.
    const remaining = Math.min(3000, rotationDeadline() - Date.now());
    if (remaining > 0) await new Promise(resolve => setTimeout(resolve, remaining));
    return action();
  };
  return navigator.locks ? navigator.locks.request('hotel:session', run) : withDatabaseLock(run);
}

// A staff refresh also revokes the previous access token. Restoring /me
// alone leaves a window in which a second tab invalidates the first reads.
// Release the cookie lock before mounting. Share only a bounded deadline.
type DashboardStartup = {
  reads: Set<InternalAxiosRequestConfig>;
  mounted: boolean;
  release: () => void;
};
let startup: DashboardStartup | undefined;

const bootKey = 'hotel:dashboard-reads-until';

async function restoreDashboard<T>(restore: () => Promise<T>): Promise<T> {
  return withSessionLock(async () => {
    // Wait for the previous tab's initial reads. Keep the deadline short
    // and independent of refresh rotation so navigation cannot orphan a lock.
    const remaining = Math.min(3000, Number(browserLocal.getItem(bootKey)) - Date.now());
    if (remaining > 0) {
      await new Promise<void>(resolve => {
        const timeout = window.setTimeout(done, remaining);
        function done() {
          window.clearTimeout(timeout);
          window.removeEventListener('storage', changed);
          resolve();
        }
        function changed(event: StorageEvent) {
          if (event.key === bootKey && !browserLocal.getItem(bootKey)) done();
        }
        window.addEventListener('storage', changed);
        if (!browserLocal.getItem(bootKey)) done();
      });
    }
    const response = await restore();
    if (!deskOperator) return response;
    const deadline = String(Date.now() + 3000);
    browserLocal.setItem(bootKey, deadline);
    const timeout = window.setTimeout(release, 3000);
    function release() {
      window.clearTimeout(timeout);
      window.removeEventListener('pagehide', release);
      if (startup?.release !== release) return;
      startup = undefined;
      if (browserLocal.getItem(bootKey) === deadline) browserLocal.removeItem(bootKey);
    }
    startup = { reads: new Set(), mounted: false, release };
    window.addEventListener('pagehide', release);
    return response;
  });
}

export function dashboardMounted() {
  const batch = startup;
  if (!batch) return;
  // Child effects have started their reads. Let Axios run its request hooks.
  queueMicrotask(() => {
    batch.mounted = true;
    if (!batch.reads.size) batch.release();
  });
}

function finishStartupRead(config?: InternalAxiosRequestConfig) {
  if (config && startup?.reads.delete(config) && startup.mounted && !startup.reads.size) {
    startup.release();
  }
}

function operatorOf(profile?: { role?: string; type?: string; id?: number }) {
  const role = String(profile?.role || profile?.type || "").toUpperCase().replace(/^ROLE_/, "");
  return profile?.id && (role === "ADMIN" || role === "STAFF") ? `${role}:${profile.id}` : null;
}

export class OperatorChangedError extends Error {
  constructor() {
    super("Tài khoản đã đổi. Hãy tải lại trang và kiểm tra lịch sử trước khi tiếp tục.");
  }
}

type AuthAwareRequestConfig = {
  skipAuthRedirect?: boolean;
};

type RetriableRequestConfig = InternalAxiosRequestConfig & AuthAwareRequestConfig & {
  _retry?: boolean;
  _session?: number;
};

export interface ApiErrorPayload {
  message?: string;
  error?: string;
  answer?: string;
  errors?: string[];
  data?: {
    message?: string;
    errors?: string[];
  };
}

export const getApiValidationErrors = (error: unknown): string[] => {
  if (!axios.isAxiosError<ApiErrorPayload>(error)) return [];
  const payload = error.response?.data;
  const errors = payload?.errors || payload?.data?.errors;
  return Array.isArray(errors)
    ? errors.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
    : [];
};

export const getApiErrorMessage = (error: unknown, fallback: string): string => {
  if (axios.isAxiosError<ApiErrorPayload>(error)) {
    const payload = error.response?.data;
    const validationErrors = getApiValidationErrors(error);
    return validationErrors.length > 0
      ? validationErrors.join(' · ')
      : payload?.message
      || payload?.data?.message
      || payload?.error
      || payload?.answer
      || fallback;
  }

  return error instanceof Error && error.message ? error.message : fallback;
};

export const getApiErrorStatus = (error: unknown): number | undefined =>
  axios.isAxiosError(error) ? error.response?.status : undefined;

export function getApiErrorCode(error: unknown): number | undefined {
  if (!error || typeof error !== "object" || !("response" in error)) return undefined;
  const response = error.response;
  if (!response || typeof response !== "object" || !("data" in response)) return undefined;
  const data = response.data;
  return data && typeof data === "object" && "code" in data && typeof data.code === "number" ? data.code : undefined;
}

export const apiClient = axios.create({
  baseURL: API_BASE_URL,
  headers: {
    'Content-Type': 'application/json',
  },
  withCredentials: true,
});

export const publicApiClient = axios.create({
  baseURL: API_BASE_URL,
  headers: {
    'Content-Type': 'application/json',
  },
  withCredentials: true,
});

type CachedGetOptions = {
  ttlMs?: number;
  force?: boolean;
  config?: AxiosRequestConfig;
};

type CachedResponse = {
  expiresAt: number;
  response: AxiosResponse<unknown>;
};

const getResponseCache = new Map<string, CachedResponse>();
const getRequestsInFlight = new Map<string, Promise<AxiosResponse<unknown>>>();
let getCacheGeneration = 0;

const getCacheKey = (url: string, config?: AxiosRequestConfig) => {
  const params = config?.params && typeof config.params === 'object'
    ? JSON.stringify(config.params, Object.keys(config.params).sort())
    : String(config?.params || '');
  return `${url}?${params}`;
};

/**
 * Cache rất ngắn cho dữ liệu đọc dashboard. Nó loại request kép do React
 * Strict Mode và cho phép các trang dùng chung /api/reservations khi chuyển
 * mục liên tiếp, nhưng vẫn tự xóa sau mọi mutation.
 */
// Giữ cùng khả năng suy luận response.data như apiClient.get mặc định;
// call-site có DTO cụ thể vẫn có thể truyền generic T để siết kiểu.
// eslint-disable-next-line @typescript-eslint/no-explicit-any
export const cachedGet = <T = any>(
  url: string,
  { ttlMs = 5_000, force = false, config }: CachedGetOptions = {},
): Promise<AxiosResponse<T>> => {
  const key = getCacheKey(url, config);
  if (force) getResponseCache.delete(key);

  const cached = getResponseCache.get(key);
  if (cached && cached.expiresAt > Date.now()) {
    return Promise.resolve(cached.response as AxiosResponse<T>);
  }

  const currentRequest = getRequestsInFlight.get(key);
  if (currentRequest) return currentRequest as Promise<AxiosResponse<T>>;

  const requestGeneration = getCacheGeneration;
  const request = apiClient.get<T>(url, config)
    .then((response) => {
      if (requestGeneration === getCacheGeneration) {
        getResponseCache.set(key, {
          response,
          expiresAt: Date.now() + Math.max(0, ttlMs),
        });
      }
      return response;
    })
    .finally(() => {
      if (getRequestsInFlight.get(key) === request) getRequestsInFlight.delete(key);
    });
  getRequestsInFlight.set(key, request as Promise<AxiosResponse<unknown>>);
  return request;
};

export const invalidateGetCache = (urlPrefix?: string) => {
  getCacheGeneration += 1;
  for (const key of getRequestsInFlight.keys()) {
    if (!urlPrefix || key.startsWith(urlPrefix)) getRequestsInFlight.delete(key);
  }
  if (!urlPrefix) {
    getResponseCache.clear();
    return;
  }
  for (const key of getResponseCache.keys()) {
    if (key.startsWith(urlPrefix)) getResponseCache.delete(key);
  }
};

apiClient.interceptors.request.use(
  (config) => {
    const request = config as RetriableRequestConfig;
    if (config.url === '/auth/login') requireAccountSignal();
    request._session ??= sessionGeneration;
    if (request._session !== sessionGeneration || (operatorChanged && config.url?.startsWith("/api/"))) {
      throw new OperatorChangedError();
    }
    if (accessToken && config.headers) {
      config.headers.Authorization = `Bearer ${accessToken}`;
    }
    // Preserve the original operator across retries, including a refresh from a shared browser.
    const path = config.url?.split(/[?#]/, 1)[0] ?? "";
    const publicLookup = (config.method === "get"
      && (path === "/api/reservations/availability" || path === "/api/rooms/available"))
      || (config.method === "post" && path === "/api/reservations/lookup");
    const deskRequest = /^\/api\/(?:accounting|payments|refund-proofs|reservation-operations|reservations|rooms)(?:\/|$)/.test(path);
    if (deskOperator && deskRequest && !publicLookup) requireAccountSignal();
    if (deskOperator && deskRequest && !publicLookup
      && !config.headers.has("X-Walk-In-Operator") && !config.headers.has("X-Desk-Operator")) {
      config.headers.set("X-Desk-Operator", deskOperator);
    }
    if (startup && !startup.mounted && config.method === 'get') startup.reads.add(config);
    return config;
  },
  (error) => {
    return Promise.reject(error);
  }
);

let refreshPromise: Promise<string> | null = null;

function retireSession({ accountChanged = false } = {}) {
  // Chat survives a reload and a guest's first login, but never an account change.
  // Clear only this tab's conversation, leaving guest booking links intact.
  if (accountChanged || accessToken || deskOperator || browserLocal.getItem('user')) {
    clearChatSession(getChatStorage());
  }
  sessionGeneration++;
  refreshPromise = null;
  accessToken = null;
  deskOperator = null;
  operatorChanged = true;
  invalidateGetCache();
}

const channelName = 'hotel:account-change';

function accountChannel() {
  try { return new window.BroadcastChannel(channelName); } catch { return null; }
}

// Avoid silently leaving another operator active on a shared workstation.
export function requireAccountSignal() {
  if (typeof window === 'undefined' || typeof window.BroadcastChannel === 'function') return;
  try {
    window.localStorage.setItem('hotel:signal-check', '1');
    window.localStorage.removeItem('hotel:signal-check');
  } catch {
    throw new Error('Không thể đồng bộ thay đổi tài khoản giữa các tab. Hãy cho phép lưu trữ và tải lại trang.');
  }
}

// A message invalidates the previous document only. It never supplies identity.
let signalSource: string | undefined;
function notifyOtherTabs() {
  const channel = accountChannel();
  if (!channel) return;
  signalSource ??= crypto.getRandomValues(new Uint32Array(4)).join('-');
  channel.postMessage({ action: 'retire', source: signalSource });
  channel.close();
}

const clearAuthSession = (announce = true) => {
  retireSession({ accountChanged: announce });
  operatorChanged = false;
  // Dọn dữ liệu cũ từ phiên bản trước. Refresh token mới là cookie HttpOnly.
  deleteCookie('token');
  deleteCookie('refreshToken');
  if (typeof window !== 'undefined') {
    if (announce) notifyOtherTabs();
    browserLocal.removeItem('user');
    browserLocal.removeItem('token');
    browserLocal.removeItem('access_token');
    browserLocal.removeItem('refreshToken');
  }
};

const canRefreshAfterUnauthorized = (error: AxiosError) => {
  const url = String(error.config?.url || '');
  const isAuthenticationRequest = url.includes('/auth/login')
    || url.includes('/auth/refresh-token')
    || url.includes('/auth/register')
    || url.includes('/auth/reset-password');
  return error.response?.status === 401 && !isAuthenticationRequest;
};

const refreshAccessToken = async (generation: number) => {
  const coordinated = typeof window !== 'undefined';
  if (coordinated) rotationDeadline(Date.now() + 3000);
  const response = await axios.post(
    `${API_BASE_URL}/auth/refresh-token`,
    null,
    {
      withCredentials: true,
      timeout: 20_000,
      adapter: 'fetch',
      fetchOptions: { keepalive: true },
    }
  ).catch((error: unknown) => {
    // During navigation Chrome may reject the document's promise while the
    // keepalive request still rotates the HttpOnly cookie. Leave the existing
    // bounded deadline for the next document until receipt is certain.
    if (coordinated && axios.isAxiosError(error) && error.response) rotationDeadline(0);
    throw error;
  });
  if (coordinated) rotationDeadline(0);
  if (generation !== sessionGeneration) throw new OperatorChangedError();

  const nextAccessToken = response.data?.accessToken;
  if (!nextAccessToken) {
    throw new Error('Invalid refresh token response');
  }

  if (deskOperator) {
    const profile = await axios.get(`${API_BASE_URL}/api/user/me`, {
      timeout: 20_000,
      headers: { Authorization: `Bearer ${nextAccessToken}` },
    });
    if (generation !== sessionGeneration) throw new OperatorChangedError();
    if (operatorOf(profile.data?.data) !== deskOperator) {
      // Freeze this tab. Another refresh would invalidate the new operator's session again.
      operatorChanged = true;
      invalidateGetCache();
      throw new OperatorChangedError();
    }
  }
  accessToken = nextAccessToken;
  return nextAccessToken;
};

apiClient.interceptors.response.use(
  (response) => {
    finishStartupRead(response.config);
    const generation = (response.config as RetriableRequestConfig)._session;
    if (generation != null && generation !== sessionGeneration) throw new OperatorChangedError();
    if (response.config.url === "/api/user/me") {
      const operator = operatorOf(response.data?.data);
      if (deskOperator && operator !== deskOperator) {
        operatorChanged = true;
        invalidateGetCache();
        throw new OperatorChangedError();
      }
      deskOperator = operator;
    }
    const method = String(response.config.method || 'get').toLowerCase();
    if (!['get', 'head', 'options'].includes(method)) {
      invalidateGetCache();
      if (/^\/api\/room-types(?:\/|$)/.test(response.config.url ?? '')) invalidatePublicRoomTypes();
    }
    return response;
  },
  async (error: AxiosError) => {
    finishStartupRead(error.config);
    const originalRequest = error.config as RetriableRequestConfig | undefined;

    if (!originalRequest || originalRequest._retry || !canRefreshAfterUnauthorized(error)) {
      return Promise.reject(error);
    }

    originalRequest._retry = true;
    const generation = originalRequest._session ?? sessionGeneration;
    const attempted = originalRequest.headers?.Authorization;

    const lock = !attempted && originalRequest.url === '/api/user/me'
      && typeof window !== 'undefined' && window.location.pathname.startsWith('/dashboard')
      ? restoreDashboard : withSessionLock;
    return lock(async () => {
      if (generation !== sessionGeneration || operatorChanged) throw new OperatorChangedError();
      // A delayed 401 may belong to the token just replaced by another request.
      if (!accessToken || attempted === `Bearer ${accessToken}`) {
        try {
          if (!refreshPromise) {
            refreshPromise = refreshAccessToken(generation).finally(() => {
              if (generation === sessionGeneration) refreshPromise = null;
            });
          }
          await refreshPromise;
        } catch (refreshError) {
          if (generation !== sessionGeneration || refreshError instanceof OperatorChangedError) {
            throw new OperatorChangedError();
          }
          if (axios.isAxiosError(refreshError) && [400, 401, 403].includes(refreshError.response?.status ?? 0)) {
            clearAuthSession(false);
            if (typeof window !== 'undefined' && !originalRequest.skipAuthRedirect) window.location.href = '/login';
          }
          throw refreshError;
        }
      }
      if (generation !== sessionGeneration || operatorChanged) throw new OperatorChangedError();
      return apiClient(originalRequest);
    });
  }
);

// Only the server authorizes the operator. A changed shared profile can revoke
// this tab, but can never install another person's token or grant a role.
export function watchAccountChange(onChanged: () => void) {
  let retired = false;
  const retire = () => {
    if (retired) return;
    retired = true;
    retireSession({ accountChanged: true });
    onChanged();
  };
  const handle = (event: StorageEvent) => {
    if (event.key !== 'user' && event.key !== null) return;
    try {
      if (event.storageArea !== window.localStorage) return;
      const before = event.oldValue && JSON.parse(event.oldValue)?.username;
      const after = event.newValue && JSON.parse(event.newValue)?.username;
      if ((!before && after && !deskOperator) || (before && before === after)) return;
    } catch {
      // Invalid user data cannot authorize the current tab.
    }
    retire();
  };
  const channel = accountChannel();
  if (channel) channel.onmessage = event => {
    if (event.data?.action === 'retire' && event.data.source !== signalSource) retire();
  };
  window.addEventListener('storage', handle);
  return () => {
    channel?.close();
    window.removeEventListener('storage', handle);
  };
}

// Protected screens must distinguish an unavailable profile from a signed-out guest.
// The screen owns navigation so the interceptor cannot redirect it a second time.
export async function verifyProfile<T extends { type?: string; role?: string; username?: string }>() {
  const response = await cachedGet<{ data?: T }>('/api/user/me', {
    config: { skipAuthRedirect: true, timeout: 20_000 } as AxiosRequestConfig & AuthAwareRequestConfig,
  });
  const profile = response.data?.data;
  if (!profile?.username || !(profile.type || profile.role)) throw new Error('Incomplete profile');
  return profile;
}

export const authSession = {
  clear: () => clearAuthSession(),
  setAccessToken: (token: string) => {
    retireSession();
    operatorChanged = false;
    accessToken = token;
    if (typeof window !== 'undefined') notifyOtherTabs();
  },
  /**
   * Khôi phục phiên từ refresh cookie HttpOnly và lấy user từ backend.
   * Trang public không redirect khi khách chưa có phiên đăng nhập.
   */
  getCurrentUser: async <T = unknown>(redirectOnFailure = false): Promise<T | null> => {
    try {
      const response = await cachedGet('/api/user/me', {
        ttlMs: 5_000,
        config: {
          skipAuthRedirect: !redirectOnFailure,
        } as AxiosRequestConfig & AuthAwareRequestConfig,
      });
      return (response.data?.data ?? null) as T | null;
    } catch {
      return null;
    }
  },
  isAuthenticated: async (): Promise<boolean> => {
    const currentUser = await authSession.getCurrentUser(false);
    return currentUser != null;
  },
};
