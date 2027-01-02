# Isolated runtime verification

Use `compose.qa.yml` for stateful browser/API tests. The ordinary Compose file
uses the developer's persistent PostgreSQL volume and must not be used here.

The QA backend runs the production profile with mandatory pricing quotes, but
has synthetic seeded users, a separate PostgreSQL volume, local upload storage,
test-only signing/encryption keys, and no email, Gemini, or SePay credentials.
Its only Docker network is internal, so it cannot call external providers.
A fixed Nginx proxy publishes only `127.0.0.1:19080`; backend and database remain
on the internal network. This also supports Docker Desktop, which does not
publish ports directly from a container attached only to an internal network.

From the repository root:

```powershell
docker compose -f compose.qa.yml up -d --build --wait --wait-timeout 240
cd code/frontend
node node_modules/@playwright/test/cli.js test --config=playwright.qa.config.ts
cd ../..
powershell -ExecutionPolicy Bypass -File scripts/verify-qa-restore.ps1
```

The Playwright setup inspects the live containers, datasource, volume, network,
test provider configuration, and loopback binding before any mutating test.
These specs intentionally refuse the general Playwright configuration. The QA
frontend on port 13000 must not already be running; the runner starts its own
instance with the isolated backend URL. Tests execute serially because privileged
accounts allow only one active device session.

Coverage includes role/session boundaries, catalog/media ownership, walk-in,
fee replacement, cash settlement, immutable invoice, checkout replay, 50%/100%
online payment, capacity hold competition, HMAC rejection/replay, underpayment,
overpayment, and outgoing refund events. SePay events are synthetic, not real
bank transfers. Keep human operator sign-off and real-provider evidence separate.

The restore script stops only the QA backend, exports the synthetic database,
restores into a uniquely named temporary database, compares every public table's
row count and sorted row digest, and runs post-cutover constraint/sequence checks.
It removes only its temporary restore database and restarts the QA backend.
Evidence and the synthetic dump go to `output/isolated-qa-2026-09-25/`.
This is not a backup of Neon or measured production RPO/RTO.

After recording evidence, remove only the disposable QA stack:

```powershell
docker compose -f compose.qa.yml down --volumes
```

Never run that cleanup against `compose.yml`. Repeat from a fresh QA volume for
an independent run; financial fixtures are deliberately retained until cleanup.

## Verify the Render Free memory budget

Use a fresh QA project with an unused three-digit suffix and free loopback ports
19080 and 13000. Run this variant instead of the default startup above. The
override reads only the listed runtime settings from `render.yaml`. It keeps the
synthetic database, provider settings and network isolation in `compose.qa.yml`,
limits backend RAM and combined RAM plus swap to 512 MiB, and uses one local CPU.
It rejects enabled reconciliation. This does not update the live Render service.

```powershell
$env:E2E_QA_PROJECT = 'hotel-isolated-qa-731'
$budget = python -B scripts/render-free-qa.py
if ($LASTEXITCODE -ne 0 -or !$budget) { throw 'Check the Render QA settings' }
$budget | docker compose -p $env:E2E_QA_PROJECT -f compose.qa.yml -f - up -d --build --wait --wait-timeout 240
if ($LASTEXITCODE -ne 0) { throw 'Isolated QA did not start' }
Set-Location code/frontend
node node_modules/@playwright/test/cli.js test --config=playwright.qa.config.ts authenticated-access.spec.ts group-room-checkout.spec.ts management-crud.spec.ts reservation-runtime.spec.ts sepay-online-runtime.spec.ts
if ($LASTEXITCODE -ne 0) { throw 'Check the QA runtime and browser results' }
node node_modules/@playwright/test/cli.js test --config=playwright.qa.config.ts room-folio-exceptions.spec.ts --grep 'BAA baseline control|BAA Q7 stops|BAA final revalidates|Desk R20 a late transfer|Desk R07 replacing an outside refund|Desk R05 first refund|Desk R01 consent|legacy discounted stay'
Set-Location ../..
```

Keep the same JVM running across both suites and parallel 6000 × 4000 progressive
JPEG 4:4:4 uploads. Check the backend start time, JVM logs, readiness during
uploads, memory usage and balanced journal entries. A restart or any Metaspace
error fails this check even if the final health probe succeeds. Use the same
project name and Compose files when inspecting or removing this disposable stack.

For the dashboard race test, open a local QA page in a fresh Vietnamese
Playwright CLI session and run `playwright-cli run-code --filename=scripts/dashboard-qa.js`
from the repository root. The script stubs API calls in that tab. It checks
delayed responses, partial failures, recovery and refresh ordering. Verify real
account permissions separately with the isolated runtime suites above.
