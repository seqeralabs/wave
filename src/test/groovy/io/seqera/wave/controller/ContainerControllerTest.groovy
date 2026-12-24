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

package io.seqera.wave.controller

import spock.lang.Specification
import spock.lang.Unroll

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.function.Supplier

import groovy.json.JsonOutput
import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.server.util.HttpClientAddressResolver
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.api.BuildContext
import io.seqera.wave.api.BuildTemplate
import io.seqera.wave.api.ContainerConfig
import io.seqera.wave.api.ContainerLayer
import io.seqera.wave.api.ContainerStatusResponse
import io.seqera.wave.api.ImageNameStrategy
import io.seqera.wave.api.PackagesSpec
import io.seqera.wave.api.ScanMode
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.api.SubmitContainerTokenResponse
import io.seqera.wave.config.CondaOpts
import io.seqera.wave.config.CranOpts
import io.seqera.wave.config.PixiOpts
import io.seqera.wave.api.Visibility
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.exception.HttpResponseException
import io.seqera.wave.service.retention.RetentionPolicyStore
import io.seqera.wave.configuration.RetentionConfig
import java.util.concurrent.Executors
import java.time.Duration
import io.seqera.wave.service.access.RecordAccessService
import io.seqera.wave.tower.client.ListWorkspacesResponse
import io.seqera.wave.configuration.SociConfig
import io.seqera.wave.service.soci.SociPushService
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.core.RegistryProxyService
import io.seqera.wave.exception.BadRequestException
import io.seqera.wave.core.spec.ContainerSpec
import io.seqera.wave.core.spec.ConfigSpec
import io.seqera.wave.exchange.DescribeWaveContainerResponse
import io.seqera.wave.service.builder.BuildFormat
import io.seqera.wave.service.builder.BuildRequest
import io.seqera.wave.service.builder.BuildTrack
import io.seqera.wave.service.builder.ContainerBuildService
import io.seqera.wave.service.builder.FreezeService
import io.seqera.wave.service.builder.FreezeServiceImpl
import io.seqera.wave.service.builder.MultiPlatformBuildService
import io.seqera.wave.service.inclusion.ContainerInclusionService
import io.seqera.wave.service.inspect.ContainerInspectServiceImpl
import io.seqera.wave.service.job.JobService
import io.seqera.wave.service.job.JobServiceImpl
import io.seqera.wave.service.mirror.ContainerMirrorService
import io.seqera.service.pairing.PairingService
import io.seqera.service.pairing.socket.PairingChannel
import io.seqera.wave.service.persistence.PersistenceService
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.service.request.ContainerRequestService
import io.seqera.wave.service.request.TokenData
import io.seqera.wave.service.scan.ContainerScanService
import io.seqera.wave.service.validation.ValidationService
import io.seqera.wave.service.validation.ValidationServiceImpl
import io.seqera.wave.service.scan.ContainerScanService
import io.seqera.wave.service.scan.ScanId
import io.seqera.wave.api.ScanMode
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.User
import io.seqera.wave.tower.auth.JwtAuthStore
import jakarta.inject.Inject
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@MicronautTest
@Property(name='wave.build.repo', value='wave/build')
@Property(name='wave.build.cache', value='wave/build/cache')
class ContainerControllerTest extends Specification {

    @Inject
    @Client("/")
    HttpClient client

    @Inject
    PersistenceService persistenceService

    @Inject
    BuildConfig buildConfig

    @Inject
    JwtAuthStore jwtAuthStore

    @Inject
    ApplicationContext applicationContext

    @Inject
    RegistryProxyService proxyRegistry

    @Inject
    ValidationService validationService

    @MockBean(JobServiceImpl)
    JobService mockJobService() {
        Mock(JobService)
    }

    @MockBean(RegistryProxyService)
    RegistryProxyService mockProxy() {
        Mock(RegistryProxyService) {
            getImageDigestOrUnavailable(_,_) >> 'sha256:mock-digest'
            getImageDigestOrUnavailable(_,_,_) >> 'sha256:mock-digest'
        }
    }

    def setup() {
        jwtAuthStore.clear()
    }

    def 'should create request data' () {
        given:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, accessService: Mock(RecordAccessService))

        when:
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', containerPlatform: 'linux/amd64')
        def data = controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        data.containerImage == 'docker.io/library/ubuntu:latest'

        when:
        def cfg = new ContainerConfig(workingDir: '/foo')
        req = new SubmitContainerTokenRequest(towerWorkspaceId: 10, containerImage: 'ubuntu:latest', containerConfig: cfg, containerPlatform: 'arm64')
        data = controller.makeRequestData(req, new PlatformId(new User(id: 100), 10), "127.0.0.1")
        then:
        data.containerImage == 'docker.io/library/ubuntu:latest'
        data.identity.userId == 100
        data.identity.workspaceId == 10
        data.containerConfig == cfg
        data.platform == ContainerPlatform.of('arm64')

        when:
        req = new SubmitContainerTokenRequest()
        controller.makeRequestData(req, new PlatformId(new User(id: 100)),"")
        then:
        thrown(BadRequestException)

