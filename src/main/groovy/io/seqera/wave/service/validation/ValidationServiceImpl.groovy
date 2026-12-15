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

package io.seqera.wave.service.validation

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Value
import io.micronaut.core.annotation.Nullable
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.core.RoutePath
import io.seqera.wave.model.ContainerCoordinates
import io.seqera.wave.util.StringUtils
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Validation service
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Singleton
@CompileStatic
class ValidationServiceImpl implements ValidationService {

    enum RepoType { Build, Cache, Mirror }

    static private final List<String> VALID_PROTOCOLS = ['http','https']

    @Inject
    @Nullable
    private BuildConfig buildConfig

    @Nullable
    @Value('${wave.proxy.deny-registries}')
    private List<String> denyRegistries

    @Override
    String checkEndpoint(String endpoint) {
        final scheme = StringUtils.getUrlProtocol(endpoint)
        if( !scheme ) {
            return "Missing endpoint protocol — offending value: $endpoint"
        }

        if( scheme.toLowerCase() !in VALID_PROTOCOLS ) {
            return "Invalid endpoint protocol — offending value: $endpoint"
        }

        try {
            new URI(endpoint)
        }
        catch (URISyntaxException e) {
            return "Invalid endpoint '${endpoint}' — cause: ${e.getMessage()}"
        }

        return null
    }

    @Override
    String checkContainerName(String name) {
        if( !name )
            return null
        // check does not start with a protocol prefix
        final prot = StringUtils.getUrlProtocol(name)
        if( prot ) {
            return "Invalid container repository name — offending value: '$name'"
        }

        try {
            ContainerCoordinates.parse(name)
        }
        catch (IllegalArgumentException e) {
            return "Invalid container image name — offending value: '$name'"
        }
        return null
    }

    @Override
    String checkBuildRepository(String repo, RepoType type ) {
        if( !repo && type!=RepoType.Mirror )
            return null
        // repo is required when using mirror more
        if( !repo && type==RepoType.Mirror )
            return "Missing target build repository required by 'mirror' mode"
        final typeStr = type==RepoType.Cache ? "build cache" : "build"
        // check does not start with a protocol prefix
        final prot = StringUtils.getUrlProtocol(repo)
        if( prot )
            return "Container ${typeStr} repository should not include any protocol prefix - offending value: '$repo'"
        // check no tag is included
        final coords = ContainerCoordinates.parse(repo)
        if( !coords.repository && type!=RepoType.Mirror )
            return "Container ${typeStr} repository is invalid or incomplete - offending value: '$repo'"
        if( coords.reference && repo.endsWith(":${coords.reference}") )
            return "Container ${typeStr} repository should not include any tag suffix - offending value: '$repo'"
        if( type==RepoType.Mirror && !isCustomRepo(coords.registry) )
            return "Mirror registry not allowed - offending value '${repo}'"
        else
            return null
    }

    /**
     * Wave reads its own build, cache and public registries with its own credentials, whoever the caller is
     * (see RegistryCredentialsProviderImpl). An image on them is therefore allowed only in the build or the
     * public repository, i.e. an image Wave built.
     *
     * @param image The container image requested by the caller
     * @return An error message when the image is not allowed, or {@code null} otherwise
     */
    @Override
    String checkOwnRegistryImage(String image) {
        if( !image || !buildConfig )
            return null
        final ContainerCoordinates coords
        try {
            coords = ContainerCoordinates.parse(image)
        }
        catch (IllegalArgumentException e) {
            return null  // reported by checkContainerName
        }
        final buildRepo = buildConfig.defaultBuildRepository
        final publicRepo = buildConfig.defaultPublicRepository
        if( !coords.sameRegistry(buildRepo) && !coords.sameRegistry(buildConfig.defaultCacheRepository) && !coords.sameRegistry(publicRepo) )
            return null
        // an image Wave built: '<build repo>:<tag>', '<build repo>/<name>:<tag>' (the 'imageSuffix' name strategy)
        // or '<public repo>/<name>:<tag>'
        // a '.' or '..' segment could leave the repository
        final segments = coords.image.tokenize('/')
        if( !segments.contains('.') && !segments.contains('..') && (inRepository(coords, buildRepo) || inRepository(coords, publicRepo)) )
            return null
        return "Container image not allowed - offending value: '$image'"
    }

