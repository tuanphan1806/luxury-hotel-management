// IndexedDB serializes read-write transactions across same-origin tabs.
// Store only an opaque owner and a deadline for recovery after a tab closes.
type Lease = { owner: string; expires: number };
const failure = () => new Error('Không thể đồng bộ phiên đăng nhập. Hãy kiểm tra quyền lưu trữ và tải lại trang.');

function openDatabase() {
  return new Promise<IDBDatabase>((resolve, reject) => {
    const request = window.indexedDB.open('hotel-session-lock', 1);
    request.onupgradeneeded = () => request.result.createObjectStore('leases');
    request.onsuccess = () => resolve(request.result);
    request.onerror = request.onblocked = () => reject(failure());
  });
}

function update(db: IDBDatabase, owner: string, release = false) {
  return new Promise<boolean>((resolve, reject) => {
    const transaction = db.transaction('leases', 'readwrite');
    const leases = transaction.objectStore('leases');
    const current = leases.get('rotation');
    let acquired = false;
    current.onsuccess = () => {
      const previous = current.result as Lease | undefined;
      if (release) {
        if (previous?.owner === owner) leases.delete('rotation');
      } else if (!previous || previous.expires <= Date.now() || previous.owner === owner) {
        leases.put({ owner, expires: Date.now() + 30000 }, 'rotation');
        acquired = true;
      }
    };
    transaction.onabort = () => reject(failure());
    transaction.oncomplete = () => resolve(acquired);
  });
}

export async function withDatabaseLock<T>(run: () => Promise<T>) {
  let db: IDBDatabase;
  try { db = await openDatabase(); } catch { throw failure(); }
  const owner = crypto.getRandomValues(new Uint32Array(4)).join('-');
  // Allow an orphaned lease to expire after its tab has closed.
  const deadline = Date.now() + 32000;
  try {
    while (!await update(db, owner)) {
      if (Date.now() >= deadline) throw failure();
      await new Promise(resolve => setTimeout(resolve, 80));
    }
    const renew = setInterval(() => { void update(db, owner).catch(() => clearInterval(renew)); }, 10000);
    try {
      return await run();
    } finally {
      clearInterval(renew);
      // Never turn a committed operation into an apparent failure on cleanup.
      await update(db, owner, true).catch(() => undefined);
    }
  } finally { db.close(); }
}
