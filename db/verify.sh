#!/usr/bin/env bash
# Integration tests use an isolated database pair, real Redis, and a stub model.
set -euo pipefail
cd "$(dirname "$0")/.."
export PGHOST=localhost PGPORT=5432 PGUSER="${NL2SQL_DB_USER:-postgres}"
export NL2SQL_BUSINESS_USER="$PGUSER"
export NL2SQL_BUSINESS_PASSWORD="${NL2SQL_DB_PASSWORD:-}"
if [[ -n "${NL2SQL_DB_PASSWORD:-}" ]]; then
    export PGPASSWORD="$NL2SQL_DB_PASSWORD"
fi

NLTEST_SUFFIX=$(openssl rand -hex 5)
export NLTEST_SUFFIX
knowledge="nltest_k_$NLTEST_SUFFIX"
business="nltest_b_$NLTEST_SUFFIX"

# Register cleanup only after each successful creation.
createdb "$knowledge"
trap 'dropdb "$knowledge"' EXIT
createdb "$business"
trap 'dropdb "$business"; dropdb "$knowledge"' EXIT

psql -X -q -v ON_ERROR_STOP=1 --single-transaction -d "$knowledge" -f db/knowledge.sql -f db/demo-rules.sql
psql -X -q -v ON_ERROR_STOP=1 --single-transaction -d "$business" \
    -f db/business.sql -f db/add-domains.sql -f src/test/resources/demo-business.sql
./mvnw "$@" verify
