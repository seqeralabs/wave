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

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.wave.configuration.RetentionConfig
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.tower.client.ListWorkspacesResponse
import jakarta.inject.Inject
import jakarta.inject.Singleton

import static io.seqera.wave.util.ContainerHelper.normalisePlatformEndpoint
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

    /** An organisation id is only unique within one Platform, and several may pair with one Wave */
    static String key(String towerEndpoint, Long orgId) {
        return "${normalisePlatformEndpoint(towerEndpoint)}:${orgId}"
    }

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
            final k = key(towerEndpoint, it.orgId)
            if( it.waveRetentionSeconds != null )
                put(k, it.waveRetentionSeconds)
            else
                remove(k)
        }
    }

    /** @return the period, or null when the organisation has none or has not been seen recently */
    Duration periodOf(String orgKey) {
        final seconds = get(orgKey)
        return seconds != null ? Duration.ofSeconds(seconds) : null
    }

}
