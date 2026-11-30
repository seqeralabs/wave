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

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Value
import io.micronaut.http.HttpStatus
import io.micronaut.scheduling.TaskExecutors
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.auth.JwtAuth
import io.seqera.wave.tower.client.TowerClient
import jakarta.annotation.PostConstruct
import jakarta.inject.Inject
import jakarta.inject.Named
import jakarta.inject.Singleton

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

    @Named(TaskExecutors.BLOCKING)
    @Inject
    private ExecutorService ioExecutor

    /** How long a submit may wait for the organisation before giving up on it */
    @Value('${wave.access-check.org-lookup.timeout:2s}')
    private Duration orgLookupTimeout

    /** How long a failed lookup is remembered, so an outage costs one wait per caller */
    @Value('${wave.access-check.org-lookup.back-off:1m}')
    private Duration orgLookupBackOff

    private Cache<String,Boolean> recentFailures

    @PostConstruct
    protected void init() {
        recentFailures = Caffeine.newBuilder()
                .expireAfterWrite(orgLookupBackOff)
                .maximumSize(10_000)
                .build()
    }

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
        return askPlatform(identity.towerEndpoint, () -> member(identity.towerEndpoint, auth, identity.userId, identity.workspaceId))
    }

    /** The token must belong to a Platform user; the kind of workspace then says which rule applies */
    private Decision reader(RecordOwner owner, JwtAuth auth) {
        final userId = towerClient.userInfoForAccess(owner.towerEndpoint, auth).user?.id
        if( userId == null )
            return Decision.UNAUTHORIZED
        return owner.workspaceId == null
                ? AccessRules.ownedBy(owner, userId)
                : member(owner.towerEndpoint, auth, userId, owner.workspaceId)
    }

    private Decision member(String endpoint, JwtAuth auth, Long userId, Long workspaceId) {
        return AccessRules.memberOf(towerClient.listWorkspacesForAccess(endpoint, auth, userId), workspaceId)
    }

    /**
     * The organisation owning the workspace the request names, to be recorded on its records.
     *
     * Unlike the access checks this never refuses: the organisation is stored, not gated on, so a
     * Platform that cannot answer leaves it null rather than failing the request.
     *
     * It also gets its own budget. The connector retries a timeout up to
     * {@code wave.pairing.channel.max-attempts} times with exponential backoff, which is right for
     * a value a request depends on and wrong for a best-effort one: a submit whose user info and
     * credentials are already cached would otherwise start stalling for minutes the moment
     * Platform goes down. So the wait is bounded here, and a failure is remembered briefly so an
     * outage costs one wait per caller rather than one per submit.
     *
     * @return the organisation id, or null when the request names no workspace, the listing has no
     *      row for it, or Platform could not be asked
     */
    Long orgIdOf(PlatformId identity) {
        if( identity?.workspaceId == null )
            return null
        final key = "${identity.towerEndpoint}:${identity.userId}".toString()
        if( recentFailures.getIfPresent(key) != null ) {
            log.debug "Org lookup skipped for '${identity.towerEndpoint}' - it failed within the last ${orgLookupBackOff}"
            return null
        }
        try {
            return CompletableFuture
                    .supplyAsync(() -> towerClient.listWorkspaces(identity.towerEndpoint, JwtAuth.of(identity), identity.userId), ioExecutor)
                    .get(orgLookupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    ?.orgIdOf(identity.workspaceId)
        }
        catch( Exception e ) {
            // the record is stored without an organisation, permanently: retention will never
            // select it, and nothing downstream can tell that apart from a personal workspace
            recentFailures.put(key, Boolean.TRUE)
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
