# Connecting and Exploring

Open this first when you land on a terminal with a database: how to log in, list databases and tables, see
columns, and find notes the schema's authors left in comments or stored code.

## Connect

| Goal | Postgres (`psql`) | MySQL (`mysql`) |
| ---- | ----------------- | --------------- |
| Connect to a host and database | `psql -h db.example.com -p 5432 -U alice -d shop` | `mysql -h db.example.com -P 3306 -u alice -p shop` |
| Use saved credentials | `~/.pgpass` or `PGHOST`, `PGUSER`, `PGDATABASE` env vars | `~/.my.cnf` `[client]` section |
| Run one query and exit | `psql -d shop -c 'SELECT count(*) FROM orders'` | `mysql shop -e 'SELECT count(*) FROM orders'` |
| Run a file of SQL | `psql -d shop -f report.sql` | `mysql shop < report.sql` |
| Output without headers or borders | `psql -At -c '...'` | `mysql -N -B -e '...'` |
| CSV output | `psql --csv -c '...' > out.csv` | `mysql -B -e '...' \| tr '\t' ','` (no quoting) |
| Vertical (one column per line) | `\x` or `\x auto` | end the query with `\G` instead of `;` |

If a variable or file already logs you in, plain `psql` or `mysql` is enough. `pgcli` and `mycli` work the same
way and add autocompletion.

`-p` means different things: in psql it is the port, in mysql it asks for a password (the port is `-P`).
Write `-pSECRET` with no space if you must pass a MySQL password on the command line.

## psql meta-commands

Meta-commands start with a backslash and need no semicolon.

| Command | What it does |
| ------- | ------------ |
| `\l`, `\l+` | list databases; `+` adds size and description |
| `\c shop` | connect to another database |
| `\dn`, `\dn+` | list schemas; `+` adds owner and description |
| `\dt` | list tables in the search path (`\dt *.*` for every schema, `\dt sales.*` for one) |
| `\dt+` | tables with size and description |
| `\d orders` | columns, types, indexes, foreign keys of a table |
| `\d+ orders` | same, plus column comments (descriptions) |
| `\dv`, `\dm`, `\di`, `\ds` | views, materialized views, indexes, sequences |
| `\df`, `\df+ name` | functions; `+` shows the source |
| `\sf name` | print one function's source |
| `\dd` | comments on constraints, rules, triggers and similar objects |
| `\du` | roles |
| `\x` | toggle expanded (vertical) output; `\x auto` switches for wide rows |
| `\timing` | show how long each query took |
| `\pset null '(null)'` | show NULL as a visible marker instead of blank |
| `\o out.txt` / `\o` | send output to a file / back to the screen |
| `\e` | edit the last query in `$EDITOR` |
| `\i file.sql` | run a file |
| `\?`, `\h SELECT` | help on meta-commands / on SQL syntax |
| `\q` | quit |

Long results open in a pager (`less`): press `q` to leave it, `/word` to search. `\pset pager off` turns it off.

## mysql client commands

```sql
-- MySQL
SHOW DATABASES;
USE shop;
SHOW TABLES;
SHOW FULL TABLES;                 -- marks views as VIEW
DESCRIBE orders;                  -- same as SHOW COLUMNS FROM orders
SHOW FULL COLUMNS FROM orders;    -- adds the Comment column
SHOW CREATE TABLE orders;         -- the full DDL, including comments and keys
SHOW INDEX FROM orders;
SELECT DATABASE(), CURRENT_USER(), VERSION();
```

In the client, `\G` ends a query with vertical output, `\c` clears a half-typed query, `\q` or `exit` quits,
`pager less -S` pages wide results, `nopager` turns it off.

## Count rows in every table

Both databases keep row estimates, which are fast but can be off (or 0 on a freshly loaded table). For an exact
number, `SELECT count(*)` the table.

```sql
-- Postgres
SELECT relname AS table_name, n_live_tup AS approx_rows
FROM pg_stat_user_tables
ORDER BY n_live_tup DESC;
```

```sql
-- MySQL
SELECT table_name, table_rows AS approx_rows
FROM information_schema.tables
WHERE table_schema = DATABASE()
ORDER BY table_rows DESC;
```

## information_schema: works in both

`information_schema` is the standard catalog. The same queries run in Postgres and MySQL. In Postgres the
schema is usually `public`; in MySQL the "schema" is the database name.

