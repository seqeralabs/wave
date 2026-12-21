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

import spock.lang.Specification
import spock.lang.Unroll

import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.configuration.BuildConfig
import jakarta.inject.Inject

import static io.seqera.wave.service.validation.ValidationServiceImpl.RepoType.*

/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@MicronautTest
class ValidationServiceTest extends Specification {

    @MockBean(BuildConfig)
    BuildConfig buildConfig() {
        Mock(BuildConfig) {
            defaultPublicRepository >> 'public.repo.io'
        }
    }

    @Inject
    ValidationService validationService

    @Unroll
    def 'should check valid endpoint' () {
        expect:
        validationService.checkEndpoint(ENDPOINT)==EXPECTED

        where:
        ENDPOINT                | EXPECTED
        'foo'                   | "Missing endpoint protocol — offending value: foo"
        'ftp://foo.com'         | "Invalid endpoint protocol — offending value: ftp://foo.com"
        'http://a b c'          | "Invalid endpoint 'http://a b c' — cause: Illegal character in authority at index 8: http://a b c"
        and:
        'http://foo.com'        | null
        'http://localhost'      | null
        'http://localhost:8000' | null
        'https://foo.com/api'   | null
        'https://a.b.c/api'     | null
        'https://a.b.c:80/api'  | null
    }


    @Unroll
    def 'should check valid container na,e' () {
        expect:
        validationService.checkContainerName(CONTAINER)==EXPECTED

        where:
        CONTAINER                   | EXPECTED
        null                        | null
        'foo'                       | null
        'foo:latest'                | null
        'library/foo:latest'        | null
        'quay.io/foo:latest'        | null
        'quay.io:80/foo:latest'     | null
        'localhost:8000/foo:latest' | null
        and:
        'docker:quay.io/foo:latest'  | "Invalid container image name — offending value: 'docker:quay.io/foo:latest'"
        'http://quay.io/foo:latest'  | "Invalid container repository name — offending value: 'http://quay.io/foo:latest'"
        'http://quay.io/foo:latest'  | "Invalid container repository name — offending value: 'http://quay.io/foo:latest'"
        'ubuntu: latest'             | "Invalid container image name — offending value: 'ubuntu: latest'"
        'ubuntu:latest '             | "Invalid container image name — offending value: 'ubuntu:latest '"
        '   '                        | "Invalid container image name — offending value: '   '"
    }

    @Unroll
    def 'should check build repo' () {
        expect:
        validationService.checkBuildRepository(CONTAINER, TYPE)==EXPECTED

        where:
        CONTAINER                   | TYPE  | EXPECTED
        null                        | Build | null
        'foo.com/ubuntu'            | Build | null
        'foo.com'                   | Build | "Container build repository is invalid or incomplete - offending value: 'foo.com'"
        'http://foo.com'            | Build | "Container build repository should not include any protocol prefix - offending value: 'http://foo.com'"
        'foo.com/ubuntu:latest'     | Build | "Container build repository should not include any tag suffix - offending value: 'foo.com/ubuntu:latest'"

        and:
        null                        | Cache | null
        'foo.com/ubuntu'            | Cache | null
        'foo.com'                   | Cache | "Container build cache repository is invalid or incomplete - offending value: 'foo.com'"
        'http://foo.com'            | Cache | "Container build cache repository should not include any protocol prefix - offending value: 'http://foo.com'"
        'foo.com/ubuntu:latest'     | Cache | "Container build cache repository should not include any tag suffix - offending value: 'foo.com/ubuntu:latest'"

        and:
        null                        | Mirror | "Missing target build repository required by 'mirror' mode"
        'foo.com'                   | Mirror | null
        'foo.com/ubuntu'            | Mirror | null
        'http://foo.com'            | Mirror | "Container build repository should not include any protocol prefix - offending value: 'http://foo.com'"
        'foo.com/ubuntu:latest'     | Mirror | "Container build repository should not include any tag suffix - offending value: 'foo.com/ubuntu:latest'"
        'public.repo.io'            | Mirror | "Mirror registry not allowed - offending value 'public.repo.io'"

    }


    @Unroll
    def 'should check image on Wave own registries and denied registries: #IMAGE' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')
        service.@denyRegistries = ['169.254.169.254', ' private.cr.stage-seqera.io ']

        expect:
        service.checkOwnRegistryImage(IMAGE) == (ALLOWED ? null : "Container image not allowed - offending value: '$IMAGE'")

