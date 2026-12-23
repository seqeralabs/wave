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

package io.seqera.wave.service.request

import java.time.Duration

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.wave.configuration.ContainerRequestConfig
import jakarta.inject.Singleton
/**
 * Implements a store for the expiry of a {@link ContainerRequest}
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Singleton
@CompileStatic
class ContainerRequestExpiryStoreImpl extends AbstractStateStore<TokenData> implements ContainerRequestExpiryStore {

    private ContainerRequestConfig config

    ContainerRequestExpiryStoreImpl(StateProvider<String, String> delegate, ContainerRequestConfig config) {
        super(delegate, new MoshiEncodeStrategy<TokenData>(){})
        this.config = config
    }

    @Override
    protected String getPrefix() {
        return 'wave-token-expiry/v1'
    }

    @Override
    protected Duration getDuration() {
        return config.cacheMaxDuration
    }

    @Override
    TokenData get(String key) {
        return (TokenData) super.get(key)
    }

    @Override
    void put(String key, TokenData value, Duration ttl) {
        super.put(key, value, ttl)
    }

}