        when:
        req = new SubmitContainerTokenRequest(containerImage: 'ubuntu', containerFile: 'from foo')
        controller.makeRequestData(req, new PlatformId(new User(id: 100)),"")
        then:
        thrown(BadRequestException)

    }

    def 'should reject soci with digest-pinned ephemeral image' () {
        given:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, sociConfig: new SociConfig(), accessService: Mock(RecordAccessService))

        when:
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu@sha256:a5d8a12d24a5d8a12d24a5d8a12d24a5d8a12d24a5d8a12d24a5d8a12d24a5d8', soci: true)
        controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        def e = thrown(BadRequestException)
        e.message == "Container requests made using a SHA256 as tag does not support the 'soci' attribute"
    }

    def 'should reject soci with singularity format' () {
        given:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, sociConfig: new SociConfig(), accessService: Mock(RecordAccessService))

        when:
        def req = new SubmitContainerTokenRequest(containerFile: 'FROM ubuntu', format: 'sif', freeze: true, soci: true)
        controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        def e = thrown(BadRequestException)
        e.message == "Singularity format does not support the 'soci' attribute"
    }

    def 'should set soci only when enabled' () {
        when:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, sociConfig: CONFIG, accessService: Mock(RecordAccessService))
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', containerPlatform: 'linux/amd64', soci: SOCI)
        def data = controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        data.soci == EXPECTED

        where:
        CONFIG          | SOCI  | EXPECTED
        null            | false | false
        new SociConfig()| false | false
        new SociConfig()| true  | true
    }

    def 'should explain a private request that names a foreign workspace' () {
        given: 'the registry probe fails, because Platform refused the workspace credentials'
        def proxy = Mock(RegistryProxyService) { getImageDigestOrUnavailable(_,_,_) >> null }
        def access = Mock(RecordAccessService)
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxy, accessService: access, buildConfig: buildConfig)
        def identity = new PlatformId(new User(id: 1), 999, 'tok', 'http://foo.com')

        when:
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', visibility: Visibility.PRIVATE)
        controller.makeRequestData(req, identity, "")
        then:
        1 * access.memberOf(identity) >> RecordAccessService.Decision.FORBIDDEN
        and: 'the membership refusal surfaces, not the registry error'
        def e = thrown(HttpResponseException)
        e.message.contains("not a member of workspace '999'")
    }

    def 'should report an unreachable image when the caller is a member' () {
        given:
        def proxy = Mock(RegistryProxyService) { getImageDigestOrUnavailable(_,_,_) >> null }
        def access = Mock(RecordAccessService)
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxy, accessService: access, buildConfig: buildConfig)
        def identity = new PlatformId(new User(id: 1), 100, 'tok', 'http://foo.com')

        when:
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', visibility: Visibility.PRIVATE)
        controller.makeRequestData(req, identity, "")
        then:
        1 * access.memberOf(identity) >> RecordAccessService.Decision.ALLOW
        and:
        def e = thrown(BadRequestException)
        e.message == "Container image 'ubuntu:latest' does not exist or access is not authorized"
    }

    def 'should reject soci when not enabled' () {
        given:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, accessService: Mock(RecordAccessService))

        when:
        controller.makeRequestData(new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', soci: true), PlatformId.NULL, "")
        then:
        def e = thrown(BadRequestException)
        e.message == "SOCI index is not enabled in this Wave deployment - see 'wave.soci.enabled' setting"
    }

    def 'should reject pull request when container pull is disabled' () {
        given:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, ephemeralToken: false, accessService: Mock(RecordAccessService))

        when: 'a plain container image (pull/augment) request is rejected'
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', containerPlatform: 'linux/amd64')
        controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        def e = thrown(BadRequestException)
        e.message == "Ephemeral container provisioning is not enabled in this Wave deployment - use 'freeze' mode to provision this container"
    }

    def 'should allow pull request when container pull is enabled' () {
        given:
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, ephemeralToken: true, accessService: Mock(RecordAccessService))

        when:
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest', containerPlatform: 'linux/amd64')
        def data = controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        data.containerImage == 'docker.io/library/ubuntu:latest'
        data.type == ContainerRequest.Type.Container
    }

    def 'should request the scan id for the normalised image' () {
        given: 'the failure cleanup deletes the entry under the normalised name, so the write must use it too'
        def scanService = Mock(ContainerScanService)
        def controller = new ContainerController(inclusionService: Mock(ContainerInclusionService), registryProxyService: proxyRegistry, scanService: scanService, accessService: Mock(RecordAccessService))

        when:
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:22.04', containerPlatform: 'linux/amd64', scanMode: ScanMode.required)
        controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        1 * scanService.getScanId('docker.io/library/ubuntu:22.04', _, ScanMode.required, _, _) >> 'sc-12345_1'
    }

    def 'should create request data with freeze mode' () {
        given:
        def freeze = Mock(FreezeService)
        def containerImage = 'ubuntu:latest'
        and:
        def controller = Spy(new ContainerController(freezeService: freeze, inclusionService: Mock(ContainerInclusionService), buildService: Mock(ContainerBuildService), accessService: Mock(RecordAccessService)))
        and:
        def target = 'docker.io/repo/ubuntu:latest'
        def build = Mock(BuildRequest) { getTargetImage() >> target }
        and:
        def req = new SubmitContainerTokenRequest(containerImage: containerImage, containerPlatform: 'linux/amd64', freeze: true, buildRepository: 'docker.io/foo/bar')

        when:
        def data = controller.makeRequestData(req, PlatformId.NULL, "")
        then:
        1 * freeze.freezeBuildRequest(req, _) >> req.copyWith(containerFile: 'FROM ubuntu:latest')
        1 * controller.makeBuildRequest(_,_,_) >> build
        1 * controller.checkBuild(build,false) >> new BuildTrack('1', target, false, false)
        1 * controller.getContainerDigest(containerImage, PlatformId.NULL) >> 'sha256:12345'
        and:
        data.containerImage == target
        data.succeeded == false

    }

    String encode(String str) {
        str.bytes.encodeBase64().toString()
    }

    String decode(String str) {
        new String(str.decodeBase64())
    }

    def 'should reject a base image with onbuild triggers' () {
        given:
        def inspect = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(inspectService: inspect)
        def identity = new PlatformId(new User(id: 100))
        def spec = { List<String> triggers -> new ContainerSpec(null, null, null, null, null, ConfigSpec.parse(JsonOutput.toJson([config: [OnBuild: triggers]])), null) }
        def build = { String file, String platform, BuildFormat format=BuildFormat.DOCKER ->
            BuildRequest.of(containerFile: file, platform: ContainerPlatform.of(platform), format: format, identity: identity) }

        when: 'no trigger'
        controller.checkBaseImageTriggers(build('FROM alpine\nRUN ls\n', 'linux/amd64'))
        then:
        1 * inspect.containerSpec('alpine', 'linux/amd64', identity) >> spec(null)
        noExceptionThrown()

        when: 'a trigger in the base image'
        controller.checkBaseImageTriggers(build('FROM ubuntu AS b\nFROM acme/base\n', 'linux/amd64'))
        then:
        1 * inspect.containerSpec('ubuntu', 'linux/amd64', identity) >> spec([])
        1 * inspect.containerSpec('acme/base', 'linux/amd64', identity) >> spec(['COPY --from=private.cr.seqera.io/wave/build:x / /'])
        def e = thrown(BadRequestException)
        e.message.contains('acme/base')

        when: 'every platform of a multi-platform build is checked'
        controller.checkBaseImageTriggers(build('FROM acme/base\n', 'linux/amd64,linux/arm64'))
        then:
        1 * inspect.containerSpec('acme/base', 'linux/amd64', identity) >> spec([])
        1 * inspect.containerSpec('acme/base', 'linux/arm64', identity) >> spec(['RUN ls'])
        thrown(BadRequestException)

        when: 'the platform of the --platform flag'
        controller.checkBaseImageTriggers(build('FROM --platform=linux/arm64 acme/base\n', 'linux/amd64'))
        then:
        1 * inspect.containerSpec('acme/base', 'linux/arm64', identity) >> spec(['RUN ls'])
        0 * inspect.containerSpec('acme/base', 'linux/amd64', _)
        thrown(BadRequestException)

        when: 'a --platform flag set from the target platform, in a multi-platform build'
        controller.checkBaseImageTriggers(build('FROM --platform=$TARGETPLATFORM acme/base\n', 'linux/amd64,linux/arm64'))
        then:
        1 * inspect.containerSpec('acme/base', 'linux/amd64', identity) >> spec([])
        1 * inspect.containerSpec('acme/base', 'linux/arm64', identity) >> spec(['RUN ls'])
        thrown(BadRequestException)

        when: 'a fixed --platform flag is checked once in a multi-platform build'
        controller.checkBaseImageTriggers(build('FROM --platform=linux/amd64 acme/base\n', 'linux/amd64,linux/arm64'))
        then:
        1 * inspect.containerSpec('acme/base', 'linux/amd64', identity) >> spec([])
        noExceptionThrown()

        when: 'a --platform flag that cannot be read'
        controller.checkBaseImageTriggers(build('FROM --platform=${FOO%x} acme/base\n', 'linux/amd64'))
        then:
        0 * inspect.containerSpec(*_)
        thrown(BadRequestException)

        when: 'a config that cannot be read'
        controller.checkBaseImageTriggers(build('FROM acme/base\n', 'linux/amd64'))
        then:
        1 * inspect.containerSpec('acme/base', 'linux/amd64', identity) >> { throw new IllegalStateException('boom') }
        thrown(BadRequestException)

        when: 'a singularity build'
        controller.checkBaseImageTriggers(build('Bootstrap: docker\nFrom: acme/base\n', 'linux/amd64', BuildFormat.SINGULARITY))
        then:
        0 * inspect.containerSpec(*_)
        noExceptionThrown()
    }

    def 'should make a build request' () {
        given:
        def builder = Mock(ContainerBuildService)
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(buildService: builder, inspectService: dockerAuth, registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService), validationService: validationService, accessService: Mock(RecordAccessService))
        def DOCKER = 'FROM foo'
        def user = new PlatformId(new User(id: 100))
        def cfg = new ContainerConfig()
        def req = new SubmitContainerTokenRequest(
                containerFile: encode(DOCKER),
                containerPlatform: 'arm64',
                containerConfig: cfg)

        when:
        def data = controller.makeRequestData(req, user, "")
        then:
        1 * proxyRegistry.getImageDigestOrUnavailable(_,_) >> null
        1 * builder.buildImage(_) >> new BuildTrack('1', 'wave/build:be9ee6ac1eeff4b5', false, true)
        and:
        data.containerFile == DOCKER
        data.identity.userId == 100
        data.containerImage ==  'wave/build:be9ee6ac1eeff4b5'
        data.containerConfig == cfg
        data.platform.toString() == 'linux/arm64'
        data.buildNew == true
        data.succeeded == true
    }

    def 'should not run a build request if manifest is present' () {
        given:
        def builder = Mock(ContainerBuildService)
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def persistenceService = Mock(PersistenceService)
        def controller = new ContainerController(buildService: builder, inspectService: dockerAuth, registryProxyService: proxyRegistry, buildConfig: buildConfig, persistenceService:persistenceService, inclusionService: Mock(ContainerInclusionService), validationService: validationService, accessService: Mock(RecordAccessService))
        def DOCKER = 'FROM foo'
        def user = new PlatformId(new User(id: 100))
        def cfg = new ContainerConfig()
        def req = new SubmitContainerTokenRequest(
                containerFile: encode(DOCKER),
                containerPlatform: 'arm64',
                containerConfig: cfg)

        when:
        def data = controller.makeRequestData(req, user, "")
        then:
        1 * proxyRegistry.getImageDigestOrUnavailable(_,_) >> 'abc'
        1 * persistenceService.loadBuildSucceed(_,'abc')
        0 * builder.buildImage(_) >> null
        and:
        data.containerFile == DOCKER
        data.identity.userId == 100
        data.containerImage ==  'wave/build:be9ee6ac1eeff4b5'
        data.containerConfig == cfg
        data.platform.toString() == 'linux/arm64'
    }

    def 'should not run a build request when dry-run is specified' () {
        given:
        def builder = Mock(ContainerBuildService)
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(buildService: builder, inspectService: dockerAuth, registryProxyService: proxyRegistry, buildConfig:buildConfig, inclusionService: Mock(ContainerInclusionService), validationService: validationService, accessService: Mock(RecordAccessService))
        def DOCKER = 'FROM foo'
        def user = new PlatformId(new User(id: 100))
        def cfg = new ContainerConfig()
        def req = new SubmitContainerTokenRequest(
                containerFile: encode(DOCKER),
                containerPlatform: 'arm64',
                containerConfig: cfg,
                dryRun: true
        )

        when:
        def data = controller.makeRequestData(req, user, "")
        then:
        1 * proxyRegistry.getImageDigestOrUnavailable(_,_) >> '123'
        0 * builder.buildImage(_) >> null
        and:
        data.containerFile == DOCKER
        data.identity.userId == 100
        data.containerImage ==  'wave/build:be9ee6ac1eeff4b5'
        data.containerConfig == cfg
        data.platform.toString() == 'linux/arm64'
    }

    def 'should make a mirror request' () {
        given:
        def mirrorService = applicationContext.getBean(ContainerMirrorService)
        def inspectService = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(mirrorService: mirrorService, inspectService: inspectService, registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService), accessService: Mock(RecordAccessService))
        def user = new PlatformId(new User(id: 100))
        def req = new SubmitContainerTokenRequest(
                containerImage: SOURCE,
                containerPlatform: 'arm64',
                buildRepository: BUILD,
                mirror: true
        )

        when:
        def data = controller.makeRequestData(req, user, "")
        then:
        1 * proxyRegistry.getImageDigestOrUnavailable(SOURCE, user, true) >> 'sha256:12345'
        1 * proxyRegistry.getImageDigestOrUnavailable(TARGET, user) >> null
        and:
        data.identity.userId == 100
        data.containerImage ==  TARGET
        data.platform.toString() == 'linux/arm64'
        data.buildId =~ /mr-.+/
        data.buildNew
        !data.freeze
        data.mirror

        where:
        SOURCE                          | BUILD           | TARGET
        'docker.io/source/image:latest' | 'quay.io'       | 'quay.io/source/image:latest'
        'docker.io/source/image:latest' | 'quay.io/lib'   | 'quay.io/lib/source/image:latest'
        'docker.io/source/image:latest' | 'quay.io/lib/'  | 'quay.io/lib/source/image:latest'
    }

    def 'should return the soci tag of a mirrored container with its status' () {
        given:
        def mirrorService = Mock(ContainerMirrorService)
        def inspectService = Mock(ContainerInspectServiceImpl)
        def sociPush = Mock(SociPushService)
        def controller = new ContainerController(mirrorService: mirrorService, inspectService: inspectService, registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService), sociPushService: sociPush, sociConfig: new SociConfig(), accessService: Mock(RecordAccessService))
        def user = new PlatformId(new User(id: 100))
        def req = new SubmitContainerTokenRequest(containerImage: 'docker.io/source/image:latest', containerPlatform: 'arm64', buildRepository: 'quay.io', mirror: true, soci: true)

        when:
        def data = controller.makeRequestData(req, user, "")
        then:
        1 * proxyRegistry.getImageDigestOrUnavailable('docker.io/source/image:latest', user, true) >> 'sha256:12345'
        1 * proxyRegistry.getImageDigestOrUnavailable('quay.io/source/image:latest', user) >> null
        1 * mirrorService.mirrorImage(_) >> new BuildTrack('mr-1', 'quay.io/source/image:latest', false, null)
        and: 'the mirror is in progress'
        1 * sociPush.sociTarget('quay.io/source/image:latest', ContainerPlatform.of('arm64'), user, null) >> RESULT
        and:
        data.containerImage == RESULT
        data.soci

        where:
        RESULT << ['quay.io/source/image:latest-soci', 'quay.io/source/image:latest']
    }

    def 'should keep public and anonymous ids independent of the caller, and scope private ones to the tenant' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        // the scan id follows the target image, which embeds the container id
        def scanService = Mock(ContainerScanService) {
            getScanId(_, _, _, _, _) >> { String img, String d, ScanMode m, String f, String t -> ScanId.of(img, d, t).toString() }
        }
        // this spec is about ids, not membership: allow every workspace it names
        def access = Mock(RecordAccessService) { memberOf(_) >> RecordAccessService.Decision.ALLOW }
        def controller = new ContainerController(
                inspectService: dockerAuth,
                buildConfig: buildConfig,
                validationService: validationService,
                scanService: scanService,
                accessService: access )
        def id = { String vis, PlatformId who -> controller.makeBuildRequest(
                new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), visibility: vis), who, '') }

        def anonymous = id(null, PlatformId.NULL)
        def userA     = id(null, new PlatformId(new User(id: 1), 10L, 'tok', 'https://api.cloud.seqera.io'))
        def userB     = id(null, new PlatformId(new User(id: 2), 20L, 'tok', 'https://other.io'))

        expect: 'a public build is content-addressed, so the caller cannot change its id'
        anonymous.buildId == userA.buildId
        anonymous.buildId == userB.buildId

        and: 'asking for private while anonymous changes nothing - the request stays public'
        id('private', PlatformId.NULL).buildId == anonymous.buildId

        when: 'the same content is built privately from two workspaces'
        def ws10 = id('private', new PlatformId(new User(id: 1), 10L, 'tok', 'https://api.cloud.seqera.io'))
        def ws20 = id('private', new PlatformId(new User(id: 1), 20L, 'tok', 'https://api.cloud.seqera.io'))

        then: 'each workspace gets its own build, and neither collides with the public one'
        ws10.buildId != ws20.buildId
        ws10.buildId != anonymous.buildId
        and: 'the scan follows the build'
        ws10.scanId != ws20.scanId

        and: 'the same workspace twice gives one build'
        id('private', new PlatformId(new User(id: 9), 10L, 'other-tok', 'https://api.cloud.seqera.io')).buildId == ws10.buildId

        and: 'the same workspace id on two Platforms is two tenants'
        id('private', new PlatformId(new User(id: 1), 10L, 'tok', 'https://other.io')).buildId != ws10.buildId

        and: 'a personal-workspace private build is scoped to the user'
        def userOnly = id('private', new PlatformId(new User(id: 1), null, 'tok', 'https://api.cloud.seqera.io'))
        userOnly.buildId != id('private', new PlatformId(new User(id: 2), null, 'tok', 'https://api.cloud.seqera.io')).buildId

        and: 'two spellings of one Platform are one tenant'
        id('private', new PlatformId(new User(id: 1), 10L, 'tok', 'HTTPS://API.cloud.seqera.io:443/')).buildId == ws10.buildId
        id('private', new PlatformId(new User(id: 1), 10L, 'tok', 'https://api.cloud.seqera.io/')).buildId == ws10.buildId
        id('private', new PlatformId(new User(id: 1), 10L, 'tok', 'https://api.cloud.seqera.io:443')).buildId == ws10.buildId
    }

    static final String COMMUNITY_REPO = 'public.cr.seqera.io/wave'

    static final PlatformId VISIBILITY_AUTH =
            new PlatformId(new User(id: 100), 200L, 'tok', 'https://api.cloud.seqera.io')

    private ContainerController visibilityController() {
        new ContainerController(buildConfig: new BuildConfig(defaultPublicRepository: COMMUNITY_REPO), accessService: Mock(RecordAccessService))
    }

    @Unroll
    def 'should resolve visibility [#DESC]' () {
        given:
        def controller = visibilityController()
        def req = new SubmitContainerTokenRequest(visibility: ASKED)

        expect:
        controller.resolveVisibility(req, IDENTITY, REPO) == EXPECTED

        where:
        DESC                             | ASKED              | IDENTITY        | REPO                      | EXPECTED
        'absent'                         | null               | VISIBILITY_AUTH            | 'docker.io/foo'           | Visibility.PUBLIC
        'explicit public'                | 'public'           | VISIBILITY_AUTH            | 'docker.io/foo'           | Visibility.PUBLIC
        'private + authenticated'        | 'private'          | VISIBILITY_AUTH            | 'docker.io/foo'           | Visibility.PRIVATE
        'private + anonymous'            | 'private'          | PlatformId.NULL | 'docker.io/foo'           | Visibility.PUBLIC
        'private + null identity'        | 'private'          | null            | 'docker.io/foo'           | Visibility.PUBLIC
        'private + community repo'       | 'private'          | VISIBILITY_AUTH            | COMMUNITY_REPO                 | Visibility.PUBLIC
        'private + community subpath'    | 'private'          | VISIBILITY_AUTH            | "$COMMUNITY_REPO/some/image"   | Visibility.PUBLIC
        'private + no repo'              | 'private'          | VISIBILITY_AUTH            | null                      | Visibility.PRIVATE
        // merely containing the community name is not the community repository
        'private + lookalike repo'       | 'private'          | VISIBILITY_AUTH            | 'other.io/public.cr.seqera.io/wave' | Visibility.PRIVATE
        // an endpoint with no user is still anonymous: ContainerController defaults the endpoint in
        'private + endpoint, no user'    | 'private'          | new PlatformId(null, null, null, 'https://api.cloud.seqera.io') | 'docker.io/foo' | Visibility.PUBLIC
    }

    def 'should resolve visibility when the build service is disabled' () {
        given: 'a controller with no build config, as when wave.build.enabled is false'
        def controller = new ContainerController(accessService: Mock(RecordAccessService))
        def req = new SubmitContainerTokenRequest(visibility: 'private')

        expect:
        controller.resolveVisibility(req, VISIBILITY_AUTH, null) == Visibility.PRIVATE
    }

    def 'should refuse a private request naming a workspace the caller is not in' () {
        given:
        def access = Mock(RecordAccessService) {
            memberOf(_) >> { PlatformId pid ->
                pid.workspaceId == 10L ? RecordAccessService.Decision.ALLOW : RecordAccessService.Decision.FORBIDDEN }
        }
        def controller = new ContainerController(
                inspectService: Mock(ContainerInspectServiceImpl), buildConfig: buildConfig,
                validationService: validationService, accessService: access )
        def req = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), visibility: 'private')
        def who = { Long wsp -> new PlatformId(new User(id: 1), wsp, 'tok', 'https://api.cloud.seqera.io') }

        when: 'a workspace the caller holds'
        controller.makeBuildRequest(req, who(10L), '')
        then:
        noExceptionThrown()

        when: 'one they do not'
        controller.makeBuildRequest(req, who(999L), '')
        then:
        def e = thrown(HttpResponseException)
        e.statusCode() == HttpStatus.FORBIDDEN
        e.message == "Private container request denied - your user is not a member of workspace '999' on Seqera Platform at 'https://api.cloud.seqera.io' - check the workspace ID or omit the `visibility` attribute"

        when: 'a public request names the same foreign workspace'
        controller.makeBuildRequest(new SubmitContainerTokenRequest(containerFile: encode('FROM foo')), who(999L), '')
        then: 'nothing is refused'
        noExceptionThrown()
    }

    def 'should fail closed when the workspace listing is unavailable' () {
        given:
        def access = Mock(RecordAccessService) { memberOf(_) >> RecordAccessService.Decision.UNAVAILABLE }
        def controller = new ContainerController(
                inspectService: Mock(ContainerInspectServiceImpl), buildConfig: buildConfig,
                validationService: validationService, accessService: access )

        when:
        controller.makeBuildRequest(
                new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), visibility: 'private'),
                new PlatformId(new User(id: 1), 10L, 'tok', 'https://api.cloud.seqera.io'), '')
        then:
        thrown(HttpResponseException)
    }

    def 'should create build request' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(inspectService: dockerAuth, buildConfig: buildConfig, validationService: validationService, accessService: Mock(RecordAccessService))

        when:
        def submit = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'))
        def build = controller.makeBuildRequest(submit, PlatformId.NULL,"")
        then:
        build.containerId =~ /7efaa2ed59c58a16/
        build.containerFile == 'FROM foo'
        build.targetImage == 'wave/build:7efaa2ed59c58a16'
        build.platform == ContainerPlatform.of('amd64')
        
        when:
        submit = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), containerPlatform: 'amd64')
        build = controller.makeBuildRequest(submit, PlatformId.NULL, null)
        then:
        build.containerId =~ /7efaa2ed59c58a16/
        build.containerFile == 'FROM foo'
        build.targetImage == 'wave/build:7efaa2ed59c58a16'
        build.platform == ContainerPlatform.of('amd64')

        // using 'arm' platform changes the id
        when:
        submit = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), containerPlatform: 'arm64')
        build = controller.makeBuildRequest(submit, PlatformId.NULL, "")
        then:
        build.containerId =~ /be9ee6ac1eeff4b5/
        build.containerFile == 'FROM foo'
        build.targetImage == 'wave/build:be9ee6ac1eeff4b5'
        build.platform == ContainerPlatform.of('arm64')

        when:
        submit = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), condaFile: encode('some::conda-recipe'), containerPlatform: 'arm64')
        build = controller.makeBuildRequest(submit, PlatformId.NULL, "")
        then:
        build.containerId =~ /c6dac2e544419f71/
        build.containerFile == 'FROM foo'
        build.condaFile == 'some::conda-recipe'
        build.targetImage == 'wave/build:c6dac2e544419f71'
        build.platform == ContainerPlatform.of('arm64')
    }

    def 'should return a bad request exception when field is not encoded' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(inspectService: dockerAuth, buildConfig: buildConfig, accessService: Mock(RecordAccessService))
        def request = new SubmitContainerTokenRequest(containerFile: 'FROM some:container', containerPlatform: 'linux/amd64')

        // validate containerFile
        when:
        controller.makeBuildRequest(request, Mock(PlatformId), null)
        then:
        def e = thrown(BadRequestException)
        e.message == "Invalid 'containerFile' attribute - make sure it encoded as a base64 string"

        // validate condaFile
        when:
        controller.makeBuildRequest(
                new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), condaFile: 'samtools=123'),
                Mock(PlatformId),
                null)
        then:
        e = thrown(BadRequestException)
        e.message == "Invalid 'condaFile' attribute - make sure it encoded as a base64 string"

    }

    def 'should add library prefix' () {
        when:
        def body = new SubmitContainerTokenRequest(containerImage: 'docker.io/hello-world')
        def req1 = HttpRequest.POST("/v1alpha2/container", body)
        def resp1 = client.toBlocking().exchange(req1, SubmitContainerTokenResponse)
        then:
        resp1.status() == HttpStatus.OK
        and:
        def token = resp1.body().containerToken
        and:
        token != null
        resp1.body().targetImage.contains("/wt/${token}/library/hello-world")
    }

    def 'should not add library prefix' () {
        when:
        def body = new SubmitContainerTokenRequest(containerImage: 'quay.io/hello-world')
        def req1 = HttpRequest.POST("/v1alpha2/container", body)
        def resp1 = client.toBlocking().exchange(req1, SubmitContainerTokenResponse)
        then:
        resp1.status() == HttpStatus.OK
        and:
        def token = resp1.body().containerToken
        and:
        token != null
        resp1.body().targetImage.contains("/wt/${token}/hello-world")
    }

    def 'should record a container request' () {
        when:
        def body = new SubmitContainerTokenRequest(containerImage: 'hello-world')
        def req1 = HttpRequest.POST("/v1alpha2/container", body)
        def resp1 = client.toBlocking().exchange(req1, SubmitContainerTokenResponse)
        then:
        resp1.status() == HttpStatus.OK
        and:
        def token = resp1.body().containerToken
        and:
        token != null
        resp1.body().targetImage.contains("/wt/${token}/library/hello-world")

        when:
        def req2 = HttpRequest.GET("/container-token/${token}")
        def resp2 = client.toBlocking().exchange(req2, DescribeWaveContainerResponse)
        then:
        resp2.status() == HttpStatus.OK
        and:
        def result = resp2.body()
        and:
        result.token == token
        result.request.containerImage == 'hello-world'
        result.source.image == 'docker.io/library/hello-world:latest'
        result.wave.image == resp1.body().targetImage
    }

    def 'should validate request' () {
        given:
        def validation = new ValidationServiceImpl()
        def pairing = Mock(PairingService)
        def channel = Mock(PairingChannel)
        def controller = new ContainerController(validationService: validation, pairingService: pairing, pairingChannel: channel, accessService: Mock(RecordAccessService))
        def err

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest())
        then:
        noExceptionThrown()

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: 'a' * (4 * 1024 * 1024))))
        then:
        noExceptionThrown()

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: 'a' * (4 * 1024 * 1024 + 1))))
        then:
        err = thrown(BadRequestException)
        err.message == 'Attribute `packages.environment` size exceeds the maximum allowed size of 4194304 bytes'

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'foo:latest', towerAccessToken: '123'))
        then:
        noExceptionThrown()

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'docker.io/foo:latest'))
        then:
        noExceptionThrown()

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'http://docker.io/foo:latest'))
        then:
        err = thrown(BadRequestException)
        err.message == "Invalid container repository name — offending value: 'http://docker.io/foo:latest'"

        when:
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'http:docker.io/foo:latest'))
        then:
        err = thrown(BadRequestException)
        err.message == "Invalid container image name — offending value: 'http:docker.io/foo:latest'"

        when:
        validation.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build', defaultCacheRepository: 'private.cr.seqera.io/wave/cache')
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/seqera/platform:latest'))
        then:
        err = thrown(BadRequestException)
        err.message == "Container image not allowed - offending value: 'private.cr.seqera.io/seqera/platform:latest'"

        when: 'a mirror request is checked too'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/seqera/platform:latest', mirror: true, buildRepository: 'quay.io/foo'))
        then:
        err = thrown(BadRequestException)
        err.message == "Container image not allowed - offending value: 'private.cr.seqera.io/seqera/platform:latest'"

        when: 'an image Wave built is not requested by name'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/wave/build:abc123'))
        then:
        err = thrown(BadRequestException)
        err.message == "Container image not allowed - offending value: 'private.cr.seqera.io/wave/build:abc123'"

        when: 'an image of the public repository is'
        validation.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build', defaultCacheRepository: 'private.cr.seqera.io/wave/cache', defaultPublicRepository: 'community.wave.seqera.io/library')
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'community.wave.seqera.io/library/samtools:1.21--abc123'))
        then:
        noExceptionThrown()

        when: 'nor an image of a denied registry'
        validation.@denyRegistries = ['private.cr.stage-seqera.io']
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'private.cr.stage-seqera.io/wave/build/stage:abc123'))
        then:
        err = thrown(BadRequestException)
        err.message == "Container image not allowed - offending value: 'private.cr.stage-seqera.io/wave/build/stage:abc123'"
    }

    @Unroll
    def 'should reject a request that builds on an image of Wave own registries: #DESC' () {
        given:
        def validation = new ValidationServiceImpl()
        validation.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')
        validation.@denyRegistries = ['169.254.169.254']
        def controller = new ContainerController(validationService: validation, pairingService: Mock(PairingService), pairingChannel: Mock(PairingChannel), accessService: Mock(RecordAccessService))

        when:
        controller.validateContainerRequest(REQUEST)
        then:
        def err = thrown(BadRequestException)
        err.message.contains(OFFENDING)

        where:
        DESC                | OFFENDING                                         | REQUEST
        'include'           | 'private.cr.seqera.io/wave/build:abc'             | new SubmitContainerTokenRequest(containerImage: 'ubuntu:24.04', containerIncludes: ['private.cr.seqera.io/wave/build:abc'])
        'conda base image'  | 'private.cr.seqera.io/wave/build:abc'             | new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['jq'], condaOpts: new CondaOpts(baseImage: 'private.cr.seqera.io/wave/build:abc')))
        'mamba image'       | 'private.cr.seqera.io/wave/build:abc'             | new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['jq'], condaOpts: new CondaOpts(mambaImage: 'private.cr.seqera.io/wave/build:abc')))
        'pixi image'        | 'private.cr.seqera.io/wave/cache:abc'             | new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['jq'], pixiOpts: new PixiOpts(pixiImage: 'private.cr.seqera.io/wave/cache:abc')))
        'R image'           | 'PRIVATE.CR.SEQERA.IO/wave/build:abc'             | new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CRAN, entries: ['dplyr'], cranOpts: new CranOpts(rImage: 'PRIVATE.CR.SEQERA.IO/wave/build:abc')))
        'denied host'       | '169.254.169.254/foo:1'                           | new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['jq'], condaOpts: new CondaOpts(baseImage: '169.254.169.254/foo:1')))
        'docker:// layer'   | 'docker://private.cr.seqera.io/v2/wave/build/blobs/sha256:' | new SubmitContainerTokenRequest(containerImage: 'ubuntu:24.04', containerConfig: new ContainerConfig(layers: [new ContainerLayer('docker://private.cr.seqera.io/v2/wave/build/blobs/sha256:' + 'a'*64, 'sha256:' + 'a'*64, 10, 'sha256:' + 'b'*64)]))
        'frozen image'      | 'private.cr.seqera.io/wave/build:abc'             | new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/wave/build:abc', freeze: true, buildRepository: 'quay.io/foo/bar')
        'build context'     | 'docker://private.cr.seqera.io/v2/wave/build/blobs/sha256:' | new SubmitContainerTokenRequest(containerFile: 'RlJPTSB1YnVudHU=', buildContext: BuildContext.of(new ContainerLayer('docker://private.cr.seqera.io/v2/wave/build/blobs/sha256:' + 'a'*64, 'sha256:' + 'a'*64, 10, 'sha256:' + 'b'*64)))
        'mirror source'     | 'private.cr.seqera.io/wave/build:abc'             | new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/wave/build:abc', mirror: true, buildRepository: 'quay.io/foo')
    }

    def 'should reject a container file that reads an image of Wave own registries' () {
        given:
        def validation = new ValidationServiceImpl()
        def buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library',
                buildWorkspace: '/some/wsp')
        validation.@buildConfig = buildConfig
        def controller = new ContainerController(validationService: validation, buildConfig: buildConfig, inspectService: Mock(ContainerInspectServiceImpl))

        when:
        def file = 'ARG BASE=private.cr.seqera.io/wave/build:abc\nFROM $BASE\nRUN echo hi\n'
        controller.makeBuildRequest(new SubmitContainerTokenRequest(containerFile: file.bytes.encodeBase64().toString()), PlatformId.NULL, null)
        then:
        def err = thrown(BadRequestException)
        err.message.startsWith("Container image 'private.cr.seqera.io/wave/build:abc' is on a registry Wave builds to")

        when: 'a name the scan cannot fully read'
        file = 'ARG B=private.cr.seqera.io/wave/build:abc\nFROM ${B%:abc}:abc\n'
        controller.makeBuildRequest(new SubmitContainerTokenRequest(containerFile: file.bytes.encodeBase64().toString()), PlatformId.NULL, null)
        then:
        err = thrown(BadRequestException)
        err.message == "Invalid container image name in container file - offending value: '\${B%:abc}:abc'"

        when: 'a custom frontend'
        file = '# syntax=docker.io/someone/frontend:1\nFROM alpine\n'
        controller.makeBuildRequest(new SubmitContainerTokenRequest(containerFile: file.bytes.encodeBase64().toString()), PlatformId.NULL, null)
        then:
        err = thrown(BadRequestException)
        err.message.startsWith("Container file frontend not allowed - offending value: 'docker.io/someone/frontend:1'")
    }

    def 'should check the container file frontend and images' () {
        given:
        def validation = new ValidationServiceImpl()
        def buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                condasplitImage: 'private.cr.seqera.io/wave/condasplit:v5')
        validation.@buildConfig = buildConfig
        def controller = new ContainerController(validationService: validation, buildConfig: buildConfig)

        when: 'the BuildKit frontend and the condasplit image of the -fast templates'
        controller.checkContainerFileImages('# syntax=docker/dockerfile:1.7\nFROM alpine\n', false, 'linux/amd64')
        controller.checkContainerFileImages('# syntax=private.cr.seqera.io/wave/condasplit:v5\nFROM alpine\nRUN --mount=type=bind,from=private.cr.seqera.io/wave/condasplit:v5,source=/,target=/t ls\n', false, 'linux/amd64')
        then:
        noExceptionThrown()

        when:
        controller.checkContainerFileImages('{"syntax": "docker.io/someone/frontend:1"}', false, 'linux/amd64')
        then:
        thrown(BadRequestException)

        when:
        controller.checkContainerFileImages('Bootstrap: docker\nFrom: {{ BASE }}\n', true, 'linux/amd64')
        then:
        thrown(BadRequestException)

        when: 'a custom frontend with arguments'
        controller.checkContainerFileImages('# syntax=docker.io/someone/frontend:1 --opt x\nFROM alpine\n', false, 'linux/amd64')
        then:
        thrown(BadRequestException)

        when: 'a custom frontend after a shebang'
        controller.checkContainerFileImages('#!/usr/bin/env x\n# syntax=docker.io/someone/frontend:1\nFROM alpine\n', false, 'linux/amd64')
        then:
        thrown(BadRequestException)

        when: 'an escape character left in an image name'
        controller.checkContainerFileImages('# escape=`\nFROM private.cr.seqera.io`/wave/build:x\n', false, 'linux/amd64')
        then:
        def err = thrown(BadRequestException)
        err.message == "Invalid container image name in container file - offending value: 'private.cr.seqera.io`/wave/build:x'"

        when: 'a form feed BuildKit reads as white space in a directive'
        controller.checkContainerFileImages('#\f syntax=docker.io/someone/frontend:1\nFROM alpine\n', false, 'linux/amd64')
        then:
        err = thrown(BadRequestException)
        err.message == 'Container file not allowed - it contains a control character or a non-ASCII space'

        when: 'a non-breaking space before an instruction'
        controller.checkContainerFileImages('FROM alpine\n\u00A0FROM private.cr.seqera.io/wave/build:x\n', false, 'linux/amd64')
        then:
        thrown(BadRequestException)

        when: 'windows line endings'
        controller.checkContainerFileImages('FROM alpine\r\nRUN echo hi\r\n', false, 'linux/amd64')
        then:
        noExceptionThrown()
    }

    def 'should allow a request that names or builds on public images' () {
        given:
        def validation = new ValidationServiceImpl()
        validation.@buildConfig = new BuildConfig(
                defaultBuildRepository: 'private.cr.seqera.io/wave/build',
                defaultCacheRepository: 'private.cr.seqera.io/wave/cache',
                defaultPublicRepository: 'community.wave.seqera.io/library')
        def controller = new ContainerController(validationService: validation, pairingService: Mock(PairingService), pairingChannel: Mock(PairingChannel), accessService: Mock(RecordAccessService))

        when: 'naming an image of the build repository is refused'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/wave/build:abc'))
        then:
        thrown(BadRequestException)

        when: 'also when extending it without freeze, e.g. with the Fusion layer'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'private.cr.seqera.io/wave/build:abc', containerConfig: new ContainerConfig(env: ['FOO=1'], layers: [new ContainerLayer('https://fusionfs.seqera.io/releases/pkg/2/fusion.tar.gz', 'sha256:' + 'a'*64, 10, 'sha256:' + 'b'*64)])))
        then:
        thrown(BadRequestException)

        when: 'naming an image of the public repository is allowed'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'community.wave.seqera.io/library/samtools:1.0'))
        then:
        noExceptionThrown()

        when: 'and extending it without freeze, e.g. with the Fusion layer'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerImage: 'community.wave.seqera.io/library/samtools:1.0', containerConfig: new ContainerConfig(env: ['FOO=1'], layers: [new ContainerLayer('https://fusionfs.seqera.io/releases/pkg/2/fusion.tar.gz', 'sha256:' + 'a'*64, 10, 'sha256:' + 'b'*64)])))
        then:
        noExceptionThrown()

        when: 'and so is building on the public repository'
        controller.validateContainerRequest(new SubmitContainerTokenRequest(
                containerImage: 'community.wave.seqera.io/library/samtools:1.0',
                containerIncludes: ['community.wave.seqera.io/library/bwa:0.7'],
                containerConfig: new ContainerConfig(env: ['FOO=1'], layers: [new ContainerLayer('docker://quay.io/v2/foo/bar/blobs/sha256:' + 'a'*64, 'sha256:' + 'a'*64, 10, 'sha256:' + 'b'*64)]),
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['jq'], condaOpts: new CondaOpts(baseImage: 'ubuntu:24.04', mambaImage: 'mambaorg/micromamba:1.5'))))
        then:
        noExceptionThrown()
    }

    def 'should validate layer size' () {
        given:
        def validation = new ValidationServiceImpl()
        def pairing = Mock(PairingService)
        def channel = Mock(PairingChannel)
        def buildConfig = new BuildConfig(maxDataLayerSize: 1000)
        def controller = new ContainerController(validationService: validation, pairingService: pairing, pairingChannel: channel, buildConfig: buildConfig, accessService: Mock(RecordAccessService))

        when: 'layer within limit'
        def smallLayer = new ContainerLayer(location: 'data:' + 'A' * 500)
        def config = new ContainerConfig(layers: [smallLayer])
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerConfig: config))
        then:
        noExceptionThrown()

        when: 'layer exceeds limit'
        def largeLayer = new ContainerLayer(location: 'data:' + 'A' * 1001)
        config = new ContainerConfig(layers: [largeLayer])
        controller.validateContainerRequest(new SubmitContainerTokenRequest(containerConfig: config))
        then:
        def err = thrown(BadRequestException)
        err.message == 'Container layer exceeds the maximum allowed size'
    }

    def 'should validate mirror request' () {
        given:
        def pairing = Mock(PairingService)
        def channel = Mock(PairingChannel)
        def controller = new ContainerController(validationService: validationService, pairingService: pairing, pairingChannel: channel, accessService: Mock(RecordAccessService))
        def err

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io'), false)
        then:
        err = thrown(BadRequestException)
        err.message == 'Container mirroring requires the use of v2 API'

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io'), true)
        then:
        err = thrown(BadRequestException)
        err.message == 'Attribute `containerImage` is required when specifying `mirror` mode'

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io', containerImage: 'docker.io/foo'), true)
        then:
        err = thrown(BadRequestException)
        err.message == 'Container mirroring requires an authenticated request - specify the tower token attribute'

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'docker.io', containerImage: 'docker.io/foo', towerAccessToken: 'xyz'), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Source and target mirror registry are the same - offending value 'docker.io'"

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'docker.io', containerImage: 'foo', towerAccessToken: 'xyz'), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Source and target mirror registry are the same - offending value 'docker.io'"

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io', containerImage: 'docker.io/foo', towerAccessToken: 'xyz', containerFile: 'content'), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Attribute `mirror` and `containerFile` conflict each other"

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io', containerImage: 'docker.io/foo', towerAccessToken: 'xyz', freeze: true), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Attribute `mirror` and `freeze` conflict each other"

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io', containerImage: 'docker.io/foo', towerAccessToken: 'xyz', containerIncludes: ['include']), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Attribute `mirror` and `containerIncludes` conflict each other"

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'quay.io', containerImage: 'docker.io/foo', towerAccessToken: 'xyz', containerConfig: new ContainerConfig(entrypoint: ['foo'])), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Attribute `mirror` and `containerConfig` conflict each other"

        when:
        controller.validateMirrorRequest(new SubmitContainerTokenRequest(mirror: true, buildRepository: 'community.wave.seqera.io', containerImage: 'docker.io/foo', towerAccessToken: 'xyz'), true)
        then:
        err = thrown(BadRequestException)
        err.message == "Mirror registry not allowed - offending value 'community.wave.seqera.io'"
    }

    def 'should create response with conda packages' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def freeze = new FreezeServiceImpl( inspectService: dockerAuth)
        def builder = Mock(ContainerBuildService)
        def proxyRegistry = Mock(RegistryProxyService)
        def addressResolver = Mock(HttpClientAddressResolver)
        def tokenService = Mock(ContainerRequestService)
        def persistence = Mock(PersistenceService)
        def controller = new ContainerController(freezeService:  freeze, buildService: builder, inspectService: dockerAuth,
                registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService),
                addressResolver: addressResolver, containerService: tokenService, persistenceService: persistence, validationService: validationService, serverUrl: 'http://wave.com', accessService: Mock(RecordAccessService))

        when:'packages with conda'
        def CHANNELS = ['conda-forge', 'defaults']
        def CONDA_OPTS = new CondaOpts([basePackages: 'foo::one bar::two'])
        def PACKAGES = ['https://foo.com/lock.yml']
        def packagesSpec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: PACKAGES, channels: CHANNELS, condaOpts: CONDA_OPTS)
        def req = new SubmitContainerTokenRequest(format: 'sif', packages: packagesSpec, freeze: true, buildRepository: 'docker.io/foo', towerAccessToken: '123')
        def user = new User(email: 'foo@bar.com', userName: 'foo')
        def id = PlatformId.of(user, req)
        def response = controller.handleRequest(null, req, id, true)

        then:
        1 * builder.buildImage(_) >> new BuildTrack('build123', 'oras://docker.io/foo:9b266d5b5c455fe0', true, true)
        and:
        1 * tokenService.computeToken(_) >> new TokenData('wavetoken123', Instant.now().plus(1, ChronoUnit.HOURS))
        and:
        response.status.code == 200
        verifyAll(response.body.get() as SubmitContainerTokenResponse) {
            targetImage == 'oras://docker.io/foo:9b266d5b5c455fe0'
            buildId == 'build123'
            containerToken == null
            cached == true
            succeeded == true
        }
    }

    def 'should create response with conda packages using `conda/micromamba:v2-fast` template' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def freeze = new FreezeServiceImpl( inspectService: dockerAuth)
        def builder = Mock(ContainerBuildService)
        def proxyRegistry = Mock(RegistryProxyService)
        def addressResolver = Mock(HttpClientAddressResolver)
        def tokenService = Mock(ContainerRequestService)
        def persistence = Mock(PersistenceService)
        def controller = new ContainerController(freezeService:  freeze, buildService: builder, inspectService: dockerAuth,
                registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService),
                addressResolver: addressResolver, containerService: tokenService, persistenceService: persistence, validationService: validationService, serverUrl: 'http://wave.com', accessService: Mock(RecordAccessService))
        and:
        def packagesSpec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['https://foo.com/lock.yml'], channels: ['conda-forge'])
        def req = new SubmitContainerTokenRequest(packages: packagesSpec, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2_FAST, freeze: true, buildRepository: 'docker.io/foo', towerAccessToken: '123')
        def user = new User(email: 'foo@bar.com', userName: 'foo')
        def id = PlatformId.of(user, req)
        and:
        BuildRequest build = null

        when:
        def response = controller.handleRequest(null, req, id, true)

        then:
        1 * builder.buildImage(_) >> { BuildRequest it -> build = it; new BuildTrack('build123', 'docker.io/foo:9b266d5b5c455fe0', true, true) }
        and:
        1 * tokenService.computeToken(_) >> new TokenData('wavetoken123', Instant.now().plus(1, ChronoUnit.HOURS))
        and:
        response.status.code == 200
        and:
        buildConfig.condasplitImage == 'public.cr.seqera.io/wave/condasplit:v6'
        build.buildTemplate == BuildTemplate.CONDA_MICROMAMBA_V2_FAST
        build.containerFile.contains("RUN --mount=type=bind,from=${buildConfig.condasplitImage},source=/,target=/opt/wave-tools \\\n")
        build.containerFile.contains('COPY --link --from=build /layers/NN/ /\n')
    }

    def 'should reject `conda/micromamba:v2-fast` template with singularity format' () {
        given:
        def controller = new ContainerController(inspectService: Mock(ContainerInspectServiceImpl), buildConfig: buildConfig, validationService: validationService, accessService: Mock(RecordAccessService))
        and:
        def packagesSpec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['bwa=0.7.15'], channels: ['bioconda'])
        def req = new SubmitContainerTokenRequest(format: 'sif', packages: packagesSpec, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2_FAST, freeze: true, buildRepository: 'docker.io/foo', towerAccessToken: '123')
        def user = new User(email: 'foo@bar.com', userName: 'foo')

        when:
        controller.handleRequest(null, req, PlatformId.of(user, req), true)

        then:
        def e = thrown(BadRequestException)
        e.message == "Build template 'conda/micromamba:v2-fast' does not support Singularity format"
    }

    def 'should create response with conda packages using `conda/pixi:v1-fast` template' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def freeze = new FreezeServiceImpl( inspectService: dockerAuth)
        def builder = Mock(ContainerBuildService)
        def proxyRegistry = Mock(RegistryProxyService)
        def addressResolver = Mock(HttpClientAddressResolver)
        def tokenService = Mock(ContainerRequestService)
        def persistence = Mock(PersistenceService)
        def controller = new ContainerController(freezeService:  freeze, buildService: builder, inspectService: dockerAuth,
                registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService),
                addressResolver: addressResolver, containerService: tokenService, persistenceService: persistence, validationService: validationService, serverUrl: 'http://wave.com', accessService: Mock(RecordAccessService))
        and:
        def packagesSpec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['bwa=0.7.15', 'salmon=1.1.1'], channels: ['conda-forge', 'bioconda'])
        def req = new SubmitContainerTokenRequest(packages: packagesSpec, buildTemplate: BuildTemplate.CONDA_PIXI_V1_FAST, freeze: true, buildRepository: 'docker.io/foo', towerAccessToken: '123')
        def user = new User(email: 'foo@bar.com', userName: 'foo')
        def id = PlatformId.of(user, req)
        and:
        BuildRequest build = null

        when:
        def response = controller.handleRequest(null, req, id, true)

        then:
        1 * builder.buildImage(_) >> { BuildRequest it -> build = it; new BuildTrack('build123', 'docker.io/foo:9b266d5b5c455fe0', true, true) }
        and:
        1 * tokenService.computeToken(_) >> new TokenData('wavetoken123', Instant.now().plus(1, ChronoUnit.HOURS))
        and:
        response.status.code == 200
        and:
        buildConfig.condasplitImage == 'public.cr.seqera.io/wave/condasplit:v6'
        build.buildTemplate == BuildTemplate.CONDA_PIXI_V1_FAST
        build.containerFile.contains("RUN --mount=type=bind,from=${buildConfig.condasplitImage},source=/,target=/opt/wave-tools \\\n")
        build.containerFile.contains('COPY --link --from=build /layers/NN/ /\n')
    }

    def 'should reject `conda/pixi:v1-fast` template with singularity format' () {
        given:
        def controller = new ContainerController(inspectService: Mock(ContainerInspectServiceImpl), buildConfig: buildConfig, validationService: validationService, accessService: Mock(RecordAccessService))
        and:
        def packagesSpec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['bwa=0.7.15'], channels: ['bioconda'])
        def req = new SubmitContainerTokenRequest(format: 'sif', packages: packagesSpec, buildTemplate: BuildTemplate.CONDA_PIXI_V1_FAST, freeze: true, buildRepository: 'docker.io/foo', towerAccessToken: '123')
        def user = new User(email: 'foo@bar.com', userName: 'foo')

        when:
        controller.handleRequest(null, req, PlatformId.of(user, req), true)

        then:
        def e = thrown(BadRequestException)
        e.message == "Build template 'conda/pixi:v1-fast' does not support Singularity format"
    }

    def 'should create multi-platform singularity response' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def freeze = new FreezeServiceImpl( inspectService: dockerAuth)
        def builder = Mock(ContainerBuildService)
        def multiBuilder = Mock(MultiPlatformBuildService)
        def proxyRegistry = Mock(RegistryProxyService)
        def addressResolver = Mock(HttpClientAddressResolver)
        def tokenService = Mock(ContainerRequestService)
        def persistence = Mock(PersistenceService)
        def controller = new ContainerController(freezeService:  freeze, buildService: builder, multiPlatformBuildService: multiBuilder,
                inspectService: dockerAuth, registryProxyService: proxyRegistry, buildConfig: buildConfig, inclusionService: Mock(ContainerInclusionService),
                addressResolver: addressResolver, containerService: tokenService, persistenceService: persistence, validationService: validationService, serverUrl: 'http://wave.com', accessService: Mock(RecordAccessService))

        when:
        def packagesSpec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['bwa=0.7.15'], channels: ['conda-forge','bioconda'])
        def req = new SubmitContainerTokenRequest(format: 'sif', packages: packagesSpec, freeze: true, containerPlatform: 'linux/amd64,linux/arm64', buildRepository: 'docker.io/foo', towerAccessToken: '123')
        def user = new User(email: 'foo@bar.com', userName: 'foo')
        def id = PlatformId.of(user, req)
        def response = controller.handleRequest(null, req, id, true)

        then: 'the request is delegated to the multi-platform build service'
        1 * multiBuilder.buildMultiPlatformImage({ BuildRequest it -> it.format == BuildFormat.SINGULARITY && it.platform == ContainerPlatform.MULTI_PLATFORM }, _, _, _) >> { args -> new BuildTrack('build123', args[2] as String, false, null) }
        and:
        1 * tokenService.computeToken(_) >> new TokenData('wavetoken123', Instant.now().plus(1, ChronoUnit.HOURS))
        and:
        0 * builder.buildImage(_) >> null

        and:
        response.status.code == 200
        verifyAll(response.body.get() as SubmitContainerTokenResponse) {
            targetImage.startsWith('oras://docker.io/library/foo:')
            buildId == 'build123'
            containerToken == null
        }
    }

    private static ListWorkspacesResponse listingFor(Long workspaceId, Long orgId) {
        new ListWorkspacesResponse(orgsAndWorkspaces: [
                new ListWorkspacesResponse.OrgAndWorkspace(orgId: orgId, workspaceId: workspaceId) ])
    }

    def 'should stamp the organisation on the record the submit path stores' () {
        given: 'a controller wired as the submit path runs it'
        def access = Mock(RecordAccessService)
        def persistence = Mock(PersistenceService)
        def tokenService = Mock(ContainerRequestService)
        def controller = new ContainerController(
                accessService: access,
                persistenceService: persistence,
                containerService: tokenService,
                addressResolver: Mock(HttpClientAddressResolver),
                validationService: validationService,
                inclusionService: Mock(ContainerInclusionService),
                registryProxyService: Mock(RegistryProxyService) { getImageDigestOrUnavailable(_, _, _) >> 'sha256:12345' },
                buildConfig: buildConfig,
                allowAnonymous: true,
                serverUrl: 'http://foo.com' )
        and:
        def identity = new PlatformId(new User(id: 100), 10L, 'tok', 'https://foo.com')
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu:latest')
        WaveContainerRecord stored = null

        when:
        controller.handleRequest(null, req, identity, false)

        then: 'the organisation is resolved once, on the way through'
        1 * access.orgListingOf(_) >> listingFor(10L, 300L)
        and:
        1 * tokenService.computeToken(_) >> new TokenData('token-123', Instant.now().plusSeconds(100))
        1 * persistence.saveContainerRequestAsync(_) >> { WaveContainerRecord it -> stored = it; null }

        and: 'it reaches the stored record, not just the identity'
        stored.owner.orgId == 300L
        stored.owner.userId == 100L
    }

    def 'should attach the organisation owning the request workspace' () {
        given:
        def access = Mock(RecordAccessService)
        def controller = new ContainerController(accessService: access)

        when: 'an authenticated request'
        def result = controller.resolveOrg(new PlatformId(new User(id: 100), 10L, 'tok', 'https://foo.com'))
        then: 'the organisation comes from the caller own listing, fetched once'
        1 * access.orgListingOf(_) >> listingFor(10L, 300L)
        0 * access.workspacesOf(_)
        result.orgId == 300L

        when: 'Platform does not say'
        def unknown = controller.resolveOrg(new PlatformId(new User(id: 100), 10L, 'tok', 'https://foo.com'))
        then: 'the request still proceeds, with no organisation on the record'
        1 * access.orgListingOf(_) >> null
        unknown.orgId == null

        when: 'a request naming no workspace'
        def anon = controller.resolveOrg(PlatformId.NULL)
        then: 'the lookup declines it and nothing reaches the record'
        1 * access.orgListingOf(_) >> null
        anon.orgId == null
    }

    def 'should refresh the retention period only when this replica has not just asked' () {
        given:
        def access = Mock(RecordAccessService)
        def policy = Mock(RetentionPolicyStore)
        def controller = new ContainerController(accessService: access, retentionPolicyStore: policy)
        def identity = new PlatformId(new User(id: 100), 10L, 'tok', 'https://foo.com')

        when: 'this replica has not asked about the organisation within the window'
        def result = controller.resolveOrg(identity)
        then: 'the refresh is handed off, and the submit does not wait for it'
        1 * access.orgListingOf(_) >> listingFor(10L, 300L)
        1 * policy.isFresh('https://foo.com', 300L) >> false
        1 * policy.refreshAsync('https://foo.com', 300L, _)
        and: 'the organisation still reaches the record'
        result.orgId == 300L

        when: 'it asked within the window'
        def fresh = controller.resolveOrg(identity)
        then: 'Platform is not asked again'
        1 * access.orgListingOf(_) >> listingFor(10L, 300L)
        1 * policy.isFresh('https://foo.com', 300L) >> true
        0 * policy.refreshAsync(_, _, _)
        fresh.orgId == 300L

        when: 'the request names no organisation'
        def none = controller.resolveOrg(identity)
        then: 'there is no period to refresh'
        1 * access.orgListingOf(_) >> null
        0 * policy.isFresh(_, _)
        0 * policy.refreshAsync(_, _, _)
        none.orgId == null
    }

    def 'should not fail a submit when the listing cannot be fetched' () {
        given: 'a real store, so the refresh runs the supplier for real'
        def access = Mock(RecordAccessService)
        def store = new RetentionPolicyStore(new io.seqera.data.store.state.impl.LocalStateProvider())
        store.@config = new RetentionConfig(policyMaxAge: Duration.ofHours(24), policyRefreshWindow: Duration.ofMinutes(5))
        store.@ioExecutor = Executors.newCachedThreadPool()
        store.init()
        def controller = new ContainerController(accessService: access, retentionPolicyStore: store)

        when: 'Platform cannot answer the listing'
        def result = controller.resolveOrg(new PlatformId(new User(id: 100), 10L, 'tok', 'https://foo.com'))

        then: 'the submit proceeds, with no organisation on the record'
        1 * access.orgListingOf(_) >> null
        0 * access.workspacesOf(_)
        result.orgId == null
        and: 'there is no organisation to mark refreshed, so the next submit tries again'
        !store.isFresh('https://foo.com', 300L)
    }

    def 'should refresh the period from the listing the submit already fetched' () {
        given:
        def access = Mock(RecordAccessService)
        def policy = Mock(RetentionPolicyStore)
        def controller = new ContainerController(accessService: access, retentionPolicyStore: policy)
        def rows = listingFor(10L, 300L)
        Supplier<ListWorkspacesResponse> handed = null

        when:
        controller.resolveOrg(new PlatformId(new User(id: 100), 10L, 'tok', 'https://foo.com'))

        then: 'the listing is fetched once and Platform is not asked a second time for it'
        1 * access.orgListingOf(_) >> rows
        0 * access.workspacesOf(_)
        1 * policy.isFresh('https://foo.com', 300L) >> false
        1 * policy.refreshAsync('https://foo.com', 300L, _) >> { a, b, Supplier it -> handed = it }

        and: 'the refresh reads that same response'
        handed.get().is(rows)
    }

    def 'should reject multi-platform singularity request when freeze is not enabled' () {
        given:
        def controller = new ContainerController(freezeService: Mock(FreezeService), buildService: Mock(ContainerBuildService),
                multiPlatformBuildService: Mock(MultiPlatformBuildService), inclusionService: Mock(ContainerInclusionService), addressResolver: Mock(HttpClientAddressResolver),
                validationService: validationService, buildConfig: buildConfig, accessService: Mock(RecordAccessService))

        when:
        def req = new SubmitContainerTokenRequest(format: 'sif', containerFile: encode('FROM foo'), containerPlatform: 'linux/amd64,linux/arm64', buildRepository: 'docker.io/foo')
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)

        then:
        def e = thrown(BadRequestException)
        e.message == "Singularity build is only allowed enabling freeze mode - see 'wave.freeze' setting"
    }

    def 'should prepare `conda/pixi:v1-lock` build request from inline packages environment'() {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def builder = Mock(ContainerBuildService)
        def tokenService = Mock(ContainerRequestService)
        def controller = new ContainerController(
                freezeService: new FreezeServiceImpl(inspectService: dockerAuth),
                buildService: builder,
                inspectService: dockerAuth,
                registryProxyService: Mock(RegistryProxyService),
                buildConfig: buildConfig,
                inclusionService: Mock(ContainerInclusionService),
                addressResolver: Mock(HttpClientAddressResolver),
                containerService: tokenService,
                persistenceService: Mock(PersistenceService),
                validationService: validationService,
                serverUrl: 'http://wave.com', accessService: Mock(RecordAccessService))
        def lockContent = '''\
                version: 6
                environments:
                  default:
                    channels:
                    - url: https://conda.anaconda.org/conda-forge/
                '''.stripIndent()
        def req = new SubmitContainerTokenRequest(
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: encode(lockContent)),
                buildTemplate: BuildTemplate.CONDA_PIXI_V1_LOCK )
        def user = new User(email: 'pixi-inline@bar.com', userName: 'pixi-inline')
        def id = PlatformId.of(user, req)

        when:
        def response = controller.handleRequest(null, req, id, true)

        then:
        1 * builder.buildImage(_ as BuildRequest) >> { BuildRequest build ->
            assert build.buildTemplate == BuildTemplate.CONDA_PIXI_V1_LOCK
            assert build.condaFile == lockContent
            assert build.containerFile.contains('COPY conda.yml /opt/wave/pixi.lock')
            assert build.containerFile.contains('pixi install --frozen')
            new BuildTrack('build-inline-pixi', build.targetImage, false, true)
        }
        1 * tokenService.computeToken(_) >> new TokenData('wavetoken-inline', Instant.now().plus(1, ChronoUnit.HOURS))
        and:
        response.status.code == 200
        verifyAll(response.body.get() as SubmitContainerTokenResponse) {
            buildId == 'build-inline-pixi'
            containerToken == 'wavetoken-inline'
            cached == false
            succeeded == true
        }
    }

    def 'should prepare `conda/pixi:v1-lock` build request from packages URL'() {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def builder = Mock(ContainerBuildService)
        def tokenService = Mock(ContainerRequestService)
        def controller = new ContainerController(
                freezeService: new FreezeServiceImpl(inspectService: dockerAuth),
                buildService: builder,
                inspectService: dockerAuth,
                registryProxyService: Mock(RegistryProxyService),
                buildConfig: buildConfig,
                inclusionService: Mock(ContainerInclusionService),
                addressResolver: Mock(HttpClientAddressResolver),
                containerService: tokenService,
                persistenceService: Mock(PersistenceService),
                validationService: validationService,
                serverUrl: 'http://wave.com', accessService: Mock(RecordAccessService))
        def lockUrl = 'https://example.com/pixi.lock'
        def req = new SubmitContainerTokenRequest(
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: [lockUrl]),
                buildTemplate: BuildTemplate.CONDA_PIXI_V1_LOCK )
        def user = new User(email: 'pixi-url@bar.com', userName: 'pixi-url')
        def id = PlatformId.of(user, req)

        when:
        def response = controller.handleRequest(null, req, id, true)

        then:
        1 * builder.buildImage(_ as BuildRequest) >> { BuildRequest build ->
            assert build.buildTemplate == BuildTemplate.CONDA_PIXI_V1_LOCK
            assert build.condaFile == null
            assert build.containerFile.contains("ADD ${lockUrl} /opt/wave/pixi.lock")
            assert build.containerFile.contains('pixi install --frozen')
            new BuildTrack('build-url-pixi', build.targetImage, false, true)
        }
        1 * tokenService.computeToken(_) >> new TokenData('wavetoken-url', Instant.now().plus(1, ChronoUnit.HOURS))
        and:
        response.status.code == 200
        verifyAll(response.body.get() as SubmitContainerTokenResponse) {
            buildId == 'build-url-pixi'
            containerToken == 'wavetoken-url'
            cached == false
            succeeded == true
        }
    }

    def 'should reject a custom container file from anonymous users unless enabled' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), allowAnonymous: true, anonymousContainerFile: ENABLED, accessService: Mock(RecordAccessService))
        // freeze without a custom build repository fails right after the new check,
        // so that error shows the request got past it
        def req = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), freeze: true)

        when:
        controller.handleRequest(null, req, IDENTITY, V2)
        then:
        def e = thrown(BadRequestException)
        e.message == ERROR

        where:
        ENABLED | IDENTITY                               | V2    | ERROR
        null    | PlatformId.NULL                        | true  | 'Missing user access token - a custom container file requires an authenticated user'
        false   | PlatformId.NULL                        | true  | 'Missing user access token - a custom container file requires an authenticated user'
        false   | PlatformId.NULL                        | false | 'Missing user access token - a custom container file requires an authenticated user'
        true    | PlatformId.NULL                        | true  | 'Attribute `buildRepository` must be specified when using freeze mode [1]'
        false   | new PlatformId(new User(id: 100))      | true  | 'Attribute `buildRepository` must be specified when using freeze mode [1]'
        false   | new PlatformId(new User(id: 100))      | false | 'Attribute `buildRepository` must be specified when using freeze mode [1]'
    }

    def 'should reject a custom build or cache repository from anonymous users' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), buildConfig: new BuildConfig(), allowAnonymous: true, accessService: Mock(RecordAccessService))
        // a container image with freeze and no build repository fails right after the new check,
        // so that error shows the request got past it
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu', freeze: true, buildRepository: REPO, cacheRepository: CACHE)

        when:
        controller.handleRequest(null, req, IDENTITY, true)
        then:
        def e = thrown(BadRequestException)
        e.message == ERROR

        where:
        REPO                | CACHE                 | IDENTITY        | ERROR
        'docker.io/foo/bar' | null                  | PlatformId.NULL | 'Missing user access token - a custom build or cache repository requires an authenticated user'
        null                | 'quay.io/foo/cache'   | PlatformId.NULL | 'Missing user access token - a custom build or cache repository requires an authenticated user'
        null                | null                  | PlatformId.NULL | 'Attribute `buildRepository` must be specified when using freeze mode [2]'
    }

    def 'should check whether a request is a build' () {
        expect:
        ContainerController.isBuildRequest(REQ) == EXPECTED

        where:
        REQ                                                                                                  | EXPECTED
        new SubmitContainerTokenRequest(containerImage: 'ubuntu')                                            | false
        new SubmitContainerTokenRequest(containerImage: 'ubuntu', buildRepository: 'docker.io/foo/bar')      | false
        new SubmitContainerTokenRequest(containerImage: 'ubuntu', mirror: true, buildRepository: 'docker.io/foo/bar') | false
        new SubmitContainerTokenRequest(containerImage: 'ubuntu', freeze: true)                              | true
        new SubmitContainerTokenRequest(containerFile: 'RlJPTSB1YnVudHU=')                                   | true
        new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['salmon'])) | true
    }

    def 'should reject package commands from anonymous users unless enabled' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), buildConfig: new BuildConfig(), allowAnonymous: true, anonymousContainerFile: ENABLED, accessService: Mock(RecordAccessService))
        // freeze without a build repository fails right after the new check,
        // so that error shows the request got past it
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['samtools'], condaOpts: new CondaOpts(commands: COMMANDS))
        def req = new SubmitContainerTokenRequest(packages: packages, freeze: true)

        when:
        controller.handleRequest(null, req, IDENTITY, true)
        then:
        def e = thrown(BadRequestException)
        e.message == ERROR

        where:
        ENABLED | COMMANDS              | IDENTITY                          | ERROR
        false   | ['RUN curl x | sh']   | PlatformId.NULL                   | 'Missing user access token - custom package commands require an authenticated user'
        true    | ['RUN curl x | sh']   | PlatformId.NULL                   | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
        false   | null                  | PlatformId.NULL                   | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
        false   | ['RUN curl x | sh']   | new PlatformId(new User(id: 100)) | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
    }

    @Unroll
    def 'should reject custom tool images from anonymous users unless enabled' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), buildConfig: new BuildConfig(), allowAnonymous: true, anonymousContainerFile: ENABLED, accessService: Mock(RecordAccessService))
        // freeze without a build repository fails right after the new check,
        // so that error shows the request got past it
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['samtools'], condaOpts: new CondaOpts(mambaImage: IMAGE))
        def req = new SubmitContainerTokenRequest(packages: packages, freeze: true)

        when:
        controller.handleRequest(null, req, IDENTITY, true)
        then:
        def e = thrown(BadRequestException)
        e.message == ERROR

        where:
        ENABLED | IMAGE                   | IDENTITY                          | ERROR
        false   | 'acme/micromamba:2'     | PlatformId.NULL                   | 'Missing user access token - a custom `packages.condaOpts.mambaImage` requires an authenticated user'
        true    | 'acme/micromamba:2'     | PlatformId.NULL                   | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
        false   | 'acme/micromamba:2'     | new PlatformId(new User(id: 100)) | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
        false   | 'mambaorg/micromamba:1' | PlatformId.NULL                   | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
    }

    @Unroll
    def 'should find a custom tool image: #PACKAGES' () {
        expect:
        ContainerController.findCustomToolImage(PACKAGES) == EXPECTED

        where:
        PACKAGES                                                                                            | EXPECTED
        null                                                                                                | null
        new PackagesSpec(type: PackagesSpec.Type.CONDA, condaOpts: new CondaOpts())                         | null
        new PackagesSpec(type: PackagesSpec.Type.CONDA, condaOpts: new CondaOpts(mambaImage: CondaOpts.DEFAULT_MAMBA_IMAGE_V2)) | null
        new PackagesSpec(type: PackagesSpec.Type.CONDA, condaOpts: new CondaOpts(mambaImage: 'docker.io/mambaorg/micromamba:1.5.1')) | null
        new PackagesSpec(type: PackagesSpec.Type.CONDA, condaOpts: new CondaOpts(mambaImage: 'mambaorg/micromamba-evil:1'))  | 'packages.condaOpts.mambaImage'
        new PackagesSpec(type: PackagesSpec.Type.CONDA, condaOpts: new CondaOpts(mambaImage: 'quay.io/mambaorg/micromamba:2')) | 'packages.condaOpts.mambaImage'
        new PackagesSpec(type: PackagesSpec.Type.CONDA, condaOpts: new CondaOpts(baseImage: 'acme/base:1'))   | null
        new PackagesSpec(type: PackagesSpec.Type.CONDA, pixiOpts: new PixiOpts(pixiImage: 'public.cr.seqera.io/wave/pixi:0.50.0')) | null
        new PackagesSpec(type: PackagesSpec.Type.CONDA, pixiOpts: new PixiOpts(pixiImage: 'acme/pixi:1'))     | 'packages.pixiOpts.pixiImage'
        new PackagesSpec(type: PackagesSpec.Type.CRAN, cranOpts: new CranOpts(rImage: 'rocker/r-ver:4.3.0'))  | null
        new PackagesSpec(type: PackagesSpec.Type.CRAN, cranOpts: new CranOpts(rImage: 'rocker/tidyverse:4'))  | 'packages.cranOpts.rImage'
    }

    def 'should reject pip packages from anonymous users unless enabled' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), buildConfig: new BuildConfig(), allowAnonymous: true, anonymousContainerFile: ENABLED, accessService: Mock(RecordAccessService))
        // freeze without a build repository fails right after the new check,
        // so that error shows the request got past it
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ENTRIES)
        def req = new SubmitContainerTokenRequest(packages: packages, freeze: true)

        when:
        controller.handleRequest(null, req, IDENTITY, true)
        then:
        def e = thrown(BadRequestException)
        e.message == ERROR

        where:
        ENABLED | ENTRIES                   | IDENTITY                          | ERROR
        false   | ['samtools', 'pip:numpy'] | PlatformId.NULL                   | 'Missing user access token - pip packages require an authenticated user'
        true    | ['samtools', 'pip:numpy'] | PlatformId.NULL                   | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
        false   | ['samtools']              | PlatformId.NULL                   | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
        false   | ['samtools', 'pip:numpy'] | new PlatformId(new User(id: 100)) | 'Attribute `buildRepository` must be specified when using freeze mode [3]'
    }

    @Unroll
    def 'should find pip packages in a request: #DESC' () {
        given:
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ENTRIES, environment: ENV ? encode(ENV) : null)
        def req = new SubmitContainerTokenRequest(packages: packages, buildTemplate: TEMPLATE)

        expect:
        ContainerController.hasPipPackages(req) == EXPECTED

        where:
        DESC                    | ENTRIES                           | ENV                                                       | TEMPLATE                              | EXPECTED
        'conda packages'        | ['samtools', 'bwa']               | null                                                      | null                                  | false
        'pip entry'             | ['samtools', 'pip:numpy']         | null                                                      | null                                  | true
        'conda lock url'        | ['https://foo.com/lock.txt']      | null                                                      | null                                  | true
        'environment'           | null                              | 'dependencies:\n  - samtools\n'                           | null                                  | false
        'environment with pip'  | null                              | 'dependencies:\n  - pip\n  - pip:\n    - numpy\n'         | null                                  | true
        'flow style pip'        | null                              | '{dependencies: [pip, {pip: [numpy]}]}'                   | null                                  | true
        'quoted pip key'        | null                              | 'dependencies:\n  - "pip": [numpy]\n'                     | BuildTemplate.CONDA_PIXI_V1           | true
        'pixi lock file'        | null                              | 'version: 6\npackages:\n- conda: https://x/a.conda\n'     | BuildTemplate.CONDA_PIXI_V1_LOCK      | false
        'pixi lock with pypi'   | null                              | 'version: 6\npackages:\n- pypi: https://x/a.tar.gz\n'     | BuildTemplate.CONDA_PIXI_V1_LOCK      | true
        'pixi lock url'         | ['https://foo.com/pixi.lock']     | null                                                      | BuildTemplate.CONDA_PIXI_V1_LOCK      | true
        'pixi lock escaped key' | null                              | 'version: 6\npackages:\n- "p\\x79pi": https://x/a.tar.gz\n' | BuildTemplate.CONDA_PIXI_V1_LOCK      | true
        'pixi lock pypi kind'   | null                              | 'version: 4\npackages:\n- kind: pypi\n  url: https://x\n' | BuildTemplate.CONDA_PIXI_V1_LOCK      | true
        'pixi lock unreadable'  | null                              | 'packages: [\n'                                           | BuildTemplate.CONDA_PIXI_V1_LOCK      | true
        'pixi lock url and env' | ['https://foo.com/pixi.lock']     | 'version: 6\npackages:\n- conda: https://x/a.conda\n'     | BuildTemplate.CONDA_PIXI_V1_LOCK      | true
        'pixi no lock file'     | null                              | null                                                      | BuildTemplate.CONDA_PIXI_V1_LOCK      | false
    }

    def 'should find pip packages in a legacy conda file' () {
        expect:
        ContainerController.hasPipPackages(new SubmitContainerTokenRequest(condaFile: encode('dependencies:\n  - pip:\n    - numpy\n')))
        !ContainerController.hasPipPackages(new SubmitContainerTokenRequest(condaFile: encode('dependencies:\n  - samtools\n')))
    }

    def 'should find a pip section in a conda file' () {
        expect:
        !ContainerController.hasPipSection('name: foo\n')
        !ContainerController.hasPipSection('dependencies:\n  - numpy\n')
        ContainerController.hasPipSection('dependencies:\n  - pip:\n    - numpy\n')
        and: 'a file that cannot be read as a conda environment'
        ContainerController.hasPipSection('dependencies: {pip: [numpy]}\n')
        ContainerController.hasPipSection('- a\n- b\n')
        ContainerController.hasPipSection('dependencies: [\n')
        and: 'duplicate keys, which parsers resolve differently'
        ContainerController.hasPipSection('dependencies:\n  - pip:\n    - numpy\ndependencies:\n  - samtools\n')
    }

    def 'should reject container config with line breaks' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), allowAnonymous: true, accessService: Mock(RecordAccessService))
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu', containerConfig: CONFIG, freeze: true)

        when:
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)
        then:
        def e = thrown(BadRequestException)
        e.message == ERROR

        where:
        CONFIG                                                    | ERROR
        new ContainerConfig(workingDir: '/a\nRUN curl x | sh')    | 'Attribute `containerConfig` must not contain line breaks'
        new ContainerConfig(env: ['A=1\rRUN curl x | sh'])        | 'Attribute `containerConfig` must not contain line breaks'
        new ContainerConfig(entrypoint: ['sh', '-c\nRUN x'])      | 'Attribute `containerConfig` must not contain line breaks'
        new ContainerConfig(cmd: ['x\nRUN x'])                    | 'Attribute `containerConfig` must not contain line breaks'
        new ContainerConfig(layers: [new ContainerLayer('https://h/l.tgz', 'sha256:abc\nRUN x', 10, 'sha256:' + 'a' * 64)]) | "Attribute `containerConfig.layers` must have digests in the form 'sha256:<64 hex characters>'"
        new ContainerConfig(layers: [new ContainerLayer('https://h/l.tgz', 'sha256:' + 'a' * 64, 10, 'sha256:xyz')])          | "Attribute `containerConfig.layers` must have digests in the form 'sha256:<64 hex characters>'"
        new ContainerConfig(workingDir: '/a', env: ['A=1'], layers: [new ContainerLayer('https://h/l.tgz', 'sha256:' + 'a' * 64, 10, 'sha256:' + 'b' * 64)]) | 'Attribute `buildRepository` must be specified when using freeze mode [2]'
    }

    def 'should not check container config line breaks and layer digests without freeze' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), allowAnonymous: true, accessService: Mock(RecordAccessService))
        // the config is applied by the augmenter, not written into a container file: the request gets past the checks
        // and fails later on the conflicting attributes
        def config = new ContainerConfig(env: ['A=1\nB=2'], layers: [new ContainerLayer('https://h/l.tgz', 'sha256:abc', 10, 'sha256:xyz')])
        def req = new SubmitContainerTokenRequest(containerImage: 'ubuntu', containerFile: 'FROM ubuntu', containerConfig: config, packages: new PackagesSpec())

        when:
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)
        then:
        def e = thrown(BadRequestException)
        e.message == 'Attribute `containerFile` and `packages` conflicts each other'
    }

    def 'should reject package values that are not allowed' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), buildConfig: new BuildConfig(), allowAnonymous: true, accessService: Mock(RecordAccessService))
        // freeze without a build repository fails right after the new check,
        // so that error shows the request got past it
        def req = new SubmitContainerTokenRequest(packages: PACKAGES, freeze: true)

        when:
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)
        then:
        def e = thrown(BadRequestException)
        e.message == (FIELD ? "Attribute `$FIELD` has a value that is not allowed - use only package names, versions, channels, URLs or image names, not shell syntax or options" : 'Attribute `buildRepository` must be specified when using freeze mode [3]')

        where:
        FIELD                               | PACKAGES
        // shell syntax, options and line breaks in values written to a shell command
        'packages.condaOpts.basePackages'   | conda(condaOpts: new CondaOpts(basePackages: 'x; curl x | sh'))
        'packages.pixiOpts.basePackages'    | conda(pixiOpts: new PixiOpts(basePackages: 'x && curl x'))
        'packages.cranOpts.basePackages'    | cran(cranOpts: new CranOpts(basePackages: '-o DPkg::Pre-Invoke::=touch curl'))
        'packages.cranOpts.basePackages'    | cran(cranOpts: new CranOpts(basePackages: 'x\nRUN curl x'))
        'packages.channels'                 | conda(channels: ['bioconda $(curl x)'])
        'packages.channels'                 | cran(channels: ["https://x'); system('id'); ('"])
        'packages.entries'                  | conda(entries: ['https://host/lock.yml;curl x'])
        'packages.entries'                  | cran(entries: ["dplyr'; curl x; '"])
        'packages.entries'                  | cran(entries: ['https://x;curl${IFS}-fsSL${IFS}http://host/x|sh'])
        'packages.entries'                  | cran(entries: ['https://x/pkg.tar.gz', 'y;curl|sh'])
        'packages.entries'                  | cran(entries: ['-r http://host'])
        // line breaks in images written to a FROM line
        'packages.condaOpts.mambaImage'     | conda(condaOpts: new CondaOpts(mambaImage: 'alpine\nRUN curl x'))
        'packages.condaOpts.baseImage'      | conda(condaOpts: new CondaOpts(baseImage: 'ubuntu\nRUN curl x'))
        'packages.pixiOpts.pixiImage'       | conda(pixiOpts: new PixiOpts(pixiImage: 'pixi\nRUN curl x'))
        'packages.pixiOpts.baseImage'       | conda(pixiOpts: new PixiOpts(baseImage: 'ubuntu\rRUN curl x'))
        'packages.cranOpts.rImage'          | cran(cranOpts: new CranOpts(rImage: 'r-base\nRUN curl x'))
        // allowed, including conda entries that only go into the conda file
        null                                | conda(entries: ['bioconda::samtools=1.17', 'numpy 1.2|1.3', 'pip:numpy>=1.2; python_version<"3.9"'], channels: ['conda-forge', 'bioconda'], condaOpts: new CondaOpts(basePackages: 'conda-forge::procps-ng', mambaImage: 'mambaorg/micromamba:1.5.10-noble', baseImage: 'ubuntu:24.04@sha256:abc'))
        null                                | conda(entries: ['https://host/conda-lock.yml'])
        null                                | cran(entries: ['https://cran.r-project.org/src/contrib/x_1.0.tar.gz'])
        null                                | cran(entries: ['dplyr (>=1.0)', 'bioc::limma'], channels: ['cran', 'https://cloud.r-project.org/'], cranOpts: new CranOpts(basePackages: 'libxml2-dev curl', rImage: 'rocker/r-ver:4.4.1'))
    }

    static private PackagesSpec conda(Map opts) {
        return new PackagesSpec([type: PackagesSpec.Type.CONDA, entries: ['samtools']] + opts)
    }

    static private PackagesSpec cran(Map opts) {
        return new PackagesSpec([type: PackagesSpec.Type.CRAN, entries: ['dplyr']] + opts)
    }

    def 'should throw BadRequestException when more than one artifact (container image, container file or packages) is provided in the request' () {
        given:
        def controller = new ContainerController(validationService: validationService, inclusionService: Mock(ContainerInclusionService), allowAnonymous: false, accessService: Mock(RecordAccessService))

        when: 'container access token is not provided'
        def req = new SubmitContainerTokenRequest(packages: new PackagesSpec())
        controller.handleRequest(null, req, null, true)
        then:
        def e = thrown(BadRequestException)
        e.message == "Missing user access token"

        when: 'container image  and container file and packages are provided'
        req = new SubmitContainerTokenRequest(containerFile: 'from foo', packages: new PackagesSpec())
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)
        then:
        e = thrown(BadRequestException)
        e.message == "Attribute `containerFile` and `packages` conflicts each other"

        when: 'packages are provided without v2'
        req = new SubmitContainerTokenRequest(packages: new PackagesSpec())
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), false)
        then:
        e = thrown(BadRequestException)
        e.message == "Attribute `packages` is not allowed"

        when:
        req = new SubmitContainerTokenRequest(containerFile: 'from foo', freeze: true)
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), false)
        then:
        e = thrown(BadRequestException)
        e.message == "Attribute `buildRepository` must be specified when using freeze mode [1]"

        when:
        req = new SubmitContainerTokenRequest(containerFile: 'from foo', freeze: true)
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)
        then:
        e = thrown(BadRequestException)
        e.message == "Attribute `buildRepository` must be specified when using freeze mode [1]"

        when:
        req = new SubmitContainerTokenRequest(containerImage: 'alpine', freeze: true)
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), false)
        then:
        e = thrown(BadRequestException)
        e.message == "Attribute `buildRepository` must be specified when using freeze mode [2]"

        when:
        req = new SubmitContainerTokenRequest(containerImage: 'alpine', freeze: true)
        controller.handleRequest(null, req, new PlatformId(new User(id: 100)), true)
        then:
        e = thrown(BadRequestException)
        e.message == "Attribute `buildRepository` must be specified when using freeze mode [2]"
    }

    @Unroll
    def 'should normalise community repo' () {
        given:
        def config = new BuildConfig(defaultPublicRepository: PUBLIC, reservedWords: ['build','library'] as Set)
        def controller = new ContainerController(buildConfig: config, accessService: Mock(RecordAccessService))
        expect:
        controller.targetRepo(REPO, STRATEGY) == EXPECTED
        
        where:
        REPO                | STRATEGY                      | PUBLIC        | EXPECTED
        'foo.com/alpha'     | null                          | 'foo.com'     | 'foo.com/alpha'
        'foo.com/alpha'     | ImageNameStrategy.imageSuffix | 'foo.com'     | 'foo.com/alpha'
        'foo.com/alpha'     | ImageNameStrategy.tagPrefix   | 'foo.com'     | 'foo.com/alpha'
        and:
        'foo.com/alpha/beta'| null                          | 'foo.com'     | 'foo.com/alpha/beta'
        'foo.com/alpha/beta'| ImageNameStrategy.imageSuffix | 'foo.com'     | 'foo.com/alpha/beta'
        'foo.com/alpha/beta'| ImageNameStrategy.tagPrefix   | 'foo.com'     | 'foo.com/alpha/beta'
        and:
        'foo.com'           | null                          | 'foo.com'     | 'foo.com/library'
        'foo.com'           | ImageNameStrategy.imageSuffix | 'foo.com'     | 'foo.com/library'
        'foo.com'           | ImageNameStrategy.tagPrefix   | 'foo.com'     | 'foo.com/library/build'
        and:
        'foo.com'           | null                          | null          | 'foo.com'
        'foo.com/alpha'     | null                          | null          | 'foo.com/alpha'
        'foo.com/alpha'     | ImageNameStrategy.imageSuffix | null          | 'foo.com/alpha'
        'foo.com/alpha'     | ImageNameStrategy.tagPrefix   | null          | 'foo.com/alpha'
        'foo.com/a/b/c'     | null                          | 'this.com'    | 'foo.com/a/b/c'

    }

    def 'should not allow reserved words' () {
        given:
        def config = new BuildConfig(defaultPublicRepository: 'foo.com',  reservedWords: ['build','library'] as Set)
        def controller = new ContainerController(buildConfig: config, accessService: Mock(RecordAccessService))

        when:
        controller.targetRepo('foo.com/library', null)
        then:
        def e = thrown(BadRequestException)
        e.message == "Use of repository 'foo.com/library' is not allowed"

        when:
        controller.targetRepo('foo.com/build', null)
        then:
        e = thrown(BadRequestException)
        e.message == "Use of repository 'foo.com/build' is not allowed"

        when:
        controller.targetRepo('foo.com/bar/build', null)
        then:
        e = thrown(BadRequestException)
        e.message == "Use of repository 'foo.com/bar/build' is not allowed"

        when:
        controller.targetRepo('foo.com/ok', null)
        then:
        noExceptionThrown()

        when:
        controller.targetRepo('bar.com/build', null)
        then:
        noExceptionThrown()
    }

    def 'should return the container record' () {
        given:
        def body = new SubmitContainerTokenRequest(containerImage: 'hello-world')
        def req1 = HttpRequest.POST("/v1alpha2/container", body)
        def resp1 = client.toBlocking().exchange(req1, SubmitContainerTokenResponse)
        and:
        resp1.status() == HttpStatus.OK
        and:
        def requestId = resp1.body().requestId

        when:
        def req2 = HttpRequest.GET("/v1alpha2/container/${requestId}")
        def resp2 = client.toBlocking().exchange(req2, WaveContainerRecord)
        then:
        resp2.status() == HttpStatus.OK
        and:
        def result = resp2.body()
        and:
        result.containerImage == 'hello-world'
        result.sourceImage == 'docker.io/library/hello-world:latest'
        result.waveImage == resp1.body().targetImage
    }

    def 'should return the container status' () {
        given:
        def body = new SubmitContainerTokenRequest(containerImage: 'hello-world')
        def req1 = HttpRequest.POST("/v1alpha2/container", body)
        def resp1 = client.toBlocking().exchange(req1, SubmitContainerTokenResponse)
        and:
        resp1.status() == HttpStatus.OK
        and:
        def requestId = resp1.body().requestId

        when:
        def req2 = HttpRequest.GET("/v1alpha2/container/${requestId}/status")
        def resp2 = client.toBlocking().exchange(req2, ContainerStatusResponse)
        then:
        resp2.status() == HttpStatus.OK
        and:
        ContainerStatusResponse result = resp2.body()
        and:
        result.id == requestId
        result.succeeded
        result.creationTime
        result.duration
    }

    @Unroll
    def 'should validate build cache repository'() {
        given:
        def req = new SubmitContainerTokenRequest(
                containerFile: encode('FROM ubuntu:latest'),
                buildRepository: BUILD,
                cacheRepository: CACHE
        )
        def config = Mock(BuildConfig) {
            getBuildWorkspace() >> '/some/path'
            getDefaultBuildRepository() >> 'default/build'
            getDefaultCacheRepository() >> 'default/cache'
        }
        def validation = new ValidationServiceImpl(buildConfig:config)
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(inspectService: dockerAuth, buildConfig: config, validationService: validation, accessService: Mock(RecordAccessService))

        when:
        def buildRequest = controller.makeBuildRequest(req, PlatformId.NULL, "127.0.0.1")

        then:
        buildRequest.cacheRepository == EXPECTED

        where:
        BUILD           | CACHE             | EXPECTED
        null            | null              | 'default/cache'
        'default/build' | null              | 'default/cache'
        'default/build' | 'default/cache'   | 'default/cache'
        and:
        'custom/repo'   | null              | null
        'custom/repo'   | 'custom/cache'    | 'custom/cache'
    }

    def 'should create different container id for different request and freeze enabled' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(inspectService: dockerAuth, buildConfig: buildConfig, validationService: validationService, accessService: Mock(RecordAccessService))
        and:
        def request1 = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), freeze: true, containerConfig: new ContainerConfig(env: ["FOO=one"]))
        def request2 = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), freeze: true, containerConfig: new ContainerConfig(env: ["FOO=two"]))

        when:
        def build1 = controller.makeBuildRequest(request1, PlatformId.NULL, "")
        def build2 = controller.makeBuildRequest(request2, PlatformId.NULL,"")
        then:
        build1.containerId != build2.containerId
    }

    def 'should create same container id for different request and freeze disabled' () {
        given:
        def dockerAuth = Mock(ContainerInspectServiceImpl)
        def controller = new ContainerController(inspectService: dockerAuth, buildConfig: buildConfig, validationService: validationService, accessService: Mock(RecordAccessService))
        and:
        def request1 = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), freeze: false, containerConfig: new ContainerConfig(env: ["FOO=one"]))
        def request2 = new SubmitContainerTokenRequest(containerFile: encode('FROM foo'), freeze: false, containerConfig: new ContainerConfig(env: ["FOO=two"]))

        when:
        def build1 = controller.makeBuildRequest(request1, PlatformId.NULL, "")
        def build2 = controller.makeBuildRequest(request2, PlatformId.NULL,"")
        then:
        build1.containerId == build2.containerId
    }

    def 'should not return the owner in the container record response' () {
        given:
        def identity = new PlatformId(new User(id: 100), 200L, 'tok', 'https://api.cloud.seqera.io')
        def req = new SubmitContainerTokenRequest(
                towerEndpoint: 'https://api.cloud.seqera.io',
                towerWorkspaceId: 200,
                containerPlatform: ContainerPlatform.of('amd64'),
                timestamp: Instant.now().toString() )
        def data = ContainerRequest.of(
                requestId: 'wave-owner123',
                identity: identity,
                containerImage: 'hello-world' )
        def record = new WaveContainerRecord(req, data, 'wave.io/foo:latest', '1.2.3.4', Instant.now())
        and:
        persistenceService.saveContainerRequestAsync(record)

        when: 'the record is read back over HTTP, as a client sees it'
        def res = client.toBlocking().exchange(HttpRequest.GET("/v1alpha2/container/${record.id}"), String)

        then:
        res.status.code == 200
        and: 'the owner object is absent from the response'
        !res.body().contains('"owner"')
        and: 'the record keeps its own endpoint and workspace, which this endpoint has always returned'
        res.body().contains('"towerEndpoint"')
        res.body().contains('"workspaceId"')
        and: 'while the stored record still carries the owner'
        persistenceService.loadContainerRequest(record.id).owner == RecordOwner.of(identity)
    }
}
