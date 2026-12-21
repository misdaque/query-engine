package com.nl2query.query_engine.execution;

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
    // Validates and normalizes SQL and its typed bindings.
    public ParameterizedQuery {
        if (sql == null
                || sql.isBlank()
                || sql.length() > 4000
                || !values.keySet().equals(types.keySet())) throw ApiException.rejected();
        sql = sql.strip().replaceFirst(";$", "").strip();
        if (sql.isEmpty() || sql.contains(";")) throw ApiException.rejected();
        var converted = new TreeMap<String, Object>();
        for (var entry : values.entrySet()) {
            var key = entry.getKey();
            if (!key.matches("[a-z][a-z0-9_]{0,49}")) throw ApiException.rejected();
            converted.put(key, convert(entry.getValue(), types.get(key)));
        }
        values = Map.copyOf(converted);
        types = Map.copyOf(types);
    }

    // Converts a supplied parameter value to the type declared in the template.
    private static Object convert(Object value, String type) {
        if (value == null || type == null || value.toString().length() > 500)
            throw ApiException.rejected();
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
                default -> throw ApiException.rejected();
            };
        } catch (RuntimeException e) {
            throw ApiException.rejected();
        }
    }

    // Builds the typed bindings passed to JDBC.
    MapSqlParameterSource bindings() {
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
                                    case "VARCHAR" -> Types.VARCHAR;
                                    case "DATE" -> Types.DATE;
                                    case "BOOLEAN" -> Types.BOOLEAN;
                                    default -> throw ApiException.rejected();
                                }));
        return source;
    }
}
