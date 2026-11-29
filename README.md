# University Timetable System (STMS)

Monorepo for scheduling and managing university timetables: Spring Boot API + React admin UI.

## Repository layout

```
minor_project/
├── backend/          # Spring Boot REST API (port 8081)
├── frontend/         # React + Vite SPA (port 5173)
├── database/         # MySQL schema dump (reference / seed)
├── docs/             # Architecture notes
└── scripts/          # Local dev helpers (run-dev.bat)
```

### Backend (`backend/`)

Java package layout by domain (not a single `models` folder):

| Package | Responsibility |
|---------|----------------|
| `com.backend.auth` | Users, JWT, login/signup |
| `com.backend.config` | Security, CORS |
| `com.backend.common.exception` | API errors, `@RestControllerAdvice` |
| `com.backend.department` | Departments |
| `com.backend.batch` | Student batches |
| `com.backend.subject` | Subjects |
| `com.backend.teacher` | Teachers |
| `com.backend.room` | Rooms / labs |
| `com.backend.timeslot` | Time slots |
| `com.backend.timetable` | Timetable CRUD |
| `com.backend.scheduling` | Auto-generation (`GenerationService`) |

### Frontend (`frontend/src/`)

| Path | Responsibility |
|------|----------------|
| `app/` | Routes and auth guard |
| `features/*/` | One folder per screen/domain; `api/` holds HTTP clients |
| `shared/` | UI kit, axios client, hooks |

## Prerequisites

- Java 25+, Maven (wrapper included)
- Node.js 20+, npm
- MySQL 8+

## Quick start

1. Create database `minor_project` (or set `DB_NAME`).
2. Configure environment variables before starting the backend. `DB_USER`, `DB_PASSWORD`, and `JWT_SECRET` are required; there are no committed credential fallbacks.

   - `DB_HOST`, `DB_PORT`, `DB_NAME` (default to localhost:3306/minor_project)
   - `DB_USER`, `DB_PASSWORD` (required; use a dedicated least-privilege database account)
   - `JWT_SECRET` (required; Base64-encoded random key of at least 32 bytes)
   - `JWT_EXPIRATION_MS` (defaults to 24 hours)
   - `AUTH_COOKIE_SECURE`, `AUTH_COOKIE_SAME_SITE` (production defaults: `true`, `None`)
   - `CSRF_COOKIE_SECURE`, `CSRF_COOKIE_SAME_SITE` (production defaults: `true`, `None`)
   - `APP_TIMETABLE_MAX_GENERATION_MS` (timetable generation timeout)

   Generate a new signing key; do not reuse the key previously committed to this repository:

   ```sh
   export JWT_SECRET="$(openssl rand -base64 32)"
   ```

   For local HTTP development only, set both auth and CSRF cookies to non-secure Lax cookies:
   `AUTH_COOKIE_SECURE=false`, `AUTH_COOKIE_SAME_SITE=Lax`,
   `CSRF_COOKIE_SECURE=false`, and `CSRF_COOKIE_SAME_SITE=Lax`.
   Never use these local settings in production.

   The SPA fetches `GET /api/auth/csrf` before sending a state-changing request and
   includes the returned token in `X-XSRF-TOKEN`. Other API clients must do the same.
   Public signup always creates a `STUDENT`; privileged roles must be provisioned
   through a trusted administrative process. API write operations require `ROLE_ADMIN`.

3. From repo root:

   ```bat
   run.bat
   ```

   Or: `scripts\run-dev.bat`

4. Copy `frontend/.env.example` to `frontend/.env.local` if you need a custom API URL.

5. Open http://localhost:5173 — API at http://localhost:8081/api

### Main routes

| Path | Purpose |
|------|---------|
| `/departments` | Department CRUD |
| `/teachers` | Faculty per department |
| `/batches` | Batches per department |
| `/subjects` | Subjects |
| `/rooms` | Rooms and labs |
| `/timeslots` | Time slots |
| `/timetable` | View and auto-generate timetables |

## Develop separately

```bat
cd backend && mvnw spring-boot:run
cd frontend && npm install && npm run dev
```

## Database

- JPA `ddl-auto=update` applies schema at runtime in dev.
- `database/schema.sql` is a reference dump; prefer migrations for production.


## Scheduling development and validation

Run backend tests:

```sh
cd backend
mvn test
```

Run the frontend production build:

```sh
cd frontend
npm ci
npm run build
```

The GitHub Actions workflow runs both checks on scheduling branches and pull requests.

Before loading or benchmarking institutional scheduling data, run the read-only source-data audit in `database/audit_scheduling_data.sql`. The checked-in reference dump is incomplete for institution-scale acceptance; it currently contains six departments and twelve batches, not all thirteen departments.

Scheduling design references:
- [Architecture and generation flow](docs/ARCHITECTURE.md)
- [CP-SAT algorithm, constraints and scalability plan](docs/ALGORITHM.md)
