/**
 *
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.commons.dbcp2.managed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.ClientInfoStatus;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.transaction.Transaction;
import javax.transaction.TransactionManager;
import javax.transaction.xa.XAException;

import org.apache.commons.dbcp2.ConnectionFactory;
import org.apache.commons.dbcp2.Constants;
import org.apache.commons.dbcp2.DelegatingConnection;
import org.apache.commons.dbcp2.DriverConnectionFactory;
import org.apache.commons.dbcp2.PoolableConnection;
import org.apache.commons.dbcp2.PoolableConnectionFactory;
import org.apache.commons.dbcp2.PoolingDataSource;
import org.apache.commons.dbcp2.TestDatabase;
import org.apache.commons.dbcp2.TesterDriver;
import org.apache.commons.pool2.SwallowedExceptionListener;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.geronimo.transaction.manager.TransactionManagerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for ManagedConnection cached state.
 */
public class TestManagedConnectionCachedState {

    private static final class SwallowedExceptionRecorder implements SwallowedExceptionListener {

        private final List<Exception> exceptions = new ArrayList<>();

        public List<Exception> getExceptions() {
            return exceptions;
        }

        @Override
        public void onSwallowException(final Exception e) {
            exceptions.add(e);
        }
    }

    private PoolingDataSource<PoolableConnection> ds;

    private GenericObjectPool<PoolableConnection> pool;

    private TransactionManager transactionManager;

    private SwallowedExceptionRecorder swallowedExceptionRecorder;

    public Connection getConnection() throws SQLException {
        return ds.getConnection();
    }

    @BeforeEach
    public void setUp() throws XAException {
        // create a GeronimoTransactionManager for testing
        transactionManager = new TransactionManagerImpl();

        // create a driver connection factory
        final Properties properties = new Properties();
        properties.setProperty(Constants.KEY_USER, "userName");
        properties.setProperty(Constants.KEY_PASSWORD, "password");
        final ConnectionFactory connectionFactory = new DriverConnectionFactory(new TesterDriver(), "jdbc:apache:commons:testdriver", properties);

        // wrap it with a LocalXAConnectionFactory
        final XAConnectionFactory xaConnectionFactory = new LocalXAConnectionFactory(transactionManager, connectionFactory);

        // create the pool object factory
        // make sure we ask for state caching
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(xaConnectionFactory, null);
        factory.setValidationQuery("SELECT DUMMY FROM DUAL");
        factory.setCacheState(true);

        // create the pool
        pool = new GenericObjectPool<>(factory);
        factory.setPool(pool);
        // record swallowed exceptions
        swallowedExceptionRecorder = new SwallowedExceptionRecorder();
        pool.setSwallowedExceptionListener(swallowedExceptionRecorder);

        // finally create the datasource
        ds = new ManagedDataSource<>(pool, xaConnectionFactory.getTransactionRegistry());
        ds.setAccessToUnderlyingConnectionAllowed(true);
    }

    @AfterEach
    public void tearDown() {
        pool.close();
    }

    @Test
    void testConnectionCachedState() throws Exception {
        // see DBCP-568

        // begin a transaction
        transactionManager.begin();
        // acquire a connection enlisted in the transaction
        try (final Connection conn = getConnection()) {
            // check the autocommit status to trigger internal caching
            conn.getAutoCommit();
            // ask the transaction manager to rollback
            transactionManager.rollback();
        }
        // check that no exceptions about failed rollback during close were logged
        assertEquals(0, swallowedExceptionRecorder.getExceptions().size());
    }

    /** Each operation runs first on a handle obtained outside the transaction. */
    @Test
    void testLocalControlOnFirstUse() throws Exception {
        try (Connection first = getConnection(); Connection second = getConnection(); Connection third = getConnection()) {
            transactionManager.begin();
            try {
                assertThrows(SQLException.class, first::commit);
                assertThrows(SQLException.class, second::rollback);
                assertThrows(SQLException.class, () -> third.setReadOnly(true));
            } finally {
                transactionManager.rollback();
            }
            first.setAutoCommit(false);
            assertFalse(first.getAutoCommit());
        }
    }

