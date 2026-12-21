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

package io.seqera.wave.core

import java.time.Instant
import java.util.regex.Matcher
import java.util.regex.Pattern

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.seqera.wave.exception.NotFoundException
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.request.ContainerRequestService
import jakarta.inject.Singleton
/**
 * Helper service to decode container request paths
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@Singleton
@CompileStatic
class RouteHandler {

    final public static Pattern ROUTE_PATHS = ~'/v2(?:/wt)?/([a-z0-9][a-z0-9_.-]+(?:/[a-z0-9][a-z0-9_.-]+)?(?:/[a-zA-Z0-9][a-zA-Z0-9_.-]+)*)/(manifests|blobs|tags)/(.+)'

    // any OCI digest `algorithm:encoded`, not only sha256, see https://github.com/opencontainers/image-spec/blob/main/descriptor.md#digests
    private static final Pattern DIGEST = ~'^[a-z0-9]+(?:[+._-][a-z0-9]+)*:[a-zA-Z0-9=_-]{32,}$'

    private ContainerRequestService tokenService

    RouteHandler(ContainerRequestService tokenService) {
        this.tokenService = tokenService
    }

    // the persisted record outlives the store entry, so its presence tells an expired token from one never issued
    private NotFoundException unknownTokenError(String token) {
        final record = loadRecordOrNull(token)
        if( !record )
            return new NotFoundException("Unknown Wave container for token '$token'")
        // a request can also leave the store early - deleted, or lost to a restart - with a future expiration on record.
        // the expiry is mirrored onto the record asynchronously, so it can lag the grant that actually lapsed
        return record.expiration?.isBefore(Instant.now())
                ? new NotFoundException("Wave container token '$token' is no longer valid - expired at ${record.expiration}")
                : new NotFoundException("Wave container token '$token' is no longer valid")
    }

    // the pull path does not otherwise need the database - a lookup failure must not turn this 404 into a 500
    private WaveContainerRecord loadRecordOrNull(String token) {
        try {
            return tokenService.loadContainerRecord(token)
        }
        catch (Exception e) {
            log.warn "Unable to load the container record of token '$token' - cause: ${e.message ?: e}"
            return null
        }
    }

    RoutePath parse(String path) {
        Matcher matcher = ROUTE_PATHS.matcher(path)
        if( !matcher.matches() )
            throw new NotFoundException("Invalid request path '$path'")

        final String type = matcher.group(2)
        final String reference = matcher.group(3)
        final List<String> parts = matcher.group(1).tokenize('/')

        if( path.startsWith('/v2/wt/') ) {
            // take the token that must be as first component after `/wt` prefix
            final token = parts.pop()
            final image = parts.join('/')
            // find out the container request that must have been submitted for the token
            final request = tokenService.getRequest(token)
            if( !request ) {
                throw unknownTokenError(token)
            }
            // freeze and mirror requests publish the image to the target registry and are
            // meant to be pulled directly from there - they must not be served via the Wave
            // proxy token path (see also ContainerRequest.durable)
            if( request.durable() ) {
                throw new NotFoundException("Container '$token' is a freeze/mirror image and must be pulled directly from '${request.containerImage}'")
            }
            // the image name (without tag) must match
            final coords = request.coordinates()
            if( image != coords.image )
                throw new NotFoundException("Unexpected container image request '$image' for token: $token")
            // a manifest requested by tag must use the reference of the request bound to the token;
            // a digest is followed as is, since clients resolve the platform manifest and the config by digest.
            // note: this does not bind digests (nor blobs) to the token, any content of the same repository
            // can still be read by digest; binding them would require per-token state of the digests reachable
            // from the token's own manifest
            if( type=='manifests' && !DIGEST.matcher(reference).matches() && reference != coords.reference )
                throw new NotFoundException("Unknown manifest reference '$reference' for container token '$token'")
            // compose the target request path in such a way that
            // - the 'registry' name is taken from the request associated to the token
            // - the 'reference' from the current request
            return RoutePath.v2path(type, coords.registry, coords.image, reference, request, token)
        }

        final String image
        final String registry

        registry = parts[0].contains('.') ? parts.pop() : null
        image = parts.join('/')

        return RoutePath.v2tokenlessPath(type, registry, image, reference)
    }

}
