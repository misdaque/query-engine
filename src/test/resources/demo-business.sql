INSERT INTO academic.department VALUES (1,'Computer Science'),(2,'History');
INSERT INTO academic.student VALUES (1,'Test A',1),(2,'Test B',1),(3,'Test C',2),(4,'Test D',2);
INSERT INTO academic.marks (marks_id, student_id, subject, marks_obtained, max_marks) VALUES (1,1,'Math',90,100),(2,2,'Math',80,100),(3,3,'History',50,100),
    (4,3,'Math',95,100),(5,3,'Physics',92,100);
INSERT INTO hr.employee123 VALUES
(1,'Example A',80000,'Mumbai','ACTIVE',null),
(2,'Example B',150000,'Bangalore','INACTIVE',null),
(3,'Example C',250000,'Delhi','ACTIVE',null);

INSERT INTO academic.teachers (teacher_name, department_id, designation, qualification, hire_date, employment_type)
VALUES ('Test Teacher', 1, 'Professor', 'PhD', '2020-06-01', 'FULL_TIME');
INSERT INTO academic.courses (department_id, course_code, course_name, credits)
VALUES (1, 'TEST101', 'Math', 3);
INSERT INTO academic.course_offerings (course_id, teachers_id, academic_year, semester, room_number)
SELECT 1, teachers_id, 2026, 1, 'A101' FROM academic.teachers;
INSERT INTO academic.enrollments (student_id, offering_id, enrolled_on) VALUES (1, 1, '2026-01-05');
UPDATE academic.marks SET enrollment_id = 1 WHERE marks_id = 1;
