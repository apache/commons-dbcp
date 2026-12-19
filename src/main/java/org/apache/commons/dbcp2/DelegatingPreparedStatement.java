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
package org.apache.commons.dbcp2;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLType;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Objects;

import org.apache.commons.pool2.KeyedObjectPool;

/**
 * A base delegating implementation of {@link PreparedStatement}.
 *
 * <p>
 * All of the methods from the {@link PreparedStatement} interface simply check to see that the
 * {@link PreparedStatement} is active, and call the corresponding method on the "delegate" provided in my constructor.
 * </p>
 *
 * <p>
 * Extends AbandonedTrace to implement Statement tracking and logging of code which created the Statement. Tracking the
 * Statement ensures that the Connection which created it can close any open Statements on Connection close.
 * </p>
 *
 * @since 2.0
 */
public class DelegatingPreparedStatement extends DelegatingStatement implements PreparedStatement {

    /** Returns a reusable statement or destroys one that can no longer be reset safely. */
    static <K, S extends DelegatingPreparedStatement> void returnToPool(final KeyedObjectPool<K, S> pool, final K key, final S statement)
            throws SQLException {
        if (statement.isClosedInternal()) {
            return;
        }
        try {
            if (statement.mustDiscard(key) || statement.isInvalid()) {
                try {
                    statement.closeTracedResources();
                } finally {
                    pool.invalidateObject(key, statement);
                }
            } else {
                pool.returnObject(key, statement);
                // Commons Pool destroys a failed return and can swallow the passivation exception.
                final DelegatingPreparedStatement returned = statement;
                if (returned.resetFailure != null) {
                    throw returned.resetFailure;
                }
            }
        } catch (final SQLException | RuntimeException e) {
            throw e;
        } catch (final Exception e) {
            throw new SQLException("Cannot return statement to pool", e);
        }
    }

    /**
     * Tests whether a driver failure invalidates the statement or its connection.
     *
     * @param e the driver failure.
     * @return whether the statement is unusable.
     */
    static boolean isInvalidatingException(final SQLException e) {
        return "26000".equals(e.getSQLState()) || DelegatingConnection.isDisconnectionException(e);
    }

    /** Error awaiting delivery while the connection dispatches its own failure. */
    private SQLException pendingError;

    /** A listener may close this statement while its invalidation is being dispatched. */
    private boolean notifyingError;
    private boolean closeEventPending;

    /** Fatal reset error retained on a discarded statement for the enclosing logical close. */
    private SQLException resetFailure;

    /** Whether the driver has invalidated the statement. */
    private volatile boolean invalid;

    /** Whether this statement is activated by a statement pool. */
    private volatile boolean pooled;

    /** Original fetch size to restore on return. */
    private Integer originalFetchSize;

    /** Original fetch direction to restore on return. */
    private Integer originalFetchDirection;

    /** Original maximum field size to restore on return. */
    private Integer originalMaxFieldSize;

    /** Whether this statement may still have a batch queued on the driver. */
    private volatile boolean batchAdded;

    /** Original row limit when the large setter was used first or the limit exceeds the integer range. */
    private Long originalLargeMaxRows;

    /** Original row limit to restore with the ordinary setter. */
    private Integer originalMaxRows;

    /** Driver timeout before the first change, restored when this statement is returned to a pool. */
    private Integer originalQueryTimeout;

    /**
     * Create a wrapper for the Statement which traces this Statement to the Connection which created it and the code
     * which created it.
     *
     * @param statement
     *            the {@link PreparedStatement} to delegate all calls to.
     * @param connection
     *            the {@link DelegatingConnection} that created this statement.
     */
    public DelegatingPreparedStatement(final DelegatingConnection<?> connection, final PreparedStatement statement) {
        super(connection, statement);
    }

    @Override
    public void activate() throws SQLException {
        pooled = true;
        resetResults(true);
        super.activate();
    }

