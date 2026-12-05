-- Fill in the seeded museum's recurring public venue, not the location of each scraped event:
-- https://www.racunalniski-muzej.si/obiscite_nas/
UPDATE organisations
SET venue_name = coalesce(nullif(btrim(venue_name), ''), 'Računalniški muzej'),
    venue_address = 'Celovška cesta 111, 1000 Ljubljana',
    region = CASE
        WHEN region_manual THEN region
        ELSE region_of('Računalniški muzej', 'Celovška cesta 111, 1000 Ljubljana')
    END
WHERE id = '6f0b7c1e-0a3d-4c55-9b35-0d1c6a2b0007'
  AND deleted_at IS NULL
  AND nullif(btrim(venue_address), '') IS NULL
  AND (
      nullif(btrim(venue_name), '') IS NULL
      OR fold_sl(btrim(venue_name)) = 'racunalniski muzej'
  );
