-- Run once in an empty PostgreSQL test database, as the schema owner.
BEGIN;
CREATE SCHEMA shop_demo;
SET LOCAL search_path = shop_demo, pg_catalog;

CREATE TABLE regions (id integer PRIMARY KEY, region_name text NOT NULL UNIQUE);
CREATE TABLE customers (id integer PRIMARY KEY, customer_name text NOT NULL, region_id integer NOT NULL REFERENCES regions);
CREATE TABLE warehouses (id integer PRIMARY KEY, warehouse_name text NOT NULL, region_id integer NOT NULL REFERENCES regions);
CREATE TABLE suppliers (id integer PRIMARY KEY, supplier_name text NOT NULL);
CREATE TABLE categories (id integer PRIMARY KEY, category_name text NOT NULL UNIQUE);
CREATE TABLE products (id integer PRIMARY KEY, product_name text NOT NULL, category_id integer NOT NULL REFERENCES categories,
                       supplier_id integer NOT NULL REFERENCES suppliers);
CREATE TABLE orders (id integer PRIMARY KEY, customer_id integer NOT NULL REFERENCES customers, status text NOT NULL);
CREATE TABLE order_items (order_id integer REFERENCES orders, product_id integer REFERENCES products,
                          quantity integer NOT NULL, unit_price numeric(10,2) NOT NULL, PRIMARY KEY(order_id, product_id));
CREATE TABLE shipments (id integer PRIMARY KEY, order_id integer NOT NULL REFERENCES orders, warehouse_id integer NOT NULL REFERENCES warehouses);
CREATE TABLE inventory (warehouse_id integer REFERENCES warehouses, product_id integer REFERENCES products, units integer NOT NULL,
                        PRIMARY KEY(warehouse_id,product_id));

INSERT INTO regions VALUES (1,'North'),(2,'South');
INSERT INTO customers VALUES (1,'Cedar',1),(2,'Amber',1),(3,'Iris',2);
INSERT INTO warehouses VALUES (1,'Harbor',1),(2,'Lakeside',2);
INSERT INTO suppliers VALUES (1,'Acorn'),(2,'Birch');
INSERT INTO categories VALUES (1,'Lighting'),(2,'Storage');
INSERT INTO products VALUES (1,'Desk lamp',1,1),(2,'Wall lamp',1,2),(3,'Toolbox',2,2);
INSERT INTO orders VALUES (101,1,'paid'),(102,2,'paid'),(103,3,'paid'),(104,1,'cancelled');
INSERT INTO order_items VALUES (101,1,3,17.50),(101,3,5,8.00),(102,2,2,31.25),(102,1,1,17.50),
                               (103,2,8,31.25),(104,1,9,17.50);
INSERT INTO shipments VALUES (1,101,1),(2,102,1),(3,103,2);
INSERT INTO inventory VALUES (1,1,25),(1,2,15),(2,2,32),(2,3,45);
COMMIT;
