package com.nl2query.query_engine.common;

/** Safe retry metadata. Positions are one-based, or zero for a plan/lookup. */
public record JoinIssue(Kind kind, int position) {
    public enum Kind {
        ON_PREDICATE("ON must contain only the complete key. For a positive child count use INNER JOIN, row filters in WHERE and a cutoff in HAVING. For zero-inclusive counts preserve the parent and filter the aggregate."),
        INVALID_ENDPOINT("Each key pair must connect the new table to a previous table exactly once."),
        PARTIAL_KEY("Use all pairs from the same supplied foreign key, joined by AND."),
        KEY_MISMATCH("Copy a complete supplied relationship. Do not mix pairs from different keys."),
        NO_DIRECT_LINK("Use a supplied path through intermediate tables, or clarify if no applicable path exists."),
        LOOKUP_KEY("A single-column lookup requires an independently approved single-column relationship."),
        PLAN_PATH("The measure must reach every field through approved parent links. Use ordinary SQL if another direction is needed."),
        PLAN_CHANGED("The approved plan has changed. Do not assume the previous relationship.");

        public final String guidance;
        Kind(String guidance) { this.guidance = guidance; }
    }
}