```sql
-- Postgres and MySQL: tables in the current database
SELECT table_schema, table_name, table_type
FROM information_schema.tables
WHERE table_schema NOT IN ('pg_catalog', 'information_schema', 'mysql', 'performance_schema', 'sys')
ORDER BY table_schema, table_name;
```

```sql
-- Postgres and MySQL: columns of one table, in order
SELECT column_name, data_type, is_nullable, column_default
FROM information_schema.columns
WHERE table_name = 'orders'
ORDER BY ordinal_position;
```

## Find which table has a column

The fastest way into an unknown schema: search column names.

```sql
-- Postgres and MySQL
SELECT table_name, column_name, data_type
FROM information_schema.columns
WHERE column_name LIKE '%email%'
  AND table_schema NOT IN ('pg_catalog', 'information_schema', 'mysql', 'performance_schema', 'sys');
```

## Foreign keys: how tables join

`\d orders` in psql and `SHOW CREATE TABLE orders` in MySQL list foreign keys. To see all of them at once:

```sql
-- Postgres
SELECT conrelid::regclass AS from_table, pg_get_constraintdef(oid) AS definition
FROM pg_constraint
WHERE contype = 'f'
ORDER BY 1;
```

```sql
-- MySQL
SELECT table_name, column_name, referenced_table_name, referenced_column_name
FROM information_schema.key_column_usage
WHERE table_schema = DATABASE() AND referenced_table_name IS NOT NULL;
```

No foreign keys declared? Look for matching names: `customer_id` in one table and `id` in `customers`.

## Read table and column comments

Schema authors often explain codes and units in comments. They do not show in `SELECT *`.

```sql
-- Postgres: table comments, then column comments
SELECT c.relname, obj_description(c.oid, 'pg_class') AS comment
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public' AND c.relkind IN ('r', 'v', 'm');

SELECT a.attrelid::regclass AS table_name, a.attname AS column_name,
       col_description(a.attrelid, a.attnum) AS comment
FROM pg_attribute a
WHERE col_description(a.attrelid, a.attnum) IS NOT NULL;
```

```sql
-- MySQL
SELECT table_name, table_comment FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_comment <> '';

SELECT table_name, column_name, column_comment FROM information_schema.columns
WHERE table_schema = DATABASE() AND column_comment <> '';
```

## Views, functions and stored procedures

Code that lives in the database (views, functions, procedures, triggers) is readable from the catalog.

```sql
-- Postgres
SELECT table_name, view_definition FROM information_schema.views WHERE table_schema = 'public';
SELECT p.proname, pg_get_functiondef(p.oid) AS source
FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
WHERE n.nspname NOT IN ('pg_catalog', 'information_schema');
SELECT event_object_table, trigger_name, action_statement FROM information_schema.triggers;
```

```sql
-- MySQL
SELECT routine_name, routine_type, routine_definition
FROM information_schema.routines WHERE routine_schema = DATABASE();
SHOW PROCEDURE STATUS WHERE Db = DATABASE();
SHOW FUNCTION STATUS WHERE Db = DATABASE();
SHOW TRIGGERS;
```

`SHOW CREATE PROCEDURE name\G` prints a procedure in full. `routine_definition` can be NULL if your account
is not the routine's owner and lacks privileges to see it; `SHOW CREATE` then shows the header only.

## pg_catalog basics

`information_schema` is portable; `pg_catalog` is Postgres's own, with more detail.

| Catalog | Holds |
| ------- | ----- |
| `pg_class` | tables, views, indexes, sequences (`relkind` r, v, i, S, m) |
| `pg_namespace` | schemas |
| `pg_attribute` | columns (`attrelid` = table oid, `attnum` > 0) |
| `pg_constraint` | primary, foreign, unique and check constraints |
| `pg_proc` | functions and procedures |
| `pg_description` | comments on any object |
| `pg_roles` | users and roles |
| `pg_settings` | server settings, same as `SHOW name` |

`'orders'::regclass` turns a name into an oid and back, which saves a join to `pg_class`.

## Search every text column for a value

When you know a value but not where it lives, generate one query per column and run them. This builds the SQL;
copy its output and run it.

