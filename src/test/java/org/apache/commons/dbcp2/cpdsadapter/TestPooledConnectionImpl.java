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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.CallableStatement;
import java.sql.ClientInfoStatus;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.sql.ConnectionEvent;
import javax.sql.ConnectionEventListener;
import javax.sql.DataSource;
import javax.sql.PooledConnection;
import javax.sql.StatementEvent;
import javax.sql.StatementEventListener;

import org.apache.commons.dbcp2.BasicDataSource;
import org.apache.commons.dbcp2.ConnectionFactory;
import org.apache.commons.dbcp2.DelegatingCallableStatement;
import org.apache.commons.dbcp2.DelegatingConnection;
import org.apache.commons.dbcp2.DelegatingPreparedStatement;
import org.apache.commons.dbcp2.DelegatingStatement;
import org.apache.commons.dbcp2.PStmtKey;
import org.apache.commons.dbcp2.PoolableConnection;
import org.apache.commons.dbcp2.PoolableConnectionFactory;
import org.apache.commons.dbcp2.PoolingConnection;
import org.apache.commons.dbcp2.TestDatabase;
import org.apache.commons.dbcp2.TesterCallableStatement;
import org.apache.commons.dbcp2.TesterConnection;
import org.apache.commons.dbcp2.TesterDriver;
import org.apache.commons.dbcp2.TesterPreparedStatement;
import org.apache.commons.dbcp2.datasources.SharedPoolDataSource;
import org.apache.commons.pool2.impl.GenericKeyedObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests physical statement disposal with a guarded underlying connection. */
class TestPooledConnectionImpl {

    private static Stream<Arguments> statementArguments() {
        return Stream.of(false, true).flatMap(allowed -> Stream.of(false, true).map(callable -> Arguments.of(allowed, callable)));
    }

    @ParameterizedTest
    @MethodSource("statementArguments")
    void testDestroyGuardedPooledStatement(final boolean allowed, final boolean callable) throws Exception {
        try (TesterConnection physical = (TesterConnection) new TesterDriver().connect("jdbc:apache:commons:testdriver", null);
                TesterPreparedStatement raw = callable ? new TesterCallableStatement(physical, "SELECT 1") : new TesterPreparedStatement(physical);
                DelegatingConnection<Connection> guarded = new DelegatingConnection<Connection>(physical) {
                    @Override
                    protected boolean isAccessToUnderlyingConnectionAllowed() {
                        return allowed;
                    }

                    @Override
                    public CallableStatement prepareCall(final String sql) {
                        return new DelegatingCallableStatement(this, (CallableStatement) raw);
                    }

                    @Override
                    public PreparedStatement prepareStatement(final String sql) {
                        return new DelegatingPreparedStatement(this, raw);
                    }
                }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(guarded);
            try (GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> pool = new GenericKeyedObjectPool<>(pooled)) {
                pooled.setStatementPool(pool);
                try {
                    try (Connection connection = pooled.getConnection()) {
                        (callable ? connection.prepareCall("SELECT 1") : connection.prepareStatement("SELECT 1")).close();
                        assertFalse(raw.isClosed());
                        pool.clear();
                        assertTrue(raw.isClosed());
                    }
                } finally {
                    pooled.close();
                }
            }
        }
    }

    /** Records physical connection events in dispatch order. */
    private static class Events implements ConnectionEventListener, StatementEventListener {
        private final List<ConnectionEvent> connections = new ArrayList<>();
        private final List<StatementEvent> statements = new ArrayList<>();

        @Override
        public void connectionClosed(final ConnectionEvent event) {
            assertNull(event.getSQLException());
            connections.add(event);
        }

        @Override
        public void connectionErrorOccurred(final ConnectionEvent event) {
            assertNotNull(event.getSQLException());
            connections.add(event);
        }

        @Override
        public void statementClosed(final StatementEvent event) {
            assertNull(event.getSQLException());
            statements.add(event);
        }

        @Override
        public void statementErrorOccurred(final StatementEvent event) {
            assertNotNull(event.getSQLException());
            statements.add(event);
        }
    }

