package vn.edu.sales.infrastructure.persistence;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Consistency-aware Read/Write Routing DataSource (F04 & H07):
 * - Default policy is STRONG consistency (routes to PRIMARY).
 * - Nested STRONG scope or active write transaction ALWAYS wins over outer EVENTUAL scope.
 * - Routes to REPLICA ONLY when ALL three conditions hold:
 *   1. Explicit EVENTUAL consistency scope is active on the current thread.
 *   2. No active write transaction is running (never switches DataSource mid-write-tx).
 *   3. ReplicaHealthMonitor confirms the replica is eligible (reachable, schema-ready, IO/SQL running, read-only, lag within limit).
 */
public class ReadWriteRoutingDataSource extends AbstractRoutingDataSource {

    public enum Role {
        PRIMARY,
        REPLICA
    }

    public enum Consistency {
        STRONG,
        EVENTUAL
    }

    private static final ThreadLocal<Consistency> CONSISTENCY_SCOPE =
            ThreadLocal.withInitial(() -> Consistency.STRONG);

    private final BooleanSupplier replicaHealthy;

    public ReadWriteRoutingDataSource(BooleanSupplier replicaHealthy) {
        this.replicaHealthy = Objects.requireNonNull(replicaHealthy);
    }

    public static Consistency currentConsistency() {
        return CONSISTENCY_SCOPE.get();
    }

    public static <T> T withStrongConsistency(Supplier<T> supplier) {
        Consistency previous = CONSISTENCY_SCOPE.get();
        CONSISTENCY_SCOPE.set(Consistency.STRONG);
        try {
            return supplier.get();
        } finally {
            restoreScope(previous);
        }
    }

    public static <T> T withEventualConsistency(Supplier<T> supplier) {
        // Never downgrade consistency inside an already-active write transaction.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            return supplier.get();
        }
        Consistency previous = CONSISTENCY_SCOPE.get();
        CONSISTENCY_SCOPE.set(Consistency.EVENTUAL);
        try {
            return supplier.get();
        } finally {
            restoreScope(previous);
        }
    }

    private static void restoreScope(Consistency previous) {
        if (previous == null || previous == Consistency.STRONG) {
            CONSISTENCY_SCOPE.remove();
        } else {
            CONSISTENCY_SCOPE.set(previous);
        }
    }

    @Override
    protected Object determineCurrentLookupKey() {
        boolean activeWriteTx = TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        if (activeWriteTx) {
            return Role.PRIMARY;
        }
        if (CONSISTENCY_SCOPE.get() == Consistency.EVENTUAL
                && replicaHealthy.getAsBoolean()) {
            return Role.REPLICA;
        }
        return Role.PRIMARY;
    }
}
