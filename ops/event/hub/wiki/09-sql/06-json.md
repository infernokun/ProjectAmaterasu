# JSON in SQL

Reach for this when a column holds JSON: product attributes, an event payload, a list of items inside one
row. Postgres and MySQL both query inside JSON, with different operators. Examples use `products.details`, like
`{"brand": "Acme", "weight_kg": 2, "tags": ["power", "diy"], "dims": {"w": 10, "h": 25}}`, and
`shipments.manifest`, like `{"carrier": "UPS", "items": [{"sku": "SKU-100", "qty": 3}]}`.

## Look at the JSON first

```sql
-- Postgres
SELECT id, jsonb_pretty(details) FROM products LIMIT 2;
SELECT DISTINCT jsonb_object_keys(details) AS key FROM products ORDER BY 1;   -- every top-level key in use
SELECT pg_typeof(details) FROM products LIMIT 1;                            -- json, jsonb or text?
```

```sql
-- MySQL
SELECT id, JSON_PRETTY(details) FROM products LIMIT 2;
SELECT DISTINCT JSON_KEYS(details) FROM products;
SELECT JSON_TYPE(details) FROM products LIMIT 1;
```

If the column is plain `text`, cast it before using JSON operators: `details::jsonb` in Postgres,
`CAST(details AS JSON)` in MySQL (MySQL also accepts JSON functions on text that holds valid JSON).

## Read a field

| Goal | Postgres (`jsonb`) | MySQL (`JSON`) |
| ---- | ------------------ | -------------- |
| Field as JSON | `details -> 'brand'` gives `"Acme"` | `details -> '$.brand'` gives `"Acme"` |
| Field as text | `details ->> 'brand'` gives `Acme` | `details ->> '$.brand'` gives `Acme` |
| Nested field as text | `details #>> '{dims,w}'` or `details -> 'dims' ->> 'w'` | `details ->> '$.dims.w'` |
| Array element (first) | `details -> 'tags' ->> 0` | `details ->> '$.tags[0]'` |
| Same, long form | `jsonb_extract_path_text(details, 'dims', 'w')` | `JSON_UNQUOTE(JSON_EXTRACT(details, '$.dims.w'))` |
| Array length | `jsonb_array_length(details -> 'tags')` | `JSON_LENGTH(details, '$.tags')` |
| Key exists | `details ? 'weight_kg'` | `JSON_CONTAINS_PATH(details, 'one', '$.weight_kg')` |

Use the text form (`->>`) for comparisons and output. The JSON form keeps the quotes (`"Acme"`), which breaks
string functions, `LIKE` and exported results. In Postgres, `details -> 'brand' = 'Acme'` even fails with
"invalid input syntax for type json".

```sql
-- Postgres
SELECT sku, details ->> 'brand' AS brand, (details ->> 'weight_kg')::int AS weight
FROM products
WHERE (details ->> 'weight_kg')::int >= 2
ORDER BY weight DESC;
```

```sql
-- MySQL
SELECT sku, details ->> '$.brand' AS brand, CAST(details ->> '$.weight_kg' AS UNSIGNED) AS weight
FROM products
WHERE CAST(details ->> '$.weight_kg' AS UNSIGNED) >= 2
ORDER BY weight DESC;
```

`->>` always returns text. Cast it before comparing numbers, or `'10' < '9'` sorts as text. A missing key
gives NULL, so rows without the key drop out of a `WHERE` on it.

## Filter by containment

```sql
-- Postgres
SELECT sku FROM products WHERE details @> '{"brand": "Acme"}';          -- has brand Acme
SELECT sku FROM products WHERE details -> 'tags' ? 'power';             -- tags array contains "power"
SELECT sku FROM products WHERE details @> '{"tags": ["power", "pro"]}'; -- contains both
```

```sql
-- MySQL
SELECT sku FROM products WHERE JSON_CONTAINS(details, '"Acme"', '$.brand');
SELECT sku FROM products WHERE 'power' MEMBER OF (details -> '$.tags');
SELECT sku FROM products WHERE JSON_CONTAINS(details -> '$.tags', '["power", "pro"]');
```

`@>` checks that the left JSON contains the right one, at any depth of the structure you give. In MySQL the
second argument of `JSON_CONTAINS` must itself be JSON: a string needs its own double quotes (`'"Acme"'`).
`MEMBER OF` needs MySQL 8.0.17 or later.

Matching text inside an array regardless of case:

```sql
-- Postgres
SELECT sku FROM products p
WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(p.details -> 'tags') t WHERE lower(t) = 'power');
```

## Expand an array into rows

