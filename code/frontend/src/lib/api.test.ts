import axios, { AxiosError, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { CHAT_SESSION_STORAGE_KEY } from './chat-session';
import {
  apiClient,
  authSession,
  cachedGet,
  getApiErrorMessage,
  getApiValidationErrors,
  invalidateGetCache,
  watchAccountChange,
  withSessionLock,
} from './api';

const axiosError = (status: number, data: unknown, configUrl = '/api/test') => {
  const config = {
    url: configUrl,
    method: 'get',
    headers: {},
  } as InternalAxiosRequestConfig;
  return new AxiosError(
    `HTTP ${status}`,
    'ERR_BAD_RESPONSE',
    config,
    undefined,
    {
      data,
      status,
      statusText: 'Error',
      headers: {},
      config,
    },
  );
};

const okResponse = <T>(
  config: InternalAxiosRequestConfig,
  data: T,
): AxiosResponse<T> => ({
  data,
  status: 200,
  statusText: 'OK',
  headers: {},
  config,
});

describe('API error normalization', () => {
  it('prefers validated field errors over a generic backend message', () => {
    const error = axiosError(400, {
      message: 'Dữ liệu không hợp lệ',
      errors: ['Số điện thoại không hợp lệ', '', 'Số giấy tờ đã tồn tại'],
    });

    expect(getApiValidationErrors(error)).toEqual([
      'Số điện thoại không hợp lệ',
      'Số giấy tờ đã tồn tại',
    ]);
    expect(getApiErrorMessage(error, 'Fallback')).toBe(
      'Số điện thoại không hợp lệ · Số giấy tờ đã tồn tại',
    );
  });

  it('uses nested backend messages and finally the caller fallback', () => {
    expect(getApiErrorMessage(
      axiosError(409, { data: { message: 'Phòng đã được gán' } }),
      'Fallback',
    )).toBe('Phòng đã được gán');
    expect(getApiErrorMessage(axiosError(500, {}), 'Fallback')).toBe('Fallback');
    expect(getApiErrorMessage(new Error('Network down'), 'Fallback')).toBe('Network down');
  });
});

describe('cachedGet', () => {
  beforeEach(() => invalidateGetCache());
  afterEach(() => invalidateGetCache());

  it('deduplicates concurrent reads, serves the TTL cache and refetches after invalidation', async () => {
    const response = {
      data: { value: 1 },
      status: 200,
      statusText: 'OK',
      headers: {},
      config: { headers: {} },
    } as AxiosResponse<{ value: number }>;
    const get = vi.spyOn(apiClient, 'get').mockResolvedValue(response);

    const first = cachedGet<{ value: number }>('/api/dashboard', { ttlMs: 10_000 });
    const duplicate = cachedGet<{ value: number }>('/api/dashboard', { ttlMs: 10_000 });

    await expect(first).resolves.toBe(response);
    await expect(duplicate).resolves.toBe(response);
    await expect(cachedGet('/api/dashboard', { ttlMs: 10_000 })).resolves.toBe(response);
    expect(get).toHaveBeenCalledTimes(1);

    invalidateGetCache('/api/dashboard');
    await cachedGet('/api/dashboard', { ttlMs: 10_000 });
    expect(get).toHaveBeenCalledTimes(2);
  });

  it('uses a stable key for the same query parameters in a different order', async () => {
    const response = {
      data: [],
      status: 200,
      statusText: 'OK',
      headers: {},
      config: { headers: {} },
    } as unknown as AxiosResponse<unknown[]>;
    const get = vi.spyOn(apiClient, 'get').mockResolvedValue(response);

    await cachedGet('/api/reservations', {
      config: { params: { status: 'CONFIRMED', page: 0 } },
    });
    await cachedGet('/api/reservations', {
      config: { params: { page: 0, status: 'CONFIRMED' } },
    });

    expect(get).toHaveBeenCalledTimes(1);
  });
});

describe('authentication response interceptor', () => {
  const originalAdapter = apiClient.defaults.adapter;

  beforeEach(() => {
    authSession.clear();
    invalidateGetCache();
  });

  afterEach(() => {
    apiClient.defaults.adapter = originalAdapter;
    authSession.clear();
    invalidateGetCache();
    vi.restoreAllMocks();
  });

  it('coalesces concurrent 401 responses into one refresh and retries both requests', async () => {
    const refresh = vi.spyOn(axios, 'post').mockResolvedValue({
      data: { accessToken: 'refreshed-access' },
    });
    const adapter = vi.fn(async (config: InternalAxiosRequestConfig) => {
      const authorization = String(config.headers?.Authorization || '');
      if (authorization !== 'Bearer refreshed-access') {
        throw axiosError(401, { message: 'Unauthorized' }, String(config.url));
      }
      return okResponse(config, { path: config.url });
    });
    apiClient.defaults.adapter = adapter;

    const [first, second] = await Promise.all([
      apiClient.get('/api/reservations/my'),
      apiClient.get('/api/reviews/my'),
    ]);

    expect(first.data).toEqual({ path: '/api/reservations/my' });
    expect(second.data).toEqual({ path: '/api/reviews/my' });
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(adapter).toHaveBeenCalledTimes(4);
  });

  it.each(['ADMIN', 'STAFF'])('keeps public availability separate from %s desk changes', async role => {
    const observed: unknown[] = [];
    apiClient.defaults.adapter = async config => {
      if (config.url === '/api/user/me') return okResponse(config, { data: { role, id: 12 } });
      observed.push(config.headers.get('X-Desk-Operator'));
      return okResponse(config, {});
    };
    await apiClient.get('/api/user/me');
    await apiClient.get('/api/reservations/availability', { params: { checkIn: '2027-01-10' } });
    await apiClient.get('/api/reservations/availability?checkIn=2027-01-10');
    await apiClient.get('/api/rooms/available?date=2027-01-10');
    await apiClient.post('/api/reservations/lookup', {});
    await apiClient.get('/api/rooms/available-for-reservation?reservationId=3');
    await apiClient.post('/api/payments/cash', {});
    expect(observed).toEqual([undefined, undefined, undefined, undefined, `${role}:12`, `${role}:12`]);
  });

  it.each([
    '/api/payments/create',
    '/api/payments/cash',
    '/api/reservations/17/room-departures/payments',
    '/api/payments/result/qa/abandon',
    '/api/reservations/check-out/17/refund',
    '/api/payments/refund/ref/cash-complete',
  ])('blocks %s when the shared cookie now belongs to another operator', async path => {
    const refresh = vi.spyOn(axios, 'post').mockResolvedValue({ data: { accessToken: 'admin-access' } });
    vi.spyOn(axios, 'get').mockResolvedValue({ data: { data: { type: 'ADMIN', id: 2 } } });
    let submissions = 0;
    apiClient.defaults.adapter = async config => {
      if (config.url === '/api/user/me') return okResponse(config, { data: { role: 'ROLE_STAFF', id: 1 } });
      submissions++;
      expect(config.headers.get('X-Desk-Operator')).toBe('STAFF:1');
      const unauthorized = axiosError(401, {});
      unauthorized.config = config;
      throw unauthorized;
    };
    await apiClient.get('/api/user/me');
    await expect(apiClient.post(path, {})).rejects.toThrow('Tài khoản đã đổi');
    await expect(apiClient.get('/api/user/me')).rejects.toThrow('Tài khoản đã đổi');
    expect(submissions).toBe(1);
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it('retains operator, drawer and idempotency key when refreshing the same cashier', async () => {
    const profile = { data: { type: 'STAFF', id: 8 } };
    vi.spyOn(axios, 'post').mockResolvedValue({ data: { accessToken: 'new' } });
    vi.spyOn(axios, 'get').mockResolvedValue({ data: profile });
    let attempts = 0;
    apiClient.defaults.adapter = async config => {
      if (config.url === '/api/user/me') return okResponse(config, profile);
      expect(config.headers.get('X-Desk-Operator')).toBe('STAFF:8');
      expect(config.headers.get('X-Cashier-Shift')).toBe('31');
      expect(config.headers.get('Idempotency-Key')).toBe('same');
      if (++attempts === 1) {
        const unauthorized = axiosError(401, {});
        unauthorized.config = config;
        throw unauthorized;
      }
      return okResponse(config, 'paid');
    };
    await apiClient.get('/api/user/me');
    const result = await apiClient.post('/api/payments/cash', {}, {
      headers: { 'X-Cashier-Shift': 31, 'Idempotency-Key': 'same' },
    });
    expect(result.data).toBe('paid');
    expect(attempts).toBe(2);
  });

  it('ignores a late 401 for an already replaced token', async () => {
    authSession.setAccessToken('old');
    let release!: () => void;
    const gate = new Promise<void>(done => { release = done; });
    const refresh=vi.spyOn(axios, 'post').mockResolvedValue({ data:{ accessToken:'new' } });
    apiClient.defaults.adapter=async config=>{
      if(config.headers.Authorization==='Bearer new') return okResponse(config,{});
      if(config.url==='/late') await gate;
      const expired=axiosError(401,{});
      expired.config=config;
      throw expired;
    };
    const delayed=apiClient.get('/late');
    await apiClient.get('/first');
    release();
    await delayed;
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it('separates cached and pending reads across account changes',async()=>{
    authSession.setAccessToken('first');
    let release!: () => void;
    const gate=new Promise<void>(done=>{release=done;});
    apiClient.defaults.adapter=async config=>{
      const token=config.headers.Authorization;
      if(token==='Bearer first') await gate;
      return okResponse(config,token);
    };
    const old=cachedGet('/api/user/me');
    await new Promise(done=>setTimeout(done,0));
    authSession.setAccessToken('second');
    const latest=cachedGet('/api/user/me');
    release();
    expect((await latest).data).toBe('Bearer second');
    await expect(old).rejects.toThrow('Tài khoản đã đổi');
  });

  it('cannot replay an old mutation after a login during refresh',async()=>{
    let release!: () => void;
    const gate=new Promise<void>(done=>{release=done;});
    const refresh=vi.spyOn(axios,'post').mockImplementation(async()=>{
      await gate;
      return {data:{accessToken:'obsolete'}};
    });
    const adapter=vi.fn(async(config: InternalAxiosRequestConfig)=>{
      if(config.headers.Authorization) return okResponse(config,'replayed');
      const expired=axiosError(401,{});
      expired.config=config;
      throw expired;
    });
    apiClient.defaults.adapter=adapter;
    const old=apiClient.post('/api/payments/cash',{});
    await vi.waitFor(()=>expect(refresh).toHaveBeenCalledTimes(1));
    authSession.setAccessToken('second');
    release();
    await expect(old).rejects.toThrow('Tài khoản đã đổi');
    expect(adapter).toHaveBeenCalledTimes(1);
  });

  it('does not try to refresh a rejected login request', async () => {
    const refresh = vi.spyOn(axios, 'post');
    apiClient.defaults.adapter = async (config) => {
      throw axiosError(401, { message: 'Unauthorized' }, String(config.url));
    };

    await expect(apiClient.post('/auth/login', {
      username: 'wrong',
      password: 'wrong',
    })).rejects.toMatchObject({ response: { status: 401 } });
    expect(refresh).not.toHaveBeenCalled();
  });
});

describe('session coordination in the browser and on the server', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    authSession.clear();
  });

  it('does not use a server-side lock or storage when window is absent', async () => {
    const request = vi.fn();
    vi.stubGlobal('navigator', { locks: { request } });
    await expect(withSessionLock(async () => 'no browser')).resolves.toBe('no browser');
    expect(request).not.toHaveBeenCalled();
  });

  it('fails closed when no cross-tab lock is available', async () => {
    vi.stubGlobal('navigator', {});
    vi.stubGlobal('window', { get indexedDB() { throw new Error('denied'); } });
    const action = vi.fn();
    await expect(withSessionLock(action)).rejects.toThrow('Không thể đồng bộ phiên đăng nhập');
    expect(action).not.toHaveBeenCalled();
  });

  it('still serializes rotations when browser storage is unavailable', async () => {
    const request = vi.fn((_name, run) => run());
    vi.stubGlobal('navigator', { locks: { request } });
    vi.stubGlobal('window', { get localStorage() { throw new Error('storage blocked'); } });
    await expect(withSessionLock(async () => 'locked')).resolves.toBe('locked');
    expect(request).toHaveBeenCalledTimes(1);
  });

  it('keeps guest chat on first sign-in and discards it on direct account replacement', () => {
    const removeItem = vi.fn();
    vi.stubGlobal('window', { localStorage: { getItem: () => null }, sessionStorage: { removeItem } });
    authSession.setAccessToken('first');
    expect(removeItem).not.toHaveBeenCalled();
    authSession.setAccessToken('next');
    expect(removeItem.mock.calls).toEqual([[CHAT_SESSION_STORAGE_KEY]]);
  });

  it('discards the local chat on sign-out in another tab even after the shared profile is gone', () => {
    const removeItem = vi.fn();
    const localStorage = { getItem: () => null };
    const tab = Object.assign(new EventTarget(), { localStorage, sessionStorage: { removeItem } });
    vi.stubGlobal('window', tab);
    const stop = watchAccountChange(vi.fn());
    tab.dispatchEvent(Object.assign(new Event('storage'), {
      key: 'user', oldValue: '{"username":"first"}', newValue: null, storageArea: localStorage,
    }));
    stop();
    expect(removeItem.mock.calls).toEqual([[CHAT_SESSION_STORAGE_KEY]]);
  });

  it('retires the old profile on a different login but ignores unrelated or cosmetic changes', async () => {
    const storage = {};
    const fake = new EventTarget();
    vi.stubGlobal('window', Object.assign(fake, {localStorage:storage}));
    const retired=vi.fn();
    const dispose=watchAccountChange(retired);
    const signal=(key:string,oldValue:string,newValue:string) => {
      fake.dispatchEvent(Object.assign(new Event('storage'),{key,oldValue,newValue,storageArea:storage}));
    };
    const first=JSON.stringify({username:'cashier'});
    signal('user',first,JSON.stringify({username:'cashier',fullName:'Renamed'}));
    signal('other',first,'{}');
    expect(retired).not.toHaveBeenCalled();
    signal('user',first,JSON.stringify({username:'admin'}));
    expect(retired).toHaveBeenCalledTimes(1);
    await expect(apiClient.get('/api/user/me')).rejects.toThrow('Tài khoản đã đổi');
    dispose();
    signal('user',first,'{}');
    expect(retired).toHaveBeenCalledTimes(1);
  });
});
