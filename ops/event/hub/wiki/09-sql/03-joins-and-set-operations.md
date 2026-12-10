# Joins and Set Operations

Reach for this when the answer needs columns from two or more tables, when you need rows that have no match
("never ordered", "no stock record"), or when you want to combine or compare two result lists.

## Join types at a glance

| Join | Keeps |
| ---- | ----- |
| `JOIN` (inner) | only rows that match on both sides |
| `LEFT JOIN` | every row from the left table; NULLs where the right has no match |
| `RIGHT JOIN` | every row from the right table (rewrite as a LEFT JOIN, it reads easier) |
| `FULL JOIN` | every row from both sides (Postgres only; MySQL has no FULL JOIN) |
| `CROSS JOIN` | every combination (rarely what you want) |

## Inner join

```sql
-- Postgres and MySQL
SELECT o.id AS order_id, c.name, c.email, o.ordered_at, o.status
FROM orders o
JOIN customers c ON c.id = o.customer_id
WHERE o.status = 'delivered'
ORDER BY o.ordered_at;
```

Chain joins to walk from orders to products:

```sql
-- Postgres and MySQL
SELECT o.id, c.name, p.sku, p.name AS product, oi.qty, oi.unit_price, oi.qty * oi.unit_price AS line_total
FROM orders o
JOIN customers c    ON c.id = o.customer_id
JOIN order_items oi ON oi.order_id = o.id
JOIN products p     ON p.id = oi.product_id
ORDER BY o.id;
```

Joining a one-to-many table multiplies rows. After joining `order_items`, an order with three items appears
three times, so `count(*)` counts items, not orders. Use `count(DISTINCT o.id)` for orders.

When both tables have a column with the same name, `USING (customer_id)` is a shorter `ON`.

## Left join: keep everything from one side

```sql
-- Postgres and MySQL
-- Every customer with their order count, including those with zero
SELECT c.name, count(o.id) AS orders
FROM customers c
LEFT JOIN orders o ON o.customer_id = c.id
GROUP BY c.id, c.name
ORDER BY orders DESC;
```

Count a right-side column (`count(o.id)`), not `count(*)`: a customer with no orders still has one row, so
`count(*)` would say 1.

A filter on the right table belongs in `ON`, not `WHERE`. This keeps customers with no delivered orders:

```sql
-- Postgres and MySQL
SELECT c.name, count(o.id) AS delivered_orders
FROM customers c
LEFT JOIN orders o ON o.customer_id = c.id AND o.status = 'delivered'
GROUP BY c.id, c.name;
```

Putting `o.status = 'delivered'` in `WHERE` would remove every NULL row and turn the left join into an inner
join.

## Anti-join: rows with no match

"Customers who never ordered", "products never sold". Two reliable forms, both in both databases:

```sql
-- Postgres and MySQL
-- LEFT JOIN ... IS NULL
SELECT c.id, c.name
FROM customers c
LEFT JOIN orders o ON o.customer_id = c.id
WHERE o.id IS NULL;

-- NOT EXISTS
SELECT c.id, c.name
FROM customers c
WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id);
```

Avoid `WHERE id NOT IN (SELECT customer_id FROM orders)` unless the column is `NOT NULL`: a single NULL in the
subquery makes the whole condition unknown and the query returns zero rows.

The opposite, a semi-join ("customers with at least one order", each listed once), is `EXISTS`:

```sql
-- Postgres and MySQL
SELECT c.name
FROM customers c
WHERE EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id AND o.status = 'cancelled');
```

## Self join

Join a table to itself with two aliases: a row and its parent, or two rows that share a value.

```sql
-- Postgres and MySQL
-- Each employee next to their manager
SELECT e.name AS employee, m.name AS manager
FROM employees e
LEFT JOIN employees m ON m.id = e.manager_id
ORDER BY manager, employee;
```

