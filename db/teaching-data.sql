-- Load once, in the same transaction that creates the teaching tables.
CREATE TEMP TABLE teaching_departments ON COMMIT DROP AS
SELECT department_name, n
FROM unnest(ARRAY['Artificial Intelligence', 'Cybersecurity', 'Biomedical Engineering',
                  'Renewable Energy', 'Applied Psychology'])
    WITH ORDINALITY AS departments(department_name, n);

INSERT INTO academic.department (department_name)
SELECT department_name FROM teaching_departments ORDER BY n
ON CONFLICT (department_name) DO NOTHING;

-- Keep the IDs returned by INSERT so only new students receive new marks.
CREATE TEMP TABLE new_students ON COMMIT DROP AS
WITH inserted AS (
    INSERT INTO academic.student (student_name, department_id)
    SELECT (ARRAY['Aisha','Dhruv','Ira','Kabir','Lina','Neel','Rhea','Samir','Veda','Zain',
                  'Ayaan','Naina','Vivaan','Myra','Varun','Nida','Akash','Sana','Devika','Omar'])[s.n]
           || ' ' || (ARRAY['Reddy','Mehta','Iqbal','Pillai','Saxena'])[td.n],
           d.department_id
    FROM teaching_departments td
    JOIN academic.department d USING (department_name)
    CROSS JOIN generate_series(1, 20) AS s(n)
    ORDER BY td.n, s.n
    RETURNING student_id
)
SELECT student_id FROM inserted;

-- Two instructors and two courses per department, including the original departments.
CREATE TEMP TABLE teaching_plan ON COMMIT DROP AS
WITH numbered AS (
    SELECT d.department_id, d.department_name, slot,
           row_number() OVER (ORDER BY d.department_id, slot)::integer - 1 AS n
    FROM academic.department d CROSS JOIN generate_series(1, 2) AS slots(slot)
)
SELECT *, gen_random_uuid() AS teachers_id,
       'D' || department_id || '-' || (100 + slot) AS course_code,
       CASE
           WHEN department_name = 'Computer Science' THEN (ARRAY['Data Structures','Database Systems'])[slot]
           WHEN department_name = 'Artificial Intelligence' THEN (ARRAY['Machine Learning','Natural Language Processing'])[slot]
           WHEN department_name = 'Cybersecurity' THEN (ARRAY['Network Security','Digital Forensics'])[slot]
           WHEN department_name = 'Biomedical Engineering' THEN (ARRAY['Medical Imaging','Biomechanics'])[slot]
           WHEN department_name = 'Renewable Energy' THEN (ARRAY['Solar Energy','Wind Energy'])[slot]
           WHEN department_name = 'Applied Psychology' THEN (ARRAY['Cognitive Psychology','Behavioral Science'])[slot]
           ELSE (ARRAY['Introduction to ', 'Advanced '])[slot] || department_name
       END AS course_name
FROM numbered;

INSERT INTO academic.teachers
    (teachers_id, teacher_name, department_id, designation, qualification, hire_date, employment_type)
SELECT teachers_id,
       (ARRAY['Aditi','Kunal','Fatima','Vijay','Leela','Irfan','Pooja','Arvind','Sneha','Manish',
              'Ritika','Harish','Simran','Pranav','Shreya'])[1 + n % 15] || ' ' ||
       (ARRAY['Bhat','Sheikh','Gupta','Joshi','Iyer','Dasgupta','Fernandes','Malik'])[1 + (n / 15) % 8],
       department_id,
       (ARRAY['Professor','Assistant Professor','Associate Professor','Lecturer'])[1 + n % 4],
       CASE WHEN n % 4 = 3 THEN 'Masters' ELSE 'PhD' END,
       DATE '2007-06-01' + (n * 179 % 6200),
       CASE WHEN n % 5 = 4 THEN 'PART_TIME' ELSE 'FULL_TIME' END
FROM teaching_plan;

INSERT INTO academic.courses (department_id, course_code, course_name, credits)
SELECT department_id, course_code, course_name, 2 + slot FROM teaching_plan ORDER BY n;

INSERT INTO academic.course_offerings (course_id, teachers_id, academic_year, semester, room_number)
SELECT c.course_id, p.teachers_id, 2026, p.slot, 'R-' || (101 + p.n)
FROM teaching_plan p JOIN academic.courses c USING (course_code)
ORDER BY p.n;

INSERT INTO academic.enrollments (student_id, offering_id, enrolled_on)
SELECT s.student_id, o.offering_id,
       CASE WHEN o.semester = 1 THEN DATE '2026-01-05' ELSE DATE '2026-07-06' END
FROM academic.student s
JOIN academic.courses c USING (department_id)
JOIN academic.course_offerings o USING (course_id)
ORDER BY s.student_id, o.offering_id;

INSERT INTO academic.marks (student_id, subject, marks_obtained, max_marks, enrollment_id)
SELECT e.student_id, c.course_name, 35 + (e.student_id * 17 + o.semester * 23) % 66, 100, e.enrollment_id
FROM new_students n
JOIN academic.enrollments e USING (student_id)
JOIN academic.course_offerings o USING (offering_id)
JOIN academic.courses c USING (course_id)
ORDER BY e.enrollment_id;
