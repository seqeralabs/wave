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

package io.seqera.wave.service.inspect

import spock.lang.Specification

import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.auth.RegistryCredentials
import io.seqera.wave.auth.RegistryCredentialsProvider
import io.seqera.wave.auth.RegistryInfo
import io.seqera.wave.auth.RegistryLookupService
import io.seqera.wave.config.CondaOpts
import io.seqera.wave.config.PixiOpts
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.util.TemplateUtils
import jakarta.inject.Inject

/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@MicronautTest
class ContainerInspectServiceImplTest extends Specification {

    @Inject RegistryCredentialsProvider credentialsProvider
    @Inject ContainerInspectServiceImpl service

    @Inject RegistryLookupService lookupService

    def 'should create creds json file' () {
        given:
        def creds = Mock(RegistryCredentials) { getUsername() >> 'usr'; getPassword() >> 'pwd' }
        def provider = Mock(RegistryCredentialsProvider) { getCredentials(_, _) >> creds }
        def service = new ContainerInspectServiceImpl(lookupService: lookupService, credentialsProvider: provider)
        def EXPECTED = 'usr:pwd'.bytes.encodeBase64()
        when:
        def result = service.credsJson(['docker.io'] as Set, PlatformId.NULL)
        then:
        result == """{"auths":{"https://index.docker.io/v1/":{"auth":"$EXPECTED"}}}"""
    }

    def 'should create creds json file with more registries' () {
        given:
        def creds1 = Mock(RegistryCredentials) { getUsername() >> 'usr1'; getPassword() >> 'pwd1' }
        def creds2 = Mock(RegistryCredentials) { getUsername() >> 'usr2'; getPassword() >> 'pwd2' }
        def provider = Mock(RegistryCredentialsProvider) {
            getCredentials({ it.registry == 'docker.io' }, _) >> creds1
            getCredentials({ it.registry == 'quay.io' }, _) >> creds2
        }
        def service = new ContainerInspectServiceImpl(lookupService: lookupService, credentialsProvider: provider)
        def EXPECTED1 = 'usr1:pwd1'.bytes.encodeBase64()
        def EXPECTED2 = 'usr2:pwd2'.bytes.encodeBase64()
        when:
        def result = service.credsJson(['docker.io/busybox','quay.io/alpine'] as Set, PlatformId.NULL)
        then:
        result == """{"auths":{"https://index.docker.io/v1/":{"auth":"$EXPECTED1"},"https://quay.io":{"auth":"$EXPECTED2"}}}"""
    }

    def 'should remove duplicates' () {
        given:
        def creds = Mock(RegistryCredentials) { getUsername() >> 'usr'; getPassword() >> 'pwd' }
        def provider = Mock(RegistryCredentialsProvider) { getCredentials(_, _) >> creds }
        def service = new ContainerInspectServiceImpl(lookupService: lookupService, credentialsProvider: provider)
        def EXPECTED1 = 'usr:pwd'.bytes.encodeBase64()
        when:
        def result = service.credsJson(['docker.io/busybox','docker.io/ubuntu:latest'] as Set, PlatformId.NULL)
        then:
        result == """{"auths":{"https://index.docker.io/v1/":{"auth":"$EXPECTED1"}}}"""

        when:
        result = service.credsJson(['busybox','docker.io/ubuntu:latest'] as Set, PlatformId.NULL)
        then:
        result == """{"auths":{"https://index.docker.io/v1/":{"auth":"$EXPECTED1"}}}"""
    }

    def 'should not lend the docker.io and quay.io credentials to an anonymous caller' () {
        expect:
        service.credsJson(['docker.io/busybox','quay.io/alpine'] as Set, PlatformId.NULL) == null
    }

    def 'should add the host of a later repository with matching credentials' () {
        given:
        def lookup = Mock(RegistryLookupService) { lookup('quay.io') >> new RegistryInfo('quay.io', new URI('https://quay.io/v2/'), null) }
        def provider = Mock(RegistryCredentialsProvider)
        def service = new ContainerInspectServiceImpl(lookupService: lookup, credentialsProvider: provider)
        and:
        def dockerfile = '''\
            FROM quay.io/biocontainers/samtools:1.17--h00cdaf9_0 AS tools
            FROM quay.io/acme/base:1.0
            COPY --from=tools /usr/local/bin/samtools /usr/local/bin/
            '''.stripIndent()

        when:
        def result = service.credentialsConfigJson(dockerfile, null, null, PlatformId.NULL)

        then:
        1 * provider.getCredentials({ it.repository == 'quay.io/biocontainers/samtools' }, PlatformId.NULL) >> null
        1 * provider.getCredentials({ it.repository == 'quay.io/acme/base' }, PlatformId.NULL) >> Mock(RegistryCredentials) { getUsername() >> 'acme'; getPassword() >> 'secret' }
        and:
        result == """{"auths":{"https://quay.io":{"auth":"${'acme:secret'.bytes.encodeBase64()}"}}}"""
    }

