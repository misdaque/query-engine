-- Synthetic examples for a fresh local installation.
INSERT INTO academic.department (department_name)
VALUES ('Computer Science'), ('Electronics'), ('Mechanical Engineering');

INSERT INTO academic.student (student_name, department_id) VALUES
    ('Rahul', 1), ('Meera', 1), ('Anil', 1), ('Sara', 2), ('Dev', 3);

INSERT INTO academic.marks (student_id, subject, marks_obtained) VALUES
    (1, 'Mathematics', 85), (1, 'Physics', 90),
    (2, 'Mathematics', 95), (2, 'Physics', 94),
    (3, 'Mathematics', 92), (3, 'Physics', 85),
    (4, 'Mathematics', 84), (4, 'Physics', 91),
    (5, 'Mathematics', 80), (5, 'Physics', 83);

INSERT INTO hr.employee123 (employee_name, salary, location, employment_status, joining_date) VALUES
    ('Neha',   80000, 'Mumbai',    'ACTIVE',   '2023-03-01'),
    ('Aman',  110000, 'Bangalore', 'ACTIVE',   '2022-05-15'),
    ('Zoya',  220000, 'Delhi',     'ACTIVE',   '2021-07-10'),
    ('John',  150000, 'Hyderabad', 'INACTIVE', '2022-02-20'),
    ('Riya',  180000, 'Mumbai',    'ACTIVE',   '2020-11-02'),
    ('Arjun', 260000, 'Bangalore', 'ACTIVE',   '2019-09-12');
