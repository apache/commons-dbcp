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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.BatchUpdateException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;

import org.apache.commons.pool2.impl.GenericKeyedObjectPool;
import org.apache.commons.pool2.impl.GenericKeyedObjectPoolConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

public class TestPoolingConnection {

    private PoolingConnection connection;

    @SuppressWarnings("resource") // Resources closed in @AfterEach method.
    @BeforeEach
    public void setUp() throws Exception {
        connection = new PoolingConnection(new TesterConnection("test", "test"));
        final GenericKeyedObjectPoolConfig<DelegatingPreparedStatement> config = new GenericKeyedObjectPoolConfig<>();
        config.setMaxTotalPerKey(-1);
        config.setBlockWhenExhausted(false);
        config.setMaxWait(Duration.ZERO);
        config.setMaxIdlePerKey(1);
        config.setMaxTotal(1);
        connection.setStatementPool(new GenericKeyedObjectPool<>(connection, config));
    }

    @AfterEach
    public void tearDown() throws Exception {
        connection.close();
        connection = null;
    }

    /** A failed callable batch can leave a server statement unusable even when clearing the batch succeeds. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testDiscardAfterCallableBatchFailure(final boolean large) throws Exception {
        final Connection driver = mock(Connection.class);
        final CallableStatement failed = mock(CallableStatement.class);
        final CallableStatement replacement = mock(CallableStatement.class);
        when(driver.prepareCall("sql")).thenReturn(failed, replacement);
        final BatchUpdateException failure = new BatchUpdateException("Duplicate key", "23000", 1062, new int[] {Statement.EXECUTE_FAILED});
        when(failed.executeBatch()).thenThrow(failure);
        when(failed.executeLargeBatch()).thenThrow(failure);
        try (PoolingConnection wrapper = new PoolingConnection(driver);
                GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool = new GenericKeyedObjectPool<>(wrapper)) {
            wrapper.setStatementPool(pool);
            pool.setMaxTotal(1);
            try (CallableStatement borrowed = wrapper.prepareCall("sql")) {
                borrowed.addBatch();
                assertSame(failure, assertThrows(BatchUpdateException.class, large ? borrowed::executeLargeBatch : borrowed::executeBatch));
                borrowed.clearBatch();
            }
            assertEquals(0, pool.getNumIdle());
            assertEquals(0, pool.getNumActive());
            verify(failed).close();
            try (CallableStatement next = wrapper.prepareCall("sql")) {
                assertSame(replacement, ((DelegatingStatement) next).getInnermostDelegate());
            }
            assertEquals(1, pool.getNumIdle());
        }
    }

    /** A failed cleanup must destroy the statement instead of putting it back in the idle pool. */
    @ParameterizedTest
    @CsvSource({"true, batch", "false, batch", "true, rows", "false, rows", "true, large", "false, large"})
    void testDiscardOnResetFailure(final boolean callable, final String change) throws Exception {
        final Connection driver = mock(Connection.class);
        final CallableStatement statement = mock(CallableStatement.class);
        when(driver.prepareStatement("sql")).thenReturn(statement);
        when(driver.prepareCall("sql")).thenReturn(statement);
        try (PoolingConnection wrapper = new PoolingConnection(driver);
                GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool = new GenericKeyedObjectPool<>(wrapper)) {
            wrapper.setStatementPool(pool);
            try (PreparedStatement borrowed = callable ? wrapper.prepareCall("sql") : wrapper.prepareStatement("sql")) {
                final SQLException failure = new SQLException("Reset failed");
                switch (change) {
                case "batch":
                    borrowed.addBatch();
                    doThrow(failure).when(statement).clearBatch();
                    break;
                case "rows":
                    borrowed.setMaxRows(1);
                    doThrow(failure).when(statement).setMaxRows(0);
                    break;
                case "large":
                    borrowed.setLargeMaxRows(1);
                    doThrow(failure).when(statement).setLargeMaxRows(0);
                    break;
                default:
                    throw new IllegalArgumentException(change);
                }
            }
            assertEquals(0, pool.getNumIdle());
            verify(statement).close();
        }
    }

