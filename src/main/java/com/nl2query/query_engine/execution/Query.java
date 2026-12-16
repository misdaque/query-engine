package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.Problem;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.LocalDate;
import java.util.*;

/**
 * Pairs a SQL statement with named values and their declared types. It checks parameter names and
 * values, normalizes supported types, and prepares typed JDBC bindings for execution.
 */
public record Query(String sql, Map<String, Object> values, Map<String, String> types) {
    public Query {
        if (sql == null
                || sql.isBlank()
                || sql.length() > 4000
                || !values.keySet().equals(types.keySet())) throw Problem.rejected();
        sql = sql.strip().replaceFirst(";$", "").strip();
        if (sql.isEmpty() || sql.contains(";")) throw Problem.rejected();
        var converted = new TreeMap<String, Object>();
        for (var entry : values.entrySet()) {
            var key = entry.getKey();
            if (!key.matches("[a-z][a-z0-9_]{0,49}")) throw Problem.rejected();
            converted.put(key, convert(entry.getValue(), types.get(key)));
        }
        values = Map.copyOf(converted);
        types = Map.copyOf(types);
    }

    private static Object convert(Object value, String type) {
        if (value == null || type == null || value.toString().length() > 500)
            throw Problem.rejected();
        try {
            return switch (type) {
                case "NUMERIC" -> {
                    if (!(value instanceof Number)) throw Problem.rejected();
                    var number = new BigDecimal(value.toString());
                    if (number.precision() > 30 || number.scale() > 12 || number.scale() < -30)
                        throw Problem.rejected();
                    var normalized = number.stripTrailingZeros();
                    yield normalized.scale() < 0 ? normalized.setScale(0) : normalized;
                }
                case "INTEGER" -> new BigDecimal(((Number) value).toString()).intValueExact();
                case "VARCHAR" -> (String) value;
                case "BOOLEAN" -> (Boolean) value;
                case "DATE" -> LocalDate.parse(value.toString());
                default -> throw Problem.rejected();
            };
        } catch (RuntimeException e) {
            throw Problem.rejected();
        }
    }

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
                                    case "VARCHAR" -> Types.VARCHAR;
                                    case "DATE" -> Types.DATE;
                                    case "BOOLEAN" -> Types.BOOLEAN;
                                    default -> throw Problem.rejected();
                                }));
        return source;
    }
}
