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
    if (value === 0) window.localStorage.removeItem(key);
    else if (value) window.localStorage.setItem(key, String(value));
    else return Number(window.localStorage.getItem(key)) || 0;
  } catch {
    // Private browsing can disable storage. Web Locks still serialize live requests.
  }
  return 0;
}

// Staff sessions have a single rotating HttpOnly cookie shared by all tabs.
// Keep the first authenticated retry inside the lock. Never persist or broadcast bearer tokens.
export async function withSessionLock<T>(action: () => Promise<T>): Promise<T> {
  if (typeof window === 'undefined' || typeof navigator === 'undefined' || !navigator.locks) return action();
  return await navigator.locks.request('hotel:session', async () => {
    // A navigation releases Web Locks before a keepalive response installs its cookie.
    // Only wait for an interrupted rotation, never for an ordinary page transition.
    const remaining = Math.min(3000, rotationDeadline() - Date.now());
    if (remaining > 0) await new Promise(resolve => setTimeout(resolve, remaining));
    return action();
  });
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
    if (deskOperator && deskRequest && !publicLookup
      && !config.headers.has("X-Walk-In-Operator") && !config.headers.has("X-Desk-Operator")) {
      config.headers.set("X-Desk-Operator", deskOperator);
    }
    return config;
  },
  (error) => {
    return Promise.reject(error);
  }
);

let refreshPromise: Promise<string> | null = null;

function retireSession() {
  sessionGeneration++;
  refreshPromise = null;
  accessToken = null;
  deskOperator = null;
  operatorChanged = true;
  invalidateGetCache();
}

const clearAuthSession = () => {
  retireSession();
  operatorChanged = false;
  // Dọn dữ liệu cũ từ phiên bản trước. Refresh token mới là cookie HttpOnly.
  deleteCookie('token');
  deleteCookie('refreshToken');
  if (typeof window !== 'undefined') {
    localStorage.removeItem('user');
    localStorage.removeItem('token');
    localStorage.removeItem('access_token');
    localStorage.removeItem('refreshToken');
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
  const coordinated = typeof window !== 'undefined' && !!navigator.locks;
  if (coordinated) rotationDeadline(Date.now() + 3000);
  const response = await axios.post(
    `${API_BASE_URL}/auth/refresh-token`,
    null,
    {
      withCredentials: true,
      adapter: 'fetch',
      fetchOptions: { keepalive: true },
    }
  ).finally(() => { if (coordinated) rotationDeadline(0); });
  if (generation !== sessionGeneration) throw new OperatorChangedError();

  const nextAccessToken = response.data?.accessToken;
  if (!nextAccessToken) {
    throw new Error('Invalid refresh token response');
  }

  if (deskOperator) {
    const profile = await axios.get(`${API_BASE_URL}/api/user/me`, {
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
    const originalRequest = error.config as RetriableRequestConfig | undefined;

    if (!originalRequest || originalRequest._retry || !canRefreshAfterUnauthorized(error)) {
      return Promise.reject(error);
    }

    originalRequest._retry = true;
    const generation = originalRequest._session ?? sessionGeneration;
    const attempted = originalRequest.headers?.Authorization;

    return withSessionLock(async () => {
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
            clearAuthSession();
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
  const handle = (event: StorageEvent) => {
    if (event.storageArea !== window.localStorage || (event.key !== 'user' && event.key !== null)) return;
    try {
      const before = event.oldValue && JSON.parse(event.oldValue)?.username;
      const after = event.newValue && JSON.parse(event.newValue)?.username;
      if ((!before && after && !deskOperator) || (before && before === after)) return;
    } catch {
      // Invalid user data cannot authorize the current tab.
    }
    retireSession();
    onChanged();
  };
  window.addEventListener('storage', handle);
  return () => window.removeEventListener('storage', handle);
}

export const authSession = {
  clear: clearAuthSession,
  setAccessToken: (token: string) => {
    retireSession();
    operatorChanged = false;
    accessToken = token;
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
