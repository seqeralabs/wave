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

import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Value
import io.micronaut.core.annotation.Nullable
import io.micronaut.core.io.buffer.ReferenceCounted
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MutableHttpHeaders
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Error
import io.micronaut.http.annotation.Get
import io.micronaut.http.server.util.HttpClientAddressResolver
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.seqera.wave.ErrorHandler
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.configuration.HttpClientConfig
import io.seqera.wave.core.RegistryProxyService
import io.seqera.wave.core.RouteHandler
import io.seqera.wave.core.RoutePath
import io.seqera.wave.exception.DockerRegistryException
import io.seqera.wave.exchange.RegistryErrorResponse
import io.seqera.wave.model.ContainerCoordinates
import io.seqera.wave.proxy.DelegateResponse
import io.seqera.wave.ratelimit.AcquireRequest
import io.seqera.wave.ratelimit.PullChargeStore
import io.seqera.wave.ratelimit.RateLimiterService
import io.seqera.wave.service.blob.BlobCacheService
import io.seqera.wave.service.builder.ContainerBuildService
import io.seqera.wave.storage.DigestStore
import io.seqera.wave.storage.DockerDigestStore
import io.seqera.wave.storage.HttpDigestStore
import io.seqera.wave.storage.Storage
import jakarta.inject.Inject
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
/**
 * Implement a registry proxy controller that forward registry pull requests to the target service
 *
 * @author: jorge <jorge.aguilera@seqera.io>
 * @author: paolo di tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@CompileStatic
@Controller("/v2")
@ExecuteOn(TaskExecutors.BLOCKING)
class RegistryProxyController {

    @Inject
    private HttpClientAddressResolver addressResolver

    @Inject
    private RegistryProxyService proxyService

    @Inject
    private Storage storage

    @Inject
    private RouteHandler routeHelper

    @Inject
    @Nullable
    private ContainerBuildService buildService

    @Inject
    @Nullable
    private RateLimiterService rateLimiterService

    @Inject
    @Nullable
    private PullChargeStore pullChargeStore

    @Inject
    private ErrorHandler errorHandler

    @Inject
    private HttpClientConfig httpConfig

    @Inject
    @Nullable
    private BlobCacheService blobCacheService

    @Inject
    @Nullable
    private BuildConfig buildConfig

    /**
     * Registries that cannot be pulled through the proxy without a Wave container token, i.e.
     * with a {@code /v2/<registry>/...} path instead of {@code /v2/wt/<token>/...}. The registries
     * of Wave's own build and cache repositories are always denied on top of these, see
     * {@link #checkTokenlessRoute(RoutePath)}
     */
    @Nullable
    @Value('${wave.proxy.deny-registries}')
    private List<String> denyRegistries

    @Value('${wave.cache.digest-store.max-weight-mb:350}')
    private int cacheMaxWeightMb

    @Error
    HttpResponse<RegistryErrorResponse> handleError(HttpRequest request, Throwable t) {
        return errorHandler.handle(request, t, (String msg, String code) -> new RegistryErrorResponse(code,msg) )
    }

    @Get
    Publisher<MutableHttpResponse<String>> index() {
        Mono.just(
                HttpResponse
                        .ok("OK")
                        .header("docker-distribution-api-version", "registry/2.0")
        )
    }

    /**
     * Charge a manifest pull to the caller's pull rate limit. Only the first pull of a digest through
     * a Wave token in each rate limit window is charged, the token request was charged already,
     * see {@link PullChargeStore}
     *
     * @param route The requested manifest
     * @param httpRequest The HTTP request
     * @throws io.seqera.wave.exception.SlowDownException when the caller exceeded the pull rate limit
     */
    protected void chargePull(RoutePath route, HttpRequest httpRequest) {
        if( !rateLimiterService )
            return
        if( pullChargeStore && !pullChargeStore.mustCharge(route) )
            return
        final ip = addressResolver.resolve(httpRequest)
        rateLimiterService.acquirePull( new AcquireRequest(route.identity.userEmail, ip) )
        pullChargeStore?.charged(route)
    }

    @Get(uri="/{url:(.+)}", produces = "*/*")
    CompletableFuture<MutableHttpResponse<?>> handleGet(String url, HttpRequest httpRequest) {
        log.info "> Request [$httpRequest.method] $httpRequest.path"
        final route = routeHelper.parse("/v2/" + url)
        checkTokenlessRoute(route)
        checkTagList(route)

        if( route.manifest && route.digest )
            chargePull(route, httpRequest)

        // check if it's a container under build
        final future = handleFutureBuild0(route, httpRequest)
        if( future )
            return future
        else
            return CompletableFuture.completedFuture(handleGet0(route, httpRequest))
    }

    protected CompletableFuture<MutableHttpResponse<?>> handleFutureBuild0(RoutePath route, HttpRequest httpRequest){
        // check if there's a future build result
        final future = buildService?.buildResult(route)
        if( future ) {
            // wait for the build completion, then apply the usual 'handleGet0' logic
            future
                .thenApply( (build) -> build.succeeded() ? handleGet0(route, httpRequest) : badRequest(build.logs) )
        }
        else
            return null
    }

    protected MutableHttpResponse<?> handleGet0(RoutePath route, HttpRequest httpRequest) {
        if( httpRequest.method == HttpMethod.HEAD )
            return handleHead(route, httpRequest)

        if (!(route.manifest || route.blob || route.tagList)) {
            throw new DockerRegistryException("Invalid request GET '$httpRequest.path'", 400, 'UNKNOWN')
        }

        if( route.manifest ) {
            final entry = route.digest && !route.tokenless
                    ? storage.getManifest(route.targetPath).orElse(null) ?: rebuildAugmentedManifest(route, httpRequest)
                    : manifestForPath(route, httpRequest)
            if( entry ) {
                return fromCacheDigest(entry)
            }
        }

        // an anonymous blob is never served from the cache, see manifestForPath
        if( route.blob && !route.tokenless ) {
            final entry = storage.getBlob(route.getTargetPath()).orElse(null)
            String location
            if( location=dockerRedirection(entry) ) {
                log.debug "Blob found in the cache [docker]: ${route.path} ==> mapping to: ${location}"
                return handleDelegate0(RoutePath.parse(location, route.identity), httpRequest)
            }
            else if ( location=httpRedirect(entry) ) {
                log.debug "Blob found in the cache [http]: ${route.path} ==> mapping to: ${location}"
                return fromCacheRedirect(location)
            }
            else if( entry ) {
                log.trace "Blob found in the cache [digest]: ${route.path} ==> entry: ${entry}"
                return fromCacheDigest(entry)
            }
        }

        if( route.tagList ){
            log.debug "Handling tag list request '$route.path'"
            return handleTagList(route, httpRequest)
        }

        return handleDelegate0(route, httpRequest)
    }

    private String httpRedirect(DigestStore entry) {
        if( entry instanceof HttpDigestStore )
            return (entry as HttpDigestStore).location
        return null
    }

    private String dockerRedirection(DigestStore entry) {
        if( entry instanceof DockerDigestStore )
            return (entry as DockerDigestStore).location
        return null
    }

    protected MutableHttpResponse<?> handleDelegate0(RoutePath route, HttpRequest httpRequest) {
        final headers = httpRequest.headers.asMap() as Map<String, List<String>>
        final resp = proxyService.handleRequest(route, headers)
        if( resp.isRedirect() ) {
            final loc = log.isTraceEnabled() ? resp.location : stripUriParams(resp.location)
            log.debug "Forwarding ${route.type} request '${route.getTargetContainer()}' to '${loc}'"
            return fromRedirectResponse(resp)
        }
        else if( resp.body!=null ) {
            log.debug "Returning ${route.type} from repository: '${route.getTargetContainer()}'"
            return fromContentResponse(resp)
        }
        else if( blobCacheService ) {
            log.debug "Forwarding ${route.type} cache request '${route.getTargetContainer()}'"
            return fromDownloadResponse(resp, route, headers)
        }
        else {
            log.warn "Pulling stream from repository: '${route.getTargetContainer()}' - Streaming is not scalable. Blob cache service should be configured instead."
            return fromStreamResponse(resp, route, headers)
        }
    }

    protected DigestStore manifestForPath(RoutePath route, HttpRequest httpRequest) {
        // an anonymous request (i.e. without a wave token) is resolved with the registry, which checks the image
        // can be read without credentials: an entry in Wave's caches may come from a request made with credentials
        if( route.tokenless )
            return proxyService.handleManifest(route, httpRequest.headers.asMap() as Map<String, List<String>>)
        // when the request contains a wave token and the manifest is specified
        // using a container 'tag' instead of a 'digest' the request path is used as storage key
        // because the target container path could be not unique (multiple wave containers request
        // could shared the same target container with a different configuration request)
        final unsolvedContainer = route.isUnresolvedManifest()
        final key = unsolvedContainer ? httpRequest.path : route.targetPath
        // check if there's cached manifest
        final manifest = storage.getManifest(key)
        if (manifest.present) {
            log.debug "Manifest cache hit ==> $key"
            return manifest.get()
        }
        // an augmented manifest requested by digest can only be served from the cache,
        // because the upstream registry does not know the digest computed by Wave
        if( route.digest ) {
            final rebuilt = rebuildAugmentedManifest(route, httpRequest)
            if( rebuilt )
                return rebuilt
        }
        // resolve the manifest using the proxy service
        Map<String, List<String>> headers = httpRequest.headers.asMap() as Map<String, List<String>>
        final result = proxyService.handleManifest(route, headers)
        // cache the digest with the original route path to avoid to resolve one more time
        if( result && unsolvedContainer ) {
            storage.saveManifest(key, result)
        }
        return result
    }

    /**
     * Rebuild an augmented manifest requested by digest when its cache entry has expired. The augmented digest
     * is computed by Wave and unknown to the upstream registry, so it can only be served by re-running the
     * augmentation for the tag carried by the container request.
     *
     * @return the rebuilt manifest, or {@code null} when the route is not an augmented wave container or the
     *      rebuild did not produce it - the caller then falls back to the upstream registry
     */
    protected DigestStore rebuildAugmentedManifest(RoutePath route, HttpRequest httpRequest) {
        final request = route.request
        // only an augmented wave container can be rebuilt - a request without a container config is served
        // with the upstream digest. a request is only carried by a token route
        if( !request?.containerConfig )
            return null
        // the registry and image of a token route are taken from these same coordinates, only the
        // reference differs - see RouteHandler.parse
        final target = RoutePath.v2path('manifests', route.registry, route.image, request.coordinates().reference, request, route.token)
        log.debug "Rebuilding expired augmented manifest '${route.targetPath}' from '${target.targetContainer}'"
        try {
            proxyService.handleManifest(target, httpRequest.headers.asMap() as Map<String, List<String>>)
        }
        catch (Exception e) {
            // the fallback to the upstream registry is expected, no need for a stack trace
            log.warn "Unable to rebuild augmented manifest '${route.targetPath}' - cause: ${e.message}"
            return null
        }
        // the requested digest is either the rebuilt manifest/index or a manifest nested in it
        return storage.getManifest(route.targetPath).orElse(null)
    }

    /**
     * A request without a Wave container token has no identity. Wave pulls it without credentials
     * (see RegistryProxyService#getCredentials), and denies it outright for its own registries
     * and the configured ones, so nobody can read them through Wave.
     */
    protected void checkTokenlessRoute(RoutePath route) {
        if( route.tokenless && isTokenlessDenied(route) ) {
            log.warn "Denied request without Wave token for registry '${route.registry}' - path: ${route.path}"
            throw new DockerRegistryException("Access to registry '${route.registry}' requires a Wave container token", 403, 'DENIED')
        }
    }

    protected boolean isTokenlessDenied(RoutePath route) {
        if( ContainerCoordinates.isDeniedHost(route.registry, denyRegistries) )
            return true
        return isOwnRegistry(route)
    }

    /**
     * Listing the tags of a repository on Wave's own registries would enumerate every image
     * Wave built, so it is denied whatever the route
     */
    protected void checkTagList(RoutePath route) {
        if( route.tagList && isOwnRegistry(route) ) {
            log.warn "Denied tag list for registry '${route.registry}' - path: ${route.path}"
            throw new DockerRegistryException("Listing tags of registry '${route.registry}' is not allowed", 403, 'DENIED')
        }
    }

    protected boolean isOwnRegistry(RoutePath route) {
        return route.sameRegistry(buildConfig?.defaultBuildRepository) || route.sameRegistry(buildConfig?.defaultCacheRepository)
    }

    static protected MutableHttpResponse<?> badRequest(String message) {
        return HttpResponse.badRequest(new RegistryErrorResponse('UNKNOWN', message))
    }

    MutableHttpResponse<?> handleHead(RoutePath route, HttpRequest httpRequest) {

        if( route.blob )
            return handleHeadBlob(route, httpRequest)

        if ( !route.manifest ) {
            throw new DockerRegistryException("Invalid request HEAD '$httpRequest.path'", 400, 'UNKNOWN')
        }

        final entry = manifestForPath(route, httpRequest)
        if( !entry ) {
            throw new DockerRegistryException("Unable to find manifest for '$httpRequest.path'", 400, 'UNKNOWN')
        }

        return fromCacheDigest(entry)
    }

    /**
     * Handle a blob {@code HEAD} request, used by clients such as the SOCI snapshotter
     * to find out the layer size before fetching it lazily
     */
    protected MutableHttpResponse<?> handleHeadBlob(RoutePath route, HttpRequest httpRequest) {
        // an anonymous blob is never served from the cache, see manifestForPath
        if( route.tokenless )
            return handleHeadDelegate0(route, httpRequest)
        final entry = storage.getBlob(route.getTargetPath()).orElse(null)
        String location
        if( location=dockerRedirection(entry) ) {
            log.debug "Blob HEAD found in the cache [docker]: ${route.path} ==> mapping to: ${location}"
            return handleHeadDelegate0(RoutePath.parse(location, route.identity), httpRequest)
        }
        if( entry ) {
            log.trace "Blob HEAD found in the cache [digest]: ${route.path} ==> entry: ${entry}"
            return fromCacheHead(entry)
        }
        return handleHeadDelegate0(route, httpRequest)
    }

    protected MutableHttpResponse<?> handleHeadDelegate0(RoutePath route, HttpRequest httpRequest) {
        final headers = httpRequest.headers.asMap() as Map<String, List<String>>
        final resp = proxyService.handleHead(route, headers)
        if( resp.isRedirect() ) {
            final loc = log.isTraceEnabled() ? resp.location : stripUriParams(resp.location)
            log.debug "Forwarding blob HEAD '${route.getTargetContainer()}' to '${loc}'"
            return fromRedirectResponse(resp)
        }
        log.debug "Returning blob HEAD from repository: '${route.getTargetContainer()}' - status=${resp.statusCode}"
        return HttpResponse
                .status(HttpStatus.valueOf(resp.statusCode))
                .headers(toMutableHeaders(resp.headers))
    }

    private MutableHttpResponse fromCacheHead(DigestStore entry) {
        // do not use 'fromCacheDigest' because 'getBytes' could download the blob content
        return HttpResponse
                .ok()
                .headers(cacheDigestHeaders(entry))
    }

    static private Map<CharSequence, CharSequence> cacheDigestHeaders(DigestStore entry) {
        return Map.of(
                "Content-Length", String.valueOf(entry.getSize()),
                "Content-Type", entry.mediaType,
                "docker-content-digest", entry.digest,
                "etag", entry.digest,
                "docker-distribution-api-version", "registry/2.0") as Map<CharSequence, CharSequence>
    }

    MutableHttpResponse<?> handleTagList(RoutePath route, HttpRequest httpRequest) {
        final headers = httpRequest.headers.asMap() as Map<String, List<String>>
        final resp = proxyService.handleRequest(route, headers)
        HttpResponse
                .status(HttpStatus.valueOf(resp.statusCode))
                .body(resp.body)
                .headers(toMutableHeaders(resp.headers))
    }

    private MutableHttpResponse fromCacheDigest(DigestStore entry) {
        final headers = cacheDigestHeaders(entry)
        return HttpResponse
                .ok(entry.getBytes())
                .headers(headers)
    }

    private MutableHttpResponse fromCacheRedirect(String location) {
        final override = Map.of(
                'Location', location,       // <-- the location can be relative to the origin host, override it to always return a fully qualified URI
                'Content-Length', '0',  // <-- make sure to set content length to zero, some services return some content even with the redirect header that's discarded by this response
                'Connection', 'close' ) // <-- make sure to return connection: close header otherwise docker hangs
        HttpResponse
                .status(HttpStatus.TEMPORARY_REDIRECT)
                .headers(toMutableHeaders(Map.of(), override))
    }

    MutableHttpResponse<?> fromRedirectResponse(final DelegateResponse resp) {
        final override = Map.of(
                    'Location', resp.location,  // <-- the location can be relative to the origin host, override it to always return a fully qualified URI
                    'Content-Length', '0',  // <-- make sure to set content length to zero, some services return some content even with the redirect header that's discarded by this response
                    'Connection', 'close' ) // <-- make sure to return connection: close header otherwise docker hangs
        return HttpResponse
                .status(HttpStatus.valueOf(resp.statusCode))
                .headers(toMutableHeaders(resp.headers, override))
    }

    MutableHttpResponse<?> fromDownloadResponse(final DelegateResponse resp, RoutePath route, Map<String, List<String>> headers) {
        final blobCache = blobCacheService .retrieveBlobCache(route, headers, resp.headers)
        log.debug "== Blob cache response [succeeded=${blobCache.succeeded()}] $blobCache"
        if( !blobCache.succeeded() ) {
            final String msg = blobCache.logs ?: "Unable to cache blob ${blobCache.locationUri}"
            return badRequest(msg)
        }

        final override = Map.of(
                'Location', blobCache.locationUri,   // <-- the location can be relative to the origin host, override it to always return a fully qualified URI
                'Content-Length', '0',      // <-- make sure to set content length to zero, some services return some content even with the redirect header that's discarded by this response
                'Connection', 'close' )     // <-- make sure to return connection: close header otherwise docker hangs

        HttpResponse
                .status(HttpStatus.TEMPORARY_REDIRECT)
                .headers(toMutableHeaders(resp.headers, override))
    }

    MutableHttpResponse<?> fromStreamResponse(final DelegateResponse response, RoutePath route, Map<String,List<String>> headers){

        final stream = proxyService.streamBlob(route, headers)
                .doOnNext(byteBuffer -> {
                    if (byteBuffer instanceof ReferenceCounted) {
                        byteBuffer.retain()
                    }
                })

        HttpResponse
                .status(HttpStatus.valueOf(response.statusCode))
                .body(stream)
                .headers(toMutableHeaders(response.headers))
    }

    MutableHttpResponse<?> fromContentResponse(DelegateResponse resp) {
        HttpResponse
                .status(HttpStatus.valueOf(resp.statusCode))
                .body(resp.body)
                .headers(toMutableHeaders(resp.headers))
    }

    static protected Consumer<MutableHttpHeaders> toMutableHeaders(Map<String,List<String>> headers, Map<String,String> override=Collections.emptyMap()) {
        new Consumer<MutableHttpHeaders>() {
            @Override
            void accept(MutableHttpHeaders mutableHttpHeaders) {
                for( Map.Entry<String,List<String>> entry : headers ) {
                    for( String value : entry.value )
                        mutableHttpHeaders.add(entry.key, value)
                }
                // override headers with specified value
                for( Map.Entry<String,String> entry : override ) {
                    mutableHttpHeaders.putAt(entry.key, entry.value)
                }
            }
        }
    }


    static String stripUriParams(String uri) {
        final p = uri.indexOf('?')
        return p==-1 ? uri : uri.substring(0,p) + '?PARAMS+OMITTED'
    }
}
