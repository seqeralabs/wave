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
import io.seqera.wave.tower.auth.JwtAuthStore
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
        def containerTokenService = new ContainerRequestServiceImpl( containerRequestStore: requestStore, config: config )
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
                containerRequestStore: store, containerRequestRange: range,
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

    // ---- check0 (watcher renewal) ----

    private static ContainerRequestConfig watcherConfig() {
        new ContainerRequestConfig(
                watcherEnabled: true,
                accessTtl: Duration.ofMinutes(15),
                cacheMaxDuration: Duration.ofDays(2),
                refreshInterval: Duration.ofSeconds(270),
                watcherConcurrency: 8,
                watcherLookupTimeout: Duration.ofSeconds(5) )
    }

    private static ContainerRequest containerRequest(String requestId, Instant creationTime, String endpoint=null, String workflowId=null, String accessToken=null) {
        final user = new User(id: 1, userName: 'foo', email: 'foo@gmail.com')
        ContainerRequest.of(
                requestId: requestId,
                type: ContainerRequest.Type.Container,
                identity: new PlatformId(user, 100L, accessToken, endpoint, workflowId),
                containerImage: 'hello-world',
                creationTime: creationTime )
    }

    /** A request whose identity can be keyed to a JWT record, i.e. one the retire path can act on */
    private static ContainerRequest tokenBearingRequest(String requestId, Instant creationTime) {
        containerRequest(requestId, creationTime, 'https://tower.io', 'wf-1', 'tok-123')
    }

    def 'check0 should renew the token while the workflow is active and within max lifetime'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, containerRequestRange: range,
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
    }

    def 'check0 should stop tracking when the workflow is no longer active'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def jwtStore = Mock(JwtAuthStore)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, containerRequestRange: range,
                persistenceService: persistence, jwtAuthStore: jwtStore, config: watcherConfig()))
        and:
        def request = tokenBearingRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * store.get('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: STATUS)
        and: 'no renewal and no re-arm - the token is left to lapse'
        0 * store.put('req-1', _, _)
        0 * range.add(_, _)
        and: 'the run is confirmed over, so its JWT record stops being heartbeated'
        1 * jwtStore.retire(JwtAuth.key('https://tower.io', 'tok-123'))

        where:
        STATUS << [Workflow.WorkflowStatus.SUCCEEDED, Workflow.WorkflowStatus.FAILED, Workflow.WorkflowStatus.CANCELLED]
    }

    def 'check0 should stop tracking (fail-closed) when the workflow lookup returns nothing'() {
        given:
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, containerRequestRange: range,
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

    def 'check0 should record the refresh outcome as a prometheus counter'() {
        given:
        def registry = new SimpleMeterRegistry()
        def store = Mock(ContainerRequestStore)
        def range = Mock(ContainerRequestRange)
        def persistence = Mock(PersistenceService)
        def service = Spy(new ContainerRequestServiceImpl(
                containerRequestStore: store, containerRequestRange: range,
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
                containerRequestStore: store, containerRequestRange: range,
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
                containerRequestStore: store, containerRequestRange: range,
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
                containerRequestStore: store, containerRequestRange: range,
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
                containerRequestStore: store, containerRequestRange: range,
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
                containerRequestStore: store, containerRequestRange: range,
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

    // ---- retiring the JWT heartbeat of a finished run ----
    //
    // The record is keyed per token, so it is shared by every container request of a run and no
    // in-flight path can rebuild it. An uncertain lookup must therefore NOT retire it: doing so
    // revokes the whole run, not just the request being checked.

    private ContainerRequestServiceImpl serviceWith(JwtAuthStore jwtStore) {
        Spy(new ContainerRequestServiceImpl(
                containerRequestStore: Mock(ContainerRequestStore), containerRequestRange: Mock(ContainerRequestRange),
                persistenceService: Mock(PersistenceService), jwtAuthStore: jwtStore, config: watcherConfig()))
    }

    def 'check0 should not retire the JWT record when the workflow status cannot be confirmed'() {
        given:
        def jwtStore = Mock(JwtAuthStore)
        def service = serviceWith(jwtStore)
        and:
        def request = tokenBearingRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * service.getRequest('req-1') >> request
        1 * service.lookupWorkflow(request) >> WORKFLOW
        and: 'this request is revoked fail-closed, but the run may still be going - leave its record alone'
        0 * jwtStore.retire(_)

        where: 'a status Platform adds later arrives as null, not UNKNOWN'
        WORKFLOW << [null,
                     new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.UNKNOWN),
                     new Workflow(id: 'wf-1', status: null)]
    }

    def 'check0 should not retire the JWT record when Platform rejects the lookup'() {
        given:
        def jwtStore = Mock(JwtAuthStore)
        def service = serviceWith(jwtStore)
        and:
        def request = tokenBearingRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * service.getRequest('req-1') >> request
        1 * service.lookupWorkflow(request) >> { throw new HttpResponseException(403, 'Forbidden') }
        and: 'a 4xx says nothing about whether the run is over'
        0 * jwtStore.retire(_)
    }

    def 'check0 should keep the JWT record while the run is active'() {
        given:
        def jwtStore = Mock(JwtAuthStore)
        def service = serviceWith(jwtStore)
        and:
        def request = tokenBearingRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * service.getRequest('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.RUNNING)
        and:
        0 * jwtStore.retire(_)
    }

    def 'check0 should not retire anything for a request carrying no Platform token'() {
        given:
        def jwtStore = Mock(JwtAuthStore)
        def service = serviceWith(jwtStore)
        and: 'an anonymous request - there is no record keyed by its (absent) token'
        def request = containerRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * service.getRequest('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.SUCCEEDED)
        and:
        0 * jwtStore.retire(_)
    }

    def 'check0 should survive a store failure while retiring' () {
        given:
        def jwtStore = Mock(JwtAuthStore)
        def service = serviceWith(jwtStore)
        and:
        def request = tokenBearingRequest('req-1', Instant.now())
        def entry = new ContainerRequestRange.Entry('req-1', 'wf-1', Instant.now().plus(Duration.ofMinutes(15)))

        when:
        service.check0(entry, Instant.now())

        then:
        1 * service.getRequest('req-1') >> request
        1 * service.lookupWorkflow(request) >> new Workflow(id: 'wf-1', status: Workflow.WorkflowStatus.SUCCEEDED)
        1 * jwtStore.retire(_) >> { throw new RuntimeException('redis down') }
        and: 'nothing escapes check0, so process() cannot re-arm a run already known to be finished'
        noExceptionThrown()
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
