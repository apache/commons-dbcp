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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.BatchUpdateException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;

import javax.sql.DataSource;
import javax.sql.PooledConnection;

import org.apache.commons.dbcp2.cpdsadapter.DriverAdapterCPDS;
import org.apache.commons.dbcp2.datasources.SharedPoolDataSource;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks the effects of pooled statement and schema state on successive borrowers of one embedded session. */
@ParameterizedClass
@EnumSource(value = TestDatabase.class, names = {"H2", "HSQLDB"})
class TestPooledStatementState {

    /** Embedded engine for the current invocation. */
    @Parameter
    private TestDatabase database;

    /** Creates a pool that reuses one physical connection. */
    private BasicDataSource createPool() {
        final BasicDataSource pool = new BasicDataSource();
        database.configure(pool, database.newUrl());
        pool.setMaxTotal(1);
        pool.setPoolPreparedStatements(true);
        return pool;
    }

    /** Sets up identically named tables with distinct data in two schemas. */
    private void createSchemas(final Statement setup) throws SQLException {
        setup.execute(database == TestDatabase.H2 ? "CREATE SCHEMA OTHER" : "CREATE SCHEMA OTHER AUTHORIZATION DBA");
        setup.execute("CREATE TABLE PUBLIC.sample (marker INTEGER)");
        setup.execute("INSERT INTO PUBLIC.sample VALUES (1)");
        setup.execute("CREATE TABLE OTHER.sample (marker INTEGER)");
        setup.execute("INSERT INTO OTHER.sample VALUES (2)");
    }

    /** Reads the marker from the schema actually used to prepare the statement. */
    private int readMarker(final Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT marker FROM sample"); ResultSet rows = statement.executeQuery()) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    /** A batch queued by one borrower must not run when a later borrower executes the same call. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCallableBatch(final boolean closeStatement) throws SQLException {
        try (BasicDataSource pool = createPool()) {
            final String call = database == TestDatabase.HSQLDB ? "{call add_order(?)}" : "INSERT INTO orders VALUES (?)";
            try (Connection first = pool.getConnection()) {
                try (Statement setup = first.createStatement()) {
                    setup.execute("CREATE TABLE orders (id INTEGER)");
                    if (database == TestDatabase.HSQLDB) {
                        setup.execute("CREATE PROCEDURE add_order(IN n INT) MODIFIES SQL DATA INSERT INTO orders VALUES (n)");
                    }
                }
                final CallableStatement statement = first.prepareCall(call);
                statement.setInt(1, 11);
                statement.addBatch();
                if (closeStatement) {
                    statement.close();
                }
            }
            try (Connection second = pool.getConnection(); CallableStatement statement = second.prepareCall(call)) {
                statement.setInt(1, 22);
                statement.addBatch();
                statement.executeBatch();
                try (Statement query = second.createStatement(); ResultSet rows = query.executeQuery("SELECT id FROM orders ORDER BY id")) {
                    assertTrue(rows.next());
                    assertEquals(22, rows.getInt(1));
                    assertFalse(rows.next());
                }
            }
        }
    }

    /** DriverAdapterCPDS must clean up pending batches and row limits when the logical connection closes. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCpdsStatementReuse(final boolean callable) throws Exception {
        final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
        database.configure(adapter, database.newUrl());
        adapter.setPoolPreparedStatements(true);
        final PooledConnection pooled = adapter.getPooledConnection();
        final String sql = "INSERT INTO orders VALUES (?)";
        try {
            try (Connection first = pooled.getConnection(); Statement setup = first.createStatement()) {
                setup.execute("CREATE TABLE orders (id INTEGER)");
                final PreparedStatement statement = callable ? first.prepareCall(sql) : first.prepareStatement(sql);
                statement.setMaxRows(1);
                statement.setInt(1, 11);
                statement.addBatch();
            }
            try (Connection second = pooled.getConnection();
                    PreparedStatement statement = callable ? second.prepareCall(sql) : second.prepareStatement(sql)) {
                assertEquals(0, statement.getMaxRows());
                statement.setInt(1, 22);
                statement.addBatch();
                assertEquals(1, statement.executeBatch().length);
            }
        } finally {
            pooled.close();
        }
    }

    /** A SQL schema change must not leave a cached schema name or a statement keyed to the wrong schema. */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testDefaultSchemaAfterSqlChange(final boolean cacheState, final boolean poolStatements) throws SQLException {
        try (BasicDataSource pool = createPool()) {
            pool.setCacheState(cacheState);
            pool.setPoolPreparedStatements(poolStatements);
            pool.setDefaultSchema("PUBLIC");
            try (Connection first = pool.getConnection(); Statement setup = first.createStatement()) {
                createSchemas(setup);
                assertEquals(1, readMarker(first));
                setup.execute("SET SCHEMA OTHER");
                assertEquals(2, readMarker(first));
            }
            try (Connection second = pool.getConnection()) {
                assertEquals("PUBLIC", second.getSchema());
                assertEquals(1, readMarker(second));
            }
        }
    }

