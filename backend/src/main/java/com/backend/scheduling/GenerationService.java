package com.backend.scheduling;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.time.LocalTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.ortools.Loader;
import com.google.ortools.sat.BoolVar;
import com.google.ortools.sat.CpModel;
import com.google.ortools.sat.CpSolver;
import com.google.ortools.sat.CpSolverStatus;
import com.google.ortools.sat.LinearExpr;

import com.backend.common.exception.InvalidRequestException;
import com.backend.batch.BatchEntity;
import com.backend.batch.BatchRepository;
import com.backend.department.DepartmentEntity;
import com.backend.department.DepartmentRepository;
import com.backend.room.RoomEntity;
import com.backend.room.RoomRepository;
import com.backend.subject.SubjectEntity;
import com.backend.teacher.TeacherEntity;
import com.backend.teacher.TeacherRepository;
import com.backend.timeslot.TimeSlotEntity;
import com.backend.timeslot.TimeSlotRepository;
import com.backend.timetable.TimetableAutoGenerateRequestModel;
import com.backend.timetable.TimetableEntity;
import com.backend.timetable.TimetableRepository;
import com.backend.timetable.TimetableResponseModel;
import com.backend.common.exception.TimetableGenerationTimeoutException;

import static com.backend.scheduling.SchedulingConstants.*;

@Service
public class GenerationService {

    private static final Logger log = LoggerFactory.getLogger(GenerationService.class);
    private static final Map<Long, ReentrantLock> BATCH_LOCKS = new ConcurrentHashMap<>();

    @Autowired
    private BatchRepository batchRepository;
    @Autowired
    private DepartmentRepository departmentRepository;
    @Autowired
    private TimeSlotRepository timeSlotRepository;
    @Autowired
    private TeacherRepository teacherRepository;
    @Autowired
    private TimetableRepository timetableRepository;
    @Autowired
    private RoomRepository roomRepository;

    @Value("${app.timetable.max-generation-ms:90000}")
    private long maxGenerationMs;

    // ================= MAIN METHOD =================

