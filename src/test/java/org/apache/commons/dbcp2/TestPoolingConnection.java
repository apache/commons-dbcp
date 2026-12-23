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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import java.sql.ResultSet;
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

    /**
     * Physical shutdown must close outstanding handles without looking up temporary keys in a closed statement pool.
     */
    @Test
    void testShutdownWithManualStatements() throws SQLException {
        try (Connection physical = TestDatabase.H2.connect();
                PoolingConnection session = new PoolingConnection(physical);
                GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool = new GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement>(session) {
                    @Override
                    public int getNumIdle(final PStmtKey key) {
                        assertFalse(isClosed(), "Statement pool already closed");
                        return super.getNumIdle(key);
                    }
                }) {
            physical.setAutoCommit(false);
            session.setStatementPool(pool);
            session.prepareStatement("SELECT 1").close();
            try (PreparedStatement active = session.prepareStatement("SELECT 2")) {
                session.close();
                assertTrue(active.isClosed());
                assertTrue(pool.isClosed());
                assertTrue(physical.isClosed());
                assertEquals(2, pool.getDestroyedCount());
            }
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

    /** Restore driver settings once even when the borrower changes them repeatedly. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testRestoreFetchSettings(final boolean callable) throws SQLException {
        final Statement driver;
        try (PreparedStatement first = callable ? connection.prepareCall("sql") : connection.prepareStatement("sql")) {
            driver = ((DelegatingStatement) first).getInnermostDelegate();
            driver.setFetchDirection(ResultSet.FETCH_FORWARD);
            driver.setMaxFieldSize(42);
            first.setFetchDirection(ResultSet.FETCH_REVERSE);
            first.setFetchDirection(ResultSet.FETCH_UNKNOWN);
            first.setMaxFieldSize(8);
            first.setMaxFieldSize(16);
        }
        try (PreparedStatement next = callable ? connection.prepareCall("sql") : connection.prepareStatement("sql")) {
            assertSame(driver, ((DelegatingStatement) next).getInnermostDelegate());
            assertEquals(ResultSet.FETCH_FORWARD, next.getFetchDirection());
            assertEquals(42, next.getMaxFieldSize());
        }
    }

    /** Cursor names and escape processing have no corresponding JDBC getters to restore the previous values. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testDiscardUnrestorableSettings(final boolean cursor) throws SQLException {
        final Statement driver;
        try (PreparedStatement first = connection.prepareStatement("sql")) {
            driver = ((DelegatingStatement) first).getInnermostDelegate();
            if (cursor) {
                first.setCursorName("borrower");
            } else {
                first.setEscapeProcessing(false);
            }
        }
        assertTrue(driver.isClosed());
        try (PreparedStatement next = connection.prepareStatement("sql")) {
            assertNotSame(driver, ((DelegatingStatement) next).getInnermostDelegate());
        }
    }

    /** An update count can precede the first cursor, even when generated keys are requested. */
    @Test
    void testCloseKeysBeforeFirstCursor() throws SQLException {
        try (BasicDataSource source = new BasicDataSource()) {
            TestDatabase.HSQLDB.configure(source, TestDatabase.HSQLDB.newUrl());
            source.setPoolPreparedStatements(true);
            try (Connection session = source.getConnection(); Statement setup = session.createStatement()) {
                setup.execute("CREATE TABLE orders (id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
                setup.execute("CREATE PROCEDURE RESULTS() MODIFIES SQL DATA DYNAMIC RESULT SETS 1 BEGIN ATOMIC "
                        + "DECLARE C1 CURSOR WITH RETURN FOR VALUES (42); INSERT INTO orders VALUES(DEFAULT); OPEN C1; END");
                try (PreparedStatement call = session.prepareStatement("CALL RESULTS()", Statement.RETURN_GENERATED_KEYS)) {
                    call.closeOnCompletion();
                    assertFalse(call.execute());
                    assertEquals(0, call.getUpdateCount());
                    call.getGeneratedKeys().close();
                    assertFalse(call.isClosed());
                    assertTrue(call.getMoreResults());
                    try (ResultSet rows = call.getResultSet()) {
                        assertTrue(rows.next());
                        assertEquals(42, rows.getInt(1));
                    }
                }
            }
        }
    }

    /** Reaching the end of an update-only execution cannot trigger completion without a dependent cursor. */
    @Test
    void testCloseOnCompletionWithoutCursor() throws SQLException {
        try (Connection driver = TestDatabase.HSQLDB.connect(); PoolingConnection pooled = new PoolingConnection(driver)) {
            pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
            try (PreparedStatement statement = pooled.prepareStatement("CREATE TABLE sample (id INTEGER)")) {
                statement.closeOnCompletion();
                assertFalse(statement.execute());
                assertEquals(0, statement.getUpdateCount());
                assertFalse(statement.getMoreResults());
                assertEquals(-1, statement.getUpdateCount());
                assertFalse(statement.isClosed());
            }
        }
    }

    /** Replacing a pooled delegate must reset the logical handle's completion policy. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void testReplaceStatementDelegate(final boolean callable, final boolean replace) throws SQLException {
        try (Connection driver = TestDatabase.H2.connect(); PoolingConnection pooled = new PoolingConnection(driver)) {
            pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
            final String sql = "SELECT 1";
            try (DelegatingPreparedStatement statement = (DelegatingPreparedStatement) (callable ? pooled.prepareCall(sql) : pooled.prepareStatement(sql));
                    Statement original = statement.getInnermostDelegate()) {
                statement.closeOnCompletion();
                if (replace) {
                    statement.setDelegate(callable ? driver.prepareCall(sql) : driver.prepareStatement(sql));
                } else {
                    statement.setDelegate(original);
                }
                assertEquals(!replace, statement.isCloseOnCompletion());
                try (ResultSet rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                }
                assertEquals(!replace, statement.isClosed());
            }
            assertEquals(0, pooled.getStatementPool().getNumActive());
        }
    }

    /** A driver can support a statement setting without exposing its original value. */
    @ParameterizedTest
    @ValueSource(strings = {"size", "direction", "field"})
    void testUnavailableStatementSetting(final String setting) throws SQLException {
        try (Connection driver = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) throws SQLException {
                return new DelegatingPreparedStatement(this, super.prepareStatement(sql)) {
                    @Override
                    public int getFetchDirection() throws SQLException {
                        throw new SQLFeatureNotSupportedException();
                    }

                    @Override
                    public int getFetchSize() throws SQLException {
                        throw new SQLException("Unavailable fetch size", "0A000");
                    }

                    @Override
                    public int getMaxFieldSize() throws SQLException {
                        throw new SQLFeatureNotSupportedException();
                    }
                };
            }
        }; PoolingConnection pooled = new PoolingConnection(driver)) {
            pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
            final Statement physical;
            try (PreparedStatement statement = pooled.prepareStatement("SELECT 1")) {
                physical = ((DelegatingStatement) statement).getInnermostDelegate();
                if ("size".equals(setting)) {
                    statement.setFetchSize(10);
                    assertEquals(10, physical.getFetchSize());
                } else if ("direction".equals(setting)) {
                    statement.setFetchDirection(ResultSet.FETCH_FORWARD);
                } else {
                    statement.setMaxFieldSize(100);
                }
                try (ResultSet rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                }
            }
            assertTrue(physical.isClosed());
            assertEquals(0, pooled.getStatementPool().getNumIdle());
            assertEquals(0, pooled.getStatementPool().getNumActive());
        }
    }

    /** Closing a cursor must not discard the next cursor in a stored procedure's result sequence. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCloseOnCompletionMultipleResults(final boolean prepared) throws SQLException {
        try (BasicDataSource source = new BasicDataSource()) {
            TestDatabase.HSQLDB.configure(source, TestDatabase.HSQLDB.newUrl());
            source.setPoolPreparedStatements(true);
            try (Connection session = source.getConnection(); Statement setup = session.createStatement()) {
                setup.execute("CREATE PROCEDURE TWO_RESULTS() READS SQL DATA DYNAMIC RESULT SETS 2 BEGIN ATOMIC "
                        + "DECLARE C1 CURSOR WITH RETURN FOR VALUES (101); DECLARE C2 CURSOR WITH RETURN FOR VALUES (202); "
                        + "OPEN C1; OPEN C2; END");
                final String sql = "CALL TWO_RESULTS()";
                try (Statement call = prepared ? session.prepareStatement(sql) : session.createStatement()) {
                    call.closeOnCompletion();
                    if (!(prepared ? ((PreparedStatement) call).execute() : call.execute(sql))) {
                        assertTrue(call.getMoreResults());
                    }
                    try (ResultSet rows = call.getResultSet()) {
                        assertTrue(rows.next());
                        assertEquals(101, rows.getInt(1));
                    }
                    assertFalse(call.isClosed());
                    assertTrue(call.getMoreResults());
                    try (ResultSet rows = call.getResultSet()) {
                        assertTrue(rows.next());
                        assertEquals(202, rows.getInt(1));
                    }
                    if (!call.isClosed()) {
                        assertFalse(call.getMoreResults());
                    }
                    assertTrue(call.isClosed());
                }
            }
        }
    }

    /** Reusing a physical statement must not reactivate a closed logical statement. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testClosedHandleAfterReborrow(final boolean callable) throws SQLException {
        final PreparedStatement first = callable ? connection.prepareCall("sql") : connection.prepareStatement("sql");
        final Statement driver = ((DelegatingStatement) first).getInnermostDelegate();
        first.close();
        try (PreparedStatement next = callable ? connection.prepareCall("sql") : connection.prepareStatement("sql")) {
            assertSame(driver, ((DelegatingStatement) next).getInnermostDelegate());
            assertNotSame(first, next);
            assertTrue(first.isClosed());
            assertThrows(SQLException.class, () -> first.setInt(1, 13));
            first.close();
            assertFalse(next.isClosed());
            assertEquals(1, connection.getStatementPool().getNumActive());
        }
    }

    /** Advancing past an update count must leave the generated keys available until their own cursor closes. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCloseAllResultsWithGeneratedKeys(final boolean closeOnCompletion) throws SQLException {
        try (BasicDataSource source = new BasicDataSource()) {
            TestDatabase.HSQLDB.configure(source, TestDatabase.HSQLDB.newUrl());
            source.setPoolPreparedStatements(true);
            try (Connection session = source.getConnection(); Statement setup = session.createStatement()) {
                setup.execute("CREATE TABLE orders (id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
                try (PreparedStatement insert = session.prepareStatement("INSERT INTO orders VALUES(DEFAULT)", Statement.RETURN_GENERATED_KEYS)) {
                    if (closeOnCompletion) {
                        insert.closeOnCompletion();
                    }
                    assertFalse(insert.execute());
                    assertEquals(1, insert.getUpdateCount());
                    try (ResultSet keys = insert.getGeneratedKeys()) {
                        assertFalse(insert.getMoreResults(Statement.CLOSE_ALL_RESULTS));
                        assertFalse(insert.isClosed());
                        assertFalse(keys.isClosed());
                        assertTrue(keys.next());
                        assertEquals(0, keys.getInt(1));
                    }
                    assertEquals(closeOnCompletion, insert.isClosed());
                }
            }
        }
    }

    /** An intervening update count leaves a retained cursor open until the next applicable disposition. */
    @ParameterizedTest
    @CsvSource({"false, large", "true, large", "false, plain", "true, plain", "false, typed", "true, typed"})
    void testCloseAllResultsDuringUpdateCount(final boolean closeOnCompletion, final String support) throws SQLException {
        try (DelegatingConnection<Connection> session = new DelegatingConnection<>(TestDatabase.HSQLDB.connect());
                Statement driver = new DelegatingStatement(session, session.createStatement()) {
                    private int position;

                    @Override
                    public boolean getMoreResults(final int current) {
                        position++;
                        return false;
                    }

                    @Override
                    public long getLargeUpdateCount() throws SQLException {
                        if ("plain".equals(support)) {
                            throw new SQLException("Large counts unavailable", "0A000");
                        }
                        if ("typed".equals(support)) {
                            throw new SQLFeatureNotSupportedException();
                        }
                        return getUpdateCount();
                    }

                    @Override
                    public int getUpdateCount() {
                        return position == 1 ? 1 : -1;
                    }
                };
                Statement statement = new DelegatingStatement(session, driver)) {
            if (closeOnCompletion) {
                statement.closeOnCompletion();
            }
            try (ResultSet rows = statement.executeQuery("VALUES 42")) {
                assertFalse(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT));
                assertEquals(1, statement.getUpdateCount());
                assertFalse(statement.getMoreResults(Statement.CLOSE_ALL_RESULTS));
                assertFalse(rows.isClosed());
                assertTrue(rows.next());
                assertEquals(42, rows.getInt(1));
                assertEquals(-1, statement.getUpdateCount());
                assertFalse(statement.getMoreResults(Statement.CLOSE_ALL_RESULTS));
                assertTrue(rows.isClosed());
            }
            assertEquals(closeOnCompletion, statement.isClosed());
        }
    }

    /** Closing all retained cursors after the last result releases the statement pool slot. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCloseAllRetainedResults(final boolean query) throws SQLException {
        try (BasicDataSource source = new BasicDataSource()) {
            TestDatabase.HSQLDB.configure(source, TestDatabase.HSQLDB.newUrl());
            source.setPoolPreparedStatements(true);
            source.setMaxOpenPreparedStatements(1);
            try (Connection session = source.getConnection(); PreparedStatement first = session.prepareStatement("VALUES 42")) {
                first.closeOnCompletion();
                final ResultSet rows;
                if (query) {
                    rows = first.executeQuery();
                } else {
                    assertTrue(first.execute());
                    rows = first.getResultSet();
                }
                assertFalse(first.getMoreResults(Statement.KEEP_CURRENT_RESULT));
                assertEquals(-1, first.getUpdateCount());
                assertFalse(rows.isClosed());
                assertFalse(first.isClosed());
                assertFalse(first.getMoreResults(Statement.CLOSE_ALL_RESULTS));
                assertTrue(rows.isClosed());
                assertTrue(first.isClosed());
                try (PreparedStatement next = session.prepareStatement("VALUES 42")) {
                    assertFalse(next.isClosed());
                }
            }
        }
    }
}
