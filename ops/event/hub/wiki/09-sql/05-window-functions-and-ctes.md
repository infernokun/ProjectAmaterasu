# Window Functions and CTEs

Reach for this for ranking ("second best", "top 3 per category"), comparing a row with the previous or next one
("gap between orders"), running totals, breaking a long query into named steps with `WITH`, and walking
trees such as an org chart or nested categories with `WITH RECURSIVE`. All of it works in Postgres and in
MySQL 8.0 and later.

## How a window works

A window function computes a value for each row from a set of related rows, without collapsing them like
`GROUP BY` does.

```text
function() OVER (PARTITION BY <group> ORDER BY <order> [frame])
```

- `PARTITION BY` restarts the calculation for each group (each customer, each category). Leave it out for one
  window over all rows.
- `ORDER BY` inside `OVER` sets the order the function walks the rows. It is separate from the query's
  `ORDER BY`.
- Window functions run after `WHERE`, `GROUP BY` and `HAVING`. You cannot filter on them in `WHERE`; wrap the
  query in a subquery or CTE and filter outside.

## Number and rank rows

| Function | Ties | Example for values 90, 80, 80, 70 |
| -------- | ---- | --------------------------------- |
| `ROW_NUMBER()` | unique numbers, ties broken arbitrarily | 1, 2, 3, 4 |
| `RANK()` | ties share a rank, then a gap | 1, 2, 2, 4 |
| `DENSE_RANK()` | ties share a rank, no gap | 1, 2, 2, 3 |
| `NTILE(4)` | splits rows into 4 buckets | 1, 2, 3, 4 |

```sql
-- Postgres and MySQL
SELECT sku, name, price,
       ROW_NUMBER() OVER (ORDER BY price DESC) AS rn,
       RANK()       OVER (ORDER BY price DESC) AS rnk,
       DENSE_RANK() OVER (ORDER BY price DESC) AS dense
FROM products;
```

"Second place" depends on the tie rule. If two items tie for first, `RANK` gives no 2 at all, `DENSE_RANK`
gives the next lower value 2, and `ROW_NUMBER` picks one of the tied ones. Print the top few with all three and
read them before you answer.

## Rank aggregated values

Aggregate first, then rank the aggregate in the same query:

```sql
-- Postgres and MySQL
-- Products ranked by units sold, excluding cancelled orders
SELECT p.sku, sum(oi.qty) AS units,
       RANK() OVER (ORDER BY sum(oi.qty) DESC) AS rnk
FROM order_items oi
JOIN orders o   ON o.id = oi.order_id
JOIN products p ON p.id = oi.product_id
WHERE o.status <> 'cancelled'
GROUP BY p.id, p.sku
ORDER BY units DESC;
```

## Top N per group

The classic pattern: number rows inside each partition, then keep the first N.

```sql
-- Postgres and MySQL
-- Each customer's most recent order
WITH ranked AS (
  SELECT o.*, ROW_NUMBER() OVER (PARTITION BY customer_id ORDER BY ordered_at DESC) AS rn
  FROM orders o
)
SELECT customer_id, id, ordered_at, status
FROM ranked
WHERE rn = 1;
```

Change `rn = 1` to `rn <= 3` for the top three, or `rn = 2` for the second one in each group (the second
employee hired per team, the second order per customer).

Postgres also has a shortcut for "first row per group":

```sql
-- Postgres
SELECT DISTINCT ON (customer_id) customer_id, id, ordered_at
FROM orders
ORDER BY customer_id, ordered_at DESC;
```

## Previous and next row: LAG and LEAD

`LAG(col)` reads the value from the previous row in the window, `LEAD(col)` from the next. Both return NULL at
the edge. `LAG(col, 2)` looks two rows back; `LAG(col, 1, 0)` returns 0 instead of NULL.

```sql
-- Postgres
-- Days between each customer's consecutive orders, longest gaps first
SELECT customer_id, ordered_at,
       LAG(ordered_at) OVER w AS previous_order,
       ordered_at::date - (LAG(ordered_at) OVER w)::date AS gap_days
FROM orders
WINDOW w AS (PARTITION BY customer_id ORDER BY ordered_at)
ORDER BY gap_days DESC NULLS LAST;
```

