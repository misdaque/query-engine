"""Read the live test's JSON lines and write a Markdown scorecard to stdout."""
from collections import defaultdict
from pathlib import Path
from statistics import mean, median
import json
import sys

ARMS = "ABCD"
QUESTIONS = {
    "H1": "Count employees",
    "H2": "Employees earning more than 1.5 lakh",
    "H3": "Employees in Bengaluru",
    "H4": "Average salary by location",
    "E1": "Students above 80% in Computer Science",
    "E2": "Count students in the CS department",
    "E3": "Each student with any mark above 85, once",
    "E4": "Student names and NLP course marks in 2026",
    "E5": "Computer Science students with at least 90% overall",
    "S1": "Orders by status",
    "S2": "Different customers with delivered orders",
    "S3": "Sales value of delivered orders",
    "S4": "Customers with at least six orders and their counts",
    "L1": "Books by genre",
    "L2": "Loans by branch",
    "E6": "Top five students, metric unspecified",
}
ANSWERABLE = [q for q in QUESTIONS if q != 'E6']
runs = defaultdict(list)
source = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).with_name("attempts.jsonl")
for line in source.read_text().splitlines():
    row = json.loads(line)
    attempts = runs[row["case"], row["arm"]]
    assert row["attempt"] == len(attempts)+1 <= 4
    attempts.append(row)
assert set(runs) == {(q, a) for q in QUESTIONS for a in ARMS}, "Missing or extra trials"
for q in QUESTIONS:
    assert len({runs[q, a][-1]["referenceRows"] for a in ARMS}) == 1


def table(headers, rows):
    print("| " + " | ".join(headers) + " |")
    print("|" + "---|" * len(headers))
    for row in rows:
        print("| " + " | ".join(map(str, row)) + " |")
    print()


def score(a):
    trials = [runs[q, a] for q in ANSWERABLE]
    states = [trial[-1]["status"] for trial in trials]
    good = states.count("MATCH")
    wrong = states.count("MISMATCH")
    ask = states.count("CLARIFICATION_REQUIRED")
    first = sum(t[0]["status"] == "MATCH" for t in trials)
    return [a, first, good + wrong, f"{good}/15 ({good/15:.0%})", wrong, ask, 15-good-wrong-ask]


def cost(a):
    trials = [runs[q, a] for q in QUESTIONS]
    def totals(key):
        return [sum(row[key] for row in t) for t in trials]
    seconds = [v/1000 for v in totals("ms")]
    prompt, completion = totals("promptTokens"), totals("completionTokens")
    return [a, sum(len(t) for t in trials), sum(len(t)>1 for t in trials),
            f"{median(seconds):.2f}", f"{mean(seconds):.2f}",
            f"{mean(prompt):,.0f}", f"{mean(completion):,.0f}", f"{sum(prompt)+sum(completion):,}"]


def result(q, a):
    trial = runs[q, a]
    code = trial[-1]["status"]
    name = {"MATCH": "Match", "MISMATCH": "Different rows", "CLARIFICATION_REQUIRED": "Asked"}.get(code, code)
    return name if len(trial)==1 else f"{name} ({len(trial)})"


print("# Prompt comparison results\n")
print("A uses the current prompt. B uses schema only with a generic prompt. C adds descriptive metadata to B. D adds scoped business definitions to C.\n")
print("## Answerable questions\n")
print("The same 15 questions were scored for each configuration. Execution includes queries that returned different rows. First try counts correct results before any retry.\n")
table(["Config", "First try", "Executed", "Matched after retries", "Different rows", "Asked", "Failed"],
      [score(a) for a in ARMS])
print("## Results by question\n")
print("Parentheses give the number of model calls when more than one was needed. Uppercase codes identify the final validation failure. E6 is a separate ambiguity check, excluded from accuracy.\n")
table(["ID", "Question", "A", "B", "C", "D"],
      [[q, label]+[result(q, a) for a in ARMS] for q, label in QUESTIONS.items()])
print("## Model time and token use\n")
print("All 16 questions per configuration, including E6. Model time sums HTTP calls per question, including retries. Prompt and output means are per question. The warm-up is excluded.\n")
table(["Config", "Calls", "Questions retried", "Median seconds", "Mean seconds",
       "Mean prompt tokens", "Mean output tokens", "Total tokens"], [cost(a) for a in ARMS])
print("## Clarification responses\n")
for q in QUESTIONS:
    for a in ARMS:
        final = runs[q, a][-1]
        if "clarification" in final:
            print(f'- **{q} · {a}** {final["clarification"]}')

print("\n## Which questions changed?\n")
print("For each pair, the following question IDs changed between a correct answer and any other outcome. The ambiguity check is excluded.\n")
def paired(left, right):
    def wins(a, b):
        return ", ".join(q for q in ANSWERABLE if runs[q,a][-1]["status"] == "MATCH"
                         and runs[q,b][-1]["status"] != "MATCH") or "None"
    return [left + " vs " + right, wins(left,right), wins(right,left)]

table(["Pair", "Only left matched", "Only right matched"],
      [paired(a,b) for a,b in [("A","B"), ("B","C"), ("C","D"), ("A","D")]])

supplement = Path(sys.argv[2]) if len(sys.argv) > 2 else source.with_name("without-block.jsonl")
if supplement.exists():
    for line in supplement.read_text().splitlines():
        r = json.loads(line)
        assert r["arm"] == "A-minus"
        assert r["referenceRows"] == runs[r["case"], "A"][0]["referenceRows"]
        trials = runs[r["case"], r["arm"]]
        assert r["attempt"] == len(trials)+1 <= 4
        trials.append(r)
    assert all(runs[q,"A-minus"] for q in QUESTIONS)
    print("## Follow-up with the business rules section removed\n")
    print("A-minus retains the same schema, metric, examples and other instructions as A. It is a separate run and its calls are excluded from the tables above.\n")
    table(["Config", "First try", "Executed", "Matched after retries", "Different rows", "Asked", "Failed"],
          [score("A"),score("A-minus")])
    table(["ID", "Question", "A", "A-minus"],
          [[q, label, result(q,"A"), result(q,"A-minus")] for q,label in QUESTIONS.items()])
    if "clarification" in runs["E6","A-minus"][-1]:
        print("A-minus asked on E6, “" + runs["E6","A-minus"][-1]["clarification"] + "”")
