-- Run with psql --single-transaction against the business database.
\set ON_ERROR_STOP on
SELECT to_regnamespace('sales') IS NULL AS create_sales,
       to_regnamespace('library') IS NULL AS create_library
\gset
\if :create_sales
    \ir sales.sql
\endif
\if :create_library
    \ir library.sql
\endif

-- Fail on a conflicting partial installation instead of adding rows to existing tables.
SELECT 'sales.customers'::regclass, 'sales.categories'::regclass, 'sales.products'::regclass,
       'sales.orders'::regclass, 'sales.order_items'::regclass;
SELECT 'library.branches'::regclass, 'library.authors'::regclass, 'library.books'::regclass,
       'library.members'::regclass, 'library.loans'::regclass;
