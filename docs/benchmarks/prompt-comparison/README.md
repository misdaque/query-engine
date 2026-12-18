# Does the query engine need hardcoded business rules?

[Scorecard by question](results.md) · [Experiment design and reproduction](method.md) · [Model attempts](attempts.jsonl) · [Follow-up attempts](without-block.jsonl)

## What the main run found

On 18 December 2026, the current prompt returned the reference result for 10 of 15 answerable questions. The schema-only configuration matched 5, adding descriptive metadata brought that to 6, and adding scoped definitions brought it to 7. A separate ambiguous ranking question prompted an appropriate clarification from all four configurations. The live benchmark ran 64 trials and made 128 scored local model calls. It disabled both semantic cache reads and application-specific shortcuts.

**Execution did not guarantee correctness.** A executed 14 queries, of which four gave different results. D executed eight, of which one gave a different result. Its lower number of wrong results came with more questions left unanswered. The model did not have access to results or expected answers to detect an incorrect but valid query.

**Shorter prompts did not save tokens overall.** B averaged 1,318 input tokens on the first call versus 1,999 for A, but it needed a retry on 10 of 16 questions. Including retries and completions, B consumed 65,120 tokens against A's 33,379. Only two of 25 retried trials across B, C and D recovered a correct result, on L2 and S2.

**A's advantage was concentrated in the academic questions.** Three of its four wins over D were E1, E2 and E3, all close to examples already in A. Outside Education, A and D each matched 7 of 10 questions. A succeeded on the customer order threshold and D succeeded on the count of customers with delivered orders. This is a small, single-model comparison. It cannot establish the best prompt across an enterprise catalog.

## What changed when only BUSINESS RULES was removed

The follow-up retained all worked examples and the approved percentage formula. It matched 8 of 15 reference answers versus 10 of 15 for A. Two previously correct answers changed.

- **E1** returned zero students instead of three because the model added an enrollment join. It did so even with the worked example still in the prompt.
- **S4** failed parameter validation on all four calls. The block does not define a customer order threshold, so this change is evidence of sensitivity to the wording of the prompt. It does not establish a need for a sales rule.

E4 changed from a clarification to a parameter failure. Neither answered the question. All other outcomes kept the same category. The comparison used one run of each configuration. It cannot isolate which sentence in the removed block influenced a given answer.

## Recommendation

Keep the current prompt as a baseline. Retain generic examples of valid parameter bindings, membership checks and aggregate filters. Supply only the relevant approved business definitions for a question. Enforce critical join choices, metric definitions and known value mappings in the engine. Avoid expanding the system prompt for every new table.

Before changing the production prompt, repeat the comparison with unseen questions and the same number of generic worked examples across configurations. Track silent wrong answers separately from validation failures. The four-way comparison changed both examples and business context, so its full five-question gap between A and B cannot be attributed to business rules alone.

## Where business context mattered

**A stored value can change the answer even when the SQL looks right.** In S2, the current prompt and the metadata prompt produced a distinct count of customers with a matching order status. Both used `Delivered`, which matched zero customers. D used `DELIVERED` and matched all 907 qualifying customers. The enriched schema alone supplied no list of accepted status values. A made the same capitalization error when summing delivered sales in S3. None of the four configurations matched the sales reference for that question.

**A spelling hint was insufficient.** In H3, all four configurations bound `Bengaluru`, including D, which explicitly supplied the stored spelling. That returned no employees. A direct check with `Bangalore` found 12. For a known field and alias, resolve the value deterministically before execution and verify the binding. The benchmark deliberately disables the existing employee helper to measure the model itself.

**Two kinds of academic context were easy to confuse.** For E2, C looked for a department literally called `CS` and returned zero. The stored value `Computer Science` matched five students. For E1, the intended result uses all relevant marks for students in that department, including historical marks without an enrollment. There are 307 marks with no enrollment in the database as a whole. The current prompt contains an almost identical worked example and found all three students. B, C and D requested clarification. One of those questions asked about ranking, which the request never mentioned.

For E5, A used the right inclusive comparison but joined through enrollments. That excluded historical scores and returned zero students instead of two. The other configurations failed validation. The regular application already narrows the available join paths for department-wide percentages. The benchmark intentionally bypassed that safeguard to isolate model behavior.

**General knowledge was enough for some conversions.** All four configurations bound 150,000 for 1.5 lakh and returned the same 25 employees. All four correctly grouped orders by status and books by genre. Repeating these task instructions for every table would add maintenance without an observed benefit on those cases.

## Interpreting failures

A rejected response and an executed query that returns the wrong answer pose different problems. One can leave the user without an answer. The other can present an incorrect answer with no error. On E3, for example, the generic configurations failed parameter validation repeatedly. A correctly returned 119 students. That gap alone does not establish that a business definition was missing. The baseline also contains a worked example of a typed score filter and a membership lookup.

The L2 results illustrate another limit of this dataset. All five branches have loans. Every configuration matched the reference using an inner join, even though an inner join would drop a branch with no loans. A future benchmark should include branches with zero loans, employees exactly at each threshold, and examples where multiple entities share a display name.

B also matched H4 with an unnecessary inner join from employees to payslips. That join weights each employee by their number of payslips and drops anyone without a payslip. For example, two salaries of 100 and 200 have a mean of 150. If the first employee has two payslips and the second has one, that join produces a mean of 133.33. The result table records the observed snapshot match, while this review flags a logic defect.
