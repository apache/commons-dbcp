/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.commons.dbcp2.managed;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import javax.transaction.RollbackException;

import org.apache.commons.dbcp2.DelegatingConnection;
import org.apache.commons.pool2.ObjectPool;

/**
 * ManagedConnection is responsible for managing a database connection in a transactional environment (typically called
 * "Container Managed"). A managed connection operates like any other connection when no global transaction (a.k.a. XA
 * transaction or JTA Transaction) is in progress. When a global transaction is active a single physical connection to
 * the database is used by all ManagedConnections accessed in the scope of the transaction. Connection sharing means
 * that all data access during a transaction has a consistent view of the database. When the global transaction is
 * committed or rolled back the enlisted connections are committed or rolled back. Typically, upon transaction
 * completion, a connection returns to the auto commit setting in effect before being enlisted in the transaction, but
 * some vendors do not properly implement this.
 *
 * <p>
 * When enlisted in a transaction the setAutoCommit(), commit(), rollback(), and setReadOnly() methods throw a
 * SQLException. This is necessary to assure that the transaction completes as a single unit.
 * </p>
 *
 * @param <C>
 *            the Connection type
 *
 * @since 2.0
 */
public class ManagedConnection<C extends Connection> extends DelegatingConnection<C> {

    /**
     * Delegates to {@link ManagedConnection#transactionComplete()} for transaction completion events.
     *
     * @since 2.0
     */
    protected class CompletionListener implements TransactionContextListener {

        /**
         * Constructs a new instance.
         */
        public CompletionListener() {
            // empty
        }

        @Override
        public void afterCompletion(final TransactionContext completedContext, final boolean committed) {
            if (completedContext == transactionContext) {
                transactionComplete();
            }
        }
    }

    private final ObjectPool<C> pool;
    private final TransactionRegistry transactionRegistry;
    private final boolean accessToUnderlyingConnectionAllowed;
    private TransactionContext transactionContext;
    private boolean isSharedConnection;
    private final Lock lock;

    /**
     * Constructs a new instance responsible for managing a database connection in a transactional environment.
     *
     * @param pool
     *            The connection pool.
     * @param transactionRegistry
     *            The transaction registry.
     * @param accessToUnderlyingConnectionAllowed
     *            Whether or not to allow access to the underlying Connection.
     * @throws SQLException Thrown when there is a problem managing transactions.
     */
    public ManagedConnection(final ObjectPool<C> pool, final TransactionRegistry transactionRegistry,
            final boolean accessToUnderlyingConnectionAllowed) throws SQLException {
        super(null);
        this.pool = pool;
        this.transactionRegistry = transactionRegistry;
        this.accessToUnderlyingConnectionAllowed = accessToUnderlyingConnectionAllowed;
        this.lock = new ReentrantLock();
        updateTransactionStatus(true);
    }

    @Override
    protected void checkOpen() throws SQLException {
        super.checkOpen();
        updateTransactionStatus(false);
    }

    /**
     * Checks if the connection is enlisted in a transaction and throws a SQLException if it is.
     *
     * @param operation The operation being performed.
     * @throws SQLException Thrown when the connection is enlisted in a transaction.
     */
    private void checkTransactionContext(final String operation) throws SQLException {
        // Check the thread association before enlisting. A timed-out transaction can still be associated with the thread.
        super.checkOpen();
        if (transactionRegistry.getActiveTransactionContext() != null) {
            throw new SQLException("Cannot " + operation + " while enlisted in a transaction");
        }
    }

