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
        dbInitService.create()
        dbInitService.create()

        then: 'each one exists and is valid, so the planner can use it'
        validOrgKeyIndexes() == ['wave_build_org_key_idx', 'wave_mirror_org_key_idx', 'wave_request_org_key_idx', 'wave_scan_org_key_idx']
    }

    def "should rebuild an index left invalid by a failed concurrent build"() {
        given:
        dbInitService.create()
        and: 'the state a failed CREATE INDEX CONCURRENTLY leaves behind'
        query("UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'wave_build_org_key_idx'::regclass")

        when: 'the next start finds it'
        dbInitService.create()

        then: 'it is dropped and built again, rather than skipped by IF NOT EXISTS for good'
        'wave_build_org_key_idx' in validOrgKeyIndexes()
    }

    def "should leave the indexes to the replica already building them"() {
        given:
        dbInitService.create()
        and: 'another replica holds the lock and is mid-build, which reads the same as invalid'
        def other = dataSourceResolver.resolve(dataSource).getConnection()
        other.createStatement().execute('SELECT pg_try_advisory_lock(8262962)')
        query("UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'wave_build_org_key_idx'::regclass")

        when:
        dbInitService.create()

        then: 'this one does not drop and rebuild the index under it'
        !('wave_build_org_key_idx' in validOrgKeyIndexes())

        cleanup:
        other.close()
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
