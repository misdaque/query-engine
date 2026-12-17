-- Shared by fresh installs and the one-time upgrade of the empty UUID-only table.
ALTER TABLE academic.teachers
    ALTER COLUMN teachers_id SET DEFAULT gen_random_uuid(),
    ADD COLUMN teacher_name varchar(150) NOT NULL,
    ADD COLUMN department_id integer NOT NULL REFERENCES academic.department (department_id),
    ADD COLUMN designation varchar(50) NOT NULL,
    ADD COLUMN qualification varchar(50) NOT NULL,
    ADD COLUMN hire_date date NOT NULL,
    ADD COLUMN employment_type varchar(20) NOT NULL CHECK (employment_type IN ('FULL_TIME', 'PART_TIME'));

CREATE TABLE academic.courses (
    course_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    department_id integer NOT NULL REFERENCES academic.department (department_id),
    course_code varchar(20) NOT NULL UNIQUE,
    course_name varchar(160) NOT NULL,
    credits integer NOT NULL CHECK (credits BETWEEN 1 AND 6),
    UNIQUE (department_id, course_name)
);

CREATE TABLE academic.course_offerings (
    offering_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    course_id integer NOT NULL REFERENCES academic.courses (course_id),
    teachers_id uuid NOT NULL REFERENCES academic.teachers (teachers_id),
    academic_year integer NOT NULL CHECK (academic_year BETWEEN 1900 AND 2200),
    semester integer NOT NULL CHECK (semester BETWEEN 1 AND 2),
    room_number varchar(20) NOT NULL,
    UNIQUE (course_id, academic_year, semester)
);

CREATE TABLE academic.enrollments (
    enrollment_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    student_id integer NOT NULL REFERENCES academic.student (student_id),
    offering_id integer NOT NULL REFERENCES academic.course_offerings (offering_id),
    enrolled_on date NOT NULL,
    UNIQUE (student_id, offering_id)
);

-- Historical marks have no documented course or instructor. Keep those links null.
ALTER TABLE academic.marks ADD COLUMN enrollment_id integer
    REFERENCES academic.enrollments (enrollment_id);

CREATE INDEX idx_teachers_department ON academic.teachers (department_id);
CREATE INDEX idx_offerings_teacher ON academic.course_offerings (teachers_id);
CREATE INDEX idx_enrollments_offering ON academic.enrollments (offering_id);
CREATE INDEX idx_marks_enrollment ON academic.marks (enrollment_id);
