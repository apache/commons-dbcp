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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.PooledConnection;

import org.apache.commons.dbcp2.cpdsadapter.DriverAdapterCPDS;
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
                setup.execute(database == TestDatabase.H2 ? "CREATE SCHEMA OTHER" : "CREATE SCHEMA OTHER AUTHORIZATION DBA");
                setup.execute("CREATE TABLE PUBLIC.sample (marker INTEGER)");
                setup.execute("INSERT INTO PUBLIC.sample VALUES (1)");
                setup.execute("CREATE TABLE OTHER.sample (marker INTEGER)");
                setup.execute("INSERT INTO OTHER.sample VALUES (2)");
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
}
