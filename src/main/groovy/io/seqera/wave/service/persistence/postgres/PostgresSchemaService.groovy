/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2023-2024, Seqera Labs
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU Affero General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU Affero General Public License for more details.
 *
 *  You should have received a copy of the GNU Affero General Public License
 *  along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package io.seqera.wave.service.persistence.postgres

import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.micronaut.data.jdbc.runtime.JdbcOperations
import io.micronaut.jdbc.DataSourceResolver
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * Implements the PostgreSQL schema initialization
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@Requires(env='postgres')
@Singleton
@CompileStatic
class PostgresSchemaService {

    @Inject
    private JdbcOperations jdbcOperations

    @Inject
    private DataSource dataSource

    @Inject
    private DataSourceResolver dataSourceResolver

    final static private String ddl = '''
            -- BUILD entity 
            CREATE TABLE IF NOT EXISTS wave_build (
                id TEXT PRIMARY KEY,
                created_at TIMESTAMP DEFAULT NOW(),
                data JSONB NOT NULL
            );

            -- guarded: ALTER takes an ACCESS EXCLUSIVE lock before it evaluates IF NOT EXISTS, so
            -- on a later start it would block the table; the clause still covers two replicas
            -- reaching the ALTER together on the first one
            DO $$ BEGIN
                IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                        WHERE table_schema = current_schema() AND table_name = 'wave_build' AND column_name = 'org_key') THEN
                    ALTER TABLE wave_build ADD COLUMN IF NOT EXISTS org_key TEXT;
                END IF;
            END $$;

            -- guarded for the same reason as the ALTER above: CREATE INDEX takes a SHARE lock
            -- before it evaluates IF NOT EXISTS, which a concurrent build of the retention
            -- indexes blocks, and every writer then queues behind this statement
            DO $$ BEGIN
                IF to_regclass('wave_build_data_gin_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_build_data_gin_idx
                    ON wave_build USING GIN (data);
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_build_created_at_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_build_created_at_idx
                    ON wave_build (created_at);
                END IF;
            END $$;

            -- REQUEST entity 
            CREATE TABLE IF NOT EXISTS wave_request (
                id TEXT PRIMARY KEY,
                created_at TIMESTAMP DEFAULT NOW(),
                data JSONB NOT NULL
            );

            -- guarded: ALTER takes an ACCESS EXCLUSIVE lock before it evaluates IF NOT EXISTS, so
            -- on a later start it would block the table; the clause still covers two replicas
            -- reaching the ALTER together on the first one
            DO $$ BEGIN
                IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                        WHERE table_schema = current_schema() AND table_name = 'wave_request' AND column_name = 'org_key') THEN
                    ALTER TABLE wave_request ADD COLUMN IF NOT EXISTS org_key TEXT;
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_request_data_gin_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_request_data_gin_idx
                    ON wave_request USING GIN (data);
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_request_created_at_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_request_created_at_idx
                    ON wave_request (created_at);
                END IF;
            END $$;

            -- MIRROR entity 
            CREATE TABLE IF NOT EXISTS wave_mirror (
                id TEXT PRIMARY KEY,
                created_at TIMESTAMP DEFAULT NOW(),
                data JSONB NOT NULL
            );

            -- guarded: ALTER takes an ACCESS EXCLUSIVE lock before it evaluates IF NOT EXISTS, so
            -- on a later start it would block the table; the clause still covers two replicas
            -- reaching the ALTER together on the first one
            DO $$ BEGIN
                IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                        WHERE table_schema = current_schema() AND table_name = 'wave_mirror' AND column_name = 'org_key') THEN
                    ALTER TABLE wave_mirror ADD COLUMN IF NOT EXISTS org_key TEXT;
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_mirror_data_gin_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_mirror_data_gin_idx
                    ON wave_mirror USING GIN (data);
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_mirror_created_at_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_mirror_created_at_idx
                    ON wave_mirror (created_at);
                END IF;
            END $$;

            -- SCAN entity 
            CREATE TABLE IF NOT EXISTS wave_scan (
                id TEXT PRIMARY KEY,
                created_at TIMESTAMP DEFAULT NOW(),
                data JSONB NOT NULL
            );

            -- guarded: ALTER takes an ACCESS EXCLUSIVE lock before it evaluates IF NOT EXISTS, so
            -- on a later start it would block the table; the clause still covers two replicas
            -- reaching the ALTER together on the first one
            DO $$ BEGIN
                IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                        WHERE table_schema = current_schema() AND table_name = 'wave_scan' AND column_name = 'org_key') THEN
                    ALTER TABLE wave_scan ADD COLUMN IF NOT EXISTS org_key TEXT;
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_scan_start_time_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_scan_start_time_idx
                    ON wave_scan ((data->>'startTime'));
                END IF;
            END $$;

            DO $$ BEGIN
                IF to_regclass('wave_scan_created_at_idx') IS NULL THEN
                    CREATE INDEX IF NOT EXISTS wave_scan_created_at_idx
                    ON wave_scan (created_at);
                END IF;
            END $$;

            '''.stripIndent()

