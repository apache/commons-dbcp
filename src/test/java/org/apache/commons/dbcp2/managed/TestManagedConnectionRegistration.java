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
package org.apache.commons.dbcp2.managed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Properties;

import javax.transaction.RollbackException;
import javax.transaction.Status;
import javax.transaction.Synchronization;
import javax.transaction.SystemException;
import javax.transaction.Transaction;
import javax.transaction.TransactionSynchronizationRegistry;
import javax.transaction.xa.XAResource;

import org.apache.commons.dbcp2.Constants;
import org.apache.commons.dbcp2.DriverConnectionFactory;
import org.apache.commons.dbcp2.PoolableConnection;
import org.apache.commons.dbcp2.PoolableConnectionFactory;
import org.apache.commons.dbcp2.TesterDriver;
import org.apache.commons.dbcp2.transaction.TransactionAdapter;
import org.apache.commons.dbcp2.transaction.TransactionManagerAdapter;
import org.apache.commons.dbcp2.transaction.TransactionSynchronizationRegistryAdapter;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests connection ownership and recovery after transaction registration failures.
 */
class TestManagedConnectionRegistration {

    /**
     * Provides a real connection pool and transaction registry with controllable transaction and pool failures.
     */
    private static final class Fixture implements AutoCloseable {
        private final List<Synchronization> synchronizations = new ArrayList<>();
        private final SystemException registrationFailure = new SystemException("Cannot register transaction synchronization");
        private final IllegalStateException interposedFailure = new IllegalStateException("Cannot register interposed synchronization");
        private final boolean interposed;
        private final GenericObjectPool<PoolableConnection> pool;
        private final TransactionRegistry registry;
        private Transaction activeTransaction;
        private int status = Status.STATUS_ACTIVE;
        private boolean failRegistration;
        private boolean failEnlistment;
        private boolean failInvalidation;
        private boolean failReturn;
        private final Transaction transaction = new TransactionAdapter() {
            @Override
            public boolean enlistResource(final XAResource resource) throws RollbackException {
                if (status == Status.STATUS_MARKED_ROLLBACK) {
                    throw new RollbackException();
                }
                return !failEnlistment;
            }

            @Override
            public int getStatus() {
                return status;
            }

            @Override
            public void registerSynchronization(final Synchronization synchronization) throws RollbackException, SystemException {
                if (status == Status.STATUS_MARKED_ROLLBACK) {
                    throw new RollbackException();
                }
                if (failRegistration) {
                    throw registrationFailure;
                }
                synchronizations.add(synchronization);
            }
        };

        /**
         * Constructs a fixture using the requested synchronization registration mechanism.
         *
         * @param interposed whether to register interposed synchronizations.
         */
        private Fixture(final boolean interposed) {
            this.interposed = interposed;
            final TransactionManagerAdapter manager = new TransactionManagerAdapter() {
                @Override
                public Transaction getTransaction() {
                    return activeTransaction;
                }
            };
            final TransactionSynchronizationRegistry synchronizationRegistry = interposed ? new TransactionSynchronizationRegistryAdapter() {
                @Override
                public void registerInterposedSynchronization(final Synchronization synchronization) {
                    if (failRegistration) {
                        throw interposedFailure;
                    }
                    synchronizations.add(synchronization);
                }
            } : null;
            final Properties properties = new Properties();
            properties.setProperty(Constants.KEY_USER, "userName");
            properties.setProperty(Constants.KEY_PASSWORD, "password");
            final LocalXAConnectionFactory xaFactory = new LocalXAConnectionFactory(manager, synchronizationRegistry,
                    new DriverConnectionFactory(new TesterDriver(), "jdbc:apache:commons:testdriver", properties));
            registry = xaFactory.getTransactionRegistry();
            final PoolableConnectionFactory factory = new PoolableConnectionFactory(xaFactory, null);
            pool = new GenericObjectPool<PoolableConnection>(factory) {
                @Override
                public void invalidateObject(final PoolableConnection connection) throws Exception {
                    super.invalidateObject(connection);
                    if (failInvalidation) {
                        throw new SQLException("Cannot finish invalidating connection");
                    }
                }

                @Override
                public void returnObject(final PoolableConnection connection) {
                    if (failReturn) {
                        throw new IllegalStateException("Cannot return connection");
                    }
                    super.returnObject(connection);
                }
            };
            factory.setPool(pool);
            pool.setMaxTotal(2);
            pool.setMaxWait(Duration.ofMillis(100));
        }

