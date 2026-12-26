package com.backend.scheduling;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.backend.batch.BatchEntity;
import com.backend.department.DepartmentEntity;
import com.backend.room.RoomEntity;
import com.backend.subject.SubjectEntity;
import com.backend.teacher.TeacherEntity;
import com.backend.timetable.TimetableEntity;
import com.backend.timeslot.TimeSlotEntity;

class TimetableConstraintValidatorTest {

    private TimetableConstraintValidator validator;
    private DepartmentEntity department;
    private BatchEntity batch;
    private SubjectEntity practicalSubject;
    private TeacherEntity teacher;
    private RoomEntity lab;

    @BeforeEach
    void setUp() {
        validator = new TimetableConstraintValidator();

        department = new DepartmentEntity();
        department.setId(1L);
        department.setName("Computer Science");
        department.setAbbreviation("CS");

        batch = new BatchEntity();
        batch.setId(10L);
        batch.setName("A");
        batch.setDepartment(department);

        practicalSubject = subject(20L, "Programming Lab", 0, 0, 2);
        teacher = teacher(30L, department, practicalSubject);
        lab = room(40L, true);
    }

    @Test
    void acceptsAValidTwoHourPracticalBlock() {
        List<TimetableEntity> entries = List.of(
                row(batch, practicalSubject, teacher, lab, slot(1L, "MONDAY", "10:30", "11:30")),
                row(batch, practicalSubject, teacher, lab, slot(2L, "MONDAY", "11:30", "12:30")));

        assertTrue(validator.validate(entries).isEmpty());
    }

    @Test
    void rejectsOneHourPracticalAndWeekendSlots() {
        List<TimetableEntity> entries = List.of(
                row(batch, practicalSubject, teacher, lab, slot(3L, "SATURDAY", "10:30", "11:30")));

        List<String> violations = validator.validate(entries);

        assertTrue(violations.stream().anyMatch(message -> message.contains("unsupported day")));
        assertTrue(violations.stream().anyMatch(message -> message.contains("two or three consecutive hours")));
    }

    @Test
    void rejectsTeacherWhoDoesNotMatchDepartmentAndSpecialization() {
        DepartmentEntity otherDepartment = new DepartmentEntity();
        otherDepartment.setId(2L);
        SubjectEntity unrelatedSubject = subject(21L, "Unrelated", 1, 0, 0);
        TeacherEntity ineligibleTeacher = teacher(31L, otherDepartment, unrelatedSubject);
        RoomEntity classroom = room(41L, false);
        SubjectEntity lectureSubject = subject(22L, "Algorithms", 1, 0, 0);

        List<TimetableEntity> entries = List.of(
                row(batch, lectureSubject, ineligibleTeacher, classroom,
                        slot(4L, "MONDAY", "10:30", "11:30")));

        assertTrue(validator.validate(entries).stream()
                .anyMatch(message -> message.contains("explicitly permitted")
                        && message.contains("subject specialization")));
    }

    @Test
    void acceptsQualifiedTeacherFromExplicitlyPermittedDepartment() {
        DepartmentEntity externalDepartment = new DepartmentEntity();
        externalDepartment.setId(2L);
        externalDepartment.setName("Information Technology");
        externalDepartment.setAbbreviation("IT");
        department.setAllowedTeacherDepartments(Set.of(externalDepartment));

        SubjectEntity databaseSubject = subject(22L, "Database Systems", 1, 0, 0);
        TeacherEntity externalTeacher = teacher(31L, externalDepartment, databaseSubject);
        RoomEntity classroom = room(41L, false);

        List<TimetableEntity> entries = List.of(
                row(batch, databaseSubject, externalTeacher, classroom,
                        slot(4L, "MONDAY", "10:30", "11:30")));

        assertTrue(validator.validate(entries).isEmpty());
    }

