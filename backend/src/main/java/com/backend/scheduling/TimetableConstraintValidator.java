package com.backend.scheduling;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.backend.batch.BatchEntity;
import com.backend.department.DepartmentEntity;
import com.backend.room.RoomEntity;
import com.backend.subject.SubjectEntity;
import com.backend.teacher.TeacherEntity;
import com.backend.timetable.TimetableEntity;
import com.backend.timeslot.TimeSlotEntity;

/**
 * Independent post-solve validation for persisted timetable rows.
 *
 * This class intentionally inspects the resulting entities instead of reusing
 * CP-SAT variable groups or constraint-building helpers.
 */
@Component
public class TimetableConstraintValidator {

    private static final Map<LocalTime, LocalTime> VALID_PERIODS = Map.of(
            LocalTime.of(10, 30), LocalTime.of(11, 30),
            LocalTime.of(11, 30), LocalTime.of(12, 30),
            LocalTime.of(12, 30), LocalTime.of(13, 30),
            LocalTime.of(14, 30), LocalTime.of(15, 30),
            LocalTime.of(15, 30), LocalTime.of(16, 30),
            LocalTime.of(16, 30), LocalTime.of(17, 30));

    private static final Set<String> VALID_DAYS = Set.of(
            "MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY");

    public List<String> validate(List<TimetableEntity> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }

        Set<String> violations = new LinkedHashSet<>();
        Map<SlotKey, List<TimetableEntity>> bySlot = new HashMap<>();
        Map<BatchDayKey, List<TimetableEntity>> byBatchDay = new HashMap<>();
        Map<BatchSubjectDayKey, List<TimetableEntity>> byBatchSubjectDay = new HashMap<>();
        Map<BatchSubjectKey, Set<Long>> teachersByBatchSubject = new HashMap<>();

        for (TimetableEntity entry : entries) {
            if (entry == null || entry.getBatch() == null || entry.getSubject() == null
                    || entry.getTeacher() == null || entry.getRoom() == null || entry.getTimeSlot() == null) {
                violations.add("Timetable row has a missing batch, subject, teacher, room, or time slot.");
                continue;
            }

            Long batchId = entry.getBatch().getId();
            Long subjectId = entry.getSubject().getId();
            Long teacherId = entry.getTeacher().getId();
            Long roomId = entry.getRoom().getId();
            TimeSlotEntity slot = entry.getTimeSlot();
            String day = normalizeDay(slot.getDay());

            if (!VALID_DAYS.contains(day)) {
                violations.add("Time slot " + slot.getId() + " uses unsupported day '" + slot.getDay() + "'.");
            }
            if (slot.getStartTime() == null || slot.getEndTime() == null
                    || !slot.getEndTime().equals(VALID_PERIODS.get(slot.getStartTime()))) {
                violations.add("Time slot " + slot.getId() + " is not one of the six valid one-hour periods.");
            }

            bySlot.computeIfAbsent(new SlotKey("B", batchId, slot.getId()), ignored -> new ArrayList<>()).add(entry);
            bySlot.computeIfAbsent(new SlotKey("T", teacherId, slot.getId()), ignored -> new ArrayList<>()).add(entry);
            bySlot.computeIfAbsent(new SlotKey("R", roomId, slot.getId()), ignored -> new ArrayList<>()).add(entry);
            byBatchDay.computeIfAbsent(new BatchDayKey(batchId, day), ignored -> new ArrayList<>()).add(entry);
            byBatchSubjectDay.computeIfAbsent(
                    new BatchSubjectDayKey(batchId, subjectId, day), ignored -> new ArrayList<>()).add(entry);
            teachersByBatchSubject.computeIfAbsent(new BatchSubjectKey(batchId, subjectId), ignored -> new HashSet<>())
                    .add(teacherId);

            validateTeacherEligibility(entry, violations);
            validateRoomType(entry, violations);
        }

        for (Map.Entry<SlotKey, List<TimetableEntity>> group : bySlot.entrySet()) {
            if (group.getValue().size() > 1) {
                String resource = switch (group.getKey().type()) {
                    case "B" -> "batch";
                    case "T" -> "teacher";
                    default -> "room";
                };
                violations.add("A " + resource + " is assigned more than once in time slot "
                        + group.getKey().slotId() + ".");
            }
        }

