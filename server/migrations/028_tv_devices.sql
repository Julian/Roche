CREATE TABLE IF NOT EXISTS tv_devices (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL CHECK(length(trim(name)) > 0),
    screen_id TEXT NOT NULL UNIQUE,
    lounge_token TEXT NOT NULL,
    token_expires_at INTEGER NOT NULL DEFAULT 0 CHECK(token_expires_at >= 0),
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
) STRICT;