```sql
-- MySQL
SELECT customer_id, ordered_at,
       LAG(ordered_at) OVER w AS previous_order,
       DATEDIFF(ordered_at, LAG(ordered_at) OVER w) AS gap_days
FROM orders
WINDOW w AS (PARTITION BY customer_id ORDER BY ordered_at)
ORDER BY gap_days DESC;
```

`WINDOW w AS (...)` names a window so you can reuse it; it works in both databases. Subtracting two Postgres
`date` values gives whole days (an integer). Subtracting two timestamps gives an `interval`; use
`EXTRACT(EPOCH FROM b - a) / 86400` for fractional days. Casting a `timestamptz` to `date` uses the session
time zone (`SHOW timezone;`); MySQL `DATEDIFF` ignores the time of day.

The same pattern finds changes: compare `price` with `LAG(price)` to see price changes, or `status` with
`LAG(status)` to see transitions.

## Running totals

`sum() OVER (ORDER BY ...)` adds up rows in order. Use an explicit frame so rows with equal timestamps do not
jump together:

```sql
-- Postgres and MySQL
SELECT id, paid_at, amount,
       sum(amount) OVER (ORDER BY paid_at, id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running_total
FROM payments
ORDER BY paid_at, id;
```

Example output:

```text
 id |        paid_at         | amount | running_total
----+------------------------+--------+---------------
  1 | 2025-01-03 10:01:00+00 | 120.99 |        120.99
  2 | 2025-02-14 18:31:00+00 | 129.00 |        249.99
  3 | 2025-02-15 09:01:00+00 |  25.00 |        274.99
  4 | 2025-02-16 10:00:00+00 | -25.00 |        249.99
```

Find the first row where the total reaches a threshold:

```sql
-- Postgres and MySQL
WITH t AS (
  SELECT paid_at,
         sum(amount) OVER (ORDER BY paid_at, id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running_total
  FROM payments
)
SELECT paid_at, running_total
FROM t
WHERE running_total >= 250
ORDER BY paid_at
LIMIT 1;
```

Add `PARTITION BY customer_id` for a running total per customer.

## Share of total and moving averages

```sql
-- Postgres and MySQL
-- Each product's share of revenue
SELECT p.sku, sum(oi.qty * oi.unit_price) AS revenue,
       round(100 * sum(oi.qty * oi.unit_price) / sum(sum(oi.qty * oi.unit_price)) OVER (), 1) AS pct
FROM order_items oi JOIN products p ON p.id = oi.product_id
GROUP BY p.id, p.sku
ORDER BY revenue DESC;
```

`sum(sum(x)) OVER ()` is the grand total of the grouped values: the inner `sum` is the GROUP BY aggregate,
the outer one is the window.

```sql
-- Postgres and MySQL
-- Average of the current and two previous payments
SELECT id, amount,
       avg(amount) OVER (ORDER BY paid_at ROWS BETWEEN 2 PRECEDING AND CURRENT ROW) AS moving_avg
FROM payments;
```

`FIRST_VALUE(col) OVER (PARTITION BY ... ORDER BY ...)` returns the first row's value in each window.
`LAST_VALUE` needs the frame `ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING`; with the default frame
it stops at the current row.

## Window mistakes

- Filtering on a window column in `WHERE`: wrap it in a CTE first.
- Forgetting `PARTITION BY`: the numbering runs across all customers instead of restarting.
- Ties in `ORDER BY`: add a unique column (`id`) as a tie-breaker so `ROW_NUMBER` and running totals are
  repeatable.
- MySQL before 8.0 has no window functions. Check with `SELECT VERSION();`.

## CTEs: name the steps of a query

`WITH name AS (SELECT ...)` defines a temporary result you can use like a table in the rest of the query. Use
CTEs to build an answer in steps you can test one at a time.

```sql
-- Postgres and MySQL
WITH spend AS (
  SELECT o.customer_id, sum(oi.qty * oi.unit_price) AS total
  FROM orders o JOIN order_items oi ON oi.order_id = o.id
  WHERE o.status <> 'cancelled'
  GROUP BY o.customer_id
),
ranked AS (
  SELECT customer_id, total, DENSE_RANK() OVER (ORDER BY total DESC) AS rnk
  FROM spend
)
SELECT c.name, r.total, r.rnk
FROM ranked r JOIN customers c ON c.id = r.customer_id
WHERE r.rnk <= 3
ORDER BY r.rnk;
```

