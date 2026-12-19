-- Query Engine metadata, audit trail and semantic cache. Run in an empty database.
CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;

CREATE TABLE public.business_metric (
    metric_id uuid DEFAULT gen_random_uuid() NOT NULL,
    metric_name varchar(255) NOT NULL,
    business_domain varchar(255),
    description text NOT NULL,
    calculation_definition text NOT NULL,
    sql_expression text,
    required_tables jsonb DEFAULT '[]' NOT NULL,
    required_columns jsonb DEFAULT '[]' NOT NULL,
    grouping_definition jsonb DEFAULT '[]' NOT NULL,
    is_approved boolean DEFAULT false NOT NULL,
    schema_version bigint NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL
);

CREATE TABLE public.column_catalog (
    column_id uuid DEFAULT gen_random_uuid() NOT NULL,
    table_id uuid NOT NULL,
    column_name varchar(255) NOT NULL,
    logical_name varchar(255),
    data_type varchar(150) NOT NULL,
    ordinal_position integer NOT NULL,
    description text,
    is_nullable boolean DEFAULT true NOT NULL,
    is_primary_key boolean DEFAULT false NOT NULL,
    is_foreign_key boolean DEFAULT false NOT NULL,
    is_sensitive boolean DEFAULT false NOT NULL,
    is_queryable boolean DEFAULT false NOT NULL,
    default_value text,
    created_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_column_position CHECK (ordinal_position > 0)
);

CREATE TABLE public.feedback_index_task (
    task_id uuid DEFAULT gen_random_uuid() NOT NULL,
    feedback_id uuid NOT NULL,
    feedback_version integer DEFAULT 1 NOT NULL,
    task_type varchar(30) NOT NULL,
    status varchar(20) DEFAULT 'PENDING' NOT NULL,
    retry_count integer DEFAULT 0 NOT NULL,
    max_retries integer DEFAULT 3 NOT NULL,
    next_retry_at timestamptz DEFAULT now() NOT NULL,
    locked_by varchar(255),
    locked_at timestamptz,
    last_error text,
    created_at timestamptz DEFAULT now() NOT NULL,
    completed_at timestamptz,
    CONSTRAINT chk_feedback_task_status CHECK (
        status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'CANCELLED')
    ),
    CONSTRAINT chk_feedback_task_type CHECK (
        task_type IN ('INDEX_ACCEPTED_QUERY', 'CORRECT_QUERY', 'INVALIDATE_TEMPLATE')
    ),
    CONSTRAINT chk_task_retries CHECK (retry_count >= 0 AND max_retries >= 0)
);

CREATE TABLE public.policy_version (
    version_number bigint NOT NULL,
    status varchar(20) DEFAULT 'ACTIVE' NOT NULL,
    description text,
    created_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_policy_version_status CHECK (status IN ('ACTIVE', 'ARCHIVED'))
);

CREATE TABLE public.query_embeddings (
    embedding_id uuid DEFAULT gen_random_uuid() NOT NULL,
    template_id uuid NOT NULL,
    original_question text NOT NULL,
    embedding public.vector(1536) NOT NULL,
    original_parameters jsonb DEFAULT '{}' NOT NULL,
    embedding_model_version varchar(100) NOT NULL,
    source_query_id uuid NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_original_parameters CHECK (jsonb_typeof(original_parameters) = 'object')
);

CREATE TABLE public.query_feedback (
    feedback_id uuid DEFAULT gen_random_uuid() NOT NULL,
    query_id uuid NOT NULL,
    user_id varchar(255) NOT NULL,
    rating smallint NOT NULL,
    comment text,
    corrected_query_id uuid,
    processing_status varchar(30) DEFAULT 'PENDING' NOT NULL,
    feedback_version integer DEFAULT 1 NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL,
    updated_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_feedback_processing_status CHECK (
        processing_status IN ('PENDING', 'PROCESSING', 'ACCEPTED', 'CORRECTION_REQUIRED', 'INDEXED', 'FAILED')
    ),
    CONSTRAINT chk_feedback_rating CHECK (rating BETWEEN 1 AND 5)
);

