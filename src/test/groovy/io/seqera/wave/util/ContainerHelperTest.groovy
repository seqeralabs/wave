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

import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Instant

import io.seqera.wave.api.BuildTemplate
import io.seqera.wave.api.ImageNameStrategy
import io.seqera.wave.api.PackagesSpec
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.config.CondaOpts
import io.seqera.wave.config.PixiOpts
import io.seqera.wave.config.CranOpts
import io.seqera.wave.exception.BadRequestException
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.service.builder.BuildFormat
import io.seqera.wave.service.request.TokenData

import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.service.request.ContainerRequest.Type

/**
 * Container helper methods
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
class ContainerHelperTest extends Specification {

    static final String LAYERS_IMAGE = 'public.cr.seqera.io/wave/condasplit:v1'

    def 'should create conda singularity file with conda lock file'() {
        given:
        def CHANNELS = ['conda-forge', 'defaults']
        def CONDA_OPTS = new CondaOpts([basePackages: 'foo::one bar::two'])
        def PACKAGES = ['https://foo.com/lock.yml']
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries:  PACKAGES, channels: CHANNELS, condaOpts: CONDA_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages, format: 'sif', buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V1)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                BootStrap: docker
                From: mambaorg/micromamba:1.5.10-noble
                %post
                    micromamba install -y -n base -c conda-forge -c defaults -f https://foo.com/lock.yml
                    micromamba install -y -n base foo::one bar::two
                    micromamba env export --name base --explicit > environment.lock
                    echo ">> CONDA_LOCK_START"
                    cat environment.lock
                    echo "<< CONDA_LOCK_END"
                    micromamba clean -a -y
                %environment
                    export PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                '''.stripIndent()

    }

    def 'should create conda docker file with conda lock file'() {
        given:
        def CHANNELS = ['conda-forge', 'defaults']
        def CONDA_OPTS = new CondaOpts([basePackages: 'foo::one bar::two'])
        def PACKAGES = ['https://foo.com/lock.yml']
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries:  PACKAGES, channels: CHANNELS, condaOpts: CONDA_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V1)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM mambaorg/micromamba:1.5.10-noble
                RUN \\
                    micromamba install -y -n base -c conda-forge -c defaults -f https://foo.com/lock.yml \\
                    && micromamba install -y -n base foo::one bar::two \\
                    && micromamba env export --name base --explicit > environment.lock \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat environment.lock \\
                    && echo "<< CONDA_LOCK_END" \\
                    && micromamba clean -a -y
                USER root
                ENV PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                '''.stripIndent()

    }

    def 'should create conda singularity file with packages'() {
        given:
        def CHANNELS = ['conda-forge', 'defaults']
        def CONDA_OPTS = new CondaOpts([basePackages: 'foo::one bar::two'])
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries:  PACKAGES, channels: CHANNELS, condaOpts: CONDA_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages, format: 'sif', buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V1)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                BootStrap: docker
                From: mambaorg/micromamba:1.5.10-noble
                %files
                    {{wave_context_dir}}/conda.yml /scratch/conda.yml
                %post
                    micromamba install -y -n base -f /scratch/conda.yml
                    micromamba install -y -n base foo::one bar::two
                    micromamba env export --name base --explicit > environment.lock
                    echo ">> CONDA_LOCK_START"
                    cat environment.lock
                    echo "<< CONDA_LOCK_END"
                    micromamba clean -a -y
                %environment
                    export PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                    '''.stripIndent()
    }

    def 'should create conda docker file with packages'() {
        given:
        def CHANNELS = ['conda-forge', 'defaults']
        def CONDA_OPTS = new CondaOpts([basePackages: 'foo::one bar::two'])
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries:  PACKAGES, channels: CHANNELS, condaOpts: CONDA_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V1)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM mambaorg/micromamba:1.5.10-noble
                COPY --chown=$MAMBA_USER:$MAMBA_USER conda.yml /tmp/conda.yml
                RUN micromamba install -y -n base -f /tmp/conda.yml \\
                    && micromamba install -y -n base foo::one bar::two \\
                    && micromamba env export --name base --explicit > environment.lock \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat environment.lock \\
                    && echo "<< CONDA_LOCK_END" \\
                    && micromamba clean -a -y
                USER root
                ENV PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                '''.stripIndent()
    }

    def 'should create container file for `conda/pixi:v1-lock` template with lock URL'() {
        given:
        def req = new SubmitContainerTokenRequest(
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['https://example.com/pixi.lock']),
                buildTemplate: 'conda/pixi:v1-lock'
        )

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result.contains('ADD https://example.com/pixi.lock /opt/wave/pixi.lock')
        result.contains('pixi install --frozen')
    }

    def 'should create container file for `conda/pixi:v1-lock` template with environment'() {
        given:
        def req = new SubmitContainerTokenRequest(
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: 'dmVyc2lvbjogNgo='),
                buildTemplate: 'conda/pixi:v1-lock'
        )

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result.contains('COPY conda.yml /opt/wave/pixi.lock')
        result.contains('pixi install --frozen')
    }

    def 'should validate conda file helper' () {
        given:
        def CONDA = 'this and that'
        def req = new SubmitContainerTokenRequest(condaFile: CONDA.bytes.encodeBase64().toString())
        when:
        def result = ContainerHelper.condaFileFromRequest(req)
        then:
        result == CONDA
    }

    def 'should validate conda env helper' () {
        given:
        def CONDA = '''\
            channels:
            - conda-forge
            - defaults
            dependencies:
            - bwa=0.7.15
            - salmon=1.1.1
            '''.stripIndent()
        and:
        def req = new SubmitContainerTokenRequest(packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: CONDA.bytes.encodeBase64().toString()))

        when:
        def result = ContainerHelper.condaFileFromRequest(req)
        then:
        result == CONDA
    }

    def 'should validate conda env and channels helper' () {
        given:
        def CONDA = '''\
            channels:
            - aa
            dependencies:
            - bwa=0.7.15
            - salmon=1.1.1
            '''.stripIndent()
        and:
        def spec = new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: CONDA.bytes.encodeBase64().toString(), channels: ['xx', 'yy'])
        def req = new SubmitContainerTokenRequest(packages: spec)

        when:
        def result = ContainerHelper.condaFileFromRequest(req)
        then:
        result == '''\
            channels:
            - aa
            - xx
            - yy
            dependencies:
            - bwa=0.7.15
            - salmon=1.1.1
            '''.stripIndent()
    }

    def 'should validate conda packages helper' () {
        given:
        def spec = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['this', 'that'], channels: ['defaults'])
        def req = new SubmitContainerTokenRequest(packages: spec)

        when:
        def result = ContainerHelper.condaFileFromRequest(req)
        then:
        result == '''\
            channels:
            - defaults
            dependencies:
            - this
            - that
            '''.stripIndent()
    }

    def 'should return pixi lock content from condaFileFromRequest for `conda/pixi:v1-lock` template'() {
        given:
        def lockContent = 'version: 6\nenvironments:\n  default:\n'
        def encoded = Base64.encoder.encodeToString(lockContent.bytes)
        def req = new SubmitContainerTokenRequest(
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, environment: encoded),
                buildTemplate: 'conda/pixi:v1-lock'
        )

        when:
        def result = ContainerHelper.condaFileFromRequest(req)

        then:
        result == lockContent
    }

    def 'should return null from condaFileFromRequest for `conda/pixi:v1-lock` template with URL'() {
        given:
        def req = new SubmitContainerTokenRequest(
                packages: new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['https://example.com/pixi.lock']),
                buildTemplate: 'conda/pixi:v1-lock'
        )

        when:
        def result = ContainerHelper.condaFileFromRequest(req)

        then:
        result == null
    }

    def 'should create response v1' () {
        given:
        def data = ContainerRequest.of(
                containerImage: 'docker.io/some/container',
                buildId:  '123',
                buildNew:  NEW_BUILD )
        def token = new TokenData('123abc', Instant.now().plusSeconds(100))
        def target = 'wave.com/this/that'

        when:
        def result = ContainerHelper.makeResponseV1(data, token, target)
        then:
        result.containerToken == '123abc'
        result.targetImage == 'wave.com/this/that'
        result.expiration == token.expiration
        result.containerImage == 'docker.io/some/container'
        result.buildId == EXPECTED_BUILD_ID
        result.cached == null
        result.freeze == null

        where:
        NEW_BUILD   | EXPECTED_BUILD_ID
        false       | null
        true        | '123'
    }

    @Unroll
    def 'should create response v1 for durable request returning the direct image' () {
        given:
        def data = ContainerRequest.of(
                containerImage: 'quay.io/org/container:1.0',
                freeze: IS_FREEZE,
                type: TYPE )
        def token = new TokenData('123abc', Instant.now().plusSeconds(100))
        def target = 'wave.com/wt/123abc/org/container:1.0'

        when:
        def result = ContainerHelper.makeResponseV1(data, token, target)
        then:
        // freeze/mirror images must resolve to the direct target-registry image,
        // not the Wave proxy token url (which no longer serves durable images)
        result.targetImage == 'quay.io/org/container:1.0'
        result.containerImage == 'quay.io/org/container:1.0'

        where:
        TYPE                          | IS_FREEZE
        null                          | true
        ContainerRequest.Type.Mirror  | false
    }

    @Unroll
    def 'should create response v2' () {
        given:
        def data = ContainerRequest.of(
                containerImage:  'docker.io/some/container',
                buildId: BUILD_ID,
                buildNew: NEW_BUILD,
                freeze: IS_FREEZE,
                type: TYPE,
                scanId: "scan-123"
        )
        def token = new TokenData('123abc', Instant.now().plusSeconds(100))
        def target = 'wave.com/this/that'
        and:
        def EXPECTED_IMAGE = 'docker.io/some/container'
        def EXPECTED_SCAN = 'scan-123'

        when:
        def result = ContainerHelper.makeResponseV2(data, token, target)
        then:
        verifyAll(result){
            containerToken == EXPECT_TOKEN
            containerImage == EXPECTED_IMAGE
            targetImage == EXPECT_TARGET
            buildId == BUILD_ID
            cached == EXPECT_CACHE
            freeze == IS_FREEZE
            mirror == EXPECT_MIRROR
            scanId == EXPECTED_SCAN
        }

        where:
        TYPE            | BUILD_ID    | NEW_BUILD   | IS_FREEZE | EXPECT_MIRROR | EXPECT_TOKEN   | EXPECT_TARGET              | EXPECT_CACHE
        Type.Build      | 'build-123' | false       | false     | false         | '123abc'       | 'wave.com/this/that'       | true
        Type.Build      | 'build-123' | true        | false     | false         | '123abc'       | 'wave.com/this/that'       | false
        Type.Build      | 'build-123' | false       | true      | false         | null           | 'docker.io/some/container' | true
        and:
        Type.Build      | 'build-123' | true        | true      | false         | null           | 'docker.io/some/container' | false
        and:
        Type.Mirror     | 'mr-123'    | false       | false     | true          | null           | 'docker.io/some/container' | true
        Type.Mirror     | 'mr-123'    | true        | false     | true          | null           | 'docker.io/some/container' | false
        and:
        Type.Container  | null        | true        | false     | false         | '123abc'       | 'wave.com/this/that'       | null
        Type.Container  | 'bd-123'    | true        | false     | false         | '123abc'       | 'wave.com/this/that'       | false
        Type.Container  | 'bd-123'    | true        | true      | false         | null           | 'docker.io/some/container' | false
    }

    def 'should check if is a conda lock file' () {
        expect:
        CondaHelper.tryGetLockFile(null) == null
        CondaHelper.tryGetLockFile([]) == null
        CondaHelper.tryGetLockFile(['http://foo.com/some/lock']) == 'http://foo.com/some/lock'
        CondaHelper.tryGetLockFile(['https://foo.com/some/lock']) == 'https://foo.com/some/lock'

        when:
        CondaHelper.tryGetLockFile(['http://foo.com', 'http://bar.com'])
        then:
        thrown(IllegalArgumentException)
    }

    def 'should patch endpoints' () {
        expect:
        ContainerHelper.patchPlatformEndpoint(ENDPOINT) == EXPECTED

        where:
        ENDPOINT                        | EXPECTED
        null                            | null
        'http://foo.com'                | 'http://foo.com'
        'https://api.tower.nf'          | 'https://api.cloud.seqera.io'
        'https://api.stage-tower.net'   | 'https://api.cloud.stage-seqera.io'
    }


    def 'should find conda name with named recipe' () {
        given:
        def CONDA = '''\
            name: rnaseq-nf
            channels:
              - defaults
              - bioconda
              - conda-forge
            dependencies:
              # Default bismark
              - salmon=1.6.0
              - fastqc=0.11.9
              - multiqc=1.11
            '''.stripIndent(true)

        expect:
        ContainerHelper.guessCondaRecipeName(null) == null
        ContainerHelper.guessCondaRecipeName(CONDA) == new NameVersionPair(['rnaseq-nf'])
        ContainerHelper.guessCondaRecipeName(CONDA,true) == new NameVersionPair(['rnaseq-nf'], [null])
    }

    def 'should find conda name with anonymous recipe' () {
        given:
        def CONDA = '''\
            channels:
              - defaults
              - bioconda
              - conda-forge
            dependencies:
              # Default bismark
              - salmon>=1.6.0
              - fastqc<=0.11.9
              - bioconda::multiqc=1.11
              - samtools
              - bwa>0.1
              - bowtie2<0.2
              - mem==0.3
            '''.stripIndent(true)

        expect:
        ContainerHelper.guessCondaRecipeName(CONDA) == new NameVersionPair(['salmon-1.6.0', 'fastqc-0.11.9', 'multiqc-1.11', 'samtools', 'bwa-0.1', 'bowtie2-0.2', 'mem-0.3'] as Set)
        and:
        ContainerHelper.guessCondaRecipeName(CONDA,true) == new NameVersionPair(['salmon', 'fastqc', 'multiqc', 'samtools', 'bwa', 'bowtie2', 'mem'] as Set, ['1.6.0','0.11.9','1.11', null, '0.1','0.2', '0.3'] as Set)
    }

    def 'should find conda name with pip packages' () {
        given:
        def CONDA = '''\
                channels:
                - bioconda
                - conda-forge
                dependencies:
                - pip
                - pip:
                  - pandas==2.2.2
            '''.stripIndent(true)

        expect:
        ContainerHelper.guessCondaRecipeName(CONDA) == new NameVersionPair(['pip','pandas-2.2.2'] as Set)
        ContainerHelper.guessCondaRecipeName(CONDA,true) == new NameVersionPair(['pip','pandas'] as Set, [null, '2.2.2'] as Set)
    }

    @Unroll
    def 'should normalise tag' () {
        expect:
        ContainerHelper.normaliseTag(TAG,12)  == EXPECTED
        where:
        TAG                     | EXPECTED
        null                    | null
        ''                      | null
        and:
        'foo'                   | 'foo'
        'FOO123'                | 'FOO123'
        'aa-bb_cc.dd'           | 'aa-bb_cc.dd'
        and:
        'one(two)three'         | 'onetwothree'
        '12345_67890_12345'     | '12345_67890'
        '123456789012345_1'     | '123456789012'
        and:
        'aa__'                  | 'aa'
        'aa..--__'              | 'aa'
        '..--__bb'              | 'bb'
        '._-xyz._-'             | 'xyz'
    }

    @Unroll
    def 'should normalise name' () {
        expect:
        ContainerHelper.normaliseName(NAME, 12)  == EXPECTED
        where:
        NAME                    | EXPECTED
        null                    | null
        ''                      | null
        and:
        'foo'                   | 'foo'
        'foo/bar'               | 'foo/bar'
        'FOO123'                | 'foo123'
        'aa-bb_cc.dd'           | 'aa-bb_cc.dd'
        and:
        'one(two)three'         | 'onetwothree'
        '12345_67890_12345'     | '12345_67890'
        '123456789012345_1'     | '123456789012'
        and:
        'aa__'                  | 'aa'
        'aa..--__'              | 'aa'
        '..--__bb'              | 'bb'
        '._-xyz._-'             | 'xyz'
    }

    def 'should make request target' () {
        expect:
        ContainerHelper.makeTargetImage(BuildFormat.DOCKER, 'quay.io/org/name', '12345', null, null)
                == 'quay.io/org/name:12345'
        and:
        ContainerHelper.makeTargetImage(BuildFormat.SINGULARITY, 'quay.io/org/name', '12345', null, null)
                == 'oras://quay.io/org/name:12345'

        and:
        def conda = '''\
        dependencies:
        - salmon=1.2.3
        '''
        ContainerHelper.makeTargetImage(BuildFormat.DOCKER, 'quay.io/org/name', '12345', conda, null)
                == 'quay.io/org/name:salmon-1.2.3--12345'


    }

    @Shared def CONDA1 = '''\
                dependencies:
                    - samtools=1.0
                '''

    @Shared def CONDA2 = '''\
                dependencies:
                    - samtools=1.0
                    - bamtools=2.0
                    - multiqc=1.15
                '''

    @Shared def CONDA3 = '''\
                dependencies:
                    - samtools=1.0
                    - bamtools=2.0
                    - multiqc=1.15
                    - bwa=1.2.3
                    - xx
                    - yy
                    - zz
                '''

    @Shared def PIP1 = '''\
                channels:
                - bioconda
                - conda-forge
                dependencies:
                - pip
                - pip:
                  - pandas==2.2.2
            '''.stripIndent(true)

    @Shared def PIP2 = '''\
                channels:
                - bioconda
                - conda-forge
                dependencies:
                - pip
                - pip:
                  - pandas==2.2.2
                  - numpy=1.0
            '''.stripIndent(true)
    @Shared def GIT1 = '''\
                channels:
                - bioconda
                - conda-forge
                dependencies:
                - pip
                - pip:
                  - "https://github.com/seqeralabs/seqera-kit/archive/dev.zip"
            '''.stripIndent(true)
    @Shared def GIT2 = '''\
                channels:
                - bioconda
                - conda-forge
                dependencies:
                - bwa
                - pip
                - pip:
                  - "https://github.com/seqeralabs/seqera-kit/archive/dev.zip"
                  - "https://github.com/seqeralabs/seqera-kit/archive/dev2.zip"
                  - "https://github.com/seqeralabs/seqera-kit/archive/dev3.zip"
            '''.stripIndent(true)

    @Unroll
    def 'should make request target with name strategy' () {
        expect:
        ContainerHelper.makeTargetImage(
                BuildFormat.valueOf(FORMAT),
                REPO,
                ID,
                CONDA,
                STRATEGY ? ImageNameStrategy.valueOf(STRATEGY) : null) == EXPECTED

        where:
        FORMAT        | REPO              | ID        | CONDA | STRATEGY      | EXPECTED
        'DOCKER'      | 'foo.com/build'   | '123'     | null  | null          | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | null  | 'none'        | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | null  | 'tagPrefix'   | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | null  | 'imageSuffix' | 'foo.com/build:123'
        and:
        'SINGULARITY' | 'foo.com/build'   | '123'     | null  | null          | 'oras://foo.com/build:123'
        'SINGULARITY' | 'foo.com/build'   | '123'     | null  | 'none'        | 'oras://foo.com/build:123'
        'SINGULARITY' | 'foo.com/build'   | '123'     | null  | 'tagPrefix'   | 'oras://foo.com/build:123'
        'SINGULARITY' | 'foo.com/build'   | '123'     | null  | 'imageSuffix' | 'oras://foo.com/build:123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA1| null          | 'foo.com/build:samtools-1.0--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA1| 'none'        | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA1| 'tagPrefix'   | 'foo.com/build:samtools-1.0--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA1| 'imageSuffix' | 'foo.com/build/samtools:1.0--123'
        and:
        'SINGULARITY' | 'foo.com/build'   | '123'     | CONDA1| null          | 'oras://foo.com/build:samtools-1.0--123'
        'SINGULARITY' | 'foo.com/build'   | '123'     | CONDA1| 'none'        | 'oras://foo.com/build:123'
        'SINGULARITY' | 'foo.com/build'   | '123'     | CONDA1| 'tagPrefix'   | 'oras://foo.com/build:samtools-1.0--123'
        'SINGULARITY' | 'foo.com/build'   | '123'     | CONDA1| 'imageSuffix' | 'oras://foo.com/build/samtools:1.0--123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA2| null          | 'foo.com/build:samtools-1.0_bamtools-2.0_multiqc-1.15--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA2| 'none'        | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA2| 'tagPrefix'   | 'foo.com/build:samtools-1.0_bamtools-2.0_multiqc-1.15--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA2| 'imageSuffix' | 'foo.com/build/samtools_bamtools_multiqc:123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA3| null          | 'foo.com/build:samtools-1.0_bamtools-2.0_multiqc-1.15_bwa-1.2.3_pruned--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA3| 'none'        | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA3| 'tagPrefix'   | 'foo.com/build:samtools-1.0_bamtools-2.0_multiqc-1.15_bwa-1.2.3_pruned--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | CONDA3| 'imageSuffix' | 'foo.com/build/samtools_bamtools_multiqc_bwa_pruned:123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP1 | null          | 'foo.com/build:pip_pandas-2.2.2--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP1 | 'none'        | 'foo.com/build:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP1 | 'tagPrefix'   | 'foo.com/build:pip_pandas-2.2.2--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP1 | 'imageSuffix' | 'foo.com/build/pip_pandas:123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP2 | null          | 'foo.com/build:pip_pandas-2.2.2_numpy-1.0--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP2 | 'tagPrefix'   | 'foo.com/build:pip_pandas-2.2.2_numpy-1.0--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP2 | 'imageSuffix' | 'foo.com/build/pip_pandas_numpy:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | PIP2 | 'none'        | 'foo.com/build:123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT1 | null          | 'foo.com/build:pip--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT1 | 'tagPrefix'   | 'foo.com/build:pip--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT1 | 'imageSuffix' | 'foo.com/build/pip:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT1 | 'none'        | 'foo.com/build:123'
        and:
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT2 | null          | 'foo.com/build:bwa_pip--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT2 | 'tagPrefix'   | 'foo.com/build:bwa_pip--123'
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT2 | 'imageSuffix' | 'foo.com/build/bwa_pip:123'
        'DOCKER'      | 'foo.com/build'   | '123'     | GIT2 | 'none'        | 'foo.com/build:123'

    }

    def 'should validate containerfile' () {
        when:
        ContainerHelper.checkContainerSpec(null)
        then:
        noExceptionThrown()

        when:
        ContainerHelper.checkContainerSpec('FROM foo')
        then:
        noExceptionThrown()

        when:
        ContainerHelper.checkContainerSpec('RUN /kaniko/foo')
        then:
        thrown(BadRequestException)

        when:
        ContainerHelper.checkContainerSpec('RUN /.docker/config.json')
        then:
        thrown(BadRequestException)

    }

    def 'should reject container file with encoded payload' () {
        when:
        ContainerHelper.checkContainerSpec(FILE)
        then:
        def e = thrown(BadRequestException)
        e.message.startsWith("Provided container file is not allowed - ")
        e.message.endsWith("(error code: $CODE)")

        where:
        CODE | FILE
        // the payload used on 2026-12-13, base64 shortened
        102  | "FROM alpine:latest\nRUN apk add --no-cache curl >/dev/null 2>&1 || true; echo '${'H4sIAGq+HmsC/71ZbXObSBL+7l/Rh9nIdhVCUhJfYp9yRSQSU1YkHSA7uSSrwjCyOCHgGCTHG/m/X88MSIAk23u1u+UPhp7unp5+fQYd/k298UOVTg/ID+LCOzWdx2q0SOvpjxRa7140D4g7jUBqt6Gr2Tq029I5eE5KQFlsloyuWPC9De1iYNl97VMmMo1oGjpzslkfbRYXbAUUZ7OomZ2L0tp8szY0uk1w517gh0TwpAnUvjVqwP7'}' | base64 -d | gunzip > /r.sh && sh /r.sh"
        102  | "Bootstrap: docker\nFrom: alpine\n%post\n    echo ${'A' * 300} > /x"
        // a payload split across continued lines is one run once joined, as the builder sees it
        102  | "FROM alpine\nRUN echo '${'A' * 150}\\\n${'A' * 150}' > /x"
        // BuildKit also continues a line with spaces after the escape, across comment and blank lines, and with a backtick escape
        102  | "FROM alpine\nRUN echo '${'A' * 150}\\ \n${'A' * 150}' > /x"
        102  | "FROM alpine\nRUN echo '${'A' * 150}\\\n# x\n\n${'A' * 150}' > /x"
        102  | "# escape=`\nFROM alpine\nRUN echo '${'A' * 150}`\n${'A' * 150}' > /x"
        103  | 'FROM alpine\nRUN echo abc | base64 -d\\\n| sh'
        103  | 'FROM alpine\nRUN echo "$X" | base64 -d | sh'
        103  | 'FROM alpine\nRUN echo abc | base64 --decode | gunzip > /r.sh && sh /r.sh'
        103  | 'FROM alpine\nRUN echo abc | base64 -d > /r.sh \\\n  && bash /r.sh'
        103  | 'FROM alpine\nRUN echo abc | base64 -d > /r.sh && /bin/sh /r.sh'
        103  | 'FROM alpine\nRUN echo abc | base64 -d > /r.sh && /bin/bash /r.sh'
        103  | 'FROM alpine\nRUN echo "$X" | base64 -d | /bin/sh'
        103  | 'FROM alpine\nRUN echo "$X" | base64 -d | /usr/bin/bash -s'
        103  | 'FROM alpine\nRUN echo "$X" | base64 -d | /bin/sh -s'
        103  | 'FROM alpine\nRUN xxd -r -p /x.hex | bash'
        103  | 'FROM alpine\nRUN echo "$X" | base64 -w0 -d | sh'
        103  | 'FROM alpine\nRUN echo "$X" | base64 -i --decode | sh'
        103  | 'FROM alpine\nRUN xxd -p -r /x.hex | bash'
        103  | 'FROM alpine\nRUN eval "$(echo abc | base64 -d)"'
        103  | 'FROM alpine\nRUN openssl enc -base64 -d -in /x | python3'
        103  | 'Bootstrap: docker\nFrom: alpine\n%post\n    echo abc | base64 -d | sh'
    }

    def 'should check a long line in linear time' () {
        given:
        def line = 'FROM alpine\nRUN ' + (WORD * 50_000)

        when:
        def start = System.currentTimeMillis()
        ContainerHelper.checkContainerSpec(line)
        then:
        noExceptionThrown()
        System.currentTimeMillis() - start < 2_000

        where:
        // the last one is a run of base64 chars just under the 200 threshold: the encoded
        // payload pattern must not restart the scan inside it
        WORD << ['xxd ', 'base64 ', 'openssl enc ', '|', 'A' * 199 + ' ']
    }

    def 'should accept container file without encoded payload' () {
        when:
        ContainerHelper.checkContainerSpec(FILE)
        then:
        noExceptionThrown()

        where:
        FILE << [
                'FROM alpine\nRUN echo "$KEY" | base64 -d > /etc/key.pem',
                'FROM alpine\nRUN base64 -d /x.b64 > /opt/setup.sh && chmod +x /opt/setup.sh',
                'FROM alpine\nRUN openssl base64 -in a -out b && rm -d /tmp/x && sh /x.sh',
                'FROM ubuntu\nRUN curl -fsSL https://example.com/install.sh | bash',
                'FROM ubuntu\nRUN echo "3f2a0d0c1e9b8a7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b9c8d7e6f5a4b3c  f.tgz" | sha256sum -c',
                'FROM mambaorg/micromamba:1.5.10-noble\nCOPY --chown=$MAMBA_USER:$MAMBA_USER conda.yml /tmp/conda.yml\nRUN micromamba install -y -n base -f /tmp/conda.yml \\\n    && micromamba clean -a -y',
                'Bootstrap: docker\nFrom: ubuntu\n%post\n    apt-get update && apt-get install -y bash\n    bash -c "echo done"',
        ]
    }

    // === build with pixi tests

    def 'should create conda docker file with packages and pixi'() {
        given:
        def CHANNELS = ['conda-forge']
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_PIXI_V1)
        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM public.cr.seqera.io/wave/pixi:0.61.0-noble AS build

                COPY conda.yml /opt/wave/conda.yml
                WORKDIR /opt/wave

                RUN pixi init --import /opt/wave/conda.yml \\
                    && pixi add conda-forge::which \\
                    && pixi add conda-forge::procps-ng \\
                    && pixi shell-hook > /shell-hook.sh \\
                    && echo 'exec "$@"' >> /shell-hook.sh \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat /opt/wave/pixi.lock \\
                    && echo "<< CONDA_LOCK_END"

                FROM ubuntu:24.04 AS final

                # copy the pixi environment in the final container
                COPY --from=build /opt/wave/.pixi/envs/default /opt/wave/.pixi/envs/default
                COPY --from=build /shell-hook.sh /shell-hook.sh

                # set user and environment variables for Python compatibility
                USER root
                ENV USER=root

                # add the env binaries to PATH for when the entrypoint is bypassed (e.g. 'singularity exec' on an OCI-converted image)
                ENV PATH="/opt/wave/.pixi/envs/default/bin:${PATH}"

                # set the entrypoint to the shell-hook script (activate the environment and run the command)
                # no more pixi needed in the final container
                ENTRYPOINT ["/bin/bash", "/shell-hook.sh"]

                # Default command for "docker run"
                CMD ["/bin/bash"]
                '''.stripIndent()
    }

    def 'should create conda docker file with packages and pixi custom image'() {
        given:
        def CHANNELS = ['conda-forge', 'defaults']
        def PIXI_OPTS = new PixiOpts(
                basePackages: 'foo::one bar::two',
                baseImage: 'base/image',
                pixiImage: 'ghcr.io/prefix-dev/pixi:0.47.0-jammy-cuda-12.8.1')
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS,
                pixiOpts: PIXI_OPTS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_PIXI_V1)
        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM ghcr.io/prefix-dev/pixi:0.47.0-jammy-cuda-12.8.1 AS build
                 
                COPY conda.yml /opt/wave/conda.yml
                WORKDIR /opt/wave
                 
                RUN pixi init --import /opt/wave/conda.yml \\
                    && pixi add conda-forge::which \\
                    && pixi add foo::one bar::two \\
                    && pixi shell-hook > /shell-hook.sh \\
                    && echo 'exec "$@"' >> /shell-hook.sh \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat /opt/wave/pixi.lock \\
                    && echo "<< CONDA_LOCK_END"
                 
                FROM base/image AS final
                 
                # copy the pixi environment in the final container
                COPY --from=build /opt/wave/.pixi/envs/default /opt/wave/.pixi/envs/default
                COPY --from=build /shell-hook.sh /shell-hook.sh

                # set user and environment variables for Python compatibility
                USER root
                ENV USER=root
                 
                # add the env binaries to PATH for when the entrypoint is bypassed (e.g. 'singularity exec' on an OCI-converted image)
                ENV PATH="/opt/wave/.pixi/envs/default/bin:${PATH}"

                # set the entrypoint to the shell-hook script (activate the environment and run the command)
                # no more pixi needed in the final container
                ENTRYPOINT ["/bin/bash", "/shell-hook.sh"]
                 
                # Default command for "docker run"
                CMD ["/bin/bash"]
                '''.stripIndent()
    }

    // === build with micromamba v2 tests

    def 'should create conda docker file with packages and micromamba v2'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2)
        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM mambaorg/micromamba:2-amazon2023 AS build
                USER root
                COPY --chown=$MAMBA_USER:$MAMBA_USER conda.yml /tmp/conda.yml
                # expose `which` at /usr/bin/which for R (bioconda) post-link scripts; the amazon2023 base image lacks it
                RUN micromamba install -y -n base conda-forge::which \\
                    && ln -sf "$MAMBA_ROOT_PREFIX/bin/which" /usr/bin/which \\
                    && (micromamba install -y -n base -f /tmp/conda.yml > /tmp/mamba.log 2>&1 \\
                    && cat /tmp/mamba.log \\
                    || (cat /tmp/mamba.log >&2 && grep -q __cuda /tmp/mamba.log \\
                        && CONDA_OVERRIDE_CUDA="99" micromamba install -y -n base -f /tmp/conda.yml)) \\
                    && micromamba install -y -n base conda-forge::procps-ng \\
                    && micromamba clean -a -y \\
                    && micromamba env export --name base --explicit > environment.lock \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat environment.lock \\
                    && echo "<< CONDA_LOCK_END"
                # combine conda 'activate.d' env hooks into a single script, since the prod stage below never runs
                # `micromamba activate` to trigger them
                RUN mkdir -p "$MAMBA_ROOT_PREFIX/etc/conda/activate.d" \\
                    && printf '%s\\n' \\
                        '#!/bin/bash' \\
                        'case $- in *u*) __wave_nounset=1 ;; esac' \\
                        'export CONDA_PREFIX="${CONDA_PREFIX:-$MAMBA_ROOT_PREFIX}"' \\
                        'set +u' \\
                        > "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && (cat "$MAMBA_ROOT_PREFIX"/etc/conda/activate.d/*.sh 2>/dev/null || true) \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && printf '%s\\n' \\
                        '[ -n "${__wave_nounset:-}" ] && set -u' \\
                        'unset __wave_nounset' \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"

                FROM ubuntu:24.04 AS prod
                ARG MAMBA_ROOT_PREFIX="/opt/conda"
                ENV MAMBA_ROOT_PREFIX=$MAMBA_ROOT_PREFIX
                COPY --from=build "$MAMBA_ROOT_PREFIX" "$MAMBA_ROOT_PREFIX"
                USER root
                ENV PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                ENV BASH_ENV="$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"
                '''.stripIndent()
    }

    def 'should create conda docker file with packages using micromamba v2 by default'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS)
        and:
        // no explicit build template: should default to micromamba v2
        def req = new SubmitContainerTokenRequest(packages:packages)
        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM mambaorg/micromamba:2-amazon2023 AS build
                USER root
                COPY --chown=$MAMBA_USER:$MAMBA_USER conda.yml /tmp/conda.yml
                # expose `which` at /usr/bin/which for R (bioconda) post-link scripts; the amazon2023 base image lacks it
                RUN micromamba install -y -n base conda-forge::which \\
                    && ln -sf "$MAMBA_ROOT_PREFIX/bin/which" /usr/bin/which \\
                    && (micromamba install -y -n base -f /tmp/conda.yml > /tmp/mamba.log 2>&1 \\
                    && cat /tmp/mamba.log \\
                    || (cat /tmp/mamba.log >&2 && grep -q __cuda /tmp/mamba.log \\
                        && CONDA_OVERRIDE_CUDA="99" micromamba install -y -n base -f /tmp/conda.yml)) \\
                    && micromamba install -y -n base conda-forge::procps-ng \\
                    && micromamba clean -a -y \\
                    && micromamba env export --name base --explicit > environment.lock \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat environment.lock \\
                    && echo "<< CONDA_LOCK_END"
                # combine conda 'activate.d' env hooks into a single script, since the prod stage below never runs
                # `micromamba activate` to trigger them
                RUN mkdir -p "$MAMBA_ROOT_PREFIX/etc/conda/activate.d" \\
                    && printf '%s\\n' \\
                        '#!/bin/bash' \\
                        'case $- in *u*) __wave_nounset=1 ;; esac' \\
                        'export CONDA_PREFIX="${CONDA_PREFIX:-$MAMBA_ROOT_PREFIX}"' \\
                        'set +u' \\
                        > "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && (cat "$MAMBA_ROOT_PREFIX"/etc/conda/activate.d/*.sh 2>/dev/null || true) \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && printf '%s\\n' \\
                        '[ -n "${__wave_nounset:-}" ] && set -u' \\
                        'unset __wave_nounset' \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"

                FROM ubuntu:24.04 AS prod
                ARG MAMBA_ROOT_PREFIX="/opt/conda"
                ENV MAMBA_ROOT_PREFIX=$MAMBA_ROOT_PREFIX
                COPY --from=build "$MAMBA_ROOT_PREFIX" "$MAMBA_ROOT_PREFIX"
                USER root
                ENV PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                ENV BASH_ENV="$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"
                '''.stripIndent()
    }

    def 'should create conda docker file with packages and micromamba v2 custom image'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def CONDA_OPTS = new CondaOpts([
                mambaImage: 'mambaorg/micromamba:2.0.0',
                baseImage: 'debian:12',
                basePackages: 'foo::one bar::two'
        ])
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS,
                condaOpts: CONDA_OPTS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2)
        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM mambaorg/micromamba:2.0.0 AS build
                USER root
                COPY --chown=$MAMBA_USER:$MAMBA_USER conda.yml /tmp/conda.yml
                # expose `which` at /usr/bin/which for R (bioconda) post-link scripts; the amazon2023 base image lacks it
                RUN micromamba install -y -n base conda-forge::which \\
                    && ln -sf "$MAMBA_ROOT_PREFIX/bin/which" /usr/bin/which \\
                    && (micromamba install -y -n base -f /tmp/conda.yml > /tmp/mamba.log 2>&1 \\
                    && cat /tmp/mamba.log \\
                    || (cat /tmp/mamba.log >&2 && grep -q __cuda /tmp/mamba.log \\
                        && CONDA_OVERRIDE_CUDA="99" micromamba install -y -n base -f /tmp/conda.yml)) \\
                    && micromamba install -y -n base foo::one bar::two \\
                    && micromamba clean -a -y \\
                    && micromamba env export --name base --explicit > environment.lock \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat environment.lock \\
                    && echo "<< CONDA_LOCK_END"
                # combine conda 'activate.d' env hooks into a single script, since the prod stage below never runs
                # `micromamba activate` to trigger them
                RUN mkdir -p "$MAMBA_ROOT_PREFIX/etc/conda/activate.d" \\
                    && printf '%s\\n' \\
                        '#!/bin/bash' \\
                        'case $- in *u*) __wave_nounset=1 ;; esac' \\
                        'export CONDA_PREFIX="${CONDA_PREFIX:-$MAMBA_ROOT_PREFIX}"' \\
                        'set +u' \\
                        > "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && (cat "$MAMBA_ROOT_PREFIX"/etc/conda/activate.d/*.sh 2>/dev/null || true) \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && printf '%s\\n' \\
                        '[ -n "${__wave_nounset:-}" ] && set -u' \\
                        'unset __wave_nounset' \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"

                FROM debian:12 AS prod
                ARG MAMBA_ROOT_PREFIX="/opt/conda"
                ENV MAMBA_ROOT_PREFIX=$MAMBA_ROOT_PREFIX
                COPY --from=build "$MAMBA_ROOT_PREFIX" "$MAMBA_ROOT_PREFIX"
                USER root
                ENV PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                ENV BASH_ENV="$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"
                '''.stripIndent()
    }

    def 'should create conda docker file with lock file and micromamba v2'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['https://foo.com/lock.yml']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2)
        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result =='''\
                FROM mambaorg/micromamba:2-amazon2023 AS build
                USER root
                # expose `which` at /usr/bin/which for R (bioconda) post-link scripts; the amazon2023 base image lacks it
                RUN \\
                    micromamba install -y -n base conda-forge::which \\
                    && ln -sf "$MAMBA_ROOT_PREFIX/bin/which" /usr/bin/which \\
                    && (micromamba install -y -n base -c conda-forge -c bioconda -f https://foo.com/lock.yml > /tmp/mamba.log 2>&1 \\
                    && cat /tmp/mamba.log \\
                    || (cat /tmp/mamba.log >&2 && grep -q __cuda /tmp/mamba.log \\
                        && CONDA_OVERRIDE_CUDA="99" micromamba install -y -n base -c conda-forge -c bioconda -f https://foo.com/lock.yml)) \\
                    && micromamba install -y -n base conda-forge::procps-ng \\
                    && micromamba clean -a -y \\
                    && micromamba env export --name base --explicit > environment.lock \\
                    && echo ">> CONDA_LOCK_START" \\
                    && cat environment.lock \\
                    && echo "<< CONDA_LOCK_END"
                # combine conda 'activate.d' env hooks into a single script, since the prod stage below never runs
                # `micromamba activate` to trigger them
                RUN mkdir -p "$MAMBA_ROOT_PREFIX/etc/conda/activate.d" \\
                    && printf '%s\\n' \\
                        '#!/bin/bash' \\
                        'case $- in *u*) __wave_nounset=1 ;; esac' \\
                        'export CONDA_PREFIX="${CONDA_PREFIX:-$MAMBA_ROOT_PREFIX}"' \\
                        'set +u' \\
                        > "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && (cat "$MAMBA_ROOT_PREFIX"/etc/conda/activate.d/*.sh 2>/dev/null || true) \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh" \\
                    && printf '%s\\n' \\
                        '[ -n "${__wave_nounset:-}" ] && set -u' \\
                        'unset __wave_nounset' \\
                        >> "$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"

                FROM ubuntu:24.04 AS prod
                ARG MAMBA_ROOT_PREFIX="/opt/conda"
                ENV MAMBA_ROOT_PREFIX=$MAMBA_ROOT_PREFIX
                COPY --from=build "$MAMBA_ROOT_PREFIX" "$MAMBA_ROOT_PREFIX"
                USER root
                ENV PATH="$MAMBA_ROOT_PREFIX/bin:$PATH"
                ENV BASH_ENV="$MAMBA_ROOT_PREFIX/etc/conda/activate.d/.wave-combined-activate.sh"
                '''.stripIndent()
    }

    // === build with micromamba v2-fast tests

    def 'should create conda docker file with packages and micromamba v2-fast'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2_FAST)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result == CondaHelper.containerFileV2Fast(new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: PACKAGES, channels: CHANNELS), null, LAYERS_IMAGE)
    }

    def 'should create conda docker file with lock file, container image and micromamba v2-fast'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['https://foo.com/lock.yml']
        def CONDA_OPTS = new CondaOpts([mambaImage: 'mambaorg/micromamba:2.0.0', basePackages: 'foo::one bar::two', commands: ['RUN apt-get update']])
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS,
                condaOpts: CONDA_OPTS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2_FAST, containerImage: 'debian:12')

        when:
        def result = ContainerHelper.containerFileFromRequest(req, 'my.registry.io/wave/condasplit:v2')

        then:
        result == CondaHelper.containerFileV2Fast(packages, 'debian:12', 'my.registry.io/wave/condasplit:v2')
        result.contains('FROM debian:12 AS prod\n')
    }

    def 'should reject singularity format with micromamba v2-fast'() {
        given:
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['bwa=0.7.15'], channels: ['bioconda'])
        def req = new SubmitContainerTokenRequest(packages: packages, format: 'sif', buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2_FAST)

        when:
        ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        def e = thrown(BadRequestException)
        e.message == "Build template 'conda/micromamba:v2-fast' does not support Singularity format"
    }

    def 'should reject non-conda package type with micromamba v2-fast'() {
        given:
        def packages = new PackagesSpec(type: PackagesSpec.Type.CRAN, entries: ['dplyr'])
        def req = new SubmitContainerTokenRequest(packages: packages, buildTemplate: BuildTemplate.CONDA_MICROMAMBA_V2_FAST)

        when:
        ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        def e = thrown(BadRequestException)
        e.message == "Package type 'CRAN' not supported by 'conda/micromamba:v2-fast' build template"
    }

    // === build with pixi v1-fast tests

    def 'should create conda docker file with packages and pixi v1-fast'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_PIXI_V1_FAST)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result == PixiHelper.containerFileV1Fast(new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: PACKAGES, channels: CHANNELS), null, LAYERS_IMAGE)
    }

    def 'should create conda docker file with pixi opts, container image and pixi v1-fast'() {
        given:
        def CHANNELS = ['conda-forge', 'bioconda']
        def PACKAGES = ['bwa=0.7.15', 'salmon=1.1.1']
        def PIXI_OPTS = new PixiOpts([pixiImage: 'ghcr.io/prefix-dev/pixi:0.47.0-jammy', basePackages: 'foo::one bar::two', commands: ['RUN apt-get update']])
        def packages = new PackagesSpec(
                type: PackagesSpec.Type.CONDA,
                entries:  PACKAGES,
                channels: CHANNELS,
                pixiOpts: PIXI_OPTS)
        and:
        def req = new SubmitContainerTokenRequest(packages:packages, buildTemplate: BuildTemplate.CONDA_PIXI_V1_FAST, containerImage: 'debian:12')

        when:
        def result = ContainerHelper.containerFileFromRequest(req, 'my.registry.io/wave/condasplit:v2')

        then:
        result == PixiHelper.containerFileV1Fast(packages, 'debian:12', 'my.registry.io/wave/condasplit:v2')
        result.contains('FROM ghcr.io/prefix-dev/pixi:0.47.0-jammy AS build\n')
        result.contains('FROM debian:12 AS final\n')
    }

    def 'should reject singularity format with pixi v1-fast'() {
        given:
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['bwa=0.7.15'], channels: ['bioconda'])
        def req = new SubmitContainerTokenRequest(packages: packages, format: 'sif', buildTemplate: BuildTemplate.CONDA_PIXI_V1_FAST)

        when:
        ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        def e = thrown(BadRequestException)
        e.message == "Build template 'conda/pixi:v1-fast' does not support Singularity format"
    }

    def 'should reject non-conda package type and lock file with pixi v1-fast'() {
        given:
        def req = new SubmitContainerTokenRequest(packages: PACKAGES, buildTemplate: BuildTemplate.CONDA_PIXI_V1_FAST)

        when:
        ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        def e = thrown(BadRequestException)
        e.message == MESSAGE

        where:
        PACKAGES                                                                                                           | MESSAGE
        new PackagesSpec(type: PackagesSpec.Type.CRAN, entries: ['dplyr'])                                                 | "Package type 'CRAN' not supported by 'conda/pixi:v1-fast' build template"
        new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['https://foo.com/lock.yml'], channels: ['conda-forge'])  | "Conda lock file is not supported by 'conda/pixi:v1-fast' template"
    }

    def 'should create cran docker file with packages'() {
        given:
        def REPOSITORIES = ['cran', 'bioconductor']
        def CRAN_OPTS = new CranOpts([rImage: 'rocker/r-ver:4.4.1', basePackages: 'littler r-cran-docopt'])
        def PACKAGES = ['dplyr', 'ggplot2', 'bioc::GenomicRanges']
        def packages = new PackagesSpec(type: PackagesSpec.Type.CRAN, entries: PACKAGES, channels: REPOSITORIES, cranOpts: CRAN_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result.contains('FROM rocker/r-ver:4.4.1')
        result.contains('install2.r')
        result.contains("'dplyr' 'ggplot2' BiocManager::install('GenomicRanges')")
        result.contains('R_LIBS_USER="/usr/local/lib/R/site-library"')
    }

    def 'should create cran singularity file with packages'() {
        given:
        def REPOSITORIES = ['cran']
        def CRAN_OPTS = new CranOpts([rImage: 'rocker/r-ver:4.4.1'])
        def PACKAGES = ['tidyverse', 'data.table']
        def packages = new PackagesSpec(type: PackagesSpec.Type.CRAN, entries: PACKAGES, channels: REPOSITORIES, cranOpts: CRAN_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages, format: 'sif')

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result.contains('BootStrap: docker')
        result.contains('From: rocker/r-ver:4.4.1')
        result.contains('install2.r')
        result.contains("'tidyverse' 'data.table'")
        result.contains('export R_LIBS_USER="/usr/local/lib/R/site-library"')
    }

    def 'should create cran docker file without packages (file mode)'() {
        given:
        def CRAN_OPTS = new CranOpts([rImage: 'rocker/r-ver:4.4.1'])
        def packages = new PackagesSpec(type: PackagesSpec.Type.CRAN, cranOpts: CRAN_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages)

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result.contains('FROM rocker/r-ver:4.4.1')
        result.contains('COPY --from=wave_context_dir . .')
        result.contains('renv.lock')
        result.contains('install.R')
        result.contains('R_LIBS_USER="/usr/local/lib/R/site-library"')
    }

    def 'should create cran singularity file without packages (file mode)'() {
        given:
        def CRAN_OPTS = new CranOpts([rImage: 'rocker/r-ver:4.4.1', basePackages: 'build-essential'])
        def packages = new PackagesSpec(type: PackagesSpec.Type.CRAN, cranOpts: CRAN_OPTS)
        def req = new SubmitContainerTokenRequest(packages: packages, format: 'sif')

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result.contains('BootStrap: docker')
        result.contains('From: rocker/r-ver:4.4.1')
        result.contains('%files')
        result.contains('/opt/wave_context_dir')
        result.contains('build-essential')
        result.contains('renv.lock')
        result.contains('export R_LIBS_USER="/usr/local/lib/R/site-library"')
    }

    def 'should throw exception for invalid package type and build template'() {
        given:
        def packages = new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: ['foo'])
        def req = new SubmitContainerTokenRequest(packages: packages, buildTemplate: 'invalid-template')

        when:
        ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        def e = thrown(BadRequestException)
        e.message == "Unexpected or missing package type 'CONDA' or build template 'invalid-template'"
    }

    def 'should create multi-platform container id distinct from single platform'() {
        given:
        def containerFile = 'FROM ubuntu:latest'
        def repo = 'docker.io/wave'

        when:
        def singleId = ContainerHelper.makeContainerId(containerFile, null, ContainerPlatform.of('linux/amd64'), repo, null, null)
        def multiId = ContainerHelper.makeMultiPlatformContainerId(containerFile, null, repo, null, null)

        then:
        singleId != multiId
    }

    def 'should create stable multi-platform container id'() {
        given:
        def containerFile = 'FROM ubuntu:latest'
        def repo = 'docker.io/wave'

        when:
        def id1 = ContainerHelper.makeMultiPlatformContainerId(containerFile, null, repo, null, null)
        def id2 = ContainerHelper.makeMultiPlatformContainerId(containerFile, null, repo, null, null)

        then:
        id1 == id2
    }

    // === golden output for existing build templates
    // the container file is part of the container id, therefore any change to the rendered
    // output of an existing template would change the id of every image built with it

    static final private List<String> GOLDEN_ENTRIES = ['bwa=0.7.15', 'salmon=1.1.1']
    static final private List<String> GOLDEN_LOCK = ['https://foo.com/lock.yml']

    static private PackagesSpec goldenConda(List<String> entries, Map opts=null) {
        new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: entries, channels: ['conda-forge', 'bioconda'], condaOpts: opts!=null ? new CondaOpts(opts) : null)
    }

    static private PackagesSpec goldenPixi(Map opts=null) {
        new PackagesSpec(type: PackagesSpec.Type.CONDA, entries: GOLDEN_ENTRIES, channels: ['conda-forge', 'bioconda'], pixiOpts: opts!=null ? new PixiOpts(opts) : null)
    }

    static private PackagesSpec goldenCran(List<String> entries, Map opts=null) {
        new PackagesSpec(type: PackagesSpec.Type.CRAN, entries: entries, channels: ['cran', 'bioconductor'], cranOpts: opts!=null ? new CranOpts(opts) : null)
    }

    @Unroll
    def 'should render unchanged container file for #NAME'() {
        given:
        def req = new SubmitContainerTokenRequest(packages: PACKAGES, buildTemplate: TEMPLATE, format: FORMAT, containerImage: CONTAINER_IMAGE)

        and:
        // golden files captured from the release preceding 'conda/micromamba:v2-fast'
        def expected = this.class.getResource("/golden/${NAME}.txt").getText('UTF-8')

        when:
        def result = ContainerHelper.containerFileFromRequest(req, LAYERS_IMAGE)

        then:
        result == expected

        where:
        NAME                                | TEMPLATE                           | FORMAT | CONTAINER_IMAGE | PACKAGES
        'conda-default-docker-file'         | null                               | null   | null            | goldenConda(GOLDEN_ENTRIES)
        'conda-default-docker-lock'         | null                               | null   | null            | goldenConda(GOLDEN_LOCK)
        'conda-default-singularity-file'    | null                               | 'sif'  | null            | goldenConda(GOLDEN_ENTRIES)
        'conda-default-singularity-lock'    | null                               | 'sif'  | null            | goldenConda(GOLDEN_LOCK)
        'conda-v2-docker-file'              | BuildTemplate.CONDA_MICROMAMBA_V2  | null   | null            | goldenConda(GOLDEN_ENTRIES, [mambaImage: 'mambaorg/micromamba:2.0.0', baseImage: 'debian:12', basePackages: 'foo::one bar::two', commands: ['RUN apt-get update', 'RUN apt-get install -y vim']])
        'conda-v2-docker-lock'              | BuildTemplate.CONDA_MICROMAMBA_V2  | null   | null            | goldenConda(GOLDEN_LOCK, [mambaImage: 'mambaorg/micromamba:2.0.0', baseImage: 'debian:12', basePackages: 'foo::one bar::two', commands: ['RUN apt-get update', 'RUN apt-get install -y vim']])
        'conda-v2-docker-container-image'   | BuildTemplate.CONDA_MICROMAMBA_V2  | null   | 'ubuntu:22.04'  | goldenConda(GOLDEN_ENTRIES, [mambaImage: 'mambaorg/micromamba:1.5.10-noble', basePackages: null])
        'conda-v2-singularity-file'         | BuildTemplate.CONDA_MICROMAMBA_V2  | 'sif'  | null            | goldenConda(GOLDEN_ENTRIES, [mambaImage: 'mambaorg/micromamba:2.0.0', basePackages: 'foo::one bar::two', commands: ['apt-get update', 'apt-get install -y vim']])
        'conda-v2-singularity-lock'         | BuildTemplate.CONDA_MICROMAMBA_V2  | 'sif'  | null            | goldenConda(GOLDEN_LOCK, [mambaImage: 'mambaorg/micromamba:2.0.0', basePackages: 'foo::one bar::two', commands: ['apt-get update', 'apt-get install -y vim']])
        'conda-v1-docker-file'              | BuildTemplate.CONDA_MICROMAMBA_V1  | null   | null            | goldenConda(GOLDEN_ENTRIES, [mambaImage: 'my-base:123', basePackages: 'foo::one bar::two', commands: ['USER my-user', 'RUN apt-get install -y nano']])
        'conda-v1-docker-lock'              | BuildTemplate.CONDA_MICROMAMBA_V1  | null   | null            | goldenConda(GOLDEN_LOCK)
        'conda-v1-singularity-file'         | BuildTemplate.CONDA_MICROMAMBA_V1  | 'sif'  | null            | goldenConda(GOLDEN_ENTRIES, [commands: ['apt-get install -y nano']])
        'conda-v1-singularity-lock'         | BuildTemplate.CONDA_MICROMAMBA_V1  | 'sif'  | null            | goldenConda(GOLDEN_LOCK)
        'pixi-v1-docker-file'               | BuildTemplate.CONDA_PIXI_V1        | null   | null            | goldenPixi()
        'pixi-v1-docker-file-opts'          | BuildTemplate.CONDA_PIXI_V1        | null   | 'debian:12'     | goldenPixi([pixiImage: 'ghcr.io/prefix-dev/pixi:0.47.0', basePackages: 'foo::one bar::two', commands: ['RUN apt-get update']])
        'pixi-v1-singularity-file'          | BuildTemplate.CONDA_PIXI_V1        | 'sif'  | null            | goldenPixi()
        'pixi-v1-singularity-file-opts'     | BuildTemplate.CONDA_PIXI_V1        | 'sif'  | null            | goldenPixi([pixiImage: 'ghcr.io/prefix-dev/pixi:0.47.0', basePackages: null, commands: ['apt-get update']])
        'cran-default-docker-packages'      | null                               | null   | null            | goldenCran(['dplyr', 'bioc::GenomicRanges'])
        'cran-default-docker-file'          | null                               | null   | null            | goldenCran(null)
        'cran-default-singularity-packages' | null                               | 'sif'  | null            | goldenCran(['dplyr', 'bioc::GenomicRanges'])
        'cran-default-singularity-file'     | null                               | 'sif'  | null            | goldenCran(null)
        'cran-v1-docker-packages'           | BuildTemplate.CRAN_INSTALLR_V1     | null   | null            | goldenCran(['dplyr'], [rImage: 'rocker/r-ver:4.3.0', basePackages: 'build-essential', commands: ['RUN apt-get update']])
        'cran-v1-singularity-file'          | BuildTemplate.CRAN_INSTALLR_V1     | 'sif'  | null            | goldenCran(null, [rImage: 'rocker/r-ver:4.3.0', basePackages: 'build-essential', commands: ['apt-get update']])
    }

    def 'should scope a multi-platform container id to the tenant' () {
        given:
        def containerFile = 'FROM ubuntu:latest'
        def repo = 'docker.io/wave'

        expect: 'the parent id of a private multi-arch build is per tenant, like its children'
        ContainerHelper.makeMultiPlatformContainerId(containerFile, null, repo, null, null, 'https://p.io/api:10') !=
                ContainerHelper.makeMultiPlatformContainerId(containerFile, null, repo, null, null, 'https://p.io/api:20')

        and: 'a public one still hashes to the id it did before the tenant existed'
        ContainerHelper.makeMultiPlatformContainerId(containerFile, null, repo, null, null) == '19bc00e2e889a343'
    }

    @Unroll
    def 'should find the images a container file reads: #DESC' () {
        expect:
        ContainerHelper.containerFileImages(FILE, SING, 'linux/amd64') == EXPECTED

        where:
        DESC                    | SING  | FILE                                                                                      | EXPECTED
        'none'                  | false | null                                                                                      | []
        'from'                  | false | 'FROM ubuntu:24.04\nRUN echo hi\n'                                                        | ['ubuntu:24.04']
        'platform and stage'    | false | 'FROM --platform=$BUILDPLATFORM golang:1.22 AS build\nFROM alpine\nCOPY --from=build /x /x\n' | ['golang:1.22', 'alpine', 'build']
        'lower case'            | false | 'from quay.io/foo/bar:1\n'                                                                | ['quay.io/foo/bar:1']
        'copy from image'       | false | 'FROM alpine\nCOPY --from=private.cr.io/wave/build:abc /a /a\n'                          | ['alpine', 'private.cr.io/wave/build:abc']
        'add from image'        | false | 'FROM alpine\nADD --chown=1 --from="private.cr.io/x:1" /a /a\n'                          | ['alpine', 'private.cr.io/x:1']
        'run mount'             | false | 'FROM alpine\nRUN --mount=type=bind,from=private.cr.io/x:1,target=/m cat /m/f\n'         | ['alpine', 'private.cr.io/x:1']
        'run mount upper key'   | false | 'FROM alpine\nRUN --mount=type=bind,FROM=private.cr.io/x:1,target=/m cat /m/f\n'         | ['alpine', 'private.cr.io/x:1']
        'onbuild'               | false | 'FROM alpine\nONBUILD COPY --from=private.cr.io/x:1 /a /a\n'                              | ['alpine', 'private.cr.io/x:1']
        'arg default'           | false | 'ARG BASE=private.cr.io/wave/build:abc\nFROM $BASE\n'                                     | ['private.cr.io/wave/build:abc']
        'arg braces quoted'     | false | 'ARG REG="private.cr.io"\nARG TAG=abc\nFROM ${REG}/wave/build:${TAG}\n'                   | ['private.cr.io/wave/build:abc']
        'arg split'             | false | 'ARG A=private.cr\nARG B=.io\nFROM ${A}${B}/wave/build:x\n'                                | ['private.cr.io/wave/build:x']
        'arg fallback'          | false | 'FROM ${BASE:-private.cr.io/wave/build:x}\n'                                              | ['private.cr.io/wave/build:x']
        'arg nested'            | false | 'ARG R=private.cr.io\nARG BASE=$R/wave/build:x\nFROM $BASE\n'                             | ['private.cr.io/wave/build:x']
        'arg stage scope'       | false | 'ARG BASE=private.cr.io/wave/build:x\nFROM alpine\nARG BASE=ubuntu:24.04\nFROM $BASE\n'    | ['alpine', 'private.cr.io/wave/build:x']
        'arg declared'          | false | 'ARG A=private.cr.io/wave/build:x\nARG B=$A\nARG A=alpine\nFROM $B\n'                  | ['private.cr.io/wave/build:x']
        'arg in stage option'   | false | 'FROM alpine\nARG SRC=private.cr.io/x:1\nCOPY --from=$SRC /a /a\n'                       | ['alpine', 'private.cr.io/x:1']
        'automatic arg'         | false | 'FROM ${TARGETOS:+private.cr.io/wave/build:x}\n'                                          | ['private.cr.io/wave/build:x']
        'unsupported expansion' | false | 'ARG B=private.cr.io/wave/build:x\nFROM ${B%:x}:x\n'                                       | ['${B%:x}:x']
        'joined with nothing'   | false | 'FROM priv\\\nate.cr.io/wave/build:x\n'                                               | ['private.cr.io/wave/build:x']
        'joined flag'           | false | 'FROM alpine\nCOPY --from=priv\\\nate.cr.io/wave/build:x /a /b\n'                    | ['alpine', 'private.cr.io/wave/build:x']
        'doubled escape'        | false | 'FROM alpine\nRUN echo a\\\\\nFROM private.cr.io/wave/build:x\n'                     | ['alpine', 'private.cr.io/wave/build:x']
        'tripled escape'        | false | 'FROM alpine\nRUN echo a\\\\\\\nFROM private.cr.io/wave/build:x\n'                 | ['alpine', 'private.cr.io/wave/build:x']
        'lone escape line'      | false | 'FROM \\\n\\\n  private.cr.io/wave/build:x\n'                                          | ['private.cr.io/wave/build:x']
        'continued line'        | false | 'FROM \\\n  private.cr.io/wave/build:x\n'                                                  | ['private.cr.io/wave/build:x']
        'comment in continued'  | false | 'FROM \\\n# a comment\n  private.cr.io/wave/build:x\n'                                     | ['private.cr.io/wave/build:x']
        'blank in continued'    | false | 'FROM \\\n\n  private.cr.io/wave/build:x\n'                                                | ['private.cr.io/wave/build:x']
        'comment ending escape' | false | 'FROM alpine\n# note \\\nFROM private.cr.io/wave/build:x\n'                               | ['alpine', 'private.cr.io/wave/build:x']
        'escape directive'      | false | '# escape=`\nFROM `\n  private.cr.io/wave/build:x\n'                                      | ['private.cr.io/wave/build:x']
        'late escape comment'   | false | 'FROM alpine\n# escape=`\nFROM \\\n  private.cr.io/wave/build:x\n'                        | ['alpine', 'private.cr.io/wave/build:x']
        'byte order mark'       | false | '﻿FROM private.cr.io/wave/build:x\n'                                                 | ['private.cr.io/wave/build:x']
        'comment'               | false | '# FROM private.cr.io/wave/build:x\nFROM alpine\n'                                        | ['alpine']
        // deliberate: a FROM line in a heredoc is read as an instruction, it can only reject a valid file
        'heredoc'               | false | 'FROM alpine\nRUN <<EOF\nFROM ubuntu:24.04\nEOF\n'                                         | ['alpine', 'ubuntu:24.04']
        'singularity'           | true  | 'Bootstrap: docker\nFrom: private.cr.io/wave/build:x\n%post\n  echo hi\n'                 | ['private.cr.io/wave/build:x']
        'singularity scheme'    | true  | 'Bootstrap: docker\nFrom: docker://private.cr.io/wave/build:x\n'                          | ['private.cr.io/wave/build:x']
        'singularity key space' | true  | 'Bootstrap: docker\nFrom : private.cr.io/wave/build:x\n'                                | ['private.cr.io/wave/build:x']
        'singularity registry'  | true  | 'Bootstrap: docker\nRegistry: private.cr.io\nNamespace: wave\nFrom: build:x\n'             | ['private.cr.io/wave/build:x']
        'singularity stages'    | true  | 'Bootstrap: docker\nFrom: alpine\nStage: one\n%post\n  echo hi\nBootstrap: docker\nFrom: private.cr.io/wave/build:x\nStage: two\n%files from one\n  /a /a\n' | ['alpine', 'private.cr.io/wave/build:x']
        'singularity post text' | true  | 'Bootstrap: docker\nFrom: alpine\n%post\n  echo From: private.cr.io/x:1\n'                | ['alpine']
        'from in run command'   | false | 'FROM alpine\nRUN ./migrate --from="$OLD" --mount=x\n'                                    | ['alpine']
        'onbuild flag'          | false | 'FROM alpine\nONBUILD RUN --mount=type=bind,from=private.cr.io/x:1 ls\n'                  | ['alpine', 'private.cr.io/x:1']
        'singularity template'  | true  | 'Bootstrap: docker\nFrom: {{ BASE }}\n%arguments\n  BASE=private.cr.io/wave/build:x\n'    | ['{{']
    }

    def 'should reject build arguments that expand past any image name' () {
        when:
        ContainerHelper.containerFileImages('ARG A=xxxxxxxxxx\nARG B=$A$A$A$A$A$A$A$A$A$A\nARG C=$B$B$B$B$B$B$B$B$B$B\nARG D=$C$C$C$C$C$C$C$C$C$C\nFROM $D\n', false)
        then:
        thrown(BadRequestException)

        when: 'a long literal value'
        def images = ContainerHelper.containerFileImages("ARG PKGS=${'x' * 2000}\nFROM alpine\n", false)
        then:
        images == ['alpine']
    }

    @Unroll
    def 'should find the base images of a container file: #DESC' () {
        expect:
        ContainerHelper.containerFileBaseImages(FILE, 'linux/arm64') == EXPECTED

        where:
        DESC                    | FILE                                                                              | EXPECTED
        'none'                  | null                                                                              | []
        'one image'             | 'FROM alpine:3\nRUN ls\n'                                                          | [['alpine:3', null]]
        'scratch'               | 'FROM scratch\nCOPY a /a\n'                                                        | []
        'stages'                | 'FROM ubuntu AS Build\nRUN make\nFROM build AS test\nFROM alpine\nCOPY --from=x / /\n' | [['ubuntu', null], ['alpine', null]]
        'platform flag'         | 'FROM --platform=linux/amd64 alpine\n'                                              | [['alpine', 'linux/amd64']]
        'platform argument'     | 'FROM --platform=$BUILDPLATFORM alpine\n'                                           | [['alpine', 'linux/arm64']]
        'global argument'       | 'ARG BASE=quay.io/acme/base:1\nFROM $BASE\nARG BASE=other\nFROM ${BASE}\n'          | [['quay.io/acme/base:1', null], ['quay.io/acme/base:1', null]]
        'line continuation'     | 'FROM \\\n  alpine \\\n  AS base\nFROM base\n'                                     | [['alpine', null]]
        'lower case'            | 'from alpine as base\nfrom BASE\n'                                                 | [['alpine', null]]
    }

    @Unroll
    def 'should read the parser directives: #DESC' () {
        expect:
        ContainerHelper.containerFileDirectives(FILE) == EXPECTED

        where:
        DESC                | FILE                                              | EXPECTED
        'none'              | 'FROM alpine\n'                                   | [:]
        'syntax'            | '# syntax=docker/dockerfile:1\nFROM alpine\n'     | [syntax: 'docker/dockerfile:1']
        'slash syntax'      | '// syntax=foo/frontend:1\nFROM alpine\n'         | [syntax: 'foo/frontend:1']
        'escape and syntax' | '# escape=`\n# syntax=foo:1\nFROM alpine\n'       | [escape: '`', syntax: 'foo:1']
        'after a comment'   | '# hello\n# syntax=foo:1\nFROM alpine\n'          | [:]
        'after a blank'     | '\n# syntax=foo:1\nFROM alpine\n'                 | [:]
        'json'              | '{"syntax": "foo:1"}'                             | [syntax: '{']
        'syntax with args'  | '# syntax=foo/frontend:1 --opt x\nFROM alpine\n' | [syntax: 'foo/frontend:1']
        'trailing spaces'   | '# escape=`   \nFROM alpine\n'                   | [escape: '`']
        'digit in key'      | '# k8s=x\n# syntax=foo:1\nFROM alpine\n'         | [:]
        'unknown key'       | '# foo=bar\n# escape=`\nFROM alpine\n'           | [:]
        'check key'         | '# check=skip=all\n# syntax=foo:1\nFROM alpine\n' | [check: 'skip=all', syntax: 'foo:1']
        'after a shebang'   | '#!/usr/bin/env x\n# syntax=foo:1\n# escape=`\nFROM alpine\n' | [syntax: 'foo:1']
    }
}
