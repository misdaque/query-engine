-- Run in one transaction on the demo business database. Keep the existing seed rows.
\set ON_ERROR_STOP on
LOCK TABLE academic.department, academic.student, academic.marks,
           hr.employee123 IN SHARE ROW EXCLUSIVE MODE;

-- Use names to resolve keys because the original demo installations used different IDs.
CREATE TEMP TABLE demo_departments ON COMMIT DROP AS
SELECT department_name, n
FROM unnest(ARRAY[
    'Computer Science', 'Electronics', 'Mechanical Engineering', 'Civil Engineering', 'Mathematics',
    'Physics', 'Chemistry', 'Biology', 'Statistics', 'Economics',
    'Electrical Engineering', 'Information Technology', 'Data Science', 'Robotics', 'Architecture',
    'English', 'History', 'Geography', 'Political Science', 'Psychology',
    'Sociology', 'Philosophy', 'Commerce', 'Accounting', 'Finance',
    'Marketing', 'Business Administration', 'International Relations', 'Journalism', 'Law',
    'Environmental Science', 'Geology', 'Biotechnology', 'Microbiology', 'Biochemistry',
    'Aerospace Engineering', 'Industrial Engineering', 'Chemical Engineering', 'Materials Science', 'Design',
    'Linguistics', 'Education', 'Anthropology', 'Public Administration', 'Social Work',
    'Fine Arts', 'Music', 'Physical Education', 'Agriculture', 'Food Technology'
]) WITH ORDINALITY AS departments(department_name, n);

INSERT INTO academic.department (department_name)
SELECT d.department_name
FROM demo_departments d
WHERE NOT EXISTS (
    SELECT FROM academic.department existing WHERE existing.department_name = d.department_name
)
ORDER BY d.n;

-- Two students per department. Only attach marks to students created by this run.
WITH candidates AS (
    SELECT series.n, d.department_id,
           (ARRAY['Aarav','Isha','Vihaan','Ananya','Kabir','Diya','Adil','Nisha','Rehan','Tara'])[1 + (series.n - 1) % 10]
           || ' ' ||
           (ARRAY['Shah','Rao','Khan','Patel','Singh','Nair','Das','Ali','Sen','Bose'])[1 + (series.n - 1) / 10]
               AS student_name
    FROM generate_series(1, 100) AS series(n)
    JOIN demo_departments dd ON dd.n = 1 + (series.n - 1) % 50
    JOIN academic.department d USING (department_name)
), inserted AS (
    INSERT INTO academic.student (student_name, department_id)
    SELECT c.student_name, c.department_id
    FROM candidates c
    WHERE NOT EXISTS (
        SELECT FROM academic.student s WHERE s.student_name = c.student_name
    )
    ORDER BY c.n
    RETURNING student_id, student_name
)
INSERT INTO academic.marks (student_id, subject, marks_obtained, max_marks)
SELECT i.student_id, exam.subject, 35 + (c.n * 17 + exam.offset_score) % 66, 100
FROM inserted i
JOIN candidates c USING (student_name)
CROSS JOIN (VALUES ('Mathematics', 0), ('Physics', 23), ('English', 41)) AS exam(subject, offset_score)
WHERE c.n < 100; -- Leave one student without results for outer-join examples.

WITH candidates AS (
    SELECT n,
           (ARRAY['Aditi','Farhan','Priya','Sahil','Kavya','Imran','Maya','Vikram','Anjali','Karan'])[1 + (n - 1) % 10]
           || ' ' ||
           (ARRAY['Kapoor','Ahmed','Roy','Menon','Verma'])[1 + (n - 1) / 10] AS employee_name
    FROM generate_series(1, 50) AS series(n)
)
INSERT INTO hr.employee123 (employee_name, salary, location, employment_status, joining_date)
SELECT c.employee_name,
       40000 + (n * 13 % 50) * 4000,
       (ARRAY['Bangalore','Mumbai','Delhi','Hyderabad','Chennai'])[1 + (n - 1) % 5],
       CASE WHEN n % 4 = 0 THEN 'INACTIVE' ELSE 'ACTIVE' END,
       DATE '2018-01-01' + (n * 173 % 3100)
FROM candidates c
WHERE NOT EXISTS (
    SELECT FROM hr.employee123 e WHERE e.employee_name = c.employee_name
)
ORDER BY c.n;