One row per array element is the way to count, sum or join on items inside JSON.

```sql
-- Postgres
SELECT s.id, item ->> 'sku' AS sku, (item ->> 'qty')::int AS qty
FROM shipments s
CROSS JOIN LATERAL jsonb_array_elements(s.manifest -> 'items') AS item;
```

```sql
-- MySQL
SELECT s.id, j.sku, j.qty
FROM shipments s,
     JSON_TABLE(s.manifest, '$.items[*]'
       COLUMNS (sku VARCHAR(40) PATH '$.sku',
                qty INT         PATH '$.qty')) AS j;
```

```text
 id |   sku   | qty
----+---------+-----
  1 | SKU-100 |   3
  1 | SKU-101 |   1
  2 | SKU-100 |   2
  3 | SKU-103 |   5
```

Then aggregate as usual:

```sql
-- Postgres
SELECT item ->> 'sku' AS sku, sum((item ->> 'qty')::int) AS units
FROM shipments s, jsonb_array_elements(s.manifest -> 'items') AS item
WHERE s.warehouse = 'east'
GROUP BY 1
ORDER BY units DESC;
```

```sql
-- MySQL
SELECT j.sku, sum(j.qty) AS units
FROM shipments s,
     JSON_TABLE(s.manifest, '$.items[*]' COLUMNS (sku VARCHAR(40) PATH '$.sku', qty INT PATH '$.qty')) AS j
WHERE s.warehouse = 'east'
GROUP BY j.sku
ORDER BY units DESC;
```

For an array of plain strings, use `jsonb_array_elements_text(...)` in Postgres, or in MySQL
`JSON_TABLE(col, '$.tags[*]' COLUMNS (tag VARCHAR(50) PATH '$'))`. Add `FOR ORDINALITY` in JSON_TABLE
(`n FOR ORDINALITY`) or `WITH ORDINALITY` in Postgres to keep each element's position.

## Expand an object into key/value rows

```sql
-- Postgres
SELECT p.sku, kv.key, kv.value
FROM products p, jsonb_each_text(p.details) AS kv
WHERE jsonb_typeof(p.details -> kv.key) <> 'array';
```

`jsonb_each` returns values as JSON; `jsonb_each_text` returns them as text. In MySQL, list keys with
`JSON_KEYS(col)` and expand that array with `JSON_TABLE`.

## Find a value anywhere in a document

When you do not know the path:

```sql
-- Postgres
SELECT sku FROM products WHERE details::text ILIKE '%acme%';                   -- crude but quick
SELECT sku, jsonb_path_query(details, 'strict $.**.w') FROM products;           -- any key "w" at any depth
SELECT sku FROM products WHERE jsonb_path_exists(details, '$.** ? (@ == 3)');  -- any value equal to 3
```

```sql
-- MySQL
SELECT sku FROM products WHERE CAST(details AS CHAR) LIKE '%acme%';
SELECT sku, JSON_SEARCH(details, 'one', 'Acme') AS path FROM products;           -- path of a string value
SELECT sku, JSON_EXTRACT(details, '$**.w') FROM products;                         -- any key "w" at any depth
```

`JSON_SEARCH` only finds string values, and returns the path (like `"$.brand"`) or NULL.

## JSON with old and new values

Audit and change-log tables often store before and after values as JSON, sometimes as numbers and sometimes as
strings. Read both forms the same way by extracting as text and casting:

```sql
-- Postgres
SELECT '{"old": {"price": "29.99"}, "new": {"price": 24.5}}'::jsonb #>> '{new,price}' AS new_price;
```

```sql
-- MySQL
SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT('{"old": {"price": "29.99"}, "new": {"price": 24.5}}', '$.new.price'))
            AS DECIMAL(10,2)) AS new_price;
```

Cast before comparing: the extracted value is text, and `'24.5' = 24.50` only works once both sides are numbers.

## Build JSON in a query

| Goal | Postgres | MySQL |
| ---- | -------- | ----- |
| Object | `jsonb_build_object('sku', sku, 'price', price)` | `JSON_OBJECT('sku', sku, 'price', price)` |
| Array of rows | `jsonb_agg(sku ORDER BY sku)` | `JSON_ARRAYAGG(sku)` |
| Whole row as JSON | `SELECT to_jsonb(p) FROM products p` | build it with `JSON_OBJECT` |

## Postgres json vs jsonb

- `jsonb` is parsed and indexed; operators like `@>`, `?` and `jsonb_*` functions need it.
- A `json` column keeps the original text and key order. Cast it: `col::jsonb @> '{...}'`.
- `->` and `->>` work on both types.
