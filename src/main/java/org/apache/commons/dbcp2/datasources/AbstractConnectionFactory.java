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

package org.apache.commons.dbcp2.datasources;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import javax.sql.ConnectionPoolDataSource;
import javax.sql.PooledConnection;

import org.apache.commons.dbcp2.Utils;
import org.apache.commons.pool2.PooledObject;

/**
 * Abstracts services for connection factories in this package.
 */
class AbstractConnectionFactory {

    protected final ConnectionPoolDataSource cpds;
    private final Supplier<Duration> loginTimeoutSupplier;
    protected final Duration maxConnDuration;
    protected final boolean rollbackAfterValidation;

    /**
     * Map of PooledConnectionAndInfo instances
     */
    protected final Map<PooledConnection, PooledConnectionAndInfo> pcMap = new ConcurrentHashMap<>();

    /** A validation in progress maps to true if the driver has signaled a fatal error during the check. */
    protected final Map<PooledConnection, Boolean> validationErrors = new ConcurrentHashMap<>();
    protected final String validationQuery;
    protected final Duration validationQueryTimeoutDuration;

    /**
     * Constructs a connection factory with validation, lifetime, and live login timeout settings.
     *
     * @param cpds the provider from which to obtain pooled connections.
     * @param validationQuery the validation query, or {@code null} to use {@link Connection#isValid(int)}.
     * @param validationQueryTimeoutDuration the timeout for connection validation.
     * @param rollbackAfterValidation whether to roll back after executing the validation query.
     * @param maxConnDuration the maximum connection lifetime, not null; zero or a negative duration disables the limit.
     * @param loginTimeoutSupplier the supplier of the current login timeout, not null; a supplied {@code null} preserves the provider setting.
     * @throws NullPointerException Thrown if maxConnDuration or loginTimeoutSupplier is null.
     */
    AbstractConnectionFactory(final ConnectionPoolDataSource cpds, final String validationQuery, final Duration validationQueryTimeoutDuration,
            final boolean rollbackAfterValidation, final Duration maxConnDuration, Supplier<Duration> loginTimeoutSupplier) {
        this.cpds = cpds;
        this.validationQuery = validationQuery;
        this.validationQueryTimeoutDuration = validationQueryTimeoutDuration;
        this.rollbackAfterValidation = rollbackAfterValidation;
        this.maxConnDuration = Objects.requireNonNull(maxConnDuration, "maxConnDuration");
        this.loginTimeoutSupplier = Objects.requireNonNull(loginTimeoutSupplier, "loginTimeoutSupplier");
    }

    /**
     * Gets a pooled connection using the supplied credentials and the current login timeout.
     *
     * @param userPassKey the credentials, not null; a null user name selects the provider's default credentials.
     * @return the pooled connection returned by the provider.
     * @throws SQLException Thrown if provider access fails, waiting for the provider lock times out, or the wait is interrupted.
     * @throws NullPointerException Thrown if userPassKey is null.
     * @since 2.15.0
     */
    protected PooledConnection getPooledConnection(final UserPassKey userPassKey) throws SQLException {
        return ConnectionPoolDataSourceUtils.getPooledConnection(cpds, userPassKey.getUserName(), userPassKey.getPassword(), loginTimeoutSupplier.get());
    }

    /**
     * Converts a duration to seconds where a duration less than one second becomes 1 second.
     *
     * @param duration The duration to convert.
     * @return A duration to seconds where a duration less than one second becomes 1 second.
     * @throws ArithmeticException Thrown if the query validation timeout does not fit as seconds in an int.
     */
    private int toSeconds(final Duration duration) {
        if (duration.isNegative() || duration.isZero()) {
            return 0;
        }
        final long seconds = validationQueryTimeoutDuration.getSeconds();
        return seconds != 0 ? Math.toIntExact(seconds) : 1;
    }

    protected void validateLifetime(final PooledObject<PooledConnectionAndInfo> pooledObject) throws SQLException {
        Utils.validateLifetime(pooledObject, maxConnDuration);
    }

    public boolean validateObject(final PooledObject<PooledConnectionAndInfo> pooledObject) {
        try {
            validateLifetime(pooledObject);
        } catch (final Exception e) {
            return false;
        }
        final PooledConnection pooledConn = pooledObject.getObject().getPooledConnection();
        final int timeoutSeconds = toSeconds(validationQueryTimeoutDuration);
        boolean valid;
        // The pool owns destruction during validation. Record fatal events even if the driver does not throw.
        validationErrors.put(pooledConn, Boolean.FALSE);
        try (Connection conn = pooledConn.getConnection()) {
            if (validationQuery == null) {
                valid = conn.isValid(timeoutSeconds);
            } else {
                try (Statement stmt = conn.createStatement()) {
                    if (timeoutSeconds > 0) {
                        stmt.setQueryTimeout(timeoutSeconds);
                    }
                    try (ResultSet rset = stmt.executeQuery(validationQuery)) {
                        valid = rset.next(); // NOPMD - CheckResultSet: the result determines the returned connection validity.
                        if (rollbackAfterValidation) {
                            conn.rollback();
                        }
                    }
                }
            }
        } catch (final SQLException | RuntimeException e) {
            valid = false;
        } finally {
            if (Boolean.TRUE.equals(validationErrors.remove(pooledConn))) {
                valid = false;
            }
        }
        return valid;
    }

}
