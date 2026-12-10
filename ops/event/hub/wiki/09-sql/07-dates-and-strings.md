# Dates and Strings

Reach for this when you filter by a date range, group by month or weekday, measure the time between two
events, convert time zones, or clean, split and search text. Postgres and MySQL name most of these functions
differently; each section shows both.

## Filter a date range

Use a half-open range: start inclusive, end exclusive. It works for `date`, `timestamp` and `timestamptz`, and
can use an index.

```sql
-- Postgres and MySQL
SELECT count(*) FROM orders
WHERE ordered_at >= '2025-01-01' AND ordered_at < '2026-01-01';
```

Avoid `BETWEEN '2025-01-01' AND '2025-12-31'` on timestamps: it stops at midnight at the start of Dec 31.
Also avoid wrapping the column in a function (`EXTRACT(YEAR FROM ordered_at) = 2025`) on big tables; it is
correct, but slower.

## Current time and arithmetic

| Goal | Postgres | MySQL |
| ---- | -------- | ----- |
| Now | `now()` (timestamptz) | `NOW()` (session time zone), `UTC_TIMESTAMP()` |
| Today | `current_date` | `CURDATE()` |
| 7 days ago | `now() - interval '7 days'` | `NOW() - INTERVAL 7 DAY` |
| Add a month | `d + interval '1 month'` | `DATE_ADD(d, INTERVAL 1 MONTH)` |
| Days between two dates | `d2::date - d1::date` (integer) | `DATEDIFF(d2, d1)` |
| Difference in hours, minutes, ... | `EXTRACT(EPOCH FROM t2 - t1) / 3600` | `TIMESTAMPDIFF(HOUR, t1, t2)` |
| Timestamp minus timestamp | an `interval`, like `112 days 13:30:00` | use `TIMESTAMPDIFF` |
| Age in years | `date_part('year', age(d))` | `TIMESTAMPDIFF(YEAR, d, CURDATE())` |

Argument order differs: MySQL `DATEDIFF(later, earlier)` but `TIMESTAMPDIFF(unit, earlier, later)`.
`TIMESTAMPDIFF` counts whole units and rounds down.

## Extract parts of a date

| Part | Postgres | MySQL |
| ---- | -------- | ----- |
| Year, month, day | `EXTRACT(YEAR FROM d)`, `MONTH`, `DAY` | `YEAR(d)`, `MONTH(d)`, `DAY(d)` (or `EXTRACT`) |
| Hour | `EXTRACT(HOUR FROM t)` | `HOUR(t)` |
| Day of week | `EXTRACT(DOW FROM d)`: 0 = Sunday ... 6 = Saturday | `DAYOFWEEK(d)`: 1 = Sunday ... 7 = Saturday |
| ISO day of week | `EXTRACT(ISODOW FROM d)`: 1 = Monday ... 7 = Sunday | `WEEKDAY(d)`: 0 = Monday ... 6 = Sunday |
| Day name | `to_char(d, 'FMDay')` gives `Saturday` | `DAYNAME(d)` gives `Saturday` |
| Quarter, week | `EXTRACT(QUARTER FROM d)`, `EXTRACT(WEEK FROM d)` | `QUARTER(d)`, `WEEK(d, 3)` (ISO week) |
| Unix epoch seconds | `EXTRACT(EPOCH FROM t)` | `UNIX_TIMESTAMP(t)` |

The day-of-week numbering is the classic off-by-one. Check it on a date you know:

```sql
-- Postgres
SELECT EXTRACT(DOW FROM date '2025-06-07') AS dow, to_char(date '2025-06-07', 'FMDay') AS name;  -- 6, Saturday
```

```sql
-- MySQL
SELECT DAYOFWEEK('2025-06-07') AS dow, DAYNAME('2025-06-07') AS name;   -- 7, Saturday
```

Weekend orders, both ways:

```sql
-- Postgres
SELECT count(*) FROM orders
WHERE ordered_at >= '2025-01-01' AND ordered_at < '2026-01-01'
  AND EXTRACT(ISODOW FROM ordered_at) IN (6, 7);
```