    /** Statements from a shared connection cannot be reused after the transaction releases the shared delegate. */
    @Test
    void testSharedStatementAfterCompletion() throws Exception {
        transactionManager.begin();
        try (Connection owner = getConnection(); Connection shared = getConnection(); Statement statement = shared.createStatement()) {
            assertFalse(owner.getAutoCommit());
            transactionManager.commit();
            final long borrowed = pool.getBorrowedCount();
            assertThrows(SQLException.class, () -> statement.execute("SELECT DUMMY FROM DUAL"));
            assertEquals(borrowed, pool.getBorrowedCount());
            assertTrue(shared.getAutoCommit());
            assertThrows(SQLException.class, () -> statement.execute("SELECT DUMMY FROM DUAL"));
        } finally {
            if (transactionManager.getTransaction() != null) {
                transactionManager.rollback();
            }
        }
    }

    /** All execution paths must enlist an existing statement before calling the driver. */
    @ParameterizedTest
    @ValueSource(strings = {"execute", "query", "batch", "largeBatch", "largeUpdate"})
    void testCallableEnlistsOnExecution(final String operation) throws Exception {
        try (ManagedConnection<?> connection = (ManagedConnection<?>) getConnection();
                PreparedStatement statement = connection.prepareCall("SELECT DUMMY FROM DUAL")) {
            transactionManager.begin();
            try {
                switch (operation) {
                case "execute":
                    statement.execute();
                    break;
                case "query":
                    statement.executeQuery().close();
                    break;
                case "batch":
                    statement.executeBatch();
                    break;
                case "largeBatch":
                    statement.executeLargeBatch();
                    break;
                case "largeUpdate":
                    statement.executeLargeUpdate();
                    break;
                default:
                    throw new IllegalArgumentException(operation);
                }
                assertNotNull(connection.getTransactionContext());
            } finally {
                transactionManager.rollback();
            }
        }
    }

