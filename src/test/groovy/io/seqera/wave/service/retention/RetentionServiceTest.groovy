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

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

import io.seqera.wave.configuration.ContainerRequestConfig
import io.seqera.wave.configuration.RetentionConfig
import io.seqera.wave.tower.client.ListWorkspacesResponse
import io.seqera.wave.service.persistence.PersistenceService
/**
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
class RetentionServiceTest extends Specification {

    static final String ORG = 'https://api.tower.nf:100'

    private RetentionConfig config(Map opts = [:]) {
        new RetentionConfig(
                enabled: true,
                interval: opts.interval ?: Duration.ofHours(1),
                policyMaxAge: opts.policyMaxAge ?: Duration.ofHours(24),
                batchSize: opts.batchSize ?: 1000 )
    }

    /** The pass asks which organisations hold records before it selects any */
    private PersistenceService persistenceMock(Map opts = [:]) {
        def mock = Mock(PersistenceService)
        mock.findRequestOrgKeys() >> (opts.orgs ?: [ORG])
        return mock
    }

    /** One organisation on one period, unless a test says otherwise */
    private RetentionPolicyStore policyStore(Map opts = [:]) {
        def store = Mock(RetentionPolicyStore)
        store.periodOf(_) >> { String key -> (opts.periods ?: [(ORG): Duration.ofDays(90)])[key] }
        return store
    }

    private RetentionService service(Map beans) {
        def result = new RetentionService()
        result.@config = beans.config
        result.@persistenceService = beans.persistenceService
        result.@requestConfig = beans.containsKey('requestConfig')
                ? beans.requestConfig
                : new ContainerRequestConfig(cacheMaxDuration: Duration.ofSeconds(1))
        result.@policyStore = beans.containsKey('policyStore') ? beans.policyStore : policyStore()
        result.@clock = beans.clock ?: Clock.systemUTC()
        return result
    }

    static class MutableClock extends Clock {
        private Instant time = Instant.parse('2026-01-01T00:00:00Z')
        @Override ZoneId getZone() { ZoneOffset.UTC }
        @Override Clock withZone(ZoneId zone) { this }
        @Override Instant instant() { time }
        void advance(Duration amount) { time = time.plus(amount) }
    }

    def 'should hold the lease past the pass but release it before the next tick'() {
        given:
        def store = new RetentionLockStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(interval: Duration.ofHours(1))

        expect: 'it outlasts the pass, which stops at half the interval'
        store.getDuration() > Duration.ofMinutes(30)
        and: 'and is gone before the next tick, since nothing else ever frees it'
        store.getDuration() < Duration.ofHours(1)
    }

    def 'should record an organisation that has no period, without failing the request'() {
        given: 'a store backed by a real local state provider'
        def store = new RetentionPolicyStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(policyMaxAge: Duration.ofHours(24), policyRefreshWindow: Duration.ofMinutes(5))
        store.init()
        and: 'a listing where the organisation has set no retention period'
        def rows = new ListWorkspacesResponse(orgsAndWorkspaces: [
                new ListWorkspacesResponse.OrgAndWorkspace(orgId: 42L, workspaceId: 7L) ])

        when: 'the submit path records it, twice, as a repeated submit would'
        store.save('https://api.tower.nf', rows)
        store.save('https://api.tower.nf', rows)

        then: 'no exception reaches the request, and nothing is cached for that organisation'
        noExceptionThrown()
        store.periodOf('https://api.tower.nf:42') == null
    }

    def 'should handle an organisation that clears a period it had set'() {
        given:
        def store = new RetentionPolicyStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(policyMaxAge: Duration.ofHours(24), policyRefreshWindow: Duration.ofMinutes(5))
        store.init()
        def withPeriod = new ListWorkspacesResponse(orgsAndWorkspaces: [
                new ListWorkspacesResponse.OrgAndWorkspace(orgId: 42L, workspaceId: 7L, waveRetentionSeconds: 60L) ])
        def cleared = new ListWorkspacesResponse(orgsAndWorkspaces: [
                new ListWorkspacesResponse.OrgAndWorkspace(orgId: 42L, workspaceId: 7L) ])

        when: 'the organisation sets a period and a submit records it'
        store.save('https://api.tower.nf', withPeriod)
        then:
        store.periodOf('https://api.tower.nf:42') == Duration.ofSeconds(60)

        when: 'the organisation clears it and the next submit records that'
        store.save('https://api.tower.nf', cleared)
        then: 'the request does not fail, and the period is gone'
        noExceptionThrown()
        store.periodOf('https://api.tower.nf:42') == null
    }

    def 'should look a period up under the same key the record carries'() {
        given: 'a store and an owner for the same organisation on the same Platform'
        def store = new RetentionPolicyStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(policyMaxAge: Duration.ofHours(24), policyRefreshWindow: Duration.ofMinutes(5))
        store.init()
        def owner = new io.seqera.wave.tower.RecordOwner(towerEndpoint: 'https://api.tower.nf', userId: 1L, orgId: 42L)
        def rows = new ListWorkspacesResponse(orgsAndWorkspaces: [
                new ListWorkspacesResponse.OrgAndWorkspace(orgId: 42L, workspaceId: 7L, waveRetentionSeconds: 7_776_000L) ])

        when: 'the submit path records it under a spelling only normalisation folds together'
        store.save('https://API.TOWER.NF:443/', rows)

        then: 'the pass finds it under the key stamped on the row - the two must not drift apart'
        store.periodOf(owner.orgKey()) == Duration.ofDays(90)
    }

    def 'should stop applying a period once it is older than the max age'() {
        given: 'a period that goes stale almost at once'
        def store = new RetentionPolicyStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(policyMaxAge: Duration.ofMillis(200), policyRefreshWindow: Duration.ofMillis(100))
        store.init()
        def rows = new ListWorkspacesResponse(orgsAndWorkspaces: [
                new ListWorkspacesResponse.OrgAndWorkspace(orgId: 42L, workspaceId: 7L, waveRetentionSeconds: 7_776_000L) ])

        when:
        store.save('https://api.tower.nf', rows)
        then: 'it applies while it is fresh'
        store.periodOf('https://api.tower.nf:42') == Duration.ofDays(90)

        when: 'no member of the organisation has used Wave since'
        sleep 400
        then: 'the organisation is skipped rather than deleted on a value Wave no longer trusts'
        store.periodOf('https://api.tower.nf:42') == null
    }

    def 'should ignore a retention period that is not positive'() {
        given: 'a store holding a period Platform should never have sent'
        def store = new RetentionPolicyStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(policyMaxAge: Duration.ofHours(24), policyRefreshWindow: Duration.ofMinutes(5))
        store.init()
        store.put('https://api.tower.nf:42', seconds)

        expect: 'the organisation is left alone rather than having every record selected'
        store.periodOf('https://api.tower.nf:42') == null

        where:
        seconds << [0L, -1L, -86_400L]
    }

    def 'should not remove a request while a token can still resolve through it'() {
        given: 'the shortest period Platform allows, against the default token ceiling'
        def persistence = persistenceMock()
        def svc = service(
                config: config(),
                persistenceService: persistence,
                requestConfig: new ContainerRequestConfig(cacheMaxDuration: Duration.ofDays(2)),
                policyStore: policyStore(periods: [(ORG): Duration.ofDays(1)]) )
        def now = Instant.now()

        when:
        svc.purge()

        then: 'the cutoff is the ceiling, not the period - a one-day-old row still has a live token'
        1 * persistence.findRequestIdsOlderThan(ORG, { it < now.minus(Duration.ofHours(47)) }, _) >> []

        and: 'a period longer than the ceiling is left alone'
        svc.floorFor(Duration.ofDays(30)) == Duration.ofDays(30)
        and: 'and an organisation with no period is still skipped'
        svc.floorFor(null) == null
    }

    def 'should skip an organisation whose period is longer than time itself, without abandoning the pass'() {
        given: 'one organisation with an absurd period and one with a usable one'
        def forever = 'https://api.tower.nf:999'
        def persistence = persistenceMock(orgs: [forever, ORG])
        def svc = service(
                config: config(),
                persistenceService: persistence,
                policyStore: policyStore(periods: [(forever): Duration.ofSeconds(Long.MAX_VALUE), (ORG): Duration.ofDays(30)]) )

        when:
        def count = svc.purge()

        then: 'the unusable one is never selected - keeping everything is what such a period means'
        0 * persistence.findRequestIdsOlderThan(forever, _, _)

        and: 'and the pass carries on to the organisation behind it, rather than aborting'
        1 * persistence.findRequestIdsOlderThan(ORG, _, _) >> ['rq-1']
        1 * persistence.deleteRequestsByIds(['rq-1']) >> 1
        _ * persistence.findRequestIdsOlderThan(_, _, _) >> []
        and:
        count == 1
    }

    def 'should purge each organisation on its own period'() {
        given: 'two organisations with different periods, and one with none'
        def other = 'https://api.tower.nf:200'
        def unset = 'https://api.tower.nf:300'
        def persistence = persistenceMock(orgs: [ORG, other, unset])
        def svc = service(
                config: config(),
                persistenceService: persistence,
                policyStore: policyStore(periods: [(ORG): Duration.ofDays(30), (other): Duration.ofDays(5)]) )
        def now = Instant.now()

        when:
        def count = svc.purge()

        then: 'the first organisation is selected on its 30 day period'
        1 * persistence.findRequestIdsOlderThan(ORG, { it < now.minus(Duration.ofDays(29)) }, 1000) >> ['rq-1']
        1 * persistence.deleteRequestsByIds(['rq-1']) >> 1
        and: 'the second on its own 5 day period, not the first organisation one'
        1 * persistence.findRequestIdsOlderThan(other, { it > now.minus(Duration.ofDays(6)) }, 1000) >> ['rq-2']
        1 * persistence.deleteRequestsByIds(['rq-2']) >> 1
        and: 'an organisation with no period is never selected, at any age'
        0 * persistence.findRequestIdsOlderThan(unset, _, _)
        and:
        count == 2
    }

    def 'should carry on with the other organisations when one of them fails'() {
        given: 'two organisations, the first of which errors on every select'
        def other = 'https://api.tower.nf:200'
        def persistence = persistenceMock(orgs: [ORG, other])
        def svc = service(
                config: config(),
                persistenceService: persistence,
                policyStore: policyStore(periods: [(ORG): Duration.ofDays(30), (other): Duration.ofDays(30)]) )

        when:
        def count = svc.purge()

        then: 'the failure is contained - the shuffle would otherwise take a random share down with it'
        persistence.findRequestIdsOlderThan(ORG, _, _) >> { throw new RuntimeException('database is unhappy') }
        persistence.findRequestIdsOlderThan(other, _, _) >>> [['rq-1'], []]
        1 * persistence.deleteRequestsByIds(['rq-1']) >> 1
        and:
        count == 1
    }

    def 'should keep draining an organisation until it is exhausted'() {
        given: 'more aged records than fit in one batch'
        def persistence = persistenceMock()
        def svc = service(
                config: config(batchSize: 2),
                persistenceService: persistence )

        when:
        def count = svc.purge()

        then: 'a full batch means more may remain, so it goes round again'
        1 * persistence.findRequestIdsOlderThan(ORG, _, 2) >> ['rq-1', 'rq-2']
        1 * persistence.deleteRequestsByIds(['rq-1', 'rq-2']) >> 2
        then:
        1 * persistence.findRequestIdsOlderThan(ORG, _, 2) >> ['rq-3', 'rq-4']
        1 * persistence.deleteRequestsByIds(['rq-3', 'rq-4']) >> 2
        then: 'a short batch means the organisation is drained'
        1 * persistence.findRequestIdsOlderThan(ORG, _, 2) >> ['rq-5']
        1 * persistence.deleteRequestsByIds(['rq-5']) >> 1
        and: 'the whole backlog went in one pass, not one batch per run'
        count == 5
    }



    def 'should bound each batch by the configured size'() {
        given:
        def persistence = persistenceMock()
        def svc = service(
                config: config(batchSize: 50),
                persistenceService: persistence )

        when:
        svc.purge()

        then:
        1 * persistence.findRequestIdsOlderThan(ORG, _, 50) >> []
    }

}