        /**
         * Associates the transaction with subsequent connection operations.
         */
        private void beginTransaction() {
            activeTransaction = transaction;
        }

        @Override
        public void close() {
            try {
                completeTransaction();
            } finally {
                pool.close();
            }
        }

        /**
         * Completes the transaction and notifies its registered listeners.
         */
        private void completeTransaction() {
            activeTransaction = null;
            status = Status.STATUS_COMMITTED;
            synchronizations.forEach(synchronization -> synchronization.afterCompletion(status));
            synchronizations.clear();
        }

        /**
         * Gets the failure raised by the configured synchronization mechanism.
         *
         * @return the registration failure.
         */
        private Exception getRegistrationFailure() {
            return interposed ? interposedFailure : registrationFailure;
        }

        /**
         * Opens a managed connection with access to its delegate for assertions.
         *
         * @return the managed connection.
         * @throws SQLException if connection acquisition or registration fails.
         */
        private ManagedConnection<PoolableConnection> openConnection() throws SQLException {
            return new ManagedConnection<>(pool, registry, true);
        }
    }

    /** Completion on a background thread can precede disassociation from the application thread. */
    @Test
    void testCompletedTransactionCannotReclaimOwnerOnExecution() throws SQLException {
        try (Fixture fixture = new Fixture(false)) {
            fixture.beginTransaction();
            try (ManagedConnection<PoolableConnection> owner = fixture.openConnection(); Statement statement = owner.createStatement()) {
                fixture.status = Status.STATUS_ROLLEDBACK;
                fixture.synchronizations.forEach(synchronization -> synchronization.afterCompletion(fixture.status));
                fixture.synchronizations.clear();
                assertThrows(SQLException.class, () -> statement.execute("SELECT DUMMY FROM DUAL"));
                fixture.activeTransaction = null;
            }
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getReturnedCount());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testConnectionInvalidatedWhenListenerRegistrationFails(final boolean interposed) {
        try (Fixture fixture = new Fixture(interposed)) {
            fixture.beginTransaction();
            fixture.failRegistration = true;
            final SQLException failure = assertThrows(SQLException.class, fixture::openConnection);
            assertSame(fixture.getRegistrationFailure(), failure.getCause());
            assertEquals(1, fixture.pool.getBorrowedCount());
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getDestroyedCount());
        }
    }