```sql
-- Postgres and MySQL
-- Pairs of customers in the same country (each pair once)
SELECT a.name, b.name, a.country
FROM customers a
JOIN customers b ON a.country = b.country AND a.id < b.id;
```

For a chain of unknown depth (manager's manager's manager), use a recursive CTE (see the CTE page).

## Join on a computed value

Messy keys often need cleaning inside the join condition.

```sql
-- Postgres and MySQL
SELECT a.id, b.id, a.email
FROM customers a
JOIN customers b ON lower(trim(a.email)) = lower(trim(b.email)) AND a.id < b.id;
```

Functions on the join column skip indexes, so on big tables filter first or expect it to be slow.

## Set operations: UNION, INTERSECT, EXCEPT

Both queries must return the same number of columns with compatible types.

| Operator | Result |
| -------- | ------ |
| `UNION` | rows from either query, duplicates removed |
| `UNION ALL` | rows from either query, duplicates kept (faster) |
| `INTERSECT` | rows in both |
| `EXCEPT` | rows in the first but not the second |

```sql
-- Postgres and MySQL (MySQL 8.0.31 and later for INTERSECT and EXCEPT)
-- Customers who paid by card AND had an order cancelled
SELECT o.customer_id FROM orders o JOIN payments p ON p.order_id = o.id WHERE p.method = 'card'
INTERSECT
SELECT customer_id FROM orders WHERE status = 'cancelled';

-- Customers who ordered but never paid by card
SELECT customer_id FROM orders
EXCEPT
SELECT o.customer_id FROM orders o JOIN payments p ON p.order_id = o.id WHERE p.method = 'card';
```

Chain them to build "A and B but not C" lists, then wrap in a count:

```sql
-- Postgres and MySQL
SELECT count(*) FROM (
  SELECT customer_id FROM orders WHERE status = 'delivered'
  INTERSECT
  SELECT customer_id FROM orders WHERE status = 'cancelled'
) AS both_kinds;
```

`INTERSECT` binds tighter than `UNION` and `EXCEPT`. Add parentheses when you mix them. A subquery in `FROM`
needs an alias in MySQL (and in Postgres before version 16).

## Compare lists from two different servers

You cannot join tables that live on two separate database servers. Export each side to a file and compare with
shell tools, or paste one side's values into the other query.

```bash
psql -At -c "SELECT sku FROM products WHERE active ORDER BY 1" > store.txt
mysql -N -B -e "SELECT DISTINCT sku FROM stock ORDER BY 1" > warehouse.txt
comm -23 <(sort -u store.txt) <(sort -u warehouse.txt)    # only in store.txt
comm -12 <(sort -u store.txt) <(sort -u warehouse.txt)    # in both
```

To paste values back in, build an `IN` list or a `VALUES` table:

```bash
psql -At -c "SELECT string_agg(quote_literal(sku), ',') FROM products WHERE active"
```

```sql
-- Postgres
SELECT v.sku FROM (VALUES ('SKU-100'), ('SKU-999')) AS v(sku)
WHERE NOT EXISTS (SELECT 1 FROM products p WHERE p.sku = v.sku);
```

```sql
-- MySQL
SELECT v.sku FROM (VALUES ROW('SKU-100'), ROW('SKU-999')) AS v(sku)
WHERE NOT EXISTS (SELECT 1 FROM products p WHERE p.sku = v.sku);
```

## MySQL differences

- No `FULL JOIN`: emulate with `LEFT JOIN ... UNION ... RIGHT JOIN`.
- `INTERSECT` and `EXCEPT` exist from 8.0.31. On older servers use `EXISTS` / `NOT EXISTS`.
- A `VALUES` table needs `ROW(...)` for each row (8.0.19 and later).
- String comparison in joins ignores case with the default collations, so `'A@x.com' = 'a@x.com'` matches.
  In Postgres it does not; use `lower()` on both sides.
- Comparing a string column to a number (`sku = 100`) converts silently in MySQL and can match unexpected
  rows; Postgres raises an error. Quote values that are text.