Debug by replacing the final `SELECT` with `SELECT * FROM spend LIMIT 10` and checking each step.

## Recursive CTEs: walk a tree

A recursive CTE has an anchor (the starting rows) and a recursive part that joins back to the CTE itself,
`UNION ALL` between them. It repeats until the recursive part returns no new rows. The syntax is the same in
both databases.

```sql
-- Postgres and MySQL
-- Everyone under the CTO, directly or through their managers, with their depth
WITH RECURSIVE reports AS (
  SELECT id, name, manager_id, 1 AS depth
  FROM employees
  WHERE manager_id = (SELECT id FROM employees WHERE title = 'CTO')
  UNION ALL
  SELECT e.id, e.name, e.manager_id, r.depth + 1
  FROM employees e
  JOIN reports r ON e.manager_id = r.id
)
SELECT * FROM reports ORDER BY depth, name;
```

Example output:

```text
 id |  name   | manager_id | depth
----+---------+------------+-------
  3 | Ivan    |          2 |     1
  4 | Judy    |          2 |     1
  5 | Mallory |          3 |     2
```

Start the anchor at the person themselves (`WHERE title = 'CTO'`) if they should be included; start at their
direct reports, as above, if not. Count with `SELECT count(*) FROM reports`.

A category tree works the same way. Collect every category under one, then count what sits in any of them:

```sql
-- Postgres and MySQL
WITH RECURSIVE tree AS (
  SELECT id, name FROM categories WHERE name = 'Tools'
  UNION ALL
  SELECT c.id, c.name FROM categories c JOIN tree t ON c.parent_id = t.id
)
SELECT count(*) AS products_under_tools
FROM products p
WHERE p.category_id IN (SELECT id FROM tree);
```

Check whether the question wants the top category itself included (here, `Tools` is in the anchor, so products
directly in `Tools` count).

## Build a path through a tree

To show each row with its whole chain, carry a text column through the recursion. In MySQL the recursive
column's type is fixed by the anchor, so cast it wide (`CAST(... AS CHAR(1000))`), or a longer value fails with
"Data too long for column". To walk up from one row to the root instead, join the other way:
`JOIN tree t ON c.id = t.parent_id`.

```sql
-- Postgres
WITH RECURSIVE chain AS (
  SELECT id, name, manager_id, name::text AS path
  FROM employees WHERE manager_id IS NULL
  UNION ALL
  SELECT e.id, e.name, e.manager_id, c.path || ' > ' || e.name
  FROM employees e JOIN chain c ON e.manager_id = c.id
)
SELECT path FROM chain ORDER BY path;
```

```sql
-- MySQL
WITH RECURSIVE chain AS (
  SELECT id, name, manager_id, CAST(name AS CHAR(1000)) AS path
  FROM employees WHERE manager_id IS NULL
  UNION ALL
  SELECT e.id, e.name, e.manager_id, CONCAT(c.path, ' > ', e.name)
  FROM employees e JOIN chain c ON e.manager_id = c.id
)
SELECT path FROM chain ORDER BY path;
```

```text
Grace
Grace > Heidi
Grace > Heidi > Ivan
Grace > Heidi > Ivan > Mallory
```

## Recursion limits and loops

- Bad data can contain a loop (A manages B, B manages A). Postgres then runs until the statement timeout.
  Guard with a depth limit (`WHERE r.depth < 50` in the recursive part), or Postgres 14's
  `CYCLE id SET is_cycle USING visited` clause after the CTE.
- MySQL stops after 1000 levels by default with "Recursive query aborted after 1001 iterations"; raise it with
  `SET SESSION cte_max_recursion_depth = 10000;`.
- Use `UNION` instead of `UNION ALL` to drop duplicate rows when a node is reachable by two routes.
- Generate a series without a table: Postgres `generate_series(1, 10)`; MySQL
  `WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 10) SELECT i FROM n;`
