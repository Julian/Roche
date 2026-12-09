-- Include all catalog entries of each kind in the 14 built-in dynamic kind lists.
-- Default list views and ranking pools filter to engaged entries (started, finished,
-- albums with a started/finished track, or already compared) while allowing users
-- to view all entries via the UI status filter.
UPDATE collection_specs
SET rule_json = REPLACE(rule_json, ',"consumed":true}', '}')
WHERE collection_id IN (
    '0d74bce5-771c-5122-bf2d-d7dc3f68a1d4',
    'bffa52e5-0677-5308-aa74-201cac815feb',
    'd2aa0f2d-1cf3-5dbe-bf23-34d17cdad750',
    '636837ac-f2e1-51fb-ad08-5b46140ac321',
    '175c211c-17bf-523e-a1a9-6a22193b15e9',
    '1c56766b-e5a9-56c9-ae4a-c673b5b11de6',
    '352c21a8-5ca1-5cc9-bfa1-c86f4f6b3b4c',
    '7193be63-2096-5374-a56d-a5f259f61a52',
    'f0755a78-43d6-56aa-b2e5-949a40a5f7af',
    '8221ef29-2a87-5e0d-a26d-486fdec2e7fb',
    'f735d41a-f818-5604-968d-3be29348e322',
    '797f9bbe-7e01-5d2d-9770-4c0c6ef4acee',
    '364c283b-0f86-517b-bbe1-08d47489b42f',
    '6504f243-80e9-5d20-9f7a-30f82c68a3b3'
)
AND rule_json LIKE '%"consumed":true}';