    /** A fatal driver error during a state check must prevent another checkout. */
    @ParameterizedTest
    @ValueSource(strings = {"isClosed", "isValid", "statement", "getQueryTimeout"})
    void testDisconnectDuringClosedCheck(final String operation) throws SQLException {
        final SQLException failure = new SQLException("Lost connection during state check", "08006");
        final AtomicBoolean armed = new AtomicBoolean();
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public boolean isClosed() throws SQLException {
                if (armed.getAndSet(false)) {
                    throw failure;
                }
                return super.isClosed();
            }

            @Override
            public PreparedStatement prepareStatement(final String sql) {
                return new TesterPreparedStatement(this, sql) {
                    @Override
                    public void closeOnCompletion() {
                        // The wrapper will check the driver on the next operation.
                    }

                    @Override
                    public boolean isClosed() throws SQLException {
                        if (armed.getAndSet(false)) {
                            throw failure;
                        }
                        return super.isClosed();
                    }
                };
            }
        });
        final Events events = new Events();
        pooled.addConnectionEventListener(events);
        pooled.addStatementEventListener(events);
        pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
        try (Connection connection = pooled.getConnection(); PreparedStatement statement = connection.prepareStatement("SELECT 1")) {
            statement.closeOnCompletion();
            armed.set(true);
            final SQLException thrown = assertThrows(SQLException.class, () -> {
                switch (operation) {
                case "isClosed":
                    connection.isClosed();
                    break;
                case "isValid":
                    connection.isValid(1);
                    break;
                case "statement":
                    statement.isClosed();
                    break;
                default:
                    statement.getQueryTimeout();
                }
            });
            assertSame(failure, thrown);
            assertTrue(connection.isClosed());
            if ("statement".equals(operation) || "getQueryTimeout".equals(operation)) {
                assertEquals(1, events.statements.size());
                assertSame(failure, events.statements.get(0).getSQLException());
                assertSame(statement, events.statements.get(0).getStatement());
            }
            connection.close();
            assertEquals(1, events.connections.size());
            assertSame(failure, events.connections.get(0).getSQLException());
            assertThrows(SQLException.class, pooled::getConnection);
        } finally {
            pooled.close();
        }
    }

    /** A failed rollback must prevent the connection from returning to the idle pool. */
    @Test
    void testResetFailure() throws SQLException {
        final SQLException failure = new SQLException("Rollback failed");
        try (Connection physical = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public void rollback() throws SQLException {
                throw failure;
            }
        }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(physical);
            final Events events = new Events();
            pooled.addConnectionEventListener(events);
            try (Connection connection = pooled.getConnection()) {
                connection.setAutoCommit(false);
                assertSame(failure, assertThrows(SQLException.class, connection::close));
                assertFalse(physical.getAutoCommit());
                assertThrows(SQLException.class, pooled::getConnection);
                connection.close();
                assertEquals(1, events.connections.size());
                assertSame(failure, events.connections.get(0).getSQLException());
            } finally {
                pooled.close();
            }
        }
    }

    /** An invalid statement and a lost connection both invalidate the statement. Only the latter prevents connection reuse. */
    @ParameterizedTest
    @CsvSource({"false, record", "true, record", "true, close", "true, throw"})
    void testStatementError(final boolean disconnected, final String action) throws SQLException {
        final SQLException failure = new SQLException("Execution failed", disconnected ? "HY000" : "26000");
        if (disconnected) {
            failure.setNextException(new SQLException("Disconnected", "08006"));
        }
        try (Connection physical = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) {
                return new TesterPreparedStatement(this, sql) {
                    @Override
                    public boolean execute() throws SQLException {
                        throw failure;
                    }
                };
            }
        }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(physical);
            final Events events = new Events() {
                @Override
                public void statementErrorOccurred(final StatementEvent event) {
                    super.statementErrorOccurred(event);
                    if ("close".equals(action)) {
                        assertDoesNotThrow(event.getStatement()::close);
                    } else if ("throw".equals(action)) {
                        throw new IllegalStateException("Listener failed");
                    }
                }
            };
            pooled.addConnectionEventListener(events);
            pooled.addStatementEventListener(events);
            try (Connection connection = pooled.getConnection(); PreparedStatement statement = connection.prepareStatement("test")) {
                assertSame(failure, assertThrows(SQLException.class, statement::execute));
                assertEquals("throw".equals(action) ? 1 : 0, failure.getSuppressed().length);
                assertEquals(disconnected, connection.isClosed());
                statement.close();
                connection.close();
                assertEquals(1, events.connections.size());
                assertSame(pooled, events.connections.get(0).getSource());
                if (disconnected) {
                    assertSame(failure, events.connections.get(0).getSQLException());
                    assertThrows(SQLException.class, pooled::getConnection);
                } else {
                    assertNull(events.connections.get(0).getSQLException());
                    try (Connection next = pooled.getConnection()) {
                        assertTrue(next.isValid(1));
                    }
                }
                assertEquals(2, events.statements.size());
                assertSame(statement, events.statements.get(1).getStatement());
                assertNull(events.statements.get(1).getSQLException());
                assertSame(failure, events.statements.get(0).getSQLException());
                assertSame(statement, events.statements.get(0).getStatement());
            } finally {
                pooled.close();
            }
        }
    }

    /** An error listener may destroy the session immediately, and a statement listener may unregister on close. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testStatementErrorBeforeReentrantClose(final boolean poolStatements) throws SQLException {
        final SQLException failure = new SQLException("Lost connection", "08006");
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) {
                return new TesterPreparedStatement(this, sql) {
                    @Override
                    public boolean execute() throws SQLException {
                        throw failure;
                    }
                };
            }
        });
        if (poolStatements) {
            pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
        }
        final Events events = new Events() {
            @Override
            public void connectionErrorOccurred(final ConnectionEvent event) {
                super.connectionErrorOccurred(event);
                assertDoesNotThrow(pooled::close);
            }

            @Override
            public void statementClosed(final StatementEvent event) {
                super.statementClosed(event);
                pooled.removeStatementEventListener(this);
            }
        };
        pooled.addConnectionEventListener(events);
        pooled.addStatementEventListener(events);
        try (Connection connection = pooled.getConnection(); PreparedStatement statement = connection.prepareStatement("SELECT 1")) {
            assertSame(failure, assertThrows(SQLException.class, statement::execute));
            assertTrue(statement.isClosed());
            assertEquals(1, events.connections.size());
            assertSame(failure, events.connections.get(0).getSQLException());
            assertEquals(2, events.statements.size());
            assertSame(statement, events.statements.get(0).getStatement());
            assertSame(failure, events.statements.get(0).getSQLException());
            assertSame(statement, events.statements.get(1).getStatement());
            assertNull(events.statements.get(1).getSQLException());
        }
    }

    /** Only a fatal error should stop a pool manager from reusing a physical connection. */
    @Test
    void testDatabaseShutdown() throws Exception {
        final TestDatabase database = TestDatabase.HSQLDB;
        final String url = database.newUrl();
        final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
        database.configure(adapter, url);
        final PooledConnection pooled = adapter.getPooledConnection();
        final Events events = new Events();
        pooled.addConnectionEventListener(events);
        try (Connection connection = pooled.getConnection()) {
            try (Connection control = DriverManager.getConnection(url, database.getUser(), database.getPassword()); Statement s = control.createStatement()) {
                s.execute("SHUTDOWN");
            }
            final SQLException failure = assertThrows(SQLException.class, () -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute(database.select(1));
                }
            });
            assertTrue(failure.getSQLState().startsWith("08"));
            connection.close();
            assertEquals(1, events.connections.size());
            assertSame(failure, events.connections.get(0).getSQLException());
        } finally {
            pooled.close();
        }
    }

    /** Statement events identify the logical handle and respect removal, repeated close, and connection close. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testStatementEvents(final boolean callable) throws Exception {
        final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
        TestDatabase.H2.configure(adapter, TestDatabase.H2.newUrl());
        adapter.setPoolPreparedStatements(true);
        final PooledConnection pooled = adapter.getPooledConnection();
        final Events events = new Events();
        pooled.addStatementEventListener(events);
        try (Connection connection = pooled.getConnection()) {
            final String sql = "SELECT ?";
            final PreparedStatement first = callable ? connection.prepareCall(sql) : connection.prepareStatement(sql);
            assertThrows(SQLException.class, () -> first.setInt(10, 1));
            assertTrue(events.statements.isEmpty());
            first.close();
            first.close();
            assertEquals(1, events.statements.size());
            assertSame(first, events.statements.get(0).getStatement());
            assertSame(pooled, events.statements.get(0).getSource());
            assertNull(events.statements.get(0).getSQLException());
            pooled.removeStatementEventListener(events);
            connection.prepareStatement(sql).close();
            pooled.addStatementEventListener(events);
            final PreparedStatement second = connection.prepareStatement(sql);
            connection.close();
            assertEquals(2, events.statements.size());
            assertSame(second, events.statements.get(1).getStatement());
        } finally {
            pooled.close();
        }
    }

    /** Failures and reentrant closes in one listener must leave subsequent notifications intact. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void testStatementListenerIsolation(final boolean poolStatements, final boolean closeOnError) throws SQLException {
        final SQLException failure = new SQLException("Invalid statement", "26000");
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) {
                return new TesterPreparedStatement(this, sql) {
                    @Override
                    public boolean execute() throws SQLException {
                        throw failure;
                    }
                };
            }
        });
        if (poolStatements) {
            pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
        }
        pooled.addStatementEventListener(new Events() {
            @Override
            public void statementClosed(final StatementEvent event) {
                throw new IllegalStateException("Listener failed");
            }

            @Override
            public void statementErrorOccurred(final StatementEvent event) {
                assertDoesNotThrow(event.getStatement()::close);
            }
        });
        final Events events = new Events();
        pooled.addStatementEventListener(events);
        try (Connection connection = pooled.getConnection(); PreparedStatement statement = connection.prepareStatement("SELECT 1")) {
            if (closeOnError) {
                assertSame(failure, assertThrows(SQLException.class, statement::execute));
                assertTrue(statement.isClosed());
                assertEquals(2, events.statements.size());
                assertSame(failure, events.statements.get(0).getSQLException());
            } else {
                assertDoesNotThrow(statement::close);
                assertEquals(1, events.statements.size());
            }
            final StatementEvent closed = events.statements.get(events.statements.size() - 1);
            assertSame(statement, closed.getStatement());
            assertNull(closed.getSQLException());
        } finally {
            pooled.close();
        }
    }

    /** Preserves the initial read-only mode when a logical handle changes it several times. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testReadOnlyReset(final boolean initial) throws SQLException {
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            private boolean readOnly = initial;

            @Override
            public boolean isReadOnly() {
                return readOnly;
            }

            @Override
            public void setReadOnly(final boolean value) {
                readOnly = value;
            }
        });
        try {
            try (Connection first = pooled.getConnection()) {
                first.setReadOnly(!initial);
                first.setReadOnly(!initial);
                assertEquals(!initial, first.isReadOnly());
            }
            try (Connection next = pooled.getConnection()) {
                assertEquals(initial, next.isReadOnly());
            }
        } finally {
            pooled.close();
        }
    }

    /** Pool return must restore factory properties and skip reset after a rejected single write. */
    @ParameterizedTest
    @CsvSource({"false, single", "true, single", "false, bulk", "true, bulk", "false, reject", "true, reject", "false, mixed", "true, mixed"})
    void testInitialClientInfo(final boolean cpds, final String operation) throws Exception {
        final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
        final ConnectionFactory connections = () -> {
            final Connection driver = DriverManager.getConnection(url, "sa", "");
            driver.setClientInfo("ApplicationName", "pool-identifier");
            if (!"reject".equals(operation) && !"mixed".equals(operation)) {
                return driver;
            }
            return new DelegatingConnection<Connection>(driver) {
                @Override
                public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                    if ("ClientUser".equals(name)) {
                        throw new SQLClientInfoException("Unsupported", Collections.singletonMap(name, ClientInfoStatus.REASON_UNKNOWN_PROPERTY));
                    }
                    super.setClientInfo(name, value);
                }

                @Override
                public void setClientInfo(final Properties properties) throws SQLClientInfoException {
                    if ("reject".equals(operation)) {
                        throw new SQLClientInfoException("Bulk setter unsupported", Collections.emptyMap());
                    }
                    super.setClientInfo(properties);
                }
            };
        };
        final PooledConnectionImpl pooled = cpds ? new PooledConnectionImpl(connections.createConnection()) : null;
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> pool = new GenericObjectPool<>(factory)) {
            factory.setPool(pool);
            try (Connection first = cpds ? pooled.getConnection() : pool.borrowObject()) {
                assertEquals("pool-identifier", first.getClientInfo("ApplicationName"));
                if ("reject".equals(operation) || "mixed".equals(operation)) {
                    if ("mixed".equals(operation)) {
                        first.setClientInfo("ApplicationName", "changed");
                        assertEquals("changed", first.getClientInfo("ApplicationName"));
                    }
                    assertThrows(SQLClientInfoException.class, () -> first.setClientInfo("ClientUser", "borrower"));
                } else if ("bulk".equals(operation)) {
                    final Properties properties = new Properties();
                    properties.setProperty("ClientUser", "borrower");
                    properties.setProperty("ApplicationName", "changed");
                    first.setClientInfo(properties);
                } else {
                    first.setClientInfo("ClientUser", "borrower");
                }
            }
            try (Connection next = cpds ? pooled.getConnection() : pool.borrowObject()) {
                assertEquals("pool-identifier", next.getClientInfo("ApplicationName"));
                assertNull(next.getClientInfo("ClientUser"));
            }
            assertEquals(cpds ? 0 : 1, pool.getCreatedCount());
        } finally {
            if (pooled != null) {
                pooled.close();
            }
        }
    }

    /** A failed single write on an empty session must not require support for the bulk setter. */
    @ParameterizedTest
    @EnumSource(ClientInfoStatus.class)
    void testRejectedClientInfoOnEmptySession(final ClientInfoStatus status) throws SQLException {
        final SQLClientInfoException rejection = new SQLClientInfoException("Rejected", Collections.singletonMap("ClientUser", status));
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public Properties getClientInfo() {
                return new Properties();
            }

            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                throw rejection;
            }

            @Override
            public void setClientInfo(final Properties properties) throws SQLClientInfoException {
                throw new SQLClientInfoException("Bulk setter unsupported", Collections.emptyMap());
            }
        });
        try {
            try (Connection first = pooled.getConnection()) {
                assertSame(rejection, assertThrows(SQLClientInfoException.class, () -> first.setClientInfo("ClientUser", "rejected")));
            }
            try (Connection next = pooled.getConnection()) {
                assertTrue(next.isValid(1));
            }
        } finally {
            pooled.close();
        }
    }

    /** With no failure details, compare the session with its original state even when the original property list was empty. */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testClientInfoFailureWithoutDetails(final boolean single, final boolean changed) throws SQLException {
        final Properties current = new Properties();
        final SQLClientInfoException failure = new SQLClientInfoException("Rejected", single ? null : Collections.emptyMap());
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public Properties getClientInfo() {
                return current;
            }

            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                if (changed) {
                    current.setProperty(name, value);
                }
                throw failure;
            }

            @Override
            public void setClientInfo(final Properties properties) throws SQLClientInfoException {
                if (properties.isEmpty() && !current.isEmpty()) {
                    current.clear();
                } else {
                    setClientInfo("ClientUser", properties.getProperty("ClientUser"));
                }
            }
        });
        try {
            try (Connection first = pooled.getConnection()) {
                assertSame(failure, assertThrows(SQLClientInfoException.class, () -> {
                    if (single) {
                        first.setClientInfo("ClientUser", "temporary");
                    } else {
                        final Properties properties = new Properties();
                        properties.setProperty("ClientUser", "temporary");
                        first.setClientInfo(properties);
                    }
                }));
                assertEquals(changed, current.containsKey("ClientUser"));
            }
            try (Connection next = pooled.getConnection()) {
                assertTrue(next.getClientInfo().isEmpty());
            }
        } finally {
            pooled.close();
        }
    }

    /** Neither single nor bulk client info settings should survive a logical close. */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void testClientInfo(final boolean useAdapter, final boolean bulk) throws Exception {
        final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
        try (BasicDataSource basic = new BasicDataSource(); SharedPoolDataSource shared = new SharedPoolDataSource()) {
            TestDatabase.H2.configure(basic, url);
            basic.setMaxTotal(1);
            final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
            TestDatabase.H2.configure(adapter, url);
            shared.setConnectionPoolDataSource(adapter);
            shared.setMaxTotal(1);
            final DataSource source = useAdapter ? shared : basic;
            try (Connection first = source.getConnection()) {
                if (bulk) {
                    final Properties info = new Properties();
                    info.setProperty("ApplicationName", "first");
                    first.setClientInfo(info);
                } else {
                    first.setClientInfo("ApplicationName", "first");
                }
                assertEquals("first", first.getClientInfo("ApplicationName"));
            }
            try (Connection next = source.getConnection()) {
                assertNull(next.getClientInfo("ApplicationName"));
            }
        }
    }

    /** Rollback must precede restoring auto-commit, even when a borrower neglected to finish its transaction. */
    @ParameterizedTest
    @EnumSource(value = TestDatabase.class, names = {"H2", "HSQLDB"})
    void testTransactionReset(final TestDatabase database) throws Exception {
        final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
        database.configure(adapter, database.newUrl());
        try (SharedPoolDataSource source = new SharedPoolDataSource()) {
            source.setConnectionPoolDataSource(adapter);
            source.setMaxTotal(1);
            final int isolation;
            try (Connection first = source.getConnection(); Statement statement = first.createStatement()) {
                isolation = first.getTransactionIsolation();
                statement.execute("CREATE TABLE orders (id INT)");
                first.setAutoCommit(false);
                first.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                statement.executeUpdate("INSERT INTO orders VALUES (1)");
                first.commit();
            }
            try (Connection second = source.getConnection(); Statement statement = second.createStatement()) {
                assertTrue(second.getAutoCommit());
                assertEquals(isolation, second.getTransactionIsolation());
                second.setAutoCommit(false);
                statement.executeUpdate("INSERT INTO orders VALUES (2)");
            }
            try (Connection third = source.getConnection(); Statement statement = third.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM orders")) {
                assertTrue(third.getAutoCommit());
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
        }
    }

    /** Failure while closing a statement must still reach the owning connection's error listener. */
    @Test
    void testFatalStatementClose() throws SQLException {
        final SQLException failure = new SQLException("Connection lost on close", "08006");
        try (Connection physical = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) {
                return new TesterPreparedStatement(this, sql) {
                    @Override
                    public void close() throws SQLException {
                        throw failure;
                    }
                };
            }
        }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(physical);
            final Events events = new Events();
            pooled.addConnectionEventListener(events);
            pooled.addStatementEventListener(events);
            try (Connection connection = pooled.getConnection(); PreparedStatement statement = connection.prepareStatement("test")) {
                assertThrows(SQLException.class, statement::close);
                connection.close();
                assertEquals(1, events.connections.size());
                assertSame(failure, events.connections.get(0).getSQLException());
                assertEquals(1, events.statements.size());
                assertSame(statement, events.statements.get(0).getStatement());
                assertThrows(SQLException.class, pooled::getConnection);
            } finally {
                pooled.close();
            }
        }
    }

    /** A statement listener can reenter close while the pool immediately lends the session again. */
    @Test
    void testReentrantCloseDuringPassivation() throws SQLException {
        final PooledConnectionImpl pooled = new PooledConnectionImpl(TestDatabase.H2.connect());
        final AtomicReference<Connection> next = new AtomicReference<>();
        try (Connection first = pooled.getConnection(); PreparedStatement statement = first.prepareStatement("SELECT 1")) {
            try (Statement setup = first.createStatement()) {
                setup.execute("CREATE TABLE orders (id INT)");
            }
            final Events events = new Events() {
                @Override
                public void statementClosed(final StatementEvent event) {
                    super.statementClosed(event);
                    assertDoesNotThrow(first::close);
                    assertThrows(SQLException.class, pooled::getConnection);
                }

                @Override
                public void connectionClosed(final ConnectionEvent event) {
                    super.connectionClosed(event);
                    if (next.get() == null) {
                        assertDoesNotThrow(() -> {
                            final Connection borrowed = pooled.getConnection();
                            next.set(borrowed);
                            borrowed.setAutoCommit(false);
                            try (Statement insert = borrowed.createStatement()) {
                                insert.executeUpdate("INSERT INTO orders VALUES (1)");
                            }
                        });
                    }
                }
            };
            pooled.addConnectionEventListener(events);
            pooled.addStatementEventListener(events);
            first.close();
            assertTrue(statement.isClosed());
            assertEquals(1, events.statements.size());
            assertEquals(1, events.connections.size());
            try (Connection second = next.get(); Statement query = second.createStatement();
                    ResultSet rows = query.executeQuery("SELECT COUNT(*) FROM orders")) {
                assertFalse(second.getAutoCommit());
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                second.rollback();
            }
        } finally {
            pooled.close();
        }
    }

    /** A disconnect during validation cleanup cannot leave a borrowed object without a client. */
    @Test
    void testValidationStatementCloseFailure() throws Exception {
        final AtomicBoolean fail = new AtomicBoolean(true);
        final DriverAdapterCPDS adapter = new DriverAdapterCPDS() {
            private static final long serialVersionUID = 1L;

            @Override
            public PooledConnection getPooledConnection(final String user, final String password) throws SQLException {
                return new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
                    @Override
                    public Statement createStatement() throws SQLException {
                        return new DelegatingStatement(this, getDelegate().createStatement()) {
                            @Override
                            public void close() throws SQLException {
                                super.close();
                                if (fail.getAndSet(false)) {
                                    throw new SQLException("Validation cursor disconnected", "08006");
                                }
                            }
                        };
                    }
                });
            }
        };
        try (SharedPoolDataSource source = new SharedPoolDataSource()) {
            source.setConnectionPoolDataSource(adapter);
            source.setMaxTotal(1);
            source.setDefaultBlockWhenExhausted(false);
            source.setDefaultTestOnBorrow(true);
            source.setValidationQuery("SELECT 1");
            assertThrows(SQLException.class, source::getConnection);
            assertEquals(0, source.getNumActive());
            assertEquals(0, source.getNumIdle());
            try (Connection next = source.getConnection()) {
                assertTrue(next.isValid(1));
            }
            assertEquals(1, source.getNumIdle());
        }
    }

    /** Preserve the original property failure and invalidate only a lost connection. */
    @ParameterizedTest
    @CsvSource({"true, true", "false, true", "true, false", "false, false"})
    void testClientInfoFailure(final boolean bulk, final boolean fatal) throws SQLException {
        final SQLClientInfoException failure = new SQLClientInfoException("Rejected", fatal ? "08006" : "HY000",
                Collections.singletonMap("ApplicationName", ClientInfoStatus.REASON_VALUE_INVALID));
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                throw failure;
            }

            @Override
            public void setClientInfo(final Properties info) throws SQLClientInfoException {
                if (!info.isEmpty()) {
                    throw failure;
                }
                super.setClientInfo(info);
            }
        });
        final Events events = new Events();
        pooled.addConnectionEventListener(events);
        try (Connection connection = pooled.getConnection()) {
            final Properties properties = new Properties();
            properties.setProperty("ApplicationName", "sample");
            assertSame(failure, assertThrows(SQLClientInfoException.class, () -> {
                if (bulk) {
                    connection.setClientInfo(properties);
                } else {
                    connection.setClientInfo("ApplicationName", "sample");
                }
            }));
            assertEquals(fatal, connection.isClosed());
            connection.close();
            assertEquals(1, events.connections.size());
            assertSame(fatal ? failure : null, events.connections.get(0).getSQLException());
            if (fatal) {
                assertThrows(SQLException.class, pooled::getConnection);
            }
        } finally {
            pooled.close();
        }
    }

    /** Borrow failures retain their SQL state and the adapter can recognize a nested disconnection. */
    @ParameterizedTest
    @CsvSource({"false, fatal", "true, fatal", "false, nested", "true, ordinary"})
    void testPooledPrepareFailure(final boolean callable, final String kind) throws SQLException {
        final SQLException failure = "nested".equals(kind) ? new SQLException("Prepare failed", new SQLException("Disconnected", "08006"))
                : new SQLException("Prepare failed", "fatal".equals(kind) ? "08006" : "42000", 123);
        try (Connection physical = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) throws SQLException {
                throw failure;
            }

            @Override
            public CallableStatement prepareCall(final String sql) throws SQLException {
                throw failure;
            }
        }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(physical);
            final Events events = new Events();
            pooled.addConnectionEventListener(events);
            final GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> statements = new GenericKeyedObjectPool<>(pooled);
            pooled.setStatementPool(statements);
            try (Connection logical = pooled.getConnection()) {
                assertSame(failure, assertThrows(SQLException.class, () -> {
                    if (callable) {
                        logical.prepareCall("CALL example()");
                    } else {
                        logical.prepareStatement("SELECT 1");
                    }
                }));
                assertEquals(0, statements.getNumActive());
                logical.close();
                assertEquals(1, events.connections.size());
                if ("ordinary".equals(kind)) {
                    assertNull(events.connections.get(0).getSQLException());
                    try (Connection next = pooled.getConnection()) {
                        assertTrue(next.isValid(1));
                    }
                } else {
                    assertSame(failure, events.connections.get(0).getSQLException());
                    assertThrows(SQLException.class, pooled::getConnection);
                }
            } finally {
                pooled.close();
            }
        }
    }

    /** Reset failures invalidate the statement, but only a disconnect invalidates the physical connection. */
    @ParameterizedTest
    @CsvSource({"false, true", "true, true", "false, false", "true, false"})
    void testStatementResetFailure(final boolean fetch, final boolean disconnected) throws SQLException {
        final SQLException failure = new SQLException("Statement reset failed", disconnected ? "08006" : "26000");
        try (Connection physical = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public PreparedStatement prepareStatement(final String sql) {
                return new TesterPreparedStatement(this, sql) {
                    @Override
                    public void clearParameters() throws SQLException {
                        if (!fetch) {
                            throw failure;
                        }
                    }

                    @Override
                    public void setFetchSize(final int rows) throws SQLException {
                        if (rows != 12) {
                            throw failure;
                        }
                    }
                };
            }
        }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(physical);
            final Events events = new Events();
            pooled.addConnectionEventListener(events);
            final GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> statements = new GenericKeyedObjectPool<>(pooled);
            pooled.setStatementPool(statements);
            pooled.addStatementEventListener(events);
            try (Connection logical = pooled.getConnection(); PreparedStatement statement = logical.prepareStatement("SELECT 1")) {
                if (fetch) {
                    statement.setFetchSize(12);
                }
                assertSame(failure, assertThrows(SQLException.class, statement::close));
                assertTrue(statement.isClosed());
                assertEquals(1, events.statements.size());
                assertSame(statement, events.statements.get(0).getStatement());
                assertSame(failure, events.statements.get(0).getSQLException());
                assertEquals(disconnected, logical.isClosed());
                assertEquals(0, statements.getNumActive());
                assertEquals(0, statements.getNumIdle());
                logical.close();
                assertEquals(1, events.connections.size());
                if (disconnected) {
                    assertSame(failure, events.connections.get(0).getSQLException());
                    assertThrows(SQLException.class, pooled::getConnection);
                } else {
                    assertNull(events.connections.get(0).getSQLException());
                    try (Connection next = pooled.getConnection()) {
                        assertTrue(next.isValid(1));
                    }
                }
            } finally {
                pooled.close();
            }
        }
    }

    /** A pool manager can replace the active logical handle without receiving a normal return event for it. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testReplaceLogicalHandle(final boolean poolStatements) throws Exception {
        final DriverAdapterCPDS adapter = new DriverAdapterCPDS();
        TestDatabase.H2.configure(adapter, TestDatabase.H2.newUrl());
        adapter.setPoolPreparedStatements(poolStatements);
        final PooledConnection pooled = adapter.getPooledConnection();
        final Events events = new Events();
        pooled.addConnectionEventListener(events);
        try (Connection first = pooled.getConnection(); Statement setup = first.createStatement()) {
            setup.execute("CREATE TABLE orders(id INT)");
            first.setAutoCommit(false);
            setup.executeUpdate("INSERT INTO orders VALUES (1)");
            final PreparedStatement query = first.prepareStatement("SELECT COUNT(*) FROM orders");
            final ResultSet rows = query.executeQuery();
            try (Connection second = pooled.getConnection(); PreparedStatement next = second.prepareStatement("SELECT COUNT(*) FROM orders")) {
                assertTrue(first.isClosed());
                assertTrue(setup.isClosed());
                assertTrue(query.isClosed());
                assertTrue(rows.isClosed());
                assertThrows(SQLException.class, first::createStatement);
                assertThrows(SQLException.class, rows::next);
                first.close();
                assertTrue(events.connections.isEmpty());
                assertTrue(second.getAutoCommit());
                try (ResultSet current = next.executeQuery()) {
                    assertTrue(current.next());
                    assertEquals(0, current.getInt(1));
                }
            }
            assertEquals(1, events.connections.size());
            assertNull(events.connections.get(0).getSQLException());
        } finally {
            pooled.close();
        }
    }

    /** Failed replacement must leave the session unavailable, even on a repeated request. */
    @Test
    void testReplacementResetFailure() throws SQLException {
        final SQLException failure = new SQLException("Rollback failed");
        try (Connection physical = new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public void rollback() throws SQLException {
                throw failure;
            }
        }) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(physical);
            final Events events = new Events();
            pooled.addConnectionEventListener(events);
            try (Connection first = pooled.getConnection()) {
                first.setAutoCommit(false);
                assertSame(failure, assertThrows(SQLException.class, pooled::getConnection));
                assertTrue(first.isClosed());
                assertThrows(SQLException.class, pooled::getConnection);
                assertEquals(1, events.connections.size());
                assertSame(failure, events.connections.get(0).getSQLException());
            } finally {
                pooled.close();
            }
        }
    }

    /** Both the application and a synchronous error listener can initiate cleanup after a fatal driver error. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testCloseAfterDisconnect(final boolean destroyInListener) throws SQLException {
        final SQLException failure = new SQLException("Lost connection", "08006");
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public String nativeSQL(final String sql) throws SQLException {
                throw failure;
            }
        });
        final GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> statements = new GenericKeyedObjectPool<>(pooled);
        pooled.setStatementPool(statements);
        final Events events = new Events() {
            @Override
            public void connectionErrorOccurred(final ConnectionEvent event) {
                super.connectionErrorOccurred(event);
                if (destroyInListener) {
                    assertDoesNotThrow(pooled::close);
                }
            }
        };
        pooled.addConnectionEventListener(events);
        pooled.addStatementEventListener(events);
        try (Connection connection = pooled.getConnection(); PreparedStatement statement = connection.prepareStatement("SELECT 42");
                ResultSet rows = statement.executeQuery()) {
            assertEquals(1, statements.getNumActive());
            assertSame(failure, assertThrows(SQLException.class, () -> connection.nativeSQL("SELECT 42")));
            assertTrue(connection.isClosed());
            if (!destroyInListener) {
                connection.close();
            }
            assertTrue(statement.isClosed());
            assertTrue(rows.isClosed());
            assertThrows(SQLException.class, rows::next);
            assertEquals(0, statements.getNumActive());
            connection.close();
            assertEquals(1, events.connections.size());
            assertSame(failure, events.connections.get(0).getSQLException());
            assertEquals(1, events.statements.size());
            assertThrows(SQLException.class, pooled::getConnection);
        } finally {
            if (!destroyInListener) {
                pooled.close();
            }
        }
    }

    /** A schema or catalog error during statement lookup must reach the application and invalidate the session. */
    @ParameterizedTest
    @CsvSource({"true, true", "false, true", "true, false", "false, false"})
    void testDisconnectDuringStatementLookup(final boolean schema, final boolean callable) throws SQLException {
        final SQLException failure = new SQLException("Lost connection while preparing", "08006");
        final AtomicBoolean preparing = new AtomicBoolean();
        final PooledConnectionImpl pooled = new PooledConnectionImpl(new DelegatingConnection<Connection>(TestDatabase.H2.connect()) {
            @Override
            public String getSchema() throws SQLException {
                if (schema && preparing.get()) {
                    throw failure;
                }
                return super.getSchema();
            }

            @Override
            public String getCatalog() throws SQLException {
                if (!schema && preparing.get()) {
                    throw failure;
                }
                return super.getCatalog();
            }
        });
        final Events events = new Events();
        pooled.addConnectionEventListener(events);
        pooled.setStatementPool(new GenericKeyedObjectPool<>(pooled));
        try (Connection connection = pooled.getConnection()) {
            preparing.set(true);
            assertSame(failure, assertThrows(SQLException.class, () -> {
                if (callable) {
                    connection.prepareCall("SELECT 1");
                } else {
                    connection.prepareStatement("SELECT 1");
                }
            }));
            assertEquals(1, events.connections.size());
            assertSame(failure, events.connections.get(0).getSQLException());
            assertThrows(SQLException.class, pooled::getConnection);
        } finally {
            pooled.close();
        }
    }

    /** Simulates drivers that lack one of the optional lookups used to key pooled statements. */
    private Connection withoutContext(final boolean plain, final boolean schema) throws SQLException {
        return new DelegatingConnection<Connection>(TestDatabase.HSQLDB.connect()) {
            @Override
            public String getCatalog() throws SQLException {
                return schema ? super.getCatalog() : unavailable();
            }

            @Override
            public String getSchema() throws SQLException {
                return schema ? unavailable() : super.getSchema();
            }

            private String unavailable() throws SQLException {
                if (plain) {
                    throw new SQLException("Lookup unsupported", "0A000");
                }
                throw new SQLFeatureNotSupportedException();
            }
        };
    }

    /** Optional schema discovery must not prevent checkout or reuse with statement pooling disabled. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testUnsupportedSchemaAtCheckout(final boolean cpds) throws Exception {
        if (cpds) {
            final PooledConnectionImpl pooled = new PooledConnectionImpl(withoutContext(true, true));
            final Events events = new Events();
            pooled.addConnectionEventListener(events);
            try {
                for (int i = 0; i < 2; i++) {
                    try (Connection connection = pooled.getConnection()) {
                        assertTrue(connection.isValid(1));
                    }
                }
                assertEquals(2, events.connections.size());
                assertTrue(events.connections.stream().allMatch(event -> event.getSQLException() == null));
            } finally {
                pooled.close();
            }
        } else {
            final PoolableConnectionFactory factory = new PoolableConnectionFactory(() -> withoutContext(true, true), null);
            try (GenericObjectPool<PoolableConnection> pool = new GenericObjectPool<>(factory)) {
                factory.setPool(pool);
                for (int i = 0; i < 2; i++) {
                    try (Connection connection = pool.borrowObject()) {
                        assertTrue(connection.isValid(1));
                    }
                }
                assertEquals(1, pool.getCreatedCount());
            }
        }
    }

    /** Unknown catalogs cannot share a cached statement, even when the SQL and schema match. */
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void testUnavailableCatalog(final boolean cpds, final boolean plain) throws SQLException {
        checkUnavailableStatementContext(cpds, plain, false);
    }

    /** Unknown schemas cannot share a cached statement, even when the SQL and catalog match. */
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void testUnavailableSchema(final boolean cpds, final boolean plain) throws SQLException {
        checkUnavailableStatementContext(cpds, plain, true);
    }

    /** Checks that statements execute directly when either part of the cache key is unavailable. */
    private void checkUnavailableStatementContext(final boolean cpds, final boolean plain, final boolean schema) throws SQLException {
        try (Connection driver = withoutContext(plain, schema)) {
            if (cpds) {
                final PooledConnectionImpl pooled = new PooledConnectionImpl(driver);
                final GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> statements = new GenericKeyedObjectPool<>(pooled);
                pooled.setStatementPool(statements);
                try (Connection connection = pooled.getConnection()) {
                    checkSchemaSwitch(connection);
                    assertEquals(0, statements.getCreatedCount());
                } finally {
                    pooled.close();
                }
            } else {
                try (PoolingConnection direct = new PoolingConnection(driver)) {
                    final GenericKeyedObjectPool<PStmtKey, DelegatingPreparedStatement> statements = new GenericKeyedObjectPool<>(direct);
                    direct.setStatementPool(statements);
                    checkSchemaSwitch(direct);
                    assertEquals(0, statements.getCreatedCount());
                }
            }
        }
    }

    /** Reads from two identically named tables after switching schemas with SQL. */
    private void checkSchemaSwitch(final Connection connection) throws SQLException {
        try (Statement setup = connection.createStatement()) {
            setup.execute("CREATE SCHEMA OTHER AUTHORIZATION DBA");
            setup.execute("CREATE TABLE PUBLIC.sample (marker INT)");
            setup.execute("INSERT INTO PUBLIC.sample VALUES (1)");
            setup.execute("CREATE TABLE OTHER.sample (marker INT)");
            setup.execute("INSERT INTO OTHER.sample VALUES (2)");
            for (int expected = 1; expected <= 2; expected++) {
                if (expected == 2) {
                    setup.execute("SET SCHEMA OTHER");
                }
                try (PreparedStatement query = connection.prepareStatement("SELECT marker FROM sample"); ResultSet rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(expected, rows.getInt(1));
                }
            }
        }
    }
}