```sql
-- MySQL
SELECT count(*) FROM orders
WHERE ordered_at >= '2025-01-01' AND ordered_at < '2026-01-01'
  AND DAYOFWEEK(ordered_at) IN (1, 7);
```

## Truncate and group by period

```sql
-- Postgres
SELECT date_trunc('month', ordered_at)::date AS month, count(*)
FROM orders GROUP BY 1 ORDER BY 1;
-- date_trunc accepts 'year', 'quarter', 'month', 'week' (Monday start), 'day', 'hour', 'minute'
```

```sql
-- MySQL
SELECT DATE_FORMAT(ordered_at, '%Y-%m-01') AS month, count(*)
FROM orders GROUP BY month ORDER BY month;
-- DATE(ordered_at) truncates to the day
```

## Format and parse dates

| Goal | Postgres `to_char` / `to_date` | MySQL `DATE_FORMAT` / `STR_TO_DATE` |
| ---- | ------------------------------ | ----------------------------------- |
| `2025-06-07` | `to_char(t, 'YYYY-MM-DD')` | `DATE_FORMAT(t, '%Y-%m-%d')` |
| `2025-06-07 08:00:00` | `to_char(t, 'YYYY-MM-DD HH24:MI:SS')` | `DATE_FORMAT(t, '%Y-%m-%d %H:%i:%s')` |
| `Jun 07, 2025` | `to_char(t, 'Mon DD, YYYY')` | `DATE_FORMAT(t, '%b %d, %Y')` |
| Parse `07/06/2025` (day first) | `to_date('07/06/2025', 'DD/MM/YYYY')` | `STR_TO_DATE('07/06/2025', '%d/%m/%Y')` |
| Parse ISO text | `'2025-06-07T08:00:00Z'::timestamptz` | `CAST('2025-06-07 08:00:00' AS DATETIME)` |
| From Unix epoch | `to_timestamp(1749283200)` | `FROM_UNIXTIME(1749283200)` |

In MySQL, minutes are `%i` (not `%m`, which is the month) and `%s` is seconds.

## Time zones

- Postgres `timestamptz` stores an instant and prints it in the session zone (`SHOW timezone;`). Set
  `SET timezone = 'UTC';` before reading times you must report in UTC.
- Postgres `timestamp` (without time zone) and MySQL `DATETIME` store wall-clock time with no zone. Know which
  zone the data was written in.
- MySQL `TIMESTAMP` columns convert to and from the session zone (`SELECT @@session.time_zone;`).

```sql
-- Postgres
SET timezone = 'UTC';
SELECT ordered_at, ordered_at AT TIME ZONE 'America/New_York' AS new_york_wall_clock
FROM orders LIMIT 3;
```

```sql
-- MySQL
SELECT ordered_at, CONVERT_TZ(ordered_at, '+00:00', '-05:00') AS shifted
FROM orders LIMIT 3;
```

MySQL accepts named zones like `'America/New_York'` in `CONVERT_TZ` only if the server's time zone tables
are loaded; numeric offsets always work.

## Change case, trim and measure

| Goal | Postgres | MySQL |
| ---- | -------- | ----- |
| Lower / upper case | `lower(s)`, `upper(s)` | `LOWER(s)`, `UPPER(s)` |
| Trim spaces | `trim(s)`, `ltrim`, `rtrim` | `TRIM(s)`, `LTRIM`, `RTRIM` |
| Length in characters | `length(s)` or `char_length(s)` | `CHAR_LENGTH(s)` (`LENGTH` counts bytes) |
| Concatenate | `a \|\| ' ' \|\| b` or `concat(a, ' ', b)` | `CONCAT(a, ' ', b)` (`\|\|` is OR by default) |
| Replace | `replace(s, 'old', 'new')` | `REPLACE(s, 'old', 'new')` |
| Reverse | `reverse(s)` | `REVERSE(s)` |
| Pad | `lpad(s, 5, '0')` | `LPAD(s, 5, '0')` |
| First / last n characters | `left(s, 3)`, `right(s, 3)` | `LEFT(s, 3)`, `RIGHT(s, 3)` |

`concat()` skips NULLs; `||` in Postgres and `CONCAT()` in MySQL return NULL if any part is NULL.

## Substrings and splitting

