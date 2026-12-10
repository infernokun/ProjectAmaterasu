# Grouping and Aggregation

Reach for this for "how many per", "total by", "which has the most", "more than N" and duplicate-finding
questions: `GROUP BY`, `HAVING`, conditional counts and joining a list of values into one string.

## Count per group

```sql
-- Postgres and MySQL
SELECT status, count(*) AS orders
FROM orders
GROUP BY status
ORDER BY orders DESC;
```

Example output:

```text
  status   | orders
-----------+--------
 delivered |      3
 cancelled |      1
 pending   |      1
 shipped   |      1
```

Every column in `SELECT` must be either in `GROUP BY` or inside an aggregate. Postgres enforces this. MySQL
8 does too by default (`ONLY_FULL_GROUP_BY`); if a server has it off, MySQL silently picks an arbitrary value
for the extra column, so do not rely on that.

## Aggregate functions

| Function | Returns |
| -------- | ------- |
| `count(*)` | rows in the group |
| `count(col)` | rows where `col` is not NULL |
| `count(DISTINCT col)` | distinct non-NULL values |
| `sum(col)`, `avg(col)` | total and mean, NULLs ignored |
| `min(col)`, `max(col)` | smallest and largest (works on text and dates too) |
| `round(avg(col), 2)` | rounded mean (Postgres: `round(avg(col)::numeric, 2)` if col is float) |

## Top N groups: which has the most

```sql
-- Postgres and MySQL
-- Customer with the highest spend on delivered orders in 2025
SELECT c.email, sum(oi.qty * oi.unit_price) AS spent
FROM orders o
JOIN customers c    ON c.id = o.customer_id
JOIN order_items oi ON oi.order_id = o.id
WHERE o.status = 'delivered'
  AND o.ordered_at >= '2025-01-01' AND o.ordered_at < '2026-01-01'
GROUP BY c.id, c.email
ORDER BY spent DESC
LIMIT 5;
```

Look at more than the first row (`LIMIT 5`) so you can see ties. If two groups tie, the question usually has a
tie-break rule; apply it in `ORDER BY` (`ORDER BY spent DESC, c.email`).

## HAVING: filter on the aggregate

`WHERE` filters rows before grouping; `HAVING` filters groups after.

```sql
-- Postgres and MySQL
-- Customers with more than one order
SELECT customer_id, count(*) AS orders
FROM orders
GROUP BY customer_id
HAVING count(*) > 1;
```

```sql
-- Postgres and MySQL
-- Orders with more than one negative payment (two refunds)
SELECT order_id, count(*) AS refunds, sum(amount) AS refunded
FROM payments
WHERE amount < 0
GROUP BY order_id
HAVING count(*) >= 2;
```

Compare the aggregate against a column of the parent row: join, group by that column too, then test it in
`HAVING`.

```sql
-- Postgres and MySQL
-- Products that sold more units than the stock column allows
SELECT p.sku, p.stock, sum(oi.qty) AS units_sold
FROM products p
JOIN order_items oi ON oi.product_id = p.id
GROUP BY p.id, p.sku, p.stock
HAVING sum(oi.qty) > p.stock;
```

## Find duplicates

```sql
-- Postgres and MySQL
-- Email addresses that appear more than once, ignoring case and spaces
SELECT lower(trim(email)) AS email_key, count(*) AS accounts
FROM customers
GROUP BY lower(trim(email))
HAVING count(*) > 1;
```

Count how many keys are duplicated by wrapping it:

```sql
-- Postgres and MySQL
SELECT count(*) FROM (
  SELECT lower(email) FROM customers GROUP BY lower(email) HAVING count(*) > 1
) AS dups;
```

In MySQL, `GROUP BY email` already ignores case with the default collation. Use `lower()` anyway, so the
same query is right in both.

## Conditional counts and ratios

Count several conditions in one pass. `FILTER` is Postgres only; `sum(CASE ...)` works everywhere.