    @Test
    void rejectsQualifiedTeacherFromUnpermittedDepartment() {
        DepartmentEntity externalDepartment = new DepartmentEntity();
        externalDepartment.setId(3L);
        SubjectEntity databaseSubject = subject(22L, "Database Systems", 1, 0, 0);
        TeacherEntity externalTeacher = teacher(31L, externalDepartment, databaseSubject);
        RoomEntity classroom = room(41L, false);

        List<TimetableEntity> entries = List.of(
                row(batch, databaseSubject, externalTeacher, classroom,
                        slot(4L, "MONDAY", "10:30", "11:30")));

        assertTrue(validator.validate(entries).stream()
                .anyMatch(message -> message.contains("explicitly permitted")));
    }

    @Test
    void rejectsRoomChangeBetweenAdjacentClasses() {
        SubjectEntity first = subject(22L, "Algorithms", 1, 0, 0);
        SubjectEntity second = subject(23L, "Database Systems", 1, 0, 0);
        TeacherEntity firstTeacher = teacher(32L, department, first);
        TeacherEntity secondTeacher = teacher(33L, department, second);
        RoomEntity firstRoom = room(42L, false);
        RoomEntity secondRoom = room(43L, false);

        List<TimetableEntity> entries = List.of(
                row(batch, first, firstTeacher, firstRoom, slot(5L, "TUESDAY", "10:30", "11:30")),
                row(batch, second, secondTeacher, secondRoom, slot(6L, "TUESDAY", "11:30", "12:30")));

        assertTrue(validator.validate(entries).stream()
                .anyMatch(message -> message.contains("changes rooms between adjacent periods")));
    }

    @Test
    void rejectsTeacherCollisionInSameTimeSlot() {
        BatchEntity otherBatch = new BatchEntity();
        otherBatch.setId(11L);
        otherBatch.setName("B");
        otherBatch.setDepartment(department);
        SubjectEntity otherSubject = subject(24L, "Data Structures", 1, 0, 0);
        teacher.setSpecializations(Set.of(practicalSubject, otherSubject));
        RoomEntity classroomOne = room(44L, false);
        RoomEntity classroomTwo = room(45L, false);
        TimeSlotEntity sharedSlot = slot(7L, "WEDNESDAY", "10:30", "11:30");

        List<TimetableEntity> entries = List.of(
                row(batch, practicalSubject, teacher, lab, sharedSlot),
                row(otherBatch, otherSubject, teacher, classroomTwo, sharedSlot));

        assertFalse(validator.validate(entries).isEmpty());
        assertTrue(validator.validate(entries).stream()
                .anyMatch(message -> message.contains("teacher is assigned more than once")));
    }

    private SubjectEntity subject(Long id, String name, int lectures, int tutorials, int practicals) {
        SubjectEntity subject = new SubjectEntity();
        subject.setId(id);
        subject.setName(name);
        subject.setLecture(lectures);
        subject.setTutorial(tutorials);
        subject.setPractical(practicals);
        subject.setDepartments(Set.of(department));
        return subject;
    }

    private TeacherEntity teacher(Long id, DepartmentEntity teacherDepartment, SubjectEntity specialization) {
        TeacherEntity value = new TeacherEntity();
        value.setId(id);
        value.setName("Teacher " + id);
        value.setDepartment(teacherDepartment);
        value.setSpecializations(Set.of(specialization));
        return value;
    }

    private RoomEntity room(Long id, boolean isLab) {
        RoomEntity value = new RoomEntity();
        value.setId(id);
        value.setName("Room " + id);
        value.setLab(isLab);
        return value;
    }

    private TimeSlotEntity slot(Long id, String day, String start, String end) {
        TimeSlotEntity value = new TimeSlotEntity();
        value.setId(id);
        value.setDay(day);
        value.setStartTime(LocalTime.parse(start));
        value.setEndTime(LocalTime.parse(end));
        return value;
    }

    private TimetableEntity row(
            BatchEntity rowBatch,
            SubjectEntity subject,
            TeacherEntity rowTeacher,
            RoomEntity room,
            TimeSlotEntity timeSlot) {
        TimetableEntity value = new TimetableEntity();
        value.setBatch(rowBatch);
        value.setSubject(subject);
        value.setTeacher(rowTeacher);
        value.setRoom(room);
        value.setTimeSlot(timeSlot);
        return value;
    }
}
