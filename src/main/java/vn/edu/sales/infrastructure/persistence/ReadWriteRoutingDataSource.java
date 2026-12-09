package vn.edu.sales.infrastructure.persistence;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Routes read-only transactions (@Transactional(readOnly = true)) to REPLICA
 * and all write / locking / non-transactional operations (including Flyway, FOR UPDATE,
 * CustomerCommandLock, and IdempotencyStore) to PRIMARY.
 */
public class ReadWriteRoutingDataSource extends AbstractRoutingDataSource {

    public enum Role {
        PRIMARY,
        REPLICA
    }

    @Override
    protected Object determineCurrentLookupKey() {
        boolean readOnlyTx = TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        return readOnlyTx ? Role.REPLICA : Role.PRIMARY;
    }
}
