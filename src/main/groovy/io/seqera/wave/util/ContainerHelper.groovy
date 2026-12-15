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

package io.seqera.wave.util

import java.util.regex.Pattern

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.core.annotation.Nullable
import io.seqera.wave.api.BuildContext
import io.seqera.wave.api.ContainerConfig
import io.seqera.wave.api.ImageNameStrategy
import io.seqera.wave.api.PackagesSpec
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.api.SubmitContainerTokenResponse
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.exception.BadRequestException
import io.seqera.wave.service.builder.BuildFormat
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.service.request.TokenData
import org.yaml.snakeyaml.Yaml
import static io.seqera.wave.api.BuildTemplate.CONDA_MICROMAMBA_V1
import static io.seqera.wave.api.BuildTemplate.CONDA_MICROMAMBA_V2
import static io.seqera.wave.api.BuildTemplate.CONDA_MICROMAMBA_V2_FAST
import static io.seqera.wave.api.BuildTemplate.CONDA_PIXI_V1
import static io.seqera.wave.api.BuildTemplate.CONDA_PIXI_V1_FAST
import static io.seqera.wave.api.BuildTemplate.CONDA_PIXI_V1_LOCK
import static io.seqera.wave.api.BuildTemplate.CRAN_INSTALLR_V1
import static io.seqera.wave.service.builder.BuildFormat.SINGULARITY
import static DockerHelper.condaEnvironmentToCondaYaml
import static DockerHelper.condaPackagesToCondaYaml
/**
 * Container helper methods
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@CompileStatic
class ContainerHelper {

    /**
     * Generate a container file (Dockerfile or Singularity) from a request.
     * Dispatches to the appropriate helper based on build template and package type.
     *
     * @param req The container token request
     * @param condasplitImage The image providing the {@code condasplit} tool used by the {@code conda/micromamba:v2-fast} and {@code conda/pixi:v1-fast} templates
     * @return The generated container file content
     */
    static String containerFileFromRequest(SubmitContainerTokenRequest req, String condasplitImage) {
        final singularity = req.formatSingularity()
        final spec = req.packages

        // Default templates based on package type (when no explicit template)
        if( spec.type == PackagesSpec.Type.CONDA && (!req.buildTemplate || req.buildTemplate==CONDA_MICROMAMBA_V2) ) {
            return CondaHelper.containerFileV2(spec, req.containerImage, singularity)
        }
        if( req.buildTemplate == CONDA_MICROMAMBA_V2_FAST ) {
            if( singularity )
                throw new BadRequestException("Build template '${CONDA_MICROMAMBA_V2_FAST}' does not support Singularity format")
            return CondaHelper.containerFileV2Fast(spec, req.containerImage, condasplitImage)
        }
        if( req.buildTemplate == CONDA_MICROMAMBA_V1 ) {
            return CondaHelper.containerFile(spec, singularity)
        }
        if( req.buildTemplate == CONDA_PIXI_V1 ) {
            return PixiHelper.containerFile(spec, req.containerImage, singularity)
        }
        if( req.buildTemplate == CONDA_PIXI_V1_FAST ) {
            if( singularity )
                throw new BadRequestException("Build template '${CONDA_PIXI_V1_FAST}' does not support Singularity format")
            return PixiHelper.containerFileV1Fast(spec, req.containerImage, condasplitImage)
        }
        if( req.buildTemplate == CONDA_PIXI_V1_LOCK ) {
            return PixiHelper.containerFileV1Lock(spec, req.containerImage, singularity)
        }
        if( spec.type == PackagesSpec.Type.CRAN && (!req.buildTemplate || req.buildTemplate == CRAN_INSTALLR_V1) ) {
            return CranHelper.containerFile(spec, singularity)
        }

        throw new BadRequestException("Unexpected or missing package type '${spec?.type?:'-'}' or build template '${req.buildTemplate?:'-'}'")
    }

    static String condaFileFromRequest(SubmitContainerTokenRequest req) {
        if( !req.packages )
            return decodeBase64OrFail(req.condaFile, 'condaFile')

        if( req.packages.type != PackagesSpec.Type.CONDA )
            return null

        if( req.buildTemplate == CONDA_PIXI_V1_LOCK ) {
            // the pixi lock file is used verbatim, i.e. without appending the base packages
            return req.packages.environment
                    ? decodeBase64OrFail(req.packages.environment, 'packages.environment')
                    : null
        }

        if( req.packages.environment ) {
            // parse the attribute as a conda file path *and* append the base packages if any
            // note 'channel' is null, because they are expected to be provided in the conda file
            final decoded = decodeBase64OrFail(req.packages.environment, 'packages.envFile')
            return condaEnvironmentToCondaYaml(decoded, req.packages.channels)
        }

        if ( req.packages.entries && !CondaHelper.tryGetLockFile(req.packages.entries)) {
            // create a minimal conda file with package spec from user input
            final String packages = req.packages.entries.join(' ')
            return condaPackagesToCondaYaml(packages, req.packages.channels)
        }

        return null;
    }

    static String decodeBase64OrFail(String value, String field) {
        if( !value )
            return null
        try {
            final bytes = Base64.getDecoder().decode(value)
            final check = Base64.getEncoder().encodeToString(bytes)
            if( value!=check )
                throw new IllegalArgumentException("Not a valid base64 encoded string")
            return new String(bytes)
        }
        catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid '$field' attribute - make sure it encoded as a base64 string", e)
        }
    }

    static SubmitContainerTokenResponse makeResponseV1(ContainerRequest data, TokenData token, String waveImage) {
        // freeze/mirror images are published to the target registry and must be pulled
        // directly from there - the Wave proxy token path does not serve them (see RouteHandler)
        final target = data.durable() ? data.containerImage : waveImage
        final build = data.buildNew ? data.buildId : null
        return new SubmitContainerTokenResponse(data.requestId, token.value, target, token.expiration, data.containerImage, build, null, null, null, null, null)
    }

    static SubmitContainerTokenResponse makeResponseV2(ContainerRequest data, TokenData token, String waveImage) {
        final target = data.durable() ? data.containerImage : waveImage
        final build = data.buildId
        // cached only applied when there's a buildId (which includes mirror)
        final Boolean cached = data.buildId ? !data.buildNew : null
        final expiration = !data.durable() ? token.expiration : null
        final tokenId = !data.durable() ? token.value : null
        // when a scan is requested, succeed is not determined (because it depends on the scan result), therefore return null
        final Boolean succeeded = !data.scanId ? data.succeeded : null
        return new SubmitContainerTokenResponse(data.requestId, tokenId, target, expiration, data.containerImage, build, cached, data.freeze, data.mirror, data.scanId, succeeded)
    }

    static String patchPlatformEndpoint(String endpoint) {
        if( !endpoint )
            return null

        // api.stage-tower.net --> api.cloud.stage-seqera.io
        // api.tower.nf --> api.cloud.seqera.io
        final result = endpoint
                .replace('/api.stage-tower.net','/api.cloud.stage-seqera.io')
                .replace('/api.tower.nf','/api.cloud.seqera.io')
        if( result != endpoint )
            log.debug "Patched Platform endpoint: '$endpoint' with '$result'"
        return result
    }

    static List<String> normaliseDeps0(List deps) {
        final result = new ArrayList(20)
        for( def it : deps ) {
            if( it instanceof CharSequence )
                result.add(it.toString())
            else if( it instanceof Map ) {
                for( Map.Entry entry : (it as Map) ){
                    if( entry.key=='pip' && entry.value instanceof List ) {
                        for( String elem : entry.value as List ) {
                            result.add('pip:' + elem)
                        }
                    }
                    else
                        throw new IllegalStateException("Unexpected Conda dependencies format - offending value: $deps")
                }
            }
            else
                throw new IllegalStateException("Unexpected Conda dependencies format - offending value: $deps")
        }
        return result
    }


    static NameVersionPair guessCondaRecipeName(String condaFileContent, boolean split=false) {
        if( !condaFileContent )
            return null
        try {
            final yaml = (Map)new Yaml().load(condaFileContent)
            if( yaml.name ) {
                final name = yaml.name as String
                return split
                        ? new NameVersionPair([name], [null])
                        : new NameVersionPair([name])
            }

            if( yaml.dependencies instanceof List ) {
                final LinkedHashSet<String> versions = new LinkedHashSet<>()
                final LinkedHashSet<String> result = new LinkedHashSet<>()
                for( String it : normaliseDeps0(yaml.dependencies as List) ) {
                    //strip `pip:` prefix
                    if( it.startsWith('pip:') && it.length()>4 && it[4]!=':')
                        it = it.substring(4)
                    // ignore http based dependencies
                    if( it.startsWith('https://') || it.startsWith('http://'))
                        continue
                    // strip channel prefix
                    final int p=it.indexOf('::')
                    if( p!=-1 )
                        it = it.substring(p+2)
                    final pair = splitVersion(it, '=><')
                    if( split ) {
                        it = pair.v1
                        versions.add(pair.v2)
                    }
                    else if( pair.v2 )
                        it = "${pair.v1}-${pair.v2}".toString()
                    if( it )
                        result.add(it)
                }
                return split
                        ? new NameVersionPair(result, versions)
                        : new NameVersionPair(result)
            }
            return null
        }
        catch (Exception e) {
            log.warn "Unable to infer conda recipe name - offending content:\n---\n${condaFileContent}", e
            return null
        }
    }

    static Tuple2<String,String> splitVersion(String tool, String sep) {
        if( !tool )
            return null
        final parts = tool.tokenize(sep)
        return new Tuple2<String, String>(parts[0], parts[1])
    }

    static String makeTargetImage(BuildFormat format, String repo, String id, @Nullable String condaFile, @Nullable ImageNameStrategy nameStrategy) {
        assert id, "Argument 'id' cannot be null or empty"
        assert repo, "Argument 'repo' cannot be null or empty"
        assert format, "Argument 'format' cannot be null"

        NameVersionPair tools
        def tag = id
        if( nameStrategy==null || nameStrategy==ImageNameStrategy.tagPrefix ) {
            if( condaFile && (tools=guessCondaRecipeName(condaFile,false)) ) {
                tag = "${normaliseTag(tools.qualifiedNames())}--${id}"
            }
        }
        else if( nameStrategy==ImageNameStrategy.imageSuffix )  {
            if( condaFile && (tools=guessCondaRecipeName(condaFile,true)) ) {
                repo = StringUtils.pathConcat(repo, normaliseName(tools.friendlyNames()))
                if( tools.versions?.size()==1 && tools.versions[0] )
                    tag = "${normaliseTag(tools.versions[0])}--${id}"
            }
        }
        else if( nameStrategy!=ImageNameStrategy.none ) {
            throw new BadRequestException("Unsupported image naming strategy: '${nameStrategy}'")
        }

        format==SINGULARITY ? "oras://${repo}:${tag}" : "${repo}:${tag}"
    }

    static protected String normalise0(String tag, int maxLength, String pattern) {
        assert maxLength>0, "Argument maxLength cannot be less or equals to zero"
        if( !tag )
            return null
        tag = tag.replaceAll(/$pattern/,'')
        // only allow max 100 chars
        if( tag.length()>maxLength ) {
            // try to tokenize splitting by `_`
            def result = ''
            def parts = tag.tokenize('_')
            for( String it : parts ) {
                if( result )
                    result += '_'
                result += it
                if( result.size()>maxLength )
                    break
            }
            tag = result
        }
        // still too long, trunc it
        if( tag.length()>maxLength ) {
            tag = tag.substring(0,maxLength)
        }
        // remove trailing or leading special chars
        tag = tag.replaceAll(/^(\W|_)+|(\W|_)+$/,'')
        return tag ?: null
    }

    static protected String normaliseTag(String value, int maxLength=80) {
        normalise0(value, maxLength, /[^a-zA-Z0-9_.-]/)
    }

    static protected String normaliseName(String value, int maxLength=255) {
        value ? normalise0(value.toLowerCase(), maxLength, /[^a-z0-9_.\-\/]/) : null
    }

    /**
     * @param tenant Null for a public or anonymous build. Omitting it on a private build hands
     *      that build the public id, and with it the public layer cache.
     */
    static String makeContainerId(String containerFile, String condaFile, ContainerPlatform platform, String repository, BuildContext buildContext, ContainerConfig containerConfig, String tenant=null) {
        final attrs = new LinkedHashMap<String,String>(10)
        attrs.containerFile = containerFile
        attrs.condaFile = condaFile
        attrs.platform = platform?.toString()
        attrs.repository = repository
        if( buildContext ) attrs.buildContext = buildContext.tarDigest
        if( containerConfig ) attrs.containerConfig = String.valueOf(containerConfig.hashCode())
        // absent, not null: sipHash contributes the key even for a null value, so always
        // putting it would change every existing public and anonymous id
        if( tenant ) attrs.tenant = tenant
        return RegHelper.sipHash(attrs)
    }

    static String makeMultiPlatformContainerId(String containerFile, String condaFile, String repository, BuildContext buildContext, ContainerConfig containerConfig, String tenant=null) {
        return makeContainerId(containerFile, condaFile, ContainerPlatform.MULTI_PLATFORM, repository, buildContext, containerConfig, tenant)
    }

    // a run of base64 characters long enough to hide a script or binary.
    // The look-behind pins the start of the run, so the scan cannot restart inside one;
    // without it a file made of near-200 runs costs seconds of CPU (see the linear time test)
    static final private Pattern ENCODED_PAYLOAD = ~/(?<![A-Za-z0-9+\/])[A-Za-z0-9+\/]{200,}/

    // a tool that turns encoded text back into content: base64 -d, xxd -r, openssl enc -d,
    // with the decode option anywhere in the same command e.g. base64 -w0 -d, xxd -p -r.
    // The gaps are bounded, so a long line is checked in linear time
    static final private Pattern DECODER = ~/\b(base64\b[^\n|;&]{0,200}\s(-\w*[dD]\w*|--decode)|xxd\b[^\n|;&]{0,200}\s-\w*r|openssl\s+(enc|base64)\b[^\n|;&]{0,200}\s-d)\b/

    // running what was decoded: piping to a shell or interpreter, sh <file>, eval, source.
    // A shell name must not be the tail of a file name e.g. /opt/setup.sh, but can be an absolute path e.g. /bin/sh
    static final private Pattern EXECUTE = ~/\|\s*(\S{0,200}\/)?(ba|da|z|a)?sh\b|(?<![\w.-])(ba|da|z|a)?sh\s+\S|\beval\b|\bsource\s|\|\s*(python\d*|perl|ruby|node)\b/

    static void checkContainerSpec(String file) {
        if( !file )
            return
        if( file.contains('/.docker/config.json') )
            throw new BadRequestException("Provided container file is not allowed (error code: 100)")
        if( file.contains('/kaniko') )
            throw new BadRequestException("Provided container file is not allowed (error code: 101)")
        // join continued lines, so a command split with a trailing backslash is checked as one
        final logical = file.replaceAll(/\\\r?\n/, ' ')
        if( ENCODED_PAYLOAD.matcher(logical).find() )
            throw new BadRequestException("Provided container file is not allowed - it contains a long encoded (e.g. base64) payload; add such content to the build context instead (error code: 102)")
        for( String line : logical.readLines() ) {
            if( DECODER.matcher(line).find() && EXECUTE.matcher(line).find() )
                throw new BadRequestException("Provided container file is not allowed - it decodes encoded content and runs it in the same command (error code: 103)")
        }
    }

    // a build argument reference: ${NAME}, ${NAME:-word}, ${NAME:+word} or $NAME
    static final private Pattern ARG_REF = ~/\$\{([A-Za-z_][A-Za-z0-9_]*)(?::?([-+])([^}]*))?\}|\$([A-Za-z_][A-Za-z0-9_]*)/

    // the image of a COPY/ADD --from option, and of a RUN --mount option e.g. --mount=type=bind,from=image,target=/x
    static final private Pattern FROM_OPTION = ~/(?:^|\s)--from=(\S+)|(?:^|\s)--mount=\S*?\bfrom=([^,\s]+)/

    /**
     * Find the images a container file reads: the FROM images, the images of COPY/ADD --from and RUN --mount
     * options, and the frontend of a {@code # syntax} directive. Build arguments are replaced by their default
     * value, since a Wave build gets no build argument, so {@code ARG BASE=image} then {@code FROM $BASE} is
     * found too. This is a best-effort check: an image the build reads in another way is not found.
     *
     * @param file The container file content
     * @param singularity Whether it is a Singularity definition file
     * @return The image names, as written after replacing the build arguments; stage names are included
     */
    static List<String> containerFileImages(String file, boolean singularity) {
        final result = new ArrayList<String>()
        if( !file )
            return result
        if( singularity ) {
            for( String line : file.readLines() ) {
                final m = line =~ /(?i)^\s*From:\s*(\S+)/
                if( m.find() )
                    result.add(m.group(1))
            }
            return result
        }
        final syntax = file =~ /(?im)^\s*#\s*syntax\s*=\s*(\S+)/
        while( syntax.find() )
            result.add(syntax.group(1))
        // join continued lines, with the escape character set by the parser directive.
        // The directives are removed first: '# escape=`' ends with the escape character itself
        final escape = (file =~ /(?im)^\s*#\s*escape\s*=\s*`/).find() ? '`' : '\\'
        final logical = file
                .replaceAll(/(?im)^\s*#\s*(escape|syntax)\s*=.*$/, '')
                .replaceAll(Pattern.quote(escape) + /[ \t]*\r?\n/, ' ')
        final args = new HashMap<String,String>()
        for( String it : logical.readLines() ) {
            final line = it.trim()
            if( !line || line.startsWith('#') )
                continue
            final words = line.split(/\s+/)
            final instruction = words[0].toUpperCase()
            if( instruction == 'ARG' ) {
                for( int i=1; i<words.length; i++ ) {
                    final p = words[i].indexOf('=')
                    if( p>0 )
                        args.put(words[i].substring(0,p), unquote(words[i].substring(p+1)))
                }
            }
            else if( instruction == 'FROM' ) {
                final image = words.drop(1).find(w -> !w.startsWith('--'))
                if( image )
                    result.add(expandArgs(image, args))
            }
            final m = FROM_OPTION.matcher(line)
            while( m.find() )
                result.add(expandArgs(unquote(m.group(1) ?: m.group(2)), args))
        }
        return result
    }

    static private String unquote(String value) {
        if( value.length()>=2 && (value.startsWith('"') && value.endsWith('"') || value.startsWith("'") && value.endsWith("'")) )
            return value.substring(1, value.length()-1)
        return value
    }

    static protected String expandArgs(String value, Map<String,String> args) {
        String result = value
        // a few rounds, for a default value that references another argument
        for( int i=0; i<5 && result.contains('$'); i++ ) {
            result = ARG_REF.matcher(result).replaceAll(m -> {
                final name = m.group(1) ?: m.group(4)
                final current = args.get(name)
                final String replacement = m.group(2) == '-' ? (current ?: m.group(3))
                        : m.group(2) == '+' ? (current ? m.group(3) : '')
                        : (current ?: '')
                return java.util.regex.Matcher.quoteReplacement(replacement)
            })
        }
        return result
    }
}
