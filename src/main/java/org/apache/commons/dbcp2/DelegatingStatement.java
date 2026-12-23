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

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import javax.sql.rowset.CachedRowSet;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;

/**
 * A base delegating implementation of {@link Statement}.
 *
 * <p>
 * All of the methods from the {@link Statement} interface simply check to see that the {@link Statement} is active, and
 * call the corresponding method on the "delegate" provided in my constructor.
 * </p>
 *
 * <p>
 * Extends AbandonedTrace to implement Statement tracking and logging of code which created the Statement. Tracking the
 * Statement ensures that the Connection which created it can close any open Statements on Connection close.
 * </p>
 *
 * @since 2.0
 */
public class DelegatingStatement extends AbandonedTrace implements Statement {

    /** An execute() sequence can start with update counts before producing its first cursor. */
    private enum ResultSequence {
        NONE, COUNTS_ONLY, CURSOR_SEEN
    }

    /** Access policy retained after the connection reference is cleared on close. */
    private volatile boolean accessToUnderlyingConnectionAllowed = true;

    /** My delegate. */
    private Statement statement;

    /** The connection that created me. **/
    private DelegatingConnection<?> connection;

    /** The connection delegate assignment that created this statement. */
    private final Object delegateToken;

    private volatile boolean closed;

    /** Whether the driver was asked to close this statement along with its last result. */
    private volatile boolean closeOnCompletion;

    /** A freshly activated pooled statement has no current results, even if its driver still has them. */
    private volatile boolean awaitingExecution;

    /** An execute or getMoreResults call reported a cursor that has not yet been wrapped. */
    private volatile boolean pendingResult;

    /** Current cursor for getMoreResults(CLOSE_CURRENT_RESULT), distinct from any retained results. */
    private DelegatingResultSet currentResult;

    /** Whether further results are possible and whether a cursor has already been reported. */
    private volatile ResultSequence resultSequence = ResultSequence.NONE;

    /** Update count read while checking for the end of a result sequence. A driver may allow only one read per result. */
    private Long currentUpdateCount;

    /** Whether the caller has taken ownership of the last execution's generated keys. */
    private volatile boolean keysRetrieved;

    /** A cursor or setting that JDBC offers no way to reset on return. */
    private volatile boolean discardOnReturn;

    /**
     * Create a wrapper for the Statement which traces this Statement to the Connection which created it and the code
     * which created it.
     *
     * @param statement
     *            the {@link Statement} to delegate all calls to.
     * @param connection
     *            the {@link DelegatingConnection} that created this statement.
     */
    public DelegatingStatement(final DelegatingConnection<?> connection, final Statement statement) {
        super(connection);
        this.statement = statement;
        this.connection = connection;
        this.delegateToken = connection == null ? null : connection.getDelegateToken();
    }

    /**
     * Activates this instance by delegating to the underlying statement.
     *
     * @throws SQLException Thrown by the delegating statement.
     * @since 2.4.0 made public, was protected in 2.3.0.
     */
    public void activate() throws SQLException {
        if (statement instanceof DelegatingStatement) {
            ((DelegatingStatement) statement).activate();
        }
    }