    /** The first change must preserve the original limit even when the driver's narrowing conversion yields a positive int. */
    @ParameterizedTest
    @CsvSource({"true, true, 2147483689", "true, false, 12", "false, true, 2147483689", "false, false, 12",
        "true, false, 4294967303", "false, false, 4294967303"})
    void testOriginalRowLimit(final boolean callable, final boolean large, final long original) throws Exception {
        final Statement driver;
        try (PreparedStatement borrowed = callable ? connection.prepareCall("sql") : connection.prepareStatement("sql")) {
            driver = ((DelegatingStatement) borrowed).getInnermostDelegate();
            driver.setLargeMaxRows(original);
            if (large) {
                borrowed.setLargeMaxRows(2);
                borrowed.setMaxRows(3);
            } else {
                borrowed.setMaxRows(2);
                borrowed.setLargeMaxRows(3);
            }
        }
        try (PreparedStatement next = callable ? connection.prepareCall("sql") : connection.prepareStatement("sql")) {
            assertSame(driver, ((DelegatingStatement) next).getInnermostDelegate());
            assertEquals(original, next.getLargeMaxRows());
        }
    }

    /** Ordinary row limits must not depend on optional large-update support or force a batch clear. */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testOrdinaryLimitOnly(final boolean callable, final boolean unsupported) throws Exception {
        final Connection driver = mock(Connection.class);
        final CallableStatement statement = mock(CallableStatement.class);
        when(driver.prepareStatement("sql")).thenReturn(statement);
        when(driver.prepareCall("sql")).thenReturn(statement);
        when(statement.getMaxRows()).thenReturn(7);
        if (unsupported) {
            when(statement.getLargeMaxRows()).thenThrow(new SQLFeatureNotSupportedException());
        }
        try (PoolingConnection wrapper = new PoolingConnection(driver);
                GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool = new GenericKeyedObjectPool<>(wrapper)) {
            wrapper.setStatementPool(pool);
            try (PreparedStatement borrowed = callable ? wrapper.prepareCall("sql") : wrapper.prepareStatement("sql")) {
                borrowed.setMaxRows(2);
                borrowed.setMaxRows(3);
            }
            verify(statement).getMaxRows();
            verify(statement).setMaxRows(7);
            verify(statement, never()).setLargeMaxRows(anyLong());
            verify(statement, never()).clearBatch();
        }
    }

