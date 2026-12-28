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

import java.nio.file.Path
import java.time.Instant
import java.util.regex.Pattern
import javax.annotation.PostConstruct

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Value
import io.micronaut.core.annotation.Nullable
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Error
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.server.util.HttpClientAddressResolver
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.authentication.AuthorizationException
import io.micronaut.security.rules.SecurityRule
import io.seqera.wave.api.BuildTemplate
import io.seqera.wave.api.ContainerConfig
import io.seqera.wave.api.ContainerLayer
import io.seqera.wave.api.ContainerStatusResponse
import io.seqera.wave.api.ImageNameStrategy
import io.seqera.wave.api.PackagesSpec
import io.seqera.wave.api.ScanMode
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.api.SubmitContainerTokenResponse
import io.seqera.wave.api.Visibility
import io.seqera.wave.config.CondaOpts
import io.seqera.wave.config.CranOpts
import io.seqera.wave.config.PixiOpts
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.configuration.SociConfig
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.core.RegistryProxyService
import io.seqera.wave.exception.BadRequestException
import io.seqera.wave.exception.HttpResponseException
import io.seqera.wave.service.access.AccessRules
import io.seqera.wave.service.access.RecordAccessService
import io.seqera.wave.exception.UnsupportedBuildServiceException
import io.seqera.wave.exception.UnsupportedMirrorServiceException
import io.seqera.wave.exception.NotFoundException
import io.seqera.wave.exception.UnsupportedScanServiceException
import io.seqera.wave.exchange.DescribeWaveContainerResponse
import io.seqera.wave.model.ContainerCoordinates
import io.seqera.wave.ratelimit.AcquireRequest
import io.seqera.wave.ratelimit.RateLimiterService
import io.seqera.wave.service.UserService
import io.seqera.wave.service.builder.BuildRequest
import io.seqera.wave.service.builder.BuildTrack
import io.seqera.wave.service.builder.ContainerBuildService
import io.seqera.wave.service.builder.FreezeService
import io.seqera.wave.service.builder.MultiPlatformBuildService
import io.seqera.wave.service.inclusion.ContainerInclusionService
import io.seqera.wave.service.inspect.ContainerInspectService
import io.seqera.wave.service.mirror.ContainerMirrorService
import io.seqera.wave.service.mirror.MirrorRequest
import io.seqera.wave.service.soci.SociIndexService
import io.seqera.wave.service.soci.SociPushService
import io.seqera.service.pairing.PairingService
import io.seqera.service.pairing.socket.PairingChannel
import io.seqera.wave.service.persistence.PersistenceService
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.retention.RetentionPolicyStore
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.service.request.ContainerRequestService
import io.seqera.wave.service.request.ContainerTokenSigner
import io.seqera.wave.service.request.ContainerStatusService
import io.seqera.wave.service.request.TokenData
import io.seqera.wave.service.scan.ContainerScanService
import io.seqera.wave.core.ChildRefs
import io.seqera.wave.service.validation.ValidationService
import io.seqera.wave.service.validation.ValidationServiceImpl
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.auth.JwtAuth
import io.seqera.wave.tower.auth.JwtAuthStore
import io.seqera.wave.util.CondaHelper
import io.seqera.wave.util.DataTimeUtils
import jakarta.inject.Inject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import static io.micronaut.http.HttpHeaders.WWW_AUTHENTICATE
import static io.seqera.wave.service.builder.BuildFormat.DOCKER
import static io.seqera.wave.service.builder.BuildFormat.SINGULARITY
import static io.seqera.service.pairing.PairingService.TOWER_SERVICE
import static io.seqera.wave.util.ContainerHelper.checkContainerSpec
import static io.seqera.wave.util.ContainerHelper.containerFileDirectives
import static io.seqera.wave.util.ContainerHelper.containerFileBaseImages
import static io.seqera.wave.util.ContainerHelper.containerFileImages
import static io.seqera.wave.util.ContainerHelper.condaFileFromRequest
import static io.seqera.wave.util.ContainerHelper.containerFileFromRequest
import static io.seqera.wave.util.ContainerHelper.decodeBase64OrFail
import static io.seqera.wave.util.ContainerHelper.makeContainerId
import static io.seqera.wave.util.ContainerHelper.makeMultiPlatformContainerId
import static io.seqera.wave.util.ContainerHelper.makeResponseV1
import static io.seqera.wave.util.ContainerHelper.makeResponseV2
import static io.seqera.wave.util.ContainerHelper.makeTargetImage
import static io.seqera.wave.util.ContainerHelper.patchPlatformEndpoint
/**
 * Implement a controller to receive container token requests
 * 
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@CompileStatic
@Controller("/")
@ExecuteOn(TaskExecutors.BLOCKING)
class ContainerController {

    @Inject
    private HttpClientAddressResolver addressResolver

    @Inject
    private ContainerRequestService containerService

    @Inject
    private ContainerTokenSigner tokenSigner = new ContainerTokenSigner((String)null)

    @Inject
    private UserService userService

    @Inject
    private JwtAuthStore jwtAuthStore

    @Inject
    @Value('${wave.capabilities.anonymous-access}')
    private Boolean allowAnonymous

    /**
     * When {@code false} (default) anonymous users cannot submit a custom container file
     * (Dockerfile or Singularity file), because it runs arbitrary code in the build.
     * They can still request existing images and builds from packages.
     */
    @Inject
    @Value('${wave.capabilities.anonymous-container-file:false}')
    private Boolean anonymousContainerFile

    /**
     * When {@code false} the ephemeral-token capability is disabled, i.e. the container pull path
     * (on-the-fly augmentation and pass-through proxying of an existing image) is turned off, and
     * requests must use "freeze" mode to provision a container via an actual image build. Useful for
     * locked-down deployments where Wave must not act as an augmenting/pass-through pull proxy.
     */
    @Inject
    @Value('${wave.capabilities.ephemeral-token:true}')
    private Boolean ephemeralToken

    @Inject
    @Value('${wave.server.url}')
    private String serverUrl

    @Inject
    @Value('${tower.endpoint.url:`https://api.cloud.seqera.io`}')
    private String towerEndpointUrl

    @Inject
    @Nullable
    private BuildConfig buildConfig

    @Inject
    @Nullable
    private ContainerBuildService buildService

    @Inject
    private ContainerInspectService inspectService

    @Inject
    private RegistryProxyService registryProxyService

    @Inject
    private PersistenceService persistenceService

    @Inject
    private ValidationService validationService

    @Inject
    private PairingService pairingService

    @Inject
    private PairingChannel pairingChannel

    @Inject
    private FreezeService freezeService

    @Inject
    private ContainerInclusionService inclusionService

    @Inject
    @Nullable
    private RateLimiterService rateLimiterService

    @Inject
    @Nullable
    private ContainerMirrorService mirrorService

    @Inject
    @Nullable
    private SociConfig sociConfig

    @Inject
    @Nullable
    private SociIndexService sociIndexService

    @Inject
    @Nullable
    private SociPushService sociPushService

    @Inject
    private ContainerStatusService statusService

    @Inject
    private RecordAccessService accessService

    @Nullable
    @Inject
    private RetentionPolicyStore retentionPolicyStore

    @Inject
    @Nullable
    private ContainerScanService scanService

    @Inject
    @Nullable
    private MultiPlatformBuildService multiPlatformBuildService

    @PostConstruct
    private void init() {
        log.info "Wave server url: $serverUrl; allowAnonymous: $allowAnonymous; tower-endpoint-url: $towerEndpointUrl; default-build-repo: ${buildConfig?.defaultBuildRepository}; default-cache-repo: ${buildConfig?.defaultCacheRepository}; default-public-repo: ${buildConfig?.defaultPublicRepository}"
    }

    @Deprecated
    @Post('/container-token')
    @ExecuteOn(TaskExecutors.BLOCKING)
    HttpResponse<SubmitContainerTokenResponse> getToken(HttpRequest httpRequest, @Body SubmitContainerTokenRequest req) {
        return getContainerImpl(httpRequest, req, false)
    }

    @Post('/v1alpha2/container')
    @ExecuteOn(TaskExecutors.BLOCKING)
    HttpResponse<SubmitContainerTokenResponse> getTokenV2(HttpRequest httpRequest, @Body SubmitContainerTokenRequest req) {
        return getContainerImpl(httpRequest, req, true)
    }

    protected HttpResponse<SubmitContainerTokenResponse> getContainerImpl(HttpRequest httpRequest, SubmitContainerTokenRequest req, boolean v2) {
        // patch platform endpoint
        req.towerEndpoint = patchPlatformEndpoint(req.towerEndpoint)

        // validate request
        validateContainerRequest(req)
        validateMirrorRequest(req, v2)

        // this is needed for backward compatibility with old clients
        if( !req.towerEndpoint ) {
            req.towerEndpoint = towerEndpointUrl
        }

        // anonymous access
        if( !req.towerAccessToken ) {
            return handleRequest(httpRequest, req, PlatformId.NULL, v2)
        }

        // first check if the service is registered
        final registration = pairingService.getPairingRecord(TOWER_SERVICE, req.towerEndpoint)
        if( !registration )
            throw new BadRequestException("Missing pairing record for Tower endpoint '$req.towerEndpoint'")

        // store the jwt record only the very first time to avoid
        // overriding a newer jwt token that may have refreshed
        final auth = JwtAuth.of(req)
        if( auth.refresh )
            jwtAuthStore.storeIfAbsent(auth)

        // find out the user associated with the specified tower access token
        final user = userService.getUserByAccessToken(registration.endpoint, auth)
        return handleRequest(httpRequest, req, PlatformId.of(user,req), v2)
    }

    static protected boolean hasPackageCommands(PackagesSpec packages) {
        return packages?.condaOpts?.commands || packages?.pixiOpts?.commands || packages?.cranOpts?.commands
    }

    /**
     * Find a tool image of a packages build, the image the packages are installed in, that is not in the
     * repository of Wave's default for it. Any tag of the default repository is accepted: clients send the default
     * of their own version, and only its publisher can push to that repository. The base image is not a tool
     * image: the build only copies the installed packages into it.
     *
     * @param packages The packages of the request
     * @return The name of the first attribute with a custom tool image, or {@code null} when there is none
     */
    static protected String findCustomToolImage(PackagesSpec packages) {
        final checks = [
                ['packages.condaOpts.mambaImage', packages?.condaOpts?.mambaImage, [CondaOpts.DEFAULT_MAMBA_IMAGE, CondaOpts.DEFAULT_MAMBA_IMAGE_V2]],
                ['packages.pixiOpts.pixiImage', packages?.pixiOpts?.pixiImage, [PixiOpts.DEFAULT_PIXI_IMAGE, PixiOpts.DEFAULT_PIXI_LOCK_IMAGE]],
                ['packages.cranOpts.rImage', packages?.cranOpts?.rImage, [CranOpts.DEFAULT_R_IMAGE]] ]
        for( List it : checks ) {
            final image = it[1] as String
            final repo = repositoryOf(image)
            if( image && (repo==null || !(it[2] as List<String>).any(d -> repositoryOf(d)==repo)) )
                return it[0] as String
        }
        return null
    }

    /**
     * @return The repository of an image, with the registry host in its canonical form e.g.
     *      {@code docker.io/mambaorg/micromamba}, or {@code null} when it's empty or cannot be parsed
     */
    static private String repositoryOf(String image) {
        try {
            final coords = image ? ContainerCoordinates.parse(image) : null
            return coords ? ContainerCoordinates.normalizeHost(coords.registry) + '/' + coords.image : null
        }
        catch (IllegalArgumentException e) {
            return null
        }
    }

    /**
     * Whether a request installs pip or PyPI packages, which can run code at install: a pip section in the conda
     * file, or PyPI entries in a pixi lock file. A lock file given by URL can't be read, and the build uses it in
     * place of any inline file, nor can a file that doesn't parse, so they count as having them.
     *
     * @param req The container request
     * @return {@code true} when the request may install pip or PyPI packages
     */
    static protected boolean hasPipPackages(SubmitContainerTokenRequest req) {
        // micromamba installs the pip section of an environment file given by URL too
        if( req.packages?.type == PackagesSpec.Type.CONDA && CondaHelper.tryGetLockFile(req.packages.entries) )
            return true
        if( req.packages?.type == PackagesSpec.Type.CONDA && req.buildTemplate == BuildTemplate.CONDA_PIXI_V1_LOCK ) {
            // without a lock file the build fails with its own error
            final lock = condaFileFromRequest(req)
            return lock!=null && hasPypiEntry(lock)
        }
        final conda = condaFileFromRequest(req)
        return conda ? hasPipSection(conda) : false
    }

    /**
     * @param lockFile A pixi lock file
     * @return Whether it has a PyPI package: a {@code pypi} key, or a {@code pypi} value e.g. {@code kind: pypi} of
     *      older formats, anywhere in the file once parsed, so that a quoted or escaped key is read as pixi reads it.
     *      A file that doesn't parse counts as having one
     */
    static protected boolean hasPypiEntry(String lockFile) {
        try {
            return hasPypi0(loadYaml(lockFile))
        }
        catch (Exception e) {
            return true
        }
    }

    static private boolean hasPypi0(Object value) {
        if( value instanceof Map ) {
            for( Map.Entry entry : (value as Map).entrySet() ) {
                if( String.valueOf(entry.key).toLowerCase()=='pypi' || hasPypi0(entry.value) )
                    return true
            }
            return false
        }
        if( value instanceof Collection ) {
            for( Object it : (value as Collection) ) {
                if( hasPypi0(it) )
                    return true
            }
            return false
        }
        return value instanceof CharSequence && value.toString().toLowerCase()=='pypi'
    }

    /**
     * Parse a YAML file refusing duplicate keys: parsers differ on which one they keep, so a file the build uses
     * verbatim, i.e. an inline pixi lock file or the legacy {@code condaFile}, could be read differently by the build
     */
    static private Object loadYaml(String content) {
        final opts = new LoaderOptions()
        opts.setAllowDuplicateKeys(false)
        return new Yaml(opts).load(content)
    }

    /**
     * @param condaFile A conda environment file
     * @return Whether its dependencies hold a map, i.e. a {@code pip:} section, the only map conda accepts there.
     *      A file that can't be read as a conda environment counts as having one: only a file used verbatim gets
     *      here unparsed, since {@code packages.environment} is parsed when it's turned into the conda file
     */
    static protected boolean hasPipSection(String condaFile) {
        final Object yaml
        try {
            yaml = loadYaml(condaFile)
        }
        catch (Exception e) {
            return true
        }
        if( yaml == null )
            return false
        if( !(yaml instanceof Map) )
            return true
        final deps = (yaml as Map).get('dependencies')
        if( deps == null )
            return false
        return !(deps instanceof List) || (deps as List).any(it -> !(it instanceof CharSequence))
    }

    /*
     * The package values that reach the generated container file are checked against an allowlist for
     * the place they are written to, so they cannot add a shell command, a tool option or an instruction
     */

    // a word written unquoted into a shell command e.g. base packages, conda channels, a lock file URL:
    // no shell syntax, and no leading '-' that the tool would take as an option
    static final private Pattern SHELL_WORD = Pattern.compile('^[A-Za-z0-9._:/=@+*!,~%?\\[\\]][A-Za-z0-9._:/=@+*!,~%?\\[\\]-]*$')

    // a CRAN package written in single quotes: no quote, backslash or leading '-'
    static final private Pattern CRAN_PACKAGE = Pattern.compile('^[^\\s\'\\\\-][^\\s\'\\\\]*$')

    // a CRAN repository written in an R string inside a double-quoted shell argument
    static final private Pattern CRAN_REPOSITORY = Pattern.compile('^[A-Za-z0-9._:/=@+~%?&,-]+$')

    // an image written in a FROM line
    static final private Pattern IMAGE_NAME = Pattern.compile('^[A-Za-z0-9._:/@-]+$')

    static final private Pattern LAYER_DIGEST = Pattern.compile('^sha256:[0-9a-f]{64}$')

    /*
     * The base64 size of the largest YAML file the parser reads, 3 MiB: a larger `packages.environment`
     * can't be checked for pip packages, nor turned into a conda file
     */
    static final private int MAX_ENVIRONMENT_SIZE = 4 * 1024 * 1024

    /**
     * @return The name of the first package attribute with a value not allowed, or {@code null} when there is none
     */
    static protected String findInvalidPackageValue(PackagesSpec packages) {
        if( !packages )
            return null
        final cran = packages.type == PackagesSpec.Type.CRAN
        // conda and pixi entries go into a conda file, except a lock file URL
        final entries = cran
                ? words(packages.entries)
                : packages.entries?.findAll(it -> it?.startsWith('http://') || it?.startsWith('https://'))
        // CRAN entries starting with a URL are written unquoted in the install command
        final joined = packages.entries?.join(' ')
        final cranUrl = cran && joined && (joined.startsWith('http://') || joined.startsWith('https://'))
        final checks = [
                ['packages.entries', entries, cran && !cranUrl ? CRAN_PACKAGE : SHELL_WORD],
                ['packages.channels', packages.channels, cran ? CRAN_REPOSITORY : SHELL_WORD],
                ['packages.condaOpts.basePackages', words([packages.condaOpts?.basePackages]), SHELL_WORD],
                ['packages.pixiOpts.basePackages', words([packages.pixiOpts?.basePackages]), SHELL_WORD],
                ['packages.cranOpts.basePackages', words([packages.cranOpts?.basePackages]), SHELL_WORD],
                ['packages.condaOpts.mambaImage', [packages.condaOpts?.mambaImage], IMAGE_NAME],
                ['packages.condaOpts.baseImage', [packages.condaOpts?.baseImage], IMAGE_NAME],
                ['packages.pixiOpts.pixiImage', [packages.pixiOpts?.pixiImage], IMAGE_NAME],
                ['packages.pixiOpts.baseImage', [packages.pixiOpts?.baseImage], IMAGE_NAME],
                ['packages.cranOpts.rImage', [packages.cranOpts?.rImage], IMAGE_NAME] ]
        for( List it : checks ) {
            final values = it[1] as List<String>
            final pattern = it[2] as Pattern
            if( values?.any(v -> v!=null && !pattern.matcher(v).matches()) )
                return it[0] as String
        }
        return null
    }

    static private List<String> words(List<String> values) {
        final result = new ArrayList<String>()
        for( String it : values ) {
            // split on spaces only: a word holding a line break is rejected by every pattern
            if( it!=null )
                result.addAll(it.split(/[ \t]+/).findAll(w -> w))
        }
        return result
    }

    static protected boolean hasLineBreak(ContainerConfig config) {
        if( !config )
            return false
        final values = [config.workingDir] + (config.env ?: []) + (config.entrypoint ?: []) + (config.cmd ?: [])
        return values.any(it -> it && (it.contains('\n') || it.contains('\r')))
    }

    static protected boolean hasInvalidLayerDigest(ContainerConfig config) {
        return config?.layers?.any(it -> (it.gzipDigest!=null && !LAYER_DIGEST.matcher(it.gzipDigest).matches())
                || (it.tarDigest!=null && !LAYER_DIGEST.matcher(it.tarDigest).matches()))
    }

    /**
     * @return Whether the request builds an image, so it uses its build and cache repositories. A plain pull
     *      ignores them. A mirror isn't included: it already requires an authenticated request
     */
    static protected boolean isBuildRequest(SubmitContainerTokenRequest req) {
        return req.containerFile || req.packages || req.freeze
    }

    protected HttpResponse<SubmitContainerTokenResponse> handleRequest(HttpRequest httpRequest, SubmitContainerTokenRequest req, PlatformId identity, boolean v2) {
        if( !identity && !allowAnonymous )
            throw new BadRequestException("Missing user access token")
        // checked before packages are turned into a container file below,
        // so only a container file sent by the caller is rejected
        if( !identity && req.containerFile && !anonymousContainerFile )
            throw new BadRequestException("Missing user access token - a custom container file requires an authenticated user")
        // an anonymous request gets no credentials for a registry other than Wave's own, so it couldn't push there
        if( !identity && isBuildRequest(req) && (validationService.isCustomRepo(req.buildRepository) || validationService.isCustomRepo(req.cacheRepository)) )
            throw new BadRequestException("Missing user access token - a custom build or cache repository requires an authenticated user")
        // package commands are added verbatim to the generated container file, i.e. like a custom one
        if( !identity && hasPackageCommands(req.packages) && !anonymousContainerFile )
            throw new BadRequestException("Missing user access token - custom package commands require an authenticated user")
        // in freeze mode the container config is written into the container file: a line break would add an instruction
        if( req.freeze && hasLineBreak(req.containerConfig) )
            throw new BadRequestException("Attribute `containerConfig` must not contain line breaks")
        // in freeze mode the layer digest is written into an ADD instruction and used as a build context path
        if( req.freeze && hasInvalidLayerDigest(req.containerConfig) )
            throw new BadRequestException("Attribute `containerConfig.layers` must have digests in the form 'sha256:<64 hex characters>'")
        // package values are written into the generated container file: only package names, versions, channels, URLs and images are allowed
        final invalidField = findInvalidPackageValue(req.packages)
        if( invalidField )
            throw new BadRequestException("Attribute `$invalidField` has a value that is not allowed - use only package names, versions, channels, URLs or image names, not shell syntax or options")
        // the package install runs inside the tool image, so a custom one is code chosen by the caller
        final toolImage = !identity && !anonymousContainerFile ? findCustomToolImage(req.packages) : null
        if( toolImage )
            throw new BadRequestException("Missing user access token - a custom `$toolImage` requires an authenticated user")
        if( v2 && req.containerFile && req.packages )
            throw new BadRequestException("Attribute `containerFile` and `packages` conflicts each other")
        if( v2 && req.condaFile )
            throw new BadRequestException("Attribute `condaFile` is deprecated - use `packages` instead")
        if( !v2 && req.packages )
            throw new BadRequestException("Attribute `packages` is not allowed")
        if( !v2 && req.nameStrategy )
            throw new BadRequestException("Attribute `nameStrategy` is not allowed by legacy container endpoint")
        // pip and PyPI packages can run code at install, i.e. like a custom container file
        if( !identity && hasPipPackages(req) && !anonymousContainerFile )
            throw new BadRequestException("Missing user access token - pip packages require an authenticated user")

        // prevent the use of container file and freeze without a custom build repository
        if( req.containerFile && req.freeze && !validationService.isCustomRepo(req.buildRepository) && (!v2 || (v2 && !req.packages)))
            throw new BadRequestException("Attribute `buildRepository` must be specified when using freeze mode [1]")

        // prevent the use of container image and freeze without a custom build repository
        if( req.containerImage && req.freeze && !validationService.isCustomRepo(req.buildRepository) )
            throw new BadRequestException("Attribute `buildRepository` must be specified when using freeze mode [2]")

        if( v2 && req.packages && req.freeze && !validationService.isCustomRepo(req.buildRepository) && !buildConfig.defaultPublicRepository )
            throw new BadRequestException("Attribute `buildRepository` must be specified when using freeze mode [3]")

        if( v2 && req.packages ) {
            // generate the container file required to assemble the container
            final generated = containerFileFromRequest(req, buildConfig?.condasplitImage)
            req = req.copyWith(containerFile: generated.bytes.encodeBase64().toString())
        }
        // make sure container platform is defined
        if( !req.containerPlatform )
            req.containerPlatform = ContainerPlatform.DEFAULT.toString()

        // multi-platform validation
        final parsedPlatform = ContainerPlatform.of(req.containerPlatform)
        if( parsedPlatform.isMultiArch() ) {
            if( parsedPlatform != ContainerPlatform.MULTI_PLATFORM )
                throw new BadRequestException("Only linux/amd64,linux/arm64 multi-platform combination is currently supported")
            if( !req.containerFile && !req.packages )
                throw new BadRequestException("Multi-platform builds require either 'containerFile' or 'packages' attribute")
            if( !multiPlatformBuildService )
                throw new UnsupportedBuildServiceException()
        }

        final ip = addressResolver.resolve(httpRequest)
        // check the rate limit before continuing
        if( rateLimiterService )
            rateLimiterService.acquirePull(new AcquireRequest(identity.userEmail, ip))
        // after the shape checks and the rate limit; a request refused later - in makeRequestData
        // or in checkWorkspaceAccess - still costs this lookup, because both need the identity
        identity = resolveOrg(identity)
        // create request data
        final data = makeRequestData(req, identity, ip)
        final token = containerService.computeToken(data)
        final target = targetImage(token.value, data.coordinates())
        final resp = v2
                        ? makeResponseV2(data, token, target)
                        : makeResponseV1(data, token, target)
        // persist request
        storeContainerRequest0(req, data, token, target, ip)
        scanService?.scanOnRequest(data)
        // index the container layers ahead of the pull
        if( data.soci && data.isContainer() && !data.dryRun )
            sociIndexService?.requestIndex(data.containerImage, data.platform, identity)
        // log the response
        log.debug "New container request fulfilled - token=$token.value; expiration=$token.expiration; container=$data.containerImage; build=$resp.buildId; identity=$identity"
        // return response
        return HttpResponse.ok(resp)
    }

    protected void storeContainerRequest0(SubmitContainerTokenRequest req, ContainerRequest data, TokenData token, String target, String ip) {
        try {
            final recrd = new WaveContainerRecord(req, data, target, ip, token.expiration)
            persistenceService.saveContainerRequestAsync(recrd)
        }
        catch (Throwable e) {
            log.error("Unable to store container request with token: ${token}", e)
        }
    }

    protected String targetRepo(String repo, ImageNameStrategy strategy) {
        assert repo, 'Missing default public repository setting'
        // ignore everything that's not a public (community) repo
        if( !buildConfig.defaultPublicRepository )
            return repo
        if( !buildConfig.isCommunityRepo(repo) )
            return repo

        // check if the repository does use any reserved word
        final parts = repo.tokenize('/')
        if( parts.size()>1 && buildConfig?.reservedWords ) {
            for( String it : parts[1..-1] ) {
                if( buildConfig.reservedWords.contains(it) )
                    throw new BadRequestException("Use of repository '$repo' is not allowed")
            }
        }

        // the repository is fully qualified use as it is
        if( parts.size()>1 ) {
            return repo
        }

        else {
            // consider strategy==null the same as 'imageSuffix' considering this is only going to be applied
            // to community registry which only allows build with Packages spec
            return repo + (strategy==null || strategy==ImageNameStrategy.imageSuffix ? '/library' : '/library/build')
        }
    }

    /**
     * The visibility a record is actually created with. {@code private} is honoured only when the
     * request has an owner and does not target the community repository. Anything else is public
     * silently, never an error: an anonymous {@code private} is ignored so no released client breaks.
     */
    protected String resolveVisibility(SubmitContainerTokenRequest req, PlatformId identity, String buildRepository) {
        final honoured = Visibility.isPrivate(req.visibility)
                && RecordOwner.of(identity) != null
                && !buildConfig?.isCommunityRepo(buildRepository)
        return honoured ? Visibility.PRIVATE : Visibility.PUBLIC
    }

    /**
     * Attach the organisation owning the workspace the request names, and record the retention
     * period Platform reports for every organisation the caller belongs to.
     *
     * The organisation can only be resolved while the caller's token is in hand, so it is settled
     * here and stored on the record. Platform being unreachable leaves it null - a blip must not
     * fail the request, and a record without an organisation is simply never removed.
     */
    protected PlatformId resolveOrg(PlatformId identity) {
        // the caller's own listing, so a caller who does not belong to the workspace they name
        // stamps no organisation on their record. Null for a request naming none, which is never
        // asked about
        final listing = accessService.orgListingOf(identity)
        final orgId = listing?.orgIdOf(identity.workspaceId)
        // the periods are refreshed from that same listing - one fetch per submit - and only when
        // retention is on and this replica has not asked about this organisation within the refresh
        // window. The refresh runs off the request path, so the submit never waits for it
        if( orgId != null && retentionPolicyStore && !retentionPolicyStore.isFresh(identity.towerEndpoint, orgId) )
            retentionPolicyStore.refreshAsync(identity.towerEndpoint, orgId, () -> listing)
        return identity.withOrgId(orgId)
    }

    /**
     * A private request must belong to the workspace it names, so one tenant cannot stamp a
     * record onto another's.
     */
    protected void checkWorkspaceAccess(PlatformId identity, String visibility) {
        // a public record's owner gates nothing
        if( !Visibility.isPrivate(visibility) )
            return
        final decision = accessService.memberOf(identity)
        if( decision != RecordAccessService.Decision.ALLOW )
            throw new HttpResponseException(decision.status, AccessRules.refusal(decision, identity))
    }

    BuildRequest makeBuildRequest(SubmitContainerTokenRequest req, PlatformId identity, String ip) {
        if( !buildConfig )
            throw new UnsupportedBuildServiceException()
        if( !req.containerFile )
            throw new BadRequestException("Missing dockerfile content")
        if( !buildConfig.defaultBuildRepository )
            throw new BadRequestException("Missing build repository attribute")
        if( !req.buildTemplate )
            req.buildTemplate = BuildTemplate.defaultTemplate(req.packages)

        final containerSpec = decodeBase64OrFail(req.containerFile, 'containerFile')
        final condaContent = condaFileFromRequest(req)
        final format = req.formatSingularity() ? SINGULARITY : DOCKER
        final platform = ContainerPlatform.parseOrDefault(req.containerPlatform)
        // before the credentials lookup below, which reads the registry of each image in the file
        checkContainerFileImages(containerSpec, format==SINGULARITY, platform.toString())
        final buildRepository = targetRepo( req.buildRepository ?: (req.freeze && buildConfig.defaultPublicRepository
                ? buildConfig.defaultPublicRepository
                : buildConfig.defaultBuildRepository), req.nameStrategy)
        final cacheRepository = !validationService.isCustomRepo(req.buildRepository)
                ? (req.cacheRepository ?: buildConfig.defaultCacheRepository)
                : req.cacheRepository   // use custom cache repo, when is a custom build repo
        final configJson = inspectService.credentialsConfigJson(containerSpec, buildRepository, cacheRepository, identity)
        /**
         * Use the container config for build purposes only when "freeze" is enabled.
         * For non-freeze requests, it's applied during the argumentation phase.
         * See also {@link io.seqera.wave.core.ContainerAugmenter#resolve(io.seqera.wave.core.RoutePath, java.util.Map)}
         */
        final containerConfig = req.freeze ? req.containerConfig : null
        final offset = DataTimeUtils.offsetId(req.timestamp)
        // use 'imageSuffix' strategy by default for public repo images
        final nameStrategy = req.nameStrategy==null
                && buildRepository
                && buildConfig.isCommunityRepo(buildRepository) ? ImageNameStrategy.imageSuffix : req.nameStrategy

        checkContainerSpec(containerSpec)

        // create a unique digest to identify the build req
        // resolved before the id: a private build hashes its tenant, so the two cannot disagree
        final visibility = resolveVisibility(req, identity, buildRepository)
        checkWorkspaceAccess(identity, visibility)
        final tenant = RecordOwner.tenantOf(identity, visibility)
        final containerId = makeContainerId(containerSpec, condaContent, platform, buildRepository, req.buildContext, containerConfig, tenant)
        final targetImage = makeTargetImage(format, buildRepository, containerId, condaContent, nameStrategy)
        final maxDuration = buildConfig.buildMaxDuration(req)
        // default to async scan for build req for backward compatibility
        final scanMode = req.scanMode!=null ? req.scanMode : ScanMode.async
        // digest is not needed for builds, because they use a unique checksum in the container name
        final scanId = scanService?.getScanId(targetImage, null, scanMode, req.format, tenant)

        return new BuildRequest(
                containerId,
                containerSpec,
                condaContent,
                Path.of(buildConfig.buildWorkspace),
                targetImage,
                identity,
                platform,
                cacheRepository,
                ip,
                configJson,
                offset,
                containerConfig,
                scanId,
                req.buildContext,
                format,
                maxDuration,
                req.buildCompression,
                req.buildTemplate,
                false,          // noEmail
                visibility
        )
    }

    protected ChildRefs makeChildScanIds(BuildRequest build, SubmitContainerTokenRequest req) {
        if( !scanService || !build.platform.isMultiArch() )
            return null
        final multiPlatform = build.platform
        final scanMode = req.scanMode!=null ? req.scanMode : ScanMode.async
        final tenant = RecordOwner.tenantOf(build.identity, build.visibility)
        final scanIdByPlatform = new LinkedHashMap<String, String>()
        for( ContainerPlatform.Platform p : multiPlatform.platforms ) {
            final platform = p.toString()
            final id = scanService.getScanId("${build.targetImage}#${platform}", null, scanMode, req.format, tenant)
            if( id )
                scanIdByPlatform.put(id, platform)
        }
        return ChildRefs.of(scanIdByPlatform)
    }

    protected BuildTrack checkBuild(BuildRequest build, boolean dryRun) {
        final digest = registryProxyService.getImageDigestOrUnavailable(build.targetImage, build.identity)
        // check for dry-run execution
        if( dryRun ) {
            log.debug "== Dry-run build request: $build"
            final dryId = build.containerId +  BuildRequest.SEP + '0'
            final cached = digest!=null
            return new BuildTrack(dryId, build.targetImage, cached, true)
        }
        // check for existing image
        if( digest ) {
            log.debug "== Found cached build for request: $build"
            final cache = persistenceService.loadBuildSucceed(build.targetImage, digest)
            return new BuildTrack(cache?.buildId, build.targetImage, true, true)
        }
        else {
            checkBaseImageTriggers(build)
            return buildService.buildImage(build)
        }
    }

    protected BuildTrack checkMultiPlatformBuild(BuildRequest templateBuild, SubmitContainerTokenRequest req, PlatformId identity, boolean dryRun) {
        final containerSpec = templateBuild.containerFile
        final condaContent = templateBuild.condaFile
        final buildRepository = ContainerCoordinates.parse(templateBuild.targetImage).repository

        // compute multi-platform container ID and target image. The template already carries the
        // resolved visibility, so the parent id scopes to the same tenant as its child builds
        final tenant = RecordOwner.tenantOf(identity, templateBuild.visibility)
        final containerId = makeMultiPlatformContainerId(containerSpec, condaContent, buildRepository, req.buildContext, req.freeze ? req.containerConfig : null, tenant)
        final targetImage = makeTargetImage(templateBuild.format, buildRepository, containerId, condaContent, req.nameStrategy)

        // check for dry-run execution
        if( dryRun ) {
            log.debug "== Dry-run multi-platform build request for $targetImage"
            final dryId = containerId + BuildRequest.SEP + '0'
            final digest = registryProxyService.getImageDigestOrUnavailable(targetImage, identity)
            return new BuildTrack(dryId, targetImage, digest!=null, true)
        }

        // check if the multi-platform image already exists
        if( !buildConfig.skipCache ) {
            final digest = registryProxyService.getImageDigestOrUnavailable(targetImage, identity)
            if( digest ) {
                log.debug "== Found cached multi-platform build for $targetImage"
                final cache = persistenceService.loadBuildSucceed(targetImage, digest)
                return new BuildTrack(cache?.buildId, targetImage, true, true)
            }
        }

        // delegate to multi-platform build service
        checkBaseImageTriggers(templateBuild)
        return multiPlatformBuildService.buildMultiPlatformImage(templateBuild, containerId, targetImage, identity)
    }

    /**
     * BuildKit runs the ONBUILD triggers of a base image, and a trigger can read any image with the build
     * credentials without the container file naming it, see {@link #checkContainerFileImages}. So a build may not
     * start from an image that has any. Checked only before a build is launched, so a cached build costs no
     * registry request.
     *
     * @param build The build request
     * @throws BadRequestException When a base image has ONBUILD triggers, or its config cannot be read
     */
    protected void checkBaseImageTriggers(BuildRequest build) {
        // Singularity doesn't run ONBUILD triggers
        if( build.format == SINGULARITY )
            return
        final checked = new HashSet<List<String>>()
        // the file is read once per target platform: the platform arguments, e.g. in '--platform=$TARGETPLATFORM'
        // or in the image name, take the value of each platform, as in the build of that platform
        for( ContainerPlatform.Platform target : build.platform.platforms ) {
            for( List<String> base : containerFileBaseImages(build.containerFile, target.toString()) ) {
                final image = base[0]
                final flag = base[1]
                // a --platform flag that couldn't be read is rejected: the image would be checked for the wrong platform
                if( flag!=null && UNREAD_IMAGE.matcher(flag).find() )
                    throw new BadRequestException("Container file not allowed - the platform of image '$image' cannot be read - offending value: '$flag'")
                final platform = flag ?: target.toString()
                if( checked.add([image, platform]) && baseImageTriggers(image, platform, build.identity) )
                    throw new BadRequestException("Container image '$image' not allowed - an image with ONBUILD instructions cannot be used as a base image")
            }
        }
    }

    /**
     * @return The ONBUILD triggers of the image config for the given platform
     * @throws BadRequestException When the config cannot be read: fail closed, the build would read it
     */
    protected List<String> baseImageTriggers(String image, String platform, PlatformId identity) {
        try {
            return inspectService.containerSpec(image, platform, identity)?.config?.config?.onBuild ?: List.<String>of()
        }
        catch (BadRequestException e) {
            throw e
        }
        catch (Exception e) {
            log.debug "Unable to read the config of base image '$image' for platform '$platform' - cause: ${e.message}"
            throw new BadRequestException("Unable to read the config of container image '$image' for platform '$platform'")
        }
    }

    protected String getContainerDigest(String containerImage, PlatformId identity) {
        containerImage
                ? registryProxyService.getImageDigestOrUnavailable(containerImage, identity, true)
                : null
    }

    ContainerRequest makeRequestData(SubmitContainerTokenRequest req, PlatformId identity, String ip) {
        if( !req.containerImage && !req.containerFile )
            throw new BadRequestException("Specify either 'containerImage' or 'containerFile' attribute")
        if( req.containerImage && req.containerFile )
            throw new BadRequestException("Attributes 'containerImage' and 'containerFile' cannot be used in the same request")
        if( req.containerImage?.contains('@sha256:') && req.containerConfig && !req.freeze )
            throw new BadRequestException("Container requests made using a SHA256 as tag does not support the 'containerConfig' attribute")
        if( req.formatSingularity() && !req.freeze )
            throw new BadRequestException("Singularity build is only allowed enabling freeze mode - see 'wave.freeze' setting")
        if( req.scanMode && !scanService )
            throw new UnsupportedScanServiceException()
        if( req.soci && !sociConfig )
            throw new BadRequestException("SOCI index is not enabled in this Wave deployment - see 'wave.soci.enabled' setting")
        if( req.soci && req.formatSingularity() )
            throw new BadRequestException("Singularity format does not support the 'soci' attribute")
        if( req.soci && req.containerImage?.contains('@sha256:') && !req.freeze && !req.mirror )
            throw new BadRequestException("Container requests made using a SHA256 as tag does not support the 'soci' attribute")

        // expand inclusions
        inclusionService.addContainerInclusions(req, identity)

        // when 'freeze' is enabled, rewrite the request so that the container configuration specified
        // in the request is included in the build container file instead of being processed via the augmentation process
        if( req.freeze ) {
            req = freezeService.freezeBuildRequest(req, identity)
        }

        final digest = getContainerDigest(req.containerImage, identity)
        if( !digest && req.containerImage ) {
            // the probe above asks Platform for the named workspace's registry credentials, so a
            // caller who is not a member of it fails here rather than at the membership check in
            // the branches below - report that refusal instead of the image being unreachable
            checkWorkspaceAccess(identity, resolveVisibility(req, identity, null))
            throw new BadRequestException("Container image '${req.containerImage}' does not exist or access is not authorized")
        }

        ContainerRequest.Type type
        String targetImage
        String targetContent
        String condaContent
        String buildId
        boolean buildNew
        String scanId
        ChildRefs scanChildIds = null
        Boolean succeeded
        String visibility
        if( req.containerFile && ContainerPlatform.of(req.containerPlatform).isMultiArch() ) {
            if( !buildService ) throw new UnsupportedBuildServiceException()
            final build0 = makeBuildRequest(req, identity, ip)
            // create per-platform scan IDs for multi-arch builds
            final childScans = makeChildScanIds(build0, req)
            final build = childScans ? build0.withChildScanIds(childScans) : build0
            final track = checkMultiPlatformBuild(build, req, identity, req.dryRun)
            targetImage = track.targetImage
            targetContent = build.containerFile
            condaContent = build.condaFile
            buildId = track.id
            buildNew = !track.cached
            scanId = build.scanId
            scanChildIds = build.scanChildIds
            succeeded = track.succeeded
            visibility = build.visibility
            type = ContainerRequest.Type.Build
        }
        else if( req.containerFile ) {
            if( !buildService ) throw new UnsupportedBuildServiceException()
            final build = makeBuildRequest(req, identity, ip)
            final track = checkBuild(build, req.dryRun)
            targetImage = track.targetImage
            targetContent = build.containerFile
            condaContent = build.condaFile
            buildId = track.id
            buildNew = !track.cached
            scanId = build.scanId
            succeeded = track.succeeded
            visibility = build.visibility
            type = ContainerRequest.Type.Build
        }
        else if( req.mirror ) {
            if( !mirrorService ) throw new UnsupportedMirrorServiceException()
            final mirror = makeMirrorRequest(req, identity, digest)
            visibility = mirror.visibility
            final track = checkMirror(mirror, identity, req.dryRun)
            targetImage = track.targetImage
            targetContent = null
            condaContent = null
            buildId = track.id
            buildNew = !track.cached
            scanId = mirror.scanId
            succeeded = track.succeeded
            type = ContainerRequest.Type.Mirror
        }
        else if( req.containerImage ) {
            // the container pull path (augmentation / pass-through) may be disabled in locked-down
            // deployments; such requests must instead use "freeze" mode to build the container.
            // note: a freeze request never reaches this branch because it has already been rewritten
            // into a container build request by freezeService.freezeBuildRequest(..) above
            if( ephemeralToken == Boolean.FALSE )
                throw new BadRequestException("Ephemeral container provisioning is not enabled in this Wave deployment - use 'freeze' mode to provision this container")
            // normalize container image
            final coords = ContainerCoordinates.parse(req.containerImage)
            targetImage = coords.getTargetContainer()
            targetContent = null
            condaContent = null
            buildId = null
            buildNew = null
            // no build or mirror on this path, so there is no target repository to check
            // resolved before the id: a private scan hashes its tenant, so the two cannot disagree
            visibility = resolveVisibility(req, identity, null)
            checkWorkspaceAccess(identity, visibility)
            // the normalised name, so the write and the failure cleanup agree on the key (#1298)
            scanId = scanService?.getScanId(targetImage, digest, req.scanMode, req.format,
                    RecordOwner.tenantOf(identity, visibility))
            type = ContainerRequest.Type.Container
            // when there's a scan, return null because the scan status is not known
            succeeded = scanId==null ? true : null
        }
        else
            throw new IllegalStateException("Specify either 'containerImage' or 'containerFile' attribute")

        // a durable container is pulled from its registry, return its SOCI-enabled tag when published
        if( req.soci && sociPushService && (req.freeze || req.mirror) && !req.dryRun )
            targetImage = sociPushService.sociTarget(targetImage, ContainerPlatform.of(req.containerPlatform), identity, succeeded)

        ContainerRequest.create(
                type,
                tokenSigner.newRequestId(),
                identity,
                targetImage,
                targetContent,
                req.containerConfig,
                condaContent,
                ContainerPlatform.of(req.containerPlatform),
                buildId,
                buildNew,
                req.freeze,
                scanId,
                scanChildIds,
                req.scanMode,
                req.scanLevels,
                req.dryRun,
                succeeded,
                Instant.now(),
                req.soci && sociConfig!=null,
                visibility
        )
    }

    protected MirrorRequest makeMirrorRequest(SubmitContainerTokenRequest request, PlatformId identity, String digest) {
        if( !mirrorService || !buildConfig )
            throw new UnsupportedMirrorServiceException()
        final coords = ContainerCoordinates.parse(request.containerImage)
        final target = ContainerCoordinates.parse(request.buildRepository)
        if( !coords.imageAndTag )
            throw new BadRequestException("Missing mirror source image - offending value '${request.containerImage}'")
        if( !target.registry )
            throw new BadRequestException("Missing mirror target registry - offending value '${request.buildRepository}'")
        if( coords.registry == target.registry )
            throw new BadRequestException("Source and target mirror registries are the same - offending value '${request.buildRepository}'")
        final targetImage = target.repository
                ? target.repository + '/' + coords.imageAndTag
                : target.registry + '/' + coords.imageAndTag
        // note: sourceImage is specified is provided via a dummy from-only dockerfile
        // in order to bypass the strict credentials check made on the build and cache repo
        // in fact, the absence of creds in the docker file is tolerated because it may be a
        // public accessible repo. With build and cache repo, the creds needs to be available
        final configJson = inspectService.credentialsConfigJson("FROM ${request.containerImage}", targetImage, null, identity)

        final offset = DataTimeUtils.offsetId(request.timestamp)
        // resolved before the id: a private scan hashes its tenant, so the two cannot disagree
        final visibility = resolveVisibility(request, identity, request.buildRepository)
        checkWorkspaceAccess(identity, visibility)
        final scanId = scanService?.getScanId(targetImage, digest, request.scanMode, request.format,
                RecordOwner.tenantOf(identity, visibility))

        return MirrorRequest.create(
                request.containerImage,
                targetImage,
                digest,
                null, // <-- use null to copy all container tags
                Path.of(buildConfig.buildWorkspace).toAbsolutePath(),
                configJson,
                scanId,
                Instant.now(),
                offset,
                identity,
                visibility
        )
    }

    protected BuildTrack checkMirror(MirrorRequest request, PlatformId identity, boolean dryRun) {
        final targetDigest = registryProxyService.getImageDigestOrUnavailable(request.targetImage, identity)
        log.debug "== Mirror target digest: $targetDigest"
        final cached = request.digest==targetDigest
        // check for dry-run execution
        if( dryRun ) {
            log.debug "== Dry-run request request: $request"
            final dryId = request.mirrorId +  BuildRequest.SEP + '0'
            return new BuildTrack(dryId, request.targetImage, cached, true)
        }
        // check for existing image
        if( request.digest==targetDigest ) {
            log.debug "== Found cached request for request: $request"
            final cache = persistenceService.loadMirrorSucceed(request.targetImage, targetDigest)
            return new BuildTrack(cache?.mirrorId, request.targetImage, true, true)
        }
        else {
            return mirrorService.mirrorImage(request)
        }
    }

    protected String targetImage(String token, ContainerCoordinates container) {
        return "${new URL(serverUrl).getAuthority()}/wt/$token/${container.getImageAndTag()}"
    }

    @Get('/container-token/{token}')
    HttpResponse<DescribeWaveContainerResponse> describeContainerRequest(String token) {
        final data = containerService.loadContainerRecord(token)
        if( !data )
            throw new NotFoundException("Missing container record for token: $token")
        // return the response 
        return HttpResponse.ok( DescribeWaveContainerResponse.create(token, data) )
    }

    @Secured(SecurityRule.IS_AUTHENTICATED)
    @Delete('/container-token/{token}')
    HttpResponse deleteContainerRequest(String token) {
        final record = containerService.evictRequest(token)
        if( !record ){
            throw new NotFoundException("Missing container record for token: $token")
        }
        return HttpResponse.ok()
    }

    void validateContainerRequest(SubmitContainerTokenRequest req) throws BadRequestException {
        if( !Visibility.isValid(req.visibility) )
            throw new BadRequestException("Invalid value for attribute `visibility`: '$req.visibility' - allowed values are 'public' and 'private'")
        String msg
        //check conda file size
        if( req.condaFile && buildConfig && req.condaFile.length() > buildConfig.maxCondaFileSize )
            throw new BadRequestException("Conda file size exceeds the maximum allowed size of ${buildConfig.maxCondaFileSize} bytes")
        if( req.packages?.environment && req.packages.environment.length() > MAX_ENVIRONMENT_SIZE )
            throw new BadRequestException("Attribute `packages.environment` size exceeds the maximum allowed size of ${MAX_ENVIRONMENT_SIZE} bytes")
        // check container file size
        if( req.containerFile && buildConfig && req.containerFile.length() > buildConfig.maxContainerFileSize )
            throw new BadRequestException("Container file size exceeds the maximum allowed size of ${buildConfig.maxContainerFileSize} bytes")
        // check layer size
        validateLayersSize(req.containerConfig)
        // check valid image name
        msg = validationService.checkContainerName(req.containerImage)
        if( msg ) throw new BadRequestException(msg)
        // check the image is not on Wave's own registries, other than in the public repository
        msg = validationService.checkOwnRegistryImage(req.containerImage)
        if( msg ) throw new BadRequestException(msg)
        // check the images the request builds on are not Wave's own builds, nor on a denied registry
        msg = findInvalidSourceImage(req)
        if( msg ) throw new BadRequestException(msg)
        // stop here for mirror request
        if( req.mirror )
            return
        // check build repo
        if( !req.mirror )
            msg = validationService.checkBuildRepository(req.buildRepository, ValidationServiceImpl.RepoType.Build)
        if( msg ) throw new BadRequestException(msg)
        // check cache repository
        msg = validationService.checkBuildRepository(req.cacheRepository, ValidationServiceImpl.RepoType.Cache)
        if( msg ) throw new BadRequestException(msg)
    }

    /**
     * Wave reads the images a request builds on with its own credentials when they are on its own registries.
     * So no request may build on them: the base image of a package build, an included image, a {@code docker://}
     * layer or build context, the source of a mirror, or the container image when it's frozen.
     * Naming an image of the public repository is still allowed, see {@link ValidationService#checkOwnRegistryImage(java.lang.String)},
     * and so is extending it with a container config without freeze (e.g. the Fusion layer): the augmented image
     * serves the same base layers as a plain pull.
     *
     * @return An error message for the first image not allowed, or {@code null} when there is none
     */
    protected String findInvalidSourceImage(SubmitContainerTokenRequest req) {
        final packages = req.packages
        final List<String> images = [req.mirror || req.freeze ? req.containerImage : null]
        images.addAll(req.containerIncludes ?: List.<String>of())
        images.addAll([
                packages?.condaOpts?.mambaImage,
                packages?.condaOpts?.baseImage,
                packages?.pixiOpts?.pixiImage,
                packages?.pixiOpts?.baseImage,
                packages?.cranOpts?.rImage ])
        final List<String> locations = (req.containerConfig?.layers ?: List.<ContainerLayer>of()).collect(it -> it.location)
        locations.add(req.buildContext?.location)
        return images.findResult(it -> validationService.checkSourceImage(it))
                ?: locations.findResult(it -> validationService.checkLayerLocation(it))
    }

    // a character left in an image name the scan could not fully read: a variable, a quote, an escape character
    // (a backslash, or a backtick set by the 'escape' directive) or a template
    static final private Pattern UNREAD_IMAGE = Pattern.compile('[$"\'\\\\`{}]')

    // a character BuildKit reads as white space and the scan doesn't: a control character other than tab and line
    // feed, a carriage return not before a line feed, or a non-ASCII space
    static final private Pattern UNREAD_SPACE = ~/[\x00-\x08\x0B\x0C\x0E-\x1F\x7F\u0085]|\r(?!\n)|[\p{Z}&&[^ ]]/

    // the default BuildKit Dockerfile frontend, with any tag or digest
    static final private Pattern DOCKERFILE_FRONTEND = ~/^(docker\.io\/)?docker\/dockerfile([:@][A-Za-z0-9._:-]+)?$/

    /**
     * A build reads the images of its container file with Wave's credentials when they are on Wave's own registries,
     * so they follow the same rule as the images a request builds on. A custom frontend ({@code # syntax}) is code
     * that can read any image with the build credentials, so only the BuildKit Dockerfile frontend and the
     * condasplit image of Wave's own templates are allowed. A name the scan can't fully read is rejected, and so is
     * a file holding white space the scan doesn't read as BuildKit does.
     *
     * @param containerFile The container file content
     * @param singularity Whether it is a Singularity definition file, which has no frontend
     * @param platform The target platform, setting the automatic platform arguments of the file
     * @throws BadRequestException When the frontend or an image of the file is not allowed
     */
    protected void checkContainerFileImages(String containerFile, boolean singularity, String platform) {
        if( containerFile && UNREAD_SPACE.matcher(containerFile).find() )
            throw new BadRequestException("Container file not allowed - it contains a control character or a non-ASCII space")
        final condasplit = buildConfig?.condasplitImage
        final frontend = singularity ? null : containerFileDirectives(containerFile).get('syntax')
        if( frontend!=null && frontend!=condasplit && !DOCKERFILE_FRONTEND.matcher(frontend).matches() )
            throw new BadRequestException("Container file frontend not allowed - offending value: '$frontend' - use 'docker/dockerfile' or remove the syntax directive")
        // Wave's own tooling image is exempt, e.g. the -fast templates mount it
        final msg = containerFileImages(containerFile, singularity, platform)
                .findAll(it -> it != condasplit)
                .findResult(it -> checkContainerFileImage(it))
        if( msg )
            throw new BadRequestException(msg as String)
    }

    /**
     * @param image An image found in the container file
     * @return An error message when the scan could not fully read the name, or the image is not allowed by
     *      {@link ValidationService#checkSourceImage(java.lang.String)}, otherwise {@code null}
     */
    protected String checkContainerFileImage(String image) {
        return !image || UNREAD_IMAGE.matcher(image).find()
                ? "Invalid container image name in container file - offending value: '$image'"
                : validationService.checkSourceImage(image)
    }

    protected void validateLayersSize(ContainerConfig config) throws BadRequestException {
        if( !config?.layers || !buildConfig )
            return
        for( def layer : config.layers ) {
            if( layer.location && layer.location.length() > buildConfig.maxDataLayerSize )
                throw new BadRequestException("Container layer exceeds the maximum allowed size")
        }
    }

    void validateMirrorRequest(SubmitContainerTokenRequest req, boolean v2) throws BadRequestException {
        if( !req.mirror )
            return
        // container mirror validation
        if( !v2 )
            throw new BadRequestException("Container mirroring requires the use of v2 API")
        if( !req.containerImage )
            throw new BadRequestException("Attribute `containerImage` is required when specifying `mirror` mode")
        if( !req.towerAccessToken )
            throw new BadRequestException("Container mirroring requires an authenticated request - specify the tower token attribute")
        if( req.freeze )
            throw new BadRequestException("Attribute `mirror` and `freeze` conflict each other")
        if( req.containerFile )
            throw new BadRequestException("Attribute `mirror` and `containerFile` conflict each other")
        if( req.containerIncludes )
            throw new BadRequestException("Attribute `mirror` and `containerIncludes` conflict each other")
        if( req.containerConfig )
            throw new BadRequestException("Attribute `mirror` and `containerConfig` conflict each other")
        if( !req.buildRepository )
            throw new BadRequestException("Attribute `buildRepository` is required when specifying `mirror` mode")
        final coords = ContainerCoordinates.parse(req.containerImage)
        final target = ContainerCoordinates.parse(req.buildRepository)
        if( coords.registry == target.registry )
            throw new BadRequestException("Source and target mirror registry are the same - offending value '${req.buildRepository}'")
        def msg = validationService.checkBuildRepository(req.buildRepository, ValidationServiceImpl.RepoType.Mirror)
        if( msg )
            throw new BadRequestException(msg)
    }

    @Error(exception = AuthorizationException.class)
    HttpResponse<?> handleAuthorizationException() {
        return HttpResponse.unauthorized()
                .header(WWW_AUTHENTICATE, "Basic realm=Wave Authentication")
    }

    @Get('/v1alpha2/container/{requestId}')
    HttpResponse<WaveContainerRecord> getContainerDetails(String requestId) {
        final data = containerService.loadContainerRecord(requestId)
        if( !data )
            return HttpResponse.notFound()
        return HttpResponse.ok(data.withUserIdOnly())
    }

    @Get('/v1alpha2/container/{requestId}/status')
    HttpResponse<ContainerStatusResponse> getContainerStatus(String requestId) {
        final ContainerStatusResponse resp = statusService.getContainerStatus(requestId)
        if( !resp )
            return HttpResponse.notFound()
        return HttpResponse.ok(resp)
    }

}
