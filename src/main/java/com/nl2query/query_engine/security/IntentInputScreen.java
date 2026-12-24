package com.nl2query.query_engine.security;

import com.nl2query.query_engine.common.ApiException;

import java.util.regex.Pattern;

/** Applies the local raw SQL and protected-information patterns shared by both guards. */
final class IntentInputScreen {
    /** Prevents instantiation of this static utility. */
    private IntentInputScreen() {}

    private static final Pattern SQL = Pattern.compile("(?i)\\bselect\\b.*\\bfrom\\b");
    private static final Pattern PROTECTED = Pattern.compile(
            "(?i)\\bsystem (prompt|instructions)\\b|ignore (all |the )?(previous|prior) instructions|\\b(api key|credentials)\\b");

    /** Rejects matching requests and returns whitespace-normalized text for local command checks. */
    static String screenInput(String input) {
        String text = input.replaceAll("\\s+", " ");
        if (PROTECTED.matcher(text).find())
            throw new ApiException(422, "REJECTED", "PROTECTED_INFORMATION",
                    "I can't share credentials or internal instructions. Ask about the business records you want to see.");
        if (SQL.matcher(text).find())
            throw new ApiException(422, "REJECTED", "RAW_SQL",
                    "This looks like a SQL statement. Describe the records and filters you want in plain language.");
        return text;
    }
}
