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
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.apache.commons.pool2.KeyedObjectPool;

/**
 * A {@link DelegatingCallableStatement} that cooperates with {@link PoolingConnection} to implement a pool of
 * {@link CallableStatement}s.
 *
 * <p>
 * The {@link #close} method returns this statement to its containing pool. (See {@link PoolingConnection}.)
 * </p>
 *
 * @see PoolingConnection
 * @since 2.0
 */
public class PoolableCallableStatement extends DelegatingCallableStatement {

    /** The server may have discarded the prepared call even if the driver still reports it as open. */
    private volatile boolean batchFailed;

    /**
     * The {@link KeyedObjectPool} from which this CallableStatement was obtained.
     */
    private final KeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool;

    /**
     * Key for this statement in the containing {@link KeyedObjectPool}.
     */
    private final PStmtKey key;

    /**
     * Constructs a new instance.
     *
     * @param callableStatement
     *            the underlying {@link CallableStatement}
     * @param key
     *            the key for this statement in the {@link KeyedObjectPool}
     * @param pool
     *            the {@link KeyedObjectPool} from which this CallableStatement was obtained
     * @param connection
     *            the {@link DelegatingConnection} that created this CallableStatement
     */
    public PoolableCallableStatement(final CallableStatement callableStatement, final PStmtKey key,
            final KeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool,
            final DelegatingConnection<Connection> connection) {
        super(connection, callableStatement);
        this.pool = pool;
        this.key = key;

        // Remove from trace now because this statement will be
        // added by the activate method.
        removeThisTrace(connection);
    }

    /**
     * Activates after retrieval from the pool. Adds a trace for this CallableStatement to the Connection that created
     * it.
     *
     * @since 2.4.0 made public, was protected in 2.3.0.
     */
    @Override
    public void activate() throws SQLException {
        setClosedInternal(false);
        add(getConnectionInternal(), this);
        super.activate();
    }

    /**
     * Returns the CallableStatement to the pool or invalidates it after a {@link BatchUpdateException}.
     * If {@link #isClosed()} returns true, this is a no-op.
     */
    @Override
    public void close() throws SQLException {
        // calling close twice should have no effect
        if (!isClosed()) {
            try {
                if (batchFailed) {
                    // Some drivers accept clearBatch() even after the server has invalidated the statement.
                    try {
                        closeTracedResources();
                    } finally {
                        pool.invalidateObject(key, this);
                    }
                } else {
                    pool.returnObject(key, this);
                }
            } catch (final SQLException | RuntimeException e) {
                throw e;
            } catch (final Exception e) {
                throw new SQLException("Cannot close CallableStatement (return to pool failed)", e);
            }
        }
    }

    @Override
    protected void handleException(final SQLException e) throws SQLException {
        if (e instanceof BatchUpdateException) {
            batchFailed = true;
        }
        super.handleException(e);
    }

    /**
     * Passivates to prepare for return to the pool. Removes the trace associated with this CallableStatement from the
     * Connection that created it. Also closes any associated ResultSets.
     *
     * @since 2.4.0 made public, was protected in 2.3.0.
     */
    @Override
    public void passivate() throws SQLException {
        prepareToReturn();
    }

    @Override
    public void setDelegate(final Statement statement) {
        if (getDelegateInternal() != statement) {
            batchFailed = false;
        }
        super.setDelegate(statement);
    }

    @Override
    public void setLargeMaxRows(final long max) throws SQLException {
        cacheOriginalMaxRows(true);
        super.setLargeMaxRows(max);
    }

    @Override
    public void setMaxRows(final int max) throws SQLException {
        cacheOriginalMaxRows(false);
        super.setMaxRows(max);
    }

    /**
     * Sets the query timeout while retaining the original value for restoration when this statement returns to its pool.
     *
     * @param seconds the query timeout in seconds; zero means no timeout.
     * @throws SQLException Thrown if the statement is closed, the timeout is negative, or reading or changing the timeout fails.
     * @since 2.15.0
     */
    @Override
    public void setQueryTimeout(final int seconds) throws SQLException {
        setQueryTimeoutAndCacheOriginal(seconds);
    }

}
