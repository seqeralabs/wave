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

package io.seqera.wave.configuration

import java.time.Duration

import groovy.transform.CompileStatic
import groovy.transform.ToString
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Value
import jakarta.annotation.PostConstruct
/**
 * Model the data retention config options
 *
 * No retention period lives here: a period is set per organisation in Platform. This configures
 * only the cleanup pass itself.
 *
 * Micronaut rejects a duration that does not parse; the batch size is checked here because a
 * non-positive one would make the pass do nothing rather than fail.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Context
@CompileStatic
@ToString(includeNames = true, includePackage = false)
class RetentionConfig {

    @Value('${wave.retention.enabled:false}')
    boolean enabled

    @Value('${wave.retention.interval:1h}')
    Duration interval

    /**
     * How long a cached organisation period stays usable. A pass reaching an organisation whose
     * period was cached longer ago than this skips it rather than deleting on what Wave last saw.
     *
     * This bounds how long a replaced period is applied to an idle organisation; for one whose
     * members are using Wave the bound is {@link #policyRefreshWindow}. It does not prevent a
     * replaced period being applied - only how long for.
     */
    @Value('${wave.retention.policy-max-age:24h}')
    Duration policyMaxAge

    /**
     * How long a replica goes without asking Platform again for an organisation it has already
     * asked about. This is what bounds how long a replaced period keeps being applied, so it is
     * minutes rather than hours; raising it trades freshness for fewer calls per organisation.
     */
    @Value('${wave.retention.policy-refresh-window:5m}')
    Duration policyRefreshWindow

    // bounds the work a single batch does against the database and the object storage
    @Value('${wave.retention.batch-size:1000}')
    int batchSize

    @PostConstruct
    private void init() {
        if( batchSize <= 0 )
            throw new IllegalArgumentException("Config setting 'wave.retention.batch-size' must be greater than zero - offending value: ${batchSize}")
        // Micronaut rejects a duration that does not parse, but '0s' parses: it would give a zero
        // ttl on every stored period and a zero lease, so the pass would never have one to apply
        final durations = [
                'wave.retention.interval'             : interval,
                'wave.retention.policy-refresh-window': policyRefreshWindow,
                'wave.retention.policy-max-age'       : policyMaxAge ] as Map<String,Duration>
        for( Map.Entry<String,Duration> it : durations.entrySet() ) {
            if( it.value == null || it.value.isNegative() || it.value.isZero() )
                throw new IllegalArgumentException("Config setting '${it.key}' must be greater than zero - offending value: ${it.value}")
        }
        // otherwise the stored period expires while a replica still believes it is fresh, and the
        // organisation is quietly skipped by every pass instead of being refreshed
        if( policyMaxAge < policyRefreshWindow )
            throw new IllegalArgumentException("Config setting 'wave.retention.policy-max-age' must not be shorter than 'wave.retention.policy-refresh-window' - offending values: ${policyMaxAge} and ${policyRefreshWindow}")
        if( enabled )
            log.info "Data retention enabled - ${this}"
        else
            log.debug "Data retention disabled - no record is removed"
    }
}
