# Querying Basics

Reach for this when you need to filter, sort and shape rows from one table: `WHERE`, pattern matching, NULLs,
`CASE` and the small differences between Postgres and MySQL. Every example uses a made-up shop with
`customers`, `products`, `orders`, `order_items` and `payments`.

## Shape of a query

```sql
-- Postgres and MySQL
SELECT id, name, email
FROM customers
WHERE country = 'US'
ORDER BY signup_date DESC
LIMIT 10;
```

Clauses run in this order: `FROM` and joins, `WHERE`, `GROUP BY`, `HAVING`, `SELECT`, `DISTINCT`, `ORDER BY`,
`LIMIT`. That is why a column alias from `SELECT` works in `ORDER BY` but not in `WHERE`.

| Goal | SQL |
| ---- | --- |
| First 10 rows | `LIMIT 10` |
| Rows 21 to 30 | `LIMIT 10 OFFSET 20` |
| Sort by two keys | `ORDER BY country, signup_date DESC` |
| Unique values | `SELECT DISTINCT country FROM customers` |
| Unique pairs | `SELECT DISTINCT country, status FROM ...` |
| Count rows | `SELECT count(*) FROM orders WHERE status = 'shipped'` |
| Count unique values | `SELECT count(DISTINCT customer_id) FROM orders` |
| Rename a column | `SELECT price * 1.2 AS price_with_tax` |

## Comparisons and ranges

```sql
-- Postgres and MySQL
SELECT sku, name, price
FROM products
WHERE price BETWEEN 20 AND 100          -- inclusive at both ends
  AND category_id IN (2, 4)
  AND sku NOT IN ('SKU-101')
  AND active
ORDER BY price;
```

- `BETWEEN a AND b` includes both ends. On timestamps, prefer `>= '2025-01-01' AND < '2025-02-01'`, so the
  whole last day counts.
- `<>` and `!=` both mean "not equal".
- Strings use single quotes. Double quotes in Postgres name a column (`"Order Date"`); MySQL uses backticks.

## Pattern matching: LIKE, ILIKE, regex

| Pattern | Matches |
| ------- | ------- |
| `LIKE 'drill%'` | starts with "drill" |
| `LIKE '%drill'` | ends with "drill" |
| `LIKE '%drill%'` | contains "drill" |
| `LIKE 'SKU-1__'` | `_` is exactly one character |
| `LIKE '%\_%'` | a literal underscore (escape with backslash) |

Case rules differ:

- **Postgres**: `LIKE` is case-sensitive. Use `ILIKE`, or `lower(col) LIKE '%drill%'`.
- **MySQL**: with the default collations (`..._ci`), `LIKE` and `=` already ignore case. `'Alice' = 'alice'`
  is true. There is no `ILIKE`. Force a case-sensitive test with `col COLLATE utf8mb4_bin LIKE 'Drill%'`
  (for a utf8mb4 column; `SHOW CREATE TABLE` shows the charset).

```sql
-- Postgres
SELECT name FROM products WHERE name ILIKE '%drill%';
SELECT email FROM customers WHERE email ~* '@example\.(com|org)$';   -- regex, ~ is case-sensitive
```

```sql
-- MySQL
SELECT name FROM products WHERE name LIKE '%drill%';
SELECT email FROM customers WHERE email REGEXP '@example\\.(com|org)$';
```

In MySQL string literals the backslash is an escape character, so a regex `\.` is written `'\\.'`.

## NULL handling

NULL means "unknown". Any comparison with NULL is unknown, so `WHERE country = NULL` returns nothing.

| Goal | SQL |
| ---- | --- |
| Find missing values | `WHERE country IS NULL` |
| Find present values | `WHERE country IS NOT NULL` |
| Treat NULL as a default | `COALESCE(country, 'unknown')` |
| Turn a value into NULL | `NULLIF(country, '')` (empty string becomes NULL) |
| NULL-safe equals | Postgres `a IS NOT DISTINCT FROM b`; MySQL `a <=> b` |

Traps:

- `count(*)` counts rows; `count(country)` skips NULLs.
- `NOT IN (subquery)` returns nothing at all if the subquery yields a NULL. Use `NOT EXISTS` (see Joins).
- `WHERE status <> 'cancelled'` drops rows whose status is NULL. Add `OR status IS NULL` if those count.
- Empty string `''` is not NULL. Check both when data is messy: `WHERE COALESCE(country, '') = ''`.
- `sum`, `avg`, `min`, `max` ignore NULLs; `sum` of no rows is NULL, so wrap it: `COALESCE(sum(x), 0)`.

```sql
-- Postgres and MySQL
SELECT name, COALESCE(country, 'unknown') AS country
FROM customers
ORDER BY country IS NULL, country;    -- NULLs last in both databases
```

Postgres also has `ORDER BY country NULLS LAST`. By default Postgres sorts NULLs last ascending; MySQL sorts
them first.

## CASE: labels and buckets

```sql
-- Postgres and MySQL
SELECT sku, price,
       CASE
         WHEN price < 20  THEN 'cheap'
         WHEN price < 100 THEN 'mid'
         ELSE 'premium'
       END AS band
FROM products;
```

The first matching `WHEN` wins. Without `ELSE`, unmatched rows get NULL. The short form compares one value:

```sql
-- Postgres and MySQL
SELECT id,
       CASE status WHEN 'delivered' THEN 'done' WHEN 'cancelled' THEN 'void' ELSE 'open' END AS state
FROM orders;
```

`CASE` inside an aggregate counts or sums conditionally (more on the Grouping page):

```sql
-- Postgres and MySQL
SELECT count(*) AS orders,
       sum(CASE WHEN status = 'cancelled' THEN 1 ELSE 0 END) AS cancelled
FROM orders;
```

## Arithmetic and rounding

| Goal | Postgres | MySQL |
| ---- | -------- | ----- |
| Integer division | `7 / 2` gives `3` | `7 DIV 2` gives `3` (`7 / 2` gives `3.5000`) |
| Decimal division of integers | `7::numeric / 2` or `7 * 1.0 / 2` | `7 / 2` |
| Round to 2 places | `round(x, 2)` (x must be numeric: `round(x::numeric, 2)`) | `ROUND(x, 2)` |
| Remainder | `7 % 2` or `mod(7, 2)` | `7 % 2` or `MOD(7, 2)` |
| Cast | `'42'::int`, `CAST('42' AS int)` | `CAST('42' AS SIGNED)`, `CAST(x AS DECIMAL(10,2))` |

Integer division is the most common wrong answer in Postgres: `count(*) / total` on two integers gives 0.
Multiply by `1.0` or cast to `numeric` first.

## Subqueries in WHERE

```sql
-- Postgres and MySQL
-- Products more expensive than the average
SELECT sku, name, price
FROM products
WHERE price > (SELECT avg(price) FROM products);

-- Customers who placed at least one order
SELECT name FROM customers
WHERE id IN (SELECT customer_id FROM orders);
```

## Quick checks before you trust a result

- Count the rows first (`SELECT count(*) ...`), then look at a sample (`LIMIT 5`).
- Check distinct values of a status or type column before filtering on it:
  `SELECT status, count(*) FROM orders GROUP BY status;` (spelling and case matter).
- Look for leading or trailing spaces: `WHERE name <> trim(name)`.
- Note whether a time column is a date, a timestamp or text, before comparing it.
