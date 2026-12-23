package com.nl2query.query_engine.chat;

import com.nl2query.query_engine.config.QueryEngineProperties.SqlBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.regex.Pattern;

/** Never log parameter maps, provider envelopes or result rows. */
final class RejectedSql {
    private RejectedSql() {}

    private static final Logger exact = LoggerFactory.getLogger("nl2sql.rejected");
    private static final Pattern STRING = Pattern.compile("'(?:[^']++|'')*+'");
    private static final Pattern NUMBER = Pattern.compile("(?i)(?<![a-z0-9_])(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)(?:e[+-]?[0-9]+)?");

    static String describe(UUID id, int attempt, String source, String sql) {
        if (sql == null || sql.length() > SqlBudget.CHAR_CEILING + 40 || !sql.stripLeading().matches("(?is)SELECT\\b.*"))
            return "[unavailable]";
        String line = sql.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]", " ");
        exact.debug("queryId={} attempt={} source={} originalSql={}", id, attempt, source, line);
        if (line.contains("--") || line.contains("/*") || line.contains("$") || line.contains("\\")
                || line.contains("\""))
            return "[redacted]";
        String masked = STRING.matcher(line).replaceAll("?");
        if (masked.contains("'") || masked.stripTrailing().replaceFirst(";$", "").contains(";")) return "[redacted]";
        return NUMBER.matcher(masked).replaceAll("?").replaceAll("\\s+", " ").strip();
    }
}
