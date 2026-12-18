use sqlx::{FromRow, QueryBuilder, Sqlite, SqliteConnection, sqlite::SqliteRow};

/// Maximum number of bound IDs per SQLite `IN (...)` chunk, staying safely below SQLite's
/// default `SQLITE_MAX_VARIABLE_NUMBER` limit even when queries bind additional filter parameters.
pub const SQLITE_BIND_CHUNK: usize = 450;

/// Appends a comma-separated list of bound string values into an open `IN (` clause on `qb`.
pub fn push_bound_id_list<S: AsRef<str>>(qb: &mut QueryBuilder<Sqlite>, ids: &[S]) {
    let mut sep = qb.separated(", ");
    for id in ids {
        sep.push_bind(id.as_ref().to_owned());
    }
}

/// Executes a chunked `SELECT ... IN (...) ...` query returning typed rows across all chunks.
pub async fn fetch_chunked_by_ids<T, S>(
    conn: &mut SqliteConnection,
    ids: &[S],
    prefix: &str,
    suffix: &str,
) -> std::result::Result<Vec<T>, sqlx::Error>
where
    T: for<'r> FromRow<'r, SqliteRow> + Send + Unpin,
    S: AsRef<str> + Sync,
{
    fetch_chunked_with_builder(conn, ids, |chunk| {
        let mut qb = QueryBuilder::<Sqlite>::new(prefix);
        push_bound_id_list(&mut qb, chunk);
        qb.push(suffix);
        qb
    })
    .await
}

/// Executes a chunked `SELECT <single_col> ... IN (...) ...` query returning scalar values.
pub async fn fetch_chunked_scalar_by_ids<T, S>(
    conn: &mut SqliteConnection,
    ids: &[S],
    prefix: &str,
    suffix: &str,
) -> std::result::Result<Vec<T>, sqlx::Error>
where
    (T,): for<'r> FromRow<'r, SqliteRow> + Send + Unpin,
    T: Send + Unpin,
    S: AsRef<str> + Sync,
{
    fetch_chunked_scalar_with_builder(conn, ids, |chunk| {
        let mut qb = QueryBuilder::<Sqlite>::new(prefix);
        push_bound_id_list(&mut qb, chunk);
        qb.push(suffix);
        qb
    })
    .await
}

/// Executes a caller-constructed chunked query returning `FromRow` rows across all chunks of `ids`.
pub async fn fetch_chunked_with_builder<T, S, F>(
    conn: &mut SqliteConnection,
    ids: &[S],
    mut build_query: F,
) -> std::result::Result<Vec<T>, sqlx::Error>
where
    T: for<'r> FromRow<'r, SqliteRow> + Send + Unpin,
    S: AsRef<str> + Sync,
    F: FnMut(&[S]) -> QueryBuilder<Sqlite> + Send,
{
    let mut out = Vec::new();
    for chunk in ids.chunks(SQLITE_BIND_CHUNK) {
        let mut qb = build_query(chunk);
        // Only cache full fixed-size chunks so variable-length `IN (...)` tail chunks never
        // thrash SQLite's per-connection prepared-statement LRU cache.
        let rows: Vec<T> = qb
            .build_query_as()
            .persistent(chunk.len() == SQLITE_BIND_CHUNK)
            .fetch_all(&mut *conn)
            .await?;
        out.extend(rows);
    }
    Ok(out)
}

/// Executes a caller-constructed chunked query returning single-column scalar values across `ids`.
pub async fn fetch_chunked_scalar_with_builder<T, S, F>(
    conn: &mut SqliteConnection,
    ids: &[S],
    mut build_query: F,
) -> std::result::Result<Vec<T>, sqlx::Error>
where
    (T,): for<'r> FromRow<'r, SqliteRow> + Send + Unpin,
    T: Send + Unpin,
    S: AsRef<str> + Sync,
    F: FnMut(&[S]) -> QueryBuilder<Sqlite> + Send,
{
    let mut out = Vec::new();
    for chunk in ids.chunks(SQLITE_BIND_CHUNK) {
        let mut qb = build_query(chunk);
        let rows: Vec<T> = qb
            .build_query_scalar()
            .persistent(chunk.len() == SQLITE_BIND_CHUNK)
            .fetch_all(&mut *conn)
            .await?;
        out.extend(rows);
    }
    Ok(out)
}