| Goal | Postgres | MySQL |
| ---- | -------- | ----- |
| Characters 2 to 4 | `substring(s from 2 for 3)` or `substr(s, 2, 3)` | `SUBSTRING(s, 2, 3)` |
| Position of a substring | `strpos(s, '@')` or `position('@' in s)` | `LOCATE('@', s)` or `INSTR(s, '@')` |
| Nth part of a delimited string | `split_part(s, '-', 2)` | `SUBSTRING_INDEX(SUBSTRING_INDEX(s, '-', 2), '-', -1)` |
| Everything before the first `@` | `split_part(email, '@', 1)` | `SUBSTRING_INDEX(email, '@', 1)` |
| Everything after the last `@` | `split_part(email, '@', -1)` (Postgres 14+) | `SUBSTRING_INDEX(email, '@', -1)` |
| Split into rows | `unnest(string_to_array(s, ','))` or `regexp_split_to_table(s, ',')` | `JSON_TABLE` on a built array, or a recursive CTE |

```sql
-- Postgres
SELECT email, split_part(email, '@', 2) AS domain, count(*) OVER (PARTITION BY lower(split_part(email, '@', 2))) AS same_domain
FROM customers;
```

```sql
-- MySQL
SELECT email, SUBSTRING_INDEX(email, '@', -1) AS domain
FROM customers;
```

## Search text with regular expressions

| Goal | Postgres | MySQL 8 |
| ---- | -------- | ------- |
| Matches (case-sensitive) | `s ~ 'pattern'` | `REGEXP_LIKE(s, 'pattern', 'c')` |
| Matches (ignore case) | `s ~* 'pattern'` | `s REGEXP 'pattern'` (follows the collation) or `REGEXP_LIKE(s, 'pattern', 'i')` |
| Does not match | `s !~ 'pattern'`, `s !~* 'pattern'` | `s NOT REGEXP 'pattern'` |
| Extract first match | `substring(s from '[0-9]+')` | `REGEXP_SUBSTR(s, '[0-9]+')` |
| Extract a capture group | `(regexp_match(s, 'id=([0-9]+)'))[1]` | `REGEXP_REPLACE(s, '.*id=([0-9]+).*', '$1')` |
| Replace | `regexp_replace(s, '\s+', ' ', 'g')` | `REGEXP_REPLACE(s, '\\s+', ' ')` (all matches by default) |
| Count matches | `regexp_count(s, 'ab')` (Postgres 15+) | `(CHAR_LENGTH(s) - CHAR_LENGTH(REPLACE(s, 'ab', ''))) / CHAR_LENGTH('ab')` |

Whole words only: Postgres `\m` and `\M` (`s ~* '\mdrill\M'`), MySQL 8 `\\b` (`s REGEXP '\\bdrill\\b'`).

```sql
-- Postgres
SELECT name FROM products WHERE name ~* '\mdrill\M';
SELECT count(*) FROM customers WHERE email ~* '@example\.(com|org)$';
```

```sql
-- MySQL
SELECT name FROM products WHERE name REGEXP '\\bdrill\\b';
SELECT REGEXP_SUBSTR('order id=4521 shipped', '[0-9]+') AS first_number;
```

## Messy text: checks that catch wrong answers

```sql
-- Postgres
SELECT count(*) FILTER (WHERE name <> trim(name))  AS padded,
       count(*) FILTER (WHERE name <> lower(name)) AS has_capitals,
       count(DISTINCT name) AS distinct_raw,
       count(DISTINCT lower(trim(name))) AS distinct_clean
FROM products;
```

- Compare `count(DISTINCT col)` with `count(DISTINCT lower(trim(col)))` to see whether case or spaces hide
  duplicates.
- Text that reads backwards (`reverse(s)`), base64 (`convert_from(decode(s, 'base64'), 'UTF8')` in Postgres,
  `FROM_BASE64(s)` in MySQL) or hex (`convert_from(decode(s, 'hex'), 'UTF8')`, `UNHEX(s)`) can be decoded in the
  query itself.
- Search case-insensitively for a word in long text: Postgres `body ILIKE '%word%'`, MySQL `body LIKE '%word%'`.
