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

import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;

import javax.transaction.RollbackException;
import javax.transaction.Status;
import javax.transaction.Synchronization;
import javax.transaction.SystemException;
import javax.transaction.Transaction;
import javax.transaction.TransactionSynchronizationRegistry;
import javax.transaction.xa.XAResource;

import org.apache.commons.dbcp2.Utils;

/**
 * TransactionContext represents the association between a single XAConnectionFactory and a Transaction. This context
 * contains a single shared connection which should be used by all ManagedConnections for the XAConnectionFactory, the
 * ability to listen for the transaction completion event, and a method to check the status of the transaction.
 *
 * @since 2.0
 */
public class TransactionContext {
    private final TransactionRegistry transactionRegistry;
    private final WeakReference<Transaction> transactionRef;
    private final TransactionSynchronizationRegistry transactionSynchronizationRegistry;
    /** Writers of each property, most recent first, with at most one entry per participating handle. */
    private final Map<String, Deque<ManagedConnection<?>>> clientInfoOwners = new HashMap<>();

    /** Original shared session properties that were not supplied by a participating handle. */
    private Properties initialClientInfo;

    /** A failed restoration must be completed before another handle uses this session. */
    private volatile boolean clientInfoRestorePending;

    private volatile Connection sharedConnection;
    private volatile boolean transactionComplete;

    /**
     * Provided for backward compatibility
     *
     * @param transactionRegistry The TransactionRegistry used to obtain the XAResource for the
     * shared connection
     * @param transaction The transaction
     */
    public TransactionContext(final TransactionRegistry transactionRegistry, final Transaction transaction) {
        this (transactionRegistry, transaction, null);
    }

    /**
     * Creates a TransactionContext for the specified Transaction and TransactionRegistry. The TransactionRegistry is
     * used to obtain the XAResource for the shared connection when it is enlisted in the transaction.
     *
     * @param transactionRegistry
     *            the TransactionRegistry used to obtain the XAResource for the shared connection
     * @param transaction
     *            the transaction
     * @param transactionSynchronizationRegistry
     *              The optional TSR to register synchronizations with
     * @since 2.6.0
     */
    public TransactionContext(final TransactionRegistry transactionRegistry, final Transaction transaction,
                              final TransactionSynchronizationRegistry transactionSynchronizationRegistry) {
        Objects.requireNonNull(transactionRegistry, "transactionRegistry");
        Objects.requireNonNull(transaction, "transaction");
        this.transactionRegistry = transactionRegistry;
        this.transactionRef = new WeakReference<>(transaction);
        this.transactionComplete = false;
        this.transactionSynchronizationRegistry = transactionSynchronizationRegistry;
    }

    /**
     * Adds a listener for transaction completion events.
     *
     * @param listener
     *            the listener to add
     * @throws SQLException Thrown if a problem occurs adding the listener to the transaction.
     */
    public void addTransactionContextListener(final TransactionContextListener listener) throws SQLException {
        try {
            if (!isActive()) {
                final Transaction transaction = this.transactionRef.get();
                listener.afterCompletion(this, transaction != null && transaction.getStatus() == Status.STATUS_COMMITTED);
                return;
            }
            final Synchronization s = new SynchronizationAdapter() {
                @Override
                public void afterCompletion(final int status) {
                    listener.afterCompletion(TransactionContext.this, status == Status.STATUS_COMMITTED);
                }
            };
            if (transactionSynchronizationRegistry != null) {
                transactionSynchronizationRegistry.registerInterposedSynchronization(s);
            } else {
                getTransaction().registerSynchronization(s);
            }
        } catch (final Exception e) {
            throw new SQLException("Unable to register transaction context listener", e);
        }
    }

    /**
     * Copies the original session settings before the first private or shared write.
     *
     * @param connection the physical session to read.
     * @return the session settings, or empty properties if client info discovery is unsupported.
     * @throws SQLException if reading the session fails.
     */
    static Properties readClientInfo(final Connection connection) throws SQLException {
        final Properties original = new Properties();
        try {
            final Properties current = connection.getClientInfo();
            if (current != null) {
                current.stringPropertyNames().forEach(name -> original.setProperty(name, current.getProperty(name)));
            }
        } catch (final SQLException e) {
            if (!Utils.isFeatureNotSupported(e)) {
                throw e;
            }
        } catch (final AbstractMethodError ignored) {
            // The driver cannot enumerate client properties.
        }
        return original;
    }

