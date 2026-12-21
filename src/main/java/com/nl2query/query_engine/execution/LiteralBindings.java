package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.PlainSelect;

import java.math.BigDecimal;
import java.util.*;

/** Per-statement bindings, shared across nested lookups. Types come from SqlValidator. */
final class LiteralBindings {
    private final Map<String, Object> values = new LinkedHashMap<>();
    private final Map<String, String> types = new LinkedHashMap<>();

    LiteralBindings(ParameterizedQuery supplied) {
        values.putAll(supplied.values());
        types.putAll(supplied.types());
    }

    // Apply qualifiers only after comparing the complete original statement with the grammar.
    private final Map<Column, Table> qualifiers = new IdentityHashMap<>();

    // Records a column qualifier to apply when building the normalized template.
    void qualify(Column column, String prefix) {
        qualifiers.put(column, prefix == null ? null : new Table(prefix));
    }

    // Converts a raw SQL literal into a typed named parameter.
    JdbcNamedParameter bind(Expression expression, String type, String preferred) {
        String name = preferred;
        int index = values.size();
        while (!name.matches("[a-z][a-z0-9_]{0,49}") || values.containsKey(name))
            name = "p" + ++index;
        Object value;
        if (expression instanceof StringValue text && text.getPrefix() == null && "'".equals(text.getQuoteStr())) {
            value = text.getValue().replace("''", "'");
        } else if (expression instanceof BooleanValue bool) {
            value = bool.getValue();
        } else if (expression instanceof LongValue || expression instanceof DoubleValue
                || expression instanceof SignedExpression signed
                    && (signed.getExpression() instanceof LongValue || signed.getExpression() instanceof DoubleValue)) {
            String number = expression.toString();
            if (!number.matches("-?[0-9]{1,31}(?:[.][0-9]{1,12})?"))
                throw new SqlCandidateException(Reason.BINDING);
            value = new BigDecimal(number);
        } else {
            throw new SqlCandidateException(Reason.BINDING);
        }
        types.put(name, type);
        values.put(name, value);
        return new JdbcNamedParameter(name);
    }

    // Builds the normalized SQL template with its collected bindings.
    ParameterizedQuery query(PlainSelect select) {
        qualifiers.forEach(Column::setTable);
        return new ParameterizedQuery(select.toString(), values, types);
    }
}
