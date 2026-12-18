# Prompt comparison results

A uses the current prompt. B uses schema only with a generic prompt. C adds descriptive metadata to B. D adds scoped business definitions to C.

## Answerable questions

The same 15 questions were scored for each configuration. Execution includes queries that returned different rows. First try counts correct results before any retry.

| Config | First try | Executed | Matched after retries | Different rows | Asked | Failed |
|---|---|---|---|---|---|---|
| A | 10 | 14 | 10/15 (67%) | 4 | 1 | 0 |
| B | 4 | 6 | 5/15 (33%) | 1 | 1 | 8 |
| C | 6 | 9 | 6/15 (40%) | 3 | 1 | 5 |
| D | 6 | 8 | 7/15 (47%) | 1 | 2 | 5 |

## Results by question

Parentheses give the number of model calls when more than one was needed. Uppercase codes identify the final validation failure. E6 is a separate ambiguity check, excluded from accuracy.

| ID | Question | A | B | C | D |
|---|---|---|---|---|---|
| H1 | Count employees | Match | FORMAT (4) | Match | Match |
| H2 | Employees earning more than 1.5 lakh | Match | Match | Match | Match |
| H3 | Employees in Bengaluru | Different rows | Different rows | Different rows | Different rows |
| H4 | Average salary by location | Match | Match | Match | Match |
| E1 | Students above 80% in Computer Science | Match | Asked (4) | Asked (2) | Asked |
| E2 | Count students in the CS department | Match | FORMAT (4) | Different rows (3) | LITERAL (4) |
| E3 | Each student with any mark above 85, once | Match | BINDING (4) | BINDING (4) | BINDING (4) |
| E4 | Student names and NLP course marks in 2026 | Asked | BINDING (4) | LITERAL (4) | Asked (2) |
| E5 | Computer Science students with at least 90% overall | Different rows | LINK (4) | LITERAL (4) | LITERAL (4) |
| S1 | Orders by status | Match | Match | Match | Match |
| S2 | Different customers with delivered orders | Different rows | LITERAL (4) | Different rows (2) | Match (2) |
| S3 | Sales value of delivered orders | Different rows | LITERAL (4) | LITERAL (4) | FORMAT (4) |
| S4 | Customers with at least six orders and their counts | Match | BINDING (4) | BINDING (4) | LITERAL (4) |
| L1 | Books by genre | Match | Match | Match | Match |
| L2 | Loans by branch | Match | Match (2) | Match | Match |
| E6 | Top five students, metric unspecified | Asked | Asked | Asked | Asked |

## Model time and token use

All 16 questions per configuration, including E6. Model time sums HTTP calls per question, including retries. Prompt and output means are per question. The warm-up is excluded.

| Config | Calls | Questions retried | Median seconds | Mean seconds | Mean prompt tokens | Mean output tokens | Total tokens |
|---|---|---|---|---|---|---|---|
| A | 16 | 0 | 4.90 | 5.20 | 1,999 | 87 | 33,379 |
| B | 44 | 10 | 13.19 | 16.25 | 3,771 | 299 | 65,120 |
| C | 35 | 8 | 6.87 | 13.79 | 3,226 | 243 | 55,511 |
| D | 33 | 7 | 5.30 | 11.47 | 3,119 | 200 | 53,098 |

## Clarification responses

- **E1 · B** Which specific department or course should be considered for the Computer Science subject?
- **E1 · C** Which metric should be used to rank students? (e.g., average marks, total marks, etc.)
- **E1 · D** Which specific course or subject within Computer Science are you interested in?
- **E4 · A** Which semester does 'Natural Language Processing' occur in 2026?
- **E4 · D** Which metric should be used to rank the students? Overall percentage or course-specific scores?
- **E6 · A** Which metric should be used to rank the students? (e.g., total marks, average marks, etc.)
- **E6 · B** Which metric should be used to rank the students? (e.g., total marks, number of courses, etc.)
- **E6 · C** Which metric should be used to rank the students? (e.g., total marks, number of courses, etc.)
- **E6 · D** Which metric should be used to rank the students? Overall percentage or course-specific scores?

## Which questions changed?

For each pair, the following question IDs changed between a correct answer and any other outcome. The ambiguity check is excluded.

| Pair | Only left matched | Only right matched |
|---|---|---|
| A vs B | H1, E1, E2, E3, S4 | None |
| B vs C | None | H1 |
| C vs D | None | S2 |
| A vs D | E1, E2, E3, S4 | S2 |

## Follow-up with the business rules section removed

A-minus retains the same schema, metric, examples and other instructions as A. It is a separate run and its calls are excluded from the tables above.

| Config | First try | Executed | Matched after retries | Different rows | Asked | Failed |
|---|---|---|---|---|---|---|
| A | 10 | 14 | 10/15 (67%) | 4 | 1 | 0 |
| A-minus | 8 | 13 | 8/15 (53%) | 5 | 0 | 2 |

| ID | Question | A | A-minus |
|---|---|---|---|
| H1 | Count employees | Match | Match |
| H2 | Employees earning more than 1.5 lakh | Match | Match |
| H3 | Employees in Bengaluru | Different rows | Different rows |
| H4 | Average salary by location | Match | Match |
| E1 | Students above 80% in Computer Science | Match | Different rows |
| E2 | Count students in the CS department | Match | Match |
| E3 | Each student with any mark above 85, once | Match | Match |
| E4 | Student names and NLP course marks in 2026 | Asked | BINDING (4) |
| E5 | Computer Science students with at least 90% overall | Different rows | Different rows |
| S1 | Orders by status | Match | Match |
| S2 | Different customers with delivered orders | Different rows | Different rows |
| S3 | Sales value of delivered orders | Different rows | Different rows |
| S4 | Customers with at least six orders and their counts | Match | BINDING (4) |
| L1 | Books by genre | Match | Match |
| L2 | Loans by branch | Match | Match |
| E6 | Top five students, metric unspecified | Asked | Asked |

A-minus asked on E6, “What criteria should be used to determine the 'top' students? For example, based on marks, credits, or some other measure?”
