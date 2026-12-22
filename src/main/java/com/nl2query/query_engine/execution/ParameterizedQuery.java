package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.config.QueryEngineProperties.SqlBudget;
import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.common.ApiException;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.LocalDate;
import java.util.*;

/**
 * Pairs a SQL statement with named values and their declared types. It checks parameter names and
 * values, normalizes supported types, and prepares typed JDBC bindings for execution.
 */
public record ParameterizedQuery(String sql, Map<String, Object> values, Map<String, String> types) {
    /** Preserve the public rejection contract while retaining the failing declaration for generation. */
    public static final class InvalidBinding extends ApiException {
        public final BindingIssue issue;

        private InvalidBinding(BindingIssue.Kind kind, String name, String type) {
            super(422, "REJECTED", ApiException.rejected().getMessage());
            issue = BindingIssue.declaration(kind, name, type);
        }
    }

    // Validates and normalizes SQL and its typed bindings.
    public ParameterizedQuery {
        if (sql == null
                || sql.isBlank()
                || sql.length() > SqlBudget.CHAR_CEILING
                || !values.keySet().equals(types.keySet())) throw ApiException.rejected();
        sql = sql.strip().replaceFirst(";$", "").strip();
        if (sql.isEmpty() || sql.contains(";")) throw ApiException.rejected();
        var converted = new TreeMap<String, Object>();
        for (var entry : values.entrySet()) {
            var key = entry.getKey();
            String type = types.get(key);
            if (!key.matches("[a-z][a-z0-9_]{0,49}"))
                throw new InvalidBinding(BindingIssue.Kind.INVALID_NAME, key, type);
            converted.put(key, convert(key, entry.getValue(), type));
        }
        values = Map.copyOf(converted);
        types = Map.copyOf(types);
    }

    // Converts a supplied parameter value to the type declared in the template.
    private static Object convert(String key, Object value, String type) {
        if (type == null) throw new InvalidBinding(BindingIssue.Kind.MISSING_TYPE, key, null);
        if (value == null) throw new InvalidBinding(BindingIssue.Kind.MISSING_VALUE, key, type);
        if (value.toString().length() > 500) throw new InvalidBinding(BindingIssue.Kind.INVALID_VALUE, key, type);
        try {
            return switch (type) {
                case "NUMERIC" -> {
                    if (!(value instanceof Number)) throw ApiException.rejected();
                    var number = new BigDecimal(value.toString());
                    if (number.precision() > 30 || number.scale() > 12 || number.scale() < -30)
                        throw ApiException.rejected();
                    var normalized = number.stripTrailingZeros();
                    yield normalized.scale() < 0 ? normalized.setScale(0) : normalized;
                }
                case "BIGINT" -> new BigDecimal(((Number) value).toString()).longValueExact();
                case "UUID" -> value instanceof UUID uuid ? uuid : UUID.fromString((String) value);
                case "INTEGER" -> new BigDecimal(((Number) value).toString()).intValueExact();
                case "VARCHAR" -> (String) value;
                case "BOOLEAN" -> (Boolean) value;
                case "DATE" -> LocalDate.parse(value.toString());
                default -> throw new InvalidBinding(BindingIssue.Kind.UNKNOWN_TYPE, key, type);
            };
        } catch (InvalidBinding e) {
            throw e;
        } catch (RuntimeException e) {
            throw new InvalidBinding(BindingIssue.Kind.INVALID_VALUE, key, type);
        }
    }

    // Builds the typed bindings passed to JDBC.
    MapSqlParameterSource bindings() {
        return bindings(Set.of());
    }

    MapSqlParameterSource bindings(Set<String> enumParameters) {
        var source = new MapSqlParameterSource();
        values.forEach(
                (key, value) ->
                        source.addValue(
                                key,
                                value,
                                switch (types.get(key)) {
                                    case "NUMERIC" -> Types.NUMERIC;
                                    case "INTEGER" -> Types.INTEGER;
                                    case "BIGINT" -> Types.BIGINT;
                                    case "UUID" -> Types.OTHER;
                                    case "VARCHAR" -> enumParameters.contains(key) ? Types.OTHER : Types.VARCHAR;
                                    case "DATE" -> Types.DATE;
                                    case "BOOLEAN" -> Types.BOOLEAN;
                                    default -> throw ApiException.rejected();
                                }));
        return source;
    }
}
