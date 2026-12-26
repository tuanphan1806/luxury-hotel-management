# Luxury Hotel Management

[![Production gates](https://github.com/tuanphan1806/luxury-hotel-management/actions/workflows/ci.yml/badge.svg)](https://github.com/tuanphan1806/luxury-hotel-management/actions/workflows/ci.yml)

A full-stack hotel reservation and operations platform with multi-room bookings, room holds, SePay QR payments, automated reconciliation, refunds, check-in/check-out workflows, immutable audit trails, and role-based dashboards.

## Architecture

| Layer | Technology |
| --- | --- |
| Guest and operations UI | Next.js 15, React 19, TypeScript, Tailwind CSS |
| Backend API | Java 17, Spring Boot 3.5, Spring Security, JPA |
| Database | PostgreSQL 16, Flyway migrations |
| Payments | SePay incoming/outgoing webhooks and reconciliation |
| Media | Cloudinary with local/S3-compatible storage adapters |
| Delivery | GitHub Actions, Vercel, Render, Neon |

## Core workflows

- Book multiple room types and quantities in one reservation.
- Create a `RoomHold` only when a deposit QR is issued.
- Pay a 50% deposit or the full reservation amount through SePay QR.
- Protect payment mutations with idempotency keys and webhook replay checks.
- Match incoming and outgoing bank transfers to the payment/refund ledger.
- Assign concrete rooms by room type during check-in without double assignment.
- Reconcile all charges and payments before checkout.
- Handle bank and cash refunds through a single completion boundary.
- Record high-risk staff/admin actions in an append-only audit trail.

## Repository layout

```text
.
|-- code/
|   |-- backend/       Spring Boot API, Flyway migrations and tests
|   `-- frontend/      Next.js guest site and operations dashboard
|-- docs/              Architecture, payment platform and deployment notes
|-- .github/workflows/ CI production gates
|-- compose.yml        Complete local stack: PostgreSQL, backend and frontend
`-- render.yaml        Render backend blueprint
```

## Local development

Prerequisites:

- Java 17+
- Docker Desktop
- Node.js 22 or 24
- pnpm 11

### Configure a fresh local installation

Run the following PowerShell commands from the repository root (`Ma-nguon` in
the handoff ZIP). They create missing configuration files and leave existing
files untouched. **If you are reusing a database, restore its original backend
configuration first.** A new refund key cannot decrypt existing refund data.
Never commit these files or use production secrets for a local demo.

```powershell
if (-not (Test-Path -LiteralPath code/backend/.env)) {
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $settings = Get-Content code/backend/.env.example -Encoding UTF8 | ForEach-Object {
            if ($_ -match '^(JWT_ACCESS_KEY|JWT_REFRESH_KEY|REFUND_DATA_ENCRYPTION_KEY)=$') {
                $bytes = [byte[]]::new(32)
                $rng.GetBytes($bytes)
                "$($Matches[1])=$([Convert]::ToBase64String($bytes))"
            } else {
                $_
            }
        }
        $settings | Out-File code/backend/.env -Encoding utf8 -NoClobber
    } finally {
        $rng.Dispose()
    }
}
if (-not (Test-Path -LiteralPath code/frontend/.env.local)) {
    Copy-Item code/frontend/.env.example code/frontend/.env.local
}
```

If you previously copied the blank template, fill the three empty fields in
`code/backend/.env` before starting. Use independent Base64 values for
`JWT_ACCESS_KEY` and `JWT_REFRESH_KEY` (at least 32 random bytes each) and a
dedicated `REFUND_DATA_ENCRYPTION_KEY` (exactly 32 random bytes). Keep these
values stable across restarts.

### Start the local stack

```powershell
docker compose up -d --build --wait
docker compose ps
```

Docker Desktop will show one `luxury-hotel-management` project containing
`postgres`, `backend`, and `frontend`. The frontend runs at
`http://localhost:3000`; the backend runs at `http://localhost:8080`; PostgreSQL
is exposed at `localhost:5433`.

Follow startup or shutdown without deleting database data:

```powershell
docker compose logs -f backend frontend
docker compose down
```

### Existing local upload volume

New volumes inherit the permissions of `/app/storage` in the backend image.
If an older installation reports `Upload directory is not writable: /app/storage`
with `APP_UPLOAD_STORAGE=local`, check the mount as the application user.

```powershell
docker compose run --rm --no-deps --entrypoint sh backend -c 'id && ls -ld /app/storage && test -w /app/storage'
```

Only if the default local volume is owned by root and the write check fails,
back up the volume and run this one-time repair. It changes only the mount
directory owner and leaves the files inside untouched. The application
continues to run as `hotel`. Do not delete the volume.

```powershell
docker compose run --rm --no-deps --user 0:0 --entrypoint chown backend hotel:hotel /app/storage
docker compose up -d --wait
```

### Development with hot reload

For source-level development with hot reload, start only PostgreSQL with
`docker compose up -d postgres`, then run Spring Boot and Next.js from their
respective `code/backend` and `code/frontend` directories.

The logical `postgres-data` volume intentionally reuses the legacy physical
volume `backend_postgres-data` so an existing local database is not replaced.
Docker Compose may therefore warn that the volume was created by the older
`backend` project; this is a compatibility notice, not a migration failure.
Never delete or rename that volume merely to silence the warning. The clean
database gate is the isolated PostgreSQL 16 Testcontainers profile:

```powershell
Set-Location code/backend
.\mvnw.cmd -Ppostgres-migration-test verify
```

Demo users are available only when the development seed flags are enabled.
Set `APP_SEED_DEMO_SCENARIOS_ENABLED=true` in `code/backend/.env` to create an
idempotent local reservation/accounting dataset after master data and demo
users. The dataset includes completed stays across several weeks and months,
payments, refunds, immutable invoices, balanced journal entries and cash-shift
movements, plus 60 verified guest reviews: 10 reviews for each of the six
canonical room types. Production configuration and `render.yaml` keep this flag disabled.
See [the business-reporting demo data notes](docs/business-reporting/README.md#10-local-demo-accounting-data).

## Verification

Backend unit and integration tests:

```powershell
Set-Location code/backend
.\mvnw.cmd test
```

PostgreSQL migration and concurrency gates:

```powershell
.\mvnw.cmd -Ppostgres-migration-test verify
```

Frontend quality gates:

```powershell
Set-Location ../frontend
pnpm run lint
pnpm run build
```

The same gates run automatically in GitHub Actions for pushes and pull requests involving `develop` or `main`. Pull requests also validate the permitted promotion path.

## Git workflow

The repository uses two long-lived branches:

- `develop` integrates short-lived `feature/*`, `fix/*`, and maintenance branches.
- `main` contains only releases approved for the live production environment.

Normal changes move through `feature/* -> develop -> main`. Urgent live fixes use `hotfix/*` from `main` and must be merged into both `main` and `develop`. See [CONTRIBUTING.md](CONTRIBUTING.md) for naming, pull-request, verification, release, and rollback rules.

## Deployment

The free-tier reference topology is:

- Frontend: Vercel
- Backend: Render (Docker)
- Database: Neon PostgreSQL 16 in Singapore
- Media: Cloudinary

Configure development/UAT and staging validation from `develop`; deploy the live environment only from `main` or a release tag created from `main`. Preview deployments may be created for pull requests, but must never use production credentials.

Follow [the production deployment runbook](docs/deployment/PRODUCTION_DEPLOYMENT.md) for environment variables, bootstrapping, SePay webhook configuration, health checks, and rollback.

> Render Free can sleep while idle. It is suitable for demos and UAT, but a continuously available paid backend is required before accepting real production payments.

## Security

- Never commit `.env`, database credentials, provider secrets, private keys, or webhook secrets.
- Rotate any credential exposed in chat, logs, screenshots, or Git history before deployment.
- Keep demo seeding disabled in production.
- Use a unique SePay HMAC secret and verify both timestamp tolerance and replay protection.
- Restrict audit and override endpoints to their documented roles.

## Documentation

- [Production deployment](docs/deployment/PRODUCTION_DEPLOYMENT.md)
- [Payment platform](docs/payment-platform/)
- [Business reporting and local accounting fixtures](docs/business-reporting/)
- [Database ERD](docs/DB-ERD/)
- [API summary](API_SUMMARY.md)

This repository is maintained as an academic and portfolio project. No open-source license is granted unless a license file is added explicitly.
