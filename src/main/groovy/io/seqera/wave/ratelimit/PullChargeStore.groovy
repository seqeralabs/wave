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
import io.micronaut.context.annotation.Requires
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.wave.configuration.RateLimiterConfig
import io.seqera.wave.core.RoutePath
import jakarta.inject.Singleton
/**
 * Remembers which manifests have already been charged to the pull rate limit, by Wave token and digest.
 *
 * The request that created the token was charged already. When a pipeline fans out, every task pulls the
 * same manifest through the same token: charging only the first pull in each rate limit window makes the
 * cost follow the containers a pipeline uses, not the number of its tasks.
 *
 * Charging the first pull in each window, rather than none, keeps a cost on long-lived tokens.
 *
 * This applies only to pulls by Platform users: anonymous pulls are all charged, because an anonymous
 * token is the cheap one to mint.
 *
 * The check and the record are not atomic: the pulls in flight before the first one is recorded are all
 * charged. This over-charges only the opening of a fan-out, and keeps a refused pull charged again on retry.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Singleton
@Requires(env = 'rate-limit')
@CompileStatic
class PullChargeStore extends AbstractStateStore<Long> {

    private RateLimiterConfig config

    PullChargeStore(StateProvider<String, String> provider, RateLimiterConfig config) {
        super(provider, new MoshiEncodeStrategy<Long>() {})
        this.config = config
    }

    @Override
    protected String getPrefix() {
        return 'wave-pull-charge/v1'
    }

    @Override
    protected Duration getDuration() {
        return config.pull.authenticated.duration
    }

    /**
     * @param route The requested manifest
     * @return {@code true} when this manifest pull must be charged: it's anonymous, it's not made through
     * a Wave token, or it's the first pull of this digest through this token in the current rate limit window
     */
    boolean mustCharge(RoutePath route) {
        return !exempted(route) || get(chargeKey(route)) == null
    }

    /**
     * Record that a Platform user's manifest pull through a Wave token was charged, so that the next pulls of
     * the same digest through the same token are not, for one window of the authenticated pull limit
     *
     * @param route The requested manifest
     */
    void charged(RoutePath route) {
        if( !exempted(route) )
            return
        // the record lasts one window of the authenticated pull limit (1 minute in prod) from this pull, so a
        // container costs at most one pull per window however many tasks pull it
        put(chargeKey(route), System.currentTimeMillis())
    }

    /**
     * @return {@code true} when the repeat pulls of this manifest can be exempted: it's pulled by a Platform user
     * through a Wave token
     */
    static protected boolean exempted(RoutePath route) {
        return route.token && route.identity.userEmail
    }

    static protected String chargeKey(RoutePath route) {
        return "${route.token}/${route.reference}".toString()
    }
}