        where:
        IMAGE                                                           | ALLOWED
        null                                                            | true
        'ubuntu:latest'                                                 | true
        'quay.io/biocontainers/samtools:1.0'                            | true
        'community.wave.seqera.io/library/samtools:1.0'                 | true
        // images Wave built: their name is no key to them
        'private.cr.seqera.io/wave/build:abc123'                        | false
        'private.cr.seqera.io/wave/build@sha256:6d1ef012b5674ad8a127ecfa9b5e6f5178d171b90ee462846974177fd9bdd39f' | false
        'private.cr.seqera.io/wave/build/samtools:abc123'               | false
        'PRIVATE.CR.SEQERA.IO./wave/build:abc123'                       | false
        // anything else on Wave's registry
        'private.cr.seqera.io/wave/cache:abc123'                        | false
        'private.cr.seqera.io/wave/build-other:abc123'                  | false
        'private.cr.seqera.io/seqera/platform:latest'                   | false
        'private.cr.seqera.io/foo'                                      | false
        // a bare registry name: no repository
        'private.cr.seqera.io'                                          | false
        // other spellings of the host, and a '..' segment out of the build repository
        'private.cr.seqera.io./seqera/platform:latest'                  | false
        'PRIVATE.CR.SEQERA.IO:443/seqera/platform:latest'               | false
        'private.cr.seqera.io/wave/build/../../seqera/platform:latest'  | false
        // the public registry: only the public repository
        'community.wave.seqera.io/library:1.0'                          | true
        'Community.Wave.Seqera.IO./library/samtools:1.0'                | true
        'community.wave.seqera.io/other/repo:1.0'                       | false
        'community.wave.seqera.io/library/../other/repo:1.0'            | false
        // a denied registry, in any spelling or port
        '169.254.169.254/latest:1'                                      | false
        'private.cr.stage-seqera.io/wave/build/stage:abc123'            | false
        'Private.CR.Stage-Seqera.IO.:443/foo:1'                         | false
        'private.cr.stage-seqera.io.example.com/foo:1'                  | true
    }

    @Unroll
    def 'should refuse push and cache targets on own and denied registries: #REPO' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')
        service.@denyRegistries = ['169.254.169.254', ' private.cr.stage-seqera.io ']

        expect:
        service.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Mirror) == "Mirror registry not allowed - offending value '$REPO'"
        service.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Build) == "Container build repository not allowed - offending value: '$REPO'"
        service.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Cache) == "Container build cache repository not allowed - offending value: '$REPO'"

        where:
        REPO << [
                'private.cr.seqera.io/sectest',
                'private.cr.seqera.io/wave/build/x',
                'private.cr.seqera.io/wave/cache/x',
                'community.wave.seqera.io/library/x',
                'community.wave.seqera.io/other',
                'Private.CR.Seqera.IO/x',
                'private.cr.seqera.io./x',
                'private.cr.seqera.io:443/x',
                'private.cr.stage-seqera.io/x',
                '169.254.169.254/x' ]
    }

    @Unroll
    def 'should refuse a bare own registry as mirror target: #REPO' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')

        expect:
        service.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Mirror) == "Mirror registry not allowed - offending value '$REPO'"

        where:
        REPO << ['private.cr.seqera.io', 'community.wave.seqera.io']
    }

    @Unroll
    def 'should accept push and cache targets on other registries: #REPO' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')
        service.@denyRegistries = ['169.254.169.254']
        def disabled = new ValidationServiceImpl()

        expect:
        [service, disabled].every { s ->
            s.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Mirror) == null
            s.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Build) == null
            s.checkBuildRepository(REPO, ValidationServiceImpl.RepoType.Cache) == null
        }

        where:
        REPO << ['foo.com/ubuntu', 'docker.io/user/repo', 'quay.io/user/repo', 'localhost:5000/user/repo', 'private.cr.seqera.io:5000/user/repo']
    }

    @Unroll
    def 'should accept a default repository only as a target of the same type: #REPO #TYPE' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')

        expect:
        service.checkBuildRepository(REPO, TYPE) == EXPECTED

        where:
        REPO                                | TYPE                                  | EXPECTED
        'private.cr.seqera.io/wave/build'   | ValidationServiceImpl.RepoType.Build  | null
        'community.wave.seqera.io/library'  | ValidationServiceImpl.RepoType.Build  | null
        'private.cr.seqera.io/wave/cache'   | ValidationServiceImpl.RepoType.Cache  | null
        and:
        'private.cr.seqera.io/wave/cache'   | ValidationServiceImpl.RepoType.Build  | "Container build repository not allowed - offending value: 'private.cr.seqera.io/wave/cache'"
        'private.cr.seqera.io/wave/build'   | ValidationServiceImpl.RepoType.Cache  | "Container build cache repository not allowed - offending value: 'private.cr.seqera.io/wave/build'"
        'community.wave.seqera.io/library'  | ValidationServiceImpl.RepoType.Cache  | "Container build cache repository not allowed - offending value: 'community.wave.seqera.io/library'"
        and:
        'private.cr.seqera.io/wave/build'   | ValidationServiceImpl.RepoType.Mirror | "Mirror registry not allowed - offending value 'private.cr.seqera.io/wave/build'"
        'private.cr.seqera.io/wave/cache'   | ValidationServiceImpl.RepoType.Mirror | "Mirror registry not allowed - offending value 'private.cr.seqera.io/wave/cache'"
        'community.wave.seqera.io/library'  | ValidationServiceImpl.RepoType.Mirror | "Mirror registry not allowed - offending value 'community.wave.seqera.io/library'"
    }

    def 'should accept a bare other registry as mirror target' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build')

        expect:
        service.checkBuildRepository('quay.io', ValidationServiceImpl.RepoType.Mirror) == null
    }

    def 'should check a denied registry when builds are disabled' () {
        given:
        def service = new ValidationServiceImpl()
        service.@denyRegistries = ['169.254.169.254']

        expect:
        service.checkOwnRegistryImage('169.254.169.254/latest:1') == "Container image not allowed - offending value: '169.254.169.254/latest:1'"
        service.checkOwnRegistryImage('private.cr.seqera.io/wave/build:abc123') == null
    }

    @Unroll
    def 'should check source image: #IMAGE' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')
        service.@denyRegistries = ['169.254.169.254', ' private.cr.stage-seqera.io ']

        expect:
        service.checkSourceImage(IMAGE) == (ALLOWED==true ? null
                : ALLOWED=='deny' ? "Container image '$IMAGE' is on a registry that is not allowed"
                : ALLOWED=='invalid' ? "Invalid container image name - offending value: '$IMAGE'"
                : "Container image '$IMAGE' is on a registry Wave builds to and cannot be used to build another image - use an image from another registry")

        where:
        IMAGE                                                           | ALLOWED
        null                                                            | true
        ''                                                              | true
        ' '                                                             | 'invalid'
        'ubuntu:24.04'                                                  | true
        'quay.io/biocontainers/samtools:1.0'                            | true
        'community.wave.seqera.io/library/samtools:1.0'                 | true
        'community.wave.seqera.io/library:1.0'                          | true
        // the build and cache repositories, in any spelling of the host
        'private.cr.seqera.io/wave/build:abc123'                        | false
        'private.cr.seqera.io/wave/build/samtools:abc123'               | false
        'private.cr.seqera.io/wave/build@sha256:6d1ef012b5674ad8a127ecfa9b5e6f5178d171b90ee462846974177fd9bdd39f' | false
        'private.cr.seqera.io/wave/cache:abc123'                        | false
        'private.cr.seqera.io/seqera/platform:latest'                   | false
        'PRIVATE.CR.SEQERA.IO/wave/build:abc123'                        | false
        'private.cr.seqera.io./wave/build:abc123'                       | false
        'private.cr.seqera.io:443/wave/build:abc123'                    | false
        // the public registry outside the public repository
        'community.wave.seqera.io/other/repo:1.0'                       | false
        'COMMUNITY.wave.seqera.io/library/samtools:1.0'                 | true
        // the public repository can't be left with a '.' or '..' segment
        'community.wave.seqera.io/library/../other/repo:1.0'           | false
        // denied registries, on any port
        '169.254.169.254/foo:1'                                         | 'deny'
        '169.254.169.254:80/foo:1'                                      | 'deny'
        'private.cr.stage-seqera.io/wave/build/stage:abc'               | 'deny'
        // a name that can't be read fails closed
        'private.cr.seqera.io/wave/build:abc AS x'                      | 'invalid'
        // a lookalike host
        'private.cr.seqera.io.evil.com/wave/build:abc123'               | true
    }

    @Unroll
    def 'should check layer location: #LOCATION' () {
        given:
        def service = new ValidationServiceImpl()
        service.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')

        expect:
        service.checkLayerLocation(LOCATION) == EXPECTED

        where:
        LOCATION                                                                    | EXPECTED
        null                                                                        | null
        'https://foo.com/layer.tar.gz'                                              | null
        'data:aGVsbG8='                                                             | null
        'docker://quay.io/v2/foo/bar/blobs/sha256:' + 'a'*64                        | null
        'docker://community.wave.seqera.io/v2/library/foo/blobs/sha256:' + 'a'*64   | null
        'docker://private.cr.seqera.io/v2/wave/build/blobs/sha256:' + 'a'*64        | "Container layer location 'docker://private.cr.seqera.io/v2/wave/build/blobs/sha256:${'a'*64}' is on a registry Wave builds to and cannot be used to build another image - use an image from another registry"
        'docker://foo'                                                              | "Invalid container layer location - offending value: 'docker://foo'"
    }
}
