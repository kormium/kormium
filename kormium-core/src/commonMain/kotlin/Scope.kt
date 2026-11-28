package io.github.kormium

import io.github.kormium.database.Database
import io.github.kormium.resultset.ResultSet
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * The receiver inside a [transaction] / [autocommit] block. It pins one connection
 * and exposes table operations as member-extensions constrained to `Table<G, _>`,
 * so using a table from a different catalog is a compile error. Raw SQL run through
 * [execute] / [executeUpdate] goes to the same pinned connection.
 */
@KormiumDsl
public class ScopeOf<G : Catalog, out B : Backend> internal constructor(
    private val exec: SqlExecutor,
    /** The owning database's configuration (e.g. the default [BatchInsertMode]). */
    internal val config: KormiumConfig = KormiumConfig(),
    /**
     * Tables written during this scope, collected for write notification. The owning
     * [transaction] / [autocommit] fires them at [io.github.kormium.WriteListeners] once the
     * block commits. Over-collection (e.g. a rolled-back savepoint) is safe — it only causes
     * a spurious refresh, never a missed one.
     */
    internal val dirtyTables: MutableSet<String> = mutableSetOf(),
    /** Whether this scope runs inside a transaction (see [savepoint]). */
    private val transactional: Boolean = true,
) {
    private var savepointCounter = 0

    private fun Table<G, *>.markWritten() {
        dirtyTables.add(tableName)
    }

    /**
     * Inserts [entity]. By default returns the entity as given (a plain INSERT — the fast
     * path). Pass `returning = true` to fetch the stored row back via SQL `RETURNING`, e.g. to
     * read database-generated columns; then it returns that row (or null if none).
     */
    public fun <T : Entity> Table<G, T>.insert(entity: T, returning: Boolean = false): T {
        markWritten()
        return insert(entity, exec, returning)
    }

    /**
     * Inserts all [entities] as a batch. By default returns [entities] as given; pass
     * `returning = true` to fetch the stored rows back via SQL `RETURNING`.
     *
     * The batch renders as few multi-row `INSERT`s as possible: one per shape group (see
     * [BatchInsertMode]), split further so no statement exceeds the backend's bound-parameter
     * ceiling ([Dialect.maxBoundParameters]). All of them run inside the caller's scope, so a
     * split batch stays as atomic as the surrounding transaction.
     */
    public fun <T : Entity> Table<G, T>.insertAll(
        entities: List<T>,
        returning: Boolean = false,
        batchInsertMode: BatchInsertMode = config.batchInsertMode,
    ): List<T> {
        markWritten()
        return insertAll(entities, exec, returning, batchInsertMode)
    }

    /**
     * Insert-or-update on a single-column conflict target: inserts [entity]'s present fields,
     * and on conflict with [onConflict] updates with [update]'s present fields. Pass
     * `returning = true` to fetch the resulting row.
     */
    public fun <T : Entity> Table<G, T>.upsert(entity: T, onConflict: Column<*, *, T>, update: T, returning: Boolean = false): T {
        markWritten()
        return upsert(entity, listOf(onConflict), update, exec, returning)
    }

    /** Insert-or-update on a composite (multi-column) conflict target; see the single-column overload. */
    public fun <T : Entity> Table<G, T>.upsert(entity: T, onConflict: List<Column<*, *, T>>, update: T, returning: Boolean = false): T {
        markWritten()
        return upsert(entity, onConflict, update, exec, returning)
    }

    /**
     * Insert-or-update whose `DO UPDATE` half is built from [Expression] assignments instead of a
     * patch entity, so the conflicting row can be updated from **its own stored value**:
     *
     * ```kotlin
     * Counters.upsert(entity = row, onConflict = Counters.key) {
     *     Counters.hits set (Counters.hits + 1)   // atomic; a patch entity can only carry literals
     * }
     * ```
     *
     * The INSERT half still comes from [entity]'s present fields, so `returning = true` works the
     * same way on every backend (including the re-select by primary key MySQL needs).
     */
    public fun <T : Entity> Table<G, T>.upsert(
        entity: T,
        onConflict: Column<*, *, T>,
        returning: Boolean = false,
        update: UpsertBuilder.() -> Unit,
    ): T = upsert(entity, listOf(onConflict), returning, update)

    /** Expression-form upsert on a composite conflict target; see the single-column overload. */
    public fun <T : Entity> Table<G, T>.upsert(
        entity: T,
        onConflict: List<Column<*, *, T>>,
        returning: Boolean = false,
        update: UpsertBuilder.() -> Unit,
    ): T {
        markWritten()
        return upsert(entity, onConflict, UpsertBuilder().apply(update).buildAssignments(), exec, returning)
    }

    /** Insert-or-do-nothing on a single-column conflict target; returns the affected row count (1 inserted, 0 ignored). */
    public fun <T : Entity> Table<G, T>.insertOrIgnore(entity: T, onConflict: Column<*, *, T>): Long {
        markWritten()
        return insertOrIgnore(entity, listOf(onConflict), exec)
    }

    /** Insert-or-do-nothing on a composite conflict target; see the single-column overload. */
    public fun <T : Entity> Table<G, T>.insertOrIgnore(entity: T, onConflict: List<Column<*, *, T>>): Long {
        markWritten()
        return insertOrIgnore(entity, onConflict, exec)
    }

    /** Counts rows matching [query] (all rows by default). */
    public fun <T : Entity> Table<G, T>.count(query: Query = Query()): Long = count(query, exec)

    /** Block form of [count]: `Users.count { where { Users.deletedAt eq null } }`. */
    public fun <T : Entity> Table<G, T>.count(block: QueryBuilderOf<B>.() -> Unit): Long =
        count(QueryBuilderOf<B>().apply(block).build(), exec)

    public fun <T : Entity> Table<G, T>.find(query: Query): List<T> {
        requireLockableHere(query)
        return select(query, exec)
    }

    // A row lock lives until the transaction ends, so in autocommit it is released by the next
    // statement boundary — the query would look locked and protect nothing. Fail instead.
    private fun requireLockableHere(query: Query) {
        check(query.lock == null || transactional) {
            "${query.lock} requires transaction { }: in autocommit the lock is released " +
                "immediately, so it protects nothing"
        }
    }

    /** Block form of [find]: `Users.find { where { ... }; orderBy DESC col; limit = 50 }`. */
    public fun <T : Entity> Table<G, T>.find(block: SelectQueryBuilderOf<B>.() -> Unit): List<T> =
        find(SelectQueryBuilderOf<B>().apply(block).build())
    /** The first row matching [query] (typically a unique predicate), or null. Applies `LIMIT 1`. */
    public fun <T : Entity> Table<G, T>.findOne(query: Query): T? {
        requireLockableHere(query)
        return select(query.copy(limit = 1u), exec).firstOrNull()
    }

    /** Block form of [findOne]: `Users.findOne { where { Users.id eq id } }`. */
    public fun <T : Entity> Table<G, T>.findOne(block: SelectQueryBuilderOf<B>.() -> Unit): T? =
        findOne(SelectQueryBuilderOf<B>().apply(block).build())
    public fun <T : Entity> Table<G, T>.all(): List<T> = selectAll(exec)
    /** Updates rows matching [query] with the present fields of [entity]; returns the affected row count. */
    public fun <T : Entity> Table<G, T>.update(entity: T, query: Query): Long {
        markWritten()
        return updateRows(query, entity, exec)
    }

    /**
     * Block form of [update]: `Users.update(patch) { where { Users.id eq id } }`. Multiple
     * `where { }` blocks AND together; an empty block updates every row. Returns the affected
     * row count (e.g. 0 means no row matched — useful for not-found / optimistic-locking checks).
     */
    public fun <T : Entity> Table<G, T>.update(entity: T, block: QueryBuilderOf<B>.() -> Unit): Long {
        markWritten()
        return updateRows(QueryBuilderOf<B>().apply(block).build(), entity, exec)
    }

    /**
     * Expression form of [update]: assign each column a SQL [Expression], enabling atomic
     * self-referential updates without raw SQL — `Posts.views set (Posts.views + 1)`. Multiple
     * `where { }` blocks AND together; an empty `where` updates every row. Returns the affected
     * row count. See [UpdateBuilder].
     */
    public fun <T : Entity> Table<G, T>.update(block: UpdateBuilder.() -> Unit): Long {
        markWritten()
        val builder = UpdateBuilder().apply(block)
        return updateRows(builder.buildWhere(), builder.buildAssignments(), exec)
    }

    /** Deletes rows matching [query]; returns the affected row count. */
    public fun <T : Entity> Table<G, T>.deleteWhere(query: Query): Long {
        markWritten()
        return deleteRows(query, exec)
    }

    /**
     * Block form of [deleteWhere]: `Users.deleteWhere { where { Users.deletedAt neq null } }`.
     * An empty block deletes every row. Returns the affected row count.
     */
    public fun <T : Entity> Table<G, T>.deleteWhere(block: QueryBuilderOf<B>.() -> Unit): Long {
        markWritten()
        return deleteRows(QueryBuilderOf<B>().apply(block).build(), exec)
    }

    @DelicateKormiumApi
    public fun <T : Entity> Table<G, T>.execSql(sql: String) {
        markWritten()
        runRaw(sql, exec)
    }

    /** Runs the query, selecting the given fields (or all columns if none are given). */
    public fun Join<G>.select(vararg fields: Selectable<*>): List<ResultRow> =
        runSelect(exec, this, if (fields.isEmpty()) allColumns() else fields.toList())

    /** Runs the query, mapping each [ResultRow] with [map] (a projection into your own type). */
    public fun <R> Join<G>.select(vararg fields: Selectable<*>, map: (ResultRow) -> R): List<R> =
        select(*fields).map(map)

    /** Runs a two-table join, selecting the given fields (or all columns if none are given). */
    public fun <A : Entity, B : Entity> JoinPair<G, A, B>.select(vararg fields: Selectable<*>): List<ResultRow> =
        asJoin().select(*fields)

    /** Runs a two-table join, mapping each [ResultRow] with [map]. */
    public fun <A : Entity, B : Entity, R> JoinPair<G, A, B>.select(vararg fields: Selectable<*>, map: (ResultRow) -> R): List<R> =
        asJoin().select(*fields, map = map)

    /** Runs a two-table join, reconstructing both sides as a `Pair` of entities. */
    public fun <A : Entity, B : Entity> JoinPair<G, A, B>.find(): List<Pair<A, B>> =
        hydrateInnerPairs(left, right, runSelect(exec, asJoin(), pairSelectFields(left, right)))

    /** Runs a two-table LEFT join, selecting the given fields (or all columns if none are given). */
    public fun <A : Entity, B : Entity> LeftJoinPair<G, A, B>.select(vararg fields: Selectable<*>): List<ResultRow> =
        asJoin().select(*fields)

    /** Runs a two-table LEFT join, mapping each [ResultRow] with [map]. */
    public fun <A : Entity, B : Entity, R> LeftJoinPair<G, A, B>.select(vararg fields: Selectable<*>, map: (ResultRow) -> R): List<R> =
        asJoin().select(*fields, map = map)

    /**
     * Runs a two-table LEFT join, reconstructing both sides as entity pairs. The right side
     * is `null` for left rows with no match (detected by a NULL right-side primary key).
     */
    public fun <A : Entity, B : Entity> LeftJoinPair<G, A, B>.find(): List<Pair<A, B?>> =
        hydrateLeftPairs(left, right, runSelect(exec, asJoin(), pairSelectFields(left, right)))

    /**
     * Runs a raw query on the pinned connection, mapping each row with [handler]. Kormium can't
     * see which tables raw SQL touches, so [invalidates] must list any it writes to notify write
     * listeners (e.g. `kormium-observe`) on commit — pass `emptyList()` for a pure read. [params]
     * must be given explicitly too, even when empty, so the parameterized path is never more
     * effort than concatenating values into [sql].
     */
    @DelicateKormiumApi
    public fun <R> execute(
        sql: String,
        params: Map<String, Any?>,
        invalidates: List<Table<G, *>>,
        handler: (ResultSet) -> R,
    ): List<R> {
        invalidates.forEach { it.markWritten() }
        return exec.execute(sql, exec.typeMapper.rawParams(params), handler)
    }

    /** Runs a raw statement (DDL/DML) on the pinned connection, returning the affected row count. See [execute]. */
    @DelicateKormiumApi
    public fun executeUpdate(
        sql: String,
        params: Map<String, Any?>,
        invalidates: List<Table<G, *>>,
    ): Long {
        invalidates.forEach { it.markWritten() }
        return exec.executeUpdate(sql, exec.typeMapper.rawParams(params))
    }

    /**
     * Runs [block] inside a SAVEPOINT on the same connection: if it throws, only its
     * work is rolled back (ROLLBACK TO SAVEPOINT) and the exception propagates; the
     * enclosing transaction may continue if the caller catches it.
     *
     * Requires a [transaction] scope — calling it inside [autocommit] throws
     * [IllegalStateException] (a savepoint without a surrounding transaction is a server
     * error on PostgreSQL and backend-dependent elsewhere).
     */
    @OptIn(ExperimentalContracts::class)
    public fun <R> savepoint(block: ScopeOf<G, B>.() -> R): R {
        contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
        check(transactional) { "savepoint { } requires a transaction; use transaction { }, not autocommit { }" }
        val name = "kormium_sp_${savepointCounter++}"
        exec.executeUpdate("SAVEPOINT $name")
        return try {
            block().also { exec.executeUpdate("RELEASE SAVEPOINT $name") }
        } catch (e: Throwable) {
            exec.executeUpdate("ROLLBACK TO SAVEPOINT $name")
            throw e
        }
    }
}