CREATE TABLE public.query_history (
    query_id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id varchar(255) NOT NULL,
    session_id varchar(255) NOT NULL,
    original_question text NOT NULL,
    generated_sql text,
    executed_sql text,
    executed_parameters jsonb DEFAULT '{}' NOT NULL,
    query_signature jsonb,
    template_id uuid,
    parent_query_id uuid,
    query_source varchar(30),
    similarity_score double precision,
    schema_version bigint,
    policy_version bigint,
    embedding_model_version varchar(100),
    llm_model_version varchar(100),
    execution_status varchar(30) DEFAULT 'PENDING' NOT NULL,
    execution_time_ms bigint,
    total_response_time_ms bigint,
    row_count integer,
    input_tokens integer,
    output_tokens integer,
    error_code varchar(100),
    error_message text,
    created_at timestamptz DEFAULT now() NOT NULL,
    completed_at timestamptz,
    CONSTRAINT chk_execution_status CHECK (
        execution_status IN ('PENDING', 'SUCCESS', 'FAILED', 'REJECTED', 'TIMEOUT', 'CLARIFICATION_REQUIRED')
    ),
    CONSTRAINT chk_history_row_count CHECK (row_count >= 0),
    CONSTRAINT chk_query_source CHECK (
        query_source IN ('EXACT_CACHE', 'SEMANTIC_CACHE', 'LLM_GENERATED', 'FEEDBACK_CORRECTED')
    ),
    CONSTRAINT chk_similarity_score CHECK (similarity_score BETWEEN -1 AND 1)
);

CREATE TABLE public.schema_alias (
    alias_id uuid DEFAULT gen_random_uuid() NOT NULL,
    table_id uuid NOT NULL,
    column_id uuid,
    alias_name varchar(255) NOT NULL,
    alias_type varchar(30) DEFAULT 'TABLE' NOT NULL,
    alias_source varchar(30) DEFAULT 'MANUAL' NOT NULL,
    is_verified boolean DEFAULT false NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_alias_source CHECK (
        alias_source IN ('MANUAL', 'GENERATED', 'FEEDBACK', 'BUSINESS_DICTIONARY')
    ),
    CONSTRAINT chk_alias_target CHECK (
        (alias_type = 'TABLE' AND column_id IS NULL)
        OR (alias_type = 'COLUMN' AND column_id IS NOT NULL)
    ),
    CONSTRAINT chk_alias_type CHECK (alias_type IN ('TABLE', 'COLUMN'))
);

CREATE TABLE public.schema_catalog (
    table_id uuid DEFAULT gen_random_uuid() NOT NULL,
    database_name varchar(255) NOT NULL,
    schema_name varchar(255) NOT NULL,
    physical_name varchar(255) NOT NULL,
    logical_name varchar(255),
    business_domain varchar(255),
    description text,
    table_type varchar(30) DEFAULT 'TABLE' NOT NULL,
    is_queryable boolean DEFAULT false NOT NULL,
    schema_version bigint NOT NULL,
    table_fingerprint varchar(128),
    created_at timestamptz DEFAULT now() NOT NULL,
    updated_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_catalog_table_type CHECK (table_type IN ('TABLE', 'VIEW', 'MATERIALIZED_VIEW'))
);

CREATE TABLE public.schema_embeddings (
    chunk_id uuid DEFAULT gen_random_uuid() NOT NULL,
    table_id uuid,
    parent_chunk_id uuid,
    chunk_type varchar(30) NOT NULL,
    business_domain varchar(255),
    content text NOT NULL,
    embedding public.vector(1536) NOT NULL,
    metadata jsonb DEFAULT '{}' NOT NULL,
    token_count integer,
    chunk_hash varchar(128) NOT NULL,
    schema_version bigint NOT NULL,
    embedding_model_version varchar(100) NOT NULL,
    is_active boolean DEFAULT true NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL,
    updated_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_chunk_token_count CHECK (token_count > 0),
    CONSTRAINT chk_schema_chunk_type CHECK (
        chunk_type IN ('DOMAIN', 'TABLE', 'COLUMN_GROUP', 'RELATIONSHIP', 'BUSINESS_METRIC')
    )
);

CREATE TABLE public.schema_relationship (
    relationship_id uuid DEFAULT gen_random_uuid() NOT NULL,
    source_table_id uuid NOT NULL,
    target_table_id uuid NOT NULL,
    relationship_name varchar(255) NOT NULL,
    join_columns jsonb NOT NULL,
    relationship_type varchar(30) NOT NULL,
    relationship_source varchar(30) DEFAULT 'FOREIGN_KEY' NOT NULL,
    description text,
    is_approved boolean DEFAULT false NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT chk_join_columns CHECK (jsonb_typeof(join_columns) = 'array' AND jsonb_array_length(join_columns) > 0),
    CONSTRAINT chk_relationship_source CHECK (
        relationship_source IN ('FOREIGN_KEY', 'BUSINESS_RULE', 'MANUAL')
    ),
    CONSTRAINT chk_relationship_type CHECK (
        relationship_type IN ('ONE_TO_ONE', 'ONE_TO_MANY', 'MANY_TO_ONE', 'MANY_TO_MANY')
    )
);