    /**
     * Check an image a request builds on: the base of a build, an included image or the source of a mirror.
     * No request may build on an image of Wave's build, cache or public registries, other than an image of the
     * public repository, nor on an image of a registry in {@code wave.proxy.deny-registries}: Wave would read
     * it with its own credentials, or from an internal host.
     *
     * @param image The container image name
     * @return An error message when the image is not allowed, or {@code null} otherwise
     */
    @Override
    String checkSourceImage(String image) {
        if( image == null )
            return null
        final ContainerCoordinates coords
        try {
            coords = ContainerCoordinates.parse(image)
        }
        catch (IllegalArgumentException e) {
            // fail closed: a name this check can't read may still be read by the build
            return "Invalid container image name - offending value: '$image'"
        }
        final reason = deniedSource(coords.registry, coords.image)
        return reason ? "Container image '$image' $reason" : null
    }

    /**
     * Check the location of a container layer or build context: a {@code docker://} location is a blob read
     * through Wave, so it follows the same rule as {@link #checkSourceImage(java.lang.String)}
     *
     * @param location The layer location
     * @return An error message when the location is not allowed, or {@code null} otherwise
     */
    @Override
    String checkLayerLocation(String location) {
        if( !location?.startsWith('docker://') )
            return null
        final RoutePath route
        try {
            route = RoutePath.parse(location)
        }
        catch (IllegalArgumentException e) {
            return "Invalid container layer location - offending value: '$location'"
        }
        final reason = deniedSource(route.registry, route.image)
        return reason ? "Container layer location '$location' $reason" : null
    }

    /**
     * @return Why an image cannot be built on, or {@code null} when it can
     */
    protected String deniedSource(String registry, String image) {
        if( ContainerCoordinates.isDeniedHost(registry, denyRegistries) )
            return "is on a registry that is not allowed"
        if( !buildConfig )
            return null
        final ownRegistry = [buildConfig.defaultBuildRepository, buildConfig.defaultCacheRepository, buildConfig.defaultPublicRepository]
                .any(it -> it && ContainerCoordinates.normalizeHost(registryOf(it))==ContainerCoordinates.normalizeHost(registry))
        if( !ownRegistry )
            return null
        // the public repository holds the images anyone may pull; a '.' or '..' segment could leave it
        final segments = image.tokenize('/')
        if( !segments.contains('.') && !segments.contains('..') && inRepository(ContainerCoordinates.normalizeHost(registry) + '/' + image, buildConfig.defaultPublicRepository) )
            return null
        return "is on a registry Wave builds to and cannot be used to build another image - use an image from another registry"
    }

    static private String registryOf(String repository) {
        final p = repository.indexOf('/')
        return p!=-1 ? repository.substring(0,p) : repository
    }

    static private boolean inRepository(ContainerCoordinates coords, String repo) {
        return inRepository(ContainerCoordinates.normalizeHost(coords.registry) + '/' + coords.image, repo)
    }

    /**
     * @param name A repository name, with the registry host in its canonical form
     * @param repo A configured repository e.g. {@code wave.build.repo}
     */
    static private boolean inRepository(String name, String repo) {
        if( !repo )
            return false
        final registry = registryOf(repo)
        final canonical = ContainerCoordinates.normalizeHost(registry) + repo.substring(registry.length())
        return name == canonical || name.startsWith(canonical + '/')
    }

    boolean isCustomRepo(String repo) {
        if( !repo )
            return false
        if( !buildConfig )
            return true
        if( buildConfig.defaultPublicRepository && repo.startsWith(buildConfig.defaultPublicRepository) )
            return false
        if( buildConfig.defaultBuildRepository && repo.startsWith(buildConfig.defaultBuildRepository) )
            return false
        if( buildConfig.defaultCacheRepository && repo.startsWith(buildConfig.defaultCacheRepository) )
            return false
        return true
    }

}
