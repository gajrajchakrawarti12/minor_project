# ATGS Architecture

## System context

```mermaid
flowchart LR
  User[Department administrator] --> SPA[React + Vite SPA]
  SPA -->|HTTPS REST requests| API[Spring Boot API]
  API --> Auth[Spring Security + JWT cookie + CSRF]
  API --> Domain[Domain services]
  Domain --> DB[(MySQL)]
  Domain --> Scheduler[GenerationService]
  Scheduler --> Prep[Source-data validation and candidate generation]
  Prep --> Model[OR-Tools CP-SAT model]
  Model --> Solver[CP-SAT solver]
  Solver --> Validator[Independent timetable validator]
  Validator -->|valid only| DB
  Validator -->|violations| Error[Structured validation error]
```

## Backend layering

Each domain package owns its vertical slice:

- **Web:** `*Controller` — REST endpoints under `/api/...`
- **Service:** business rules and orchestration
- **Persistence:** `*Entity`, `*Repository` (Spring Data JPA)
- **DTOs:** `*RequestModel`, `*ResponseModel`

Cross-cutting code:

- `config` — Spring Security and CSRF configuration
- `auth` — users, authentication and JWT handling
- `common.exception` — consistent API error responses
- `scheduling` — input preparation, CP-SAT model construction and independent validation

## Timetable generation flow

```mermaid
sequenceDiagram
  participant C as React client
  participant T as TimetableController
  participant G as GenerationService
  participant D as MySQL repositories
  participant P as Candidate preparation
  participant S as OR-Tools CP-SAT
  participant V as TimetableConstraintValidator

  C->>T: Generate timetable(batchIds)
  T->>G: generateTimetable(request)
  G->>D: Load batches, subjects, teachers, rooms, slots
  G->>G: Validate calendar and basic feasibility
  G->>D: Read existing rows and reserve their resources
  G->>P: Build session tasks and feasible candidates
  P-->>G: Candidate options per task
  G->>S: Build and solve CP-SAT model
  S-->>G: Selected assignment options
  G->>G: Expand practical blocks into slot rows
  G->>V: Validate generated rows independently
  alt No violations
    V-->>G: Empty violation list
    G->>D: Persist timetable rows
    G-->>C: Generated timetable
  else Violations found
    V-->>G: Violation descriptions
    G-->>C: Validation error; no generated rows persisted
  end
```

## Scheduling package

| File | Responsibility |
|---|---|
| `GenerationService.java` | Orchestration, task preparation, CP-SAT model creation, persistence |
| `SchedulingConstants.java` | Hard limits, day order and optimization weights |
| `SchedulingModels.java` | Candidate and slot-group records |
| `SchedulingState.java` | Resource occupancy state used while preparing candidates |
| `SessionTask.java` | One lecture, tutorial or practical block to schedule |
| `SearchBudget.java` | Search budget for legacy search paths |
| `TimetableConstraintValidator.java` | Independent post-solve validation of generated rows |

## Frontend

Feature-first structure: each route maps to a `features/<name>/` module. HTTP calls use `shared/api/client.ts` (Axios with cookie credentials and CSRF handling).

Authentication state is managed by `features/auth/authContext.ts` and `app/ProtectedRoutes.tsx`.

## Transaction and persistence boundary

The generation operation is transactional. Existing rows for the requested batches are removed inside the transaction, candidate assignments are solved against the remaining timetable rows, and generated rows are persisted only after collision checks and independent validation pass. A validation exception rolls the transaction back.

The independent validator inspects resulting entity data. It does not inspect CP-SAT variables or call model-building helpers.

## Known data limitation

The checked-in SQL seed currently contains six departments and twelve batches, not the required thirteen-department institutional dataset. The 13-department acceptance run is blocked until the authoritative department, batch, subject, faculty-specialization, room and availability data is supplied and loaded. Do not manufacture records to make the count appear complete.

## Next architecture improvements

- Separate CP-SAT model construction from orchestration in `GenerationService`.
- Add a schema migration system before introducing more persisted scheduling metadata.
- Persist an explicit session type on timetable rows; the validator currently infers practical rows from lab-room assignments.