    /** The ordinary getter can report zero for an existing row limit above Integer.MAX_VALUE. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testLargeDriverLimitBeforeSetMaxRows(final boolean callable) throws SQLException {
        try (BasicDataSource pool = createPool()) {
            pool.setAccessToUnderlyingConnectionAllowed(true);
            final String sql = database.select(1);
            final Statement driver;
            final long original;
            try (Connection first = pool.getConnection();
                    PreparedStatement statement = callable ? first.prepareCall(sql) : first.prepareStatement(sql)) {
                driver = ((DelegatingStatement) statement).getInnermostDelegate();
                driver.setLargeMaxRows(Integer.MAX_VALUE + 1L);
                // HSQLDB caps the value at Integer.MAX_VALUE, while H2 retains the full limit.
                original = driver.getLargeMaxRows();
                assertTrue(original >= Integer.MAX_VALUE);
                statement.setMaxRows(1);
            }
            try (Connection second = pool.getConnection();
                    PreparedStatement statement = callable ? second.prepareCall(sql) : second.prepareStatement(sql)) {
                assertSame(driver, ((DelegatingStatement) statement).getInnermostDelegate());
                assertEquals(original, statement.getLargeMaxRows());
            }
        }
    }

    /** A result which has never been wrapped is still owned by the logical statement. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testUnclaimedResult(final boolean adapter) throws Exception {
        final String sql = database.selectParameter();
        try (BasicDataSource basic = createPool(); SharedPoolDataSource shared = new SharedPoolDataSource()) {
            final DriverAdapterCPDS cpds = new DriverAdapterCPDS();
            database.configure(cpds, database.newUrl());
            cpds.setPoolPreparedStatements(true);
            shared.setConnectionPoolDataSource(cpds);
            shared.setMaxTotal(1);
            final DataSource pool = adapter ? shared : basic;
            try (Connection first = pool.getConnection(); PreparedStatement statement = first.prepareStatement(sql)) {
                statement.setInt(1, 42);
                assertTrue(statement.execute());
            }
            try (Connection second = pool.getConnection(); PreparedStatement statement = second.prepareStatement(sql)) {
                assertNull(statement.getResultSet());
                assertFalse(statement.getMoreResults());
                statement.setInt(1, 73);
                assertTrue(statement.execute());
                try (ResultSet rows = statement.getResultSet()) {
                    assertTrue(rows.next());
                    assertEquals(73, rows.getInt(1));
                }
            }
        }
    }

    /** A reused insert must expose neither the last update count nor the last borrower's generated keys. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testKeysAndCountsBeforeExecution(final boolean readKeys) throws SQLException {
        final String sql = "INSERT INTO orders VALUES (DEFAULT)";
        try (BasicDataSource pool = createPool()) {
            try (Connection first = pool.getConnection(); Statement setup = first.createStatement()) {
                setup.execute("CREATE TABLE orders (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
                try (PreparedStatement statement = first.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    assertEquals(1, statement.executeUpdate());
                    if (readKeys) {
                        try (ResultSet keys = statement.getGeneratedKeys()) {
                            assertTrue(keys.next());
                        }
                    }
                }
            }
            try (Connection second = pool.getConnection(); PreparedStatement statement = second.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                assertEquals(-1, statement.getUpdateCount());
                assertEquals(-1, statement.getLargeUpdateCount());
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    assertSame(statement, keys.getStatement());
                    assertFalse(keys.isClosed());
                    assertFalse(keys.next());
                }
                assertEquals(1, statement.executeUpdate());
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    assertTrue(keys.next());
                    assertFalse(keys.next());
                }
            }
        }
    }

    /** An unconfigured schema must reflect SQL changes on the same handle and after reuse. */
    @Test
    void testSchemaAfterSqlChangeWithoutDefault() throws SQLException {
        try (BasicDataSource pool = createPool()) {
            try (Connection first = pool.getConnection(); Statement setup = first.createStatement()) {
                setup.execute(database == TestDatabase.H2 ? "CREATE SCHEMA OTHER" : "CREATE SCHEMA OTHER AUTHORIZATION DBA");
                assertEquals("PUBLIC", first.getSchema());
                setup.execute("SET SCHEMA OTHER");
                assertEquals("OTHER", first.getSchema());
                setup.execute("SET SCHEMA PUBLIC");
            }
            try (Connection second = pool.getConnection()) {
                assertEquals("PUBLIC", second.getSchema());
            }
        }
    }

