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
        // the raw file as well: logicalLines drops the comment lines a heredoc body can hold
        final lines = logicalLines(file, containerFileDirectives(file).get('escape') == '`' ? '`' : '\\')
        if( ENCODED_PAYLOAD.matcher(file).find() || ENCODED_PAYLOAD.matcher(lines.join('\n')).find() )
            throw new BadRequestException("Provided container file is not allowed - it contains a long encoded (e.g. base64) payload; add such content to the build context instead (error code: 102)")
        for( String line : lines ) {
            if( DECODER.matcher(line).find() && EXECUTE.matcher(line).find() )
                throw new BadRequestException("Provided container file is not allowed - it decodes encoded content and runs it in the same command (error code: 103)")
        }
    }

    // a build argument reference: ${NAME}, ${NAME:-word}, ${NAME:+word} or $NAME
    static final private Pattern ARG_REF = ~/\$\{([A-Za-z_][A-Za-z0-9_]*)(?::?([-+])([^}]*))?\}|\$([A-Za-z_][A-Za-z0-9_]*)/

    // longer than any image name: an expansion that grows a value past it is rejected, so nested arguments cannot blow up
    static final private int MAX_ARG_LENGTH = 1000

    // the image of a COPY/ADD --from flag, and of a RUN --mount flag e.g. --mount=type=bind,from=image,target=/x.
    // BuildKit reads the mount keys in any case
    static final private Pattern FROM_OPTION = ~/(?i)^--from=(\S+)$|^--mount=\S*?\bfrom=([^,\s]+)/

    // a parser directive e.g. '# syntax=image' or '# escape=`'; BuildKit also reads '// syntax=image'
    static final private Pattern DIRECTIVE = ~/^[ \t]*(?:#|\/\/)[ \t]*([A-Za-z][A-Za-z0-9]*)[ \t]*=[ \t]*(.+)$/

    // the parser directives BuildKit knows: it stops reading directives at any other key
    static final private List<String> DIRECTIVE_KEYS = ['syntax', 'escape', 'check']

    // a Singularity header keyword that sets the image or the registry it comes from
    static final private Pattern SINGULARITY_HEADER = ~/(?i)^[ \t]*(From|Registry|Namespace)[ \t]*:[ \t]*(\S+)/

    // the start of a Singularity stage
    static final private Pattern SINGULARITY_STAGE = ~/(?im)^(?=[ \t]*bootstrap:)/

    /**
     * The parser directives of a container file: BuildKit reads them only from the lines at the top of the file,
     * before any comment, blank line, instruction or unknown directive. A JSON file gets '{' as its 'syntax',
     * since BuildKit reads its frontend from it. Like BuildKit, the 'syntax' is its first word, and is also read
     * after a shebang ({@code #!}) first line, which ends the directives for the rest of the file.
     *
     * @param file The container file content, optionally starting with a byte order mark
     * @return The directives by lower case name e.g. {@code [syntax: 'docker/dockerfile:1', escape: '`']},
     *      empty when there is none
     */
    static Map<String,String> containerFileDirectives(String file) {
        final lines = stripBom(file ?: '').readLines()
        if( lines.join('\n').trim().startsWith('{') )
            return [syntax: '{'] as Map<String,String>
        final result = directives(lines)
        // BuildKit skips a shebang line only when it looks for the frontend
        if( lines && lines[0].startsWith('#!') )
            result.putAll(directives(lines.drop(1)).subMap(['syntax']))
        return result
    }

    /**
     * @param lines The lines of a container file
     * @return The directives of the leading lines, by lower case name
     */
    static private Map<String,String> directives(List<String> lines) {
        return lines.takeWhile(it -> directive(it) != null).collect(it -> directive(it))
                .collectEntries(it -> [(it[0]): it[0]=='syntax' ? it[1].tokenize(' \t')[0] : it[1]]) as Map<String,String>
    }

    /**
     * @return The name, in lower case, and the value of a directive BuildKit knows, or {@code null} when the
     *      line is not one
     */
    static private List<String> directive(String line) {
        final m = DIRECTIVE.matcher(line)
        final key = m.matches() ? m.group(1).toLowerCase() : null
        return key in DIRECTIVE_KEYS ? [key, m.group(2).trim()] : null
    }

    /**
     * @return The parser directive lines at the top of the file, up to the first line that is not one
     */
    static private List<String> directiveLines(String file) {
        return stripBom(file ?: '').readLines().takeWhile(it -> directive(it) != null)
    }

    /**
     * Find the images a container file reads: the FROM images, and the images of COPY/ADD --from and RUN --mount
     * flags. The file is read the way BuildKit does: parser directives only at the top, comment and blank lines
     * dropped inside a continued line, and build arguments replaced by their default value, with the global ones
     * for FROM and the stage ones for the flags. A Wave build gets no build argument other than the automatic
     * platform ones, which are set from the target platform.
     *
     * This is a best-effort check: an image the build reads in another way, e.g. through a custom frontend or an
     * ONBUILD trigger of a base image, is not found. The {@code # syntax} frontend is checked on its own, see
     * {@link #containerFileDirectives(java.lang.String)}. A value that comes back with a {@code $}, a quote, a
     * backslash or a brace was not fully read and must be rejected by the caller.
     *
     * @param file The container file content
     * @param singularity Whether it is a Singularity definition file
     * @param platform The target platform e.g. {@code linux/amd64}, setting the automatic platform arguments
     * @return The image names; stage names are included
     */
    static List<String> containerFileImages(String file, boolean singularity, String platform=null) {
        if( !file )
            return []
        if( singularity )
            return singularityImages(stripBom(file))
        final escape = containerFileDirectives(file).get('escape') == '`' ? '`' : '\\'
        // the global scope first, then one scope per stage
        final List<Map<String,String>> scopes = [platformArgs(platform)]
        final result = new ArrayList<String>()
        for( List<String> words : logicalLines(file, escape).collect(it -> it.trim().tokenize()) ) {
            final instruction = words[0].toUpperCase()
            if( instruction == 'ARG' )
                scopes.last().putAll(argValues(words, scopes.first(), scopes.last()))
            if( instruction == 'FROM' ) {
                result.add(expandArgs(fromImage(words), scopes.first()))
                scopes.add(new HashMap<String,String>())
            }
            result.addAll(flagImages(words).collect(it -> expandArgs(it, scopes.last())))
        }
        return result
    }

    /**
     * Find the base images of a Dockerfile: the image of each FROM instruction that is not {@code scratch} nor the
     * name of an earlier stage, with the platform BuildKit pulls it for. The file is read as in
     * {@link #containerFileImages(java.lang.String, boolean, java.lang.String)}.
     *
     * @param file The Dockerfile content
     * @param platform The target platform e.g. {@code linux/amd64}, setting the automatic platform arguments
     * @return One {@code [image, platform]} pair per base image; the platform is the value of the {@code --platform}
     *      flag, or {@code null} when the instruction has none and the image is pulled for the target platform
     */
    static List<List<String>> containerFileBaseImages(String file, String platform=null) {
        if( !file )
            return []
        final escape = containerFileDirectives(file).get('escape') == '`' ? '`' : '\\'
        final global = platformArgs(platform)
        final stages = new HashSet<String>()
        final result = new ArrayList<List<String>>()
        boolean seenFrom = false
        for( List<String> words : logicalLines(file, escape).collect(it -> it.trim().tokenize()) ) {
            final instruction = words[0].toUpperCase()
            // only the global arguments, declared before the first FROM, apply to a FROM instruction
            if( instruction == 'ARG' && !seenFrom )
                global.putAll(argValues(words, global, global))
            if( instruction != 'FROM' )
                continue
            seenFrom = true
            final image = expandArgs(fromImage(words), global)
            final flag = words.drop(1).find(it -> it.toLowerCase().startsWith('--platform='))
            // a stage name is matched without regard to case, as BuildKit does
            if( image && image.toLowerCase() != 'scratch' && image.toLowerCase() !in stages )
                result.add([image, flag ? expandArgs(unquote(flag.substring(flag.indexOf('=')+1)), global) : null])
            final as = words.findIndexOf(it -> it.equalsIgnoreCase('AS'))
            if( as > 0 && as+1 < words.size() )
                stages.add(words[as+1].toLowerCase())
        }
        return result
    }

    /**
     * The logical lines of a Dockerfile: the parser directives at the top are skipped, comment and blank lines
     * are dropped, also inside a continued line, and continued lines are joined. As in BuildKit, a line continues
     * when it ends with the escape character not preceded by another one, and the next line is appended with
     * no separator
     *
     * @param file The container file content
     * @param escape The escape character that continues a line, {@code \} or {@code `}
     * @return One line per instruction
     */
    static private List<String> logicalLines(String file, String escape) {
        final content = stripBom(file)
        return content.readLines()
                .drop(directiveLines(content).size())
                .findAll(it -> it.trim() && !it.trim().startsWith('#'))
                .collect(it -> it.stripTrailing())
                .join('\n')
                .replaceAll(continuation(escape), '\$1')
                .readLines()
    }

    /**
     * BuildKit's line continuation rule, see {@code lineContinuationRegex} in its {@code parser.go}
     *
     * @param escape The escape character, {@code \} or {@code `}
     * @return A pattern for the escape character that ends a line and the line break after it, keeping the
     *      character before it in group 1
     */
    static private String continuation(String escape) {
        final e = escape == '\\' ? '\\\\' : escape
        return "(?m)([^${e}])${e}\\n|^${e}\\n"
    }

    /**
     * The values of an ARG instruction: its default, expanded where it is declared as BuildKit does, or for a name
     * without one the global value
     *
     * @param words The words of the instruction, the first being {@code ARG}
     * @param global The global and automatic arguments
     * @param scope The arguments declared before it in the same scope
     * @return The argument values by name; a name without a value anywhere is left out
     */
    static private Map<String,String> argValues(List<String> words, Map<String,String> global, Map<String,String> scope) {
        final Map<String,String> result = new HashMap<>()
        for( String it : words.drop(1) ) {
            final p = it.indexOf('=')
            final value = p>0 ? expandArgs(unquote(it.substring(p+1)), scope) : global.get(it)
            if( value != null )
                result.put(p>0 ? it.substring(0,p) : it, value)
        }
        return result
    }

    /**
     * @param words The words of a FROM instruction e.g. {@code [FROM, --platform=linux/amd64, alpine, AS, base]}
     * @return The image, the first word that is not a flag, or an empty string when there is none
     */
    static private String fromImage(List<String> words) {
        return words.drop(1).find(it -> !it.startsWith('--')) ?: ''
    }

    /**
     * The images of the flags right after the instruction, e.g. 'COPY --from=x' or 'ONBUILD RUN --mount=...':
     * a '--from=' in the command that follows is the command's own
     *
     * @param words The words of the instruction
     * @return The images of its {@code --from} and {@code --mount ... from=} flags, unquoted but not expanded
     */
    static private List<String> flagImages(List<String> words) {
        return words.drop(words[0].equalsIgnoreCase('ONBUILD') ? 2 : 1)
                .takeWhile(it -> it.startsWith('--'))
                .findResults(it -> {
                    final m = FROM_OPTION.matcher(it)
                    return m.find() ? unquote(m.group(1) ?: m.group(2)) : null
                }) as List<String>
    }

    /**
     * The images of a Singularity file: each stage starts with its own 'Bootstrap:' header, read up to its first
     * section, and gives one image
     *
     * @param file The Singularity definition file content
     * @return One image per stage that has a 'From:' keyword
     */
    static private List<String> singularityImages(String file) {
        return SINGULARITY_STAGE.split(file).toList()
                .collect(it -> singularityImage(it.readLines().takeWhile(line -> !line.trim().startsWith('%'))))
                .findAll() as List<String>
    }

    /**
     * @param header The header lines of one stage
     * @return Its image, prefixed by the 'Registry' and 'Namespace' keywords and without a {@code docker://}
     *      scheme, or {@code null} when it has no 'From' keyword
     */
    static private String singularityImage(List<String> header) {
        final Map<String,String> keys = header.collectEntries(it -> {
            final m = SINGULARITY_HEADER.matcher(it)
            return m.find() ? [(m.group(1).toLowerCase()): m.group(2)] : [:]
        }) as Map<String,String>
        final from = keys.get('from')
        if( !from )
            return null
        // e.g. 'From: docker://ubuntu'; the 'Registry' and 'Namespace' keywords say where it comes from
        final image = from.contains('://') ? from.substring(from.indexOf('://')+3) : from
        return [keys.get('registry'), keys.get('namespace'), image].findAll().join('/')
    }

    /**
     * The automatic platform arguments BuildKit sets: TARGETPLATFORM, TARGETOS, TARGETARCH and TARGETVARIANT,
     * and the BUILD* ones, which are taken from the target platform too
     *
     * @param platform The target platform e.g. {@code linux/arm64/v8}, a list for a multi-platform build
     * @return The arguments by name, empty when no platform is given
     */
    static private Map<String,String> platformArgs(String platform) {
        if( !platform )
            return new HashMap<String,String>()
        // a multi-platform build is checked with its first platform: each one sets the same arguments
        final value = platform.tokenize(',')[0].trim()
        final parts = value.tokenize('/')
        final values = [PLATFORM: value, OS: parts[0], ARCH: parts[1], VARIANT: parts[2]].findAll(it -> it.value)
        return ['TARGET', 'BUILD'].collectEntries(prefix -> values.collectEntries(it -> [(prefix + it.key): it.value])) as Map<String,String>
    }

    /**
     * @return The value without a leading byte order mark
     */
    static private String stripBom(String value) {
        return value.startsWith('\uFEFF') ? value.substring(1) : value
    }

    /**
     * @return The value without the double or single quotes around it
     */
    static private String unquote(String value) {
        final quoted = value.length()>=2 && (value.startsWith('"') && value.endsWith('"') || value.startsWith("'") && value.endsWith("'"))
        return quoted ? value.substring(1, value.length()-1) : value
    }

    /**
     * Replace the build argument references of a value, the way BuildKit does for an image name: an unset
     * argument becomes an empty string, unless a {@code :-} default is given
     *
     * @param value The value e.g. {@code ${REGISTRY:-quay.io}/user/image:$TAG}
     * @param args The argument values in scope
     * @return The expanded value; a form BuildKit supports and this method does not, e.g. {@code ${NAME%suffix}},
     *      is left as is, so the caller sees a {@code $} in it
     * @throws BadRequestException When the expansion makes the value longer than any image name
     */
    static protected String expandArgs(String value, Map<String,String> args) {
        // one round: the argument values are already expanded where they are declared
        final result = ARG_REF.matcher(value).replaceAll(m -> {
            final current = args.get(m.group(1) ?: m.group(4))
            final String replacement = m.group(2) == '-' ? (current ?: m.group(3))
                    : m.group(2) == '+' ? (current ? m.group(3) : '')
                    : (current ?: '')
            return java.util.regex.Matcher.quoteReplacement(replacement)
        })
        if( result.length() > Math.max(MAX_ARG_LENGTH, value.length()) )
            throw new BadRequestException("Container file not allowed - a build argument expands to more than ${MAX_ARG_LENGTH} characters")
        return result
    }
}
