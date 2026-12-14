/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2026, Seqera Labs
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

package io.seqera.wave.proxy

import groovy.transform.CompileStatic
import io.micronaut.http.HttpRequest
import io.micronaut.http.annotation.ClientFilter
import io.micronaut.http.annotation.RequestFilter
import io.seqera.wave.auth.RegistryHostGuard
import io.seqera.wave.core.RegistryProxyService
import jakarta.inject.Inject
/**
 * Checks every request of the {@code stream-client} used to stream registry blobs, including the redirects the
 * Micronaut client follows by itself: a registry must not redirect Wave to an internal host.
 */
@CompileStatic
@ClientFilter(serviceId = RegistryProxyService.STREAM_CLIENT_ID)
class StreamClientHostCheck {

    @Inject
    private RegistryHostGuard hostGuard

    @RequestFilter
    void checkHost(HttpRequest<?> request) {
        hostGuard.checkUri(request.uri)
    }
}
