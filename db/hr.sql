-- Synthetic HR history for July through September 2026.
-- Run once with psql -X -v ON_ERROR_STOP=1 --single-transaction -d nl2sql_business -f db/hr.sql
-- Plain CREATE statements prevent loading sample rows into pre-existing tables.

CREATE TABLE hr.leave_requests (
    leave_request_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    employee_id integer NOT NULL REFERENCES hr.employee123 (employee_id),
    leave_type varchar(20) NOT NULL CHECK (leave_type IN ('ANNUAL', 'SICK', 'PERSONAL')),
    start_date date NOT NULL,
    end_date date NOT NULL,
    status varchar(15) NOT NULL CHECK (status IN ('APPROVED', 'REJECTED', 'PENDING')),
    CHECK (end_date >= start_date),
    UNIQUE (employee_id, start_date)
);

CREATE TABLE hr.attendance (
    attendance_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    employee_id integer NOT NULL REFERENCES hr.employee123 (employee_id),
    work_date date NOT NULL,
    status varchar(15) NOT NULL CHECK (status IN ('PRESENT', 'REMOTE', 'ON_LEAVE', 'ABSENT')),
    hours_worked numeric(4,2) NOT NULL CHECK (hours_worked BETWEEN 0 AND 24),
    CHECK ((status IN ('PRESENT', 'REMOTE')) = (hours_worked > 0)),
    UNIQUE (employee_id, work_date)
);

CREATE TABLE hr.payslips (
    payslip_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    employee_id integer NOT NULL REFERENCES hr.employee123 (employee_id),
    pay_month date NOT NULL CHECK (extract(day FROM pay_month) = 1),
    base_pay numeric(12,2) NOT NULL CHECK (base_pay >= 0),
    paid_on date NOT NULL CHECK (paid_on >= pay_month),
    UNIQUE (employee_id, pay_month)
);

-- Net pay is base_pay plus the sum of signed adjustments for that payslip.
CREATE TABLE hr.payroll_adjustments (
    adjustment_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payslip_id integer NOT NULL REFERENCES hr.payslips (payslip_id),
    adjustment_type varchar(20) NOT NULL CHECK (adjustment_type IN ('BONUS', 'ALLOWANCE', 'DEDUCTION')),
    amount numeric(12,2) NOT NULL,
    CHECK (CASE WHEN adjustment_type = 'DEDUCTION' THEN amount < 0 ELSE amount > 0 END),
    UNIQUE (payslip_id, adjustment_type)
);

-- Stagger two weekday leave requests per employee across July and August.
INSERT INTO hr.leave_requests (employee_id, leave_type, start_date, end_date, status)
SELECT e.employee_id,
       (ARRAY['ANNUAL','SICK','PERSONAL'])[1 + (e.employee_id + m.n) % 3],
       d.start_date, d.start_date + (e.employee_id + m.n) % 3,
       CASE WHEN (e.employee_id + m.n) % 4 = 0 THEN 'REJECTED' ELSE 'APPROVED' END
FROM hr.employee123 e
CROSS JOIN (VALUES (0, DATE '2026-07-06'), (1, DATE '2026-08-03')) AS m(n, first_monday)
CROSS JOIN LATERAL (
    SELECT m.first_monday + 7 * (e.employee_id % 4) + (e.employee_id + m.n) % 3 AS start_date
) d
WHERE e.joining_date IS NULL OR e.joining_date <= d.start_date;

WITH workdays AS (
    SELECT DATE '2026-07-01' + n AS work_date
    FROM generate_series(0, DATE '2026-09-30' - DATE '2026-07-01') AS days(n)
    WHERE extract(isodow FROM DATE '2026-07-01' + n) <= 5
), daily AS (
    SELECT e.employee_id, w.work_date,
           CASE
               WHEN l.leave_request_id IS NOT NULL THEN 'ON_LEAVE'
               WHEN (e.employee_id + extract(doy FROM w.work_date)) % 37 = 0 THEN 'ABSENT'
               WHEN (e.employee_id + extract(doy FROM w.work_date)) % 3 = 0 THEN 'REMOTE'
               ELSE 'PRESENT'
           END AS status
    FROM hr.employee123 e
    CROSS JOIN workdays w
    LEFT JOIN hr.leave_requests l ON l.employee_id = e.employee_id
        AND l.status = 'APPROVED' AND w.work_date BETWEEN l.start_date AND l.end_date
    WHERE e.joining_date IS NULL OR e.joining_date <= w.work_date
)
INSERT INTO hr.attendance (employee_id, work_date, status, hours_worked)
SELECT employee_id, work_date, status,
       CASE WHEN status IN ('ABSENT','ON_LEAVE') THEN 0
            ELSE 7 + ((employee_id + extract(doy FROM work_date)) % 5) * 0.5 END
FROM daily;

-- Demo salary is treated as monthly base pay in INR.
INSERT INTO hr.payslips (employee_id, pay_month, base_pay, paid_on)
SELECT e.employee_id, m.pay_month, e.salary, (m.pay_month + INTERVAL '1 month')::date - 1
FROM hr.employee123 e
CROSS JOIN (VALUES (DATE '2026-07-01'), (DATE '2026-08-01'), (DATE '2026-09-01')) AS m(pay_month)
WHERE e.joining_date IS NULL OR e.joining_date <= m.pay_month;

INSERT INTO hr.payroll_adjustments (payslip_id, adjustment_type, amount)
SELECT p.payslip_id, a.kind, round(p.base_pay * a.rate, 2)
FROM hr.payslips p
CROSS JOIN (VALUES ('DEDUCTION', -0.08), ('ALLOWANCE', 0.05), ('BONUS', 0.10)) AS a(kind, rate)
WHERE round(p.base_pay * a.rate, 2) <> 0
  AND (a.kind <> 'BONUS' OR (p.employee_id + extract(month FROM p.pay_month)) % 3 = 0);