    @Test
    void testPrepareCall() throws Exception {
        final String sql = "select 'a' from dual";
        try (final DelegatingCallableStatement statement = (DelegatingCallableStatement) connection.prepareCall(sql)) {
            final TesterCallableStatement testStatement = (TesterCallableStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
        }
    }

    @Test
    void testPrepareCallWithResultSetConcurrency() throws Exception {
        final String sql = "select 'a' from dual";
        final int resultSetType = 0;
        final int resultSetConcurrency = 0;
        try (final DelegatingCallableStatement statement = (DelegatingCallableStatement) connection.prepareCall(sql, resultSetType, resultSetConcurrency)) {
            final TesterCallableStatement testStatement = (TesterCallableStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertEquals(resultSetType, testStatement.getResultSetType());
            assertEquals(resultSetConcurrency, testStatement.getResultSetConcurrency());
        }
    }

    @Test
    void testPrepareCallWithResultSetHoldability() throws Exception {
        final String sql = "select 'a' from dual";
        final int resultSetType = 0;
        final int resultSetConcurrency = 0;
        final int resultSetHoldability = 0;
        try (final DelegatingCallableStatement statement = (DelegatingCallableStatement) connection.prepareCall(sql, resultSetType, resultSetConcurrency,
            resultSetHoldability)) {
            final TesterCallableStatement testStatement = (TesterCallableStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertEquals(resultSetType, testStatement.getResultSetType());
            assertEquals(resultSetConcurrency, testStatement.getResultSetConcurrency());
            assertEquals(resultSetHoldability, testStatement.getResultSetHoldability());
        }
    }

    @Test
    void testPrepareStatement() throws Exception {
        final String sql = "select 'a' from dual";
        try (final DelegatingPreparedStatement statement = (DelegatingPreparedStatement) connection.prepareStatement(sql)) {
            final TesterPreparedStatement testStatement = (TesterPreparedStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
        }
    }

    @Test
    void testPrepareStatementWithAutoGeneratedKeys() throws Exception {
        final String sql = "select 'a' from dual";
        final int autoGeneratedKeys = 0;
        try (final DelegatingPreparedStatement statement = (DelegatingPreparedStatement) connection.prepareStatement(sql, autoGeneratedKeys)) {
            final TesterPreparedStatement testStatement = (TesterPreparedStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertEquals(autoGeneratedKeys, testStatement.getAutoGeneratedKeys());
        }
    }

    @Test
    void testPrepareStatementWithColumnIndexes() throws Exception {
        final String sql = "select 'a' from dual";
        final int[] columnIndexes = {1};
        try (final DelegatingPreparedStatement statement = (DelegatingPreparedStatement) connection.prepareStatement(sql, columnIndexes)) {
            final TesterPreparedStatement testStatement = (TesterPreparedStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertArrayEquals(columnIndexes, testStatement.getColumnIndexes());
        }
    }

    @Test
    void testPrepareStatementWithColumnNames() throws Exception {
        final String sql = "select 'a' from dual";
        final String[] columnNames = {"columnName1"};
        try (final DelegatingPreparedStatement statement = (DelegatingPreparedStatement) connection.prepareStatement(sql, columnNames)) {
            final TesterPreparedStatement testStatement = (TesterPreparedStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertArrayEquals(columnNames, testStatement.getColumnNames());
        }
    }

    @Test
    void testPrepareStatementWithResultSetConcurrency() throws Exception {
        final String sql = "select 'a' from dual";
        final int resultSetType = 0;
        final int resultSetConcurrency = 0;
        try (
            final DelegatingPreparedStatement statement = (DelegatingPreparedStatement) connection.prepareStatement(sql, resultSetType, resultSetConcurrency)) {
            final TesterPreparedStatement testStatement = (TesterPreparedStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertEquals(resultSetType, testStatement.getResultSetType());
            assertEquals(resultSetConcurrency, testStatement.getResultSetConcurrency());
        }
    }

    @Test
    void testPrepareStatementWithResultSetHoldability() throws Exception {
        final String sql = "select 'a' from dual";
        final int resultSetType = 0;
        final int resultSetConcurrency = 0;
        final int resultSetHoldability = 0;
        try (final DelegatingPreparedStatement statement = (DelegatingPreparedStatement) connection.prepareStatement(sql, resultSetType, resultSetConcurrency,
            resultSetHoldability)) {
            final TesterPreparedStatement testStatement = (TesterPreparedStatement) statement.getInnermostDelegate();
            // assert
            assertEquals(sql, testStatement.getSql());
            assertEquals(resultSetType, testStatement.getResultSetType());
            assertEquals(resultSetConcurrency, testStatement.getResultSetConcurrency());
            assertEquals(resultSetHoldability, testStatement.getResultSetHoldability());
        }
    }

    /**
     * Tests DBCP-596 PoolingConnection.toString() causes StackOverflowError.
     */
    @Test
    void testToStringStackOverflow() throws SQLException {
        // Also tests a possible NullPointerException in PoolingConnection.close()
        try (PoolingConnection conn = new PoolingConnection(null)) {
            final GenericKeyedObjectPoolConfig<DelegatingPreparedStatement> config = new GenericKeyedObjectPoolConfig<>();
            try (GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> stmtPool = new GenericKeyedObjectPool<>(conn, config)) {
                conn.setStatementPool(stmtPool);
            }
            conn.toString();
        }
    }
}
