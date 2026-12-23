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
package org.apache.commons.dbcp2.cpdsadapter;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.sql.ConnectionEvent;
import javax.sql.ConnectionEventListener;
import javax.sql.PooledConnection;
import javax.sql.StatementEvent;
import javax.sql.StatementEventListener;

import org.apache.commons.dbcp2.DelegatingConnection;
import org.apache.commons.dbcp2.DelegatingPreparedStatement;
import org.apache.commons.dbcp2.PStmtKey;
import org.apache.commons.dbcp2.PoolableCallableStatement;
import org.apache.commons.dbcp2.PoolablePreparedStatement;
import org.apache.commons.dbcp2.PoolingConnection.StatementType;
import org.apache.commons.dbcp2.SQLExceptionList;
import org.apache.commons.dbcp2.Utils;
import org.apache.commons.pool2.KeyedObjectPool;
import org.apache.commons.pool2.KeyedPooledObjectFactory;
import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.impl.DefaultPooledObject;

/**
 * Implements {@link PooledConnection} that is returned by {@link DriverAdapterCPDS}.
 *
 * @since 2.0
 */
final class PooledConnectionImpl
        implements PooledConnection, KeyedPooledObjectFactory<PStmtKey, DelegatingPreparedStatement> {

    private static final String CLOSED = "Attempted to use PooledConnection after closed() was called.";

    /**
     * The JDBC database connection that represents the physical db connection.
     */
    private Connection connection;

    /**
     * A DelegatingConnection used to create a PoolablePreparedStatementStub.
     */
    private final DelegatingConnection<?> delegatingConnection;

    /**
     * The JDBC database logical connection.
     */
    private volatile ConnectionImpl logicalConnection;

    /**
     * ConnectionEventListeners.
     */
    private final List<ConnectionEventListener> eventListeners;

    /**
     * StatementEventListeners.
     */
    private final List<StatementEventListener> statementEventListeners = Collections.synchronizedList(new ArrayList<>());

    /**
     * Flag set to true, once {@link #close()} is called.
     */
    private volatile boolean closed;

    /** A lost or incompletely reset connection must never be borrowed again. */
    private volatile boolean invalid;

    /** My pool of {@link PreparedStatement}s. */
    private KeyedObjectPool<PStmtKey, DelegatingPreparedStatement> stmtPool;

    /** A driver without catalog or schema lookup cannot safely identify reusable statements. */
    private volatile boolean contextUnsupported;

    /**
     * Controls access to the underlying connection.
     */
    private boolean accessToUnderlyingConnectionAllowed;

    /**
     * Wraps a real connection.
     *
     * @param connection
     *            the connection to be wrapped.
     */
    PooledConnectionImpl(final Connection connection) {
        this.connection = connection;
        if (connection instanceof DelegatingConnection) {
            this.delegatingConnection = (DelegatingConnection<?>) connection;
        } else {
            this.delegatingConnection = new DelegatingConnection<>(connection);
        }
        eventListeners = Collections.synchronizedList(new ArrayList<>());
        closed = false;
    }

    /**
     * My {@link KeyedPooledObjectFactory} method for activating {@link PreparedStatement}s.
     *
     * @param pooledObject Activates the underlying object.
     */
    @Override
    public void activateObject(final PStmtKey key, final PooledObject<DelegatingPreparedStatement> pooledObject)
            throws SQLException {
        pooledObject.getObject().activate();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void addConnectionEventListener(final ConnectionEventListener listener) {
        if (!eventListeners.contains(listener)) {
            eventListeners.add(listener);
        }
    }

    @Override
    public void addStatementEventListener(final StatementEventListener listener) {
        if (!statementEventListeners.contains(listener)) {
            statementEventListeners.add(listener);
        }
    }

    /**
     * Throws an SQLException, if isClosed is true
     */
    private void assertOpen() throws SQLException {
        if (closed || connection == null) {
            throw new SQLException(CLOSED);
        }
    }

    /** Preserves the driver's SQL state and error code for the logical connection's error handler. */
    private PreparedStatement borrowStatement(final PStmtKey key) throws SQLException {
        try {
            if (contextUnsupported) {
                return (PreparedStatement) key.createStatement(connection);
            }
            return stmtPool.borrowObject(key);
        } catch (final SQLException | RuntimeException e) {
            throw e;
        } catch (final Exception e) {
            throw new SQLException("Cannot borrow a statement from the pool", e);
        }
    }

    /**
     * Closes the physical connection and marks this {@link PooledConnection} so that it may not be used to
     * generate any more logical {@link Connection}s.
     *
     * @throws SQLException Thrown when an error occurs or the connection is already closed.
     */
    @Override
    public void close() throws SQLException {
        assertOpen();
        // Close the logical children before the statement pool and driver, even if an error listener initiates shutdown.
        closed = true;
        final List<Exception> failures = new ArrayList<>();
        Utils.close(logicalConnection, failures::add);
        Utils.close(stmtPool, failures::add);
        stmtPool = null;
        Utils.close(connection, failures::add);
        connection = null;
        if (failures.size() == 1 && failures.get(0) instanceof SQLException) {
            throw (SQLException) failures.get(0);
        }
        if (!failures.isEmpty()) {
            throw new SQLExceptionList(failures);
        }
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @return A {@link PStmtKey} for the given arguments.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull());
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param autoGeneratedKeys
     *            A flag indicating whether auto-generated keys should be returned; one of
     *            {@link Statement#RETURN_GENERATED_KEYS} or {@link Statement#NO_GENERATED_KEYS}.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql, final int autoGeneratedKeys) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), autoGeneratedKeys);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param resultSetType
     *            A result set type; one of {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}.
     * @param resultSetConcurrency
     *            A concurrency type; one of {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql, final int resultSetType, final int resultSetConcurrency) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), resultSetType, resultSetConcurrency);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param resultSetType
     *            a result set type; one of {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}.
     * @param resultSetConcurrency
     *            A concurrency type; one of {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}
     * @param resultSetHoldability
     *            One of the following {@link ResultSet} constants: {@link ResultSet#HOLD_CURSORS_OVER_COMMIT}
     *            or {@link ResultSet#CLOSE_CURSORS_AT_COMMIT}.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql, final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability)
            throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), resultSetType, resultSetConcurrency, resultSetHoldability);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param resultSetType
     *            a result set type; one of {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}
     * @param resultSetConcurrency
     *            A concurrency type; one of {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}.
     * @param resultSetHoldability
     *            One of the following {@link ResultSet} constants: {@link ResultSet#HOLD_CURSORS_OVER_COMMIT}
     *            or {@link ResultSet#CLOSE_CURSORS_AT_COMMIT}.
     * @param statementType
     *            The SQL statement type, prepared or callable.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     * @since 2.4.0
     */
    protected PStmtKey createKey(final String sql, final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability,
            final StatementType statementType) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), resultSetType, resultSetConcurrency, resultSetHoldability, statementType);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param resultSetType
     *            A result set type; one of {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}.
     * @param resultSetConcurrency
     *            A concurrency type; one of {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}.
     * @param statementType
     *            The SQL statement type, prepared or callable.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     * @since 2.4.0
     */
    protected PStmtKey createKey(final String sql, final int resultSetType, final int resultSetConcurrency, final StatementType statementType)
            throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), resultSetType, resultSetConcurrency, statementType);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param columnIndexes
     *            An array of column indexes indicating the columns that should be returned from the inserted row or
     *            rows.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql, final int[] columnIndexes) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), columnIndexes);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param statementType
     *            The SQL statement type, prepared or callable.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql, final StatementType statementType) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), statementType);
    }

    /**
     * Creates a {@link PStmtKey} for the given arguments.
     *
     * @param sql
     *            The SQL statement.
     * @param columnNames
     *            An array of column names indicating the columns that should be returned from the inserted row or rows.
     * @return A key to uniquely identify a prepared statement.
     * @throws SQLException if the session context cannot be read.
     */
    protected PStmtKey createKey(final String sql, final String[] columnNames) throws SQLException {
        return new PStmtKey(sql, getCatalogOrNull(), getSchemaOrNull(), columnNames);
    }

    /**
     * My {@link KeyedPooledObjectFactory} method for destroying {@link PreparedStatement}s.
     *
     * @param key
     *            ignored
     * @param pooledObject
     *            the wrapped {@link PreparedStatement} to be destroyed.
     */
    @Override
    public void destroyObject(final PStmtKey key, final PooledObject<DelegatingPreparedStatement> pooledObject) throws SQLException {
        if (pooledObject != null) {
            @SuppressWarnings("resource")
            final DelegatingPreparedStatement object = pooledObject.getObject();
            if (object != null) {
                @SuppressWarnings("resource")
                final Statement innermostDelegate = object.getInnermostDelegateInternal();
                if (innermostDelegate != null) {
                    innermostDelegate.close();
                }
            }
        }
    }

    /**
     * Closes the physical connection and checks that the logical connection was closed as well.
     */
    @Override
    protected void finalize() throws Throwable {
        // Closing the Connection ensures that if anyone tries to use it,
        // an error will occur.
        Utils.close(connection, null);
        if (logicalConnection != null && !logicalConnection.isClosed()) {
            throw new SQLException("PooledConnection was gc'ed, without its last Connection being closed.");
        }
    }

    /** Gets the catalog for a pooled statement, bypassing the cache if the driver lacks this feature. */
    private String getCatalogOrNull() throws SQLException {
        try {
            return connection.getCatalog();
        } catch (final SQLException e) {
            if (!Utils.isFeatureNotSupported(e)) {
                throw e;
            }
        } catch (final AbstractMethodError ignored) {
            // Driver lacks catalog lookup.
        }
        contextUnsupported = true;
        return null;
    }

    /**
     * Gets a fresh logical connection, revoking any previous handle without a connectionClosed event (JDBC 4.2 section 11.4).
     *
     * @return The database connection.
     * @throws SQLException if the session is unavailable or the previous handle cannot be released.
     */
    @Override
    public Connection getConnection() throws SQLException {
        assertOpen();
        final ConnectionImpl previous = logicalConnection;
        if (previous != null && !previous.isReleased()) {
            // Never hold the pooled connection monitor while waiting for a handle or dispatching its statement events.
            previous.closeForReplacement();
        }
        return newConnection(previous);
    }

    /** Checks that no competing checkout or close took place while the old handle released its resources. */
    private synchronized Connection newConnection(final ConnectionImpl previous) throws SQLException {
        assertOpen();
        if (invalid) {
            throw new SQLException("Pooled connection is no longer usable.");
        }
        if (previous != logicalConnection) {
            throw new SQLException("Another caller has already acquired this pooled connection.");
        }
        try {
            logicalConnection = new ConnectionImpl(this, connection, isAccessToUnderlyingConnectionAllowed());
            return logicalConnection;
        } catch (final SQLException e) {
            notifyConnectionError(e);
            throw e;
        }
    }

    private Connection getRawConnection() throws SQLException {
        assertOpen();
        return connection;
    }

    /** Gets the schema for a pooled statement, bypassing the cache if the driver lacks this feature. */
    private String getSchemaOrNull() throws SQLException {
        try {
            return connection.getSchema();
        } catch (final SQLException e) {
            if (!Utils.isFeatureNotSupported(e)) {
                throw e;
            }
        } catch (final AbstractMethodError ignored) {
            // JDBC 4.0 driver.
        }
        contextUnsupported = true;
        return null;
    }

    /**
     * Tests whether access to the underlying connection is allowed.
     *
     * @return true if access to the underlying is allowed, false otherwise.
     */
    public synchronized boolean isAccessToUnderlyingConnectionAllowed() {
        return this.accessToUnderlyingConnectionAllowed;
    }

    /**
     * My {@link KeyedPooledObjectFactory} method for creating {@link PreparedStatement}s.
     *
     * @param key
     *            The key for the {@link PreparedStatement} to be created.
     */
    @SuppressWarnings("resource")
    @Override
    public PooledObject<DelegatingPreparedStatement> makeObject(final PStmtKey key) throws SQLException {
        if (key == null) {
            throw new IllegalArgumentException("Prepared statement key is null or invalid.");
        }
        if (key.getStmtType() == StatementType.PREPARED_STATEMENT) {
            final PreparedStatement statement = (PreparedStatement) key.createStatement(connection);
            @SuppressWarnings({"rawtypes", "unchecked" }) // Unable to find way to avoid this
            final PoolablePreparedStatement pps = new PoolablePreparedStatement(statement, key, stmtPool,
                    delegatingConnection);
            return new DefaultPooledObject<>(pps);
        }
        final CallableStatement statement = (CallableStatement) key.createStatement(connection);
        @SuppressWarnings("unchecked")
        final PoolableCallableStatement pcs = new PoolableCallableStatement(statement, key, stmtPool,
                (DelegatingConnection<Connection>) delegatingConnection);
        return new DefaultPooledObject<>(pcs);
    }

    /**
     * Sends a connectionClosed event.
     */
    void notifyListeners() {
        if (isReusable()) {
            final ConnectionEvent event = new ConnectionEvent(this);
            new ArrayList<>(eventListeners).forEach(listener -> listener.connectionClosed(event));
        }
    }

    /** Tests whether logical close should reset the session for another checkout. */
    boolean isReusable() {
        return !closed && !invalid;
    }

    /** Invalidates the physical connection before notifying listeners, which may close it immediately. */
    void notifyConnectionError(final SQLException failure) {
        synchronized (this) {
            if (invalid || closed) {
                return;
            }
            invalid = true;
        }
        final ConnectionEvent event = new ConnectionEvent(this, failure);
        for (final ConnectionEventListener listener : new ArrayList<>(eventListeners)) {
            try {
                listener.connectionErrorOccurred(event);
            } catch (final RuntimeException e) {
                // A listener must not hide the driver's failure or prevent notification of other listeners.
                failure.addSuppressed(e);
            }
        }
    }

    /** Sends an event for the application handle, never the reusable physical statement. */
    void notifyStatementListeners(final PreparedStatement statement, final SQLException failure) {
        if (!statementEventListeners.isEmpty()) {
            final StatementEvent event = new StatementEvent(this, statement, failure);
            for (final StatementEventListener listener : new ArrayList<>(statementEventListeners)) {
                try {
                    if (failure == null) {
                        listener.statementClosed(event);
                    } else {
                        listener.statementErrorOccurred(event);
                    }
                } catch (final RuntimeException e) {
                    // Isolate each listener so its failure cannot prevent other listeners from receiving the event.
                    if (failure != null) {
                        failure.addSuppressed(e);
                    }
                }
            }
        }
    }

    /**
     * My {@link KeyedPooledObjectFactory} method for passivating {@link PreparedStatement}s. Currently, invokes
     * {@link PreparedStatement#clearParameters}.
     *
     * @param key
     *            ignored
     * @param pooledObject
     *            a wrapped {@link PreparedStatement}
     */
    @Override
    public void passivateObject(final PStmtKey key, final PooledObject<DelegatingPreparedStatement> pooledObject)
            throws SQLException {
        @SuppressWarnings("resource")
        final DelegatingPreparedStatement dps = pooledObject.getObject();
        dps.passivate();
    }

    /**
     * Creates or obtains a {@link CallableStatement} from my pool.
     *
     * @param sql
     *            an SQL statement that may contain one or more '?' parameter placeholders. Typically, this statement is
     *            specified using JDBC call escape syntax.
     * @return A default {@link CallableStatement} object containing the pre-compiled SQL statement.
     * @throws SQLException Thrown if a database access error occurs or this method is called on a closed connection.
     * @since 2.4.0
     */
    @SuppressWarnings("resource") // getRawConnection() does not allocate
    CallableStatement prepareCall(final String sql) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareCall(sql);
        }
        return (CallableStatement) borrowStatement(createKey(sql, StatementType.CALLABLE_STATEMENT));
    }

    /**
     * Creates or obtains a {@link CallableStatement} from my pool.
     *
     * @param sql
     *            a {@link String} object that is the SQL statement to be sent to the database; may contain one or
     *            more '?' parameters.
     * @param resultSetType
     *            a result set type; one of {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}.
     * @param resultSetConcurrency
     *            a concurrency type; one of {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}.
     * @return A {@link CallableStatement} object containing the pre-compiled SQL statement that will produce
     *         {@link ResultSet} objects with the given type and concurrency.
     * @throws SQLException Thrown if a database access error occurs, this method is called on a closed connection or the given parameters are not
     *     {@link ResultSet} constants indicating type and concurrency.
     * @since 2.4.0
     */
    @SuppressWarnings("resource") // getRawConnection() does not allocate
    CallableStatement prepareCall(final String sql, final int resultSetType, final int resultSetConcurrency)
            throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareCall(sql, resultSetType, resultSetConcurrency);
        }
        return (CallableStatement) borrowStatement(createKey(sql, resultSetType, resultSetConcurrency, StatementType.CALLABLE_STATEMENT));
    }

    /**
     * Creates or obtains a {@link CallableStatement} from my pool.
     *
     * @param sql
     *            a {@link String} object that is the SQL statement to be sent to the database; may contain one or
     *            more '?' parameters.
     * @param resultSetType
     *            one of the following {@link ResultSet} constants: {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}.
     * @param resultSetConcurrency
     *            one of the following {@link ResultSet} constants: {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}.
     * @param resultSetHoldability
     *            one of the following {@link ResultSet} constants: {@link ResultSet#HOLD_CURSORS_OVER_COMMIT}
     *            or {@link ResultSet#CLOSE_CURSORS_AT_COMMIT}.
     * @return A new {@link CallableStatement} object, containing the pre-compiled SQL statement, that will
     *         generate {@link ResultSet} objects with the given type, concurrency, and holdability.
     * @throws SQLException Thrown if a database access error occurs, this method is called on a closed connection or the given parameters are not
     *     {@link ResultSet} constants indicating type, concurrency, and holdability.
     * @since 2.4.0
     */
    @SuppressWarnings("resource") // getRawConnection() does not allocate
    CallableStatement prepareCall(final String sql, final int resultSetType, final int resultSetConcurrency,
            final int resultSetHoldability) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareCall(sql, resultSetType, resultSetConcurrency, resultSetHoldability);
        }
        return (CallableStatement) borrowStatement(createKey(sql, resultSetType, resultSetConcurrency, resultSetHoldability, StatementType.CALLABLE_STATEMENT));
    }

    /**
     * Creates or obtains a {@link PreparedStatement} from my pool.
     *
     * @param sql The SQL statement.
     * @return A {@link PoolablePreparedStatement}
     * @throws SQLException Thrown if a database access error occurs, this method is called on a closed connection, or the borrow failed.
     */
    @SuppressWarnings("resource") // getRawConnection() does not allocate
    PreparedStatement prepareStatement(final String sql) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareStatement(sql);
        }
        return borrowStatement(createKey(sql));
    }

    /**
     * Creates or obtains a {@link PreparedStatement} from my pool.
     *
     * @param sql
     *            an SQL statement that may contain one or more '?' IN parameter placeholders.
     * @param autoGeneratedKeys
     *            a flag indicating whether auto-generated keys should be returned; one of
     *            {@link Statement#RETURN_GENERATED_KEYS} or {@link Statement#NO_GENERATED_KEYS}.
     * @return A {@link PoolablePreparedStatement}
     * @throws SQLException Thrown if a database access error occurs, this method is called on a closed connection, or the borrow failed.
     * @see Connection#prepareStatement(String, int)
     */
    @SuppressWarnings("resource") // getRawConnection() does not allocate
    PreparedStatement prepareStatement(final String sql, final int autoGeneratedKeys) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareStatement(sql, autoGeneratedKeys);
        }
        return borrowStatement(createKey(sql, autoGeneratedKeys));
    }

    /**
     * Creates or obtains a {@link PreparedStatement} from my pool.
     *
     * @param sql
     *            a {@link String} object that is the SQL statement to be sent to the database; may contain one or
     *            more '?' IN parameters.
     * @param resultSetType
     *            a result set type; one of {@link ResultSet#TYPE_FORWARD_ONLY},
     *            {@link ResultSet#TYPE_SCROLL_INSENSITIVE}, or {@link ResultSet#TYPE_SCROLL_SENSITIVE}.
     * @param resultSetConcurrency
     *            a concurrency type; one of {@link ResultSet#CONCUR_READ_ONLY} or
     *            {@link ResultSet#CONCUR_UPDATABLE}.
     *
     * @return A {@link PoolablePreparedStatement}.
     * @throws SQLException Thrown if a database access error occurs, this method is called on a closed connection, or the borrow failed.
     * @see Connection#prepareStatement(String, int, int)
     */
    @SuppressWarnings("resource") // getRawConnection() does not allocate
    PreparedStatement prepareStatement(final String sql, final int resultSetType, final int resultSetConcurrency)
            throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareStatement(sql, resultSetType, resultSetConcurrency);
        }
        return borrowStatement(createKey(sql, resultSetType, resultSetConcurrency));
    }

    @SuppressWarnings("resource") // getRawConnection() does not allocate
    PreparedStatement prepareStatement(final String sql, final int resultSetType, final int resultSetConcurrency,
            final int resultSetHoldability) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability);
        }
        return borrowStatement(createKey(sql, resultSetType, resultSetConcurrency, resultSetHoldability));
    }

    @SuppressWarnings("resource") // getRawConnection() does not allocate
    PreparedStatement prepareStatement(final String sql, final int[] columnIndexes) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareStatement(sql, columnIndexes);
        }
        return borrowStatement(createKey(sql, columnIndexes));
    }

    @SuppressWarnings("resource") // getRawConnection() does not allocate
    PreparedStatement prepareStatement(final String sql, final String[] columnNames) throws SQLException {
        if (stmtPool == null) {
            return getRawConnection().prepareStatement(sql, columnNames);
        }
        return borrowStatement(createKey(sql, columnNames));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void removeConnectionEventListener(final ConnectionEventListener listener) {
        eventListeners.remove(listener);
    }

    @Override
    public void removeStatementEventListener(final StatementEventListener listener) {
        statementEventListeners.remove(listener);
    }

    /**
     * Sets the value of the accessToUnderlyingConnectionAllowed property. It controls if the PoolGuard allows access to
     * the underlying connection. (Default: false.)
     *
     * <p>
     * Since 2.15.0, this also controls delegate getters and JDBC unwrapping on connections, statements, result sets, and database metadata.
     * When disabled, delegate getters return {@code null}, {@code isWrapperFor} returns {@code false}, and {@code unwrap} throws
     * {@link SQLException} for types requiring access to the delegate. Interfaces implemented by the wrapper itself remain accessible.
     * Enable this property before creating connections if the application needs driver-specific extensions. This is a safeguard against
     * accidental misuse, not a security boundary against code running in the same JVM.
     * </p>
     *
     * @param allow
     *            Access to the underlying connection is granted when true.
     */
    public synchronized void setAccessToUnderlyingConnectionAllowed(final boolean allow) {
        this.accessToUnderlyingConnectionAllowed = allow;
    }

    public void setStatementPool(final KeyedObjectPool<PStmtKey, DelegatingPreparedStatement> statementPool) {
        stmtPool = statementPool;
    }

    /**
     * @since 2.6.0
     */
    @Override
    public synchronized String toString() {
        final StringBuilder builder = new StringBuilder(super.toString());
        builder.append("[connection=");
        builder.append(connection);
        builder.append(", delegatingConnection=");
        builder.append(delegatingConnection);
        builder.append(", logicalConnection=");
        builder.append(logicalConnection);
        builder.append(", eventListeners=");
        builder.append(eventListeners);
        builder.append(", statementEventListeners=");
        builder.append(statementEventListeners);
        builder.append(", closed=");
        builder.append(closed);
        builder.append(", stmtPool=");
        builder.append(stmtPool);
        builder.append(", accessToUnderlyingConnectionAllowed=");
        builder.append(accessToUnderlyingConnectionAllowed);
        builder.append("]");
        return builder.toString();
    }

    /**
     * My {@link KeyedPooledObjectFactory} method for validating {@link PreparedStatement}s.
     *
     * @param key
     *            Ignored.
     * @param pooledObject
     *            Ignored.
     * @return {@code true}
     */
    @Override
    public boolean validateObject(final PStmtKey key, final PooledObject<DelegatingPreparedStatement> pooledObject) {
        return true;
    }
}