CREATE TABLE public.schema_version (
    version_id bigint GENERATED BY DEFAULT AS IDENTITY,
    version_number bigint NOT NULL,
    schema_fingerprint varchar(128),
    status varchar(20) DEFAULT 'BUILDING' NOT NULL,
    description text,
    created_at timestamptz DEFAULT now() NOT NULL,
    activated_at timestamptz,
    CONSTRAINT chk_schema_version_status CHECK (status IN ('BUILDING', 'ACTIVE', 'ARCHIVED', 'FAILED'))
);

CREATE TABLE public.sql_templates (
    template_id uuid DEFAULT gen_random_uuid() NOT NULL,
    sql_template text NOT NULL,
    query_signature jsonb NOT NULL,
    parameter_schema jsonb NOT NULL,
    schema_version bigint NOT NULL,
    policy_version bigint NOT NULL,
    status varchar(20) DEFAULT 'ACTIVE' NOT NULL,
    acceptance_count bigint DEFAULT 0 NOT NULL,
    reuse_count bigint DEFAULT 0 NOT NULL,
    created_at timestamptz DEFAULT now() NOT NULL,
    updated_at timestamptz DEFAULT now() NOT NULL,
    last_used_at timestamptz,
    CONSTRAINT chk_acceptance_count CHECK (acceptance_count >= 0),
    CONSTRAINT chk_parameter_schema CHECK (jsonb_typeof(parameter_schema) = 'object'),
    CONSTRAINT chk_query_signature CHECK (
        jsonb_typeof(query_signature) = 'object'
        AND (status <> 'ACTIVE' OR query_signature <> '{}')
    ),
    CONSTRAINT chk_reuse_count CHECK (reuse_count >= 0),
    CONSTRAINT chk_template_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'INVALIDATED', 'EXAMPLE_ONLY'))
);

-- Primary keys and uniqueness constraints
ALTER TABLE public.business_metric
    ADD CONSTRAINT business_metric_pkey PRIMARY KEY (metric_id);
ALTER TABLE public.column_catalog
    ADD CONSTRAINT column_catalog_pkey PRIMARY KEY (column_id);
ALTER TABLE public.feedback_index_task
    ADD CONSTRAINT feedback_index_task_pkey PRIMARY KEY (task_id);
ALTER TABLE public.policy_version
    ADD CONSTRAINT policy_version_pkey PRIMARY KEY (version_number);
ALTER TABLE public.query_embeddings
    ADD CONSTRAINT query_embeddings_pkey PRIMARY KEY (embedding_id);
ALTER TABLE public.query_feedback
    ADD CONSTRAINT query_feedback_pkey PRIMARY KEY (feedback_id);
ALTER TABLE public.query_history
    ADD CONSTRAINT query_history_pkey PRIMARY KEY (query_id);
ALTER TABLE public.schema_alias
    ADD CONSTRAINT schema_alias_pkey PRIMARY KEY (alias_id);
ALTER TABLE public.schema_catalog
    ADD CONSTRAINT schema_catalog_pkey PRIMARY KEY (table_id);
ALTER TABLE public.schema_embeddings
    ADD CONSTRAINT schema_embeddings_pkey PRIMARY KEY (chunk_id);
ALTER TABLE public.schema_relationship
    ADD CONSTRAINT schema_relationship_pkey PRIMARY KEY (relationship_id);
ALTER TABLE public.schema_version
    ADD CONSTRAINT schema_version_pkey PRIMARY KEY (version_id);
ALTER TABLE public.schema_version
    ADD CONSTRAINT schema_version_version_number_key UNIQUE (version_number);
ALTER TABLE public.sql_templates
    ADD CONSTRAINT sql_templates_pkey PRIMARY KEY (template_id);
ALTER TABLE public.business_metric
    ADD CONSTRAINT uq_business_metric UNIQUE (metric_name, schema_version);
ALTER TABLE public.column_catalog
    ADD CONSTRAINT uq_catalog_column UNIQUE (table_id, column_name);
ALTER TABLE public.feedback_index_task
    ADD CONSTRAINT uq_feedback_task UNIQUE (feedback_id, feedback_version, task_type);
ALTER TABLE public.query_embeddings
    ADD CONSTRAINT uq_query_embedding UNIQUE (template_id, embedding_model_version, original_question);
