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

import spock.lang.Shared
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Unroll

import java.nio.file.Path

import io.micronaut.context.ApplicationContext
import io.seqera.wave.filter.RateLimiterFilter
import io.seqera.wave.service.blob.BlobSigningService
import io.seqera.wave.service.blob.signing.AwsS3BlobSigningService
import io.seqera.wave.service.blob.signing.CloudflareBlobSigningService
import io.seqera.wave.service.blob.signing.NoBlobSigningService
import io.seqera.wave.service.k8s.K8sClient
import io.seqera.wave.service.k8s.K8sClusterClient
import io.seqera.wave.service.k8s.K8sConfigClient

/**
 * Checks the settings that enable a bean are recognised with every spelling a user can supply them:
 * the kebab-case name used by the documentation and by the environment variables
 * (e.g. {@code WAVE_BLOB_CACHE_ENABLED} resolves to {@code wave.blob-cache.enabled}), and the camel-case
 * name used by the YAML files (e.g. {@code blobCache:}).
 *
 * The beans are only looked up as definitions, never instantiated, so no storage or cluster is needed.
 */
class ConfigPropertyNamesTest extends Specification {

    // the settings a bean needs when it is enabled, so that the context can start
    static final Map BLOB_CACHE = [
            'wave.blob-cache.storage.bucket': 's3://foo',
            'wave.blob-cache.storage.region': 'eu-west-1',
            'wave.blob-cache.storage.access-key': 'accessKey',
            'wave.blob-cache.storage.secret-key': 'secretKey']

    static final Map K8S = [
            'wave.build.k8s.namespace': 'wave-build',
            'wave.build.k8s.service-account': 'wave-build-sa',
            'wave.build.k8s.storage.claim-name': 'wave-build',
            'wave.build.k8s.storage.mount-path': '/efs/wave/build',
            'wave.build.workspace': '/efs/wave/build']

    static final String KUBE_CONFIG = """\
        apiVersion: v1
        kind: Config
        clusters:
        - name: c
          cluster:
            server: https://localhost:6443
        users:
        - name: u
          user:
            token: abc
        contexts:
        - name: x
          context:
            cluster: c
            user: u
        current-context: x
        """.stripIndent()

    @Shared
    @TempDir
    Path tmp

    private static ApplicationContext start(Map props, List<String> envs=[]) {
        // the machine environment is ignored, so the result only depends on the properties given;
        // the default 'test' environment gives the beans started with the context what they need
        def builder = ApplicationContext.builder()
                .environmentPropertySource(false)
                .properties(props)
        if( envs )
            builder.environments(envs as String[])
        return builder.start()
    }

    private static Set<Class> beanTypes(Map props, Class type, List<String> envs=[]) {
        def ctx = start(props, envs)
        try {
            return ctx.getBeanDefinitions(type).collect { it.beanType } as Set
        }
        finally {
            ctx.close()
        }
    }

    @Unroll
    def 'should enable the blob cache with #PROPS' () {
        when:
        def ctx = start(PROPS + (ENABLED ? BLOB_CACHE : [:]))
        then:
        ctx.containsBean(BlobCacheEnabled) == ENABLED

        cleanup:
        ctx.close()

        where:
        PROPS                                   | ENABLED
        ['wave.blobCache.enabled': 'true']      | true
        ['wave.blob-cache.enabled': 'true']     | true
        ['wave.blobCache.enabled': 'false']     | false
        ['wave.blob-cache.enabled': 'false']    | false
        [:]                                     | false
    }

    @Unroll
    def 'should pick the blob signing service for #PROPS' () {
        expect:
        beanTypes(PROPS, BlobSigningService) == EXPECTED as Set

        where:
        PROPS                                                                           | EXPECTED
        [:]                                                                             | [NoBlobSigningService]
        ['wave.blobCache.signing-strategy': 'aws-presigned-url']                        | [AwsS3BlobSigningService]
        ['wave.blob-cache.signing-strategy': 'aws-presigned-url']                       | [AwsS3BlobSigningService]
        ['wave.blobCache.signing-strategy': 'cloudflare-waf-token']                     | [CloudflareBlobSigningService]
        ['wave.blob-cache.signing-strategy': 'cloudflare-waf-token']                    | [CloudflareBlobSigningService]
    }

    /**
     * Only one K8s client can be active: the one reading the kube config file when its path is
     * given, whatever the spelling of the setting; the in-cluster one otherwise.
     */
    @Unroll
    def 'should use only the k8s config client with #KEY' () {
        given:
        def file = tmp.resolve('kube-config')
        file.text = KUBE_CONFIG

        expect:
        beanTypes(K8S + [(KEY): file.toString()], K8sClient, ['k8s']) == [K8sConfigClient] as Set

        where:
        KEY << ['wave.build.k8s.config-path', 'wave.build.k8s.configPath']
    }

    @Unroll
    def 'should enable the http request rate limiter with #PREFIX' () {
        given:
        def props = [
                'micronaut.caches.rate-limiter.expire-after-access': '10m',
                (PREFIX + '.timeout-duration'): '500ms',
                (PREFIX + '.limit-refresh-period'): '1s',
                (PREFIX + '.limit-for-period'): '100',
                (PREFIX + '.status-code'): '429' ]

        expect:
        beanTypes(props, RateLimiterFilter) == [RateLimiterFilter] as Set

        where:
        PREFIX << ['rate-limit.httpRequest', 'rate-limit.http-request']
    }

    def 'should not enable the http request rate limiter by default' () {
        expect:
        beanTypes([:], RateLimiterFilter).isEmpty()
    }

}
