/** "Postgres: joins" is group Postgres, sub joins; a category without a colon is its own group. */
export function categoryParts(category: string | null | undefined): { group: string; sub: string | null } {
  const name = (category ?? '').trim() || 'General';
  const at = name.indexOf(':');
  if (at <= 0) return { group: name, sub: null };
  return { group: name.slice(0, at).trim(), sub: name.slice(at + 1).trim() || null };
}