    def 'should find repos' () {

        expect:
        ContainerInspectServiceImpl.findRepositories() == []

        and:
        ContainerInspectServiceImpl.findRepositories('FROM ubuntu:latest')  == ['ubuntu:latest']

        and:
        ContainerInspectServiceImpl.findRepositories('FROM --platform=amd64 quay.io/ubuntu:latest')  == ['quay.io/ubuntu:latest']

        and:
        ContainerInspectServiceImpl.findRepositories('''
                FROM public.cr.seqera.io/wave/buildkit:v0.33.1-rootless AS bkt
                RUN this and that
                FROM amazoncorretto:17.0.4
                COPY --from=bkt /usr/bin/buildctl /usr/bin/buildctl
                ''') == ['public.cr.seqera.io/wave/buildkit:v0.33.1-rootless', 'amazoncorretto:17.0.4']

    }

    def 'should find repos mounted in run statements' () {
        expect:
        ContainerInspectServiceImpl.findMountRepositories(LINE) == EXPECTED

        where:
        LINE                                                                                            | EXPECTED
        null                                                                                            | []
        'RUN echo hello'                                                                                | []
        'COPY --from=quay.io/foo:1 /a /b'                                                               | []
        'RUN --mount=type=bind,from=build,source=/,target=/opt echo hello'                              | []
        'RUN --mount=type=bind,from=quay.io/foo:1,source=/,target=/opt echo hello'                      | ['quay.io/foo:1']
        'RUN --mount=type=bind,from=foo@sha256:12345,target=/opt echo --mount=type=bind,from=bar:1'     | ['foo@sha256:12345']
        'RUN --network=none --mount=type=cache,target=/c --mount=type=bind,from=bar:1,target=/o \\'     | ['bar:1']
    }

    def 'should find repos in micromamba v2-fast container file' () {
        given:
        def LAYERS = 'public.cr.seqera.io/wave/condasplit:v1'
        def CONDA_OPTS = new CondaOpts([mambaImage: 'mambaorg/micromamba:2.1.1', baseImage: 'ubuntu:24.04'])

        expect:
        // the ADD line of a lock file adds no repository
        ContainerInspectServiceImpl.findRepositories(TemplateUtils.condaToDockerFileUsingV2Fast(LOCK_FILE, ['bioconda'], CONDA_OPTS, LAYERS))
                == ['mambaorg/micromamba:2.1.1', LAYERS, 'ubuntu:24.04']

        where:
        LOCK_FILE << [null, 'https://foo.com/lock.yml']
    }

    def 'should find repos in pixi v1-fast container file' () {
        given:
        def LAYERS = 'public.cr.seqera.io/wave/condasplit:v1'
        def PIXI_OPTS = new PixiOpts([pixiImage: 'ghcr.io/prefix-dev/pixi:0.47.0', baseImage: 'ubuntu:24.04'])

        expect:
        ContainerInspectServiceImpl.findRepositories(TemplateUtils.condaFileToDockerFileUsingPixiV1Fast(PIXI_OPTS, LAYERS))
                == ['ghcr.io/prefix-dev/pixi:0.47.0', LAYERS, 'ubuntu:24.04']
    }

    def 'should fetch container entry point' () {
        given:
        def DOCKERFILE = 'FROM busybox'
        when:
        service.containerEntrypoint(DOCKERFILE, ContainerPlatform.DEFAULT, PlatformId.NULL)
        then:
        noExceptionThrown()
    }

    def 'should fetch container manifest for legacy image' () {
        given:
        def DOCKERFILE = 'FROM quay.io/biocontainers/fastqc:0.11.9--0'
        when:
        service.containerEntrypoint(DOCKERFILE, ContainerPlatform.DEFAULT, PlatformId.NULL)
        then:
        noExceptionThrown()
    }

    def 'should inspect containerfile entrypoint and repository' () {
        when:
        def DOCKERFILE = '''
            FROM ubuntu:latest
            RUN this 
            RUN THAT
            ENTRYPOINT this --that
            '''
        and:
        def result = ContainerInspectServiceImpl.inspectItems(DOCKERFILE)
        then:
        // capture both the repository name and the explicit entrypoint
        // the entrypoint is returned first because it has higher priority
        result == [
                new ContainerInspectServiceImpl.InspectEntrypoint(["this","--that"]),
                new ContainerInspectServiceImpl.InspectRepository("ubuntu:latest")
        ]

        when:
        DOCKERFILE = '''
            FROM ubuntu:latest
            RUN this 
            RUN THAT
            ENTRYPOINT this --that
            
            FROM debian:latest
            RUN one --more
            '''
        and:
        result = ContainerInspectServiceImpl.inspectItems(DOCKERFILE)
        then:
        // return only the repository name
        // because as multi-stage build, the entries in the previous statement should not
        // affect the final entrypoint
        result == [
                new ContainerInspectServiceImpl.InspectRepository("debian:latest")
        ]
    }
}
