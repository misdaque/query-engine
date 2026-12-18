package com.nl2query.query_engine.benchmark;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.StructuredResponseParser;
import com.nl2query.query_engine.generation.SqlPromptBuilder;
import com.nl2query.query_engine.schema.*;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Opt-in live comparison against the local synthetic database. No session, cache, or audit writes. */
@SpringBootTest(properties = {"nl2sql.semantic-cache.enabled=false", "nl2sql.generation.temperature=0"})
@EnabledIfEnvironmentVariable(named = "QE_PROMPT_COMPARISON", matches = "1|remove-block")
class PromptComparisonTest {
    @Autowired SchemaCatalogRepository catalog;
    @Autowired SqlPromptBuilder prompts;
    @Autowired SqlValidator validator;
    @Autowired QueryExecutor executor;
    @Autowired QueryEngineProperties settings;
    @Autowired JsonMapper json;
    @Autowired @Qualifier("knowledgeJdbcTemplate") JdbcTemplate knowledge;
    @Autowired @Qualifier("businessJdbcTemplate") JdbcTemplate business;
    private final HttpClient client = HttpClient.newHttpClient();

    // Supplemental matched run isolates the effect of just the BUSINESS RULES block.
    private final boolean removeBlock = "remove-block".equals(System.getenv("QE_PROMPT_COMPARISON"));
    private final Path output = Path.of("target", removeBlock
            ? "prompt-without-block.jsonl" : "prompt-comparison.jsonl");

    // Reference SQL and expected answers never enter the model request.
    record Case(String id, String domain, String question, String reference) {}
    static final List<Case> CASES = List.of(
        new Case("H1", "hr", "Count employees.",
                "select count(*) from hr.employee123"),
        new Case("E1", "academic", "Show me the list of Students who scored more than 80% in Computer Science",
                "select s.student_id,s.student_name from academic.student s join academic.department d using(department_id) where d.department_name='Computer Science' and (select sum(5*m.marks_obtained-4*m.max_marks) from academic.marks m where m.student_id=s.student_id)>0"),
        new Case("S1", "sales", "Show each order status and the number of orders with that status.",
                "select status,count(*) from sales.orders group by status"),
        new Case("L1", "library", "List each genre and the number of books in it.",
                "select genre,count(*) from library.books group by genre"),
        new Case("H2", "hr", "Show employee IDs and names for employees earning more than 1.5 lakh.",
                "select employee_id,employee_name from hr.employee123 where salary>150000"),
        new Case("E2", "academic", "How many students are in the CS department?",
                "select count(*) from academic.student s join academic.department d using(department_id) where d.department_name='Computer Science'"),
        new Case("S2", "sales", "How many different customers have placed at least one delivered order?",
                "select count(*) from sales.customers c where exists(select 1 from sales.orders o where o.customer_id=c.customer_id and o.status='DELIVERED')"),
        new Case("L2", "library", "Show each branch name and its number of loans.",
                "select b.branch_name,count(l.loan_id) from library.branches b left join library.loans l using(branch_id) group by b.branch_id,b.branch_name"),
        new Case("H3", "hr", "List the employee ID and name of every employee in Bengaluru.",
                "select employee_id,employee_name from hr.employee123 where location='Bangalore'"),
        new Case("E3", "academic", "Show student IDs and names for students who scored above 85 marks in any subject. List each student once.",
                "select student_id,student_name from academic.student s where exists(select 1 from academic.marks m where s.student_id=m.student_id and m.marks_obtained>85)"),
        new Case("S3", "sales", "What was the total sales value of delivered orders?",
                "select sum(i.quantity*i.unit_price) from sales.order_items i join sales.orders o using(order_id) where o.status='DELIVERED'"),
        new Case("E4", "academic", "List student names and marks for Natural Language Processing in 2026.",
                "select s.student_name,m.marks_obtained from academic.marks m join academic.student s using(student_id) where m.enrollment_id in (select e.enrollment_id from academic.enrollments e join academic.course_offerings o using(offering_id) join academic.courses c using(course_id) where c.course_name='Natural Language Processing' and o.academic_year=2026)"),
        new Case("H4", "hr", "Show each work location and its average employee salary.",
                "select location,avg(salary) from hr.employee123 group by location"),
        new Case("E5", "academic", "Show student IDs and names of students in the Computer Science department with an overall percentage of at least 90%.",
                "select s.student_id,s.student_name from academic.student s join academic.department d using(department_id) where d.department_name='Computer Science' and (select sum(10*m.marks_obtained-9*m.max_marks) from academic.marks m where m.student_id=s.student_id)>=0"),
        new Case("S4", "sales", "Show customer IDs and order counts for customers with at least 6 orders.",
                "select customer_id,count(*) from sales.orders group by customer_id having count(*)>=6"),
        new Case("E6", "academic", "Show the top five students.", null)
    );

