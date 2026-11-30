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

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.http.HttpStatus
import io.micronaut.scheduling.TaskExecutors
import io.seqera.service.pairing.PairingEndpoint
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.auth.JwtAuth
import io.seqera.wave.tower.client.ListWorkspacesResponse
import io.seqera.wave.tower.client.TowerClient
import jakarta.inject.Inject
import jakarta.inject.Named
import jakarta.inject.Singleton

import static io.seqera.wave.util.ContainerHelper.normalisePlatformEndpoint


/**
 * Decides who may read a Wave record, and who may submit one into a workspace.
 * It asks Platform for the facts and leaves the deciding to {@link AccessRules}.
 * The Platform asked is always the one the record or the request names.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Singleton
@CompileStatic
class RecordAccessService {

    /** The outcome of an access check, with the HTTP status a refusal is answered with */
    enum Decision {
        ALLOW(HttpStatus.OK),
        /** no token, or a token Platform knows no user for */
        UNAUTHORIZED(HttpStatus.UNAUTHORIZED),
        /** Platform refused the token: expired or revoked */
        REJECTED(HttpStatus.UNAUTHORIZED),
        FORBIDDEN(HttpStatus.FORBIDDEN),
        /** Platform gave no answer, so the check fails closed */
        UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE)

        final HttpStatus status

        Decision(HttpStatus status) { this.status = status }
    }

    @Inject
    private TowerClient towerClient

    @Inject
    private OrgIdStore orgIdStore

    @Named(TaskExecutors.BLOCKING)
    @Inject
    private ExecutorService ioExecutor

    /** How long a submit waits for the organisation before giving up on it */
    static final protected Duration ORG_LOOKUP_TIMEOUT = Duration.ofSeconds(2)

    /** The read path: may the bearer of this token read the record? */
    Decision check(RecordOwner owner, String visibility, String token) {
        if( !AccessRules.isPrivate(owner, visibility) )
            return Decision.ALLOW
        if( !token )
            return Decision.UNAUTHORIZED
        final auth = JwtAuth.of(owner.towerEndpoint, token)
        return askPlatform(owner.towerEndpoint, () -> reader(owner, auth))
    }

    /** The submit path: does the caller belong to the workspace the request names? */
    Decision memberOf(PlatformId identity) {
        // a personal workspace is the caller's own
        if( identity?.workspaceId == null )
            return Decision.ALLOW
        final auth = JwtAuth.of(identity)
        // the refreshing path, so this shares the entry the organisation lookup already filled -
        // one listing per submit - and so a caller Wave just authenticated is not then refused
        return askPlatform(identity.towerEndpoint, () -> AccessRules.memberOf(
                towerClient.listWorkspaces(identity.towerEndpoint, auth, identity.userId), identity.workspaceId))
    }

    /** The token must belong to a Platform user; the kind of workspace then says which rule applies */
    private Decision reader(RecordOwner owner, JwtAuth auth) {
        final userId = towerClient.userInfoForAccess(owner.towerEndpoint, auth).user?.id
        if( userId == null )
            return Decision.UNAUTHORIZED
        if( owner.workspaceId == null )
            return AccessRules.ownedBy(owner, userId)
        // the read path judges the token as presented, so it takes no newer one from the store
        final ws = towerClient.listWorkspacesForAccess(owner.towerEndpoint, auth, userId)
        return AccessRules.memberOf(ws, owner.workspaceId)
    }

    /**
     * The organisation owning the workspace the request names.
     *
     * A workspace never moves to another organisation, so the answer is kept: the first caller to
     * resolve one spares every later caller a Platform round trip, whatever their token, and a
     * workspace already known still resolves while Platform is unreachable.
     *
     * @return the organisation id, or null when the request names no workspace, the listing has no
     *      row for it, or Platform could not be asked
     */
    Long orgIdOf(PlatformId identity) {
        if( identity?.userId == null || identity.workspaceId == null )
            return null
        final key = "${normalisePlatformEndpoint(identity.towerEndpoint)}:${identity.workspaceId}".toString()
        final known = orgIdStore.get(key)
        if( known != null )
            return known
        final resolved = workspacesOf(identity)?.orgIdOf(identity.workspaceId)
        if( resolved != null )
            orgIdStore.put(key, resolved)
        return resolved
    }

    /**
     * The organisations and workspaces the caller belongs to, to record who owns their records.
     *
     * Unlike the access checks this never refuses: what it returns is stored, not gated on, so a
     * Platform that cannot answer leaves the organisation null rather than failing the request.
     *
     * It also gets its own budget. The connector retries a timeout up to
     * {@code wave.pairing.channel.max-attempts} times with exponential backoff, which is right for
     * a value a request depends on and wrong for a best-effort one: a submit whose user info and
     * credentials are already cached would otherwise start stalling for minutes the moment
     * Platform goes down. The wait is bounded here instead, so an outage costs one short wait.
     *
     * @return the listing, or null when the request is anonymous or Platform could not be asked
     */
    ListWorkspacesResponse workspacesOf(PlatformId identity) {
        if( identity?.userId == null )
            return null
        try {
            return CompletableFuture
                    .supplyAsync(() -> towerClient.listWorkspaces(identity.towerEndpoint, JwtAuth.of(identity), identity.userId), ioExecutor)
                    .get(ORG_LOOKUP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        }
        catch( Exception e ) {
            // the record is stored without an organisation, permanently: retention will never
            // select it, and nothing downstream can tell that apart from a personal workspace
            log.warn "Org lookup failed for workspace '${identity.workspaceId}' at '${identity.towerEndpoint}', the record is stored without an organisation - cause: ${e}"
            return null
        }
    }

    /** Any failure to get an answer from Platform - an empty reply included - becomes a refusal */
    private static Decision askPlatform(String endpoint, Supplier<Decision> question) {
        try {
            return question.get()
        }
        catch( Exception e ) {
            log.debug "Access check - no answer from Seqera Platform at '$endpoint' - cause: ${e.message ?: e}"
            return AccessRules.onFailure(e)
        }
    }

}