    /** Changes to fetch settings must be scoped to one logical statement. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testFetchSettings(final boolean callable) throws SQLException {
        final String sql = database.select(1);
        try (BasicDataSource pool = createPool(); Connection connection = pool.getConnection()) {
            final int original;
            try (PreparedStatement first = callable ? connection.prepareCall(sql) : connection.prepareStatement(sql)) {
                original = first.getFetchSize();
                first.setFetchSize(39);
                first.setFetchSize(23);
            }
            try (PreparedStatement second = callable ? connection.prepareCall(sql) : connection.prepareStatement(sql)) {
                assertEquals(original, second.getFetchSize());
            }
        }
    }

    /** An automatically closed statement must release its slot even without an explicit close. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testCloseOnCompletion(final boolean execute) throws SQLException {
        final String sql = database.select(1);
        try (BasicDataSource pool = createPool()) {
            pool.setMaxOpenPreparedStatements(1);
            try (Connection connection = pool.getConnection(); PreparedStatement first = connection.prepareStatement(sql)) {
                first.closeOnCompletion();
                if (execute) {
                    first.executeQuery().close();
                } else {
                    first.close();
                }
                assertTrue(first.isClosed());
                assertThrows(SQLException.class, first::getConnection);
                try (PreparedStatement second = connection.prepareStatement(sql)) {
                    assertFalse(second.isCloseOnCompletion());
                    first.close();
                    assertFalse(second.isClosed());
                }
            }
        }
    }

    /** A physical statement can still report its last update count when reactivated. */
    @Test
    void testUpdateCountsOnReusedStatement() throws SQLException {
        try (BasicDataSource pool = createPool()) {
            pool.setAccessToUnderlyingConnectionAllowed(true);
            try (Connection connection = pool.getConnection(); Statement setup = connection.createStatement()) {
                setup.execute("CREATE TABLE updates (id INT)");
                final String sql = "INSERT INTO updates VALUES (1)";
                final Statement driver;
                try (PreparedStatement first = connection.prepareStatement(sql)) {
                    driver = ((DelegatingStatement) first).getInnermostDelegate();
                    assertEquals(1, first.executeUpdate());
                    assertEquals(1, first.getUpdateCount());
                }
                try (PreparedStatement next = connection.prepareStatement(sql)) {
                    assertSame(driver, ((DelegatingStatement) next).getInnermostDelegate());
                    assertEquals(-1, next.getUpdateCount());
                    assertEquals(-1, next.getLargeUpdateCount());
                    assertFalse(next.getMoreResults(Statement.CLOSE_CURRENT_RESULT));
                    assertEquals(1, next.executeUpdate());
                }
            }
        }
    }

