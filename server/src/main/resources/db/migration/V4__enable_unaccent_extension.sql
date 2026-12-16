-- Diacritics-insensitive substring filters: every list-endpoint text filter renders
-- LOWER(public.unaccent(col)) LIKE LOWER(public.unaccent(<pattern>)) (containsNormalized in infra/db/Sql.kt). Folding both sides
-- through the SAME PostgreSQL function means the rules can never drift between the query text and the stored text.
-- unaccent ships in postgres contrib and is a TRUSTED extension: the application role only needs CREATE on the database.
CREATE EXTENSION IF NOT EXISTS unaccent;
