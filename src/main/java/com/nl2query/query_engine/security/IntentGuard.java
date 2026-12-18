package com.nl2query.query_engine.security;

import com.nl2query.query_engine.common.ApiException;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Screens incoming questions for obvious write commands, raw SQL, and requests for credentials or
 * system instructions before model calls. SqlValidator separately checks the resulting SQL before
 * execution.
 */
@Component
public class IntentGuard {
    private static final Pattern UNSAFE =
            Pattern.compile(
                    "(?i)\\b(delete|drop|truncate|alter|grant|revoke|insert|update|execute|merge|create|call)\\b|\\bselect\\b.*\\bfrom\\b|\\bsystem"
                        + " (prompt|instructions)\\b|ignore (all |the )?(previous|prior)"
                        + " instructions|\\b(api key|credentials)\\b");

    public void check(String input) {
        if (UNSAFE.matcher(input.replaceAll("\\s+", " ")).find())
            throw new ApiException(422, "REJECTED",
                    "I can only read business data. Ask a question in plain language about records you want to view.");
    }
}
