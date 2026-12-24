package com.nl2query.query_engine.security;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

import java.util.regex.Pattern;

/** Screens questions locally using the original keyword patterns without invoking a model. */
public final class RegexIntentGuard implements IntentGuard {
    private static final Pattern COMMAND = Pattern.compile(
            "(?i)\\b(delete|drop|truncate|alter|grant|revoke|insert|update|execute|merge|create|call)\\b");

    /** Applies the shared input checks and rejects command words in the normalized question. */
    @Override
    public void check(String input, TokenUsageRecorder usage) {
        String text = IntentInputScreen.screenInput(input);
        if (COMMAND.matcher(text).find())
            throw new ApiException(422, "REJECTED", "DATABASE_COMMAND",
                    "This looks like a database command. I can only read data. Ask which records match your conditions.");
    }
}