    /** Invalidation must reach all logical handles sharing one physical transaction. */
    @ParameterizedTest
    @EnumSource(value = TestDatabase.class, names = {"H2", "HSQLDB"})
    void testSharedSchema(final TestDatabase database) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            database.configure(source, database.newUrl());
            source.setTransactionManager(transactionManager);
            try (Connection setup = source.getConnection(); Statement statement = setup.createStatement()) {
                statement.execute(database == TestDatabase.H2 ? "CREATE SCHEMA OTHER" : "CREATE SCHEMA OTHER AUTHORIZATION DBA");
            }
            transactionManager.begin();
            try (Connection first = source.getConnection(); Connection second = source.getConnection(); Statement statement = second.createStatement()) {
                assertEquals("PUBLIC", first.getSchema());
                assertEquals("PUBLIC", second.getSchema());
                statement.execute("SET SCHEMA OTHER");
                assertEquals("OTHER", second.getSchema());
                assertEquals("OTHER", first.getSchema());
                first.setSchema("PUBLIC");
                assertEquals("PUBLIC", second.getSchema());
            } finally {
                transactionManager.rollback();
            }
        }
    }

    /** Closing a logical connection clears its properties while preserving later writes from other handles. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testSharedClientInfo(final boolean xa) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
            TestDatabase.H2.configure(source, url);
            source.setTransactionManager(transactionManager);
            if (xa) {
                source.setXaDataSourceInstance(TestDatabase.H2.createXaDataSource(url));
            }
            transactionManager.begin();
            try (Connection first = source.getConnection(); Connection second = source.getConnection()) {
                final Properties properties = new Properties();
                properties.setProperty("ApplicationName", "first");
                properties.setProperty("ClientUser", "first");
                first.setClientInfo(properties);
                second.setClientInfo("ClientUser", "second");
                first.close();
                assertNull(second.getClientInfo("ApplicationName"));
                assertEquals("second", second.getClientInfo("ClientUser"));
                second.close();
                try (Connection third = source.getConnection()) {
                    assertNull(third.getClientInfo("ApplicationName"));
                    assertNull(third.getClientInfo("ClientUser"));
                }
            } finally {
                transactionManager.rollback();
            }
        }
    }

    /** The private owner keeps its own client information when a shared transaction ends and clears it on logical close. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void testClientInfoAcrossTransactions(final boolean xa, final boolean commit) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
            TestDatabase.H2.configure(source, url);
            source.setTransactionManager(transactionManager);
            if (xa) {
                source.setXaDataSourceInstance(TestDatabase.H2.createXaDataSource(url));
            }
            transactionManager.begin();
            try (Connection owner = source.getConnection()) {
                try (Connection sibling = source.getConnection()) {
                    owner.setClientInfo("ApplicationName", "owner");
                    sibling.setClientInfo("ClientUser", "sibling");
                    if (commit) {
                        transactionManager.commit();
                    } else {
                        transactionManager.rollback();
                    }
                }
                transactionManager.begin();
                try {
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    assertNull(owner.getClientInfo("ClientUser"));
                    try (Connection next = source.getConnection()) {
                        next.setClientInfo("ClientUser", "new");
                        owner.close();
                        assertNull(next.getClientInfo("ApplicationName"));
                        assertEquals("new", next.getClientInfo("ClientUser"));
                    }
                } finally {
                    transactionManager.rollback();
                }
            }
        }
    }

    /** A private handle carries its client properties across a switch to a shared session and back. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void testPrivateClientInfoOnJoiningTransaction(final boolean xa, final boolean commit) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
            TestDatabase.H2.configure(source, url);
            source.setTransactionManager(transactionManager);
            if (xa) {
                source.setXaDataSourceInstance(TestDatabase.H2.createXaDataSource(url));
            }
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                owner.setClientInfo("ApplicationName", "owner");
                if (commit) {
                    other.setClientInfo("ClientUser", "private");
                } else {
                    final Properties info = new Properties();
                    info.setProperty("ClientUser", "private");
                    other.setClientInfo(info);
                    info.clear();
                }
                transactionManager.begin();
                try {
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    assertEquals("private", other.getClientInfo("ClientUser"));
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    assertEquals("private", owner.getClientInfo("ClientUser"));
                } finally {
                    if (commit) {
                        transactionManager.commit();
                    } else {
                        transactionManager.rollback();
                    }
                }
                assertEquals("private", other.getClientInfo("ClientUser"));
                assertNull(other.getClientInfo("ApplicationName"));
                assertEquals("owner", owner.getClientInfo("ApplicationName"));
                assertNull(owner.getClientInfo("ClientUser"));
            }
            try (Connection next = source.getConnection(); Connection another = source.getConnection()) {
                assertNull(next.getClientInfo("ClientUser"));
                assertNull(another.getClientInfo("ClientUser"));
            }
        }
    }

    /** Joining a transaction must preserve properties already owned by the shared session. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testOverlappingPrivateClientInfo(final boolean xa) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
            TestDatabase.H2.configure(source, url);
            source.setTransactionManager(transactionManager);
            if (xa) {
                source.setXaDataSourceInstance(TestDatabase.H2.createXaDataSource(url));
            }
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                owner.setClientInfo("ApplicationName", "owner");
                other.setClientInfo("ApplicationName", "private");
                transactionManager.begin();
                try {
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    other.getAutoCommit();
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    other.close();
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                } finally {
                    transactionManager.rollback();
                }
            }
        }
    }

    /** Creates a session with a property that belongs to the factory. */
    private XAConnectionFactory createClientInfoFactory() {
        final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
        return new LocalXAConnectionFactory(transactionManager, () -> {
            final Connection driver = DriverManager.getConnection(url, "sa", "");
            driver.setClientInfo("ApplicationName", "factory");
            return driver;
        });
    }

    /** A single-property clear must be replayed when the handle leaves the shared session. */
    @Test
    void testReplayClientInfoClear() throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final ConnectionFactory connections = () -> new DelegatingConnection<Connection>(xa.createConnection()) {
            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                // H2 does not clear a single property when passed null.
                if (value == null) {
                    final Properties remaining;
                    try {
                        remaining = super.getClientInfo();
                    } catch (final SQLException e) {
                        throw new SQLClientInfoException(Collections.singletonMap(name, ClientInfoStatus.REASON_UNKNOWN), e);
                    }
                    remaining.remove(name);
                    super.setClientInfo(remaining);
                } else {
                    super.setClientInfo(name, value);
                }
            }
        };
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                other.setClientInfo("ApplicationName", null);
                transactionManager.begin();
                try {
                    assertEquals("factory", owner.getClientInfo("ApplicationName"));
                    assertNull(other.getClientInfo("ApplicationName"));
                    assertNull(owner.getClientInfo("ApplicationName"));
                } finally {
                    transactionManager.rollback();
                }
                assertEquals("factory", owner.getClientInfo("ApplicationName"));
                assertNull(other.getClientInfo("ApplicationName"));
            }
        }
    }

    /** Closing the newest or the middle writer must reveal the most recent surviving value. */
    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void testSharedClientInfoCloseOrder(final boolean closeNewest, final boolean xa) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
            TestDatabase.H2.configure(source, url);
            source.setTransactionManager(transactionManager);
            if (xa) {
                source.setXaDataSourceInstance(TestDatabase.H2.createXaDataSource(url));
            }
            transactionManager.begin();
            try (Connection owner = source.getConnection(); Connection middle = source.getConnection(); Connection newest = source.getConnection()) {
                owner.setClientInfo("ApplicationName", "owner");
                middle.setClientInfo("ApplicationName", "middle");
                newest.setClientInfo("ApplicationName", "newest");
                (closeNewest ? newest : middle).close();
                assertEquals(closeNewest ? "middle" : "newest", owner.getClientInfo("ApplicationName"));
                (closeNewest ? middle : newest).close();
                assertEquals("owner", owner.getClientInfo("ApplicationName"));
            } finally {
                transactionManager.rollback();
            }
        }
    }

    /** Dropping a sibling's client properties must preserve an unrelated property supplied by the connection factory. */
    @ParameterizedTest
    @CsvSource({"true, shared", "false, shared", "false, single", "false, bulk"})
    void testFactoryClientInfoAfterSiblingDetaches(final boolean closeDuringTransaction, final String write) throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(xa, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                if ("single".equals(write)) {
                    other.setClientInfo("ClientUser", "temporary");
                } else if ("bulk".equals(write)) {
                    final Properties properties = new Properties();
                    properties.setProperty("ClientUser", "temporary");
                    other.setClientInfo(properties);
                }
                transactionManager.begin();
                try {
                    assertEquals("factory", owner.getClientInfo("ApplicationName"));
                    if ("shared".equals(write)) {
                        other.setClientInfo("ClientUser", "temporary");
                    } else {
                        other.getAutoCommit();
                    }
                    assertEquals("temporary", owner.getClientInfo("ClientUser"));
                    if (closeDuringTransaction) {
                        other.close();
                        assertNull(owner.getClientInfo("ClientUser"));
                        assertEquals("factory", owner.getClientInfo("ApplicationName"));
                    }
                } finally {
                    transactionManager.commit();
                }
                assertNull(owner.getClientInfo("ClientUser"));
                assertEquals("factory", owner.getClientInfo("ApplicationName"));
                if (!closeDuringTransaction) {
                    assertEquals("temporary", other.getClientInfo("ClientUser"));
                    assertEquals("bulk".equals(write) ? null : "factory", other.getClientInfo("ApplicationName"));
                }
            }
        }
    }

    /** Once a temporary writer leaves, the surviving handle must see its own client settings again. */
    @ParameterizedTest
    @CsvSource({"true, single", "false, single", "true, bulk", "false, bulk", "true, empty", "false, empty",
        "true, private", "false, private", "true, owner", "false, owner"})
    void testRestoreOverwrittenClientInfo(final boolean closeDuringTransaction, final String write) throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(xa, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                if ("owner".equals(write)) {
                    owner.setClientInfo("ApplicationName", "owner");
                }
                if ("private".equals(write)) {
                    other.setClientInfo("ApplicationName", "temporary");
                }
                final String original = owner.getClientInfo("ApplicationName");
                transactionManager.begin();
                try {
                    assertEquals(original, owner.getClientInfo("ApplicationName"));
                    if ("bulk".equals(write) || "empty".equals(write)) {
                        final Properties properties = new Properties();
                        if ("bulk".equals(write)) {
                            properties.setProperty("ClientUser", "temporary");
                        }
                        other.setClientInfo(properties);
                        assertNull(owner.getClientInfo("ApplicationName"));
                    } else {
                        if ("private".equals(write)) {
                            other.getAutoCommit();
                        } else {
                            other.setClientInfo("ApplicationName", "temporary");
                        }
                        assertEquals("temporary", owner.getClientInfo("ApplicationName"));
                    }
                    if (closeDuringTransaction) {
                        other.close();
                        assertEquals(original, owner.getClientInfo("ApplicationName"));
                    }
                } finally {
                    transactionManager.rollback();
                }
                assertEquals(original, owner.getClientInfo("ApplicationName"));
                assertNull(owner.getClientInfo("ClientUser"));
            }
        }
    }

    /** A failed session switch must undo any properties the driver applied before rejecting the join. */
    @Test
    void testClientInfoFailureOnJoiningTransaction() throws Exception {
        final AtomicBoolean reject = new AtomicBoolean();
        final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
        final XAConnectionFactory xa = new LocalXAConnectionFactory(transactionManager, () -> DriverManager.getConnection(url, "sa", ""));
        final ConnectionFactory connections = () -> new DelegatingConnection<Connection>(xa.createConnection()) {
            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                super.setClientInfo(name, value);
                if (reject.getAndSet(false)) {
                    throw new SQLClientInfoException();
                }
            }
        };
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                owner.setClientInfo("ApplicationName", "owner");
                other.setClientInfo("ApplicationName", "private");
                other.setClientInfo("ClientUser", "private");
                transactionManager.begin();
                try {
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    reject.set(true);
                    assertThrows(SQLClientInfoException.class, () -> other.getClientInfo("ClientUser"));
                    assertNull(owner.getClientInfo("ClientUser"));
                    assertEquals("owner", owner.getClientInfo("ApplicationName"));
                } finally {
                    transactionManager.rollback();
                }
                assertEquals("private", other.getClientInfo("ApplicationName"));
                assertEquals("private", other.getClientInfo("ClientUser"));
                assertEquals("owner", owner.getClientInfo("ApplicationName"));
            }
            assertEquals(0, sessions.getNumActive());
        }
    }

    /** Failed bulk updates can leave some values unchanged and apply others without reporting which failed. */
    @ParameterizedTest
    @ValueSource(strings = {"null", "empty", "explicit", "unchanged"})
    void testDriverRejectedClientInfo(final String report) throws Exception {
        final String url = TestDatabase.H2.newUrl() + ";MODE=MySQL";
        final XAConnectionFactory xa = new LocalXAConnectionFactory(transactionManager, () -> DriverManager.getConnection(url, "sa", ""));
        final ConnectionFactory connections = () -> new DelegatingConnection<Connection>(xa.createConnection()) {
            @Override
            public void setClientInfo(final Properties properties) throws SQLClientInfoException {
                if (properties.containsKey("ClientUser")) {
                    super.setClientInfo("ClientUser", properties.getProperty("ClientUser"));
                    if ("explicit".equals(report)) {
                        throw new SQLClientInfoException("Rejected", Collections.singletonMap("ApplicationName", ClientInfoStatus.REASON_VALUE_INVALID));
                    }
                    throw new SQLClientInfoException("Rejected", "null".equals(report) ? null : Collections.emptyMap());
                }
                super.setClientInfo(properties);
            }
        };
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            transactionManager.begin();
            try (Connection first = source.getConnection(); Connection second = source.getConnection()) {
                second.setClientInfo("ApplicationName", "survivor");
                final Properties info = new Properties();
                info.setProperty("ApplicationName", "unchanged".equals(report) ? "survivor" : "rejected");
                info.setProperty("ClientUser", "accepted");
                assertThrows(SQLClientInfoException.class, () -> first.setClientInfo(info));
                assertEquals("survivor", second.getClientInfo("ApplicationName"));
                assertEquals("accepted", second.getClientInfo("ClientUser"));
                first.close();
                assertEquals("survivor", second.getClientInfo("ApplicationName"));
                assertNull(second.getClientInfo("ClientUser"));
            } finally {
                transactionManager.rollback();
            }
        }
    }

    /** A failed write may change or clear the previous value, even when the driver reports the property as rejected. */
    @ParameterizedTest
    @CsvSource({
        "single, ApplicationName, temporary, false, true", "single, ApplicationName, temporary, false, false",
        "bulk, ClientUser, rejected, true, true", "bulk, ClientUser, rejected, true, false",
        "bulk, ApplicationName, owner, false, true", "bulk, ApplicationName, owner, false, false",
        "bulk, ApplicationName, rejected, true, true", "bulk, ApplicationName, rejected, true, false",
        "bulk, ApplicationName, owner, true, true", "bulk, ApplicationName, owner, true, false"
    })
    void testPartialClientInfoCleanup(final String setter, final String property, final String requested, final boolean reported,
            final boolean closeDuringTransaction) throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final boolean single = "single".equals(setter);
        final AtomicBoolean reject = new AtomicBoolean();
        final SQLClientInfoException failure = new SQLClientInfoException("Partly applied",
                reported ? Collections.singletonMap(property, ClientInfoStatus.REASON_VALUE_INVALID) : Collections.emptyMap());
        final ConnectionFactory connections = () -> new DelegatingConnection<Connection>(xa.createConnection()) {
            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                super.setClientInfo(name, value);
                if ("temporary".equals(value)) {
                    throw failure;
                }
            }

            @Override
            public void setClientInfo(final Properties values) throws SQLClientInfoException {
                if (reject.getAndSet(false)) {
                    super.setClientInfo(new Properties());
                    throw failure;
                }
                super.setClientInfo(values);
            }
        };
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            transactionManager.begin();
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                try {
                    owner.setClientInfo("ApplicationName", "owner");
                    assertSame(failure, assertThrows(SQLClientInfoException.class, () -> {
                        if (single) {
                            other.setClientInfo(property, requested);
                        } else {
                            final Properties properties = new Properties();
                            properties.setProperty(property, requested);
                            reject.set(true);
                            other.setClientInfo(properties);
                        }
                    }));
                    if (single || "ClientUser".equals(property)) {
                        assertEquals(single ? requested : null, owner.getClientInfo("ApplicationName"));
                    }
                    if (closeDuringTransaction) {
                        other.close();
                        assertEquals("owner", owner.getClientInfo("ApplicationName"));
                    }
                } finally {
                    transactionManager.rollback();
                }
                assertEquals("owner", owner.getClientInfo("ApplicationName"));
            }
        }
    }

    /** A failed verification read must not let a partially applied client setting outlive its writer. */
    @ParameterizedTest
    @CsvSource({"private, false", "private, true", "close, false", "close, true", "commit, false", "commit, true"})
    void testUnconfirmedClientInfo(final String phase, final boolean failBothReads) throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final SQLClientInfoException failure = new SQLClientInfoException("Partly applied", Collections.emptyMap());
        final SQLException readFailure = new SQLException("Cannot read individual property");
        final SQLException allFailure = new SQLException("Cannot read properties");
        final AtomicBoolean verifying = new AtomicBoolean();
        final ConnectionFactory connections = () -> new DelegatingConnection<Connection>(xa.createConnection()) {
            @Override
            public Properties getClientInfo() throws SQLException {
                if (verifying.get() && failBothReads) {
                    throw allFailure;
                }
                return super.getClientInfo();
            }

            @Override
            public String getClientInfo(final String name) throws SQLException {
                if (verifying.get()) {
                    throw readFailure;
                }
                return super.getClientInfo(name);
            }

            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                super.setClientInfo(name, value);
                if ("temporary".equals(value)) {
                    verifying.set(true);
                    throw failure;
                }
            }
        };
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                final boolean beforeJoin = "private".equals(phase);
                if (!beforeJoin) {
                    transactionManager.begin();
                }
                try {
                    if (!beforeJoin) {
                        owner.setClientInfo("ApplicationName", "owner");
                    }
                    assertSame(failure, assertThrows(SQLClientInfoException.class, () -> other.setClientInfo("ApplicationName", "temporary")));
                    verifying.set(false);
                    if (beforeJoin) {
                        transactionManager.begin();
                        other.getAutoCommit();
                        assertEquals(failBothReads ? "factory" : "temporary", owner.getClientInfo("ApplicationName"));
                    } else if (!failBothReads) {
                        assertEquals("temporary", owner.getClientInfo("ApplicationName"));
                    }
                    if (!"commit".equals(phase)) {
                        other.close();
                        assertEquals(beforeJoin ? "factory" : "owner", owner.getClientInfo("ApplicationName"));
                    }
                } finally {
                    verifying.set(false);
                    if (transactionManager.getTransaction() != null) {
                        transactionManager.commit();
                    }
                }
                assertEquals(beforeJoin ? "factory" : "owner", owner.getClientInfo("ApplicationName"));
                assertEquals(failBothReads ? 2 : 1, failure.getSuppressed().length);
                assertSame(readFailure, failure.getSuppressed()[0]);
                if (failBothReads) {
                    assertSame(allFailure, failure.getSuppressed()[1]);
                }
            }
            assertEquals(0, sessions.getNumActive());
        }
    }

    /** An unsuccessful restoration must be retried before shared session state can be observed again. */
    @ParameterizedTest
    @CsvSource({"false, read", "true, read", "false, checkout", "true, checkout", "false, write", "true, write", "false, bulk", "true, bulk"})
    void testRetryClientInfoCleanup(final boolean failJoin, final String operation) throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final AtomicBoolean reject = new AtomicBoolean();
        final SQLClientInfoException failure = new SQLClientInfoException("Reset failed", Collections.emptyMap());
        final ConnectionFactory connections = () -> new DelegatingConnection<Connection>(xa.createConnection()) {
            @Override
            public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
                super.setClientInfo(name, value);
                if (failJoin && reject.get() && "temporary".equals(value)) {
                    throw new SQLClientInfoException("Join failed", Collections.emptyMap());
                }
            }

            @Override
            public void setClientInfo(final Properties values) throws SQLClientInfoException {
                if (reject.get()) {
                    throw failure;
                }
                super.setClientInfo(values);
            }
        };
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(connections, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection(); Connection other = source.getConnection()) {
                if (failJoin) {
                    other.setClientInfo("ClientUser", "temporary");
                }
                transactionManager.begin();
                try {
                    owner.setClientInfo("ApplicationName", "owner");
                    if (failJoin) {
                        reject.set(true);
                        final SQLException join = assertThrows(SQLException.class, other::getAutoCommit);
                        assertEquals("Join failed", join.getMessage());
                        assertSame(failure, join.getSuppressed()[0]);
                    } else {
                        other.setClientInfo("ClientUser", "temporary");
                        reject.set(true);
                        assertSame(failure, assertThrows(SQLClientInfoException.class, other::close));
                    }
                    if ("checkout".equals(operation)) {
                        assertThrows(SQLException.class, source::getConnection);
                    } else if ("write".equals(operation)) {
                        assertSame(failure, assertThrows(SQLClientInfoException.class, () -> owner.setClientInfo("ClientUser", "temporary")));
                    } else if ("bulk".equals(operation)) {
                        final Properties properties = new Properties();
                        properties.setProperty("ClientUser", "temporary");
                        assertSame(failure, assertThrows(SQLClientInfoException.class, () -> owner.setClientInfo(properties)));
                    } else {
                        assertSame(failure, assertThrows(SQLClientInfoException.class, () -> owner.getClientInfo("ClientUser")));
                    }
                    reject.set(false);
                    try (Connection next = source.getConnection()) {
                        assertNull(next.getClientInfo("ClientUser"));
                        assertEquals("owner", next.getClientInfo("ApplicationName"));
                    }
                } finally {
                    reject.set(false);
                    transactionManager.rollback();
                }
                assertNull(owner.getClientInfo("ClientUser"));
            }
            assertEquals(0, sessions.getNumActive());
        }
    }

    /** When the original owner closes inside a transaction, its private settings no longer mask the factory defaults. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testPrivateOwnerReleasesClientInfo(final boolean bulk) throws Exception {
        final XAConnectionFactory xa = createClientInfoFactory();
        final PoolableConnectionFactory factory = new PoolableConnectionFactory(xa, null);
        try (GenericObjectPool<PoolableConnection> sessions = new GenericObjectPool<>(factory);
                ManagedDataSource<PoolableConnection> source = new ManagedDataSource<>(sessions, xa.getTransactionRegistry())) {
            factory.setPool(sessions);
            try (Connection owner = source.getConnection()) {
                if (bulk) {
                    owner.setClientInfo(new Properties());
                } else {
                    owner.setClientInfo("ApplicationName", "private");
                }
                transactionManager.begin();
                try {
                    assertEquals(bulk ? null : "private", owner.getClientInfo("ApplicationName"));
                    try (Connection sibling = source.getConnection()) {
                        sibling.setClientInfo("ClientUser", "sibling");
                        owner.close();
                        assertEquals("factory", sibling.getClientInfo("ApplicationName"));
                        assertEquals("sibling", sibling.getClientInfo("ClientUser"));
                    }
                } finally {
                    transactionManager.commit();
                }
            }
        }
    }

    /** A rejected update on a suspended transaction never reached the driver and cannot transfer client property ownership. */
    @Test
    void testRejectedClientInfoDuringSuspension() throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            TestDatabase.H2.configure(source, TestDatabase.H2.newUrl() + ";MODE=MySQL");
            source.setTransactionManager(transactionManager);
            transactionManager.begin();
            try (Connection first = source.getConnection(); Connection second = source.getConnection()) {
                second.setClientInfo("ApplicationName", "survivor");
                final Properties properties = new Properties();
                properties.setProperty("ApplicationName", "rejected");
                final Transaction suspended = transactionManager.suspend();
                try {
                    final SQLClientInfoException failure = assertThrows(SQLClientInfoException.class, () -> first.setClientInfo(properties));
                    assertTrue(failure.getFailedProperties().containsKey("ApplicationName"));
                } finally {
                    transactionManager.resume(suspended);
                }
                first.close();
                assertEquals("survivor", second.getClientInfo("ApplicationName"));
            } finally {
                transactionManager.rollback();
            }
        }
    }

    /** Cursor writes must enlist a private session or reject a shared cursor detached at transaction completion. */
    @ParameterizedTest
    @CsvSource({"false, update", "true, update", "false, insert", "true, insert", "false, delete", "true, delete", "false, detached", "true, detached"})
    void testCursorWriteInTransaction(final boolean xa, final String operation) throws Exception {
        try (BasicManagedDataSource source = new BasicManagedDataSource()) {
            final String url = TestDatabase.H2.newUrl();
            TestDatabase.H2.configure(source, url);
            source.setTransactionManager(transactionManager);
            if (xa) {
                source.setXaDataSourceInstance(TestDatabase.H2.createXaDataSource(url));
            }
            try (Connection setup = source.getConnection(); Statement sql = setup.createStatement()) {
                sql.execute("CREATE TABLE sample(id INT PRIMARY KEY, marker INT)");
                sql.execute("INSERT INTO sample VALUES (1, 42)");
            }
            final boolean shared = "detached".equals(operation);
            if (shared) {
                transactionManager.begin();
            }
            try (Connection owner = shared ? source.getConnection() : null; Connection handle = source.getConnection();
                    Statement statement = handle.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_UPDATABLE);
                    ResultSet rows = statement.executeQuery("SELECT * FROM sample")) {
                assertTrue(rows.next());
                if (shared) {
                    assertFalse(owner.getAutoCommit());
                    transactionManager.commit();
                }
                transactionManager.begin();
                try {
                    switch (operation) {
                    case "delete":
                        rows.deleteRow();
                        break;
                    case "insert":
                        rows.moveToInsertRow();
                        rows.updateInt(1, 2);
                        rows.updateInt(2, 13);
                        rows.insertRow();
                        break;
                    case "update":
                        rows.updateInt(2, 13);
                        rows.updateRow();
                        break;
                    case "detached":
                        rows.updateInt(2, 13);
                        assertThrows(SQLException.class, rows::updateRow);
                        break;
                    default:
                        throw new IllegalArgumentException(operation);
                    }
                } finally {
                    transactionManager.rollback();
                }
                try (Connection check = source.getConnection(); Statement query = check.createStatement();
                        ResultSet result = query.executeQuery("SELECT marker FROM sample")) {
                    assertTrue(result.next());
                    assertEquals(42, result.getInt(1));
                    assertFalse(result.next());
                }
            } finally {
                if (transactionManager.getTransaction() != null) {
                    transactionManager.rollback();
                }
            }
        }
    }
}
