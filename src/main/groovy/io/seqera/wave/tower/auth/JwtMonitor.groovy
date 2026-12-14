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

package io.seqera.wave.tower.auth

import java.time.Instant

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Context
import io.micronaut.scheduling.TaskScheduler
import io.seqera.wave.configuration.ContainerRequestConfig
import io.seqera.wave.tower.client.TowerClient
import jakarta.annotation.PostConstruct
import jakarta.inject.Inject
/**
 * Implement a service that monitor JWT token record and
 * periodically refresh them to avoid they expiry
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@Context
@CompileStatic
class JwtMonitor implements Runnable {

    @Inject
    private JwtAuthStore authStore

    @Inject
    private TowerClient towerClient

    @Inject
    private TaskScheduler taskScheduler

    @Inject
    private JwtTimeStore jwtTimeStore

    @Inject
    private TaskScheduler scheduler

    @Inject
    private JwtConfig jwtConfig

    @Inject
    private ContainerRequestConfig requestConfig

    @PostConstruct
    private init() {
        log.info "Creating JWT heartbeat - $jwtConfig"
        // use randomize initial delay to prevent multiple replicas running at the same time
        scheduler.scheduleAtFixedRate(
                jwtConfig.monitorDelayRandomized,
                jwtConfig.monitorInterval,
                this )
    }

    void run() {
        final now = Instant.now()
        final keys = jwtTimeStore.getRange(0, now.epochSecond, jwtConfig.monitorCount)

        for( String it : keys ) {
            try {
                check0(it, now)
            }
            catch (InterruptedException e) {
                throw new InterruptedException()
            }
            catch (Throwable t) {
                log.error("Unexpected error in JWT heartbeat while processing key: $it", t)
            }
        }
    }

    protected void check0(String key, Instant now) {
        log.trace "JWT checking record status for key: $key"

        // get the jwt info the given "timer" and refresh it
        final entry = authStore.get(key)
        if( !entry ) {
            // expected once a run ends: the container request watcher retires the record, leaving its
            // timer to come due one last time with nothing behind it
            log.debug "JWT record not found - key=$key"
            return
        }
        // ignore record without an empty refresh field
        if( !entry.refresh ) {
            log.debug "JWT record refresh ignored - entry=$entry"
            return
        }
        // check that's a `createdAt` field (it may be missing in legacy records)
        if( !entry.createdAt ) {
            log.warn "JWT record has no receivedAt timestamp - entry=$entry"
            return
        }
        if( !entry.endpoint ) {
            log.warn "JWT record has no endpoint field - entry=$entry"
            return
        }
        // a keyless legacy record would have the refreshed token stored under a 'null' key, leaving
        // the real one silently unrefreshed
        if( !entry.key ) {
            log.warn "JWT record has no key field - entry=$entry"
            return
        }
        // check if the JWT record is expired
        final deadline = entry.createdAt + requestConfig.cacheDuration
        if( now > deadline ) {
            log.debug "JWT record expired - entry=$entry; deadline=$deadline; "
            return
        }

        log.trace "JWT refresh request - entry=$entry; deadline=$deadline"
        try {
            // note: refresh directly rather than making a call that carries the stored access token.
            // This heartbeat runs at the token's own lifetime, so such a call is answered 401 before
            // the connector refreshes and retries it — three requests to Platform instead of one.
            towerClient.refreshJwtToken(entry.endpoint, entry)
        } catch (Throwable t) {
            log.error("Unexpected error in JWT heartbeat while processing entry: ${entry}", t)
        }
        jwtTimeStore.setRefreshTimer(key)
    }

}