    /** Advancing past the final result must release even a cursor that the caller never requested. */
    @ParameterizedTest
    @CsvSource({"query, true", "query, false", "claimed, true", "claimed, false", "unclaimed, true", "unclaimed, false"})
    void testImplicitCompletion(final String mode, final boolean useDefault) throws SQLException {
        try (BasicDataSource source = createPool()) {
            source.setMaxOpenPreparedStatements(1);
            final String sql = database.select(1);
            try (Connection connection = source.getConnection(); PreparedStatement first = connection.prepareStatement(sql)) {
                first.closeOnCompletion();
                final ResultSet rows;
                if ("query".equals(mode)) {
                    rows = first.executeQuery();
                } else {
                    assertTrue(first.execute());
                    rows = "claimed".equals(mode) ? first.getResultSet() : null;
                }
                assertFalse(useDefault ? first.getMoreResults() : first.getMoreResults(Statement.CLOSE_CURRENT_RESULT));
                if (rows != null) {
                    assertTrue(rows.isClosed());
                }
                assertTrue(first.isClosed());
                assertThrows(SQLException.class, first::getUpdateCount);
                assertThrows(SQLException.class, first::getLargeUpdateCount);
                try (PreparedStatement next = connection.prepareStatement(sql)) {
                    assertFalse(next.isClosed());
                }
            }
        }
    }

