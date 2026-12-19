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
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import javax.transaction.RollbackException;

import org.apache.commons.dbcp2.DelegatingConnection;
import org.apache.commons.dbcp2.Jdbc41Bridge;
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
 * When enlisted in a transaction the setAutoCommit(), commit(), rollback(), setSavepoint(), and setReadOnly() methods throw a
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

    /** Client properties written by this logical handle, independent of its current physical session. */
    private final Map<String, String> localClientInfo = new HashMap<>();

    /** A successful bulk setter explicitly clears all properties omitted by the caller. */
    private volatile boolean clientInfoReplaced;

    /** The physical session's settings before this private handle changed them. */
    private Properties originalClientInfo;

    /** A private write failed and the driver could not report whether it was applied. */
    private volatile boolean privateClientInfoUnconfirmed;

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
    protected void captureClientInfo() throws SQLException {
        if (transactionContext != null) {
            transactionContext.captureClientInfo();
        } else if (originalClientInfo == null) {
            originalClientInfo = TransactionContext.readClientInfo(getDelegateInternal());
        }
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
                } else {
                    // The transaction retains the physical connection, but this handle owns its statements and results.
                    try {
                        passivate();
                    } finally {
                        transactionContext.clearClientInfo(this);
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

    @Override
    public String getSchema() throws SQLException {
        checkOpen();
        // Other handles in this transaction can change the schema. Only the shared delegate can cache it.
        try {
            return Jdbc41Bridge.getSchema(getDelegateInternal());
        } catch (final SQLException e) {
            handleException(e);
            return null;
        }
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
    public void rollback(final Savepoint savepoint) throws SQLException {
        checkTransactionContext("rollback to a savepoint");
        super.rollback(savepoint);
    }

    @Override
    public void setAutoCommit(final boolean autoCommit) throws SQLException {
        checkTransactionContext("set auto-commit");
        super.setAutoCommit(autoCommit);
    }

    @Override
    public void setClientInfo(final Properties properties) throws SQLClientInfoException {
        try {
            super.setClientInfo(properties);
        } catch (final SQLClientInfoException e) {
            if (properties != null && canCheckClientInfo(e)) {
                recordPartialClientInfo(properties, e);
            }
            throw e;
        }
        localClientInfo.clear();
        if (properties != null) {
            properties.stringPropertyNames().forEach(name -> localClientInfo.put(name, properties.getProperty(name)));
        }
        clientInfoReplaced = true;
        privateClientInfoUnconfirmed = false;
        if (transactionContext != null) {
            transactionContext.replaceClientInfo(this, localClientInfo.keySet());
        }
    }

    @Override
    public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
        try {
            super.setClientInfo(name, value);
        } catch (final SQLClientInfoException e) {
            if ((e.getFailedProperties() == null || e.getFailedProperties().isEmpty()) && canCheckClientInfo(e)) {
                recordVerifiedChange(name, value, e);
            }
            throw e;
        }
        recordClientInfo(name, value);
    }

    /**
     * Records a change after checkOpen has selected the handle's current session.
     *
     * @param name the property name.
     * @param value the new value or null to remove it.
     */
    private void recordClientInfo(final String name, final String value) {
        if (value == null && clientInfoReplaced) {
            localClientInfo.remove(name);
        } else {
            localClientInfo.put(name, value);
        }
        if (transactionContext != null) {
            transactionContext.recordClientInfo(this, name);
        }
    }

    /**
     * Accounts for partial success without taking ownership of a sibling's unchanged properties.
     *
     * @param properties the requested changes.
     * @param failure the original driver exception.
     */
    private void recordPartialClientInfo(final Properties properties, final SQLClientInfoException failure) {
        final boolean reported = failure.getFailedProperties() != null && !failure.getFailedProperties().isEmpty();
        final Set<String> requested = properties.stringPropertyNames();
        for (final String name : requested) {
            final String value = properties.getProperty(name);
            if (reported && !failure.getFailedProperties().containsKey(name)) {
                recordClientInfo(name, value);
            } else {
                // A driver can clear the old value before rejecting its replacement.
                recordVerifiedChange(name, value, failure);
            }
        }
        // A bulk setter can clear omitted properties before rejecting a requested value.
        final Set<String> omitted;
        if (transactionContext == null) {
            omitted = new HashSet<>(localClientInfo.keySet());
            if (originalClientInfo != null) {
                omitted.addAll(originalClientInfo.stringPropertyNames());
            }
        } else {
            omitted = transactionContext.getClientInfoNames();
        }
        omitted.removeAll(requested);
        omitted.forEach(name -> recordVerifiedChange(name, null, failure));
    }

    /**
     * Checks that a failed setter can inspect the session. Enlistment and cleanup can fail before the setter reaches the driver.
     *
     * @param failure the original driver exception.
     * @return whether this handle can check for partial success.
     */
    private boolean canCheckClientInfo(final SQLClientInfoException failure) {
        if (isClosedInternal() || getDelegateInternal() == null || isDisconnectionException(failure)) {
            return false;
        }
        if (transactionContext == null) {
            return originalClientInfo != null;
        }
        try {
            return !transactionContext.isTransactionComplete() && !transactionContext.isClientInfoRestorePending()
                    && transactionContext == transactionRegistry.getActiveTransactionContext();
        } catch (final SQLException e) {
            if (e != failure) {
                failure.addSuppressed(e);
            }
            return false;
        }
    }

    /**
     * Records an unreported change only if the driver confirms it.
     *
     * @param name the property to check.
     * @param value the requested value, or null for a removal.
     * @param failure the original exception to preserve if verification also fails.
     */
    private void recordVerifiedChange(final String name, final String value, final SQLClientInfoException failure) {
        final String previous;
        if (transactionContext != null) {
            previous = transactionContext.getRecordedClientInfo(name);
        } else if (clientInfoReplaced || localClientInfo.containsKey(name)) {
            previous = localClientInfo.get(name);
        } else {
            previous = originalClientInfo.getProperty(name);
        }
        final boolean rejected = failure.getFailedProperties() != null && failure.getFailedProperties().containsKey(name);
        if (previous == null && (rejected || value == null)) {
            return;
        }
        try {
            final String actual = readClientInfoAfterFailure(name, failure);
            if (Objects.equals(previous, actual)) {
                return;
            }
            if (!rejected && Objects.equals(value, actual)) {
                recordClientInfo(name, value);
                return;
            }
        } catch (final SQLException | AbstractMethodError e) {
            if (e != failure) {
                failure.addSuppressed(e);
            }
        }
        // Restore the last confirmed state when verification failed or a rejected property changed.
        if (transactionContext == null) {
            privateClientInfoUnconfirmed = true;
        } else {
            transactionContext.requireClientInfoRestore();
        }
    }

    /**
     * Falls back to the full property list if the driver cannot read an individual property.
     *
     * @param name the property to check.
     * @param failure the setter exception that must remain visible to the caller.
     * @return the current value, or null if the property is absent.
     * @throws SQLException if the driver cannot confirm the state.
     */
    private String readClientInfoAfterFailure(final String name, final SQLClientInfoException failure) throws SQLException {
        try {
            return getDelegateInternal().getClientInfo(name);
        } catch (final SQLException | AbstractMethodError e) {
            if (e instanceof SQLException && isDisconnectionException((SQLException) e)) {
                throw e;
            }
            if (e != failure) {
                failure.addSuppressed(e);
            }
        }
        final Properties current = getDelegateInternal().getClientInfo();
        if (current == null) {
            throw new SQLException("Driver did not report client information");
        }
        return current.getProperty(name);
    }

    /**
     * Gets a client property without enlisting the handle or reading the shared driver session.
     *
     * @param name the property name.
     * @return the last value written by this handle, or null.
     */
    String getLocalClientInfo(final String name) {
        return localClientInfo.get(name);
    }

    @Override
    public void setReadOnly(final boolean readOnly) throws SQLException {
        checkTransactionContext("set read-only");
        super.setReadOnly(readOnly);
    }

    @Override
    public Savepoint setSavepoint() throws SQLException {
        checkTransactionContext("set a savepoint");
        return super.setSavepoint();
    }

    @Override
    public Savepoint setSavepoint(final String name) throws SQLException {
        checkTransactionContext("set a savepoint");
        return super.setSavepoint(name);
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
     * Replays a handle's client settings when it borrows a private session again.
     *
     * @param connection the newly borrowed connection.
     * @throws SQLClientInfoException if the driver rejects the settings.
     */
    private void restoreLocalClientInfo(final C connection) throws SQLClientInfoException {
        if (clientInfoReplaced) {
            final Properties properties = new Properties();
            properties.putAll(localClientInfo);
            connection.setClientInfo(properties);
        } else {
            for (final Map.Entry<String, String> entry : localClientInfo.entrySet()) {
                connection.setClientInfo(entry.getKey(), entry.getValue());
            }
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
                if (transactionContext.isClientInfoRestorePending()) {
                    transactionContext.retryClientInfoRestore();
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
        C connection = getDelegateInternal();
        if (transactionContext != null && connection != null && connection == transactionContext.getSharedConnection()) {
            // A handle keeping the session must shed any properties written by detached siblings.
            originalClientInfo = transactionContext.restoreClientInfo(this);
        }
        transactionContext = current;
        // The shared connection comes from the same pool, so it is of type C.
        @SuppressWarnings("unchecked")
        final C sharedConnection = transactionContext == null ? null : (C) transactionContext.getSharedConnection();
        if (sharedConnection != null) {
            // Return any previous private connection before adopting the transaction's shared connection.
            originalClientInfo = null;
            privateClientInfoUnconfirmed = false;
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
                if (clientInfoReplaced || !localClientInfo.isEmpty()) {
                    originalClientInfo = TransactionContext.readClientInfo(connection);
                    restoreLocalClientInfo(connection);
                }
                setDelegate(connection);
            } catch (final Exception e) {
                transactionContext = null;
                if (connection != null) {
                    invalidateConnectionQuietly(connection);
                }
                throw new SQLException("Unable to acquire a new connection from the pool", e);
            }
        }
        if (transactionContext != null) {
            try {
                transactionContext.addTransactionContextListener(new CompletionListener());
                if (sharedConnection != null) {
                    transactionContext.mergeClientInfo(this, localClientInfo);
                    setDelegate(sharedConnection);
                    isSharedConnection = true;
                } else {
                    transactionContext.setSharedConnection(connection);
                    transactionContext.registerClientInfo(this, originalClientInfo, localClientInfo.keySet(), clientInfoReplaced);
                    if (privateClientInfoUnconfirmed) {
                        transactionContext.requireClientInfoRestore();
                        privateClientInfoUnconfirmed = false;
                    }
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