        for (Map.Entry<BatchDayKey, List<TimetableEntity>> group : byBatchDay.entrySet()) {
            List<TimetableEntity> dayEntries = group.getValue();
            if (dayEntries.size() > 6) {
                violations.add("Batch " + group.getKey().batchId()
                        + " has more than six occupied periods on " + group.getKey().day() + ".");
            }
            validateRoomContinuity(group.getKey(), dayEntries, violations);
            validatePracticalDailyLimit(group.getKey(), dayEntries, violations);
        }

        for (Map.Entry<BatchSubjectKey, Set<Long>> group : teachersByBatchSubject.entrySet()) {
            if (group.getValue().size() > 1) {
                violations.add("Batch " + group.getKey().batchId() + " uses multiple teachers for subject "
                        + group.getKey().subjectId() + "; one teacher must handle the batch-subject for the week.");
            }
        }

        for (Map.Entry<BatchSubjectDayKey, List<TimetableEntity>> group : byBatchSubjectDay.entrySet()) {
            long nonLabPeriods = group.getValue().stream().filter(row -> !row.getRoom().isLab()).count();
            int practicalRuns = countPracticalRuns(group.getValue(), violations);
            if (nonLabPeriods + practicalRuns > 1) {
                violations.add("Batch " + group.getKey().batchId() + " has subject "
                        + group.getKey().subjectId() + " scheduled more than once on "
                        + group.getKey().day() + ".");
            }
        }

