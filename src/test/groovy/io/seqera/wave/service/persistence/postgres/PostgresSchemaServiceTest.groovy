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


import spock.lang.Specification

import javax.sql.DataSource

import io.micronaut.context.annotation.Property
import io.micronaut.jdbc.DataSourceResolver
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
// not transactional: the indexes are built concurrently, which cannot run inside a transaction
@MicronautTest(environments = 'postgres', startApplication = false, transactional = false)
@Property(name = "datasources.default.driver-class-name", value = "org.testcontainers.jdbc.ContainerDatabaseDriver")
@Property(name = "datasources.default.url", value = "jdbc:tc:postgresql:16.14:///db")
class PostgresSchemaServiceTest extends Specification {

    @Inject
    DataSource dataSource

    @Inject
    DataSourceResolver dataSourceResolver

    @Inject
    PostgresSchemaService dbInitService


    def "should create tables successfully"() {
        when:
        dbInitService.create()

        then: "the tables exist"
        query("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
                .containsAll(["wave_build", "wave_request", "wave_scan", "wave_mirror"])
    }

    def "should create the retention indexes and leave them valid when run again"() {
        when: 'the schema is initialised twice, as a restart of the same version does'
        start()
        start()

        then: 'each one exists and is valid, so the planner can use it'
        validOrgKeyIndexes() == ['wave_build_org_key_idx', 'wave_mirror_org_key_idx', 'wave_request_org_key_idx', 'wave_scan_org_key_idx']
    }

    def "should rebuild an index left invalid by a failed concurrent build"() {
        given:
        start()
        and: 'the state a failed CREATE INDEX CONCURRENTLY leaves behind'
        query("UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'wave_build_org_key_idx'::regclass")

        when: 'the next start finds it'
        start()

        then: 'it is dropped and built again, rather than skipped by IF NOT EXISTS for good'
        'wave_build_org_key_idx' in validOrgKeyIndexes()
    }

    def "should leave the indexes to the replica already building them"() {
        given:
        start()
        and: 'another replica holds the lock and is mid-build, which reads the same as invalid'
        def other = dataSourceResolver.resolve(dataSource).getConnection()
        other.createStatement().execute("SELECT pg_try_advisory_lock(${PostgresSchemaService.RETENTION_INDEX_LOCK})".toString())
        query("UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'wave_build_org_key_idx'::regclass")

        when:
        start()

        then: 'this one does not drop and rebuild the index under it'
        !('wave_build_org_key_idx' in validOrgKeyIndexes())

        cleanup: 'the session outlives close(), so the lock has to go back explicitly'
        other.createStatement().execute("SELECT pg_advisory_unlock(${PostgresSchemaService.RETENTION_INDEX_LOCK})".toString())
        other.close()
    }

    def "should not wait on a reader when the org_key column is already there"() {
        given: 'the column exists, as it does on every start after the first'
        dbInitService.create()
        and: 'a reader holding ACCESS SHARE on wave_build, as a long query would'
        def reader = dataSourceResolver.resolve(dataSource).getConnection()
        reader.setAutoCommit(false)
        reader.createStatement().executeQuery('SELECT 1 FROM wave_build LIMIT 1')

        when: 'the next replica starts while that query is still open'
        def done = new java.util.concurrent.atomic.AtomicBoolean(false)
        def t = new Thread({ -> dbInitService.create(); done.set(true) })
        t.start()
        t.join(10_000)

        then: 'it does not queue behind the reader - an unguarded ALTER would block here'
        done.get()

        cleanup:
        reader.rollback()
        reader.close()
    }

    def "should not wait on a concurrent build of the retention indexes"() {
        given:
        dbInitService.create()
        and: 'another replica mid-build: it holds the index lock and the table lock such a build takes'
        def other = dataSourceResolver.resolve(dataSource).getConnection()
        other.setAutoCommit(false)
        other.createStatement().execute("SELECT pg_advisory_lock(${PostgresSchemaService.RETENTION_INDEX_LOCK})".toString())
        other.createStatement().execute('LOCK TABLE wave_build IN SHARE UPDATE EXCLUSIVE MODE')

        when: 'a replica starts while that build is still running'
        def done = new java.util.concurrent.atomic.AtomicBoolean(false)
        def t = new Thread({ -> dbInitService.create(); done.set(true) })
        t.start()
        t.join(10_000)

        then: 'its startup DDL does not queue behind the build - an unguarded CREATE INDEX would block here'
        done.get()

        cleanup:
        other.rollback()
        other.createStatement().execute("SELECT pg_advisory_unlock(${PostgresSchemaService.RETENTION_INDEX_LOCK})".toString())
        other.close()
    }

    def "should survive two replicas reaching the org_key column together"() {
        given: 'the column is missing, as it is on the first start of this version'
        dbInitService.create()
        query('ALTER TABLE wave_build DROP COLUMN IF EXISTS org_key CASCADE')
        and: 'another replica that has queued its ALTER and not committed yet'
        def other = dataSourceResolver.resolve(dataSource).getConnection()
        other.setAutoCommit(false)
        other.createStatement().execute('ALTER TABLE wave_build ADD COLUMN org_key TEXT')

        when: 'this one reads no column either, so it queues behind that ALTER'
        def error = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def t = new Thread({ -> try { dbInitService.create() } catch(Throwable e) { error.set(e) } })
        t.start()
        waitUntilBlockedOn('wave_build')
        and: 'the other replica commits, so the column is there by the time this one has the lock'
        other.commit()
        t.join(30_000)

        then: 'the ALTER is a no-op rather than "column already exists", which would fail the start'
        !t.isAlive()
        error.get() == null

        cleanup:
        other.close()
    }

    /** A start: the DDL, then the retention indexes the startup listener submits separately */
    private void start() {
        dbInitService.create()
        dbInitService.createRetentionIndexes()
    }

    /** Returns once the schema init is waiting on a lock, rather than after an arbitrary sleep */
    private void waitUntilBlockedOn(String table) {
        for( int i=0; i<300; i++ ) {
            if( query("""
                SELECT 1 FROM pg_stat_activity
                WHERE wait_event_type = 'Lock' AND query ILIKE '%ALTER TABLE ${table}%'
                """) )
                return
            Thread.sleep(100)
        }
        throw new IllegalStateException("The schema init never queued behind the ALTER on ${table}")
    }

    private List<String> validOrgKeyIndexes() {
        query('''
            SELECT c.relname FROM pg_index i
            JOIN pg_class c ON c.oid = i.indexrelid
            WHERE c.relname LIKE '%_org_key_idx' AND i.indisvalid
            ORDER BY c.relname
            ''')
    }

    /** The injected connection is transaction-bound, and these tests run without one */
    private List<String> query(String sql) {
        try(final conn = dataSourceResolver.resolve(dataSource).getConnection()) {
            try(final stmt = conn.createStatement()) {
                if( !stmt.execute(sql) )
                    return []
                final rs = stmt.getResultSet()
                final result = new ArrayList<String>()
                while( rs.next() )
                    result << rs.getString(1)
                return result
            }
        }
    }

}