/**
 * Runs [block] in a transaction on a pinned connection: COMMIT when it returns,
 * ROLLBACK if it throws. Table operations inside are constrained to this database's
 * catalog [G]. Calling another database's `transaction` inside opens an independent
 * transaction (separate connection); use [Scope.savepoint] for a nested unit.
 *
 * [isolation] sets the transaction's isolation level (`null` leaves the connection default;
 * SQLite ignores it — see [TransactionIsolation]). [readOnly] opens a read-only transaction
 * where the backend supports it.
 */
@OptIn(ExperimentalContracts::class)
public fun <G : Catalog, R> Database<G>.transaction(
    isolation: TransactionIsolation? = null,
    readOnly: Boolean = false,
    block: Scope<G>.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    // The dirty-table set outlives the block so we can fire it after the commit returns.
    val dirty = mutableSetOf<String>()
    val result = usePinned(transactional = true, isolation = isolation, readOnly = readOnly) { ScopeOf<G, AnyBackend>(it.observed(config), config, dirty, transactional = true).block() }
    writeListeners.fire(dirty)
    writeListeners.publishCommit(dirty)
    return result
}

/**
 * Runs [block] on a pinned connection in autocommit (no surrounding transaction) —
 * the cheap path for reads / single statements.
 */
@OptIn(ExperimentalContracts::class)
public fun <G : Catalog, R> Database<G>.autocommit(block: Scope<G>.() -> R): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    val dirty = mutableSetOf<String>()
    val result = usePinned(transactional = false) { ScopeOf<G, AnyBackend>(it.observed(config), config, dirty, transactional = false).block() }
    writeListeners.fire(dirty)
    writeListeners.publishCommit(dirty)
    return result
}

