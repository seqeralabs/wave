/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2023-2026, Seqera Labs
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

package io.seqera.wave.service.access

import spock.lang.Specification
import java.time.Duration
import java.util.concurrent.Executors

import java.util.concurrent.ExecutionException

import io.seqera.wave.exception.HttpResponseException
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.User
import io.seqera.wave.tower.client.GetUserInfoResponse
import io.seqera.wave.tower.client.ListWorkspacesResponse
import io.seqera.wave.tower.client.TowerClient

import static io.seqera.wave.service.access.RecordAccessService.Decision

/**
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
class RecordAccessServiceTest extends Specification {

    static final String EP = 'https://platform.io/api'

    private static RecordOwner owner(Long userId, Long workspaceId) {
        new RecordOwner(towerEndpoint: EP, userId: userId, workspaceId: workspaceId)
    }

    private static ListWorkspacesResponse listing(List<List> rows) {
        new ListWorkspacesResponse(orgsAndWorkspaces: rows.collect {
            new ListWorkspacesResponse.OrgAndWorkspace(orgId: it[0] as Long, workspaceId: it[1] as Long, roles: it[2] as Set) })
    }

    private static PlatformId identity(Long workspaceId, String token='tok') {
        new PlatformId(new User(id: 7L), workspaceId, token, EP)
    }

    private static Throwable rejection() {
        new ExecutionException(new HttpResponseException(401, 'Unauthorized'))
    }

    private static GetUserInfoResponse caller(Long id) {
        new GetUserInfoResponse(user: new User(id: id))
    }

    private RecordAccessService svc(GetUserInfoResponse who, ListWorkspacesResponse wsp=null) {
        def client = Mock(TowerClient)
        client.userInfoForAccess(_, _) >> { if( who==null ) throw new RuntimeException('unreachable'); return who }
        // the read path takes the token as presented; membership and the org lookup take the stored one
        client.listWorkspacesForAccess(_, _, _) >> { if( wsp==null ) throw new RuntimeException('unreachable'); return wsp }
        client.listWorkspaces(_, _, _) >> { if( wsp==null ) throw new RuntimeException('unreachable'); return wsp }
        def result = new RecordAccessService(towerClient: client)
        result.@ioExecutor = Executors.newCachedThreadPool()
        result.@orgIdStore = Mock(OrgIdStore)
        return result
    }

    def 'should allow a public record without a token' () {
        expect:
        svc(null).check(owner(1L, 10L), 'public', null) == Decision.ALLOW
        and: 'a record written before visibility existed is public'
        svc(null).check(owner(1L, 10L), null, null) == Decision.ALLOW
        and: 'so is one with no owner, whatever it asks for'
        svc(null).check(null, 'private', null) == Decision.ALLOW
    }

    def 'should refuse a private record without a token' () {
        expect:
        svc(null).check(owner(1L, 10L), 'private', null) == Decision.UNAUTHORIZED
    }

    def 'should admit a member of the owning workspace' () {
        expect:
        svc(caller(7L), listing([[100L, 10L, ['maintain']]])).check(owner(1L, 10L), 'private', 'tok') == Decision.ALLOW
    }

    def 'should refuse a valid user outside the workspace' () {
        expect:
        svc(caller(7L), listing([[100L, 99L, ['owner']]])).check(owner(1L, 10L), 'private', 'tok') == Decision.FORBIDDEN
    }

    def 'should admit only the same user on a personal-workspace record' () {
        expect:
        svc(caller(1L)).check(owner(1L, null), 'private', 'tok') == Decision.ALLOW
    }

    def 'should not let an org role reach another user personal-workspace record' () {
        given: 'the caller holds an org role, so their listing contains a null workspace id'
        def wsp = listing([[100L, null, ['owner']]])

        expect: 'the null branch is terminal - a null-to-null match must not admit them'
        svc(caller(7L), wsp).check(owner(1L, null), 'private', 'tok') == Decision.FORBIDDEN
    }

    def 'should fail closed when the Platform cannot be reached' () {
        expect: 'user-info unreachable'
        svc(null).check(owner(1L, 10L), 'private', 'tok') == Decision.UNAVAILABLE
        and: 'workspace listing unreachable'
        svc(caller(7L), null).check(owner(1L, 10L), 'private', 'tok') == Decision.UNAVAILABLE
    }

    def 'should report a rejected token as unauthorized, not unreachable' () {
        given: 'Platform answers 401, as it arrives from a future'
        def client = Mock(TowerClient)
        client.userInfoForAccess(_, _) >> { throw rejection() }
        def svc = new RecordAccessService(towerClient: client)

        expect: 'it is a rejection, not a 503 that invites a retry'
        svc.check(owner(1L, 10L), 'private', 'stale-token') == Decision.REJECTED
    }

    def 'should take the stored token on the submit path and the presented one on the read path' () {
        given: 'a caller whose access token has expired but is refreshable'
        def client = Mock(TowerClient)
        def svc = new RecordAccessService(towerClient: client)
        def identity = identity(10L, 'stale-token')

        when: 'the submit path checks membership'
        def submit = svc.memberOf(identity)

        then: 'it goes through the refreshing client, so the stored token is used'
        1 * client.listWorkspaces(EP, _, 7L) >> listing([[1L, 10L, ['owner'] as Set]])
        0 * client.listWorkspacesForAccess(_, _, _)
        submit == Decision.ALLOW

        when: 'the read path checks the same workspace'
        def read = svc.check(owner(7L, 10L), 'private', 'stale-token')

        then: 'the token is validated exactly as presented, never swapped for a stored one'
        1 * client.userInfoForAccess(EP, _) >> caller(7L)
        1 * client.listWorkspacesForAccess(EP, _, 7L) >> listing([[1L, 10L, ['owner'] as Set]])
        0 * client.listWorkspaces(_, _, _)
        read == Decision.ALLOW
    }

    def 'should decide membership without a workspace and fail closed when unreachable' () {
        given:
        def client = Mock(TowerClient)
        def svc = new RecordAccessService(towerClient: client)

        expect: 'a personal workspace needs no listing at all'
        svc.memberOf(identity(null)) == Decision.ALLOW

        when: 'Platform cannot be reached'
        def out = svc.memberOf(identity(10L))
        then:
        1 * client.listWorkspaces(_, _, _) >> { throw new RuntimeException('unreachable') }
        out == Decision.UNAVAILABLE

        when: 'Platform rejects the token'
        def bad = svc.memberOf(identity(10L))
        then:
        1 * client.listWorkspaces(_, _, _) >> { throw rejection() }
        bad == Decision.REJECTED
    }

    def 'should refuse when Platform answers without a user' () {
        expect:
        svc(new GetUserInfoResponse(user: null)).check(owner(1L, 10L), 'private', 'tok') == Decision.UNAUTHORIZED
    }

    def 'should report a token Platform rejected apart from an unreachable Platform' () {
        given:
        def client = Mock(TowerClient) {
            userInfoForAccess(_, _) >> { throw new ExecutionException(new HttpResponseException(401, 'Unauthorized')) }
        }
        expect:
        new RecordAccessService(towerClient: client).check(owner(1L, 10L), 'private', 'stale') == Decision.REJECTED
    }

    def 'should decide the membership of the workspace a request names' () {
        given:
        def who = { Long wsp -> new PlatformId(new User(id: 7), wsp, 'tok', EP) }

        expect: 'a personal workspace is the caller own'
        svc(null).memberOf(who(null)) == Decision.ALLOW
        and:
        svc(null, listing([[100L, 10L, ['maintain']]])).memberOf(who(10L)) == Decision.ALLOW
        svc(null, listing([[100L, 99L, ['owner']]])).memberOf(who(10L)) == Decision.FORBIDDEN
        and: 'workspace listing unreachable'
        svc(null).memberOf(who(10L)) == Decision.UNAVAILABLE
    }


    def 'should ask Platform once per workspace, then answer from the store' () {
        given:
        def who = { Long wsp -> new PlatformId(new User(id: 7), wsp, 'tok', EP) }
        def client = Mock(TowerClient)
        def service = new RecordAccessService(towerClient: client)
        service.@ioExecutor = Executors.newCachedThreadPool()
        service.@orgIdStore = new OrgIdStore(new io.seqera.data.store.state.impl.LocalStateProvider())

        when: 'two callers resolve the same workspace'
        def first = service.orgIdOf(who(10L))
        def second = service.orgIdOf(who(10L))

        then: 'only the first asks Platform'
        1 * client.listWorkspaces(_, _, _) >> listing([[100L, 10L, ['maintain']]])
        and:
        first == 100L
        second == 100L
    }

    def 'should not store an organisation it could not resolve' () {
        given:
        def who = new PlatformId(new User(id: 7), 99L, 'tok', EP)
        def client = Mock(TowerClient)
        def store = new OrgIdStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        def service = new RecordAccessService(towerClient: client)
        service.@ioExecutor = Executors.newCachedThreadPool()
        service.@orgIdStore = store

        when: 'the listing has no row for the workspace'
        def result = service.orgIdOf(who)

        then:
        1 * client.listWorkspaces(_, _, _) >> listing([[100L, 10L, ['maintain']]])
        result == null
        and: 'nothing is stored, so a later call can still resolve it'
        store.get('https://platform.io/api:99') == null
    }

    def 'should give up on a listing that outlasts the budget' () {
        given:
        def who = new PlatformId(new User(id: 7), 10L, 'tok', EP)
        def client = Mock(TowerClient)
        client.listWorkspaces(_, _, _) >> { sleep(RecordAccessService.ORG_LOOKUP_TIMEOUT.toMillis() * 3); return listing([[100L, 10L, ['maintain']]]) }
        def service = new RecordAccessService(towerClient: client)
        service.@ioExecutor = Executors.newCachedThreadPool()
        service.@orgIdStore = new OrgIdStore(new io.seqera.data.store.state.impl.LocalStateProvider())

        when: 'Platform answers later than the submit is willing to wait'
        def started = System.currentTimeMillis()
        def result = service.orgIdOf(who)
        def waited = System.currentTimeMillis() - started

        then: 'the record is written without an organisation rather than the submit hanging'
        result == null
        waited < RecordAccessService.ORG_LOOKUP_TIMEOUT.toMillis() * 2
    }

    def 'should return the whole listing for the retention refresh' () {
        given: 'a caller who belongs to two organisations'
        def who = new PlatformId(new User(id: 7), 10L, 'tok', EP)
        def rows = listing([[100L, 10L, ['maintain']], [200L, 20L, ['owner']]])

        expect: 'the listing comes back whole, so one submit can refresh every period the caller sees'
        svc(null, rows).workspacesOf(who).orgsAndWorkspaces.size() == 2
        and: 'and still answers which organisation owns the workspace the request names'
        svc(null, rows).workspacesOf(who).orgIdOf(10L) == 100L

        and: 'an anonymous identity is never asked about'
        svc(null).workspacesOf(null) == null
        and: 'and an unreachable Platform is simply unknown, not a refusal'
        svc(null).workspacesOf(who) == null
    }

    def 'should resolve the organisation of the workspace a request names' () {
        given:
        def who = { Long wsp -> new PlatformId(new User(id: 7), wsp, 'tok', EP) }

        expect: 'the organisation owning that workspace'
        svc(null, listing([[100L, 10L, ['maintain']], [200L, 20L, ['owner']]])).orgIdOf(who(10L)) == 100L
        svc(null, listing([[100L, 10L, ['maintain']], [200L, 20L, ['owner']]])).orgIdOf(who(20L)) == 200L

        and: 'a personal workspace belongs to no organisation, and Platform is never asked'
        svc(null).orgIdOf(who(null)) == null
        and: 'nor is an anonymous identity'
        svc(null).orgIdOf(null) == null

        and: 'a workspace the listing does not mention'
        svc(null, listing([[100L, 10L, ['maintain']]])).orgIdOf(who(99L)) == null

        and: 'unlike the access checks, an unreachable Platform is not a refusal - the id is simply unknown'
        svc(null).orgIdOf(who(10L)) == null
    }

}
