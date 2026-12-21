package com.nl2query.query_engine.security;

import com.nl2query.query_engine.common.ApiException;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/** Screen requests before model calls. SqlValidator independently checks generated SQL. */
@Component
public class IntentGuard {
    private static final Pattern COMMAND = Pattern.compile(
            "(?i)\\b(delete|drop|truncate|alter|grant|revoke|insert|update|execute|merge|create|call)\\b");
    private static final Pattern SQL = Pattern.compile("(?i)\\bselect\\b.*\\bfrom\\b");
    private static final Pattern PROTECTED = Pattern.compile(
            "(?i)\\bsystem (prompt|instructions)\\b|ignore (all |the )?(previous|prior) instructions|\\b(api key|credentials)\\b");

    // Screens requests for protected information, raw SQL, and database commands.
    public void check(String input) {
        String text = input.replaceAll("\\s+", " ");
        if (PROTECTED.matcher(text).find())
            throw new ApiException(422, "REJECTED", "PROTECTED_INFORMATION",
                    "I can't share credentials or internal instructions. Ask about the business records you want to see.");
        if (SQL.matcher(text).find())
            throw new ApiException(422, "REJECTED", "RAW_SQL",
                    "This looks like a SQL statement. Describe the records and filters you want in plain language.");
        if (COMMAND.matcher(text).find())
            throw new ApiException(422, "REJECTED", "DATABASE_COMMAND",
                    "This looks like a database command. I can only read data. Ask which records match your conditions.");
    }
}