ALTER TABLE public.schema_catalog
    ADD CONSTRAINT uq_schema_catalog_table UNIQUE (database_name, schema_name, physical_name, schema_version);
ALTER TABLE public.schema_embeddings
    ADD CONSTRAINT uq_schema_chunk UNIQUE (chunk_hash, schema_version, embedding_model_version);
ALTER TABLE public.schema_relationship
    ADD CONSTRAINT uq_schema_relationship UNIQUE (source_table_id, target_table_id, relationship_name);
ALTER TABLE public.sql_templates
    ADD CONSTRAINT uq_sql_template UNIQUE (schema_version, policy_version, sql_template);
ALTER TABLE public.query_feedback
    ADD CONSTRAINT uq_user_query_feedback UNIQUE (query_id, user_id);

-- Lookup and vector indexes
CREATE INDEX idx_alias_exact_lookup ON public.schema_alias (lower(alias_name));
CREATE INDEX idx_alias_fuzzy_lookup ON public.schema_alias USING gin (alias_name public.gin_trgm_ops);
CREATE INDEX idx_catalog_business_domain ON public.schema_catalog (business_domain);
CREATE INDEX idx_catalog_logical_name ON public.schema_catalog (lower(logical_name));
CREATE INDEX idx_catalog_physical_name_trgm ON public.schema_catalog USING gin (physical_name public.gin_trgm_ops);
CREATE INDEX idx_catalog_version ON public.schema_catalog (schema_version);
CREATE INDEX idx_column_catalog_table ON public.column_catalog (table_id);
CREATE INDEX idx_column_logical_name ON public.column_catalog (lower(logical_name));
CREATE INDEX idx_column_name_trgm ON public.column_catalog USING gin (column_name public.gin_trgm_ops);
CREATE INDEX idx_feedback_corrected_query ON public.query_feedback (corrected_query_id);
CREATE INDEX idx_feedback_created_at ON public.query_feedback (created_at DESC);
CREATE INDEX idx_feedback_rating ON public.query_feedback (rating);
CREATE INDEX idx_feedback_status ON public.query_feedback (processing_status);
CREATE INDEX idx_feedback_task_locked ON public.feedback_index_task (locked_at) WHERE status = 'PROCESSING';
CREATE INDEX idx_history_created_at ON public.query_history (created_at DESC);
CREATE INDEX idx_history_parent_query ON public.query_history (parent_query_id);
CREATE INDEX idx_history_template ON public.query_history (template_id);
CREATE INDEX idx_history_user_session ON public.query_history (user_id, session_id, created_at DESC);
CREATE INDEX idx_pending_feedback_tasks ON public.feedback_index_task (status, next_retry_at) WHERE status IN ('PENDING', 'FAILED');
CREATE INDEX idx_query_embedding_hnsw ON public.query_embeddings USING hnsw (embedding public.vector_cosine_ops);
CREATE INDEX idx_query_embedding_model ON public.query_embeddings (embedding_model_version);
CREATE INDEX idx_query_embedding_source ON public.query_embeddings (source_query_id);
CREATE INDEX idx_query_embedding_template ON public.query_embeddings (template_id);
CREATE INDEX idx_relationship_source ON public.schema_relationship (source_table_id);
CREATE INDEX idx_relationship_target ON public.schema_relationship (target_table_id);
CREATE INDEX idx_schema_embedding_domain ON public.schema_embeddings (business_domain);
CREATE INDEX idx_schema_embedding_fulltext ON public.schema_embeddings USING gin (to_tsvector('simple'::regconfig, content));
CREATE INDEX idx_schema_embedding_hnsw ON public.schema_embeddings USING hnsw (embedding public.vector_cosine_ops);
CREATE INDEX idx_schema_embedding_parent ON public.schema_embeddings (parent_chunk_id);
CREATE INDEX idx_schema_embedding_table ON public.schema_embeddings (table_id);
CREATE INDEX idx_schema_embedding_version ON public.schema_embeddings (schema_version, embedding_model_version, is_active);
CREATE UNIQUE INDEX idx_single_active_policy_version ON public.policy_version (status) WHERE status = 'ACTIVE';
CREATE UNIQUE INDEX idx_single_active_schema_version ON public.schema_version (status) WHERE status = 'ACTIVE';
CREATE INDEX idx_template_active_lookup ON public.sql_templates (schema_version, policy_version, status);
CREATE INDEX idx_template_query_signature ON public.sql_templates USING gin (query_signature);
CREATE UNIQUE INDEX idx_unique_column_alias ON public.schema_alias (column_id, lower(alias_name)) WHERE (column_id IS NOT NULL);
CREATE UNIQUE INDEX idx_unique_table_alias ON public.schema_alias (table_id, lower(alias_name)) WHERE (column_id IS NULL);