    @Test
    void testExistingConnectionClearedWhenEnlistmentFails() throws SQLException {
        try (Fixture fixture = new Fixture(false); ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
            final PoolableConnection original = connection.getDelegate();
            fixture.beginTransaction();
            fixture.failEnlistment = true;
            assertThrows(SQLException.class, connection::createStatement);
            assertNull(connection.getDelegate());
            assertNull(connection.getTransactionContext());
            assertTrue(original.isClosed());
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getDestroyedCount());
            // Registration succeeded before enlistment failed, so its callback must be harmless.
            fixture.completeTransaction();
            connection.createStatement().close();
            assertNotSame(original, connection.getDelegate());
            connection.close();
            assertEquals(1, fixture.pool.getReturnedCount());
            assertEquals(0, fixture.pool.getNumActive());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testExistingConnectionRecoversAfterBorrowFailure(final boolean interposed) throws Exception {
        try (Fixture fixture = new Fixture(interposed); ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
            fixture.beginTransaction();
            fixture.failRegistration = true;
            assertThrows(SQLException.class, connection::createStatement);
            fixture.failRegistration = false;
            fixture.pool.setMaxTotal(1);
            fixture.pool.setMaxWait(Duration.ZERO);
            final PoolableConnection blocker = fixture.pool.borrowObject();
            try {
                final SQLException failure = assertThrows(SQLException.class, connection::createStatement);
                assertInstanceOf(NoSuchElementException.class, failure.getCause());
                assertNull(connection.getDelegate());
                assertNull(connection.getTransactionContext());
                assertEquals(1, fixture.pool.getNumActive());
            } finally {
                fixture.pool.returnObject(blocker);
            }
            connection.createStatement().close();
            assertEquals(3, fixture.pool.getBorrowedCount());
            connection.close();
            fixture.completeTransaction();
            assertEquals(2, fixture.pool.getReturnedCount());
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getDestroyedCount());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testExistingConnectionRecoversAfterListenerRegistrationFails(final boolean interposed) throws SQLException {
        try (Fixture fixture = new Fixture(interposed); ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
            final PoolableConnection original = connection.getDelegate();
            fixture.beginTransaction();
            fixture.failRegistration = true;
            assertSame(fixture.getRegistrationFailure(), assertThrows(SQLException.class, connection::createStatement).getCause());
            assertNull(connection.getDelegate());
            assertNull(connection.getTransactionContext());
            assertTrue(original.isClosed());
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getDestroyedCount());
            fixture.failRegistration = false;
            connection.createStatement().close();
            assertNotSame(original, connection.getDelegate());
            assertEquals(2, fixture.pool.getBorrowedCount());
            connection.close();
            fixture.completeTransaction();
            assertEquals(1, fixture.pool.getReturnedCount());
            assertEquals(0, fixture.pool.getNumActive());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testExistingConnectionRecoversAfterSharedListenerRegistrationFails(final boolean interposed) throws SQLException {
        try (Fixture fixture = new Fixture(interposed); ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
            fixture.beginTransaction();
            try (ManagedConnection<PoolableConnection> owner = fixture.openConnection()) {
                fixture.failRegistration = true;
                assertSame(fixture.getRegistrationFailure(), assertThrows(SQLException.class, connection::createStatement).getCause());
                assertNull(connection.getDelegate());
                assertNull(connection.getTransactionContext());
                assertEquals(2, fixture.pool.getBorrowedCount());
                assertEquals(1, fixture.pool.getReturnedCount());
                assertEquals(1, fixture.pool.getNumActive());
                assertEquals(0, fixture.pool.getDestroyedCount());
                // Repeated failure must remain a SQLException instead of dereferencing a null delegate.
                assertSame(fixture.getRegistrationFailure(), assertThrows(SQLException.class, connection::createStatement).getCause());
                fixture.failRegistration = false;
                connection.createStatement().close();
                assertSame(owner.getDelegate(), connection.getDelegate());
                connection.close();
                owner.close();
                fixture.completeTransaction();
                assertNull(connection.getDelegate());
                assertEquals(2, fixture.pool.getReturnedCount());
                assertEquals(0, fixture.pool.getNumActive());
                assertEquals(0, fixture.pool.getDestroyedCount());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testInvalidationFailurePreservesRegistrationCause(final boolean interposed) {
        try (Fixture fixture = new Fixture(interposed)) {
            fixture.beginTransaction();
            fixture.failRegistration = true;
            fixture.failInvalidation = true;
            final SQLException failure = assertThrows(SQLException.class, fixture::openConnection);
            assertSame(fixture.getRegistrationFailure(), failure.getCause());
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getDestroyedCount());
        }
    }

    @Test
    void testReturnFailureInvalidatesOnlyPreviousConnection() throws SQLException {
        try (Fixture fixture = new Fixture(false); ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
            fixture.beginTransaction();
            try (ManagedConnection<PoolableConnection> owner = fixture.openConnection()) {
                fixture.failReturn = true;
                connection.createStatement().close();
                assertSame(owner.getDelegate(), connection.getDelegate());
                assertEquals(1, fixture.pool.getDestroyedCount());
                assertEquals(1, fixture.pool.getNumActive());
                fixture.failReturn = false;
                connection.close();
                owner.close();
                fixture.completeTransaction();
                assertEquals(1, fixture.pool.getReturnedCount());
                assertEquals(0, fixture.pool.getNumActive());
            }
        }
    }

    /** A rollback-only transaction may refuse either synchronization registration or the subsequent resource enlistment. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testRollbackOnlyCannotExposeUnenlistedConnection(final boolean interposed) throws SQLException {
        try (Fixture fixture = new Fixture(interposed)) {
            fixture.beginTransaction();
            fixture.status = Status.STATUS_MARKED_ROLLBACK;
            try (ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
                final SQLException failure = assertThrows(SQLException.class, connection::createStatement);
                assertInstanceOf(RollbackException.class, failure.getCause());
                assertNull(fixture.registry.getActiveTransactionContext().getSharedConnection());
                assertNull(connection.getTransactionContext());
            }
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(1, fixture.pool.getReturnedCount());
        }
    }

    @Test
    void testRollbackOnlyRegistrationRetainsExistingHandling() throws SQLException {
        try (Fixture fixture = new Fixture(false)) {
            fixture.beginTransaction();
            fixture.status = Status.STATUS_MARKED_ROLLBACK;
            try (ManagedConnection<PoolableConnection> connection = fixture.openConnection()) {
                assertEquals(1, fixture.pool.getNumActive());
                assertEquals(0, fixture.pool.getDestroyedCount());
                fixture.activeTransaction = null;
                fixture.status = Status.STATUS_ROLLEDBACK;
                connection.createStatement().close();
            }
            assertEquals(1, fixture.pool.getReturnedCount());
            assertEquals(0, fixture.pool.getNumActive());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testSharedConnectionSurvivesListenerRegistrationFailure(final boolean interposed) throws SQLException {
        try (Fixture fixture = new Fixture(interposed)) {
            fixture.beginTransaction();
            try (ManagedConnection<PoolableConnection> owner = fixture.openConnection()) {
                fixture.failRegistration = true;
                assertSame(fixture.getRegistrationFailure(), assertThrows(SQLException.class, fixture::openConnection).getCause());
                owner.createStatement().close();
                assertEquals(1, fixture.pool.getBorrowedCount());
                assertEquals(1, fixture.pool.getNumActive());
                assertEquals(0, fixture.pool.getDestroyedCount());
                owner.close();
                fixture.completeTransaction();
                assertEquals(1, fixture.pool.getReturnedCount());
                assertEquals(0, fixture.pool.getNumActive());
            }
        }
    }

    /** A statement can run from another completion listener before this handle receives its own callback. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testSharedStatementDuringCompletion(final boolean ownerNotified) throws SQLException {
        try (Fixture fixture = new Fixture(false)) {
            fixture.beginTransaction();
            try (ManagedConnection<PoolableConnection> owner = fixture.openConnection();
                    ManagedConnection<PoolableConnection> shared = fixture.openConnection();
                    Statement previous = shared.createStatement()) {
                assertSame(owner.getDelegate(), shared.getDelegate());
                fixture.activeTransaction = null;
                fixture.status = Status.STATUS_ROLLEDBACK;
                if (ownerNotified) {
                    fixture.synchronizations.remove(0).afterCompletion(fixture.status);
                }
                assertThrows(SQLException.class, () -> previous.execute("SELECT DUMMY FROM DUAL"));
                assertNull(shared.getDelegate());
                assertEquals(1, fixture.pool.getBorrowedCount());
                fixture.synchronizations.forEach(synchronization -> synchronization.afterCompletion(fixture.status));
                fixture.synchronizations.clear();
                shared.createStatement().close();
                assertNotSame(owner.getDelegate(), shared.getDelegate());
                assertThrows(SQLException.class, () -> previous.execute("SELECT DUMMY FROM DUAL"));
            }
            assertEquals(0, fixture.pool.getNumActive());
            assertEquals(2, fixture.pool.getReturnedCount());
        }
    }
}
