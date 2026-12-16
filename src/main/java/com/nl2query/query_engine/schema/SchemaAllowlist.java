package com.nl2query.query_engine.schema;

import java.util.*;

/**
 * Defines the approved demo tables, their aliases and columns, the allowed foreign key
 * relationships, and the student percentage formula used during ingestion and validation.
 */
public final class SchemaAllowlist {
    private SchemaAllowlist() {}

    public static final String EMPLOYEE = "hr.employee123",
            STUDENT = "academic.student",
            MARKS = "academic.marks",
            DEPARTMENT = "academic.department",
            TEACHERS = "academic.teachers";
    public static final String PERCENTAGE =
            "SUM(marks_obtained) * 100.0 / NULLIF(SUM(max_marks), 0)";

    /**
     * Describes a demo entity using a logical name, business description, aliases, and approved
     * physical columns.
     */
    public record Table(
            String name, String description, List<String> aliases, List<String> columns) {
        public String domain() {
            return name.equals("Employee") ? "HR" : "Education";
        }
    }

    public static final Map<String, Table> TABLES =
            Map.of(
                    EMPLOYEE,
                            new Table(
                                    "Employee",
                                    "Employee records. Salary uses stored units. List employee_id"
                                        + " and employee_name.",
                                    List.of(
                                            "employee",
                                            "employees",
                                            "emp",
                                            "empl",
                                            "employee123",
                                            "staff",
                                            "staff members"),
                                    List.of(
                                            "employee_id",
                                            "employee_name",
                                            "salary",
                                            "location",
                                            "employment_status",
                                            "joining_date")),
                    STUDENT,
                            new Table(
                                    "Student",
                                    "Students and department membership.",
                                    List.of("student", "students", "learner", "stu"),
                                    List.of("student_id", "student_name", "department_id")),
                    DEPARTMENT,
                            new Table(
                                    "Department",
                                    "Academic departments.",
                                    List.of("department", "dept"),
                                    List.of("department_id", "department_name")),
                    MARKS,
                            new Table(
                                    "Marks",
                                    "Individual exam marks. Average marks means"
                                        + " AVG(marks_obtained).",
                                    List.of("marks", "scores", "exam results"),
                                    List.of(
                                            "marks_id",
                                            "student_id",
                                            "subject",
                                            "marks_obtained",
                                            "max_marks")),
                    TEACHERS,
                            new Table(
                                    "Teachers",
                                    "Teachers",
                                    List.of("Teachers", "Faculty", "Guru"),
                                    List.of("teachers_id")));

    /**
     * Defines a directed foreign key relationship and the shared column name used to build its
     * join expression.
     */
    public record Link(String source, String target, String key) {
        public String expression() {
            return source + "." + key + " = " + target + "." + key;
        }
    }

    public static final List<Link> LINKS =
            List.of(
                    new Link(STUDENT, DEPARTMENT, "department_id"),
                    new Link(MARKS, STUDENT, "student_id"));
}