    /** Saves the unmodified session settings once for all participants. */
    synchronized void captureClientInfo() throws SQLException {
        if (initialClientInfo == null) {
            initialClientInfo = readClientInfo(sharedConnection);
        }
    }

    /** Drops the closing handle's changes and exposes the most recent surviving values. */
    synchronized void clearClientInfo(final ManagedConnection<?> owner) throws SQLException {
        try {
            retainClientInfo(writer -> writer != owner);
        } finally {
            // Even a failed close retires this handle. A retry must never replay its values.
            clientInfoOwners.values().forEach(writers -> writers.remove(owner));
            clientInfoOwners.values().removeIf(Deque::isEmpty);
        }
    }

    /** Requires the last confirmed properties to be restored before another handle uses the session. */
    synchronized void requireClientInfoRestore() {
        if (initialClientInfo != null) {
            clientInfoRestorePending = true;
        }
    }

    /** Tests whether a failed cleanup or unconfirmed write still needs to be resolved. */
    boolean isClientInfoRestorePending() {
        return clientInfoRestorePending;
    }

    /** Completes interrupted cleanup before another operation can observe a departed handle's properties. */
    synchronized void retryClientInfoRestore() throws SQLException {
        if (clientInfoRestorePending) {
            applyClientInfo(writer -> true);
        }
    }

    /**
     * Registers the original session settings and any changes the owner made before enlistment.
     *
     * @param owner the handle supplying the shared connection.
     * @param original the settings before the first write, or null if no write occurred.
     * @param names the properties set on the private handle.
     * @param replaced whether a bulk operation also cleared omitted properties.
     */
    synchronized void registerClientInfo(final ManagedConnection<?> owner, final Properties original, final Set<String> names, final boolean replaced) {
        initialClientInfo = original;
        if (replaced) {
            replaceClientInfo(owner, names);
        } else {
            names.forEach(name -> recordClientInfo(owner, name));
        }
    }

    /** Gets the property names that a bulk replacement can clear, including factory defaults. */
    synchronized Set<String> getClientInfoNames() {
        final Set<String> names = new HashSet<>(clientInfoOwners.keySet());
        if (initialClientInfo != null) {
            names.addAll(initialClientInfo.stringPropertyNames());
        }
        return names;
    }

    /**
     * Gets the value last written to a shared property.
     *
     * @param name the property name.
     * @return the recorded value, including the original session value when no handle has set it.
     */
    synchronized String getRecordedClientInfo(final String name) {
        final Deque<ManagedConnection<?>> writers = clientInfoOwners.get(name);
        if (writers != null) {
            return writers.getFirst().getLocalClientInfo(name);
        }
        return initialClientInfo == null ? null : initialClientInfo.getProperty(name);
    }

