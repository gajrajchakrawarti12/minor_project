-- ATGS source-data readiness audit.
-- Run against the loaded institutional database before a 13-department benchmark.
-- These queries report data quality; they do not modify production records.

-- 1. Department coverage. The acceptance dataset must contain 13 departments.
SELECT COUNT(*) AS department_count,
       CASE WHEN COUNT(*) = 13 THEN 'READY' ELSE 'BLOCKED: expected 13 departments' END AS status
FROM departments;

-- 2. Batch coverage by department and semester.
SELECT d.id AS department_id, d.abbreviation, d.name,
       b.semester, COUNT(b.id) AS batch_count
FROM departments d
LEFT JOIN batches b ON b.department_id = d.id
GROUP BY d.id, d.abbreviation, d.name, b.semester
ORDER BY d.id, b.semester;

-- 3. Time-slot coverage: each weekday must have exactly the six institutional periods.
WITH expected_days AS (
    SELECT 'MONDAY' AS day UNION ALL
    SELECT 'TUESDAY' UNION ALL
    SELECT 'WEDNESDAY' UNION ALL
    SELECT 'THURSDAY' UNION ALL
    SELECT 'FRIDAY'
)
SELECT expected_days.day,
       COUNT(time_slots.id) AS slot_count,
       SUM(CASE
             WHEN (time_slots.start_time = '10:30:00' AND time_slots.end_time = '11:30:00')
               OR (time_slots.start_time = '11:30:00' AND time_slots.end_time = '12:30:00')
               OR (time_slots.start_time = '12:30:00' AND time_slots.end_time = '13:30:00')
               OR (time_slots.start_time = '14:30:00' AND time_slots.end_time = '15:30:00')
               OR (time_slots.start_time = '15:30:00' AND time_slots.end_time = '16:30:00')
               OR (time_slots.start_time = '16:30:00' AND time_slots.end_time = '17:30:00')
             THEN 1 ELSE 0 END) AS valid_period_count
FROM expected_days
LEFT JOIN time_slots ON UPPER(time_slots.day) = expected_days.day
GROUP BY expected_days.day
ORDER BY FIELD(expected_days.day, 'MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY');

-- Any weekend or non-institutional day records are invalid.
SELECT id, day, start_time, end_time
FROM time_slots
WHERE UPPER(day) NOT IN ('MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY')
ORDER BY day, start_time;

-- 4. Subjects that have no explicit department mapping and no owning department.
SELECT s.id, s.name
FROM subjects s
LEFT JOIN subject_departments sd ON sd.subject_id = s.id
WHERE sd.subject_id IS NULL
  AND s.department_id IS NULL
ORDER BY s.id;

-- 5. Batch-subject combinations with no strictly eligible teacher.
-- Eligibility requires both department membership and a subject specialization.
SELECT b.id AS batch_id, b.name AS batch_name, d.abbreviation AS batch_department,
       s.id AS subject_id, s.name AS subject_name,
       COUNT(DISTINCT t.id) AS eligible_teacher_count
FROM batches b
JOIN departments d ON d.id = b.department_id
JOIN batch_subjects bs ON bs.batches_id = b.id
JOIN subjects s ON s.id = bs.subject_id
LEFT JOIN subject_departments sd ON sd.subject_id = s.id
LEFT JOIN teachers t
  ON t.department_id = COALESCE(sd.department_id, b.department_id)
LEFT JOIN teacher_specializations ts
  ON ts.teacher_id = t.id AND ts.subject_id = s.id
GROUP BY b.id, b.name, d.abbreviation, s.id, s.name
HAVING eligible_teacher_count = 0
ORDER BY b.id, s.id;

-- 6. Teacher specialization coverage.
SELECT t.id, t.name, d.abbreviation,
       COUNT(ts.subject_id) AS specialization_count
FROM teachers t
JOIN departments d ON d.id = t.department_id
LEFT JOIN teacher_specializations ts ON ts.teacher_id = t.id
GROUP BY t.id, t.name, d.abbreviation
HAVING specialization_count = 0
ORDER BY t.id;

-- 7. Room inventory by type and owning department.
SELECT CASE WHEN is_lab = b'1' THEN 'LAB' ELSE 'CLASSROOM' END AS room_type,
       COALESCE(d.abbreviation, 'COMMON') AS department,
       COUNT(*) AS room_count
FROM rooms r
LEFT JOIN departments d ON d.id = r.department_id
GROUP BY room_type, department
ORDER BY room_type, department;

-- 8. Practical workloads that cannot be decomposed into two- or three-hour blocks.
SELECT id, name, practical
FROM subjects
WHERE practical = 1
ORDER BY id;