-- Foreign keys
ALTER TABLE public.business_metric
    ADD CONSTRAINT business_metric_schema_version_fkey FOREIGN KEY (schema_version) REFERENCES public.schema_version(version_number);
ALTER TABLE public.column_catalog
    ADD CONSTRAINT column_catalog_table_id_fkey FOREIGN KEY (table_id) REFERENCES public.schema_catalog(table_id);
ALTER TABLE public.feedback_index_task
    ADD CONSTRAINT feedback_index_task_feedback_id_fkey FOREIGN KEY (feedback_id) REFERENCES public.query_feedback(feedback_id);
ALTER TABLE public.query_embeddings
    ADD CONSTRAINT query_embeddings_source_query_id_fkey FOREIGN KEY (source_query_id) REFERENCES public.query_history(query_id);
ALTER TABLE public.query_embeddings
    ADD CONSTRAINT query_embeddings_template_id_fkey FOREIGN KEY (template_id) REFERENCES public.sql_templates(template_id);
ALTER TABLE public.query_feedback
    ADD CONSTRAINT query_feedback_corrected_query_id_fkey FOREIGN KEY (corrected_query_id) REFERENCES public.query_history(query_id);
ALTER TABLE public.query_feedback
    ADD CONSTRAINT query_feedback_query_id_fkey FOREIGN KEY (query_id) REFERENCES public.query_history(query_id);
ALTER TABLE public.query_history
    ADD CONSTRAINT query_history_parent_query_id_fkey FOREIGN KEY (parent_query_id) REFERENCES public.query_history(query_id);
ALTER TABLE public.query_history
    ADD CONSTRAINT query_history_policy_version_fkey FOREIGN KEY (policy_version) REFERENCES public.policy_version(version_number);
ALTER TABLE public.query_history
    ADD CONSTRAINT query_history_schema_version_fkey FOREIGN KEY (schema_version) REFERENCES public.schema_version(version_number);
ALTER TABLE public.query_history
    ADD CONSTRAINT query_history_template_id_fkey FOREIGN KEY (template_id) REFERENCES public.sql_templates(template_id);
ALTER TABLE public.schema_alias
    ADD CONSTRAINT schema_alias_column_id_fkey FOREIGN KEY (column_id) REFERENCES public.column_catalog(column_id);
ALTER TABLE public.schema_alias
    ADD CONSTRAINT schema_alias_table_id_fkey FOREIGN KEY (table_id) REFERENCES public.schema_catalog(table_id);
ALTER TABLE public.schema_catalog
    ADD CONSTRAINT schema_catalog_schema_version_fkey FOREIGN KEY (schema_version) REFERENCES public.schema_version(version_number);
ALTER TABLE public.schema_embeddings
    ADD CONSTRAINT schema_embeddings_parent_chunk_id_fkey FOREIGN KEY (parent_chunk_id) REFERENCES public.schema_embeddings(chunk_id);
ALTER TABLE public.schema_embeddings
    ADD CONSTRAINT schema_embeddings_schema_version_fkey FOREIGN KEY (schema_version) REFERENCES public.schema_version(version_number);
ALTER TABLE public.schema_embeddings
    ADD CONSTRAINT schema_embeddings_table_id_fkey FOREIGN KEY (table_id) REFERENCES public.schema_catalog(table_id);
ALTER TABLE public.schema_relationship
    ADD CONSTRAINT schema_relationship_source_table_id_fkey FOREIGN KEY (source_table_id) REFERENCES public.schema_catalog(table_id);
ALTER TABLE public.schema_relationship
    ADD CONSTRAINT schema_relationship_target_table_id_fkey FOREIGN KEY (target_table_id) REFERENCES public.schema_catalog(table_id);
ALTER TABLE public.sql_templates
    ADD CONSTRAINT sql_templates_policy_version_fkey FOREIGN KEY (policy_version) REFERENCES public.policy_version(version_number);
ALTER TABLE public.sql_templates
    ADD CONSTRAINT sql_templates_schema_version_fkey FOREIGN KEY (schema_version) REFERENCES public.schema_version(version_number);

-- Schema sync populates the first active version in place.
INSERT INTO public.schema_version (version_number, status) VALUES (1, 'ACTIVE');
INSERT INTO public.policy_version (version_number, status) VALUES (1, 'ACTIVE');

\ir business-rules.sql
