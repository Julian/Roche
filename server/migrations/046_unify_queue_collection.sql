-- 046_unify_queue_collection.sql
--
-- Collapses all per-kind and custom `want` collections into the single canonical Queue collection
-- (`2ef71101-a716-5331-9515-cb7b5ce8b3c3`, slug `'want:read'`, title `'Queue'`).

-- 1. Snapshot `sync_clock.current_seq` and canonical Queue `sync_seq` so fresh databases retain
--    `current_seq = 0` and `entries.sync_seq = 0` when no legacy want collections exist.
CREATE TEMP TABLE _mig046_clock AS
SELECT
    current_seq AS prev_seq,
    COALESCE(
        (SELECT sync_seq FROM entries WHERE id = '2ef71101-a716-5331-9515-cb7b5ce8b3c3'),
        0
    ) AS prev_queue_seq
FROM sync_clock
WHERE id = 1;

-- 2. Capture all legacy `want` collections (`collection_role = 'want'` other than canonical Queue).
CREATE TEMP TABLE _mig046_legacy_wants AS
SELECT collection_id AS id
FROM collection_specs
WHERE collection_role = 'want'
  AND collection_id != '2ef71101-a716-5331-9515-cb7b5ce8b3c3';

-- 3. Ensure canonical Queue exists with title `'Queue'`, slug `'want:read'`, role `'want'`.
INSERT INTO entries (id, kind, title, created_at, updated_at, hlc, sync_seq)
VALUES (
    '2ef71101-a716-5331-9515-cb7b5ce8b3c3',
    'collection',
    'Queue',
    '1970-01-01T00:00:00+00:00',
    '1970-01-01T00:00:00+00:00',
    '000000000000000-0000-server',
    0
)
ON CONFLICT(id) DO UPDATE SET
    title = 'Queue',
    merged_into_id = NULL
WHERE title != 'Queue' OR merged_into_id IS NOT NULL;

INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
VALUES ('2ef71101-a716-5331-9515-cb7b5ce8b3c3', 'want:read', 'want', NULL)
ON CONFLICT(collection_id) DO UPDATE SET
    slug = 'want:read',
    collection_role = 'want',
    rule_json = NULL
WHERE slug IS NOT 'want:read'
   OR collection_role != 'want'
   OR rule_json IS NOT NULL;

INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id)
VALUES ('slug', 'want:read', '2ef71101-a716-5331-9515-cb7b5ce8b3c3');

-- 4. Deduplicate and upsert memberships from all legacy want collections into canonical Queue
--    (winning by `hlc DESC, strftime('%Y-%m-%dT%H:%M:%fZ', added_at) DESC`, preserving non-null
--    `position`, excluding self-containment and legacy want collection rows themselves).
INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
SELECT
    '2ef71101-a716-5331-9515-cb7b5ce8b3c3',
    ranked.entry_id,
    COALESCE(ranked.position, pos_fallback.first_pos),
    ranked.added_at,
    ranked.hlc
FROM (
    SELECT
        ce.entry_id,
        ce.position,
        ce.added_at,
        ce.hlc,
        ROW_NUMBER() OVER (
            PARTITION BY ce.entry_id
            ORDER BY
                ce.hlc DESC,
                strftime('%Y-%m-%dT%H:%M:%fZ', ce.added_at) DESC,
                ce.collection_id ASC
        ) AS rn
    FROM collection_entries ce
    WHERE ce.collection_id IN (SELECT id FROM _mig046_legacy_wants)
      AND ce.entry_id != '2ef71101-a716-5331-9515-cb7b5ce8b3c3'
      AND ce.entry_id NOT IN (SELECT id FROM _mig046_legacy_wants)
) AS ranked
LEFT JOIN (
    SELECT
        ce.entry_id,
        ce.position AS first_pos,
        ROW_NUMBER() OVER (
            PARTITION BY ce.entry_id
            ORDER BY
                ce.hlc DESC,
                strftime('%Y-%m-%dT%H:%M:%fZ', ce.added_at) DESC,
                ce.collection_id ASC
        ) AS rn
    FROM collection_entries ce
    WHERE ce.collection_id IN (SELECT id FROM _mig046_legacy_wants)
      AND ce.position IS NOT NULL
) AS pos_fallback
  ON pos_fallback.entry_id = ranked.entry_id AND pos_fallback.rn = 1
