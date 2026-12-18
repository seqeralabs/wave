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

package io.seqera.wave.service.retention

import spock.lang.Specification

import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Property
import io.micronaut.jdbc.DataSourceResolver
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.cron.RetentionCron
import io.seqera.wave.service.persistence.PersistenceService
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.persistence.postgres.PostgresSchemaService
import io.seqera.wave.service.persistence.postgres.data.RequestRepository
import io.seqera.wave.service.persistence.postgres.data.RequestRow
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.User
import jakarta.inject.Inject
/**
 * Verify the age-based select and delete queries used by data retention
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@MicronautTest(environments = 'postgres', startApplication = true, transactional = false)
@Property(name = "datasources.default.driver-class-name", value = "org.testcontainers.jdbc.ContainerDatabaseDriver")
@Property(name = "datasources.default.url", value = "jdbc:tc:postgresql:16.14:///db")
@Property(name = "wave.retention.enabled", value = "true")
class RetentionPersistenceTest extends Specification {

    @Inject
    ApplicationContext ctx

    @Inject
    RequestRepository requestRepository

    @Inject
    DataSource dataSource

    @Inject
    DataSourceResolver dataSourceResolver

    @Inject
    PersistenceService persistenceService

    @Inject
    PostgresSchemaService schemaService

    def setup() {
        schemaService.deleteAll()
    }

    static final String ORG = 'https://api.tower.nf:100'

    private static Instant daysAgo(int days) {
        Instant.now().minus(days, ChronoUnit.DAYS)
    }

    def 'should find and delete request records older than the given instant'() {
        given:
        requestRepository.save(new RequestRow(id: 'rq-old_1', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        requestRepository.save(new RequestRow(id: 'rq-older_1', data: '{}', createdAt: daysAgo(200), orgKey: ORG))
        requestRepository.save(new RequestRow(id: 'rq-new_1', data: '{}', createdAt: daysAgo(1), orgKey: ORG))

        when:
        def ids = persistenceService.findRequestIdsOlderThan(ORG, daysAgo(90), 10)
        then: 'only the aged records are selected, oldest first'
        ids == ['rq-older_1', 'rq-old_1']

        when:
        def removed = persistenceService.deleteRequestsByIds(ids)
        then:
        removed == 2
        and: 'the record inside the period is untouched'
        requestRepository.findById('rq-new_1').isPresent()
        !requestRepository.findById('rq-old_1').isPresent()
        !requestRepository.findById('rq-older_1').isPresent()
    }

    def 'should bound the selection by the given limit'() {
        given:
        (1..5).each { requestRepository.save(new RequestRow(id: "rq-$it", data: '{}', createdAt: daysAgo(100 + it), orgKey: ORG)) }

        when:
        def ids = persistenceService.findRequestIdsOlderThan(ORG, daysAgo(90), 2)
        then: 'the oldest two are taken first'
        ids == ['rq-5', 'rq-4']
    }

    def 'should stamp the organisation on a container request as the submit path does'() {
        given: 'an identity carrying the organisation the submit check resolved'
        def identity = new PlatformId(new User(id: 1L), 10L, 'tok', 'https://api.tower.nf').withOrgId(100L)
        def req = new SubmitContainerTokenRequest(
                towerEndpoint: 'https://api.tower.nf',
                towerWorkspaceId: 10L,
                containerPlatform: ContainerPlatform.of('amd64'),
                timestamp: Instant.now().toString() )
        def data = ContainerRequest.of(requestId: 'rq-stamped', identity: identity, containerImage: 'hello-world')

        when: 'the record is saved through the production path, not a hand-built row'
        persistenceService.saveContainerRequestAsync(
                new WaveContainerRecord(req, data, 'wave.io/wt/rq-stamped/hello-world', '10.0.0.1', Instant.now().plusSeconds(3600))).get()

        then: 'the pass finds it under the organisation key'
        requestRepository.findById('rq-stamped').get().orgKey == ORG
        and:
        persistenceService.findRequestIdsOlderThan(ORG, Instant.now().plusSeconds(60), 10) == ['rq-stamped']
    }

    def 'should never select a record that belongs to no organisation'() {
        given: 'two aged records, one with an organisation and one without'
        requestRepository.save(new RequestRow(id: 'rq-owned', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        requestRepository.save(new RequestRow(id: 'rq-orphan', data: '{}', createdAt: daysAgo(100), orgKey: null))

        expect: 'only the owned one is a candidate, at any age'
        persistenceService.findRequestIdsOlderThan(ORG, daysAgo(90), 10) == ['rq-owned']

        and: 'and the organisations holding records are reported without it'
        persistenceService.findRequestOrgKeys() == [ORG]
    }

    def 'should select each organisation separately'() {
        given:
        def other = 'https://api.tower.nf:200'
        requestRepository.save(new RequestRow(id: 'rq-a', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        requestRepository.save(new RequestRow(id: 'rq-b', data: '{}', createdAt: daysAgo(100), orgKey: other))

        expect: 'one organisation never reaches the records of another'
        persistenceService.findRequestIdsOlderThan(ORG, daysAgo(90), 10) == ['rq-a']
        persistenceService.findRequestIdsOlderThan(other, daysAgo(90), 10) == ['rq-b']
        and:
        persistenceService.findRequestOrgKeys().toSorted() == [ORG, other].toSorted()
    }

    def 'should return an empty list when nothing is old enough'() {
        given:
        requestRepository.save(new RequestRow(id: 'rq-new_1', data: '{}', createdAt: daysAgo(1), orgKey: ORG))

        expect:
        persistenceService.findRequestIdsOlderThan(ORG, daysAgo(90), 10) == []
    }

    def 'should build the retention index when the application starts'() {
        when: 'the startup listener has had a chance to run - it submits the build off the listener'
        def valid = false
        for( int i=0; i<200 && !valid; i++ ) {
            valid = indexIsValid('wave_request_org_key_idx')
            if( !valid ) sleep 100
        }

        then: 'the pass finds an index rather than scanning the whole table'
        valid
    }

    /** Reads pg_index directly: a build still running also reports invalid, so this polls */
    private boolean indexIsValid(String name) {
        final sql = "SELECT i.indisvalid FROM pg_class c JOIN pg_index i ON i.indexrelid = c.oid WHERE c.relname = '${name}'"
        // the injected DataSource is the transaction-bound proxy, so this takes the real one
        try(final conn = dataSourceResolver.resolve(dataSource).getConnection()
            final stmt = conn.createStatement()
            final rs = stmt.executeQuery(sql.toString()) ) {
            return rs.next() && rs.getBoolean(1)
        }
    }

    def 'should wire the retention beans when the feature is enabled'() {
        expect: 'the marker gates the cron, the service and the lease, and they all resolve'
        ctx.containsBean(RetentionEnabled)
        ctx.getBean(RetentionCron)
        ctx.getBean(RetentionService) instanceof RetentionService
        ctx.getBean(RetentionLockStore)
    }

    def 'should take the lease once, so a second replica skips the pass'() {
        given:
        def lockStore = ctx.getBean(RetentionLockStore)

        expect: 'the first caller wins'
        lockStore.acquire()
        and: 'and anyone else is refused until it expires'
        !lockStore.acquire()
    }
}
