package de.peachbiscuit174.peachlib.data.structured;

import de.peachbiscuit174.peachlib.api.data.structured.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;

/**
 * Synchronous, backend-neutral storage SPI for {@link StructuredTable} implementations.
 * Calls are expected to run on the adapter's worker thread; public asynchronous execution
 * belongs in {@link AbstractStructuredTable}. Implementations must return immutable row
 * snapshots, include generated keys in inserted rows, and execute {@link #transaction}
 * atomically. No backend-specific types should cross this boundary.
 *
 * @since 1.0.0
 */
public interface StructuredStorageAdapter extends AutoCloseable {
    /** Ensures that the table exists and reconciles its declared schema without destructive changes. */
    void ensureTable(@NotNull TableSchematic schematic);

    /** Inserts values and returns the persisted row, including any generated primary key. */
    @NotNull Row insert(@NotNull TableSchematic schematic, @NotNull RowValues values);

    /** Inserts or replaces the row identified by the supplied primary key. */
    void set(@NotNull TableSchematic schematic, @NotNull RowValues values);

    /** Finds a row by primary key, or returns {@code null} when absent. */
    @Nullable Row get(@NotNull TableSchematic schematic, @NotNull Object primaryKey);

    /** Returns an immutable snapshot of matching rows with ordering and pagination applied. */
    @NotNull List<Row> query(@NotNull TableSchematic schematic, @NotNull Filter filter,
                             @NotNull QueryOptions options);

    /** Updates all rows matching the filter and returns the affected row count. */
    int update(@NotNull TableSchematic schematic, @NotNull Filter filter, @NotNull RowValues values);

    /** Deletes all rows matching the filter and returns the affected row count. */
    int delete(@NotNull TableSchematic schematic, @NotNull Filter filter);

    /** Counts rows matching the filter. */
    long count(@NotNull TableSchematic schematic, @NotNull Filter filter);

    /** Tests whether any row matches the filter. */
    boolean exists(@NotNull TableSchematic schematic, @NotNull Filter filter);

    /** Deletes the row with the supplied primary key and reports whether it existed. */
    boolean delete(@NotNull TableSchematic schematic, @NotNull Object primaryKey);

    /** Executes a synchronous batch in input order and returns inserted rows. */
    @NotNull List<Row> insertAll(@NotNull TableSchematic schematic,
                                 @NotNull Collection<RowValues> values);

    /** Executes a synchronous batch of upserts. */
    void setAll(@NotNull TableSchematic schematic, @NotNull Collection<RowValues> values);

    /** Deletes the supplied primary keys as a batch and returns the affected row count. */
    int deleteAll(@NotNull TableSchematic schematic, @NotNull Collection<?> primaryKeys);

    /** Executes the callback atomically using the active storage transaction. */
    @NotNull TransactionResult transaction(@NotNull TableSchematic schematic,
                                           @NotNull java.util.function.Consumer<TransactionContext> work);

    /** Closes this adapter and releases backend resources. */
    @Override
    void close();
}
