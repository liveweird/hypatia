-- A small web shop, created inside the stack's own PostgreSQL by the e2e suite.
-- The suite runs it through `docker compose exec postgres psql -v schema=<unique name>`:
-- every journey gets a schema of its own, so parallel journeys never see each other's tables.
-- Structure only: the catalog never reads rows, and neither does the suite.
CREATE SCHEMA :"schema";
SET search_path TO :"schema";

CREATE TABLE customers (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email       varchar(120) NOT NULL UNIQUE,
    full_name   varchar(100) NOT NULL,
    country     char(2),
    external_id varchar(64),
    created_at  timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE customers IS 'People who bought something';
COMMENT ON COLUMN customers.email IS 'Login and contact address';

CREATE TABLE products (
    id    bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sku   varchar(32) NOT NULL UNIQUE,
    name  varchar(200) NOT NULL,
    price numeric(10,2) NOT NULL
);

CREATE TABLE orders (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id bigint NOT NULL REFERENCES customers (id),
    status      varchar(20) NOT NULL DEFAULT 'new',
    total       numeric(10,2) NOT NULL,
    placed_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX orders_customer_idx ON orders (customer_id);

CREATE TABLE order_items (
    order_id   bigint NOT NULL REFERENCES orders (id),
    product_id bigint NOT NULL REFERENCES products (id),
    quantity   integer NOT NULL,
    unit_price numeric(10,2) NOT NULL,
    PRIMARY KEY (order_id, product_id)
);

CREATE TABLE payments (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id   bigint NOT NULL REFERENCES orders (id),
    card_last4 char(4),
    amount     numeric(10,2) NOT NULL
);

CREATE VIEW order_totals AS
    SELECT o.id AS order_id, o.customer_id, sum(i.quantity * i.unit_price) AS items_total
      FROM orders o JOIN order_items i ON i.order_id = o.id
     GROUP BY o.id, o.customer_id;