    @Override
    public void addBatch() throws SQLException {
        checkOpen();
        try {
            batchAdded = true;
            getDelegatePreparedStatement().addBatch();
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Saves the driver row limit once for both setters. Ordinary row limits do not require JDBC large-update support.
     *
     * @param large whether the caller is using the large row limit setter.
     * @throws SQLException if the driver cannot report the current limit.
     */
    final void cacheOriginalMaxRows(final boolean large) throws SQLException {
        if (originalMaxRows != null || originalLargeMaxRows != null) {
            return;
        }
        // getMaxRows() can return zero or truncate an existing limit above Integer.MAX_VALUE.
        final long limit = large ? getLargeMaxRows() : getLargeMaxRowsIfSupported();
        if (large || limit > Integer.MAX_VALUE) {
            originalLargeMaxRows = limit;
        } else {
            // The JDBC default implementation of getLargeMaxRows() returns zero even when an ordinary limit is set.
            originalMaxRows = limit == 0 ? getMaxRows() : (int) limit;
        }
    }

    @Override
    public void clearBatch() throws SQLException {
        super.clearBatch();
        batchAdded = false;
    }

    @Override
    public void clearParameters() throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().clearParameters();
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        if (!isClosedInternal()) {
            final DelegatingConnection<?> parent = getConnectionInternal();
            try {
                super.close();
            } catch (final SQLException e) {
                if (!invalid && parent != null) {
                    parent.onStatementEvent(this, e);
                }
                throw e;
            }
            if (parent != null) {
                if (notifyingError) {
                    closeEventPending = true;
                } else {
                    // A connection error listener can destroy the pool before handleException returns.
                    notifyPendingError(parent);
                    parent.onStatementEvent(this, null);
                }
            }
        }
    }

    @Override
    public boolean execute() throws SQLException {
        checkOpenForExecution();
        try {
            return recordExecution(getDelegatePreparedStatement().execute());
        } catch (final SQLException e) {
            handleExecutionException(e);
            return false;
        }
    }

    /**
     * @since 2.5.0
     */
    @Override
    public long executeLargeUpdate() throws SQLException {
        checkOpenForExecution();
        try {
            final long count = getDelegatePreparedStatement().executeLargeUpdate();
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    @Override
    public ResultSet executeQuery() throws SQLException {
        return executeQueryInternal(getDelegatePreparedStatement(), PreparedStatement::executeQuery);
    }

    @Override
    public int executeUpdate() throws SQLException {
        checkOpenForExecution();
        try {
            final int count = getDelegatePreparedStatement().executeUpdate();
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    private PreparedStatement getDelegatePreparedStatement() {
        return (PreparedStatement) getDelegateInternal();
    }

    /**
     * Checks for a large limit before changing the ordinary row limit.
     *
     * @return the large row limit, or zero if the driver does not support the large getter.
     * @throws SQLException if reading the limit fails for another reason.
     */
    private long getLargeMaxRowsIfSupported() throws SQLException {
        try {
            return getLargeMaxRows();
        } catch (final SQLFeatureNotSupportedException | UnsupportedOperationException | AbstractMethodError ignored) {
            return 0;
        }
    }

    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        checkOpen();
        try {
            return getDelegatePreparedStatement().getMetaData();
        } catch (final SQLException e) {
            handleException(e);
            throw new AssertionError();
        }
    }

    @Override
    public java.sql.ParameterMetaData getParameterMetaData() throws SQLException {
        checkOpen();
        try {
            return getDelegatePreparedStatement().getParameterMetaData();
        } catch (final SQLException e) {
            handleException(e);
            throw new AssertionError();
        }
    }

    @Override
    protected void handleException(final SQLException e) throws SQLException {
        if (!isClosedInternal() && !invalid && (isInvalidatingException(e) || isDriverStatementClosed())) {
            final DelegatingConnection<?> parent;
            synchronized (this) {
                invalid = true;
                parent = getConnectionInternal();
                pendingError = e;
            }
            // Classify a fatal connection failure before a listener can detach the statement by closing it.
            try {
                super.handleException(e);
            } finally {
                notifyPendingError(parent);
            }
        } else {
            super.handleException(e);
        }
    }

    /**
     * Sends an invalidation once, including when a connection listener reenters close.
     *
     * @param parent the connection that owned the statement at the time of failure.
     */
    private void notifyPendingError(final DelegatingConnection<?> parent) {
        final SQLException error;
        synchronized (this) {
            error = pendingError;
            pendingError = null;
            if (error == null || parent == null) {
                return;
            }
            notifyingError = true;
        }
        try {
            parent.onStatementEvent(this, error);
        } finally {
            final boolean notifyClose;
            synchronized (this) {
                notifyingError = false;
                notifyClose = closeEventPending;
                closeEventPending = false;
            }
            if (notifyClose) {
                parent.onStatementEvent(this, null);
            }
        }
    }

    /** Tests for driver invalidation without replacing the original exception with a diagnostic failure. */
    private boolean isDriverStatementClosed() {
        try {
            final Statement driver = getInnermostDelegateInternal();
            return driver != null && driver.isClosed();
        } catch (final SQLException | RuntimeException | AbstractMethodError ignored) {
            return false;
        }
    }

    /** Tests whether the statement must be discarded after a driver failure. */
    boolean isInvalid() {
        return invalid;
    }

    /**
     * Detaches this statement and closes its results before the pool reuses or destroys the delegate.
     *
     * @throws SQLException if closing a traced resource fails.
     */
    final void closeTracedResources() throws SQLException {
        setClosedInternal(true);
        removeThisTrace(getConnectionInternal());
        // The JDBC spec requires that a statement close any open
        // ResultSet's when it is closed.
        // FIXME The PreparedStatement we're wrapping should handle this for us.
        // See DBCP-10 for what could happen when ResultSets are closed twice.
        final List<AbandonedTrace> traceList = getTrace();
        if (traceList != null) {
            final List<Exception> thrownList = new ArrayList<>();
            traceList.forEach(trace -> trace.close(thrownList::add));
            clearTrace();
            if (!thrownList.isEmpty()) {
                throw new SQLExceptionList(thrownList);
            }
        }
    }

    /**
     * Clears pending batches and restores the original statement settings before returning to the pool.
     * A failure to reset the statement prevents it from being reused.
     *
     * @throws SQLException if closing a traced resource or resetting the statement fails.
     */
    protected void prepareToReturn() throws SQLException {
        try {
            closeTracedResources();
            resetStatement();
        } catch (final SQLException e) {
            if (isInvalidatingException(e) || isDriverStatementClosed()) {
                resetFailure = e;
            }
            throw e;
        }
    }

    /** Restores driver settings after detaching this statement from its connection. */
    private void resetStatement() throws SQLException {
        getDelegatePreparedStatement().clearParameters();
        // DBCP-372: Some drivers reject clearBatch() during connection cleanup. Only call it for a pending batch.
        if (batchAdded) {
            getDelegatePreparedStatement().clearBatch();
            batchAdded = false;
        }
        if (originalMaxRows != null) {
            getDelegatePreparedStatement().setMaxRows(originalMaxRows);
            originalMaxRows = null;
        } else if (originalLargeMaxRows != null) {
            getDelegatePreparedStatement().setLargeMaxRows(originalLargeMaxRows);
            originalLargeMaxRows = null;
        }
        if (originalFetchSize != null) {
            getDelegatePreparedStatement().setFetchSize(originalFetchSize);
            originalFetchSize = null;
        }
        if (originalFetchDirection != null) {
            getDelegatePreparedStatement().setFetchDirection(originalFetchDirection);
            originalFetchDirection = null;
        }
        if (originalMaxFieldSize != null) {
            getDelegatePreparedStatement().setMaxFieldSize(originalMaxFieldSize);
            originalMaxFieldSize = null;
        }
        if (originalQueryTimeout != null) {
            getDelegatePreparedStatement().setQueryTimeout(originalQueryTimeout);
            originalQueryTimeout = null;
        }
        super.passivate();
    }

    @Override
    public void setArray(final int i, final Array x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setArray(i, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setAsciiStream(final int parameterIndex, final InputStream inputStream) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setAsciiStream(parameterIndex, inputStream);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setAsciiStream(final int parameterIndex, final InputStream x, final int length) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setAsciiStream(parameterIndex, x, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setAsciiStream(final int parameterIndex, final InputStream inputStream, final long length)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setAsciiStream(parameterIndex, inputStream, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBigDecimal(final int parameterIndex, final BigDecimal x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBigDecimal(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBinaryStream(final int parameterIndex, final InputStream inputStream) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBinaryStream(parameterIndex, inputStream);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBinaryStream(final int parameterIndex, final InputStream x, final int length) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBinaryStream(parameterIndex, x, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBinaryStream(final int parameterIndex, final InputStream inputStream, final long length)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBinaryStream(parameterIndex, inputStream, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBlob(final int i, final Blob x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBlob(i, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBlob(final int parameterIndex, final InputStream inputStream) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBlob(parameterIndex, inputStream);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBlob(final int parameterIndex, final InputStream inputStream, final long length)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBlob(parameterIndex, inputStream, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBoolean(final int parameterIndex, final boolean x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBoolean(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setByte(final int parameterIndex, final byte x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setByte(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setBytes(final int parameterIndex, final byte[] x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setBytes(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setCharacterStream(final int parameterIndex, final Reader reader) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setCharacterStream(parameterIndex, reader);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setCharacterStream(final int parameterIndex, final Reader reader, final int length)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setCharacterStream(parameterIndex, reader, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setCharacterStream(final int parameterIndex, final Reader reader, final long length)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setCharacterStream(parameterIndex, reader, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setClob(final int i, final Clob x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setClob(i, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setClob(final int parameterIndex, final Reader reader) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setClob(parameterIndex, reader);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setClob(final int parameterIndex, final Reader reader, final long length) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setClob(parameterIndex, reader, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setDate(final int parameterIndex, final Date x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setDate(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setDate(final int parameterIndex, final Date x, final Calendar cal) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setDate(parameterIndex, x, cal);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets the delegate, discarding any saved statement state when the delegate changes.
     *
     * @param statement the new delegate.
     * @since 2.15.0
     */
    @Override
    public void setDelegate(final Statement statement) {
        final Statement current = getDelegateInternal();
        if (current != statement) {
            // A direct PoolingConnection handle must keep its pool association when the caller replaces the driver statement.
            if (getConnectionInternal() instanceof PoolingConnection && current instanceof DelegatingPreparedStatement
                    && ((DelegatingPreparedStatement) current).pooled) {
                final DelegatingPreparedStatement pooledStatement = (DelegatingPreparedStatement) current;
                if (pooledStatement.getDelegateInternal() == statement) {
                    return;
                }
                pooledStatement.setDelegate(statement);
                resetDelegateState();
            } else {
                super.setDelegate(statement);
            }
            batchAdded = false;
            invalid = false;
            resetFailure = null;
            originalFetchDirection = null;
            originalFetchSize = null;
            originalMaxFieldSize = null;
            originalLargeMaxRows = null;
            originalMaxRows = null;
            originalQueryTimeout = null;
        }
    }

    @Override
    public void setDouble(final int parameterIndex, final double x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setDouble(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Reads an original value for pool return. If only the setter is supported, allow the change and discard the statement on return.
     *
     * @param getter the driver's setting getter.
     * @return the original value, or null if it is unavailable.
     * @throws SQLException if reading the setting fails for another reason.
     */
    private Integer readOriginalSetting(final Utils.CheckedFunction<Statement, Integer, SQLException> getter) throws SQLException {
        checkOpen();
        try {
            return getter.apply(getDelegateInternal());
        } catch (final SQLException e) {
            if (!Utils.isFeatureNotSupported(e)) {
                handleException(e);
            }
        } catch (final AbstractMethodError ignored) {
            // Driver lacks the getter.
        }
        discardOnReturn();
        return null;
    }

    @Override
    public void setFetchDirection(final int direction) throws SQLException {
        if (pooled && originalFetchDirection == null) {
            originalFetchDirection = readOriginalSetting(Statement::getFetchDirection);
        }
        super.setFetchDirection(direction);
    }

    @Override
    public void setFetchSize(final int rows) throws SQLException {
        if (pooled && originalFetchSize == null) {
            originalFetchSize = readOriginalSetting(Statement::getFetchSize);
        }
        super.setFetchSize(rows);
    }

    @Override
    public void setFloat(final int parameterIndex, final float x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setFloat(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setInt(final int parameterIndex, final int x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setInt(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setLong(final int parameterIndex, final long x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setLong(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setMaxFieldSize(final int max) throws SQLException {
        if (pooled && originalMaxFieldSize == null) {
            originalMaxFieldSize = readOriginalSetting(Statement::getMaxFieldSize);
        }
        super.setMaxFieldSize(max);
    }

    @Override
    public void setNCharacterStream(final int parameterIndex, final Reader reader) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNCharacterStream(parameterIndex, reader);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNCharacterStream(final int parameterIndex, final Reader value, final long length)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNCharacterStream(parameterIndex, value, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNClob(final int parameterIndex, final NClob value) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNClob(parameterIndex, value);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNClob(final int parameterIndex, final Reader reader) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNClob(parameterIndex, reader);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNClob(final int parameterIndex, final Reader reader, final long length) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNClob(parameterIndex, reader, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNString(final int parameterIndex, final String value) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNString(parameterIndex, value);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNull(final int parameterIndex, final int sqlType) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNull(parameterIndex, sqlType);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setNull(final int paramIndex, final int sqlType, final String typeName) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setNull(paramIndex, sqlType, typeName);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setObject(final int parameterIndex, final Object x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setObject(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setObject(final int parameterIndex, final Object x, final int targetSqlType) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setObject(parameterIndex, x, targetSqlType);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setObject(final int parameterIndex, final Object x, final int targetSqlType, final int scale)
            throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setObject(parameterIndex, x, targetSqlType, scale);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets the parameter value to the given object.
     *
     * @since 2.5.0
     */
    @Override
    public void setObject(final int parameterIndex, final Object x, final SQLType targetSqlType) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setObject(parameterIndex, x, targetSqlType);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets the parameter value to the given object.
     *
     * @since 2.5.0
     */
    @Override
    public void setObject(final int parameterIndex, final Object x, final SQLType targetSqlType, final int scaleOrLength) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setObject(parameterIndex, x, targetSqlType, scaleOrLength);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets the query timeout after caching the original value for restoration when the statement returns to its pool.
     *
     * <p>
     * The original value is read only before the first change and remains cached until the statement returns to its pool or its delegate changes.
     * </p>
     *
     * @param seconds the query timeout in seconds; zero means no timeout.
     * @throws SQLException Thrown if the statement is closed or reading or changing its timeout fails.
     */
    void setQueryTimeoutAndCacheOriginal(final int seconds) throws SQLException {
        checkOpen();
        if (originalQueryTimeout == null) {
            originalQueryTimeout = getQueryTimeout();
        }
        super.setQueryTimeout(seconds);
    }

    @Override
    public void setRef(final int i, final Ref x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setRef(i, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setRowId(final int parameterIndex, final RowId value) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setRowId(parameterIndex, value);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setShort(final int parameterIndex, final short x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setShort(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setSQLXML(final int parameterIndex, final SQLXML value) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setSQLXML(parameterIndex, value);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setString(final int parameterIndex, final String x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setString(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setTime(final int parameterIndex, final Time x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setTime(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setTime(final int parameterIndex, final Time x, final Calendar cal) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setTime(parameterIndex, x, cal);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setTimestamp(final int parameterIndex, final Timestamp x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setTimestamp(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setTimestamp(final int parameterIndex, final Timestamp x, final Calendar cal) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setTimestamp(parameterIndex, x, cal);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets the parameter value to the given Unicode stream.
     *
     * @deprecated Use setAsciiStream(), setCharacterStream() or setNCharacterStream()
     */
    @Deprecated
    @Override
    public void setUnicodeStream(final int parameterIndex, final InputStream x, final int length) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setUnicodeStream(parameterIndex, x, length);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setURL(final int parameterIndex, final java.net.URL x) throws SQLException {
        checkOpen();
        try {
            getDelegatePreparedStatement().setURL(parameterIndex, x);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Returns a String representation of this object.
     *
     * @return String
     */
    @SuppressWarnings("resource")
    @Override
    public synchronized String toString() {
        return Objects.toString(getDelegateInternal(), "NULL");
    }
}
