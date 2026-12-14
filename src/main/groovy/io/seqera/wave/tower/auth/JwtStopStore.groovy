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

import java.time.Duration

import groovy.transform.CompileStatic
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.wave.configuration.ContainerRequestConfig
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Marks the {@link JwtAuth} records that {@link JwtMonitor} must stop refreshing, because the
 * workflow that sent the token is no longer active. The value is the epoch millis of the mark.
 *
 * The refresh timers in {@link JwtTimeStore} cannot be removed one by one, so the monitor
 * checks this mark instead and drops the record.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Singleton
@CompileStatic
class JwtStopStore extends AbstractStateStore<Long> {

    @Inject
    private ContainerRequestConfig requestConfig

    JwtStopStore(StateProvider<String, String> provider) {
        super(provider, new MoshiEncodeStrategy<Long>() {})
    }

    @Override
    protected String getPrefix() {
        return 'tower-jwt-stop/v1'
    }

    /**
     * A record is refreshed for at most {@link ContainerRequestConfig#cacheDuration} from its creation,
     * so the mark does not need to outlive that
     */
    @Override
    protected Duration getDuration() {
        return requestConfig.cacheDuration
    }

    void stop(String key) {
        this.put(key, System.currentTimeMillis())
    }

    boolean isStopped(String key) {
        return this.get(key) != null
    }

}
