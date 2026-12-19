-- Run with psql -X -d postgres -f db/setup.sql. CREATE DATABASE requires autocommit.
\set ON_ERROR_STOP on
\if :{?knowledge_db}
\else
    \set knowledge_db nl2ql
\endif
\if :{?business_db}
\else
    \set business_db nl2sql_business
\endif

SELECT :'knowledge_db' ~ '^[a-z][a-z0-9_]{0,62}$'
   AND :'business_db' ~ '^[a-z][a-z0-9_]{0,62}$'
   AND :'knowledge_db' <> :'business_db'
   AND :'knowledge_db' NOT IN ('postgres', 'template0', 'template1')
   AND :'business_db' NOT IN ('postgres', 'template0', 'template1') AS valid_names
\gset
\if :valid_names
\else
    DO $$ BEGIN RAISE EXCEPTION 'Choose two distinct application database names (lowercase letters, digits and underscores)'; END $$;
\endif

DO $$
BEGIN
    IF (SELECT count(*) FROM pg_available_extensions WHERE name IN ('vector', 'pg_trgm')) <> 2 THEN
        RAISE EXCEPTION 'Install pgvector and PostgreSQL contrib (pg_trgm) on this server first';
    END IF;
END $$;

SELECT format('CREATE DATABASE %I', name)
FROM (VALUES (:'knowledge_db'), (:'business_db')) AS targets(name)
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = name)
\gexec

-- Each transaction either installs a complete schema or leaves the database untouched.
-- For existing installations, verify the required relations without reloading seed data.
\connect :knowledge_db
BEGIN;
SELECT NOT EXISTS (SELECT FROM pg_tables WHERE schemaname = 'public') AS fresh
\gset
\if :fresh
    \ir knowledge.sql
    \ir demo-rules.sql
\else
    \echo Checking existing knowledge database
    SELECT to_regclass('public.business_rule') IS NULL AS needs_rules
    \gset
    \if :needs_rules
        \ir business-rules.sql
        \ir demo-rules.sql
    \endif
\endif
DO $$
DECLARE
    required_table text;
BEGIN
    FOREACH required_table IN ARRAY ARRAY[
        'schema_version', 'policy_version', 'business_rule', 'schema_catalog', 'column_catalog',
        'schema_relationship', 'schema_alias', 'schema_embeddings', 'business_metric',
        'sql_templates', 'query_history', 'query_embeddings', 'query_feedback', 'feedback_index_task'
    ] LOOP
        IF to_regclass('public.' || required_table) IS NULL THEN
            RAISE EXCEPTION 'Missing public.% in existing database. Choose an empty database.', required_table;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM public.schema_version WHERE status = 'ACTIVE') <> 1
       OR (SELECT count(*) FROM public.policy_version WHERE status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'Expected one active schema version and one active policy version';
    END IF;
END $$;
COMMIT;

\connect :business_db
BEGIN;
SELECT NOT EXISTS (SELECT FROM pg_namespace WHERE nspname IN ('academic', 'hr')) AS fresh
\gset
\if :fresh
    \ir business.sql
    \ir sample-data.sql
    \ir expand-sample-data.sql
    \ir teaching-data.sql
\else
    \echo Checking existing business database
\endif
-- Resolve each required table without reading business rows.
SELECT 'academic.department'::regclass, 'academic.student'::regclass,
       'academic.marks'::regclass, 'academic.teachers'::regclass, 'hr.employee123'::regclass;
\ir add-domains.sql
COMMIT;
\echo Database setup complete. Start Query Engine and POST /api/v1/admin/schema/sync.
