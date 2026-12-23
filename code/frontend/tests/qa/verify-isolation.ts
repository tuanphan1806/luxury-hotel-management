import { qaProject } from './require-isolation';
import { execFileSync } from 'node:child_process';
import assert from 'node:assert/strict';

export default function verifyIsolation() {
  const project = qaProject();
  const [backend, database] = JSON.parse(execFileSync('docker', [
    'inspect', `${project}-backend-1`, `${project}-postgres-1`,
  ], { encoding: 'utf8' }));
  for (const container of [backend, database]) {
    assert.equal(container.Config.Labels['com.docker.compose.project'], project);
    assert.equal(container.State.Health.Status, 'healthy');
    assert.deepEqual(Object.keys(container.NetworkSettings.Networks), [`${project}_qa`]);
  }
  const [network] = JSON.parse(execFileSync('docker', ['network', 'inspect', `${project}_qa`], { encoding: 'utf8' }));
  assert.equal(network.Internal, true, 'QA backend must not reach real providers');
  const env = Object.fromEntries(backend.Config.Env.map((entry: string) => {
    const index = entry.indexOf('=');
    return [entry.slice(0, index), entry.slice(index + 1)];
  }));
  assert.equal(env.DATABASE_URL, 'jdbc:postgresql://postgres:5432/hotel_qa');
  assert.equal(env.SEPAY_WEBHOOK_HMAC_SECRET, process.env.QA_SEPAY_WEBHOOK_SECRET);
  assert.equal(env.SEPAY_WEBHOOK_API_KEY, '', 'QA exercises HMAC mode, not the alternative API-key mode');
  assert.equal(env.MERCHANT_BANK_ACCOUNT_NUMBER, process.env.QA_MERCHANT_BANK_ACCOUNT);
  assert.equal(env.SEPAY_RECONCILIATION_ENABLED, 'false');
  assert.equal(env.GEMINI_API_KEY, '');
  assert.equal(env.VERIFICATION_SENDGRID_API_KEY, '');
  assert.equal(env.APP_UPLOAD_STORAGE, 'local');
  assert.equal(env.PRICING_ENGINE_V2_REQUIRE_QUOTE, 'true');
  assert.equal(database.Mounts.find((mount: { Destination: string }) => mount.Destination === '/var/lib/postgresql/data')?.Name, `${project}_qa-data`);
  assert.deepEqual(backend.HostConfig.PortBindings, {});
  const [proxy] = JSON.parse(execFileSync('docker', ['inspect', `${project}-proxy-1`], { encoding: 'utf8' }));
  assert.equal(proxy.Config.Labels['com.docker.compose.project'], project);
  assert.deepEqual(proxy.HostConfig.PortBindings['8080/tcp'], [{ HostIp: '127.0.0.1', HostPort: '19080' }]);
  // Bind SQL fixtures to the inspected container, even if its name is reused later.
  assert.match(database.Id, /^[0-9a-f]{64}$/);
  process.env.E2E_QA_POSTGRES_ID = database.Id;
  process.env.E2E_ISOLATION_VERIFIED = project;
}
