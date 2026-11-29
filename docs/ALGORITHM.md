# ATGS Scheduling Algorithm

## Current approach

The scheduler uses Google OR-Tools CP-SAT. It does not rely on a single greedy timetable pass. It first converts curriculum demand into session tasks, builds feasible assignment candidates, then selects exactly one candidate for each task through a constraint model.

The current implementation also supports chunked batch generation. Previously generated chunks are passed as occupied timetable rows to later chunks so shared teachers and rooms remain reserved.

## Input preparation

For each requested batch and subject:

1. Resolve allowed departments from the subject-department mapping. If that mapping is empty, use the batch department as the fallback scope.
2. Find teachers who both belong to an allowed department and list the subject as a specialization.
3. Create one task for each lecture and tutorial session.
4. Convert practical workload into consecutive two- or three-hour blocks. A practical workload that cannot be decomposed into those block sizes is rejected.
5. Generate candidate combinations of eligible teacher, compatible room and valid slot group.

The timetable calendar is Monday through Friday with six one-hour periods:
- 10:30–11:30
- 11:30–12:30
- 12:30–13:30
- 14:30–15:30
- 15:30–16:30
- 16:30–17:30

Lunch is not a schedulable period.

## Decision variables

Let:
- (T) be the set of session tasks.
- (O_t) be the feasible candidate assignments for task (t).
- (x_{t,o} in \{0,1\}) indicate whether candidate (o) is selected for task (t).

Each candidate contains one teacher, one room and a slot group. A practical candidate occupies two or three consecutive periods; a lecture or tutorial candidate occupies one period.

The model requires exactly one candidate per task:

[
\sum_{o \in O_t} x_{t,o} = 1 \quad \forall t \in T
]

## Hard constraints

### 1. Batch, teacher and room collision prevention

For every batch, teacher and room, at most one selected assignment may occupy a given time slot.

[
\sum_{(t,o): r \in R(o,s)} x_{t,o} \leq 1
]

Here (r) is a resource and (R(o,s)) means candidate (o) uses resource (r) in slot (s).

### 2. Teacher eligibility

A candidate teacher must satisfy both:
- Teacher department belongs to the subject's allowed department set.
- Subject appears in the teacher's specialization set.

There is no cross-department or non-specialized fallback in the strict scheduling path.

### 3. One session per batch-subject-day

A batch cannot receive the same subject more than once on a day. A practical block is one session even though it expands to multiple timetable rows.

### 4. Practical restrictions

- Practical blocks occupy exactly two or three consecutive periods.
- A batch receives at most one practical block per day.
- Practical tasks use lab rooms.
- Practical workload must be decomposable into two- and three-hour blocks.

### 5. Daily load

A batch may occupy at most six one-hour periods per day.

### 6. Continuous room allocation

If two classes for the same batch are adjacent in clock time, they must use the same room. A lunch break or another genuine gap breaks adjacency. The rule applies across lecture, tutorial and practical rows.

### 7. Same teacher for a batch-subject

All sessions of a given subject for a given batch use one teacher.

### 8. Existing timetable reservations

Rows outside the requested batch set are loaded as occupied resources. New assignments cannot reuse their teacher-slot or room-slot combinations.

## Objective function

The current CP-SAT model minimizes the sum of candidate scores. Candidate scores include balancing and compatibility terms such as teacher load, room load, day load, gaps, teacher consistency and compatibility with already occupied timetable rows.

These are soft objectives. They must never override the hard constraints above. Optimization weights should be tuned only after correctness tests pass.

## Independent validation

After the solver returns selected candidates and practical blocks are expanded into timetable rows, `TimetableConstraintValidator` checks the generated rows independently. The validator checks:

- valid weekdays and institution periods
- batch, teacher and room slot collisions
- strict department and specialization eligibility
- lab-room compatibility inferred from the assigned room and subject workload
- no more than six occupied periods per batch-day
- one subject session per batch-subject-day
- at most one practical block per batch-day
- practical block length and continuity
- same room across adjacent back-to-back classes

The database uniqueness checks and transaction boundary remain a second line of defense.

**Model limitation:** The current timetable row schema does not persist an explicit session-type field. The independent validator therefore infers practical rows from lab-room assignments. A future schema migration should persist session type explicitly so room-type validation can distinguish every lecture, tutorial and practical without inference.

## Teacher weekly workload policy

A per-teacher weekly maximum in hours is a planned hard constraint, but no numeric default or per-teacher value has been approved. Do not invent a limit. Until the data model and policy are finalized, no weekly-hour cap is claimed as implemented.

## Scalability model

The dominant model size is driven by the number of feasible task candidates:

[
N_{variables} = \sum_{t \in T} |O_t|
]

The model also creates resource-slot, subject-day, practical-day and room-continuity constraints. Candidate generation and the number of possible teacher-room-slot combinations can therefore dominate memory and solve time.

### Measurement required for each benchmark

Record:
- number of batches, subjects and session tasks
- number of feasible candidates and CP-SAT Boolean variables
- number of constraints
- solver status (`OPTIMAL`, `FEASIBLE`, `INFEASIBLE`, `UNKNOWN`)
- wall-clock solve time
- branches and conflicts
- objective value and best bound when available
- total end-to-end generation time
- independent validator result

Do not compare optimization weights or solver settings using solve time alone. A faster run that produces an invalid timetable is a regression.

### Planned optimization sequence

1. Capture baseline candidate and solver metrics.
2. Prune impossible candidates before creating CP-SAT variables.
3. Replace repeated string-key construction with typed resource keys where profiling shows benefit.
4. Reduce duplicate candidate generation and cache reusable eligibility/room/slot lookups.
5. Benchmark chunk size and batch ordering without dropping cross-chunk reservations.
6. Evaluate department/semester decomposition only if shared-teacher and shared-room constraints remain globally protected.
7. Tune CP-SAT worker count and time limit using repeatable datasets.

## Infeasibility diagnostics

The solver must not relax hard constraints to force a timetable. When no feasible solution is found, report the most actionable input problems available: no eligible faculty, no compatible room, invalid practical workload, insufficient valid periods or a resource conflict with already scheduled batches. Distinguish a proven `INFEASIBLE` result from a time-limited `UNKNOWN` result.
