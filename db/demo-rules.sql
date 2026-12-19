-- Optional data for the four synthetic schemas. Install only in the knowledge database.
INSERT INTO public.business_rule
    (rule_key, applies_to, required_columns, phrases, definition, priority, is_approved, multiplier)
VALUES
    ('hr.employee-list', '{hr.employee123}', '{hr.employee123.employee_id,hr.employee123.employee_name}', '{}',
     'Employee lists default to employee_id and employee_name unless other fields are requested.', 0, true, NULL),
    ('hr.salary', '{hr.employee123}', '{hr.employee123.salary}', '{salary,salaries,earning,earn,paid,pay}',
     'Salary comparisons use stored salary units.', 10, true, NULL),
    ('hr.salary-lakh', '{hr.employee123}', '{hr.employee123.salary}', '{lakh,lakhs}',
     'Salary amounts in lakh or lakhs are converted to stored salary units.', 100, true, 100000),

    ('academic.student-list', '{academic.student}', '{academic.student.student_id,academic.student.student_name}', '{}',
     'Student lists default to student_id and student_name unless other fields are requested. Listing all students requires no ranking or clarification.', 0, true, NULL),
    ('academic.cs', '{academic.student,academic.department}', '{academic.department.department_name}',
     '{cs,"computer science"}',
     'For departments, CS means department_name = Computer Science (VARCHAR). For students in CS or Computer Science, use their department unless a subject or course is explicit.', 50, true, NULL),
    ('academic.percentage', '{academic.student,academic.marks}', '{academic.marks.marks_obtained,academic.marks.max_marks}',
     '{%,percent,percentage,percentages,"per cent"}',
     'Overall percentages group all relevant marks per student. Raw marks are not percentages. No approved derived percentage is available. Ask for clarification about a stored measure instead of inventing a formula.', 100, true, NULL),
    ('academic.mark-history', '{academic.student,academic.marks}', '{academic.marks.student_id,academic.student.student_id,academic.marks.enrollment_id}',
     '{marks,scores,scored,%,percent,percentage,percentages,"per cent"}',
     'Historical marks may lack enrollment. Overall results including department filters join marks directly to student by student_id. Use enrollment_id only for explicit course, enrollment, semester or teacher questions.', 40, true, NULL),
    ('academic.average', '{academic.student,academic.marks}', '{academic.marks.marks_obtained}',
     '{average,avg,mean}', 'Average marks means AVG(marks_obtained) over individual marks records.', 50, true, NULL),

    ('sales.delivered', '{sales.orders,sales.customers,sales.order_items}', '{sales.orders.status}', '{delivered}',
     'Delivered orders have status DELIVERED.', 50, true, NULL),
    ('sales.value', '{sales.orders,sales.order_items,sales.customers,sales.products}', '{sales.order_items.line_total}',
     '{"sales value","order value","total sales",revenue,"total spend"}',
     'Sales value in INR is SUM(line_total) from order_items at purchase prices.', 50, true, NULL),
    ('library.loan-count', '{library.loans,library.books,library.members,library.branches}', '{library.loans.loan_id}',
     '{loans,checkouts,"times borrowed"}',
     'Each loan_id represents one checkout. A book may be borrowed repeatedly. Count loan_id for checkout counts, including zero for unmatched records when requested.', 10, true, NULL);
