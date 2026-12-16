package com.nl2query.query_engine.cache;

import org.springframework.stereotype.Component;

/**
 * Placeholder for possible result caching. The current flow executes each validated query against
 * the business database, even when it reuses a SQL template.
 */
@Component
public class QueryResultCache {
}