/// Executes a caller-constructed chunked `UPDATE` / `INSERT` / `DELETE` across all chunks of `ids`,
/// returning total rows affected.
pub async fn exec_chunked_by_ids<S, F>(
    conn: &mut SqliteConnection,
    ids: &[S],
    build_query: F,
) -> std::result::Result<u64, sqlx::Error>
where
    S: AsRef<str> + Sync,
    F: FnMut(&[S]) -> QueryBuilder<Sqlite> + Send,
{
    exec_chunked_with_size(conn, ids, SQLITE_BIND_CHUNK, build_query).await
}

/// Executes a caller-constructed chunked `UPDATE` / `INSERT` / `DELETE` with an explicit chunk
/// size (use when each item binds multiple parameters, e.g. multi-column `push_values` inserts,
/// so per-statement binds stay below SQLite's `SQLITE_MAX_VARIABLE_NUMBER` limit).
pub async fn exec_chunked_with_size<S, F>(
    conn: &mut SqliteConnection,
    ids: &[S],
    chunk_size: usize,
    mut build_query: F,
) -> std::result::Result<u64, sqlx::Error>
where
    S: AsRef<str> + Sync,
    F: FnMut(&[S]) -> QueryBuilder<Sqlite> + Send,
{
    let step = chunk_size.max(1);
    let mut total = 0u64;
    for chunk in ids.chunks(step) {
        let mut qb = build_query(chunk);
        let res = qb.build().persistent(chunk.len() == step).execute(&mut *conn).await?;
        total = total.saturating_add(res.rows_affected());
    }
    Ok(total)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use sqlx::SqlitePool;

    use super::*;

    async fn setup_test_pool(count: usize) -> (SqlitePool, Vec<String>) {
        let pool = SqlitePool::connect("sqlite::memory:").await.unwrap();
        sqlx::query("CREATE TABLE t (id TEXT PRIMARY KEY, val INTEGER NOT NULL)")
            .execute(&pool)
            .await
            .unwrap();
        let ids: Vec<String> = (0..count).map(|i| format!("id-{i:04}")).collect();
        let mut conn = pool.acquire().await.unwrap();
        exec_chunked_with_size(&mut conn, &ids, 200, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new("INSERT INTO t (id, val) ");
            qb.push_values(chunk, |mut b, id| {
                b.push_bind(id.clone()).push_bind(0i64);
            });
            qb
        })
        .await
        .unwrap();
        (pool, ids)
    }

    #[tokio::test]
    async fn chunked_helpers_handle_empty_boundary_and_multi_chunk_slices() {
        let total_rows = SQLITE_BIND_CHUNK + 17;
        let (pool, ids) = setup_test_pool(total_rows).await;
        let mut conn = pool.acquire().await.unwrap();

        // Empty slice never executes SQL with `IN ()`.
        let empty: Vec<String> = Vec::new();
        let empty_rows: Vec<(String, i64)> =
            fetch_chunked_by_ids(&mut conn, &empty, "SELECT id, val FROM t WHERE id IN (", ")")
                .await
                .unwrap();
        assert_eq!(empty_rows, Vec::<(String, i64)>::new());
        let empty_scalars: Vec<String> =
            fetch_chunked_scalar_by_ids(&mut conn, &empty, "SELECT id FROM t WHERE id IN (", ")")
                .await
                .unwrap();
        assert_eq!(empty_scalars, Vec::<String>::new());
        let empty_affected = exec_chunked_by_ids(&mut conn, &empty, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new("UPDATE t SET val = 1 WHERE id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await
        .unwrap();
        assert_eq!(empty_affected, 0);

        // Exact chunk boundary (SQLITE_BIND_CHUNK = 450).
        let boundary_slice = &ids[..SQLITE_BIND_CHUNK];
        let boundary_rows: Vec<(String, i64)> = fetch_chunked_by_ids(
            &mut conn,
            boundary_slice,
            "SELECT id, val FROM t WHERE id IN (",
            ")",
        )
        .await
        .unwrap();
        assert_eq!(boundary_rows.len(), SQLITE_BIND_CHUNK);

        // Multi-chunk (> SQLITE_BIND_CHUNK) across scalar fetch and chunked updates.
        let affected = exec_chunked_with_size(&mut conn, &ids, 100, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new("UPDATE t SET val = 42 WHERE id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await
        .unwrap();
        assert_eq!(usize::try_from(affected).unwrap(), total_rows);

        let all_ids: Vec<String> = fetch_chunked_scalar_by_ids(
            &mut conn,
            &ids,
            "SELECT id FROM t WHERE val = 42 AND id IN (",
            ")",
        )
        .await
        .unwrap();
        assert_eq!(all_ids.len(), total_rows);
    }
}