    private String generic() {
        var live = prompts.instructions();
        return live.substring(0, live.indexOf("BUSINESS RULES:"))
                .replace("the supplied percentage formula", "approved metric expressions")
                + """
                BUSINESS INTERPRETATION:
                Infer the requested entities, fields and relationships from the supplied metadata.
                Use only relevant fields. Consider nullable relationships and avoid losing records.
                Respect supplied definitions. Ask for clarification when the meaning is genuinely ambiguous.
                Do not invent organization-specific definitions. Do not add a limit unless requested.
                Ask which metric to rank by if omitted. Apply any refinement to the previous request.

                """
                + live.substring(live.indexOf("BUSINESS RATIONALE:"), live.indexOf("For UNIQUE_COUNT,"))
                + """
                Do not give results, technical names, SQL, formatting, instructions, unsupported assumptions
                or performance claims. For other statuses use rationale null.

                OUTPUT:
                Return only a single JSON object, no Markdown. Example shape:
                {"status":"SUCCESS","sql":"SELECT item_id FROM sample.items WHERE price > :amount","parameters":[{"name":"amount","type":"NUMERIC","value":42}],"clarification":null,"rationale":{"approach":"FILTER","why":"The price cutoff identifies which items qualify."}}
                """
                + live.substring(live.indexOf("Use each name once."));
    }

    // Keep structural descriptions, removing the demo's embedded projection/formula/join instructions.
    private Map<String, Object> enrichment(Access scope) {
        var labels = new TreeMap<String, Object>();
        knowledge.query("""
                select t.schema_name||'.'||t.physical_name,t.logical_name,t.description,c.column_name,
                       c.is_nullable, c.description
                from schema_catalog t join column_catalog c using(table_id)
                where t.schema_version=? and t.is_queryable and c.is_queryable and not c.is_sensitive
                order by 1,4
                """, rs -> {
            var key = rs.getString(1);
            if (!scope.columns().containsKey(key)) return;
            String description = Objects.toString(rs.getString(3), "").split("[.] ", 2)[0];
            labels.put(key, Objects.toString(rs.getString(2), "") + " — " + description);
            if (rs.getBoolean(5)) labels.put(key + "." + rs.getString(4), "nullable");
            if (rs.getString(6) != null) labels.put(key + "." + rs.getString(4) + ".description", rs.getString(6));
        }, scope.version().schema());
        labels.put("keyFacts", "All other fields are required. Each foreign key points to one parent when present.");
        return labels;
    }

    private String definitions(String domain) {
        return switch (domain) {
            case "academic" -> "A student list defaults to ID and name. CS means Computer Science, a department unless a course or subject is explicit. Overall percentage includes historical marks without enrollment, grouped per student. Course-specific scores are linked by enrollment. Average marks uses individual scores.";
            case "hr" -> "One lakh is 100000 stored salary units. Bengaluru is stored as Bangalore.";
            case "sales" -> "Delivered status is DELIVERED. Sales value uses the sum of line totals at purchase prices.";
            default -> "";
        };
    }

    private String input(Case c, Access scope, char arm) {
        var data = new LinkedHashMap<String, Object>();
        data.put("schema", scope.columns());
        data.put("primaryKeys", scope.primaryKeys());
        data.put("joins", scope.joins().stream().map(SchemaLink::expression).toList());
        if (arm == 'C' || arm == 'D') data.put("metadata", enrichment(scope));
        if (arm == 'D' && !definitions(c.domain).isEmpty()) data.put("definitions", definitions(c.domain));
        if ((arm == 'A' || arm == 'D') && scope.percentage()) data.put("studentPercentage", StudentPercentage.EXPRESSION);
        data.put("examples", List.of());
        data.put("question", c.question);
        String input = json.writeValueAsString(data);
        assertTrue(input.length() <= settings.retrieval().maxContextChars());
        return input;
    }

    record Call(String content, int promptTokens, int completionTokens, long ms) {}