    /**
     * Partial: most rows have no organisation and are never selected by retention.
     *
     * These are built on tables that already hold data, unlike the indexes above, so each is
     * created concurrently - a plain CREATE INDEX holds a write lock for the whole build.
     */
    final static private Map<String,String> retentionIndexes = [
            wave_build_org_key_idx  : 'CREATE INDEX CONCURRENTLY IF NOT EXISTS wave_build_org_key_idx ON wave_build (org_key, created_at) WHERE org_key IS NOT NULL',
            wave_request_org_key_idx: 'CREATE INDEX CONCURRENTLY IF NOT EXISTS wave_request_org_key_idx ON wave_request (org_key, created_at) WHERE org_key IS NOT NULL',
            wave_mirror_org_key_idx : 'CREATE INDEX CONCURRENTLY IF NOT EXISTS wave_mirror_org_key_idx ON wave_mirror (org_key, created_at) WHERE org_key IS NOT NULL',
            wave_scan_org_key_idx   : 'CREATE INDEX CONCURRENTLY IF NOT EXISTS wave_scan_org_key_idx ON wave_scan (org_key, created_at) WHERE org_key IS NOT NULL',
    ]

    void create() {
        jdbcOperations.execute((conn)-> {
            try(final stmt = conn.createStatement()) {
                stmt.execute(ddl)
            }
            catch (SQLException e) {
                throw new RuntimeException("Failed to initialize PostgreSQL tables", e)
            }
        })
        createRetentionIndexes()
    }

    /** Arbitrary, and only has to differ from the other advisory locks this database takes */
    final static protected long RETENTION_INDEX_LOCK = 8262962

    /**
     * CONCURRENTLY cannot run inside a transaction, and the driver sends a multi-statement string
     * as one, so each statement goes on its own. A build that fails leaves the index behind marked
     * invalid, where IF NOT EXISTS would skip it for good - so an invalid one is dropped first.
     */
    protected void createRetentionIndexes() {
        // the injected connection is transaction-bound, so this one comes from the pool itself
        try(final conn = dataSourceResolver.resolve(dataSource).getConnection()) {
            conn.setAutoCommit(true)
            // an index still being built also reads invalid, so one builder at a time: without this
            // every other replica of a rolling deploy waits for that build, drops it and starts again
            if( !acquireIndexLock(conn) ) {
                log.debug "Another replica is building the retention indexes - skipping"
                return
            }
            try {
                for( Map.Entry<String,String> entry : retentionIndexes.entrySet() ) {
                    try(final stmt = conn.createStatement()) {
                        if( invalidIndex(stmt, entry.key) )
                            stmt.execute("DROP INDEX CONCURRENTLY IF EXISTS ${entry.key}".toString())
                        stmt.execute(entry.value)
                    }
                    catch (SQLException e) {
                        // the index only makes the retention queries fast, and the next start retries
                        // it: refusing to boot would take down a deployment not even using retention
                        log.warn "Unable to create the index '${entry.key}' - retention queries will do a sequential scan - cause: ${e.message}"
                    }
                }
            }
            finally {
                releaseIndexLock(conn)
            }
        }
        catch (SQLException e) {
            log.warn "Unable to create the retention indexes - retention queries will do a sequential scan - cause: ${e.message}"
        }
    }

    /** Not the blocking lock: a replica that waited would hold up the deploy for a build it does not need */
    private static boolean acquireIndexLock(Connection conn) {
        try(final stmt = conn.createStatement()) {
            try(final rs = stmt.executeQuery("SELECT pg_try_advisory_lock(${RETENTION_INDEX_LOCK})".toString())) {
                return rs.next() && rs.getBoolean(1)
            }
        }
    }

    private static void releaseIndexLock(Connection conn) {
        try(final stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_advisory_unlock(${RETENTION_INDEX_LOCK})".toString())
        }
        catch (SQLException e) {
            // closing a pooled connection returns it to the pool without ending the session, so an
            // unlock that fails leaves the lock held and no replica builds the indexes again
            log.warn "Unable to release the retention index lock - no replica will build the retention indexes until this connection is closed - cause: ${e.message}"
        }
    }

    private static boolean invalidIndex(Statement stmt, String name) {
        try(final rs = stmt.executeQuery("SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass('${name}')".toString())) {
            return rs.next() && !rs.getBoolean(1)
        }
    }

    void deleteAll() {
        final stm = '''\
        DELETE FROM wave_build;
        DELETE FROM wave_request;
        DELETE FROM wave_mirror;
        DELETE FROM wave_scan;
        '''.stripIndent()

        jdbcOperations.execute((conn)-> {
            try(final stmt = conn.createStatement()) {
                stmt.execute(stm)
            }
            catch (SQLException e) {
                throw new RuntimeException("Failed to truncate PostgreSQL tables", e)
            }
        })
    }
}
