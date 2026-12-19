-- Install once in the knowledge database. Rules survive schema re-indexing.
CREATE TABLE public.business_rule (
    rule_key text PRIMARY KEY CHECK (btrim(rule_key) <> ''),
    applies_to text[] NOT NULL CHECK (cardinality(applies_to) > 0),
    required_columns text[] NOT NULL DEFAULT '{}',
    phrases text[] NOT NULL DEFAULT '{}',
    definition varchar(512) NOT NULL CHECK (btrim(definition) <> ''),
    priority integer NOT NULL DEFAULT 0,
    is_approved boolean NOT NULL DEFAULT false,
    -- Optional unit conversion for a single column. The same factor drives generation and reuse.
    multiplier numeric(24,8) CHECK (multiplier IS NULL OR (multiplier > 0 AND multiplier < 'Infinity'::numeric
        AND cardinality(phrases) > 0 AND cardinality(required_columns) = 1
        AND cardinality(applies_to) = 1 AND starts_with(required_columns[1], applies_to[1] || '.')))
);

CREATE INDEX business_rule_tables ON public.business_rule USING gin (applies_to) WHERE is_approved;
CREATE INDEX business_rule_conversions ON public.business_rule (required_columns)
    WHERE is_approved AND multiplier IS NOT NULL;

-- Reuse and feedback already check policy_version. Publish a new version in the
-- same transaction as an edit, including removal of an approved definition.
CREATE FUNCTION public.publish_rule_policy() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    changed boolean := TG_OP = 'TRUNCATE';
BEGIN
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        changed := EXISTS (SELECT FROM old_rules WHERE is_approved);
    END IF;
    IF TG_OP IN ('UPDATE', 'INSERT') THEN
        changed := changed OR EXISTS (SELECT FROM new_rules WHERE is_approved);
    END IF;
    IF NOT changed THEN RETURN NULL; END IF;
    LOCK TABLE public.policy_version IN SHARE ROW EXCLUSIVE MODE;
    UPDATE public.policy_version SET status = 'ARCHIVED' WHERE status = 'ACTIVE';
    INSERT INTO public.policy_version(version_number, description)
        SELECT max(version_number) + 1, 'Business rules updated' FROM public.policy_version;
    RETURN NULL;
END $$;

CREATE TRIGGER publish_rule_insert AFTER INSERT ON public.business_rule
    REFERENCING NEW TABLE AS new_rules FOR EACH STATEMENT EXECUTE FUNCTION public.publish_rule_policy();
CREATE TRIGGER publish_rule_update AFTER UPDATE ON public.business_rule
    REFERENCING OLD TABLE AS old_rules NEW TABLE AS new_rules
    FOR EACH STATEMENT EXECUTE FUNCTION public.publish_rule_policy();
CREATE TRIGGER publish_rule_delete AFTER DELETE ON public.business_rule
    REFERENCING OLD TABLE AS old_rules FOR EACH STATEMENT EXECUTE FUNCTION public.publish_rule_policy();
CREATE TRIGGER publish_rule_truncate AFTER TRUNCATE ON public.business_rule
    FOR EACH STATEMENT EXECUTE FUNCTION public.publish_rule_policy();