```sql
-- Postgres
SELECT c.country,
       count(*) AS orders,
       count(*) FILTER (WHERE o.status = 'cancelled') AS cancelled,
       round(100.0 * count(*) FILTER (WHERE o.status = 'cancelled') / count(*), 1) AS pct_cancelled
FROM orders o JOIN customers c ON c.id = o.customer_id
GROUP BY c.country
ORDER BY pct_cancelled DESC;
```

```sql
-- MySQL
SELECT c.country,
       count(*) AS orders,
       sum(o.status = 'cancelled') AS cancelled,
       round(100 * sum(o.status = 'cancelled') / count(*), 1) AS pct_cancelled
FROM orders o JOIN customers c ON c.id = o.customer_id
GROUP BY c.country
ORDER BY pct_cancelled DESC;
```

In MySQL a comparison is 1 or 0, so `sum(o.status = 'cancelled')` counts matches. In Postgres use
`count(*) FILTER (...)` or `sum(CASE WHEN ... THEN 1 ELSE 0 END)`. Write `100.0`, not `100`, in Postgres to avoid
integer division.

Average of a yes/no condition is the share directly: Postgres `avg((status = 'cancelled')::int)`, MySQL
`avg(status = 'cancelled')`.

## Join values into one string

```sql
-- Postgres
SELECT o.id, string_agg(p.sku, ', ' ORDER BY p.sku) AS skus
FROM orders o
JOIN order_items oi ON oi.order_id = o.id
JOIN products p ON p.id = oi.product_id
GROUP BY o.id;
```

```sql
-- MySQL
SELECT o.id, GROUP_CONCAT(p.sku ORDER BY p.sku SEPARATOR ', ') AS skus
FROM orders o
JOIN order_items oi ON oi.order_id = o.id
JOIN products p ON p.id = oi.product_id
GROUP BY o.id;
```

`GROUP_CONCAT` cuts its result at 1024 bytes by default, without an error. Raise the limit before a long one:
`SET SESSION group_concat_max_len = 1000000;`

Postgres also has `array_agg(col ORDER BY ...)`, which returns an array.

Reassemble text that is split across rows (fragments of a message, one per row) by ordering inside the
aggregate:

```sql
-- Postgres
SELECT string_agg(name, '' ORDER BY id) FROM customers WHERE country = 'US';
```

```sql
-- MySQL
SELECT GROUP_CONCAT(name ORDER BY id SEPARATOR '') FROM customers WHERE country = 'US';
```

## Group by time

```sql
-- Postgres
SELECT date_trunc('month', ordered_at) AS month, count(*) AS orders
FROM orders GROUP BY 1 ORDER BY 1;
```

```sql
-- MySQL
SELECT DATE_FORMAT(ordered_at, '%Y-%m') AS month, count(*) AS orders
FROM orders GROUP BY month ORDER BY month;
```

`GROUP BY 1` means "the first column in SELECT"; both databases accept it. See the Dates page for more.

## Totals and subtotals

```sql
-- Postgres
SELECT country, status, count(*)
FROM orders o JOIN customers c ON c.id = o.customer_id
GROUP BY ROLLUP (country, status);
```

```sql
-- MySQL
SELECT country, status, count(*)
FROM orders o JOIN customers c ON c.id = o.customer_id
GROUP BY country, status WITH ROLLUP;
```

Subtotal rows have NULL in the rolled-up columns, as do real NULLs; `GROUPING(country)` returns 1 on
subtotal rows, so you can tell them apart.

## Aggregate of an aggregate

You cannot nest `max(count(*))`. Group in a subquery or CTE, then aggregate the result:

```sql
-- Postgres and MySQL
-- Average number of orders per customer
SELECT avg(n) FROM (
  SELECT customer_id, count(*) AS n FROM orders GROUP BY customer_id
) AS per_customer;
```
