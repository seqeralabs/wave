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

import java.time.Duration

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.wave.configuration.RetentionConfig
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.client.ListWorkspacesResponse
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * Holds the retention period each organisation has set in Platform.
 *
 * Wave is told the period on the workspace listing it already calls while serving a request, so
 * an organisation is only known here while its members are using Wave. The entry expires after
 * {@code wave.retention.policy-max-age}, which is what stops a pass deleting on a period that may
 * since have been raised.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Requires(bean = RetentionEnabled)
@Singleton
@CompileStatic
class RetentionPolicyStore extends AbstractStateStore<Long> {

    @Inject
    private RetentionConfig config

    RetentionPolicyStore(StateProvider<String, String> provider) {
        super(provider, new MoshiEncodeStrategy<Long>() {})
    }

    @Override
    protected String getPrefix() {
        return 'wave-retention-policy/v1'
    }

    @Override
    protected Duration getDuration() {
        return config.policyMaxAge
    }

    /**
     * What this replica last wrote for each organisation, so a repeated value costs nothing.
     * Shorter than {@code policy-max-age}, so the Redis entry is still refreshed well inside
     * its own lifetime, and a changed period is picked up on the next submit either way.
     */
    private final Cache<String,Long> recentlyWritten = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(10_000)
            .build()

    /**
     * Record what the listing said for every organisation the caller belongs to, not only the one
     * the request names: any member keeps the whole organisation covered.
     *
     * An organisation that has cleared its period is removed rather than left to expire, so
     * turning retention off takes effect on the next request instead of one max-age later.
     */
    void save(String towerEndpoint, ListWorkspacesResponse workspaces) {
        for( ListWorkspacesResponse.OrgAndWorkspace it : workspaces?.orgsAndWorkspaces ?: [] ) {
            if( it.orgId == null )
                continue
            // keyed exactly as the records are, so the pass can look up what it reads off a row
            final k = new RecordOwner(towerEndpoint: towerEndpoint, orgId: it.orgId).orgKey()
            // most submits carry a listing straight from its 60s cache, so the value is usually
            // the one already stored; writing it again would cost a Redis round trip per org per
            // submit for an entry good for policy-max-age
            // Caffeine stores no nulls, so "no period" is held as zero - a real period is always
            // positive, so the two cannot be confused
            final seconds = it.waveRetentionSeconds != null ? it.waveRetentionSeconds : NO_PERIOD
            if( recentlyWritten.getIfPresent(k) == seconds )
                continue
            if( seconds != NO_PERIOD )
                put(k, seconds)
            else
                remove(k)
            recentlyWritten.put(k, seconds)
        }
    }

    static private final Long NO_PERIOD = 0L

    /**
     * @return true when this replica wrote this organisation's period recently enough that
     *      fetching the listing again would tell it nothing new
     */
    boolean isFresh(String towerEndpoint, Long orgId) {
        final k = new RecordOwner(towerEndpoint: towerEndpoint, orgId: orgId).orgKey()
        return k != null && recentlyWritten.getIfPresent(k) != null
    }

    /** @return the period, or null when the organisation has none or has not been seen recently */
    Duration periodOf(String orgKey) {
        final seconds = get(orgKey)
        // a period that is not positive would put the cutoff in the future and select every record
        // the organisation owns: Platform refuses one, and a value that arrives anyway is ignored
        if( seconds == null || seconds <= 0 ) {
            if( seconds != null )
                log.warn "Ignoring an invalid retention period of ${seconds}s for '${orgKey}' - the organisation is left alone"
            return null
        }
        return Duration.ofSeconds(seconds)
    }

}
