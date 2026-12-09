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

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.cron.RetentionCron
import io.seqera.wave.api.Visibility
import io.seqera.wave.service.mirror.MirrorResult
import io.seqera.wave.service.persistence.WaveBuildRecord
import io.seqera.wave.service.persistence.WaveScanRecord
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.service.persistence.PersistenceService
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.User
import io.seqera.wave.service.persistence.RecordType
import io.seqera.wave.service.persistence.postgres.PostgresSchemaService
import io.seqera.wave.service.persistence.postgres.data.BuildRepository
import io.seqera.wave.service.persistence.postgres.data.BuildRow
import io.seqera.wave.service.persistence.postgres.data.MirrorRepository
import io.seqera.wave.service.persistence.postgres.data.MirrorRow
import io.seqera.wave.service.persistence.postgres.data.RequestRepository
import io.seqera.wave.service.persistence.postgres.data.RequestRow
import io.seqera.wave.service.persistence.postgres.data.ScanRepository
import io.seqera.wave.service.persistence.postgres.data.ScanRow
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
    BuildRepository buildRepository

    @Inject
    RequestRepository requestRepository

    @Inject
    MirrorRepository mirrorRepository

    @Inject
    ScanRepository scanRepository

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

    def 'should find and delete build records older than the given instant'() {
        given:
        buildRepository.save(new BuildRow(id: 'bd-old_1', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        buildRepository.save(new BuildRow(id: 'bd-older_1', data: '{}', createdAt: daysAgo(200), orgKey: ORG))
        buildRepository.save(new BuildRow(id: 'bd-new_1', data: '{}', createdAt: daysAgo(1), orgKey: ORG))

        when:
        def ids = persistenceService.findIdsOlderThan(RecordType.BUILD, ORG, daysAgo(90), 10)
        then: 'only the aged records are selected, oldest first'
        ids == ['bd-older_1', 'bd-old_1']

        when:
        def removed = persistenceService.deleteByIds(RecordType.BUILD, ids)
        then:
        removed == 2
        and: 'the record inside the period is untouched'
        buildRepository.findById('bd-new_1').isPresent()
        !buildRepository.findById('bd-old_1').isPresent()
        !buildRepository.findById('bd-older_1').isPresent()
    }

    def 'should bound the selection by the given limit'() {
        given:
        (1..5).each { buildRepository.save(new BuildRow(id: "bd-$it", data: '{}', createdAt: daysAgo(100 + it), orgKey: ORG)) }

        when:
        def ids = persistenceService.findIdsOlderThan(RecordType.BUILD, ORG, daysAgo(90), 2)
        then: 'the oldest two are taken first'
        ids == ['bd-5', 'bd-4']
    }

    def 'should not hold a shared public record against the organisation that built it'() {
        given: 'two organisations on one Platform, and a build each asks for'
        def ownerA = new RecordOwner(towerEndpoint: 'https://api.tower.nf', userId: 1L, workspaceId: 10L, orgId: 100L)

        when: 'the build is public, so its id is content-addressed and every caller shares the row'
        persistenceService.saveBuildAsync(new WaveBuildRecord(buildId: 'bd-public_1', owner: ownerA, visibility: Visibility.PUBLIC)).get()
        and: 'and a private one, whose id is already scoped to the tenant'
        persistenceService.saveBuildAsync(new WaveBuildRecord(buildId: 'bd-private_1', owner: ownerA, visibility: Visibility.PRIVATE)).get()

        then: 'only the private row carries an organisation'
        buildRepository.findById('bd-public_1').get().orgKey == null
        buildRepository.findById('bd-private_1').get().orgKey == 'https://api.tower.nf:100'

        and: 'so organisation A ageing out cannot take the row organisation B is served from'
        persistenceService.findIdsOlderThan(RecordType.BUILD, 'https://api.tower.nf:100', Instant.now().plusSeconds(60), 10) == ['bd-private_1']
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
        persistenceService.findIdsOlderThan(RecordType.REQUEST, ORG, Instant.now().plusSeconds(60), 10) == ['rq-stamped']
    }

    def 'should hold a scan and a mirror against the organisation only when the record is private'() {
        given:
        def owner = new RecordOwner(towerEndpoint: 'https://api.tower.nf', userId: 1L, workspaceId: 10L, orgId: 100L)

        when:
        persistenceService.saveScanRecordAsync(new WaveScanRecord(id: 'sc-public_1', owner: owner, visibility: Visibility.PUBLIC)).get()
        persistenceService.saveScanRecordAsync(new WaveScanRecord(id: 'sc-private_1', owner: owner, visibility: Visibility.PRIVATE)).get()
        and: 'a mirror id is random, so the visibility is the only thing that decides'
        persistenceService.saveMirrorResultAsync(mirror('mr-public', Visibility.PUBLIC, owner)).get()
        persistenceService.saveMirrorResultAsync(mirror('mr-private', Visibility.PRIVATE, owner)).get()

        then: 'only the private rows carry an organisation'
        scanRepository.findById('sc-public_1').get().orgKey == null
        scanRepository.findById('sc-private_1').get().orgKey == ORG
        mirrorRepository.findById('mr-public').get().orgKey == null
        mirrorRepository.findById('mr-private').get().orgKey == ORG

        and: 'so the pass reaches the private ones and leaves the shared ones alone'
        persistenceService.findIdsOlderThan(RecordType.SCAN, ORG, Instant.now().plusSeconds(60), 10) == ['sc-private_1']
        persistenceService.findIdsOlderThan(RecordType.MIRROR, ORG, Instant.now().plusSeconds(60), 10) == ['mr-private']
    }

    private static MirrorResult mirror(String id, String visibility, RecordOwner owner) {
        new MirrorResult(id, 'sha256:abc', 'docker.io/ubuntu', 'quay.io/ubuntu', null, Instant.now(),
                null, null, null, null, null, MirrorResult.Status.COMPLETED, null, 0, null, owner, visibility)
    }

    def 'should never select a record that belongs to no organisation'() {
        given: 'two aged records, one with an organisation and one without'
        buildRepository.save(new BuildRow(id: 'bd-owned', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        buildRepository.save(new BuildRow(id: 'bd-orphan', data: '{}', createdAt: daysAgo(100), orgKey: null))

        expect: 'only the owned one is a candidate, at any age'
        persistenceService.findIdsOlderThan(RecordType.BUILD, ORG, daysAgo(90), 10) == ['bd-owned']

        and: 'and the organisations holding records are reported without it'
        persistenceService.findOrgKeys(RecordType.BUILD) == [ORG]
    }

    def 'should select each organisation separately'() {
        given:
        def other = 'https://api.tower.nf:200'
        buildRepository.save(new BuildRow(id: 'bd-a', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        buildRepository.save(new BuildRow(id: 'bd-b', data: '{}', createdAt: daysAgo(100), orgKey: other))

        expect: 'one organisation never reaches the records of another'
        persistenceService.findIdsOlderThan(RecordType.BUILD, ORG, daysAgo(90), 10) == ['bd-a']
        persistenceService.findIdsOlderThan(RecordType.BUILD, other, daysAgo(90), 10) == ['bd-b']
        and:
        persistenceService.findOrgKeys(RecordType.BUILD).toSorted() == [ORG, other].toSorted()
    }

    def 'should return an empty list when nothing is old enough'() {
        given:
        buildRepository.save(new BuildRow(id: 'bd-new_1', data: '{}', createdAt: daysAgo(1), orgKey: ORG))

        expect:
        persistenceService.findIdsOlderThan(RecordType.BUILD, ORG, daysAgo(90), 10) == []
    }

    def 'should apply the same queries to request, mirror and scan records'() {
        given:
        requestRepository.save(new RequestRow(id: 'rq-old', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        requestRepository.save(new RequestRow(id: 'rq-new', data: '{}', createdAt: daysAgo(1), orgKey: ORG))
        mirrorRepository.save(new MirrorRow(id: 'mr-old', data: '{}', createdAt: daysAgo(100), orgKey: ORG))
        mirrorRepository.save(new MirrorRow(id: 'mr-new', data: '{}', createdAt: daysAgo(1), orgKey: ORG))
        scanRepository.save(new ScanRow(id: 'sc-old', data: '{}', createdAt: daysAgo(10), orgKey: ORG))
        scanRepository.save(new ScanRow(id: 'sc-new', data: '{}', createdAt: daysAgo(1), orgKey: ORG))

        when: 'each type is purged on its own period'
        def requestIds = persistenceService.findIdsOlderThan(RecordType.REQUEST, ORG, daysAgo(90), 10)
        def mirrorIds = persistenceService.findIdsOlderThan(RecordType.MIRROR, ORG, daysAgo(90), 10)
        def scanIds = persistenceService.findIdsOlderThan(RecordType.SCAN, ORG, daysAgo(5), 10)
        then:
        requestIds == ['rq-old']
        mirrorIds == ['mr-old']
        scanIds == ['sc-old']

        when:
        persistenceService.deleteByIds(RecordType.REQUEST, requestIds)
        persistenceService.deleteByIds(RecordType.MIRROR, mirrorIds)
        persistenceService.deleteByIds(RecordType.SCAN, scanIds)
        then: 'no other type is affected'
        requestRepository.findById('rq-new').isPresent()
        mirrorRepository.findById('mr-new').isPresent()
        scanRepository.findById('sc-new').isPresent()
        and:
        !requestRepository.findById('rq-old').isPresent()
        !mirrorRepository.findById('mr-old').isPresent()
        !scanRepository.findById('sc-old').isPresent()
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