    /** Repeated close of a previous execution's result must have no effect on the current result. */
    @Test
    void testCloseSupersededResult() throws SQLException {
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            final ResultSet first = statement.executeQuery(database.select(1));
            assertTrue(statement.execute(database.select(2)));
            assertTrue(first.isClosed());
            statement.closeOnCompletion();
            first.close();
            assertFalse(statement.isClosed());
            try (ResultSet second = statement.getResultSet()) {
                assertTrue(second.next());
                assertEquals(2, second.getInt(1));
            }
        }
    }

    /** Empty generated keys belong to the statement and must close on execution, explicit close, or statement close. */
    @Test
    void testEmptyKeysLifecycle() throws SQLException {
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection();
                PreparedStatement statement = connection.prepareStatement(database.select(1), Statement.RETURN_GENERATED_KEYS)) {
            final ResultSet first = statement.getGeneratedKeys();
            assertNotNull(first.getMetaData());
            assertEquals(0, first.getMetaData().getColumnCount());
            assertFalse(first.isFirst());
            assertFalse(first.isLast());
            assertFalse(first.next());
            assertEquals(0, first.getRow());
            assertFalse(first.isFirst());
            assertFalse(first.isLast());
            assertEquals(statement.getResultSetHoldability(), first.getHoldability());
            assertEquals(ResultSet.TYPE_FORWARD_ONLY, first.getType());
            assertEquals(ResultSet.CONCUR_READ_ONLY, first.getConcurrency());
            assertNull(first.getWarnings());
            first.close();
            assertTrue(first.isClosed());
            assertThrows(SQLException.class, first::next);
            assertThrows(SQLException.class, first::isFirst);
            assertThrows(SQLException.class, first::isLast);
            assertThrows(SQLException.class, first::getHoldability);
            final ResultSet second = statement.getGeneratedKeys();
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(second.isClosed());
                assertThrows(SQLException.class, second::getStatement);
                assertThrows(SQLException.class, second::next);
                assertTrue(rows.next());
            }
        }
    }

    /** An idle pooled statement must still check arguments and driver support. */
    @Test
    void testMoreResultsBeforeExecution() throws SQLException {
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection();
                PreparedStatement statement = connection.prepareStatement(database.select(1))) {
            assertThrows(SQLException.class, () -> statement.getMoreResults(-4));
            assertFalse(statement.getMoreResults(Statement.CLOSE_CURRENT_RESULT));
            for (final int mode : new int[] {Statement.KEEP_CURRENT_RESULT, Statement.CLOSE_ALL_RESULTS}) {
                if (connection.getMetaData().supportsMultipleOpenResults()) {
                    assertFalse(statement.getMoreResults(mode));
                } else {
                    assertThrows(SQLFeatureNotSupportedException.class, () -> statement.getMoreResults(mode));
                }
            }
            assertTrue(statement.execute());
        }
    }

    /** The driver must see the new execution before an explicit cursor close can trigger automatic statement closure. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testReexecuteWithCloseOnCompletion(final boolean prepared) throws SQLException {
        final String sql = database.select(42);
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection();
                Statement statement = prepared ? connection.prepareStatement(sql) : connection.createStatement()) {
            checkReexecution(statement, sql);
            // HSQLDB's CallableStatement does not implement closeOnCompletion.
            if (prepared && database == TestDatabase.H2) {
                try (CallableStatement call = connection.prepareCall(sql)) {
                    checkReexecution(call, sql);
                }
            }
        }
    }

    private void checkReexecution(final Statement statement, final String sql) throws SQLException {
        statement.closeOnCompletion();
        final ResultSet first = statement instanceof PreparedStatement ? ((PreparedStatement) statement).executeQuery() : statement.executeQuery(sql);
        try (ResultSet second = statement instanceof PreparedStatement ? ((PreparedStatement) statement).executeQuery() : statement.executeQuery(sql)) {
            assertTrue(first.isClosed());
            first.close();
            assertFalse(statement.isClosed());
            assertTrue(second.next());
            assertEquals(42, second.getInt(1));
        }
        assertTrue(statement.isClosed());
    }

    /** A disconnected generated-keys cursor must reject operations after every form of closure. */
    @ParameterizedTest
    @ValueSource(strings = {"explicit", "execute", "statement"})
    void testClosedEmptyKeys(final String via) throws SQLException {
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection();
                PreparedStatement statement = connection.prepareStatement(database.select(1))) {
            final ResultSet keys = statement.getGeneratedKeys();
            final ResultSetMetaData metadata = keys.getMetaData();
            if ("execute".equals(via)) {
                statement.executeQuery().close();
            } else if ("statement".equals(via)) {
                statement.close();
            } else {
                keys.close();
            }
            assertTrue(keys.isClosed());
            keys.close();
            assertEquals(0, metadata.getColumnCount());
            assertThrows(SQLException.class, keys::getRow);
            assertThrows(SQLException.class, keys::getType);
            assertThrows(SQLException.class, keys::getWarnings);
            assertThrows(SQLException.class, keys::getMetaData);
            assertThrows(SQLException.class, keys::isBeforeFirst);
            assertThrows(SQLException.class, keys::beforeFirst);
            assertThrows(SQLException.class, keys::clearWarnings);
            assertThrows(SQLException.class, keys::moveToInsertRow);
            assertThrows(SQLException.class, () -> keys.getObject(1, Integer.class));
        }
    }

    /** Rejected dispositions leave the current cursor available to the caller. */
    @ParameterizedTest
    @ValueSource(ints = {Statement.KEEP_CURRENT_RESULT, Statement.CLOSE_ALL_RESULTS})
    void testMoreResultsAfterExecution(final int mode) throws SQLException {
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection();
                PreparedStatement statement = connection.prepareStatement(database.select(42))) {
            assertTrue(statement.execute());
            try (ResultSet rows = statement.getResultSet()) {
                assertThrows(SQLException.class, () -> statement.getMoreResults(-4));
                if (connection.getMetaData().supportsMultipleOpenResults()) {
                    assertFalse(statement.getMoreResults(mode));
                    assertEquals(mode == Statement.CLOSE_ALL_RESULTS, rows.isClosed());
                } else {
                    assertThrows(SQLFeatureNotSupportedException.class, () -> statement.getMoreResults(mode));
                    assertTrue(rows.next());
                    assertEquals(42, rows.getInt(1));
                    assertFalse(statement.getMoreResults(Statement.CLOSE_CURRENT_RESULT));
                    assertTrue(rows.isClosed());
                }
            }
        }
    }

    /** A batch can insert rows and produce keys before a duplicate causes the first execution to fail. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testPartialBatchGeneratedKeys(final boolean large) throws SQLException {
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection(); Statement setup = connection.createStatement()) {
            setup.execute("CREATE TABLE orders (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, item INT UNIQUE)");
            final String sql = "INSERT INTO orders (item) VALUES (?)";
            try (PreparedStatement insert = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (final int item : new int[] {4, 4, 5}) {
                    insert.setInt(1, item);
                    insert.addBatch();
                }
                assertThrows(BatchUpdateException.class, large ? insert::executeLargeBatch : insert::executeBatch);
                try (ResultSet actual = insert.getGeneratedKeys(); ResultSet expected = setup.executeQuery("SELECT id FROM orders ORDER BY id")) {
                    assertTrue(expected.next());
                    do {
                        assertTrue(actual.next());
                        assertEquals(expected.getInt(1), actual.getInt(1));
                    } while (expected.next());
                    assertFalse(actual.next());
                }
            }
            try (PreparedStatement next = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS); ResultSet keys = next.getGeneratedKeys()) {
                assertFalse(keys.next());
            }
        }
    }

    /** The previous result also closes when re-execution fails after the driver receives the query. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testFailedReexecution(final boolean prepared) throws SQLException {
        final String query = database == TestDatabase.H2 ? "SELECT 42 / ?" : "VALUES (42 / CAST(? AS INTEGER))";
        try (BasicDataSource source = createPool(); Connection connection = source.getConnection();
                Statement statement = prepared ? connection.prepareStatement(query) : connection.createStatement()) {
            statement.closeOnCompletion();
            final ResultSet rows;
            if (prepared) {
                final PreparedStatement ps = (PreparedStatement) statement;
                ps.setInt(1, 1);
                rows = ps.executeQuery();
                ps.setInt(1, 0);
                assertThrows(SQLException.class, ps::executeQuery);
            } else {
                rows = statement.executeQuery(database.select(42));
                assertThrows(SQLException.class, () -> statement.executeQuery("INVALID SQL"));
            }
            assertTrue(rows.isClosed());
            assertThrows(SQLException.class, rows::next);
            assertTrue(statement.isClosed());
        }
    }

    /**
     * A driver can resolve an unqualified table at preparation time, before the first execution.
     */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testDefaultSchemaBeforeManualPreparation(final boolean pooling, final boolean callable) throws Exception {
        try (Connection physical = database.connect(); Statement setup = physical.createStatement()) {
            createSchemas(setup);
            physical.setAutoCommit(false);
            final PoolableConnectionFactory factory = new PoolableConnectionFactory(() -> physical, null);
            factory.setDefaultSchema("OTHER");
            factory.setAutoCommitOnReturn(false);
            factory.setPoolStatements(pooling);
            try (GenericObjectPool<PoolableConnection> pool = new GenericObjectPool<>(factory)) {
                factory.setPool(pool);
                final String sql = "SELECT marker FROM sample";
                for (int i = 0; i < 2; i++) {
                    try (Connection session = pool.borrowObject();
                            PreparedStatement query = callable ? session.prepareCall(sql) : session.prepareStatement(sql);
                            ResultSet rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals(2, rows.getInt(1));
                        assertEquals("OTHER", session.getSchema());
                    }
                }
                assertEquals(1, pool.getCreatedCount());
            }
        }
    }

    /** Manual-commit sessions must still restore schema changes made through SQL or the JDBC setter. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testManualCommitSchemaReset(final boolean useSql) throws SQLException {
        try (BasicDataSource pool = createPool()) {
            pool.setDefaultAutoCommit(false);
            pool.setAutoCommitOnReturn(false);
            try (Connection setup = pool.getConnection(); Statement sql = setup.createStatement()) {
                createSchemas(sql);
                setup.commit();
            }
            try (Connection first = pool.getConnection()) {
                if (useSql) {
                    try (Statement sql = first.createStatement()) {
                        sql.execute("SET SCHEMA OTHER");
                    }
                } else {
                    first.setSchema("OTHER");
                }
                first.commit();
                assertEquals(2, readMarker(first));
            }
            try (Connection second = pool.getConnection()) {
                assertFalse(second.getAutoCommit());
                assertEquals(1, readMarker(second));
            }
        }
    }

    /** Both pool implementations restore the original schema even without a configured default. */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testRestoreInitialSchema(final boolean cpds, final boolean useSql) throws Exception {
        try (BasicDataSource basic = createPool(); SharedPoolDataSource shared = new SharedPoolDataSource()) {
            final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
            database.configure(adapter, database.newUrl());
            adapter.setPoolPreparedStatements(true);
            shared.setConnectionPoolDataSource(adapter);
            shared.setMaxTotal(1);
            final DataSource source = cpds ? shared : basic;
            try (Connection first = source.getConnection(); Statement setup = first.createStatement()) {
                createSchemas(setup);
                if (useSql) {
                    setup.execute("SET SCHEMA OTHER");
                } else {
                    first.setSchema("OTHER");
                }
                assertEquals(2, readMarker(first));
            }
            try (Connection second = source.getConnection()) {
                assertEquals("PUBLIC", second.getSchema());
                assertEquals(1, readMarker(second));
            }
        }
    }
}
