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

package io.seqera.wave.ratelimit

import java.time.Duration

import groovy.transform.CompileStatic
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.wave.core.RoutePath
import jakarta.inject.Singleton
/**
 * Remembers which manifests have already been charged to the pull rate limit, by Wave token and digest.
 *
 * The request that created the token was charged already. When a pipeline fans out, every task pulls the
 * same manifest through the same token: charging only the first pull makes the cost follow the containers
 * a pipeline uses, not the number of its tasks.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Singleton
@CompileStatic
class PullChargeStore extends AbstractStateStore<Long> {

    // a long running pipeline pays again once per period for each container it keeps pulling
    static final private Duration DURATION = Duration.ofHours(1)

    PullChargeStore(StateProvider<String, String> provider) {
        super(provider, new MoshiEncodeStrategy<Long>() {})
    }

    @Override
    protected String getPrefix() {
        return 'wave-pull-charge/v1'
    }

    @Override
    protected Duration getDuration() {
        return DURATION
    }

    /**
     * @param route The requested manifest
     * @return {@code true} when this manifest pull must be charged: it's not made through a Wave token,
     * or it's the first pull of this digest through this token
     */
    boolean mustCharge(RoutePath route) {
        return !route.token || get(chargeKey(route)) == null
    }

    /**
     * Record that a manifest pull through a Wave token was charged, so that the next pulls of the same digest
     * through the same token are not
     *
     * @param route The requested manifest
     */
    void charged(RoutePath route) {
        if( route.token )
            put(chargeKey(route), System.currentTimeMillis())
    }

    static protected String chargeKey(RoutePath route) {
        return "${route.token}/${route.reference}".toString()
    }
}
