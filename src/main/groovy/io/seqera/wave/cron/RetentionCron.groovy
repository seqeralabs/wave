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

package io.seqera.wave.cron

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Requires
import io.micronaut.scheduling.annotation.Scheduled
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.service.retention.RetentionLockStore
import io.seqera.wave.service.retention.RetentionService
import jakarta.inject.Inject
/**
 * Run the data retention purge periodically.
 *
 * Only the replica that takes the Redis lease runs a pass; the purge itself is idempotent, so
 * the lease is there to stop every replica scanning the same tables rather than to protect
 * correctness.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Requires(bean = RetentionEnabled)
@Context
@CompileStatic
class RetentionCron {

    @Inject
    private RetentionService retentionService

    @Inject
    private RetentionLockStore lockStore

    @Scheduled(fixedRate = '${wave.retention.interval:1h}', initialDelay = '${wave.retention.interval:1h}')
    void purge() {
        try {
            if( !lockStore.acquire() ) {
                log.debug "Data retention pass already owned by another replica - skipping"
                return
            }
            final count = retentionService.purge()
            log.info "Data retention pass completed - removed ${count} record(s)"
        }
        catch (Exception e) {
            log.error "Data retention pass failed - cause: ${e.message}", e
        }
    }

}