```sql
-- Postgres
SELECT format('SELECT %L AS t, %L AS c, count(*) FROM %I.%I WHERE %I::text ILIKE %L;',
              table_name, column_name, table_schema, table_name, column_name, '%needle%')
FROM information_schema.columns
WHERE table_schema = 'public' AND data_type IN ('text', 'character varying', 'jsonb', 'json');
```

In psql, end that query with `\gexec` instead of `;` to run every generated statement at once.

## Read-only accounts and time limits

Shared lab accounts are often read-only and stop long queries. If a query is slow:

- Add `LIMIT 20` while you explore.
- Filter early (`WHERE`) and count instead of listing.
- Check the plan: `EXPLAIN SELECT ...` in both databases.
- Postgres: `SET statement_timeout = '10s';` for your session. MySQL: `SET SESSION max_execution_time = 10000;` (ms, SELECT only).

## Postgres vs MySQL quick table

The same task in each database. Details and examples are on the other pages of this book.

| Task | Postgres | MySQL 8 |
| ---- | -------- | ------- |
| List tables | `\dt` | `SHOW TABLES;` |
| Describe a table | `\d orders` | `DESCRIBE orders;` |
| Switch database | `\c shop` | `USE shop;` |
| Vertical output | `\x` | end with `\G` |
| Quote an identifier | `"Order Date"` | `` `Order Date` `` |
| Case-insensitive match | `ILIKE`, `~*` | `LIKE` (default collations ignore case) |
| Case-sensitive match | `LIKE`, `~` | `col COLLATE utf8mb4_bin LIKE ...` |
| Regex match | `s ~ 're'` | `s REGEXP 're'` |
| NULL-safe equals | `IS NOT DISTINCT FROM` | `<=>` |
| Integer division | `7 / 2` = 3 | `7 DIV 2` = 3 (`7 / 2` = 3.5) |
| Cast | `x::int`, `x::numeric` | `CAST(x AS SIGNED)`, `CAST(x AS DECIMAL(10,2))` |
| Conditional count | `count(*) FILTER (WHERE ...)` | `sum(condition)` |
| Join strings in a group | `string_agg(x, ',' ORDER BY x)` | `GROUP_CONCAT(x ORDER BY x SEPARATOR ',')` |
| First row per group | `DISTINCT ON (...)` or `ROW_NUMBER()` | `ROW_NUMBER()` |
| Full outer join | `FULL JOIN` | `LEFT JOIN ... UNION ... RIGHT JOIN` |
| INTERSECT / EXCEPT | yes | 8.0.31 and later |
| Recursive CTE | `WITH RECURSIVE` | `WITH RECURSIVE` |
| JSON field as text | `col ->> 'key'`, `col #>> '{a,b}'` | `col ->> '$.key'`, `col ->> '$.a.b'` |
| JSON array to rows | `jsonb_array_elements(col -> 'items')` | `JSON_TABLE(col, '$.items[*]' COLUMNS (...))` |
| JSON contains | `col @> '{"k": "v"}'` | `JSON_CONTAINS(col, '"v"', '$.k')` |
| Now / today | `now()`, `current_date` | `NOW()`, `CURDATE()` |
| Days between dates | `d2::date - d1::date` | `DATEDIFF(d2, d1)` |
| Add time | `d + interval '7 days'` | `d + INTERVAL 7 DAY` |
| Truncate to month | `date_trunc('month', d)` | `DATE_FORMAT(d, '%Y-%m-01')` |
| Format a date | `to_char(d, 'YYYY-MM-DD')` | `DATE_FORMAT(d, '%Y-%m-%d')` |
| Day of week | `EXTRACT(DOW FROM d)` 0 = Sun | `DAYOFWEEK(d)` 1 = Sun |
| Concatenate | `a \|\| b` | `CONCAT(a, b)` |
| Nth delimited part | `split_part(s, '-', n)` | `SUBSTRING_INDEX(SUBSTRING_INDEX(s, '-', n), '-', -1)` |
| Character length | `length(s)` | `CHAR_LENGTH(s)` |
| List functions/procedures | `\df`, `pg_proc` | `SHOW PROCEDURE STATUS`, `information_schema.routines` |
| Column comments | `\d+ table`, `col_description()` | `SHOW FULL COLUMNS FROM table` |
| Query time limit | `SET statement_timeout = '10s'` | `SET max_execution_time = 10000` |
