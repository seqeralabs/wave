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
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Elects the single replica that runs a retention pass. {@code putIfAbsent} is a Redis
 * {@code SET NX PX}, so only one caller wins and the lease expires on its own if that replica
 * dies mid-pass.
 *
 * Note this is leader election, unlike the other {@code putIfAbsent} users in Wave, which dedup
 * per work item - a retention pass has no work item to key on.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Requires(bean = RetentionEnabled)
@Singleton
@CompileStatic
class RetentionLockStore extends AbstractStateStore<String> {

    @Inject
    private RetentionConfig config

    RetentionLockStore(StateProvider<String, String> provider) {
        super(provider, new MoshiEncodeStrategy<String>() {})
    }

    @Override
    protected String getPrefix() {
        return 'wave-retention-lock/v1'
    }

    /**
     * The lease is only ever freed by this TTL, so it has to expire before the next tick.
     */
    @Override
    protected Duration getDuration() {
        // the only thing that frees the lease, so it has to outlast the pass and expire before the
        // next tick: the pass stops at half the interval, the tick comes at a whole one
        return config.interval.dividedBy(4).multipliedBy(3)
    }

    /**
     * @return {@code true} when this replica took the lease and should run the pass. The lease is
     *      never released: a pass stops at half the interval, so it expires before the next tick.
     */
    boolean acquire() {
        return putIfAbsent(KEY, 'held')
    }

    static private final String KEY = 'retention'

}