/**
 * The portable scope — [ScopeOf] with the baseline [AnyBackend] tag, and what [transaction] /
 * [autocommit] hand their block. Existing `Scope<G>` references keep working unchanged.
 */
public typealias Scope<G> = ScopeOf<G, AnyBackend>

/**
 * [transaction], but for a scope carrying a backend's own capability tag [B] — the seam a dialect
 * module's `transaction` member is built on, so backend-specific DSL becomes reachable without any
 * of the surrounding machinery (connection pinning, dirty-table collection, write notification)
 * being duplicated per backend. [B] is phantom, so it is inferred from the expected block type.
 */
@KormiumDialectApi
@OptIn(ExperimentalContracts::class)
public fun <G : Catalog, B : Backend, R> Database<G>.runTransaction(
    isolation: TransactionIsolation? = null,
    readOnly: Boolean = false,
    block: ScopeOf<G, B>.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    val dirty = mutableSetOf<String>()
    val result = usePinned(transactional = true, isolation = isolation, readOnly = readOnly) { ScopeOf<G, B>(it.observed(config), config, dirty, transactional = true).block() }
    writeListeners.fire(dirty)
    writeListeners.publishCommit(dirty)
    return result
}

/** [autocommit] for a backend-tagged scope; see [runTransaction]. */
@KormiumDialectApi
@OptIn(ExperimentalContracts::class)
public fun <G : Catalog, B : Backend, R> Database<G>.runAutocommit(block: ScopeOf<G, B>.() -> R): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    val dirty = mutableSetOf<String>()
    val result = usePinned(transactional = false) { ScopeOf<G, B>(it.observed(config), config, dirty, transactional = false).block() }
    writeListeners.fire(dirty)
    writeListeners.publishCommit(dirty)
    return result
}
