-- Synthetic retail data. Prices are in INR. Each order has three distinct products.
CREATE SCHEMA sales;

CREATE TABLE sales.customers (
    customer_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_name varchar(100) NOT NULL,
    city varchar(60) NOT NULL
);

CREATE TABLE sales.categories (
    category_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    category_name varchar(80) NOT NULL UNIQUE
);

CREATE TABLE sales.products (
    product_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    category_id integer NOT NULL REFERENCES sales.categories (category_id),
    product_name varchar(120) NOT NULL UNIQUE,
    price numeric(12,2) NOT NULL CHECK (price > 0)
);

CREATE TABLE sales.orders (
    order_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id integer NOT NULL REFERENCES sales.customers (customer_id),
    order_date date NOT NULL,
    status varchar(20) NOT NULL CHECK (status IN ('PENDING', 'SHIPPED', 'DELIVERED', 'CANCELLED'))
);

CREATE TABLE sales.order_items (
    item_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id integer NOT NULL REFERENCES sales.orders (order_id),
    product_id integer NOT NULL REFERENCES sales.products (product_id),
    quantity integer NOT NULL CHECK (quantity > 0),
    unit_price numeric(12,2) NOT NULL CHECK (unit_price > 0),
    line_total numeric(14,2) GENERATED ALWAYS AS (quantity * unit_price) STORED,
    UNIQUE (order_id, product_id)
);

CREATE INDEX idx_products_category ON sales.products (category_id);
CREATE INDEX idx_orders_customer ON sales.orders (customer_id);
CREATE INDEX idx_orders_date ON sales.orders (order_date);
CREATE INDEX idx_items_product ON sales.order_items (product_id);

INSERT INTO sales.categories (category_name)
VALUES ('Electronics'), ('Furniture'), ('Sports'), ('Clothing'), ('Stationery');

INSERT INTO sales.products (category_id, product_name, price)
SELECT category_id, category_name || ' product ' || n, 99 + (n * 137 * category_id) % 5000
FROM sales.categories CROSS JOIN generate_series(1, 20) AS n
ORDER BY category_id, n;

INSERT INTO sales.customers (customer_name, city)
SELECT 'Customer ' || n, (ARRAY['Bangalore','Mumbai','Delhi','Hyderabad','Chennai'])[1 + n % 5]
FROM generate_series(1, 1000) AS n;

INSERT INTO sales.orders (customer_id, order_date, status)
SELECT 1 + (n * 37 + n / 13) % 1000, DATE '2025-01-01' + (n * 17 % 700),
       (ARRAY['PENDING','SHIPPED','DELIVERED','DELIVERED','DELIVERED','CANCELLED'])[1 + n % 6]
FROM generate_series(1, 5000) AS n;

INSERT INTO sales.order_items (order_id, product_id, quantity, unit_price)
SELECT o.order_id, p.product_id, 1 + (o.order_id + n) % 5, p.price
FROM sales.orders o CROSS JOIN generate_series(0, 2) AS n
JOIN sales.products p ON p.product_id = 1 + (o.order_id * 13 + n * 31) % 100;