    /**
     * Applies a joining handle's client properties without replacing the other participants' properties.
     *
     * @param owner the joining handle.
     * @param values the properties to apply.
     * @throws SQLException if the driver rejects the change.
     */
    synchronized void mergeClientInfo(final ManagedConnection<?> owner, final Map<String, String> values) throws SQLException {
        retryClientInfoRestore();
        if (clientInfoOwners.keySet().containsAll(values.keySet())) {
            return;
        }
        captureClientInfo();
        try {
            for (final Map.Entry<String, String> entry : values.entrySet()) {
                if (!clientInfoOwners.containsKey(entry.getKey())) {
                    sharedConnection.setClientInfo(entry.getKey(), entry.getValue());
                }
            }
        } catch (final SQLException e) {
            // The driver may already have applied some entries. Restore the last known values before detaching.
            try {
                applyClientInfo(writer -> true);
            } catch (final SQLException cleanup) {
                if (cleanup != e) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
        for (final String name : values.keySet()) {
            if (!clientInfoOwners.containsKey(name)) {
                recordClientInfo(owner, name);
            }
        }
    }

    /**
     * Restores the owner's private properties after other handles detach from the session.
     *
     * @param owner the handle keeping the session.
     * @return the original session settings for future enlistments, or null if no handle wrote client properties.
     * @throws SQLException if the driver cannot restore the properties.
     */
    synchronized Properties restoreClientInfo(final ManagedConnection<?> owner) throws SQLException {
        retainClientInfo(writer -> writer == owner);
        clientInfoOwners.clear();
        final Properties original = initialClientInfo;
        initialClientInfo = null;
        return original;
    }

    /**
     * Restores each property from the most recent remaining writer, falling back to the original session value.
     *
     * @param retain selects the handles still using the session.
     * @throws SQLException if the session cannot be restored.
     */
    private void retainClientInfo(final Predicate<ManagedConnection<?>> retain) throws SQLException {
        if (!clientInfoRestorePending && clientInfoOwners.values().stream().allMatch(writers -> retain.test(writers.getFirst()))) {
            return;
        }
        captureClientInfo();
        applyClientInfo(retain);
    }

    /** Rebuilds the session from its original settings and the retained writers, including after a failed merge. */
    private void applyClientInfo(final Predicate<ManagedConnection<?>> retain) throws SQLException {
        final Properties properties = new Properties();
        properties.putAll(initialClientInfo);
        clientInfoOwners.forEach((name, writers) -> {
            final ManagedConnection<?> writer = writers.stream().filter(retain).findFirst().orElse(null);
            if (writer != null) {
                final String value = writer.getLocalClientInfo(name);
                if (value == null) {
                    properties.remove(name);
                } else {
                    properties.setProperty(name, value);
                }
            }
        });
        // Bulk replacement also works with drivers that reject a null single-property value.
        clientInfoRestorePending = true;
        sharedConnection.setClientInfo(properties);
        clientInfoRestorePending = false;
    }

    /** Registers a single-property update on the shared session. */
    synchronized void recordClientInfo(final ManagedConnection<?> owner, final String name) {
        final Deque<ManagedConnection<?>> writers = clientInfoOwners.computeIfAbsent(name, key -> new ArrayDeque<>());
        writers.remove(owner);
        writers.addFirst(owner);
    }

    /** A successful bulk update replaces all previous client properties. */
    synchronized void replaceClientInfo(final ManagedConnection<?> owner, final Iterable<String> names) {
        // A bulk replacement also writes the absence of every property it omits.
        final Set<String> affected = getClientInfoNames();
        names.forEach(affected::add);
        affected.forEach(name -> recordClientInfo(owner, name));
    }

    /**
     * Sets the transaction complete flag to true.
     *
     * @since 2.4.0
     */
    public void completeTransaction() {
        this.transactionComplete = true;
    }

    /**
     * Gets the connection shared by all ManagedConnections in the transaction. Specifically, connection using the same
     * XAConnectionFactory from which the TransactionRegistry was obtained.
     *
     * @return The shared connection for this transaction
     */
    public Connection getSharedConnection() {
        return sharedConnection;
    }

    private Transaction getTransaction() throws SQLException {
        final Transaction transaction = this.transactionRef.get();
        if (transaction == null) {
            throw new SQLException("Unable to enlist connection because the transaction has been garbage collected");
        }
        return transaction;
    }

    /**
     * Tests whether the transaction is active or marked for rollback only.
     *
     * @return true if the transaction is active or marked for rollback only; false otherwise
     * @throws SQLException Thrown if a problem occurs obtaining the transaction status.
     */
    public boolean isActive() throws SQLException {
        try {
            final Transaction transaction = this.transactionRef.get();
            if (transaction == null) {
                return false;
            }
            final int status = transaction.getStatus();
            return status == Status.STATUS_ACTIVE || status == Status.STATUS_MARKED_ROLLBACK;
        } catch (final SystemException e) {
            throw new SQLException("Unable to get transaction status", e);
        }
    }

    /**
     * Tests whether the transaction is complete.
     *
     * @return The transaction complete flag.
     * @since 2.4.0
     */
    public boolean isTransactionComplete() {
        return this.transactionComplete;
    }

    /**
     * Sets the shared connection for this transaction. The shared connection is enlisted in the transaction.
     *
     * @param sharedConnection
     *            the shared connection
     * @throws SQLException Thrown if a shared connection is already set, if XAResource for the connection could not be found in the transaction registry, or if
     *     there was a problem enlisting the connection in the transaction.
     */
    public void setSharedConnection(final Connection sharedConnection) throws SQLException {
        if (this.sharedConnection != null) {
            throw new IllegalStateException("A shared connection is already set");
        }

        // This is the first use of the connection in this transaction, so we must
        // enlist it in the transaction
        final Transaction transaction = getTransaction();
        try {
            final XAResource xaResource = transactionRegistry.getXAResource(sharedConnection);
            if (!transaction.enlistResource(xaResource)) {
                throw new SQLException("Unable to enlist connection in transaction: enlistResource returns 'false'.");
            }
        } catch (final IllegalStateException | RollbackException e) {
            // A timed-out or rollback-only transaction may refuse enlistment.
            throw new SQLException("Unable to enlist connection in the transaction", e);
        } catch (final SystemException e) {
            throw new SQLException("Unable to enlist connection the transaction", e);
        }

        this.sharedConnection = sharedConnection;
    }
}