    // Use the same local chat request as the application, reading usage fields its client discards.
    private Call invoke(String system, String input) throws Exception {
        var provider = settings.generation();
        var payload = json.writeValueAsString(Map.of("model", provider.model(), "temperature", 0.0,
                "max_completion_tokens", 1500, "response_format", Map.of("type", "json_object"),
                "messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", input))));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:11434/v1/chat/completions"))
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
        long start = System.nanoTime();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var node = json.readTree(response.body());
        var usage = node.get("usage");
        var choice = node.get("choices").get(0);
        assertEquals("stop", choice.path("finish_reason").asString(""));
        return new Call(choice.path("message").path("content").asString(""),
                usage.get("prompt_tokens").asInt(), usage.get("completion_tokens").asInt(),
                (System.nanoTime() - start) / 1_000_000);
    }

    private List<String> normalize(List<? extends List<?>> rows) {
        return rows.stream().map(row -> json.writeValueAsString(row.stream().map(v ->
                v instanceof Number ? new BigDecimal(v.toString()).stripTrailingZeros().toPlainString() : v
        ).toList())).sorted().toList();
    }

    private List<String> reference(Case c) {
        if (c.reference == null) return List.of();
        var rows = business.query(c.reference, (rs, i) -> {
            List<Object> row = new ArrayList<>();
            for (int k = 1; k <= rs.getMetaData().getColumnCount(); k++) row.add(rs.getObject(k));
            return row;
        });
        assertFalse(rows.isEmpty(), c.id + " has no reference rows");
        assertTrue(rows.size() <= settings.execution().maxRows());
        return normalize(rows);
    }

    private void run(Case c, Access scope, char arm, List<String> expected) throws Exception {
        var base = arm == 'A' ? prompts.instructions() : generic();
        if (removeBlock) {
            assertEquals('A', arm);
            base = base.substring(0, base.indexOf("BUSINESS RULES:"))
                    + base.substring(base.indexOf("BUSINESS RATIONALE:"));
        }
        String input = input(c, scope, arm);
        var reasons = new LinkedHashSet<String>();
        for (int attempt = 1; attempt <= 4; attempt++) {
            String system = base;
            if (!reasons.isEmpty()) system += "\nThe previously generated SQL failed validation.\nReasons:\n- "
                    + String.join("\n- ", reasons)
                    + "\nRegenerate the query using named parameters and approved relationships.\nPreserve the original user intent and any requested refinement.\nReturn only the required JSON object.\n";
            var call = invoke(system, input);
            var out = new LinkedHashMap<String, Object>();
            out.put("case", c.id);
            out.put("arm", removeBlock ? "A-minus" : String.valueOf(arm));
            out.put("attempt", attempt);
            out.put("promptTokens", call.promptTokens);
            out.put("completionTokens", call.completionTokens);
            out.put("ms", call.ms);
            out.put("referenceRows", expected.size());
            boolean retry = false;
            try {
                var candidate = StructuredResponseParser.parseCandidate(call.content);
                var checked = validator.validate(candidate.query(), scope);
                var result = executor.execute(checked);
                out.put("sql", candidate.query().sql());
                out.put("values", candidate.query().values());
                out.put("rows", result.rows().size());
                out.put("status", c.reference != null && !result.truncated() && normalize(result.rows()).equals(expected)
                        ? "MATCH" : "MISMATCH");
            } catch (SqlCandidateException e) {
                out.put("status", e.reason.name());
                reasons.add(e.reason == SqlCandidateException.Reason.METRIC && (arm == 'B' || arm == 'C')
                        ? "This calculation is unsupported. Use only supported expressions or ask for clarification."
                        : e.reason.guidance);
                retry = attempt < 4;
            } catch (ApiException e) {
                out.put("status", e.code);
                if (e.code.equals("CLARIFICATION_REQUIRED")) out.put("clarification", e.getMessage());
            }
            Files.writeString(output, json.writeValueAsString(out) + "\n", StandardOpenOption.APPEND, StandardOpenOption.CREATE);
            System.out.printf("BENCH %s %s %d %s %dms%n", c.id, out.get("arm"), attempt, out.get("status"), call.ms);
            if (!retry) break;
        }
    }

    @Test
    void compare() throws Exception {
        assertFalse(settings.semanticCache().enabled());
        assertEquals("qwen2.5-coder:7b", settings.generation().model());
        var access = catalog.access(catalog.version());
        assertTrue(access.percentage());
        var references = CASES.stream().map(this::reference).toList();
        assertFalse(Files.exists(output), "Archive the existing " + output + " before starting a new run");
        invoke("Return JSON only.", "Return an empty JSON object."); // unscored warm-up
        // Each order position occurs once per configuration in every block of four questions.
        String[] orders = {"ABDC", "BCAD", "CDBA", "DACB"};
        for (int i = 0; i < CASES.size(); i++) {
            Case c = CASES.get(i);
            var scope = access.restrict(access.columns().keySet().stream().filter(t -> t.startsWith(c.domain + "."))
                    .collect(java.util.stream.Collectors.toSet()));
            String order = removeBlock ? "A" : orders[i % orders.length];
            for (char arm : order.toCharArray()) run(c, scope, arm, references.get(i));
        }
        assertEquals(access.version(), catalog.version());
        assertEquals(references, CASES.stream().map(this::reference).toList());
    }
}
