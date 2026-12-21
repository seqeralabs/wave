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
        // naming the default repository Wave uses for the same purpose pushes where Wave pushes anyway, under the
        // name Wave picks: images go to the build or, when frozen, the public repository, the cache only to the cache one
        final defaults = type==RepoType.Build
                ? [buildConfig?.defaultBuildRepository, buildConfig?.defaultPublicRepository]
                : type==RepoType.Cache ? [buildConfig?.defaultCacheRepository] : []
        if( repo in defaults.findAll() )
            return null
        // Wave lends its own credentials for its own registries and for denied ones, so a
        // caller-chosen push or cache target cannot be on them
        if( ContainerCoordinates.isDeniedHost(coords.registry, denyRegistries) || isOwnRegistry(coords.registry, buildConfig) )
            return type==RepoType.Mirror
                    ? "Mirror registry not allowed - offending value '${repo}'"
                    : "Container ${typeStr} repository not allowed - offending value: '$repo'"
        return null
    }

    /**
     * Check an image a request names e.g. its container image or the image to inspect. It may not be on a registry
     * in {@code wave.proxy.deny-registries}. Wave reads its own build, cache and public registries with its own
     * credentials, whoever the caller is (see RegistryCredentialsProviderImpl), so an image on them is allowed only
     * in the public repository, whose images anyone may pull. An image of the build repository is reached by
     * sending the request that builds it, never by its name: the name is shown in logs and pages, so it can't
     * grant access to the image. The tokens Wave issues for its own builds and mirrors are not checked here, so
     * they still pull from those registries.
     *
     * @param image The container image requested by the caller
     * @return An error message when the image is not allowed, or {@code null} otherwise
     */
    @Override
    String checkOwnRegistryImage(String image) {
        // an invalid name is reported by checkContainerName
        final coords = parseOrNull(image)
        if( coords == null )
            return null
        final allowed = !ContainerCoordinates.isDeniedHost(coords.registry, denyRegistries)
                && (!isOwnRegistry(coords.registry, buildConfig)
                    || inRepository(repositoryName(coords.registry, coords.image), buildConfig.defaultPublicRepository))
        return allowed ? null : "Container image not allowed - offending value: '$image'"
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
        // an empty value is a field the request doesn't set
        if( !image )
            return null
        // fail closed: a name this check can't read may still be read by the build
        final coords = parseOrNull(image)
        if( coords == null )
            return "Invalid container image name - offending value: '$image'"
        final reason = deniedSource(coords.registry, coords.image, denyRegistries, buildConfig)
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
        final route = routeOrNull(location)
        if( route == null )
            return "Invalid container layer location - offending value: '$location'"
        final reason = deniedSource(route.registry, route.image, denyRegistries, buildConfig)
        return reason ? "Container layer location '$location' $reason" : null
    }

    /**
     * The rule shared by {@link #checkSourceImage} and {@link #checkLayerLocation}: a denied registry is never
     * allowed, and an own registry only for an image of the public repository
     *
     * @param registry The registry host of the image e.g. {@code quay.io}
     * @param image The image path in the registry, without tag or digest e.g. {@code user/image}
     * @param denied The denied registries, see {@code wave.proxy.deny-registries}
     * @param config The build config with Wave's own repositories, {@code null} when builds are disabled
     * @return Why the image cannot be built on, to be appended to the image name, or {@code null} when it can
     */
    static protected String deniedSource(String registry, String image, List<String> denied, BuildConfig config) {
        if( ContainerCoordinates.isDeniedHost(registry, denied) )
            return "is on a registry that is not allowed"
        // the public repository holds the images anyone may pull
        final ownImage = isOwnRegistry(registry, config) && !inRepository(repositoryName(registry, image), config.defaultPublicRepository)
        return ownImage ? "is on a registry Wave builds to and cannot be used to build another image - use an image from another registry" : null
    }

    /**
     * @param registry A registry host, compared in its canonical form, see {@link ContainerCoordinates#normalizeHost}
     * @param config The build config, {@code null} when builds are disabled
     * @return Whether the registry is the one of Wave's build, cache or public repository. A host on another port is
     *      another registry, as for the credentials Wave lends (see {@link io.seqera.wave.core.ContainerPath#sameRegistry}),
     *      while a denied host is denied on any port
     */
    static private boolean isOwnRegistry(String registry, BuildConfig config) {
        final host = ContainerCoordinates.normalizeHost(registry)
        return config && [config.defaultBuildRepository, config.defaultCacheRepository, config.defaultPublicRepository]
                .any(it -> it && ContainerCoordinates.normalizeHost(registryOf(it)) == host)
    }

    /**
     * @param name A repository name, with the registry host in its canonical form, see {@link #repositoryName}
     * @param repo A configured repository e.g. {@code wave.build.repo}
     * @return Whether the name is the repository or below it; a '.' or '..' segment could leave it, so it never is
     */
    static private boolean inRepository(String name, String repo) {
        final segments = name.tokenize('/')
        if( !repo || segments.contains('.') || segments.contains('..') )
            return false
        final registry = registryOf(repo)
        final canonical = repositoryName(registry, repo.substring(registry.length()).replaceFirst('^/', ''))
        return name == canonical || name.startsWith(canonical + '/')
    }

    /**
     * @param registry A registry host e.g. {@code Quay.io.}
     * @param image The image path in the registry e.g. {@code user/image}, or empty for the registry alone
     * @return The repository name with the host in its canonical form e.g. {@code quay.io/user/image}
     */
    static private String repositoryName(String registry, String image) {
        return ContainerCoordinates.normalizeHost(registry) + (image ? '/' + image : '')
    }

    /**
     * @param repository A repository name e.g. {@code quay.io/user/image}
     * @return Its registry host, as written e.g. {@code quay.io}
     */
    static private String registryOf(String repository) {
        final p = repository.indexOf('/')
        return p!=-1 ? repository.substring(0,p) : repository
    }

    /**
     * @return The coordinates of the image, or {@code null} when it is empty or cannot be parsed
     */
    static private ContainerCoordinates parseOrNull(String image) {
        try {
            return image ? ContainerCoordinates.parse(image) : null
        }
        catch (IllegalArgumentException e) {
            return null
        }
    }

    /**
     * @return The route of a {@code docker://} location, or {@code null} when it cannot be parsed
     */
    static private RoutePath routeOrNull(String location) {
        try {
            return RoutePath.parse(location)
        }
        catch (IllegalArgumentException e) {
            return null
        }
    }

    /**
     * Only picks where a build is pushed and which cache it uses: it is not a security check, it runs after
     * {@link #checkBuildRepository} refused any target on Wave's own registries other than its default repositories
     */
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