    @Transactional
    public List<TimetableResponseModel> generateTimetable(TimetableAutoGenerateRequestModel request) {

        List<ReentrantLock> acquiredLocks = lockBatches(request.getBatchIds());

        try {
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxGenerationMs);

            List<BatchEntity> batches = batchRepository.findAllById(request.getBatchIds());
            List<TimeSlotEntity> slots = sortTimeSlots(timeSlotRepository.findAll());
            List<RoomEntity> rooms = roomRepository.findAll();

            if (batches.isEmpty()) {
                throw new InvalidRequestException("No matching batches found for timetable generation.");
            }
            if (slots.isEmpty()) {
                throw new InvalidRequestException("No time slots available. Please add time slots before generating.");
            }
            if (rooms.isEmpty()) {
                throw new InvalidRequestException("No rooms available. Please add classrooms and labs before generating.");
            }

            validateDaySessionFeasibility(batches, slots);

            timetableRepository.deleteByBatch_IdIn(request.getBatchIds());
            timetableRepository.flush();
            List<TimetableEntity> existingTimetables = timetableRepository.findAll();

            List<TimetableEntity> generated = generateTimetableEntities(
                    batches,
                    rooms,
                    slots,
                    existingTimetables,
                    deadlineNanos);
            if (generated == null || generated.isEmpty()) {
                throw new InvalidRequestException(
                        "Unable to generate timetable: no schedulable sessions were found for the selected batches.");
            }

            validateGeneratedUniqueness(generated, existingTimetables);

            return timetableRepository.saveAllAndFlush(generated)
                    .stream()
                    .map(this::toResponse)
                    .toList();
        } catch (DataIntegrityViolationException ex) {
            throw new InvalidRequestException(
                    "Timetable generation conflict detected. Concurrent updates likely modified teacher or room slots. Please retry.");
        } finally {
            unlockBatches(acquiredLocks);
        }
    }

    public List<TimetableEntity> generateTimetableEntities(
            List<BatchEntity> batches,
            List<RoomEntity> rooms,
            List<TimeSlotEntity> sortedSlots) {

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxGenerationMs);
        return generateTimetableEntities(batches, rooms, sortedSlots, List.of(), deadlineNanos);
    }

    private List<TimetableEntity> generateTimetableEntities(
            List<BatchEntity> batches,
            List<RoomEntity> rooms,
            List<TimeSlotEntity> sortedSlots,
            List<TimetableEntity> existingTimetables,
            long deadlineNanos) {

        if (batches.size() >= CHUNKED_GENERATION_THRESHOLD) {
            String initialFailureReason = null;
            if (batches.size() < SINGLE_BATCH_CHUNK_THRESHOLD) {
                long globalDeadlineNanos = computeGlobalAttemptDeadline(deadlineNanos);
                log.info("Attempting global CP-SAT solve for {} batches before chunking fallback", batches.size());
                SolveResult globalResult = generateTimetableEntitiesForBatchGroup(
                        batches,
                        rooms,
                        sortedSlots,
                        existingTimetables,
                        globalDeadlineNanos,
                        0,
                        MAX_GLOBAL_CANDIDATE_OPTIONS);
                if (globalResult.succeeded()) {
                    return globalResult.entries();
                }
                initialFailureReason = globalResult.failureReason();
                log.warn("Global CP-SAT solve skipped/failed for {} batches ({}); falling back to conflict-first chunked retries",
                        batches.size(), initialFailureReason);
            } else {
                log.info("Skipping global CP-SAT solve for {} batches (>= {}); starting conflict-first chunked solving",
                        batches.size(), SINGLE_BATCH_CHUNK_THRESHOLD);
            }

            return generateTimetableEntitiesChunked(
                    batches,
                    rooms,
                    sortedSlots,
                    existingTimetables,
                    deadlineNanos,
                    initialFailureReason);
        }

        return generateTimetableEntitiesDirectWithRetry(
                batches,
                rooms,
                sortedSlots,
                existingTimetables,
                deadlineNanos);
    }

    private long computeGlobalAttemptDeadline(long deadlineNanos) {
        long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
        long fractionalNanos = (long) (remainingNanos * GLOBAL_SOLVE_BUDGET_FRACTION);
        long capNanos = TimeUnit.MILLISECONDS.toNanos(MAX_GLOBAL_SOLVE_MS);
        long budgetNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(500L), Math.min(fractionalNanos, capNanos));
        return Math.min(deadlineNanos, System.nanoTime() + budgetNanos);
    }

    private long computeChunkDeadline(long deadlineNanos, int remainingChunks) {
        long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
        long fairShareNanos = remainingNanos / Math.max(1, remainingChunks);
        long maxChunkNanos = TimeUnit.SECONDS.toNanos(12L);
        long minChunkNanos = TimeUnit.SECONDS.toNanos(3L);
        long budgetNanos = Math.min(maxChunkNanos, Math.max(minChunkNanos, fairShareNanos));
        return Math.min(deadlineNanos, System.nanoTime() + budgetNanos);
    }

    private List<TimetableEntity> generateTimetableEntitiesDirectWithRetry(
            List<BatchEntity> batches,
            List<RoomEntity> rooms,
            List<TimeSlotEntity> sortedSlots,
            List<TimetableEntity> existingTimetables,
            long deadlineNanos) {

        String lastReason = "no feasible assignment found";
        for (int attempt = 1; attempt <= MAX_DIRECT_SOLVE_RETRY_ATTEMPTS; attempt++) {
            if (shouldStop(deadlineNanos)) {
                throwGenerationTimeout();
            }

            List<BatchEntity> orderedBatches = attempt == 1
                    ? batches
                    : orderBatchesForGeneration(batches, attempt, Set.of());
            SolveResult result = generateTimetableEntitiesForBatchGroup(
                    orderedBatches,
                    rooms,
                    sortedSlots,
                    existingTimetables,
                    deadlineNanos,
                    attempt - 1,
                    Integer.MAX_VALUE);
            if (result.succeeded()) {
                return result.entries();
            }

            lastReason = result.failureReason() != null ? result.failureReason() : lastReason;
            log.warn("Direct CP-SAT attempt {}/{} failed for batches {}: {}",
                    attempt, MAX_DIRECT_SOLVE_RETRY_ATTEMPTS, formatBatchNames(orderedBatches), lastReason);
        }

        throw new InvalidRequestException(
                "Unable to generate timetable for batches " + formatBatchNames(batches) + ": " + lastReason);
    }

    private List<TimetableEntity> generateTimetableEntitiesChunked(
            List<BatchEntity> batches,
            List<RoomEntity> rooms,
            List<TimeSlotEntity> sortedSlots,
            List<TimetableEntity> existingTimetables,
            long deadlineNanos,
            String initialFailureReason) {

        int baseChunkSize = resolveBatchChunkSize(batches.size());
        List<BatchEntity> lastFailedChunk = List.of();
        Set<Long> prioritizedBatchIds = new LinkedHashSet<>();
        String lastFailureReason = initialFailureReason;

        for (int orderAttempt = 1; orderAttempt <= MAX_CHUNK_ORDER_ATTEMPTS; orderAttempt++) {
            if (shouldStop(deadlineNanos)) {
                throwGenerationTimeout();
            }

            int chunkSize = resolveChunkSizeForOrderAttempt(baseChunkSize, orderAttempt);
            List<BatchEntity> orderedBatches = orderBatchesForGeneration(batches, orderAttempt, prioritizedBatchIds);

            List<TimetableEntity> generatedAll = new ArrayList<>();
            List<TimetableEntity> seededExisting = new ArrayList<>(existingTimetables);
            List<BatchEntity> failedChunk = List.of();

            int chunkIndex = 0;
            int totalChunks = (orderedBatches.size() + chunkSize - 1) / chunkSize;
            for (int startIndex = 0; startIndex < orderedBatches.size(); startIndex += chunkSize) {
                if (shouldStop(deadlineNanos)) {
                    throwGenerationTimeout();
                }

                chunkIndex++;
                int endIndex = Math.min(startIndex + chunkSize, orderedBatches.size());
                List<BatchEntity> chunkBatches = orderedBatches.subList(startIndex, endIndex);
                int seed = orderAttempt * 100 + chunkIndex;
                int remainingChunks = Math.max(1, totalChunks - chunkIndex + 1);
                long chunkDeadlineNanos = computeChunkDeadline(deadlineNanos, remainingChunks);

                SolveResult chunkResult = generateTimetableEntitiesForBatchGroup(
                        chunkBatches,
                        rooms,
                        sortedSlots,
                        seededExisting,
                        chunkDeadlineNanos,
                        seed,
                        Integer.MAX_VALUE);

                if (!chunkResult.succeeded()) {
                    failedChunk = List.copyOf(chunkBatches);
                    lastFailureReason = chunkResult.failureReason() != null
                            ? chunkResult.failureReason()
                            : "no feasible assignment found";
                    log.warn("Chunked attempt {}/{} failed on chunk {}: {}",
                            orderAttempt, MAX_CHUNK_ORDER_ATTEMPTS, formatBatchNames(failedChunk), lastFailureReason);
                    // Conflict-first retry: schedule the failing batches earlier in the next pass.
                    Set<Long> nextPriority = new LinkedHashSet<>();
                    for (BatchEntity failed : failedChunk) {
                        if (failed.getId() != null) {
                            nextPriority.add(failed.getId());
                        }
                    }
                    nextPriority.addAll(prioritizedBatchIds);
                    prioritizedBatchIds = nextPriority;
                    break;
                }

                generatedAll.addAll(chunkResult.entries());
                seededExisting.addAll(chunkResult.entries());
            }

            if (failedChunk.isEmpty()) {
                return generatedAll;
            }

            lastFailedChunk = failedChunk;
        }

        String failedGroup = lastFailedChunk.isEmpty() ? "[unknown]" : formatBatchNames(lastFailedChunk);
        String detail = (lastFailureReason == null || lastFailureReason.isBlank())
                ? "Try fewer batches or reduce weekly load for these batches."
                : lastFailureReason;
        throw new InvalidRequestException(
                "Unable to generate timetable for batch group " + failedGroup
                        + " after trying global solve and " + MAX_CHUNK_ORDER_ATTEMPTS
                        + " conflict-first chunked orders. Last reason: " + detail);
    }

    private int resolveBatchChunkSize(int totalBatches) {
        if (totalBatches >= SINGLE_BATCH_CHUNK_THRESHOLD) {
            return 1;
        }
        if (totalBatches >= MEDIUM_BATCH_CHUNK_THRESHOLD) {
            return 2;
        }
        return 3;
    }

    private int resolveChunkSizeForOrderAttempt(int baseChunkSize, int orderAttempt) {
        if (orderAttempt <= 2) {
            return baseChunkSize;
        }
        return Math.min(baseChunkSize + 1, 2);
    }

    private List<BatchEntity> orderBatchesForGeneration(
            List<BatchEntity> batches,
            int orderAttempt,
            Set<Long> prioritizedBatchIds) {
        List<BatchEntity> ordered = new ArrayList<>(batches);

        Comparator<BatchEntity> idComparator = (orderAttempt % 2 == 0)
                ? Comparator.comparing(BatchEntity::getId, Comparator.reverseOrder())
                : Comparator.comparing(BatchEntity::getId);

        ordered.sort(Comparator
                .comparing((BatchEntity batch) -> !prioritizedBatchIds.contains(batch.getId()))
                .thenComparing(Comparator.comparingInt(this::estimateBatchDemand).reversed())
                .thenComparing(idComparator));

        if (!ordered.isEmpty() && prioritizedBatchIds.isEmpty()) {
            int rotation = ((orderAttempt - 1) / 2) % ordered.size();
            if (rotation > 0) {
                Collections.rotate(ordered, rotation);
            }
        }

        return ordered;
    }

    private int estimateBatchDemand(BatchEntity batch) {
        int demand = 0;
        for (SubjectEntity subject : batch.getSubject()) {
            int lectureCount = safe(subject.getLecture());
            int tutorialCount = safe(subject.getTutorial());
            int practicalCount = safe(subject.getPractical());
            PracticalPlan practicalPlan = buildPracticalPlan(practicalCount);
            demand += lectureCount + tutorialCount + practicalCount + practicalPlan.sessionCount();
        }
        return demand;
    }

    private String formatBatchNames(List<BatchEntity> batches) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < batches.size(); i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(batches.get(i).getName());
        }
        builder.append("]");
        return builder.toString();
    }

    private SolveResult generateTimetableEntitiesForBatchGroup(
            List<BatchEntity> batches,
            List<RoomEntity> rooms,
            List<TimeSlotEntity> sortedSlots,
            List<TimetableEntity> existingTimetables,
            long deadlineNanos,
            int randomSeed,
            int maxCandidateOptions) {

        if (shouldStop(deadlineNanos)) {
            return SolveResult.failure("time budget exhausted before building tasks for batches "
                    + formatBatchNames(batches));
        }

        PrecomputedSlots precomputedSlots = initializeSlotPrecomputation(sortedSlots, rooms);
        List<SessionTask> baseTasks = buildTasks(batches, precomputedSlots);
        if (baseTasks.isEmpty()) {
            return SolveResult.success(List.of());
        }
        validateDepartmentResourceFeasibility(baseTasks, precomputedSlots);

        if (shouldStop(deadlineNanos)) {
            return SolveResult.failure("time budget exhausted before solving batches "
                    + formatBatchNames(batches));
        }

        return solveWithCpSat(baseTasks, existingTimetables, precomputedSlots, sortedSlots.size(), deadlineNanos,
                randomSeed, maxCandidateOptions);
    }

    // ================= TASK BUILDER =================

    private List<SessionTask> buildTasks(List<BatchEntity> batches, PrecomputedSlots precomputedSlots) {
        List<SessionTask> tasks = new ArrayList<>();
        Map<Long, List<TeacherEntity>> teachersBySubjectId = new HashMap<>();
        Map<String, List<TeacherEntity>> fallbackTeachersByDepartments = new HashMap<>();
        Map<String, Set<Long>> permittedCrossDeptCache = new HashMap<>();
        Map<Long, List<RoomEntity>> practicalRoomsByBatchSubject = new HashMap<>();

        for (BatchEntity batch : batches) {
            for (SubjectEntity subject : batch.getSubject()) {
                Set<Long> allowedDepartmentIds = resolveAllowedDepartmentIds(batch, subject);
                String departmentKey = departmentCacheKey(allowedDepartmentIds);
                Set<Long> permittedCrossDepartmentIds = permittedCrossDeptCache.computeIfAbsent(
                        departmentKey,
                        ignored -> resolvePermittedTeacherDepartmentIds(batch, subject, allowedDepartmentIds));

                List<TeacherEntity> allSpecializedTeachers = teachersBySubjectId.computeIfAbsent(
                        subject.getId(),
                        subjectId -> teacherRepository.findDistinctBySpecializations_Id(subjectId));

                List<TeacherCandidate> teacherCandidates = resolveEligibleTeacherCandidates(
                        batch,
                        subject,
                        allowedDepartmentIds,
                        permittedCrossDepartmentIds,
                        allSpecializedTeachers,
                        fallbackTeachersByDepartments);

                addTasks(tasks, batch, subject, SessionType.LECTURE, safe(subject.getLecture()), 0,
                        teacherCandidates, allowedDepartmentIds, null);
                addTasks(tasks, batch, subject, SessionType.TUTORIAL, safe(subject.getTutorial()), 0,
                        teacherCandidates, allowedDepartmentIds, null);

                PracticalPlan practicalPlan = buildPracticalPlan(safe(subject.getPractical()));
                long practicalRoomKey = subjectMaskKey(batch.getId(), subject.getId());
                List<RoomEntity> practicalRooms = practicalRoomsByBatchSubject.computeIfAbsent(
                        practicalRoomKey,
                        ignored -> resolvePracticalRooms(batch, allowedDepartmentIds, precomputedSlots));
                for (int slotLength : practicalPlan.slotLengths()) {
                    addTasks(tasks, batch, subject, SessionType.PRACTICAL, 1, slotLength,
                            teacherCandidates, allowedDepartmentIds, practicalRooms);
                }
            }
        }

        return tasks;
    }

    private List<TeacherCandidate> resolveEligibleTeacherCandidates(
            BatchEntity batch,
            SubjectEntity subject,
            Set<Long> allowedDepartmentIds,
            Set<Long> permittedCrossDepartmentIds,
            List<TeacherEntity> allSpecializedTeachers,
            Map<String, List<TeacherEntity>> fallbackTeachersByDepartments) {

        List<TeacherCandidate> candidates = new ArrayList<>();
        Set<Long> addedTeacherIds = new HashSet<>();

        for (TeacherEntity teacher : allSpecializedTeachers) {
            if (belongsToAllowedDepartment(teacher, allowedDepartmentIds)) {
                if (addedTeacherIds.add(teacher.getId())) {
                    candidates.add(new TeacherCandidate(teacher, false, 0));
                }
            }
        }

        // Include explicitly permitted cross-department specialists alongside home-department
        // faculty (with a soft penalty) so a single home-department teacher does not become a bottleneck.
        for (TeacherEntity teacher : allSpecializedTeachers) {
            if (belongsToAllowedDepartment(teacher, permittedCrossDepartmentIds)) {
                if (addedTeacherIds.add(teacher.getId())) {
                    candidates.add(new TeacherCandidate(teacher, false, PERMITTED_CROSS_DEPT_TEACHER_PENALTY));
                }
            }
        }

        if (!candidates.isEmpty()) {
            return candidates;
        }

        if (!allSpecializedTeachers.isEmpty()) {
            log.warn(
                    "No specialized teacher in allowed departments {} or permitted cross-departments {} for subject '{}' (batch '{}'); falling back to {} specialized teachers from other departments.",
                    allowedDepartmentIds, permittedCrossDepartmentIds, subject.getName(), batch.getName(),
                    allSpecializedTeachers.size());
            for (TeacherEntity teacher : allSpecializedTeachers) {
                if (addedTeacherIds.add(teacher.getId())) {
                    candidates.add(new TeacherCandidate(teacher, true, FALLBACK_TEACHER_PENALTY));
                }
            }
            return candidates;
        }

        // Last resort: allow teachers in the subject's allowed departments if specialization data is missing.
        // Keep cross-department expansion strictly for specialized teachers to avoid blowing up CP-SAT variables.
        String fallbackKey = departmentCacheKey(allowedDepartmentIds);
        List<TeacherEntity> fallbackTeachers = fallbackTeachersByDepartments.computeIfAbsent(
                fallbackKey,
                ignored -> findTeachersInAllowedDepartments(allowedDepartmentIds));
        if (fallbackTeachers.isEmpty()) {
            throw new InvalidRequestException(
                    "No teacher available for subject '" + subject.getName()
                            + "' (batch '" + batch.getName() + "') in allowed departments "
                            + allowedDepartmentIds);
        }

        log.warn(
                "No specialized teacher found anywhere for subject '{}' (batch '{}'); falling back to {} unspecialized teachers in departments {}.",
                subject.getName(), batch.getName(), fallbackTeachers.size(), allowedDepartmentIds);
        for (TeacherEntity teacher : fallbackTeachers) {
            if (addedTeacherIds.add(teacher.getId())) {
                candidates.add(new TeacherCandidate(teacher, true, FALLBACK_TEACHER_PENALTY));
            }
        }
        return candidates;
    }

    private Set<Long> resolvePermittedTeacherDepartmentIds(
            BatchEntity batch,
            SubjectEntity subject,
            Set<Long> allowedDepartmentIds) {
        Set<Long> permittedIds = new HashSet<>();
        if (allowedDepartmentIds.isEmpty()) {
            return Set.of();
        }

        List<DepartmentEntity> departments = null;
        if (departmentRepository != null) {
            departments = departmentRepository.findWithAllowedTeacherDepartmentsByIdIn(allowedDepartmentIds);
        }

        if (departments != null && !departments.isEmpty()) {
            for (DepartmentEntity department : departments) {
                collectPermittedDepartmentIds(department, allowedDepartmentIds, permittedIds);
            }
            return Set.copyOf(permittedIds);
        }

        if (subject.getDepartments() != null) {
            for (DepartmentEntity department : subject.getDepartments()) {
                collectPermittedDepartmentIds(department, allowedDepartmentIds, permittedIds);
            }
        }
        if (permittedIds.isEmpty() && batch.getDepartment() != null) {
            collectPermittedDepartmentIds(batch.getDepartment(), allowedDepartmentIds, permittedIds);
        }
        return Set.copyOf(permittedIds);
    }

    private void collectPermittedDepartmentIds(
            DepartmentEntity department,
            Set<Long> allowedDepartmentIds,
            Set<Long> permittedIds) {
        if (department == null || department.getAllowedTeacherDepartments() == null) {
            return;
        }
        for (DepartmentEntity provider : department.getAllowedTeacherDepartments()) {
            if (provider != null && provider.getId() != null && !allowedDepartmentIds.contains(provider.getId())) {
                permittedIds.add(provider.getId());
            }
        }
    }

    private void addTasks(
            List<SessionTask> tasks,
            BatchEntity batch,
            SubjectEntity subject,
            SessionType type,
            int count,
            int practicalSlotLength,
            List<TeacherCandidate> teacherCandidates,
            Set<Long> allowedDepartmentIds,
            List<RoomEntity> practicalRooms) {

        for (int i = 0; i < count; i++) {
            tasks.add(new SessionTask(batch, subject, type, teacherCandidates, practicalSlotLength,
                    allowedDepartmentIds, practicalRooms));
        }
    }

    private String departmentCacheKey(Set<Long> allowedDepartmentIds) {
        if (allowedDepartmentIds.isEmpty()) {
            return "";
        }
        List<Long> sorted = new ArrayList<>(allowedDepartmentIds);
        Collections.sort(sorted);
        StringBuilder builder = new StringBuilder(sorted.size() * 4);
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(sorted.get(i));
        }
        return builder.toString();
    }

    private int safe(Integer v) {
        return v == null ? 0 : Math.max(v, 0);
    }

    // ================= BACKTRACKING =================

    private SolveResult solveWithCpSat(
            List<SessionTask> tasks,
            List<TimetableEntity> existingTimetables,
            PrecomputedSlots precomputedSlots,
            int totalSlotCount,
            long deadlineNanos,
            int randomSeed,
            int maxCandidateOptions) {

        Loader.loadNativeLibraries();

        SchedulingState seededState = new SchedulingState(precomputedSlots.slotIndexById(), totalSlotCount);
        seedStateWithExistingTimetables(seededState, existingTimetables);

        List<List<AssignmentOption>> optionsByTask = new ArrayList<>(tasks.size());
        for (SessionTask task : tasks) {
            if (shouldStop(deadlineNanos)) {
                return SolveResult.failure("time budget exhausted while building candidates for batch '"
                        + task.getBatch().getName() + "', subject '" + task.getSubject().getName() + "'");
            }

            List<AssignmentOption> options = getAllPossibleAssignments(
                    task,
                    seededState,
                    precomputedSlots,
                    Integer.MAX_VALUE,
                    deadlineNanos);
            if (options.isEmpty()) {
                int roomCount = task.getSessionType() == SessionType.PRACTICAL
                        ? (task.getCachedPracticalRooms() == null ? 0 : task.getCachedPracticalRooms().size())
                        : precomputedSlots.nonLabRooms().size();
                String sessionDetail = task.getSessionType() == SessionType.PRACTICAL
                        ? "PRACTICAL(" + task.getPracticalSlotLength() + "h)"
                        : task.getSessionType().name();
                return SolveResult.failure(
                        "no valid (teacher, room, time slot) option for batch '" + task.getBatch().getName()
                                + "', subject '" + task.getSubject().getName()
                                + "' (" + sessionDetail + "): eligibleTeachers=" + task.teacherPoolSize()
                                + ", compatibleRooms=" + roomCount
                                + ", allowedDepts=" + task.getAllowedDepartmentIds()
                                + ". Check teacher/lab contention with already scheduled batches or consecutive lab windows.");
            }
            optionsByTask.add(options);
        }

        int candidateOptionCount = optionsByTask.stream().mapToInt(List::size).sum();
        if (candidateOptionCount > maxCandidateOptions) {
            return SolveResult.failure(
                    "candidateOptions=" + candidateOptionCount + " exceeds global solve limit of "
                            + maxCandidateOptions + "; switching directly to chunked solving");
        }
        log.info("Building CP-SAT model: tasks={}, candidateOptions={}, batches={}, randomSeed={}",
                tasks.size(), candidateOptionCount,
                tasks.stream().map(task -> task.getBatch().getId()).distinct().count(),
                randomSeed);

        CpModel model = new CpModel();
        Map<String, List<BoolVar>> resourceSlotVars = new HashMap<>();
        Map<String, List<BoolVar>> subjectDayVars = new HashMap<>();
        Map<String, List<BoolVar>> practicalDayVars = new HashMap<>();
        Map<String, List<WeightedVar>> batchDayLoadVars = new HashMap<>();
        Map<String, Map<Long, BoolVar>> subjectTeacherVars = new HashMap<>();
        List<List<BoolVar>> varsByTask = new ArrayList<>(tasks.size());

        for (int taskIndex = 0; taskIndex < tasks.size(); taskIndex++) {
            SessionTask task = tasks.get(taskIndex);
            List<AssignmentOption> options = optionsByTask.get(taskIndex);
            List<BoolVar> taskVars = new ArrayList<>(options.size());

            for (int optionIndex = 0; optionIndex < options.size(); optionIndex++) {
                AssignmentOption option = options.get(optionIndex);
                BoolVar selected = model.newBoolVar("task_" + taskIndex + "_option_" + optionIndex);
                taskVars.add(selected);

                Long batchId = task.getBatch().getId();
                Long subjectId = task.getSubject().getId();
                Long teacherId = option.teacher().getId();
                Long roomId = option.room().getId();
                int dayIndex = option.slotGroup().dayIndex();

                for (int slotIndex : option.slotGroup().slotIndexes()) {
                    addGroupedVar(resourceSlotVars, "batch:" + batchId + ":slot:" + slotIndex, selected);
                    addGroupedVar(resourceSlotVars, "teacher:" + teacherId + ":slot:" + slotIndex, selected);
                    addGroupedVar(resourceSlotVars, "room:" + roomId + ":slot:" + slotIndex, selected);
                }

                String batchDayKey = "batch:" + batchId + ":day:" + dayIndex;
                addGroupedVar(subjectDayVars, batchDayKey + ":subject:" + subjectId, selected);
                batchDayLoadVars.computeIfAbsent(batchDayKey, ignored -> new ArrayList<>())
                        .add(new WeightedVar(selected, option.slotGroup().length()));

                if (task.getSessionType() == SessionType.PRACTICAL) {
                    addGroupedVar(practicalDayVars, batchDayKey, selected);
                }

                String subjectKey = batchId + ":" + subjectId;
                BoolVar subjectTeacher = subjectTeacherVars
                        .computeIfAbsent(subjectKey, ignored -> new HashMap<>())
                        .computeIfAbsent(teacherId,
                                ignored -> model.newBoolVar("subject_" + batchId + "_" + subjectId
                                        + "_teacher_" + teacherId));
                model.addLessOrEqual(selected, subjectTeacher);
            }

            model.addEquality(LinearExpr.sum(taskVars.toArray(new BoolVar[0])), 1);
            varsByTask.add(taskVars);
        }

        addAtMostOneConstraints(model, resourceSlotVars);
    addAtMostOneConstraints(model, subjectDayVars);
        addAtMostOneConstraints(model, practicalDayVars);

        for (List<WeightedVar> variables : batchDayLoadVars.values()) {
            model.addLessOrEqual(weightedSum(variables), MAX_CLASSES_PER_DAY);
        }

        for (Map<Long, BoolVar> teacherVars : subjectTeacherVars.values()) {
            model.addEquality(LinearExpr.sum(teacherVars.values().toArray(new BoolVar[0])), 1);
        }

        List<BoolVar> objectiveVars = new ArrayList<>();
        List<Long> objectiveWeights = new ArrayList<>();
        for (int taskIndex = 0; taskIndex < tasks.size(); taskIndex++) {
            List<AssignmentOption> options = optionsByTask.get(taskIndex);
            List<BoolVar> taskVars = varsByTask.get(taskIndex);
            for (int optionIndex = 0; optionIndex < options.size(); optionIndex++) {
                objectiveVars.add(taskVars.get(optionIndex));
                objectiveWeights.add((long) options.get(optionIndex).score());
            }
        }
        model.minimize(LinearExpr.weightedSum(
                objectiveVars.toArray(new BoolVar[0]),
                objectiveWeights.stream().mapToLong(Long::longValue).toArray()));

        CpSolver solver = new CpSolver();
        solver.getParameters().setMaxTimeInSeconds(
                Math.max(0.001, (deadlineNanos - System.nanoTime()) / 1_000_000_000.0));
        solver.getParameters().setNumSearchWorkers(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
        if (randomSeed != 0) {
            solver.getParameters().setRandomSeed(randomSeed);
            solver.getParameters().setRandomizeSearch(true);
        }
        CpSolverStatus status = solver.solve(model);
        log.info("CP-SAT result: status={}, tasks={}, candidateOptions={}, branches={}, conflicts={}, randomSeed={}, wallTimeSeconds={}",
                status, tasks.size(), candidateOptionCount, solver.numBranches(), solver.numConflicts(),
                randomSeed, solver.wallTime());

        if (status != CpSolverStatus.OPTIMAL && status != CpSolverStatus.FEASIBLE) {
            String reason = status == CpSolverStatus.INFEASIBLE
                    ? "CP-SAT proved INFEASIBLE (tasks=" + tasks.size() + ", candidateOptions="
                            + candidateOptionCount + ", wallTime=" + String.format("%.2fs", solver.wallTime())
                            + "). No schedule satisfies all hard constraints with the current teachers, rooms, and existing reservations."
                    : "CP-SAT returned " + status + " (timed out or stopped before finding a solution; tasks="
                            + tasks.size() + ", candidateOptions=" + candidateOptionCount
                            + ", wallTime=" + String.format("%.2fs", solver.wallTime()) + ").";
            log.warn("CP-SAT did not find a feasible timetable: {}", reason);
            return SolveResult.failure(reason);
        }

        List<TimetableEntity> result = new ArrayList<>();
        for (int taskIndex = 0; taskIndex < tasks.size(); taskIndex++) {
            List<BoolVar> taskVars = varsByTask.get(taskIndex);
            for (int optionIndex = 0; optionIndex < taskVars.size(); optionIndex++) {
                if (solver.booleanValue(taskVars.get(optionIndex))) {
                    appendTimetableEntries(result, tasks.get(taskIndex), optionsByTask.get(taskIndex).get(optionIndex));
                    break;
                }
            }
        }
        return SolveResult.success(result);
    }

    private void addGroupedVar(Map<String, List<BoolVar>> groups, String key, BoolVar variable) {
        groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(variable);
    }

    private void addAtMostOneConstraints(CpModel model, Map<String, List<BoolVar>> groups) {
        for (List<BoolVar> variables : groups.values()) {
            model.addAtMostOne(variables.toArray(new BoolVar[0]));
        }
    }

    private LinearExpr weightedSum(List<WeightedVar> variables) {
        BoolVar[] vars = new BoolVar[variables.size()];
        long[] weights = new long[variables.size()];
        for (int i = 0; i < variables.size(); i++) {
            vars[i] = variables.get(i).variable();
            weights[i] = variables.get(i).weight();
        }
        return LinearExpr.weightedSum(vars, weights);
    }

    private record WeightedVar(BoolVar variable, long weight) {
    }

    private boolean assignRecursively(
            List<SessionTask> tasks,
            List<TimetableEntity> result,
            SchedulingState state,
            PrecomputedSlots precomputedSlots,
            SearchBudget searchBudget,
            Random random,
            int depth,
            boolean exhaustiveAttempt,
            long deadlineNanos) {

        if (shouldStop(deadlineNanos)) {
            return false;
        }

        if (!searchBudget.tryVisit()) {
            return false;
        }

        if (tasks.isEmpty()) {
            return true;
        }

        if (shouldPrune(tasks, state)) {
            return false;
        }

        int selectedIndex = -1;
        int selectedOptionCount = Integer.MAX_VALUE;
        int selectedTeacherPoolSize = Integer.MAX_VALUE;
        int branchLimit = computeBranchLimit(depth, tasks.size(), exhaustiveAttempt);

        for (int i = 0; i < tasks.size(); i++) {
            if (shouldStop(deadlineNanos)) {
                return false;
            }

            SessionTask candidateTask = tasks.get(i);
            int candidateCount = countAssignableOptions(
                    candidateTask,
                    state,
                    precomputedSlots,
                    selectedOptionCount,
                    deadlineNanos);

            if (candidateCount == 0) {
                return false;
            }

            if (selectedIndex == -1 ||
                    candidateCount < selectedOptionCount ||
                    (candidateCount == selectedOptionCount &&
                            candidateTask.teacherPoolSize() < selectedTeacherPoolSize)
                    ||
                    (candidateCount == selectedOptionCount &&
                            candidateTask.teacherPoolSize() == selectedTeacherPoolSize &&
                            random.nextBoolean())) {
                selectedIndex = i;
                selectedOptionCount = candidateCount;
                selectedTeacherPoolSize = candidateTask.teacherPoolSize();
            }
        }

        SessionTask task = tasks.remove(selectedIndex);
        List<AssignmentOption> selectedOptions = getAllPossibleAssignments(
                task,
                state,
                precomputedSlots,
                branchLimit,
                deadlineNanos);
        if (selectedOptions.isEmpty()) {
            tasks.add(selectedIndex, task);
            return false;
        }

        for (AssignmentOption option : selectedOptions) {
            if (shouldStop(deadlineNanos)) {
                tasks.add(selectedIndex, task);
                return false;
            }

            applyAssignment(option, task, state);

            int addedCount = appendTimetableEntries(result, task, option);

            if (assignRecursively(tasks, result, state, precomputedSlots, searchBudget, random, depth + 1,
                    exhaustiveAttempt, deadlineNanos)) {
                return true;
            }

            removeLastEntries(result, addedCount);
            rollbackAssignment(option, task, state);
        }

        tasks.add(selectedIndex, task);
        return false;
    }

    private int calculateRoomSwitchPenalty(Long batchId, Long proposedRoomId, SlotGroup slotGroup,
            SchedulingState state) {
        Long[] roomAssignments = state.batchRoomAssignments.get(batchId);
        if (roomAssignments == null) {
            return 0; // No classes scheduled yet
        }

        int penalty = 0;
        int[] indexes = slotGroup.slotIndexes();
        int firstSlot = indexes[0];
        int lastSlot = indexes[indexes.length - 1];

        // Get the slots currently scheduled for this batch on this specific day
        NavigableSet<Integer> daySlots = state.batchDaySlotIndexes.get(batchId) != null
                ? state.batchDaySlotIndexes.get(batchId)[slotGroup.dayIndex()]
                : null;

        if (daySlots != null) {
            // Check the slot IMMEDIATELY BEFORE this one
            Integer prevSlot = daySlots.lower(firstSlot);
            if (prevSlot != null && prevSlot == firstSlot - 1) {
                Long prevRoom = roomAssignments[prevSlot];
                if (prevRoom != null && !prevRoom.equals(proposedRoomId)) {
                    penalty += ROOM_SWITCH_PENALTY;
                }
            }

            // Check the slot IMMEDIATELY AFTER this one
            Integer nextSlot = daySlots.higher(lastSlot);
            if (nextSlot != null && nextSlot == lastSlot + 1) {
                Long nextRoom = roomAssignments[nextSlot];
                if (nextRoom != null && !nextRoom.equals(proposedRoomId)) {
                    penalty += ROOM_SWITCH_PENALTY;
                }
            }
        }

        return penalty;
    }

    // ================= OPTIONS =================

    private int countAssignableOptions(
            SessionTask task,
            SchedulingState state,
            PrecomputedSlots precomputedSlots,
            int stopAfter,
            long deadlineNanos) {

        if (shouldStop(deadlineNanos)) {
            return 0;
        }

        int count = 0;
        Long batchId = task.getBatch().getId();
        List<RoomEntity> roomPool = resolveRoomPool(task, state, precomputedSlots);
        List<TeacherCandidate> teacherCandidates = resolveTeacherCandidates(task, state);

        if (roomPool.isEmpty()) {
            return 0;
        }

        BitSet batchBits = state.usedBatchSlots.get(batchId);

        for (Long startSlotId : precomputedSlots.startSlotIds()) {
            if (shouldStop(deadlineNanos)) {
                return 0;
            }

            List<SlotGroup> candidateSlotGroups = findConsecutiveSlots(task, startSlotId, precomputedSlots);
            if (candidateSlotGroups.isEmpty()) {
                continue;
            }

            if (batchBits != null && isStartSlotBlocked(batchBits, candidateSlotGroups.get(0))) {
                continue;
            }

            List<SlotGroup> batchAssignableSlotGroups = filterBatchAssignableSlotGroups(
                    task,
                    batchId,
                    candidateSlotGroups,
                    state);
            if (batchAssignableSlotGroups.isEmpty()) {
                continue;
            }

            for (TeacherCandidate candidate : teacherCandidates) {
                if (shouldStop(deadlineNanos)) {
                    return 0;
                }

                TeacherEntity teacher = candidate.teacher();
                BitSet teacherBits = state.usedTeacherSlots.get(teacher.getId());

                for (RoomEntity room : roomPool) {
                    if (shouldStop(deadlineNanos)) {
                        return 0;
                    }

                    BitSet roomBits = state.usedRoomSlots.get(room.getId());

                    for (SlotGroup slotGroup : batchAssignableSlotGroups) {
                        if (shouldStop(deadlineNanos)) {
                            return 0;
                        }

                        if (!isSlotGroupFree(batchId, teacher, room, slotGroup, state, task, batchBits, teacherBits,
                                roomBits)) {
                            continue;
                        }

                        count++;
                        if (count >= stopAfter) {
                            return count;
                        }
                    }
                }
            }
        }

        return count;
    }

    private List<AssignmentOption> getAllPossibleAssignments(
            SessionTask task,
            SchedulingState state,
            PrecomputedSlots precomputedSlots,
            int branchLimit,
            long deadlineNanos) {

        if (shouldStop(deadlineNanos)) {
            return List.of();
        }

        List<AssignmentOption> bestOptions = new ArrayList<>(Math.min(branchLimit, 1024));
        Long batchId = task.getBatch().getId();
        List<RoomEntity> roomPool = resolveRoomPool(task, state, precomputedSlots);
        List<TeacherCandidate> teacherCandidates = orderTeacherCandidates(resolveTeacherCandidates(task, state), state);

        if (roomPool.isEmpty()) {
            return List.of();
        }

        BitSet batchBits = state.usedBatchSlots.get(batchId);

        for (Long startSlotId : precomputedSlots.startSlotIds()) {
            if (shouldStop(deadlineNanos)) {
                return List.of();
            }

            List<SlotGroup> candidateSlotGroups = findConsecutiveSlots(task, startSlotId, precomputedSlots);
            if (candidateSlotGroups.isEmpty()) {
                continue;
            }

            if (batchBits != null && isStartSlotBlocked(batchBits, candidateSlotGroups.get(0))) {
                continue;
            }

            List<SlotGroup> batchAssignableSlotGroups = filterBatchAssignableSlotGroups(
                    task,
                    batchId,
                    candidateSlotGroups,
                    state);
            if (batchAssignableSlotGroups.isEmpty()) {
                continue;
            }

            for (TeacherCandidate candidate : teacherCandidates) {
                if (shouldStop(deadlineNanos)) {
                    return List.of();
                }

                TeacherEntity teacher = candidate.teacher();
                BitSet teacherBits = state.usedTeacherSlots.get(teacher.getId());

                for (RoomEntity room : roomPool) {
                    if (shouldStop(deadlineNanos)) {
                        return List.of();
                    }

                    BitSet roomBits = state.usedRoomSlots.get(room.getId());

                    for (SlotGroup slotGroup : batchAssignableSlotGroups) {
                        if (shouldStop(deadlineNanos)) {
                            return List.of();
                        }

                        if (!isSlotGroupFree(batchId, teacher, room, slotGroup, state, task, batchBits, teacherBits,
                                roomBits)) {
                            continue;
                        }

                        int score = scoreAssignment(task, candidate, teacher, room, slotGroup, state);
                        AssignmentOption option = new AssignmentOption(teacher, room, slotGroup, score,
                                candidate.fallback());
                        addTopOption(bestOptions, option, branchLimit);
                    }
                }
            }
        }

        return bestOptions;
    }

    private List<SlotGroup> findConsecutiveSlots(
            SessionTask task,
            Long startSlotId,
            PrecomputedSlots precomputedSlots) {

        if (task.getSessionType() == SessionType.PRACTICAL) {
            int requiredLength = task.getPracticalSlotLength();
            if (requiredLength <= 0) {
                return precomputedSlots.practicalGroupsByStartSlotId().getOrDefault(startSlotId, List.of());
            }
            Map<Integer, List<SlotGroup>> byLength = precomputedSlots.practicalGroupsByStartSlotAndLength()
                    .getOrDefault(startSlotId, Map.of());
            return byLength.getOrDefault(requiredLength, List.of());
        }
        return precomputedSlots.singleSlotGroupsByStartSlotId().getOrDefault(startSlotId, List.of());
    }

    private boolean isStartSlotBlocked(BitSet batchBits, SlotGroup slotGroup) {
        int[] slotIndexes = slotGroup.slotIndexes();
        return slotIndexes.length > 0 && batchBits.get(slotIndexes[0]);
    }

    private boolean isSlotGroupFree(
            Long batchId,
            TeacherEntity teacher,
            RoomEntity room,
            SlotGroup slotGroup,
            SchedulingState state,
            SessionTask task,
            BitSet batchBits,
            BitSet teacherBits,
            BitSet roomBits) {

        int[] slotIndexes = slotGroup.slotIndexes();
        for (int slotIndex : slotIndexes) {
            if (batchBits != null && batchBits.get(slotIndex)) {
                return false;
            }
            if (teacherBits != null && teacherBits.get(slotIndex)) {
                return false;
            }
            if (roomBits != null && roomBits.get(slotIndex)) {
                return false;
            }
        }

        return true;
    }

    private boolean isConsecutiveBlock(List<TimeSlotEntity> slots) {
        if (slots.isEmpty()) {
            return false;
        }

        String day = slots.get(0).getDay();
        for (int i = 1; i < slots.size(); i++) {
            TimeSlotEntity prev = slots.get(i - 1);
            TimeSlotEntity curr = slots.get(i);

            if (!day.equals(curr.getDay())) {
                return false;
            }

            LocalTime prevEnd = prev.getEndTime();
            LocalTime currStart = curr.getStartTime();
            if (prevEnd == null || currStart == null || !prevEnd.equals(currStart)) {
                return false;
            }
        }

        return true;
    }

    private List<SlotGroup> filterBatchAssignableSlotGroups(
            SessionTask task,
            Long batchId,
            List<SlotGroup> candidateSlotGroups,
            SchedulingState state) {

        int[] dayLoad = state.batchDayLoad.computeIfAbsent(batchId, k -> new int[7]);
        int[] practicalDayLoad = task.getSessionType() == SessionType.PRACTICAL
                ? state.batchPracticalDayLoad.computeIfAbsent(batchId, k -> new int[7])
                : null;

        List<SlotGroup> filtered = new ArrayList<>(candidateSlotGroups.size());
        Long subjectId = task.getSubject().getId();

        for (SlotGroup slotGroup : candidateSlotGroups) {
            int dayIndex = slotGroup.dayIndex();

            if (isSubjectAlreadyScheduledOnDay(batchId, subjectId, dayIndex, state)) {
                continue;
            }

            if (dayLoad[dayIndex] + slotGroup.length() > MAX_CLASSES_PER_DAY) {
                continue;
            }

            if (practicalDayLoad != null && practicalDayLoad[dayIndex] >= 1) {
                continue;
            }

            filtered.add(slotGroup);
        }

        return filtered;
    }

    private int scoreAssignment(
            SessionTask task,
            TeacherCandidate candidate,
            TeacherEntity teacher,
            RoomEntity room,
            SlotGroup slotGroup,
            SchedulingState state) {

        Long batchId = task.getBatch().getId();
        int[] dayLoad = state.batchDayLoad.computeIfAbsent(batchId, k -> new int[7]);
        int subjectDayCount = isSubjectAlreadyScheduledOnDay(
                batchId,
                task.getSubject().getId(),
                slotGroup.dayIndex(),
                state) ? 1 : 0;

        int gapPenalty = calculateGapPenalty(batchId, slotGroup, state);
        long subjectKey = subjectMaskKey(batchId, task.getSubject().getId());
        Long preferredTeacherId = state.subjectTeacherByBatchSubject.get(subjectKey);
        int teacherSwitchPenalty = preferredTeacherId != null && !preferredTeacherId.equals(teacher.getId())
                ? TEACHER_SWITCH_PENALTY
                : 0;
        int roomSwitchPenalty = calculateRoomSwitchPenalty(batchId, room.getId(), slotGroup, state);

        return state.teacherLoad.getOrDefault(teacher.getId(), 0) * TEACHER_LOAD_WEIGHT
                + state.roomLoad.getOrDefault(room.getId(), 0) * ROOM_LOAD_WEIGHT
                + dayLoad[slotGroup.dayIndex()] * DAY_LOAD_WEIGHT
                + candidate.penalty()
                + teacherSwitchPenalty
                + gapPenalty * GAP_PENALTY_WEIGHT
                + subjectDayCount * SAME_SUBJECT_DAY_PENALTY
                + roomSwitchPenalty;
    }

    private int calculateGapPenalty(Long batchId, SlotGroup slotGroup, SchedulingState state) {
        NavigableSet<Integer>[] daySets = state.batchDaySlotIndexes.get(batchId);
        NavigableSet<Integer> existing = daySets == null ? null : daySets[slotGroup.dayIndex()];

        if (existing == null || existing.isEmpty()) {
            return 0;
        }

        int penalty = 0;
        int[] slotIndexes = slotGroup.slotIndexes();
        for (int index : slotIndexes) {

            Integer floor = existing.floor(index);
            Integer ceiling = existing.ceiling(index);

            int minDistance = Integer.MAX_VALUE;
            if (floor != null) {
                minDistance = Math.min(minDistance, index - floor);
            }
            if (ceiling != null) {
                minDistance = Math.min(minDistance, ceiling - index);
            }

            if (minDistance > 1) {
                penalty += (minDistance - 1);
            }
        }

        // Penalize holes inside the occupied range to keep each day compact.
        int minIndex = existing.first();
        int maxIndex = existing.last();
        for (int index : slotIndexes) {
            if (index < minIndex) {
                minIndex = index;
            }
            if (index > maxIndex) {
                maxIndex = index;
            }
        }

        int occupiedCount = existing.size() + slotIndexes.length;
        int holes = (maxIndex - minIndex + 1) - occupiedCount;
        if (holes > 0) {
            penalty += holes * INTERNAL_HOLE_PENALTY;
        }

        return penalty;
    }

    // ================= APPLY / ROLLBACK =================

    private void applyAssignment(AssignmentOption opt, SessionTask task, SchedulingState state) {

        Long b = task.getBatch().getId();
        Long t = opt.teacher().getId();
        Long r = opt.room().getId();
        SlotGroup slotGroup = opt.slotGroup();
        int dayIndex = slotGroup.dayIndex();
        Long[] roomAssignments = state.batchRoomAssignments.computeIfAbsent(b, k -> new Long[state.totalSlotCount]);

        BitSet batchBitSet = state.usedBatchSlots.computeIfAbsent(b, k -> new BitSet(state.totalSlotCount));
        BitSet teacherBitSet = state.usedTeacherSlots.computeIfAbsent(t, k -> new BitSet(state.totalSlotCount));
        BitSet roomBitSet = state.usedRoomSlots.computeIfAbsent(r, k -> new BitSet(state.totalSlotCount));

        NavigableSet<Integer>[] daySets = state.batchDaySlotIndexes.computeIfAbsent(b, k -> createDaySets());
        NavigableSet<Integer> currentDaySet = daySets[dayIndex];
        if (currentDaySet == null) {
            currentDaySet = new TreeSet<>();
            daySets[dayIndex] = currentDaySet;
        }

        for (int index : slotGroup.slotIndexes()) {
            batchBitSet.set(index);
            teacherBitSet.set(index);
            roomBitSet.set(index);
            currentDaySet.add(index);
            roomAssignments[index] = r;
        }

        int length = slotGroup.length();
        state.teacherLoad.merge(t, length, Integer::sum);
        state.roomLoad.merge(r, length, Integer::sum);
        state.batchDayLoad.computeIfAbsent(b, k -> new int[7])[dayIndex] += length;
        if (task.getSessionType() == SessionType.PRACTICAL) {
            state.batchPracticalDayLoad.computeIfAbsent(b, k -> new int[7])[dayIndex] += 1;
        }
        setSubjectScheduledOnDay(b, task.getSubject().getId(), dayIndex, true, state);

        bindSubjectTeacher(b, task.getSubject().getId(), t, state);
    }

    private void rollbackAssignment(AssignmentOption opt, SessionTask task, SchedulingState state) {

        Long b = task.getBatch().getId();
        Long t = opt.teacher().getId();
        Long r = opt.room().getId();
        SlotGroup slotGroup = opt.slotGroup();
        int dayIndex = slotGroup.dayIndex();
        Long[] roomAssignments = state.batchRoomAssignments.get(b);

        BitSet batchBitSet = state.usedBatchSlots.get(b);
        BitSet teacherBitSet = state.usedTeacherSlots.get(t);
        BitSet roomBitSet = state.usedRoomSlots.get(r);

        for (int index : slotGroup.slotIndexes()) {
            if (batchBitSet != null) {
                batchBitSet.clear(index);
            }
            if (teacherBitSet != null) {
                teacherBitSet.clear(index);
            }
            if (roomBitSet != null) {
                roomBitSet.clear(index);
            }
            if (roomAssignments != null) {
                roomAssignments[index] = null;
            }

            NavigableSet<Integer>[] perDay = state.batchDaySlotIndexes.get(b);
            if (perDay != null) {
                NavigableSet<Integer> indexes = perDay[dayIndex];
                if (indexes != null) {
                    indexes.remove(index);
                    if (indexes.isEmpty()) {
                        perDay[dayIndex] = null;
                    }
                }
                if (isAllNull(perDay)) {
                    state.batchDaySlotIndexes.remove(b);
                }
            }
        }

        int length = slotGroup.length();
        decrementLoad(state.teacherLoad, t, length);
        decrementLoad(state.roomLoad, r, length);

        int[] dayLoad = state.batchDayLoad.get(b);
        if (dayLoad != null) {
            int updated = dayLoad[dayIndex] - length;
            if (updated <= 0) {
                dayLoad[dayIndex] = 0;
            } else {
                dayLoad[dayIndex] = updated;
            }
            if (isAllZero(dayLoad)) {
                state.batchDayLoad.remove(b);
            }
        }

        if (task.getSessionType() == SessionType.PRACTICAL) {
            int[] practicalDayLoad = state.batchPracticalDayLoad.get(b);
            if (practicalDayLoad != null) {
                int updatedPractical = practicalDayLoad[dayIndex] - 1;
                if (updatedPractical <= 0) {
                    practicalDayLoad[dayIndex] = 0;
                } else {
                    practicalDayLoad[dayIndex] = updatedPractical;
                }
                if (isAllZero(practicalDayLoad)) {
                    state.batchPracticalDayLoad.remove(b);
                }
            }
        }

        setSubjectScheduledOnDay(b, task.getSubject().getId(), dayIndex, false, state);
        unbindSubjectTeacher(b, task.getSubject().getId(), state);

        cleanupBitSet(state.usedBatchSlots, b);
        cleanupBitSet(state.usedTeacherSlots, t);
        cleanupBitSet(state.usedRoomSlots, r);
    }

    private boolean shouldPrune(List<SessionTask> tasks, SchedulingState state) {
        Map<Long, Integer> minRequiredSlotsByBatch = new HashMap<>();
        Map<Long, Integer> mandatoryRequiredSlotsByTeacher = new HashMap<>();
        Map<Long, Integer> remainingPracticalBlocksByBatch = new HashMap<>();

        for (SessionTask task : tasks) {
            Long batchId = task.getBatch().getId();
            int minRequiredSlots = task.minRequiredSlots();

            minRequiredSlotsByBatch.merge(batchId, minRequiredSlots, Integer::sum);

            if (task.getSessionType() == SessionType.PRACTICAL) {
                remainingPracticalBlocksByBatch.merge(batchId, 1, Integer::sum);
            }

            Long boundTeacherId = state.subjectTeacherByBatchSubject
                    .get(subjectMaskKey(batchId, task.getSubject().getId()));
            if (boundTeacherId != null) {
                mandatoryRequiredSlotsByTeacher.merge(boundTeacherId, minRequiredSlots, Integer::sum);
            } else if (task.getTeacherCandidates().size() == 1) {
                mandatoryRequiredSlotsByTeacher.merge(
                        task.getTeacherCandidates().get(0).teacher().getId(),
                        minRequiredSlots,
                        Integer::sum);
            }
        }

        for (Map.Entry<Long, Integer> entry : minRequiredSlotsByBatch.entrySet()) {
            BitSet used = state.usedBatchSlots.get(entry.getKey());
            int usedCount = used == null ? 0 : used.cardinality();
            int free = state.totalSlotCount - usedCount;
            if (free < entry.getValue()) {
                return true;
            }
        }

        for (Map.Entry<Long, Integer> entry : mandatoryRequiredSlotsByTeacher.entrySet()) {
            BitSet used = state.usedTeacherSlots.get(entry.getKey());
            int usedCount = used == null ? 0 : used.cardinality();
            int free = state.totalSlotCount - usedCount;
            if (free < entry.getValue()) {
                return true;
            }
        }

        for (Map.Entry<Long, Integer> entry : remainingPracticalBlocksByBatch.entrySet()) {
            Long batchId = entry.getKey();
            int[] dayLoad = state.batchDayLoad.getOrDefault(batchId, new int[7]);
            int[] practicalDayLoad = state.batchPracticalDayLoad.getOrDefault(batchId, new int[7]);

            int possiblePracticalDays = 0;
            for (int dayIndex = 0; dayIndex < 7; dayIndex++) {
                if (practicalDayLoad[dayIndex] == 0 && dayLoad[dayIndex] < MAX_CLASSES_PER_DAY) {
                    possiblePracticalDays++;
                }
            }

            if (possiblePracticalDays < entry.getValue()) {
                return true;
            }
        }

        return false;
    }

    private void addTopOption(List<AssignmentOption> bestOptions, AssignmentOption candidate, int limit) {
        int insertAt = 0;
        while (insertAt < bestOptions.size() && bestOptions.get(insertAt).score() <= candidate.score()) {
            insertAt++;
        }

        if (insertAt >= limit) {
            return;
        }

        bestOptions.add(insertAt, candidate);
        if (bestOptions.size() > limit) {
            bestOptions.remove(bestOptions.size() - 1);
        }
    }

    private int computeBranchLimit(int depth, int remainingTasks, boolean exhaustiveAttempt) {
        int depthPenalty = depth / 5;
        int remainingBoost = remainingTasks <= 6 ? 2 : 0;
        int baseLimit = MAX_BRANCHING_OPTIONS - depthPenalty + remainingBoost;

        if (exhaustiveAttempt) {
            int boostedLimit = baseLimit + FINAL_ATTEMPT_BRANCH_BOOST;
            return Math.max(MIN_BRANCHING_OPTIONS, Math.min(MAX_FINAL_BRANCHING_OPTIONS, boostedLimit));
        }

        return Math.max(MIN_BRANCHING_OPTIONS, Math.min(MAX_BRANCHING_OPTIONS, baseLimit));
    }

    private void validateDaySessionFeasibility(List<BatchEntity> batches, List<TimeSlotEntity> slots) {
        boolean[] dayExists = new boolean[7];
        int[] dayCapacity = new int[7];
        int availableDays = 0;
        for (TimeSlotEntity slot : slots) {
            int dayIdx = dayIndex(slot.getDay());
            if (dayIdx >= 0 && !dayExists[dayIdx]) {
                dayExists[dayIdx] = true;
                availableDays++;
            }

            if (dayIdx >= 0 && dayCapacity[dayIdx] < MAX_CLASSES_PER_DAY) {
                dayCapacity[dayIdx] += 1;
            }
        }

        int totalCapacity = 0;
        for (int dailyCapacity : dayCapacity) {
            totalCapacity += dailyCapacity;
        }

        for (BatchEntity batch : batches) {
            int requiredTotalSlots = 0;
            int requiredPracticalBlocks = 0;

            for (SubjectEntity subject : batch.getSubject()) {
                int lectureCount = safe(subject.getLecture());
                int tutorialCount = safe(subject.getTutorial());
                int practicalUnits = safe(subject.getPractical());

                PracticalPlan practicalPlan = buildPracticalPlan(safe(subject.getPractical()));
                int requiredSessions = lectureCount
                        + tutorialCount
                        + practicalPlan.sessionCount();
                if (requiredSessions > availableDays) {
                    throw new InvalidRequestException(
                            "Infeasible timetable: subject '" + subject.getName() +
                                    "' in batch '" + batch.getName() + "' requires " + requiredSessions +
                                    " sessions, but only " + availableDays + " distinct days are available");
                }

                requiredTotalSlots += lectureCount + tutorialCount + practicalUnits;
                requiredPracticalBlocks += practicalPlan.sessionCount();
            }

            if (requiredTotalSlots > totalCapacity) {
                throw new InvalidRequestException(
                        "Infeasible timetable: batch '" + batch.getName() + "' requires " + requiredTotalSlots
                                + " total periods, but only " + totalCapacity + " periods are schedulable");
            }

            if (requiredPracticalBlocks > availableDays) {
                throw new InvalidRequestException(
                        "Infeasible timetable: batch '" + batch.getName() + "' requires " + requiredPracticalBlocks
                                + " practical blocks, but only " + availableDays
                                + " practical days are possible with one practical per day");
            }
        }
    }

    private void cleanupBitSet(Map<Long, BitSet> map, Long key) {
        BitSet bitSet = map.get(key);
        if (bitSet != null && bitSet.isEmpty()) {
            map.remove(key);
        }
    }

    private int appendTimetableEntries(List<TimetableEntity> result, SessionTask task, AssignmentOption option) {
        for (TimeSlotEntity slot : option.slotGroup().slots()) {
            TimetableEntity entry = new TimetableEntity();
            entry.setBatch(task.getBatch());
            entry.setSubject(task.getSubject());
            entry.setTeacher(option.teacher());
            entry.setRoom(option.room());
            entry.setTimeSlot(slot);
            result.add(entry);
        }
        return option.slotGroup().length();
    }

    private void removeLastEntries(List<TimetableEntity> result, int count) {
        for (int i = 0; i < count; i++) {
            result.remove(result.size() - 1);
        }
    }

    private void decrementLoad(Map<Long, Integer> loadMap, Long id, int delta) {
        int updated = loadMap.getOrDefault(id, 0) - delta;
        if (updated <= 0) {
            loadMap.remove(id);
            return;
        }
        loadMap.put(id, updated);
    }

    private List<TimeSlotEntity> sortTimeSlots(List<TimeSlotEntity> slots) {
        List<TimeSlotEntity> sorted = new ArrayList<>(slots);
        sorted.sort(Comparator
                .comparingInt(
                        (TimeSlotEntity slot) -> DAY_ORDER.getOrDefault(normalizeDay(slot.getDay()), Integer.MAX_VALUE))
                .thenComparing(TimeSlotEntity::getStartTime)
                .thenComparing(TimeSlotEntity::getEndTime)
                .thenComparing(TimeSlotEntity::getId));
        return sorted;
    }

    private String normalizeDay(String day) {
        return day == null ? "" : day.trim().toUpperCase();
    }

    private Map<Long, Integer> buildSlotIndex(List<TimeSlotEntity> slots) {
        Map<Long, Integer> indexById = new HashMap<>();
        for (int i = 0; i < slots.size(); i++) {
            indexById.put(slots.get(i).getId(), i);
        }
        return indexById;
    }

    private PrecomputedSlots initializeSlotPrecomputation(List<TimeSlotEntity> sortedSlots, List<RoomEntity> rooms) {
        Map<Long, Integer> slotIndexById = buildSlotIndex(sortedSlots);
        Map<Long, List<SlotGroup>> singleGroupsByStartSlot = new HashMap<>();
        Map<Long, List<SlotGroup>> practicalGroupsByStartSlot = new HashMap<>();
        Map<Long, Map<Integer, List<SlotGroup>>> practicalGroupsByStartSlotAndLength = new HashMap<>();
        List<Long> startSlotIds = new ArrayList<>(sortedSlots.size());

        for (int i = 0; i < sortedSlots.size(); i++) {
            TimeSlotEntity startSlot = sortedSlots.get(i);
            startSlotIds.add(startSlot.getId());

            int dayIndex = dayIndex(startSlot.getDay());
            if (dayIndex < 0) {
                singleGroupsByStartSlot.put(startSlot.getId(), List.of());
                practicalGroupsByStartSlot.put(startSlot.getId(), List.of());
                practicalGroupsByStartSlotAndLength.put(startSlot.getId(), Map.of());
                continue;
            }

            singleGroupsByStartSlot.put(
                    startSlot.getId(),
                    List.of(new SlotGroup(List.of(startSlot), new int[] { i }, dayIndex, 1)));

            List<SlotGroup> practicalGroups = new ArrayList<>();
            for (Integer length : PRACTICAL_SLOT_OPTIONS) {
                if (i + length > sortedSlots.size()) {
                    continue;
                }

                List<TimeSlotEntity> window = sortedSlots.subList(i, i + length);
                if (isConsecutiveBlock(window)) {
                    int[] indexes = new int[length];
                    for (int j = 0; j < length; j++) {
                        indexes[j] = i + j;
                    }
                    practicalGroups.add(new SlotGroup(new ArrayList<>(window), indexes, dayIndex, length));
                }
            }

            practicalGroupsByStartSlot.put(
                    startSlot.getId(),
                    practicalGroups.isEmpty() ? List.of() : List.copyOf(practicalGroups));

            Map<Integer, List<SlotGroup>> groupsByLength = new HashMap<>();
            for (SlotGroup group : practicalGroups) {
                groupsByLength.computeIfAbsent(group.length(), ignored -> new ArrayList<>()).add(group);
            }
            Map<Integer, List<SlotGroup>> immutableByLength = new HashMap<>();
            for (Map.Entry<Integer, List<SlotGroup>> entry : groupsByLength.entrySet()) {
                immutableByLength.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            practicalGroupsByStartSlotAndLength.put(startSlot.getId(), Map.copyOf(immutableByLength));
        }

        return new PrecomputedSlots(
                slotIndexById,
                singleGroupsByStartSlot,
                practicalGroupsByStartSlot,
                practicalGroupsByStartSlotAndLength,
                List.copyOf(startSlotIds),
                buildLabRoomsCache(rooms),
                buildNonLabRoomsCache(rooms),
                buildNonLabRoomIndex(rooms));
    }

    private int dayIndex(String day) {
        Integer order = DAY_ORDER.getOrDefault(normalizeDay(day), 0);
        return order == 0 ? -1 : order - 1;
    }

    private PracticalPlan buildPracticalPlan(int practicalUnits) {
        if (practicalUnits <= 0) {
            return new PracticalPlan(0, List.of());
        }

        int bestCount = Integer.MAX_VALUE;
        int bestThreeCount = -1;
        int bestTwoCount = -1;

        for (int threeCount = practicalUnits / 3; threeCount >= 0; threeCount--) {
            int remaining = practicalUnits - (threeCount * 3);
            if (remaining % 2 != 0) {
                continue;
            }

            int twoCount = remaining / 2;
            int blockCount = threeCount + twoCount;
            if (blockCount < bestCount) {
                bestCount = blockCount;
                bestThreeCount = threeCount;
                bestTwoCount = twoCount;
            }
        }

        if (bestCount == Integer.MAX_VALUE) {
            // practicalUnits=1 cannot be expressed using 2/3 blocks, so schedule as one
            // single-slot practical.
            return new PracticalPlan(1, List.of(1));
        }

        List<Integer> slotLengths = new ArrayList<>(bestCount);
        for (int i = 0; i < bestThreeCount; i++) {
            slotLengths.add(3);
        }
        for (int i = 0; i < bestTwoCount; i++) {
            slotLengths.add(2);
        }

        return new PracticalPlan(bestCount, List.copyOf(slotLengths));
    }

    private List<RoomEntity> buildLabRoomsCache(List<RoomEntity> rooms) {
        List<RoomEntity> labs = new ArrayList<>();
        for (RoomEntity room : rooms) {
            if (room.isLab()) {
                labs.add(room);
            }
        }
        return List.copyOf(labs);
    }

    private List<RoomEntity> buildNonLabRoomsCache(List<RoomEntity> rooms) {
        List<RoomEntity> nonLabs = new ArrayList<>();
        for (RoomEntity room : rooms) {
            if (!room.isLab()) {
                nonLabs.add(room);
            }
        }
        return List.copyOf(nonLabs);
    }

    private Map<Long, RoomEntity> buildNonLabRoomIndex(List<RoomEntity> rooms) {
        Map<Long, RoomEntity> roomById = new HashMap<>();
        for (RoomEntity room : rooms) {
            if (room.isLab() || room.getId() == null) {
                continue;
            }
            roomById.put(room.getId(), room);
        }
        return Map.copyOf(roomById);
    }

    private Set<Long> resolveAllowedDepartmentIds(BatchEntity batch, SubjectEntity subject) {
        HashSet<Long> departmentIds = new HashSet<>();
        if (subject.getDepartments() != null) {
            subject.getDepartments().forEach(department -> {
                if (department != null && department.getId() != null) {
                    departmentIds.add(department.getId());
                }
            });
        }

        if (departmentIds.isEmpty() && batch.getDepartment() != null && batch.getDepartment().getId() != null) {
            departmentIds.add(batch.getDepartment().getId());
        }

        return Set.copyOf(departmentIds);
    }

    private boolean belongsToAllowedDepartment(TeacherEntity teacher, Set<Long> allowedDepartmentIds) {
        if (teacher.getDepartment() == null || teacher.getDepartment().getId() == null) {
            return false;
        }
        return allowedDepartmentIds.contains(teacher.getDepartment().getId());
    }

    private List<TeacherEntity> findTeachersInAllowedDepartments(Set<Long> allowedDepartmentIds) {
        Map<Long, TeacherEntity> uniqueTeachers = new HashMap<>();
        for (Long departmentId : allowedDepartmentIds) {
            List<TeacherEntity> teachers = teacherRepository.findByDepartment_Id(departmentId);
            for (TeacherEntity teacher : teachers) {
                uniqueTeachers.putIfAbsent(teacher.getId(), teacher);
            }
        }
        return List.copyOf(uniqueTeachers.values());
    }

    private void validateDepartmentResourceFeasibility(List<SessionTask> tasks, PrecomputedSlots precomputedSlots) {
        if (precomputedSlots.nonLabRooms().isEmpty()) {
            for (SessionTask task : tasks) {
                if (task.getSessionType() != SessionType.PRACTICAL) {
                    throw new InvalidRequestException(
                            "No non-lab classrooms available for lecture/tutorial scheduling");
                }
            }
        }

        HashSet<Long> checkedPracticalKeys = new HashSet<>();
        for (SessionTask task : tasks) {
            if (task.getSessionType() != SessionType.PRACTICAL) {
                continue;
            }
            long key = subjectMaskKey(task.getBatch().getId(), task.getSubject().getId());
            if (!checkedPracticalKeys.add(key)) {
                continue;
            }

            List<RoomEntity> practicalRooms = task.getCachedPracticalRooms();
            if (practicalRooms == null || practicalRooms.isEmpty()) {
                throw new InvalidRequestException(
                        "No laboratory available for practical subject '"
                                + task.getSubject().getName() + "'. Please add labs for this subject's department.");
            }
        }
    }

    private List<RoomEntity> resolvePracticalRooms(
            BatchEntity batch,
            Set<Long> allowedDepartmentIds,
            PrecomputedSlots precomputedSlots) {

        List<RoomEntity> departmentSpecificLabs = new ArrayList<>();
        List<RoomEntity> commonLabs = new ArrayList<>();

        for (RoomEntity room : precomputedSlots.labRooms()) {
            // Common labs: department_id = NULL (available to all batches)
            if (room.getDepartment() == null || room.getDepartment().getId() == null) {
                commonLabs.add(room);
                continue;
            }
            // Department-specific labs
            if (allowedDepartmentIds.contains(room.getDepartment().getId())) {
                departmentSpecificLabs.add(room);
            }
        }

        // First-year (semester 1 & 2) students: Prioritize common labs
        int semester = batch.getSemester();
        if (semester <= 2) {
            // For first-year: common labs first, then department-specific
            List<RoomEntity> result = new ArrayList<>(commonLabs);
            result.addAll(departmentSpecificLabs);
            return result;
        }

        // Higher semesters: Department-specific labs first, then common as fallback
        List<RoomEntity> result = new ArrayList<>(departmentSpecificLabs);
        result.addAll(commonLabs);
        return result;
    }

    private List<RoomEntity> resolveRoomPool(SessionTask task, SchedulingState state,
            PrecomputedSlots precomputedSlots) {
        if (task.getSessionType() == SessionType.PRACTICAL) {
            List<RoomEntity> cached = task.getCachedPracticalRooms();
            return cached == null ? List.of() : cached;
        }

        // Always allow the algorithm to pick from any available non-lab room
        return precomputedSlots.nonLabRooms();
    }

    private List<TeacherCandidate> resolveTeacherCandidates(SessionTask task, SchedulingState state) {
        long key = subjectMaskKey(task.getBatch().getId(), task.getSubject().getId());
        Long boundTeacherId = state.subjectTeacherByBatchSubject.get(key);
        List<TeacherCandidate> candidates = task.getTeacherCandidates();

        if (boundTeacherId != null) {
            for (TeacherCandidate candidate : candidates) {
                if (boundTeacherId.equals(candidate.teacher().getId())) {
                    return List.of(candidate);
                }
            }
        }

        return candidates;
    }

    private List<TeacherCandidate> orderTeacherCandidates(
            List<TeacherCandidate> candidates,
            SchedulingState state) {

        if (candidates.size() <= 1) {
            return candidates;
        }

        List<TeacherCandidate> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator
                .comparingInt(
                        (TeacherCandidate candidate) -> state.teacherLoad.getOrDefault(candidate.teacher().getId(), 0))
                .thenComparing(candidate -> candidate.teacher().getId()));
        return ordered;
    }

    private void bindSubjectTeacher(Long batchId, Long subjectId, Long teacherId, SchedulingState state) {
        long key = subjectMaskKey(batchId, subjectId);
        state.subjectTeacherByBatchSubject.putIfAbsent(key, teacherId);
        state.subjectTeacherUsageCount.merge(key, 1, Integer::sum);
    }

    private void unbindSubjectTeacher(Long batchId, Long subjectId, SchedulingState state) {
        long key = subjectMaskKey(batchId, subjectId);
        int updated = state.subjectTeacherUsageCount.getOrDefault(key, 0) - 1;
        if (updated <= 0) {
            state.subjectTeacherUsageCount.remove(key);
            state.subjectTeacherByBatchSubject.remove(key);
            return;
        }
        state.subjectTeacherUsageCount.put(key, updated);
    }

    private boolean isSubjectAlreadyScheduledOnDay(Long batchId, Long subjectId, int dayIndex, SchedulingState state) {
        long key = subjectMaskKey(batchId, subjectId);
        Byte mask = state.subjectPerDayMask.get(key);
        if (mask == null) {
            return false;
        }
        return ((mask >> dayIndex) & 1) == 1;
    }

    private void setSubjectScheduledOnDay(Long batchId, Long subjectId, int dayIndex, boolean present,
            SchedulingState state) {
        long key = subjectMaskKey(batchId, subjectId);
        byte mask = state.subjectPerDayMask.getOrDefault(key, (byte) 0);
        if (present) {
            mask = (byte) (mask | (1 << dayIndex));
            state.subjectPerDayMask.put(key, mask);
            return;
        }

        mask = (byte) (mask & ~(1 << dayIndex));
        if (mask == 0) {
            state.subjectPerDayMask.remove(key);
        } else {
            state.subjectPerDayMask.put(key, mask);
        }
    }

    private long subjectMaskKey(Long batchId, Long subjectId) {
        return (batchId << 32) ^ (subjectId & 0xffffffffL);
    }

    private List<ReentrantLock> lockBatches(Iterable<Long> batchIds) {
        List<Long> ids = new ArrayList<>();
        for (Long id : batchIds) {
            ids.add(id);
        }
        ids.sort(Long::compareTo);

        List<ReentrantLock> locks = new ArrayList<>(ids.size());
        for (Long id : ids) {
            ReentrantLock lock = BATCH_LOCKS.computeIfAbsent(id, ignored -> new ReentrantLock());
            lock.lock();
            locks.add(lock);
        }
        return locks;
    }

    private void unlockBatches(List<ReentrantLock> locks) {
        for (int i = locks.size() - 1; i >= 0; i--) {
            locks.get(i).unlock();
        }
    }

    private void seedStateWithExistingTimetables(SchedulingState state, List<TimetableEntity> existingTimetables) {
        for (TimetableEntity row : existingTimetables) {
            if (row.getTimeSlot() == null || row.getTeacher() == null || row.getRoom() == null
                    || row.getBatch() == null) {
                continue;
            }

            Integer slotIndex = state.slotIndexById.get(row.getTimeSlot().getId());
            if (slotIndex == null) {
                continue;
            }

            Long batchId = row.getBatch().getId();
            Long teacherId = row.getTeacher().getId();
            Long roomId = row.getRoom().getId();

            state.usedBatchSlots.computeIfAbsent(batchId, ignored -> new BitSet(state.totalSlotCount)).set(slotIndex);
            state.usedTeacherSlots.computeIfAbsent(teacherId, ignored -> new BitSet(state.totalSlotCount))
                    .set(slotIndex);
            state.usedRoomSlots.computeIfAbsent(roomId, ignored -> new BitSet(state.totalSlotCount)).set(slotIndex);

            state.teacherLoad.merge(teacherId, 1, Integer::sum);
            state.roomLoad.merge(roomId, 1, Integer::sum);
        }
    }

    private void validateGeneratedUniqueness(List<TimetableEntity> generated,
            List<TimetableEntity> existingTimetables) {
        HashSet<SlotPair> batchSlot = new HashSet<>();
        HashSet<SlotPair> teacherSlot = new HashSet<>();
        HashSet<SlotPair> roomSlot = new HashSet<>();

        for (TimetableEntity row : existingTimetables) {
            if (row.getTimeSlot() == null || row.getTeacher() == null || row.getRoom() == null
                    || row.getBatch() == null) {
                continue;
            }
            Long slotId = row.getTimeSlot().getId();
            batchSlot.add(new SlotPair(row.getBatch().getId(), slotId));
            teacherSlot.add(new SlotPair(row.getTeacher().getId(), slotId));
            roomSlot.add(new SlotPair(row.getRoom().getId(), slotId));
        }

        for (TimetableEntity row : generated) {
            Long slotId = row.getTimeSlot().getId();

            if (!batchSlot.add(new SlotPair(row.getBatch().getId(), slotId))) {
                throw new InvalidRequestException("Generated timetable contains duplicate batch-slot assignment");
            }
            if (!teacherSlot.add(new SlotPair(row.getTeacher().getId(), slotId))) {
                throw new InvalidRequestException(
                        "Generated timetable conflicts with existing teacher-slot assignment");
            }
            if (!roomSlot.add(new SlotPair(row.getRoom().getId(), slotId))) {
                throw new InvalidRequestException("Generated timetable conflicts with existing room-slot assignment");
            }
        }
    }

    private boolean shouldStop(long deadlineNanos) {
        return Thread.currentThread().isInterrupted() || System.nanoTime() > deadlineNanos;
    }

    private void throwGenerationTimeout() {
        throw new TimetableGenerationTimeoutException(
                "Timetable generation exceeded the configured time limit of " + maxGenerationMs
                        + " ms. Try fewer batches or increase APP_TIMETABLE_MAX_GENERATION_MS.");
    }

    @SuppressWarnings("unchecked")
    private NavigableSet<Integer>[] createDaySets() {
        return (NavigableSet<Integer>[]) new NavigableSet[7];
    }

    private boolean isAllNull(NavigableSet<Integer>[] sets) {
        for (NavigableSet<Integer> set : sets) {
            if (set != null) {
                return false;
            }
        }
        return true;
    }

    private boolean isAllZero(int[] values) {
        for (int value : values) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private TimetableResponseModel toResponse(TimetableEntity e) {
        return new TimetableResponseModel(
                e.getId(),
                e.getBatch().getId(),
                e.getSubject().getId(),
                e.getTeacher().getId(),
                e.getTimeSlot().getId(),
                e.getRoom().getId());
    }
}