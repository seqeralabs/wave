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
package io.seqera.wave.configuration

import java.time.Duration
import javax.annotation.Nullable
import javax.annotation.PostConstruct

import groovy.transform.CompileStatic
import groovy.transform.Memoized
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.core.ContainerPath
import io.seqera.wave.util.BucketTokenizer
import jakarta.inject.Singleton
/**
 * Model Wave build config settings
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Requires(bean = BuildEnabled)
@CompileStatic
@Singleton
@Slf4j
class BuildConfig {

    @Value('${wave.build.buildkit-image}')
    String buildkitImage

    @Value('${wave.build.singularity-image}')
    String singularityImage

    @Value('${wave.build.singularity-image-init:`public.cr.seqera.io/wave/busybox:latest`}')
    String singularityImageInit

    /**
     * The image providing the {@code condasplit} tool used by the {@code conda/micromamba:v2-fast}
     * and {@code conda/pixi:v1-fast} build templates to split the Conda environment into multiple image layers
     */
    @Value('${wave.build.condasplit-image:`public.cr.seqera.io/wave/condasplit:v5`}')
    String condasplitImage

    @Value('${wave.build.repo}')
     String defaultBuildRepository

    @Nullable
    @Value('${wave.build.cache}')
    String defaultCacheRepository

    /**
     * AWS region for the S3 cache bucket specified in {@link #defaultCacheRepository}.
     * Only used when {@link #defaultCacheRepository} is an S3 bucket path.
     */
    @Nullable
    @Value('${wave.build.cache-bucket-region}')
    String cacheBucketRegion

    /**
     * Number of layers to upload to S3 in parallel during cache export.
     * Each individual layer is uploaded with 5 threads using the AWS SDK Upload Manager.
     * Only used when {@link #defaultCacheRepository} is an S3 bucket path.
     */
    @Nullable
    @Value('${wave.build.cache-bucket-upload-parallelism}')
    Integer cacheBucketUploadParallelism

    @Nullable
    @Value('${wave.build.public-repo}')
    String defaultPublicRepository

    /**
     * @return {@code true} when the repository is the community one, whose image names are
     *      deterministic and meant to be shared
     */
    boolean isCommunityRepo(String repo) {
        return repo && defaultPublicRepository && repo.startsWith(defaultPublicRepository)
    }

    /**
     * @return {@code true} when the container is hosted in a registry Wave owns, i.e. the build or the
     *      cache repository. Only Wave holds the credentials for them
     */
    boolean isWaveRegistry(ContainerPath container) {
        return container!=null && (container.sameRegistry(defaultBuildRepository) || container.sameRegistry(defaultCacheRepository))
    }

    /**
     * @return {@code true} when the container is the build or the cache repository, or below it. Unlike
     *      {@link #isWaveRegistry} this does not match the other repositories of the same registry, which
     *      a deployment may share with images that have nothing to do with Wave
     */
    boolean isWaveRepository(ContainerPath container) {
        return container!=null && (sameRepository(container, defaultBuildRepository) || sameRepository(container, defaultCacheRepository))
    }

    static private boolean sameRepository(ContainerPath container, String repository) {
        if( !repository || !container.sameRegistry(repository) )
            return false
        // the repository path is compared as given: a registry name is case insensitive, an image name is not
        final p = repository.indexOf('/')
        final path = p!=-1 ? repository.substring(p+1) : null
        return !path || container.image==path || container.image?.startsWith(path + '/')
    }

    /**
     * File system path there the dockerfile is save
     */
    @Value('${wave.build.workspace}')
    String buildWorkspace

    @Value('${wave.build.status.delay}')
    Duration statusDelay

    @Value('${wave.build.timeout:5m}')
    Duration defaultTimeout

    @Value('${wave.build.trusted-timeout:10m}')
    Duration trustedTimeout

    @Value('${wave.build.status.duration}')
    Duration statusDuration

    @Nullable
    @Value('${wave.build.failure.duration}')
    Duration failureDuration

    Duration getFailureDuration() {
        return failureDuration ?: statusDelay.multipliedBy(10)
    }

    @Value('${wave.build.reserved-words:[]}')
    Set<String> reservedWords

    @Value('${wave.build.oci-mediatypes:true}')
    Boolean ociMediatypes

    //check here for other options https://github.com/moby/buildkit?tab=readme-ov-file#registry-push-image-and-cache-separately
    @Value('${wave.build.compression}')
    @Nullable
    String compression

    @Value('${wave.build.force-compression}')
    @Nullable
    Boolean forceCompression

    @Value('${wave.build.retry-attempts:1}')
    int retryAttempts

    @Value('${wave.build.max-conda-file-size:50000}')
    int maxCondaFileSize

    @Value('${wave.build.max-container-file-size:10000}')
    int maxContainerFileSize

    // ~10 MiB payload limit including base64 encoding overhead (4/3 ratio)
    @Value('${wave.build.max-data-layer-size:14000000}')
    int maxDataLayerSize

    /**
     * The path where build logs locks files are stored. Can be either
     * a S3 path e.g. {@code s3://some-bucket/data/path} or a local file system
     * path e.g. {@code /some/data/path}
     */
    @Value('${wave.build.logs.path}')
    String logsPath

    /**
     * The path where Conda locks files are stored. Can be either
     * a S3 path e.g. {@code s3://some-bucket/data/path} or a local file system
     * path e.g. {@code /some/data/path}
     */
    @Value('${wave.build.locks.path}')
    String locksPath

    /**
     * Max length allowed for build logs download
     */
    @Value('${wave.build.logs.max-length:100000}')
    long maxLength

    @Value('${wave.build.skip-cache:false}')
    boolean skipCache

    @PostConstruct
    private void init() {
        log.info("Builder config: " +
                "buildkit-image=${buildkitImage}; " +
                "singularity-image=${singularityImage}; " +
                "condasplit-image=${condasplitImage}; " +
                "default-build-repository=${defaultBuildRepository}; " +
                "default-cache-repository=${defaultCacheRepository}; " +
                "cache-bucket-region=${cacheBucketRegion}; " +
                "cache-bucket-upload-parallelism=${cacheBucketUploadParallelism}; " +
                "default-public-repository=${defaultPublicRepository}; " +
                "build-workspace=${buildWorkspace}; " +
                "build-timeout=${defaultTimeout}; " +
                "build-trusted-timeout=${trustedTimeout}; " +
                "build-logs-path=${logsPath}; " +
                "build-locks-path=${locksPath}; " +
                "status-delay=${statusDelay}; " +
                "status-duration=${statusDuration}; " +
                "failure-duration=${getFailureDuration()}; " +
                "oci-mediatypes=${ociMediatypes}; " +
                "compression=${compression}; " +
                "force-compression=${forceCompression}; " +
                "retry-attempts=${retryAttempts}")
        // minimal validation
        if( trustedTimeout < defaultTimeout ) {
            log.warn "Trusted build timeout should be longer than default timeout - check configuration setting 'wave.build.trusted-timeout'"
        }
        // validate at least one cache location is configured
        if( !defaultCacheRepository ) {
            log.warn "No cache location configured - 'wave.build.cache' should be set to a container registry or S3 bucket path"
        }
    }

    Duration buildMaxDuration(SubmitContainerTokenRequest request) {
        // build max duration - when the user identity is provided and freeze is enabled
        // use `trustedTimeout` which is expected to be longer than `defaultTimeout`
        return request.towerAccessToken && request.freeze && trustedTimeout>defaultTimeout
                ? trustedTimeout
                : defaultTimeout
    }

    /**
     * The file name prefix applied when storing a build logs file into an object storage.
     * For example having {@link #logsPath} as {@code s3://bucket-name/foo/bar} the
     * value returned by this method is {@code foo/bar}.
     *
     * When using a local path the prefix is {@code null}.
     *
     * @return the log file name prefix
     */
    @Memoized
    String getLogsPrefix() {
        if( !logsPath )
            return null
        final store = BucketTokenizer.from(logsPath)
        return store.scheme ? store.getKey() : null
    }

    /**
     * The file name prefix applied when storing a Conda lock file into an object storage.
     * For example having {@link #logsPath} as {@code s3://bucket-name/foo/bar} the
     * value returned by this method is {@code foo/bar}.
     *
     * When using a local path the prefix is {@code null}.
     *
     * @return the log file name prefix
     */
    @Memoized
    String getLocksPrefix() {
        if( !locksPath )
            return null
        final store = BucketTokenizer.from(locksPath)
        return store.scheme ? store.getKey() : null
    }

    /**
     * Get the AWS region for S3 cache bucket.
     *
     * @return The AWS region to use for S3 cache operations, or {@code null} if not configured.
     *         When {@code null}, BuildKit will use the AWS SDK default region resolution chain
     *         (environment variables, EC2 instance metadata, etc.)
     */
    String getCacheBucketRegion() {
        return cacheBucketRegion
    }

    /**
     * Check if the given path is an S3 bucket path (object storage).
     * This is used to distinguish between container registry paths and object storage paths.
     *
     * @param path The path to check
     * @return {@code true} if the path starts with {@code s3://}, {@code false} otherwise
     */
    static boolean isBucketPath(String path) {
        return path?.startsWith('s3://')
    }
}