        return List.copyOf(violations);
    }

    private void validateTeacherEligibility(TimetableEntity entry, Set<String> violations) {
        TeacherEntity teacher = entry.getTeacher();
        SubjectEntity subject = entry.getSubject();
        BatchEntity batch = entry.getBatch();

        Set<Long> allowedDepartmentIds = new HashSet<>();
        if (subject.getDepartments() != null) {
            subject.getDepartments().stream()
                    .filter(department -> department != null && department.getId() != null)
                    .forEach(department -> allowedDepartmentIds.add(department.getId()));
        }
        if (allowedDepartmentIds.isEmpty() && batch.getDepartment() != null
                && batch.getDepartment().getId() != null) {
            allowedDepartmentIds.add(batch.getDepartment().getId());
        }

        Long teacherDepartmentId = teacher.getDepartment() == null ? null : teacher.getDepartment().getId();
        boolean departmentAllowed = teacherDepartmentId != null && allowedDepartmentIds.contains(teacherDepartmentId);

        // Cross-department eligibility is directional: each teaching department
        // explicitly lists the departments allowed to provide its teachers.
        if (!departmentAllowed && teacherDepartmentId != null) {
            Set<DepartmentEntity> teachingDepartments = new HashSet<>();
            if (subject.getDepartments() != null) {
                subject.getDepartments().stream()
                        .filter(department -> department != null && department.getId() != null)
                        .forEach(teachingDepartments::add);
            }
            if (teachingDepartments.isEmpty() && batch.getDepartment() != null) {
                teachingDepartments.add(batch.getDepartment());
            }

            departmentAllowed = teachingDepartments.stream()
                    .filter(department -> department.getAllowedTeacherDepartments() != null)
                    .flatMap(department -> department.getAllowedTeacherDepartments().stream())
                    .anyMatch(permittedDepartment -> permittedDepartment != null
                            && teacherDepartmentId.equals(permittedDepartment.getId()));
        }

        boolean specialized = teacher.getSpecializations() != null && teacher.getSpecializations().stream()
                .anyMatch(candidate -> candidate != null && candidate.getId() != null
                        && candidate.getId().equals(subject.getId()));

        if (!departmentAllowed || !specialized) {
            violations.add("Teacher " + teacher.getId() + " is not eligible for subject "
                    + subject.getId() + " in batch " + batch.getId()
                    + "; teacher must belong to the subject department or an explicitly permitted "
                    + "cross-department source department, and must have the subject specialization.");
        }
    }

    private void validateRoomType(TimetableEntity entry, Set<String> violations) {
        SubjectEntity subject = entry.getSubject();
        RoomEntity room = entry.getRoom();
        int practicalHours = safe(subject.getPractical());
        int nonPracticalHours = safe(subject.getLecture()) + safe(subject.getTutorial());

        if (room.isLab() && practicalHours == 0) {
            violations.add("Lab room " + room.getId() + " is assigned to a subject without practical hours.");
        }
        if (!room.isLab() && practicalHours > 0 && nonPracticalHours == 0) {
            violations.add("Practical-only subject " + subject.getId() + " is assigned to a non-lab room.");
        }
    }

    private void validateRoomContinuity(
            BatchDayKey key,
            List<TimetableEntity> entries,
            Set<String> violations) {
        List<TimetableEntity> sorted = entries.stream()
                .filter(row -> row.getTimeSlot().getStartTime() != null
                        && row.getTimeSlot().getEndTime() != null)
                .sorted(Comparator.comparing(row -> row.getTimeSlot().getStartTime()))
                .toList();

        for (int i = 1; i < sorted.size(); i++) {
            TimetableEntity previous = sorted.get(i - 1);
            TimetableEntity current = sorted.get(i);
            if (previous.getTimeSlot().getEndTime().equals(current.getTimeSlot().getStartTime())
                    && !sameId(previous.getRoom().getId(), current.getRoom().getId())) {
                violations.add("Batch " + key.batchId() + " changes rooms between adjacent periods on "
                        + key.day() + ".");
            }
        }
    }

    private void validatePracticalDailyLimit(
            BatchDayKey key,
            List<TimetableEntity> entries,
            Set<String> violations) {
        int runs = countPracticalRuns(entries, violations);
        if (runs > 1) {
            violations.add("Batch " + key.batchId() + " has more than one practical block on "
                    + key.day() + ".");
        }
    }

    private int countPracticalRuns(List<TimetableEntity> entries, Set<String> violations) {
        Map<PracticalKey, List<TimetableEntity>> byPractical = new HashMap<>();
        for (TimetableEntity entry : entries) {
            if (!entry.getRoom().isLab()
                    || entry.getTimeSlot().getStartTime() == null
                    || entry.getTimeSlot().getEndTime() == null) {
                continue;
            }
            PracticalKey key = new PracticalKey(
                    entry.getBatch().getId(),
                    entry.getSubject().getId(),
                    entry.getTeacher().getId(),
                    entry.getRoom().getId(),
                    normalizeDay(entry.getTimeSlot().getDay()));
            byPractical.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry);
        }

        int runs = 0;
        for (List<TimetableEntity> practicalEntries : byPractical.values()) {
            List<TimetableEntity> sorted = practicalEntries.stream()
                    .filter(row -> row.getTimeSlot().getStartTime() != null
                            && row.getTimeSlot().getEndTime() != null)
                    .sorted(Comparator.comparing(row -> row.getTimeSlot().getStartTime()))
                    .toList();
            if (sorted.isEmpty()) {
                continue;
            }
            int runLength = 0;
            LocalTime previousEnd = null;
            for (TimetableEntity entry : sorted) {
                LocalTime start = entry.getTimeSlot().getStartTime();
                if (previousEnd == null || !previousEnd.equals(start)) {
                    if (runLength > 0) {
                        validatePracticalRunLength(runLength, entry, violations);
                        runs++;
                    }
                    runLength = 1;
                } else {
                    runLength++;
                }
                previousEnd = entry.getTimeSlot().getEndTime();
            }
            if (runLength > 0) {
                validatePracticalRunLength(runLength, sorted.get(sorted.size() - 1), violations);
                runs++;
            }
        }
        return runs;
    }

    private void validatePracticalRunLength(int length, TimetableEntity entry, Set<String> violations) {
        if (length != 2 && length != 3) {
            violations.add("Practical block for batch " + entry.getBatch().getId()
                    + " and subject " + entry.getSubject().getId()
                    + " must occupy exactly two or three consecutive hours.");
        }
    }

    private static int safe(Integer value) {
        return value == null ? 0 : Math.max(0, value);
    }

    private static boolean sameId(Long left, Long right) {
        return left != null && left.equals(right);
    }

    private static String normalizeDay(String day) {
        return day == null ? "" : day.trim().toUpperCase();
    }

    private record SlotKey(String type, Long resourceId, Long slotId) {
    }

    private record BatchDayKey(Long batchId, String day) {
    }

    private record BatchSubjectKey(Long batchId, Long subjectId) {
    }

    private record BatchSubjectDayKey(Long batchId, Long subjectId, String day) {
    }

    private record PracticalKey(Long batchId, Long subjectId, Long teacherId, Long roomId, String day) {
    }
}
