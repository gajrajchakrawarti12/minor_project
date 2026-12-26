package com.backend.scheduling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.backend.batch.BatchEntity;
import com.backend.batch.BatchRepository;
import com.backend.common.exception.InvalidRequestException;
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

class GenerationServiceTest {

    private GenerationService generationService;
    private BatchRepository batchRepository;
    private DepartmentRepository departmentRepository;
    private TimeSlotRepository timeSlotRepository;
    private TeacherRepository teacherRepository;
    private TimetableRepository timetableRepository;
    private RoomRepository roomRepository;

    private DepartmentEntity csDept;
    private DepartmentEntity aiDept;
    private List<TimeSlotEntity> weekSlots;
    private RoomEntity classroom1;
    private RoomEntity classroom2;

    @BeforeEach
    void setUp() throws Exception {
        generationService = new GenerationService();
        batchRepository = mock(BatchRepository.class);
        departmentRepository = mock(DepartmentRepository.class);
        timeSlotRepository = mock(TimeSlotRepository.class);
        teacherRepository = mock(TeacherRepository.class);
        timetableRepository = mock(TimetableRepository.class);
        roomRepository = mock(RoomRepository.class);

        injectField("batchRepository", batchRepository);
        injectField("departmentRepository", departmentRepository);
        injectField("timeSlotRepository", timeSlotRepository);
        injectField("teacherRepository", teacherRepository);
        injectField("timetableRepository", timetableRepository);
        injectField("roomRepository", roomRepository);
        injectField("maxGenerationMs", 15_000L);

        csDept = new DepartmentEntity(1L, "Computer Science", "CS");
        aiDept = new DepartmentEntity(2L, "Artificial Intelligence", "AI");

        weekSlots = buildWeekdaySlots();
        classroom1 = room(1L, "Room 101", false, csDept);
        classroom2 = room(2L, "Room 102", false, csDept);

        when(timeSlotRepository.findAll()).thenReturn(weekSlots);
        when(roomRepository.findAll()).thenReturn(List.of(classroom1, classroom2));
        when(timetableRepository.findAll()).thenReturn(List.of());
        when(timetableRepository.saveAllAndFlush(org.mockito.ArgumentMatchers.anyList()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(departmentRepository.findWithAllowedTeacherDepartmentsByIdIn(anyCollection()))
                .thenReturn(List.of(csDept));
    }

    @Test
    void usesPermittedCrossDepartmentSpecialistToAvoidSingleTeacherSaturation() {
        csDept.setAllowedTeacherDepartments(Set.of(aiDept));

        // Subject requires 4 lectures across 2 batches -> 8 lectures, but only 5 slots in a 1-slot/day test.
        List<TimeSlotEntity> tightSlots = List.of(
                slot(1L, "MONDAY", "10:30", "11:30"),
                slot(2L, "TUESDAY", "10:30", "11:30"),
                slot(3L, "WEDNESDAY", "10:30", "11:30"),
                slot(4L, "THURSDAY", "10:30", "11:30"));

        SubjectEntity python = subject(10L, "Python", 4, 0, 0, csDept);
        TeacherEntity csTeacher = teacher(100L, "CS Specialist", csDept, python);
        TeacherEntity aiTeacher = teacher(200L, "AI Specialist", aiDept, python);

        BatchEntity batchA = batch(1L, "A", 2, csDept, Set.of(python));
        BatchEntity batchB = batch(2L, "B", 2, csDept, Set.of(python));

        when(timeSlotRepository.findAll()).thenReturn(tightSlots);
        when(batchRepository.findAllById(anyCollection())).thenReturn(List.of(batchA, batchB));
        when(teacherRepository.findDistinctBySpecializations_Id(10L))
                .thenReturn(List.of(csTeacher, aiTeacher));
        when(departmentRepository.findWithAllowedTeacherDepartmentsByIdIn(Set.of(1L)))
                .thenReturn(List.of(csDept));

        var generated = generationService.generateTimetable(
                new TimetableAutoGenerateRequestModel(Set.of(1L, 2L)));

        assertEquals(8, generated.size());
        long distinctTeachersUsed = generated.stream()
                .map(row -> row.getTeacherId())
                .distinct()
                .count();
        assertEquals(2, distinctTeachersUsed,
                "Permitted cross-department specialist should take one batch to avoid single-teacher collision");
    }

    @Test
    void throwsActionableInvalidRequestWhenTeacherHasNoFreeSlots() {
        List<TimeSlotEntity> twoSlots = List.of(
                slot(1L, "MONDAY", "10:30", "11:30"),
                slot(2L, "TUESDAY", "10:30", "11:30"));

        SubjectEntity algorithms = subject(20L, "Algorithms", 2, 0, 0, csDept);
        TeacherEntity onlyTeacher = teacher(101L, "Solo Teacher", csDept, algorithms);

        BatchEntity otherBatch = batch(99L, "Existing", 2, csDept, Set.of(algorithms));
        BatchEntity requestedBatch = batch(1L, "CS-A", 2, csDept, Set.of(algorithms));

        TimetableEntity occupied1 = entry(otherBatch, algorithms, onlyTeacher, classroom2, twoSlots.get(0));
        TimetableEntity occupied2 = entry(otherBatch, algorithms, onlyTeacher, classroom2, twoSlots.get(1));

        when(timeSlotRepository.findAll()).thenReturn(twoSlots);
        when(batchRepository.findAllById(anyCollection())).thenReturn(List.of(requestedBatch));
        when(teacherRepository.findDistinctBySpecializations_Id(20L)).thenReturn(List.of(onlyTeacher));
        when(timetableRepository.findAll()).thenReturn(List.of(occupied1, occupied2));
        when(roomRepository.findAll()).thenReturn(List.of(classroom1, classroom2));

        InvalidRequestException ex = assertThrows(
                InvalidRequestException.class,
                () -> generationService.generateTimetable(new TimetableAutoGenerateRequestModel(Set.of(1L))));

        assertTrue(ex.getMessage().contains("CS-A"), ex.getMessage());
        assertTrue(ex.getMessage().contains("Algorithms"), ex.getMessage());
        assertTrue(ex.getMessage().contains("eligibleTeachers=1"), ex.getMessage());
        assertTrue(ex.getMessage().contains("compatibleRooms=2"), ex.getMessage());
    }

    @Test
    void solvesFiveBatchesGloballyWithoutError() {
        SubjectEntity math = subject(30L, "Math", 2, 0, 0, csDept);
        TeacherEntity t1 = teacher(101L, "T1", csDept, math);
        TeacherEntity t2 = teacher(102L, "T2", csDept, math);

        List<BatchEntity> fiveBatches = List.of(
                batch(1L, "A", 2, csDept, Set.of(math)),
                batch(2L, "B", 2, csDept, Set.of(math)),
                batch(3L, "C", 2, csDept, Set.of(math)),
                batch(4L, "D", 2, csDept, Set.of(math)),
                batch(5L, "E", 2, csDept, Set.of(math)));

        when(batchRepository.findAllById(anyCollection())).thenReturn(fiveBatches);
        when(teacherRepository.findDistinctBySpecializations_Id(anyLong())).thenReturn(List.of(t1, t2));

        var generated = generationService.generateTimetable(
                new TimetableAutoGenerateRequestModel(Set.of(1L, 2L, 3L, 4L, 5L)));

        assertEquals(10, generated.size());
        assertFalse(generated.isEmpty());
    }

    @Test
    void throwsInvalidRequestInsteadOfRuntimeExceptionWhenNoBatchesFound() {
        when(batchRepository.findAllById(anyCollection())).thenReturn(List.of());

        InvalidRequestException ex = assertThrows(
                InvalidRequestException.class,
                () -> generationService.generateTimetable(new TimetableAutoGenerateRequestModel(Set.of(999L))));

        assertTrue(ex.getMessage().toLowerCase().contains("batches"), ex.getMessage());
    }

    private void injectField(String fieldName, Object value) throws Exception {
        Field field = GenerationService.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(generationService, value);
    }

    private List<TimeSlotEntity> buildWeekdaySlots() {
        List<String> days = List.of("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY");
        List<String[]> periods = List.of(
                new String[] { "10:30", "11:30" },
                new String[] { "11:30", "12:30" });
        List<TimeSlotEntity> list = new ArrayList<>();
        long id = 1L;
        for (String day : days) {
            for (String[] p : periods) {
                list.add(slot(id++, day, p[0], p[1]));
            }
        }
        return list;
    }

    private TimeSlotEntity slot(Long id, String day, String start, String end) {
        TimeSlotEntity entity = new TimeSlotEntity();
        entity.setId(id);
        entity.setDay(day);
        entity.setStartTime(LocalTime.parse(start));
        entity.setEndTime(LocalTime.parse(end));
        return entity;
    }

    private SubjectEntity subject(Long id, String name, int lecture, int tutorial, int practical, DepartmentEntity dept) {
        SubjectEntity entity = new SubjectEntity();
        entity.setId(id);
        entity.setName(name);
        entity.setLecture(lecture);
        entity.setTutorial(tutorial);
        entity.setPractical(practical);
        entity.setDepartments(Set.of(dept));
        return entity;
    }

    private TeacherEntity teacher(Long id, String name, DepartmentEntity dept, SubjectEntity... specs) {
        TeacherEntity entity = new TeacherEntity();
        entity.setId(id);
        entity.setName(name);
        entity.setAbbreviation("T" + id);
        entity.setDepartment(dept);
        entity.setSpecializations(Set.of(specs));
        return entity;
    }

    private BatchEntity batch(Long id, String name, int semester, DepartmentEntity dept, Set<SubjectEntity> subjects) {
        BatchEntity entity = new BatchEntity();
        entity.setId(id);
        entity.setName(name);
        entity.setSemester(semester);
        entity.setDepartment(dept);
        entity.setSubject(subjects);
        return entity;
    }

    private RoomEntity room(Long id, String name, boolean isLab, DepartmentEntity dept) {
        RoomEntity entity = new RoomEntity();
        entity.setId(id);
        entity.setName(name);
        entity.setLab(isLab);
        entity.setDepartment(dept);
        return entity;
    }

    private TimetableEntity entry(BatchEntity batch, SubjectEntity subject, TeacherEntity teacher, RoomEntity room,
            TimeSlotEntity slot) {
        TimetableEntity entity = new TimetableEntity();
        entity.setBatch(batch);
        entity.setSubject(subject);
        entity.setTeacher(teacher);
        entity.setRoom(room);
        entity.setTimeSlot(slot);
        return entity;
    }
}
