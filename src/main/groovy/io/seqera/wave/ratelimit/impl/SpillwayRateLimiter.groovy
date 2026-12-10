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

package io.seqera.wave.ratelimit.impl

import java.time.Duration
import java.time.Instant

import com.coveo.spillway.Spillway
import com.coveo.spillway.SpillwayFactory
import com.coveo.spillway.limit.Limit
import com.coveo.spillway.limit.LimitBuilder
import com.coveo.spillway.storage.LimitUsageStorage
import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.seqera.wave.configuration.LimitConfig
import io.seqera.wave.configuration.RateLimiterConfig
import io.seqera.wave.exception.SlowDownException
import io.seqera.wave.ratelimit.AcquireRequest
import io.seqera.wave.ratelimit.RateLimiterService
import jakarta.inject.Singleton
import jakarta.validation.constraints.NotNull
/**
 * This class manage how many requests can be requested from an user during a configurable period
 *
 * @author : jorge <jorge.aguilera@seqera.io>
 *
 */
@Slf4j
@Requires(env = 'rate-limit')
@Singleton
@CompileStatic
class SpillwayRateLimiter implements RateLimiterService {

    Spillway<String> anonymousBuilds

    Spillway<String> authsBuilds

    Spillway<String> anonymousPulls

    Spillway<String> authsPulls

    Spillway<String> timeoutErrors

    private RateLimiterConfig config

    SpillwayRateLimiter(@NotNull LimitUsageStorage storage, @NotNull RateLimiterConfig config) {
        this.config = config
        init(storage, config)
    }

    protected void init(LimitUsageStorage storage, RateLimiterConfig config){
        SpillwayFactory spillwayFactory = new SpillwayFactory(storage)
        initBuilds(spillwayFactory, config)
        initPulls(spillwayFactory, config)
        initTimeoutErrors(spillwayFactory, config)
    }

    @Override
    void acquireBuild(AcquireRequest request) throws SlowDownException {
        Spillway<String> resource = request.user ? authsBuilds : anonymousBuilds
        String key = request.user ?: request.ip
        if (!resource.tryCall(key)) {
            final prefix = request.user ? 'user' : 'IP'
            final limit = request.user ? config.build.authenticated : config.build.anonymous
            throw new SlowDownException("Request exceeded build rate limit for $prefix $key", retryAfter(limit.duration, Instant.now()))
        }
    }

    @Override
    void acquirePull(AcquireRequest request) throws SlowDownException {
        Spillway<String> resource = request.user ? authsPulls : anonymousPulls
        String key = request.user ?: request.ip
        if (!resource.tryCall(key)) {
            final prefix = request.user ? 'user' : 'IP'
            final limit = request.user ? config.pull.authenticated : config.pull.anonymous
            throw new SlowDownException("Request exceeded pull rate limit for $prefix $key", retryAfter(limit.duration, Instant.now()))
        }
    }

    /**
     * Time left until the current rate limit window ends, when the caller's quota is reset.
     * Spillway counts calls in fixed windows aligned to the epoch, see {@code LimitUtils.calculateBucket}
     *
     * @param window The limit's window duration
     * @param now The current time
     * @return The time until the next window starts, rounded up to the second and at least one second
     */
    static protected Duration retryAfter(Duration window, Instant now) {
        final millis = window.toMillis()
        final left = millis - Math.floorMod(now.toEpochMilli(), millis)
        return Duration.ofSeconds(Math.max(1L, Math.ceilDiv(left, 1000L)))
    }

    @Override
    boolean acquireTimeoutCounter(String endpoint) {
        try {
            final key = URI.create(endpoint).host
            return timeoutErrors.tryCall(key)
        }
        catch (Exception e) {
            log.debug "Unable to acquire timeout error limiter", e
            return false
        }
    }


    private void initBuilds(SpillwayFactory spillwayFactory, RateLimiterConfig config) {
        log.info "Builds anonymous rate limit: max=$config.build.anonymous.max; duration:$config.build.anonymous.duration"
        anonymousBuilds = createLimit("anonymousBuilds", spillwayFactory, config.build.anonymous)

        log.info "Builds auth rate limit: max=$config.build.authenticated.max; duration:$config.build.authenticated.duration"
        authsBuilds = createLimit("authenticatedBuilds", spillwayFactory, config.build.authenticated)
    }

    private void initPulls(SpillwayFactory spillwayFactory, RateLimiterConfig config) {
        log.info "Pulls anonymous rate limit: max=$config.pull.anonymous.max; duration:$config.pull.anonymous.duration"
        anonymousPulls = createLimit("anonymousPulls", spillwayFactory, config.pull.anonymous)

        log.info "Pulls auth rate limit: max=$config.pull.authenticated.max; duration:$config.pull.authenticated.duration"
        authsPulls = createLimit("authenticatedPulls", spillwayFactory, config.pull.authenticated)
    }

    private void initTimeoutErrors(SpillwayFactory spillwayFactory, RateLimiterConfig config) {
        log.info "Timeout errors rate limit: max=$config.timeoutErrors.maxRate.max; duration:${config.timeoutErrors.maxRate.duration}"
        timeoutErrors = createLimit("timeoutErrors", spillwayFactory, config.timeoutErrors.getMaxRate())
    }

    private static Spillway<String> createLimit(String name, SpillwayFactory spillwayFactory, LimitConfig config) {
        Limit<String> userLimit = LimitBuilder.of("perUser")
                .to(config.max)
                .per(config.duration)
                .build() as Limit<String>
        spillwayFactory.enforce(name, userLimit)
    }

}
