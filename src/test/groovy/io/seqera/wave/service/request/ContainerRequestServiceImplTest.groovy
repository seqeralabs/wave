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

package io.seqera.wave.service.request

import spock.lang.Specification

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.configuration.ContainerRequestConfig
import io.seqera.wave.exception.HttpResponseException
import io.seqera.wave.service.persistence.PersistenceService
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.User
import io.seqera.wave.tower.auth.JwtAuth
import io.seqera.wave.tower.auth.JwtStopStore
import io.seqera.wave.tower.client.DescribeWorkflowResponse
import io.seqera.wave.tower.client.TowerClient
import io.seqera.wave.tower.client.Workflow
import jakarta.inject.Inject
/**
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@MicronautTest
class ContainerRequestServiceImplTest extends Specification {

    @Inject
    private ContainerRequestConfig config

    @Inject
    private ContainerRequestStoreImpl requestStore

    def 'should evict container request from cache'(){
        given:
        def containerTokenService = new ContainerRequestServiceImpl( containerRequestStore: requestStore, expiryStore: Stub(ContainerRequestExpiryStore), config: config )
        def TOKEN = '123abc'
        def user = new User(id: 1, userName: 'foo', email: 'foo@gmail.com')
        def data = ContainerRequest.of(identity: new PlatformId(user,100), containerImage: 'hello-world')
        and:
        requestStore.put(TOKEN, data)

        when:
        def request = containerTokenService.evictRequest(TOKEN)
        then:
        request == data
        requestStore.get(TOKEN) == null
    }

    def 'computeToken should skip lifecycle tracking when the watcher is disabled'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def service = new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                config: new ContainerRequestConfig(watcherEnabled: false, cacheDuration: Duration.ofHours(36)))
        and:
        def user = new User(id: 1, userName: 'foo', email: 'foo@gmail.com')
        def request = ContainerRequest.of(
                requestId: 'req-1',
                type: ContainerRequest.Type.Container,
                identity: new PlatformId(user, 100L, null, null, 'wf-1'),
                containerImage: 'hello-world' )

        when:
        def token = service.computeToken(request)

        then: 'the fixed cache duration is used and no refresh is scheduled'
        1 * store.put('req-1', request)
        0 * range.add(_, _)
        token.expiration
    }

    def 'computeToken should record the expiry so a lapsed token can be told from an unknown one'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def expiry = Mock(ContainerRequestExpiryStore)
        def service = new ContainerRequestServiceImpl(
                containerRequestStore: store, containerRequestRange: range,
                expiryStore: expiry, config: watcherConfig())
        and: 'a workflow-bound request, granted only the short access ttl'
        def request = containerRequest('req-1', Instant.now(), 'https://tower.io', 'wf-1')

        when:
        service.computeToken(request)

        then:
        1 * store.put('req-1', request, Duration.ofMinutes(15))
        and: 'the recorded expiry is the grant that actually lapses, not the advertised ceiling'
        1 * expiry.put('req-1', { TokenData it ->
            it.value == 'req-1' \
                    && it.expiration.isAfter(Instant.now().plus(Duration.ofMinutes(14))) \
                    && it.expiration.isBefore(Instant.now().plus(Duration.ofMinutes(16)))
        }, Duration.ofDays(2))
    }

    def 'computeToken should record the expiry when the watcher is disabled'() {
        given:
        def store = Mock(ContainerRequestStore)
        def expiry = Mock(ContainerRequestExpiryStore)
        def service = new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: expiry,
                config: new ContainerRequestConfig(watcherEnabled: false,
                        cacheDuration: Duration.ofHours(36), cacheMaxDuration: Duration.ofDays(2)))
        and:
        def request = containerRequest('req-1', Instant.now())

        when:
        def token = service.computeToken(request)

        then: 'the recorded expiry matches the fixed cache duration handed to the client'
        1 * expiry.put('req-1', { TokenData it ->
            it.expiration.isAfter(Instant.now().plus(Duration.ofHours(35))) \
                    && it.expiration.isBefore(Instant.now().plus(Duration.ofHours(37)))
        }, Duration.ofDays(2))
        and:
        token.expiration
    }

    def 'computeToken should still issue a token when the expiry cannot be recorded'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def expiry = Mock(ContainerRequestExpiryStore)
        def service = new ContainerRequestServiceImpl(
                containerRequestStore: store, containerRequestRange: range,
                expiryStore: expiry, config: watcherConfig())
        and:
        def request = containerRequest('req-1', Instant.now(), 'https://tower.io', 'wf-1')

        when:
        def token = service.computeToken(request)

        then: 'the entry only improves an error message, it must never fail the request'
        1 * expiry.put('req-1', _, _) >> { throw new RuntimeException('Broken pipe') }
        and: 'the grant and its refresh are untouched'
        1 * store.put('req-1', request, Duration.ofMinutes(15))
        1 * range.add(_ as ContainerRequestRange.Entry, _ as Instant)
        and:
        token.value == 'req-1'
        token.expiration
    }

    def 'recordExpiry should outlast the longest grant the deployment can hand out'() {
        given:
        def expiry = Mock(ContainerRequestExpiryStore)
        def service = new ContainerRequestServiceImpl(expiryStore: expiry,
                config: new ContainerRequestConfig(cacheDuration: DURATION, cacheMaxDuration: MAX))

        when:
        service.recordExpiry('req-1', Instant.now())
        then:
        1 * expiry.put('req-1', _, EXPECTED)

        where: 'a deployment may raise the plain duration above the ceiling'
        DURATION              | MAX                 | EXPECTED
        Duration.ofHours(36)  | Duration.ofDays(2)  | Duration.ofDays(2)
        Duration.ofDays(5)    | Duration.ofDays(2)  | Duration.ofDays(5)
    }

    // ---- check0 (watcher renewal) ----

    private static ContainerRequestConfig watcherConfig() {
        new ContainerRequestConfig(
                watcherEnabled: true,
                accessTtl: Duration.ofMinutes(15),
                cacheDuration: Duration.ofHours(36),
                cacheMaxDuration: Duration.ofDays(2),
                refreshInterval: Duration.ofSeconds(270),
                watcherConcurrency: 8,
                watcherLookupTimeout: Duration.ofSeconds(5) )
    }

    private static ContainerRequest containerRequest(String requestId, Instant creationTime, String endpoint=null, String workflowId=null) {
        final user = new User(id: 1, userName: 'foo', email: 'foo@gmail.com')
        ContainerRequest.of(
                requestId: requestId,
                type: ContainerRequest.Type.Container,
                identity: new PlatformId(user, 100L, null, endpoint, workflowId),
                containerImage: 'hello-world',
                creationTime: creationTime )
    }

    def 'check0 should renew the token while the workflow is active and within max lifetime'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def expiry = Mock(ContainerRequestExpiryStore)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: expiry, containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig()))
        and:
        def request = containerRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.RUNNING)
        and: 'the live token is re-granted, the persisted expiration is updated in place, and the next check is re-armed'
        1 * store.put('req-1', request, _ as Duration)
        1 * persistence.updateContainerExpirationAsync('req-1', _ as Instant)
        1 * range.add(_ as ContainerRequestRange.Entry, _ as Instant)
        and: 'the recorded expiry rolls forward with the grant, so a later 404 cannot quote a stale one'
        1 * expiry.put('req-1', { TokenData it -> it.expiration.isAfter(Instant.now()) }, Duration.ofDays(2))
    }

    def 'check0 should stop tracking when the workflow is no longer active'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig()))
        and:
        def request = containerRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: STATUS)
        and: 'no renewal and no re-arm - the token is left to lapse'
        0 * store.put('req-1', _, _)
        0 * range.add(_, _)

        where:
        STATUS << [Workflow.WorkflowStatus.SUCCEEDED, Workflow.WorkflowStatus.FAILED, Workflow.WorkflowStatus.CANCELLED]
    }

    def 'check0 should stop the JWT refresh of the workflow token when the workflow completes'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def stopStore = Mock(JwtStopStore)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig(), jwtStopStore: stopStore))
        and:
        def user = new User(id: 1, userName: 'foo', email: 'foo@gmail.com')
        def request = ContainerRequest.of(
                requestId: 'req-1',
                type: ContainerRequest.Type.Container,
                identity: new PlatformId(user, 100L, 'token-1', 'https://tower.io', 'wf-1'),
                containerImage: 'hello-world',
                creationTime: Instant.now() )
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())
        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.SUCCEEDED)
        and: 'the token is marked using the same key the controller stored it with'
        1 * stopStore.stop(JwtAuth.key('https://tower.io', 'token-1'))

        when:
        service.check0(entry, Instant.now())
        then: 'an active workflow keeps the JWT refresh going'
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.RUNNING)
        0 * stopStore.stop(_)
    }

    def 'check0 should stop tracking (fail-closed) when the workflow lookup returns nothing'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig()))
        and:
        def request = containerRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> null
        0 * store.put('req-1', _, _)
        0 * range.add(_, _)
    }

    def 'check0 should treat a status value this Wave does not know as unresolved, not completed'() {
        given:
        def registry = new SimpleMeterRegistry()
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig(), meterRegistry: registry))
        and:
        def request = containerRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when: 'Platform sends a status this Wave cannot map, which deserializes to null'
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: null)
        and: 'the token still lapses, but it is not recorded as a completion'
        0 * store.put('req-1', _, _)
        0 * range.add(_, _)
        and:
        registry.counter('wave.tokens.refresh', 'result', 'unresolved').count() == 1d
        registry.counter('wave.tokens.refresh', 'result', 'completed').count() == 0d
    }

    def 'check0 should record the refresh outcome as a prometheus counter'() {
        given:
        def registry = new SimpleMeterRegistry()
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig(), meterRegistry: registry))
        and:
        def request = containerRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when: 'the status cannot be confirmed - a fail-closed revocation'
        service.check0(entry, Instant.now())
        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> null
        and:
        registry.counter('wave.tokens.refresh', 'result', 'unresolved').count() == 1d

        when: 'the workflow is still active - the token is renewed'
        service.check0(entry, Instant.now())
        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.RUNNING)
        1 * persistence.updateContainerExpirationAsync('req-1', _ as Instant)
        and:
        registry.counter('wave.tokens.refresh', 'result', 'renewed').count() == 1d
    }

    def 'check0 should stop tracking when the request is no longer in the store'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig()))
        and:
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> null
        and: 'no Tower lookup, no renewal, no re-arm'
        0 * service.lookupWorkflow(_)
        0 * store.put(_, _, _)
        0 * range.add(_, _)
    }

    def 'check0 should stop tracking when the max lifetime cap is reached'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig()))
        and: 'a request created longer ago than the 2d max lifetime'
        def request = containerRequest('req-1', Instant.now().minus(Duration.ofDays(3)))
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        and: 'no Tower lookup and no renewal'
        0 * service.lookupWorkflow(_)
        0 * store.put('req-1', _, _)
        0 * range.add(_, _)
    }

    def 'check0 should renew the token (fail-open) when the workflow lookup fails'() {
        given:
        def registry = new SimpleMeterRegistry()
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig(), meterRegistry: registry))
        and:
        def request = containerRequest('req-1', Instant.now(), 'https://tower.io')
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> { throw ERROR }
        and: 'the token is renewed and the next check re-armed'
        1 * store.put('req-1', request, _ as Duration)
        1 * persistence.updateContainerExpirationAsync('req-1', _ as Instant)
        1 * range.add(_ as ContainerRequestRange.Entry, _ as Instant)
        and:
        registry.counter('wave.tokens.refresh', 'result', 'error').count() == 1d

        where:
        ERROR << [
                new HttpResponseException(503, 'Unavailable'),
                new HttpResponseException(408, 'Timeout'),
                new HttpResponseException(429, 'Too many'),
                new TimeoutException('Workflow lookup timed out'),
                new IllegalStateException('Unable to retrieve a value for key: pairing-inbound-queue/v1:foo') ]
    }

    def 'check0 should stop tracking (fail-closed) when Platform rejects the workflow lookup'() {
        given:
        def registry = new SimpleMeterRegistry()
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: watcherConfig(), meterRegistry: registry))
        and:
        def request = containerRequest('req-1', Instant.now(), 'https://tower.io')
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> { throw new ExecutionException(new HttpResponseException(CODE, 'Rejected')) }
        0 * store.put(_, _, _)
        0 * range.add(_, _)
        and:
        registry.counter('wave.tokens.refresh', 'result', 'unresolved').count() == 1d

        where:
        CODE << [400, 401, 403, 404, 413]
    }

    def 'watch should renew other tokens while one workflow lookup hangs'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def config = watcherConfig()
        config.watcherCount = 100
        config.watcherLookupTimeout = Duration.ofMillis(500)
        and: 'one token bound to a hanging endpoint, followed by many healthy ones'
        def expiration = Instant.now().plus(Duration.ofMinutes(15))
        def entries = [new ContainerRequestRange.Entry('req-hang', 'wf-hang', expiration)]
        (1..50).each { entries << new ContainerRequestRange.Entry("req-$it".toString(), "wf-$it".toString(), expiration) }
        and:
        range.getEntriesUntil(_, 100) >> entries
        store.get(_) >> { String id -> containerRequest(id, Instant.now(), id=='req-hang' ? 'https://hang.io' : 'https://tower.io') }
        and: 'a hand-written client rather than a Spock mock, since Spock serialises mock calls across threads'
        def client = new HangingTowerClient()
        def service = new ContainerRequestServiceImpl(
                containerRequestStore: store, expiryStore: Stub(ContainerRequestExpiryStore), containerRequestRange: range,
                persistenceService: persistence, config: config, towerClient: client,
                ioExecutor: Executors.newVirtualThreadPerTaskExecutor())

        when:
        def start = System.currentTimeMillis()
        service.watch()
        def elapsed = System.currentTimeMillis() - start

        then: 'every token is renewed, the hanging one fail-open, without waiting for the hung lookup'
        (1..50).each { 1 * store.put("req-$it".toString(), _, _ as Duration) }
        1 * store.put('req-hang', _, _ as Duration)
        51 * range.add(_ as ContainerRequestRange.Entry, _ as Instant)
        elapsed < 30_000

        cleanup:
        client.release.countDown()
    }

    def 'isDefiniteRejection should only match definite Platform answers'() {
        expect:
        ContainerRequestServiceImpl.isDefiniteRejection(ERR) == EXPECTED
        where:
        ERR                                                                  | EXPECTED
        new HttpResponseException(401, 'Unauthorized')                       | true
        new ExecutionException(new HttpResponseException(404, 'Not found'))  | true
        new HttpResponseException(403, 'Forbidden')                          | true
        new HttpResponseException(413, 'Too large')                          | true
        new HttpResponseException(400, 'Bad request')                        | true
        new HttpResponseException(408, 'Timeout')                            | false
        new HttpResponseException(429, 'Too many')                           | false
        new HttpResponseException(503, 'Unavailable')                        | false
        new HttpResponseException(500, 'Error')                              | false
        new TimeoutException('nope')                                         | false
        new IllegalStateException('boom')                                    | false
    }

    def 'isConnectivityError should detect Tower connectivity failures in the cause chain'() {
        expect:
        ContainerRequestServiceImpl.isConnectivityError(ERR) == EXPECTED
        where:
        ERR                                                                                  | EXPECTED
        new TimeoutException('nope')                                                         | true
        new HttpResponseException(408, 'Timeout')                                            | true
        new RuntimeException('wrap', new TimeoutException('nope'))                            | true
        new ExecutionException(new HttpResponseException(408, 'Timeout'))                     | true
        new RuntimeException('boom')                                                         | false
        new NullPointerException()                                                           | false
    }

    def 'rootCauseMessage should return the deepest cause message'() {
        expect:
        ContainerRequestServiceImpl.rootCauseMessage(new RuntimeException('outer', new TimeoutException('inner'))) == 'inner'
        ContainerRequestServiceImpl.rootCauseMessage(new RuntimeException('solo')) == 'solo'
    }

    static class HangingTowerClient extends TowerClient {
        final CountDownLatch release = new CountDownLatch(1)
        @Override
        DescribeWorkflowResponse describeWorkflow(String endpoint, JwtAuth authorization, Long workspaceId, String workflowId) {
            if( endpoint=='https://hang.io' )
                release.await(60, TimeUnit.SECONDS)
            return new DescribeWorkflowResponse(workflow: new Workflow(id: 'wf', status: Workflow.WorkflowStatus.RUNNING))
        }
    }

}
