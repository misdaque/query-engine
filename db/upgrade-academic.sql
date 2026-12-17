-- Explicit one-time upgrade for the demo business database. No model calls.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
LOCK TABLE academic.department, academic.student, academic.marks, academic.teachers
    IN ACCESS EXCLUSIVE MODE;

SELECT EXISTS (
    SELECT FROM information_schema.columns
    WHERE table_schema = 'academic' AND table_name = 'teachers' AND column_name = 'teacher_name'
) AS upgraded
\gset
\if :upgraded
    SELECT 'academic.courses'::regclass, 'academic.course_offerings'::regclass,
           'academic.enrollments'::regclass;
    \echo Academic teaching tables already installed. No data changed.
\else
    DO $$
    BEGIN
        IF (SELECT count(*) FROM pg_attribute
            WHERE attrelid = 'academic.teachers'::regclass AND attnum > 0 AND NOT attisdropped) <> 1
           OR NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'academic.teachers'::regclass
                          AND attname = 'teachers_id' AND atttypid = 'uuid'::regtype)
           OR EXISTS (SELECT FROM pg_constraint WHERE confrelid = 'academic.teachers'::regclass) THEN
            RAISE EXCEPTION 'Expected an unreferenced teachers table with only teachers_id (uuid)';
        END IF;
    END $$;
    DELETE FROM academic.teachers;
    \ir teaching-schema.sql
    \ir teaching-data.sql
\endif
COMMIT;