    @Override
    public void addBatch(final String sql) throws SQLException {
        checkOpen();
        try {
            statement.addBatch(sql);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void cancel() throws SQLException {
        checkOpen();
        try {
            statement.cancel();
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Checks that the creating connection still has the delegate that owns this statement.
     *
     * @param parent the creating connection.
     * @throws SQLException if the connection has switched delegates.
     */
    private void checkConnectionDelegate(final DelegatingConnection<?> parent) throws SQLException {
        if (delegateToken != parent.getDelegateToken()) {
            throw new SQLException("Statement belongs to a previous connection delegate.");
        }
    }

    /**
     * Checks whether this instance is closed and throws an exception if it is.
     *
     * @throws SQLException Thrown if this instance is closed.
     */
    protected void checkOpen() throws SQLException {
        if (isClosed()) {
            throw new SQLException(this.getClass().getName() + " with address: \"" + toString() + "\" is closed.");
        }
    }

    /**
     * Checks the statement and refreshes its connection's transaction association before executing.
     *
     * @throws SQLException if the statement or connection is closed, enlistment fails, or the connection has switched delegates.
     */
    final void checkOpenForExecution() throws SQLException {
        checkExecutionContext();
        if (!closeOnCompletion || awaitingExecution) {
            closePreviousResults(true);
        }
        currentUpdateCount = null;
        resultSequence = ResultSequence.NONE;
    }

    /** Checks the original session and enlists before a statement execution or an updatable cursor write. */
    final void checkExecutionContext() throws SQLException {
        checkOpen();
        final DelegatingConnection<?> parent = connection;
        if (parent != null) {
            // Reject a detached statement before checkOpen() can borrow a replacement connection.
            checkConnectionDelegate(parent);
            parent.checkOpen();
            // Enlisting the connection can switch it to the transaction's shared delegate.
            checkConnectionDelegate(parent);
            // SQL executed through any statement can change the session schema.
            parent.clearCachedSchema();
            parent.setLastUsed();
        }
    }

    /**
     * Closes the current and retained results. Only re-execution also retires generated keys.
     *
     * @param includeKeys whether to close generated keys.
     * @return whether a cursor was closed.
     * @throws SQLException if a cursor cannot be closed.
     */
    private boolean closePreviousResults(final boolean includeKeys) throws SQLException {
        currentResult = null;
        boolean closedResult = false;
        for (final AbandonedTrace trace : getTrace()) {
            if (trace instanceof DelegatingResultSet) {
                final DelegatingResultSet result = (DelegatingResultSet) trace;
                if (includeKeys || !result.isGeneratedKeys()) {
                    result.close(false);
                    closedResult = true;
                }
            }
        }
        return closedResult;
    }

    @Override
    public void clearBatch() throws SQLException {
        checkOpen();
        try {
            statement.clearBatch();
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void clearWarnings() throws SQLException {
        checkOpen();
        try {
            statement.clearWarnings();
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Closes this DelegatingStatement and closes any ResultSets that were not explicitly closed.
     *
     * <p>
     * Concurrent calls to this implementation are serialized so a closed wrapper cannot return a pooled delegate again after it has been borrowed by
     * another caller. This does not make other statement operations thread-safe. Overrides must provide equivalent protection against concurrent closing.
     * </p>
     */
    @Override
    public synchronized void close() throws SQLException {
        if (closed) {
            return;
        }
        // ResultSet.close() can call back into this statement when close-on-completion is enabled.
        closed = true;
        final List<Exception> thrownList = new ArrayList<>();
        final DelegatingConnection<?> parent = connection;
        try {
            if (parent != null) {
                accessToUnderlyingConnectionAllowed = isAccessToUnderlyingConnectionAllowed();
                parent.removeTrace(this);
                connection = null;
            }

            // The JDBC spec requires that a statement close any open
            // ResultSet's when it is closed.
            // FIXME The PreparedStatement we're wrapping should handle this for us.
            // See bug 17301 for what could happen when ResultSets are closed twice.
            final List<AbandonedTrace> traceList = getTrace();
            if (traceList != null) {
                traceList.forEach(trace -> trace.close(e -> {
                    if (parent != null) {
                        // Does not rethrow e.
                        parent.handleExceptionNoThrow(e);
                    }
                    thrownList.add(e);
                }));
                clearTrace();
            }
            Utils.close(statement, e -> {
                if (parent != null) {
                    // Does not rethrow e.
                    parent.handleExceptionNoThrow(e);
                }
                thrownList.add(e);
            });
        } finally {
            statement = null;
            currentResult = null;
            if (thrownList.size() == 1 && thrownList.get(0) instanceof SQLException
                    && DelegatingPreparedStatement.isInvalidatingException((SQLException) thrownList.get(0))) {
                // Keep the driver's SQL state and error code for statement and connection listeners.
                throw (SQLException) thrownList.get(0);
            }
            if (!thrownList.isEmpty()) {
                throw new SQLExceptionList(thrownList);
            }
        }
    }

    @Override
    public void closeOnCompletion() throws SQLException {
        checkOpen();
        try {
            Jdbc41Bridge.closeOnCompletion(statement);
            closeOnCompletion = true;
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public boolean execute(final String sql) throws SQLException {
        checkOpenForExecution();
        try {
            return recordExecution(statement.execute(sql));
        } catch (final SQLException e) {
            handleExecutionException(e);
            return false;
        }
    }

    @Override
    public boolean execute(final String sql, final int autoGeneratedKeys) throws SQLException {
        checkOpenForExecution();
        try {
            return recordExecution(statement.execute(sql, autoGeneratedKeys));
        } catch (final SQLException e) {
            handleExecutionException(e);
            return false;
        }
    }

    @Override
    public boolean execute(final String sql, final int[] columnIndexes) throws SQLException {
        checkOpenForExecution();
        try {
            return recordExecution(statement.execute(sql, columnIndexes));
        } catch (final SQLException e) {
            handleExecutionException(e);
            return false;
        }
    }

    @Override
    public boolean execute(final String sql, final String[] columnNames) throws SQLException {
        checkOpenForExecution();
        try {
            return recordExecution(statement.execute(sql, columnNames));
        } catch (final SQLException e) {
            handleExecutionException(e);
            return false;
        }
    }

    @Override
    public int[] executeBatch() throws SQLException {
        checkOpenForExecution();
        try {
            final int[] counts = statement.executeBatch();
            executionCompleted(false);
            return counts;
        } catch (final SQLException e) {
            handleExecutionException(e);
            throw new AssertionError();
        }
    }

    /**
     * @since 2.5.0
     */
    @Override
    public long[] executeLargeBatch() throws SQLException {
        checkOpenForExecution();
        try {
            final long[] counts = statement.executeLargeBatch();
            executionCompleted(false);
            return counts;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return null;
        }
    }

    /**
     * @since 2.5.0
     */
    @Override
    public long executeLargeUpdate(final String sql) throws SQLException {
        checkOpenForExecution();
        try {
            final long count = statement.executeLargeUpdate(sql);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    /**
     * @since 2.5.0
     */
    @Override
    public long executeLargeUpdate(final String sql, final int autoGeneratedKeys) throws SQLException {
        checkOpenForExecution();
        try {
            final long count = statement.executeLargeUpdate(sql, autoGeneratedKeys);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    /**
     * @since 2.5.0
     */
    @Override
    public long executeLargeUpdate(final String sql, final int[] columnIndexes) throws SQLException {
        checkOpenForExecution();
        try {
            final long count = statement.executeLargeUpdate(sql, columnIndexes);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    /**
     * @since 2.5.0
     */
    @Override
    public long executeLargeUpdate(final String sql, final String[] columnNames) throws SQLException {
        checkOpenForExecution();
        try {
            final long count = statement.executeLargeUpdate(sql, columnNames);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    @SuppressWarnings("resource") // Caller is responsible for closing the resource.
    @Override
    public ResultSet executeQuery(final String sql) throws SQLException {
        return executeQueryInternal(statement, delegate -> delegate.executeQuery(sql));
    }

    /** Runs a query and releases its result if cleanup prevents handing it to the caller. */
    final <S extends Statement> ResultSet executeQueryInternal(final S delegate, final Utils.CheckedFunction<S, ResultSet, SQLException> query)
            throws SQLException {
        checkOpenForExecution();
        try {
            final ResultSet rows = query.apply(delegate);
            try {
                executionCompleted(false);
                return wrapCurrentResult(rows);
            } catch (final SQLException | RuntimeException e) {
                Utils.close(rows, failure -> {
                    if (failure != e) {
                        e.addSuppressed(failure);
                    }
                });
                throw e;
            }
        } catch (final SQLException e) {
            handleExecutionException(e);
            throw new AssertionError();
        }
    }

    @Override
    public int executeUpdate(final String sql) throws SQLException {
        checkOpenForExecution();
        try {
            final int count = statement.executeUpdate(sql);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    @Override
    public int executeUpdate(final String sql, final int autoGeneratedKeys) throws SQLException {
        checkOpenForExecution();
        try {
            final int count = statement.executeUpdate(sql, autoGeneratedKeys);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    @Override
    public int executeUpdate(final String sql, final int[] columnIndexes) throws SQLException {
        checkOpenForExecution();
        try {
            final int count = statement.executeUpdate(sql, columnIndexes);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    @Override
    public int executeUpdate(final String sql, final String[] columnNames) throws SQLException {
        checkOpenForExecution();
        try {
            final int count = statement.executeUpdate(sql, columnNames);
            executionCompleted(false);
            return count;
        } catch (final SQLException e) {
            handleExecutionException(e);
            return 0;
        }
    }

    /** Tests whether a failed batch still completed commands that could have generated keys. */
    private static boolean hasBatchResults(final SQLException failure) {
        if (failure instanceof BatchUpdateException) {
            final long[] counts = ((BatchUpdateException) failure).getLargeUpdateCounts();
            if (counts != null) {
                for (final long count : counts) {
                    if (count != EXECUTE_FAILED) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Retires the previous execution even when the driver fails, preserving the original failure and any partial batch results. */
    final void handleExecutionException(final SQLException failure) throws SQLException {
        final boolean retire = closeOnCompletion && !awaitingExecution && (pendingResult || !getTrace().isEmpty());
        final boolean partialBatch = hasBatchResults(failure);
        pendingResult = false;
        if (partialBatch) {
            awaitingExecution = false;
            keysRetrieved = false;
        }
        try {
            handleException(failure);
        } finally {
            if (retire) {
                try {
                    closePreviousResults(true);
                    if (!partialBatch) {
                        closeIfCompleted();
                    }
                } catch (final SQLException cleanup) {
                    if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
        }
    }

    /** Records a possibly multi-result execution for both plain and prepared statements. */
    final boolean recordExecution(final boolean hasResult) throws SQLException {
        resultSequence = hasResult ? ResultSequence.CURSOR_SEEN : ResultSequence.COUNTS_ONLY;
        executionCompleted(hasResult);
        return hasResult;
    }

    /** Wraps the current cursor so it can be distinguished from retained results and generated keys. */
    private ResultSet wrapCurrentResult(final ResultSet result) {
        currentResult = (DelegatingResultSet) DelegatingResultSet.wrapResultSet(this, result);
        pendingResult = false;
        return currentResult;
    }

    /** Makes results visible after a successful execution and tracks any cursor still owned only by the driver. */
    final void executionCompleted(final boolean hasResult) throws SQLException {
        // Let the driver implicitly retire its cursor first. Explicitly closing it before execution can trigger
        // the driver's closeOnCompletion and close the very statement we are about to execute.
        if (closeOnCompletion && !awaitingExecution) {
            closePreviousResults(true);
        }
        awaitingExecution = false;
        pendingResult = hasResult;
        keysRetrieved = false;
    }

    @Override
    protected void finalize() throws Throwable {
        // This is required because of statement pooling. The poolable
        // statements will always be strongly held by the statement pool. If the
        // delegating statements that wrap the poolable statement are not
        // strongly held they will be garbage collected but at that point the
        // poolable statements need to be returned to the pool else there will
        // be a leak of statements from the pool. Closing this statement will
        // close all the wrapped statements and return any poolable statements
        // to the pool.
        close();
        super.finalize();
    }

    @Override
    public Connection getConnection() throws SQLException {
        checkOpen();
        return getConnectionInternal(); // return the delegating connection that created this
    }

    /**
     * Gets the internal connection.
     *
     * @return The internal connection.
     */
    protected DelegatingConnection<?> getConnectionInternal() {
        return connection;
    }

    /**
     * Gets my underlying {@link Statement}, if access is allowed.
     *
     * @return my underlying {@link Statement}, or {@code null} if unavailable or access is not allowed.
     * @see #getInnermostDelegate
     */
    public Statement getDelegate() {
        return isAccessToUnderlyingConnectionAllowed() ? statement : null;
    }

    /**
     * Gets my underlying {@link Statement} without applying the access policy.
     *
     * <p>
     * This method is part of the internal API and should not be used by clients. Its signature may change at any time, including in ways
     * that break backward compatibility.
     * </p>
     *
     * @return my underlying {@link Statement}, regardless of {@link #isAccessToUnderlyingConnectionAllowed()}.
     * @since 2.15.0
     */
    protected final Statement getDelegateInternal() {
        return statement;
    }

    @Override
    public int getFetchDirection() throws SQLException {
        checkOpen();
        try {
            return statement.getFetchDirection();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public int getFetchSize() throws SQLException {
        checkOpen();
        try {
            return statement.getFetchSize();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @SuppressWarnings("resource") // Caller is responsible for closing the resource.
    @Override
    public ResultSet getGeneratedKeys() throws SQLException {
        checkOpen();
        try {
            // Before execution some drivers expose old keys or return a shared, already closed cursor.
            final ResultSet keys;
            if (awaitingExecution) {
                final CachedRowSet empty = RowSetProvider.newFactory().createCachedRowSet();
                empty.setMetaData(new RowSetMetaDataImpl());
                empty.setType(ResultSet.TYPE_FORWARD_ONLY);
                empty.setConcurrency(ResultSet.CONCUR_READ_ONLY);
                empty.clearWarnings();
                keys = empty;
            } else {
                keys = statement.getGeneratedKeys();
            }
            keysRetrieved = true;
            return DelegatingResultSet.wrapGeneratedKeys(this, keys, awaitingExecution);
        } catch (final SQLException e) {
            handleException(e);
            throw new AssertionError();
        }
    }

    /**
     * Gets the innermost statement delegate, if access is allowed.
     *
     * <p>
     * Traverses nested {@link DelegatingStatement} wrappers, respecting each wrapper's access policy, to find the first delegate
     * that is not a {@link DelegatingStatement}.
     * </p>
     *
     * @return the innermost delegate, or {@code null} if access is denied, the chain ends in {@code null}, or a cycle is detected.
     * @see #getDelegate()
     */
    @SuppressWarnings("resource")
    public Statement getInnermostDelegate() {
        return Utils.getInnermostDelegate(this, DelegatingStatement.class, DelegatingStatement::getDelegate);
    }

    /**
     * Gets the innermost statement delegate without applying the access policy.
     *
     * <p>
     * Although this method is public, it is part of the internal API and should not be used by clients. Its signature may change at any time,
     * including in ways that break backward compatibility.
     * </p>
     *
     * @return the innermost delegate, or {@code null} if the chain ends in {@code null} or a cycle is detected.
     * @since 2.15.0
     */
    public final Statement getInnermostDelegateInternal() {
        return Utils.getInnermostDelegate(this, DelegatingStatement.class, DelegatingStatement::getDelegateInternal);
    }

    /**
     * Gets the maximum number of rows a result set can contain.
     *
     * @since 2.5.0
     */
    @Override
    public long getLargeMaxRows() throws SQLException {
        checkOpen();
        try {
            return statement.getLargeMaxRows();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    /**
     * Gets the current update count as a long.
     *
     * @since 2.5.0
     */
    @Override
    public long getLargeUpdateCount() throws SQLException {
        checkOpen();
        try {
            if (currentUpdateCount != null) {
                return currentUpdateCount;
            }
            return awaitingExecution ? -1 : statement.getLargeUpdateCount();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public int getMaxFieldSize() throws SQLException {
        checkOpen();
        try {
            return statement.getMaxFieldSize();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public int getMaxRows() throws SQLException {
        checkOpen();
        try {
            return statement.getMaxRows();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public boolean getMoreResults() throws SQLException {
        return advanceResults(CLOSE_CURRENT_RESULT, true);
    }

    @Override
    public boolean getMoreResults(final int current) throws SQLException {
        return advanceResults(current, false);
    }

    /** Moves to the next result without making the previous borrower's results visible. */
    private boolean advanceResults(final int current, final boolean useDefault) throws SQLException {
        checkOpen();
        if (current != CLOSE_CURRENT_RESULT && current != KEEP_CURRENT_RESULT && current != CLOSE_ALL_RESULTS) {
            throw new SQLException("Invalid result disposition " + current);
        }
        try {
            if (current != CLOSE_CURRENT_RESULT && !statement.getConnection().getMetaData().supportsMultipleOpenResults()) {
                throw new SQLFeatureNotSupportedException("Driver does not support multiple open results");
            }
            if (awaitingExecution) {
                return false;
            }
            // JDBC ignores the disposition while the current result is an update count. At the end of the
            // sequence CLOSE_ALL_RESULTS can still release cursors retained by KEEP_CURRENT_RESULT.
            final boolean closeAll = current == CLOSE_ALL_RESULTS && (currentUpdateCount == null || currentUpdateCount == -1);
            boolean hadCursor = resultSequence == ResultSequence.CURSOR_SEEN || currentResult != null
                    || resultSequence == ResultSequence.COUNTS_ONLY && keysRetrieved;
            final boolean more = useDefault ? statement.getMoreResults() : statement.getMoreResults(current);
            currentUpdateCount = null;
            if (current == KEEP_CURRENT_RESULT && pendingResult) {
                // The caller kept an unwrapped cursor, so close the physical statement on return.
                discardOnReturn = true;
            }
            if (closeAll) {
                hadCursor |= closePreviousResults(false);
            } else if (current == CLOSE_CURRENT_RESULT && currentResult != null) {
                currentResult.close(false);
            }
            currentResult = null;
            pendingResult = more;
            if (more) {
                resultSequence = ResultSequence.CURSOR_SEEN;
            } else if (hadCursor && (closeOnCompletion || !getTrace().isEmpty())) {
                // A retained cursor can outlive one or more counts. Read each count only once for the caller.
                if (closeOnCompletion && statement.isClosed() || readUpdateCount() == -1) {
                    resultSequence = ResultSequence.NONE;
                    closeIfCompleted();
                } else {
                    resultSequence = ResultSequence.CURSOR_SEEN;
                }
            } else if (closeOnCompletion && resultSequence == ResultSequence.COUNTS_ONLY && readUpdateCount() == -1) {
                // No dependent cursor has been opened. Completion must not close an update-only statement.
                resultSequence = ResultSequence.NONE;
            }
            return more;
        } catch (final SQLException e) {
            handleException(e);
            return false;
        }
    }

    /** Saves the full count for either public getter, including through nested statement wrappers. */
    private long readUpdateCount() throws SQLException {
        try {
            currentUpdateCount = statement.getLargeUpdateCount();
            return currentUpdateCount;
        } catch (final SQLException e) {
            if (!Utils.isFeatureNotSupported(e)) {
                throw e;
            }
        } catch (final UnsupportedOperationException | AbstractMethodError ignored) {
            // Fall back to the JDBC 4.1 count.
        }
        currentUpdateCount = (long) statement.getUpdateCount();
        return currentUpdateCount;
    }

    @Override
    public int getQueryTimeout() throws SQLException {
        checkOpen();
        try {
            return statement.getQueryTimeout();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @SuppressWarnings("resource") // Caller is responsible for closing the resource.
    @Override
    public ResultSet getResultSet() throws SQLException {
        checkOpen();
        try {
            if (awaitingExecution) {
                return null;
            }
            return wrapCurrentResult(statement.getResultSet());
        } catch (final SQLException e) {
            handleException(e);
            throw new AssertionError();
        }
    }

    @Override
    public int getResultSetConcurrency() throws SQLException {
        checkOpen();
        try {
            return statement.getResultSetConcurrency();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public int getResultSetHoldability() throws SQLException {
        checkOpen();
        try {
            return statement.getResultSetHoldability();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public int getResultSetType() throws SQLException {
        checkOpen();
        try {
            return statement.getResultSetType();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public int getUpdateCount() throws SQLException {
        checkOpen();
        try {
            if (currentUpdateCount != null) {
                return currentUpdateCount.intValue();
            }
            return awaitingExecution ? -1 : statement.getUpdateCount();
        } catch (final SQLException e) {
            handleException(e);
            return 0;
        }
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        checkOpen();
        try {
            return statement.getWarnings();
        } catch (final SQLException e) {
            handleException(e);
            throw new AssertionError();
        }
    }

    /**
     * Delegates the exception to the internal connection if set, otherwise rethrows it.
     *
     * @param e The exception to handle.
     * @throws SQLException Thrown if the given exception is not handled.
     */
    protected void handleException(final SQLException e) throws SQLException {
        if (connection == null) {
            throw e;
        }
        connection.handleException(e);
    }

    /**
     * Tests whether access to the underlying {@link Statement} is allowed.
     *
     * <p>
     * Consults the creating connection while it is attached, and retains the last policy when close clears that reference.
     * </p>
     *
     * @return true if access to the underlying statement is allowed.
     * @since 2.15.0
     */
    protected boolean isAccessToUnderlyingConnectionAllowed() {
        return connection == null ? accessToUnderlyingConnectionAllowed : connection.isAccessToUnderlyingConnectionAllowed();
    }

    /*
     * Note: This method was protected prior to JDBC 4.
     */
    @Override
    public boolean isClosed() throws SQLException {
        final Statement delegate = statement;
        if (closeOnCompletion && !closed && delegate != null) {
            try {
                if (delegate.isClosed()) {
                    close();
                }
            } catch (final SQLException e) {
                handleException(e);
            }
        }
        return closed;
    }

    /** Detaches a cursor closed by the caller before checking the remaining results. */
    final void resultClosed(final DelegatingResultSet result) throws SQLException {
        if (currentResult == result) {
            currentResult = null;
        }
        try {
            closeIfCompleted();
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /** Releases the logical handle and pool slot after the last dependent result closes, even if the driver leaves the statement open. */
    private void closeIfCompleted() throws SQLException {
        if (!closeOnCompletion || closed || pendingResult || !getTrace().isEmpty()) {
            return;
        }
        // An empty trace cannot establish that an execute() sequence has no further cursors or counts.
        if (resultSequence == ResultSequence.NONE || statement.isClosed() || !statement.getConnection().getMetaData().supportsMultipleResultSets()) {
            close();
        }
    }

    /** Tests for an unclaimed cursor or state that cannot be reliably reset on the driver. */
    final boolean mustDiscard(final Object key) {
        final boolean pendingKeys = !awaitingExecution && !keysRetrieved && key instanceof PStmtKey && ((PStmtKey) key).requestsGeneratedKeys();
        // Destroy outstanding statements during physical shutdown. They cannot be returned to the closed pool.
        return discardOnReturn || pendingResult || closeOnCompletion || pendingKeys || connection != null && connection.isClosedInternal();
    }

    /**
     * Drops results that belong to the previous execution or delegate.
     *
     * @param awaitingExecution whether to hide the driver's results until the first execution.
     */
    final void resetResults(final boolean awaitingExecution) {
        currentResult = null;
        currentUpdateCount = null;
        resultSequence = ResultSequence.NONE;
        this.awaitingExecution = awaitingExecution;
        pendingResult = false;
        keysRetrieved = false;
    }

    /**
     * Tests whether this instance is closed.
     *
     * @return whether this instance is closed.
     */
    protected boolean isClosedInternal() {
        return closed;
    }

    @Override
    public boolean isCloseOnCompletion() throws SQLException {
        checkOpen();
        try {
            return closeOnCompletion || Jdbc41Bridge.isCloseOnCompletion(statement);
        } catch (final SQLException e) {
            handleException(e);
            return false;
        }
    }

    @Override
    public boolean isPoolable() throws SQLException {
        checkOpen();
        try {
            return statement.isPoolable();
        } catch (final SQLException e) {
            handleException(e);
            return false;
        }
    }

    @Override
    public boolean isWrapperFor(final Class<?> iface) throws SQLException {
        if (iface.isAssignableFrom(getClass())) {
            return true;
        }
        if (!isAccessToUnderlyingConnectionAllowed() || statement == null) {
            return false;
        }
        if (iface.isAssignableFrom(statement.getClass())) {
            return true;
        }
        return statement.isWrapperFor(iface);
    }

    /**
     * Passivates this instance by delegating to the underlying statement.
     *
     * @throws SQLException Thrown by the delegating statement.
     * @since 2.4.0 made public, was protected in 2.3.0.
     */
    public void passivate() throws SQLException {
        if (statement instanceof DelegatingStatement) {
            ((DelegatingStatement) statement).passivate();
        }
    }

    /**
     * Sets the closed internal state.
     *
     * @param closed whether the instance is now closed.
     */
    protected void setClosedInternal(final boolean closed) {
        this.closed = closed;
    }

    @Override
    public void setCursorName(final String name) throws SQLException {
        checkOpen();
        try {
            statement.setCursorName(name);
            discardOnReturn = true;
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets my delegate.
     *
     * @param statement
     *            my delegate.
     */
    public void setDelegate(final Statement statement) {
        if (this.statement != statement) {
            resetDelegateState();
            this.statement = statement;
        }
    }

    /** Drops execution and completion state that belonged to a replaced driver statement. */
    final void resetDelegateState() {
        resetResults(false);
        closeOnCompletion = false;
        discardOnReturn = false;
    }

    /** Prevents reuse when an original driver setting cannot be determined. */
    final void discardOnReturn() {
        discardOnReturn = true;
    }

    @Override
    public void setEscapeProcessing(final boolean enable) throws SQLException {
        checkOpen();
        try {
            statement.setEscapeProcessing(enable);
            discardOnReturn = true;
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setFetchDirection(final int direction) throws SQLException {
        checkOpen();
        try {
            statement.setFetchDirection(direction);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setFetchSize(final int rows) throws SQLException {
        checkOpen();
        try {
            statement.setFetchSize(rows);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Sets the maximum number of rows a result set can contain.
     *
     * @since 2.5.0
     */
    @Override
    public void setLargeMaxRows(final long max) throws SQLException {
        checkOpen();
        try {
            statement.setLargeMaxRows(max);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setMaxFieldSize(final int max) throws SQLException {
        checkOpen();
        try {
            statement.setMaxFieldSize(max);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setMaxRows(final int max) throws SQLException {
        checkOpen();
        try {
            statement.setMaxRows(max);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setPoolable(final boolean poolable) throws SQLException {
        checkOpen();
        try {
            statement.setPoolable(poolable);
            if (!poolable) {
                discardOnReturn = true;
            }
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    @Override
    public void setQueryTimeout(final int seconds) throws SQLException {
        checkOpen();
        try {
            statement.setQueryTimeout(seconds);
        } catch (final SQLException e) {
            handleException(e);
        }
    }

    /**
     * Returns a String representation of this object.
     *
     * @return String
     */
    @Override
    public synchronized String toString() {
        return Objects.toString(statement, "NULL");
    }

    @Override
    public <T> T unwrap(final Class<T> iface) throws SQLException {
        if (iface.isAssignableFrom(getClass())) {
            return iface.cast(this);
        }
        if (!isAccessToUnderlyingConnectionAllowed() || statement == null) {
            throw new SQLException("Access to the underlying statement is not allowed or the delegate is unavailable.");
        }
        if (iface.isAssignableFrom(statement.getClass())) {
            return iface.cast(statement);
        }
        return statement.unwrap(iface);
    }
}