    @Override
    public void close() throws SQLException {
        if (!isClosedInternal()) {
            // Don't actually close the connection if in a transaction. The
            // connection will be closed by the transactionComplete method.
            //
            // DBCP-484 we need to make sure setClosedInternal(true) being
            // invoked if transactionContext is not null as this value will
            // be modified by the transactionComplete method which could run
            // in the different thread with the transaction calling back.
            lock.lock();
            try {
                if (transactionContext == null || transactionContext.isTransactionComplete()) {
                    if (isSharedConnection) {
                        setDelegate(null);
                        isSharedConnection = false;
                    }
                    try {
                        super.close();
                    } finally {
                        // A completion callback must not close this delegate after it has been borrowed again.
                        setDelegate(null);
                    }
                }
            } finally {
                try {
                    setClosedInternal(true);
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    @Override
    public void commit() throws SQLException {
        checkTransactionContext("commit");
        super.commit();
    }

    @Override
    public C getDelegate() {
        return isAccessToUnderlyingConnectionAllowed() ? super.getDelegateInternal() : null;
    }

    //
    // The following methods can't be used while enlisted in a transaction
    //

    @Override
    public Connection getInnermostDelegate() {
        return isAccessToUnderlyingConnectionAllowed() ? super.getInnermostDelegate() : null;
    }

    /**
     * Gets the transaction context.
     *
     * @return The transaction context.
     * @since 2.6.0
     */
    public TransactionContext getTransactionContext() {
        return transactionContext;
    }

    /**
     * Gets the transaction registry.
     *
     * @return The transaction registry.
     * @since 2.6.0
     */
    public TransactionRegistry getTransactionRegistry() {
        return transactionRegistry;
    }

    /**
     * Invalidates a connection, ignoring cleanup failures.
     *
     * @param connection the connection to invalidate.
     */
    private void invalidateConnectionQuietly(final C connection) {
        try {
            pool.invalidateObject(connection);
        } catch (final Exception ignored) {
            // Ignore invalidation failures.
        }
    }

    /**
     * Tests whether access to underlying JDBC objects is allowed.
     *
     * <p>
     * When disabled, delegate getters return {@code null} and JDBC unwrapping cannot expose delegates of this connection or its statements,
     * result sets, and database metadata. Unwrapping an interface implemented by the wrapper itself remains allowed.
     * </p>
     *
     * @return true if access to underlying JDBC objects is allowed.
     */
    @Override
    public boolean isAccessToUnderlyingConnectionAllowed() {
        return accessToUnderlyingConnectionAllowed;
    }

    @Override
    public void rollback() throws SQLException {
        checkTransactionContext("rollback");
        super.rollback();
    }

    @Override
    public void setAutoCommit(final boolean autoCommit) throws SQLException {
        checkTransactionContext("set auto-commit");
        super.setAutoCommit(autoCommit);
    }

    @Override
    public void setReadOnly(final boolean readOnly) throws SQLException {
        checkTransactionContext("set read-only");
        super.setReadOnly(readOnly);
    }

    /**
     * Completes the transaction.
     */
    protected void transactionComplete() {
        lock.lock();
        try {
            transactionContext.completeTransaction();
            // If we were using a shared connection, clear the reference now that
            // the transaction has completed
            if (isSharedConnection) {
                setDelegate(null);
                isSharedConnection = false;
            }
            // autoCommit may have been changed directly on the underlying connection
            clearCachedState();
            // Keep delegate cleanup under the same lock as close(), so only one path can return it to the pool.
            final Connection delegate = getDelegateInternal();
            if (isClosedInternal() && delegate != null) {
                try {
                    setDelegate(null);
                    if (!delegate.isClosed()) {
                        delegate.close();
                    }
                } catch (final SQLException ignored) {
                    // Not a whole lot we can do here as connection is closed
                    // and this is a transaction callback so there is no
                    // way to report the error.
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Updates the connection's association with the calling thread's transaction.
     *
     * @param opening whether the handle is being acquired, before any JDBC operation.
     * @throws SQLException if the connection cannot participate in the current transaction.
     */
    private void updateTransactionStatus(final boolean opening) throws SQLException {
        if (transactionContext != null) {
            final boolean complete = transactionContext.isTransactionComplete();
            if (!complete && transactionContext.isActive()) {
                if (transactionContext != transactionRegistry.getActiveTransactionContext()) {
                    throw new SQLException("Connection cannot be used while enlisted in another transaction");
                }
                return;
            }
            // The owner can mark the context complete before this handle's listener detaches the shared delegate.
            // Reject the pending operation before it can use the owner's connection or borrow a replacement.
            if (isSharedConnection) {
                transactionComplete();
                throw new SQLException("Cannot use a shared connection after transaction completion");
            }
            if (!complete) {
                // Another completion listener used the owner before its own callback ran.
                transactionComplete();
            }
        }
        // the existing transaction context ended (or we didn't have one), get the active transaction context
        final TransactionContext current = transactionRegistry.getActiveTransactionContext();
        // A timeout can leave the completed transaction on this thread. Rejoining it would turn its owner into a borrower.
        if (current != null && current == transactionContext && current.isTransactionComplete()) {
            throw new SQLException("Cannot rejoin a completed transaction");
        }
        transactionContext = current;
        C connection = getDelegateInternal();
        // The shared connection comes from the same pool, so it is of type C.
        @SuppressWarnings("unchecked")
        final C sharedConnection = transactionContext == null ? null : (C) transactionContext.getSharedConnection();
        if (sharedConnection != null) {
            // Return any previous private connection before adopting the transaction's shared connection.
            setDelegate(null);
            if (connection != null && sharedConnection != connection) {
                try {
                    pool.returnObject(connection);
                } catch (final Exception e) {
                    invalidateConnectionQuietly(connection);
                }
            }
        } else if (connection == null) {
            try {
                // borrow a new connection from the pool
                connection = pool.borrowObject();
                setDelegate(connection);
            } catch (final Exception e) {
                transactionContext = null;
                throw new SQLException("Unable to acquire a new connection from the pool", e);
            }
        }
        if (transactionContext != null) {
            try {
                transactionContext.addTransactionContextListener(new CompletionListener());
                if (sharedConnection != null) {
                    setDelegate(sharedConnection);
                    isSharedConnection = true;
                } else {
                    transactionContext.setSharedConnection(connection);
                }
            } catch (final SQLException e) {
                transactionContext = null;
                if (sharedConnection == null && e.getCause() instanceof RollbackException) {
                    // DBCP-564: A rollback-only transaction can refuse the listener or the resource. Keep the private
                    // connection so that close() can return it without a callback, but never execute without enlistment.
                    if (opening) {
                        return;
                    }
                    throw e;
                }
                setDelegate(null);
                isSharedConnection = false;
                if (sharedConnection == null) {
                    // A shared connection is owned by another managed connection.
                    invalidateConnectionQuietly(connection);
                }
                throw e;
            }
        }
        // autoCommit may have been changed directly on the underlying
        // connection
        clearCachedState();
    }
}