WHERE ranked.rn = 1
ON CONFLICT(collection_id, entry_id) DO UPDATE SET
    position = COALESCE(
        CASE
            WHEN excluded.hlc > collection_entries.hlc
              OR (excluded.hlc = collection_entries.hlc
                  AND strftime('%Y-%m-%dT%H:%M:%fZ', excluded.added_at)
                      > strftime('%Y-%m-%dT%H:%M:%fZ', collection_entries.added_at))
            THEN excluded.position
            ELSE collection_entries.position
        END,
        collection_entries.position,
        excluded.position
    ),
    added_at = CASE
        WHEN excluded.hlc > collection_entries.hlc
          OR (excluded.hlc = collection_entries.hlc
              AND strftime('%Y-%m-%dT%H:%M:%fZ', excluded.added_at)
                  > strftime('%Y-%m-%dT%H:%M:%fZ', collection_entries.added_at))
        THEN excluded.added_at
        ELSE collection_entries.added_at
    END,
    hlc = CASE
        WHEN excluded.hlc > collection_entries.hlc THEN excluded.hlc
        ELSE collection_entries.hlc
    END;

DELETE FROM collection_entries
WHERE collection_id IN (SELECT id FROM _mig046_legacy_wants);

-- 5. Re-scope legacy want priority comparisons onto canonical Queue BEFORE deleting legacy
--    entries so `ON DELETE CASCADE` never loses priority comparisons. Startup maintenance re-keys
--    comparison IDs to their canonical deterministic UUIDs.
UPDATE comparisons
SET scope_collection_id = '2ef71101-a716-5331-9515-cb7b5ce8b3c3'
WHERE scope_collection_id IN (SELECT id FROM _mig046_legacy_wants);

-- 6. Remove legacy `<legacy_want_id>\0<entry_id>` collection_entry tombstones, then delete legacy
--    want rows from dependent tables and `entries`.
DELETE FROM sync_tombstones
WHERE entity_type = 'collection_entry'
  AND instr(CAST(natural_key AS BLOB), X'00') > 0
  AND CAST(
      substr(
          CAST(natural_key AS BLOB),
          1,
          instr(CAST(natural_key AS BLOB), X'00') - 1
      ) AS TEXT
  ) IN (SELECT id FROM _mig046_legacy_wants);

DELETE FROM collection_generators
WHERE collection_id IN (SELECT id FROM _mig046_legacy_wants);

DELETE FROM collection_specs
WHERE collection_id IN (SELECT id FROM _mig046_legacy_wants);

DELETE FROM entry_identifiers
WHERE entry_id IN (SELECT id FROM _mig046_legacy_wants);

DELETE FROM entries
WHERE id IN (SELECT id FROM _mig046_legacy_wants);

-- 7. Preserve the baseline `sync_clock` watermark when no legacy want collections existed to migrate
--    (ensuring fresh DBs stay at `current_seq = 0`, `entries.sync_seq = 0`).
UPDATE entries
SET sync_seq = (SELECT prev_queue_seq FROM _mig046_clock)
WHERE id = '2ef71101-a716-5331-9515-cb7b5ce8b3c3'
  AND NOT EXISTS (SELECT 1 FROM _mig046_legacy_wants);

UPDATE sync_clock
SET current_seq = (SELECT prev_seq FROM _mig046_clock)
WHERE id = 1
  AND NOT EXISTS (SELECT 1 FROM _mig046_legacy_wants);

DROP TABLE _mig046_legacy_wants;
DROP TABLE _mig046_clock;
