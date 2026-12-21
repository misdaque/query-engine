package com.nl2query.query_engine.schema;

/** One foreign key that the single-equality SQL grammar can represent. */
public record SchemaLink(String source, String target, String sourceColumn, String targetColumn) {
    // Formats the join expression for this relationship.
    public String expression() {
        return source + "." + sourceColumn + " = " + target + "." + targetColumn;
    }

    // Checks whether the given endpoints match this relationship in source-to-target order.
    public boolean matches(String table, String column, String otherTable, String otherColumn) {
        return source.equals(table) && sourceColumn.equals(column)
                && target.equals(otherTable) && targetColumn.equals(otherColumn);
    }
}
