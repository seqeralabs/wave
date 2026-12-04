/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2023-2026, Seqera Labs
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

package io.seqera.wave.serde

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import io.seqera.cache.tiered.AbstractTieredCache
import io.seqera.serde.encode.StringEncodingStrategy
import io.seqera.wave.api.BuildCompression
import io.seqera.wave.api.ContainerConfig
import io.seqera.wave.api.ContainerLayer
import io.seqera.wave.core.ChildRefs
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.proxy.DelegateResponse
import io.seqera.wave.service.aws.cache.AwsEcrAuthToken
import io.seqera.wave.service.aws.cache.AwsStsCredentials
import io.seqera.wave.service.blob.BlobEntry
import io.seqera.wave.service.builder.BuildEntry
import io.seqera.wave.service.builder.BuildFormat
import io.seqera.wave.service.builder.BuildRequest
import io.seqera.wave.service.builder.BuildResult
import io.seqera.wave.service.builder.MultiBuildEntry
import io.seqera.wave.service.builder.MultiBuildRequest
import io.seqera.wave.service.job.JobSpec
import io.seqera.wave.service.mirror.MirrorEntry
import io.seqera.wave.service.mirror.MirrorRequest
import io.seqera.wave.service.persistence.postgres.Mapper
import io.seqera.wave.service.scan.ScanEntry
import io.seqera.wave.service.scan.ScanRequest
import io.seqera.wave.service.scan.ScanVulnerability
import io.seqera.wave.service.soci.SociPushEntry
import io.seqera.wave.service.soci.SociPushRequest
import io.seqera.wave.service.view.auth.PendingSignIn
import io.seqera.wave.service.view.auth.ViewSession
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.User
import spock.lang.Requires
import spock.lang.Specification

/**
 * Writes the {@code generated-NN.json} serde fixtures, see {@link SerdeFixtures}.
 *
 * They cover what the stage samples cannot: the Redis stores whose entries live only while
 * a build, scan, mirror or transfer runs, and the fields stage has not written yet (the
 * record owner and visibility). Run it on master only, never on the branch under test: it
 * overwrites the {@code generated-NN.json} and {@code .expected.json} files with what the
 * checked-out code writes, so on a branch the specs would compare it with itself. It is
 * skipped unless the checked-out branch is {@code master}. Commit a regeneration on its own,
 * so the payload changes can be reviewed:
 *
 * <pre>
 * WAVE_SERDE_GENERATE=true ./gradlew test --tests 'io.seqera.wave.serde.SerdeFixtureGenerator'
 * </pre>
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Requires({ System.getenv('WAVE_SERDE_GENERATE') == 'true' && SerdeFixtureGenerator.branch() == 'master' })
class SerdeFixtureGenerator extends Specification {

    static final Instant START = Instant.parse('2026-12-01T10:15:30.123456789Z')
    static final Instant END = START.plusSeconds(95).plusNanos(5_000_000)
    static final Path WORK = Path.of('/efs/wave/build')
    static final ContainerPlatform AMD64 = ContainerPlatform.of('linux/amd64')
    static final ContainerPlatform MULTI = ContainerPlatform.of('linux/amd64,linux/arm64')
    static final String TOKEN = 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2lnbmF0dXJl'
    static final String DIGEST = 'sha256:6639a6da01a9a7c8241be9930d1dbf8091c0a0def48958481d01498d162aadcb'
    static final String CONFIG_JSON = '{"auths":{"registry.example.com":{"auth":"dXNlcjpwYXNzd29yZA=="}}}'
    static final String DOCKERFILE = 'FROM mambaorg/micromamba:1.5.10-noble\nCOPY --chown=$MAMBA_USER:$MAMBA_USER conda.yml /tmp/conda.yml\nRUN micromamba install -y -n base -f /tmp/conda.yml\n'
    static final String CONDAFILE = 'channels:\n- conda-forge\n- bioconda\ndependencies:\n- bioconda::samtools=1.21\n'

    static String branch() {
        'git rev-parse --abbrev-ref HEAD'.execute().text.trim()
    }

    static PlatformId identity() {
        new PlatformId(new User(id: 1001, userName: 'user1', email: 'user1@example.com'), 200000000000001L, TOKEN, 'https://platform1.example.com/api', '4mKkJb8Zy0Vq2T', 300L)
    }

    static BuildRequest buildRequest(String visibility=null) {
        new BuildRequest(
                containerId: '6639a6da01a9a7c8',
                containerFile: DOCKERFILE,
                condaFile: CONDAFILE,
                workspace: WORK,
                targetImage: 'registry.example.com/wave/build:samtools-1.21--6639a6da01a9a7c8',
                identity: identity(),
                platform: MULTI,
                cacheRepository: 'registry.example.com/wave/cache',
                startTime: START,
                ip: '192.0.2.1',
                configJson: CONFIG_JSON,
                offsetId: '+01:00',
                containerConfig: new ContainerConfig(['/usr/bin/fusion'], ['bash'], ['ENV_VAR_1=value-1'], '/work', [new ContainerLayer('data:H4sIAAAAAAAA/0tLLdLNycxLBQA=', DIGEST, 6808, DIGEST)]),
                scanId: 'sc-6639a6da01a9a7c8_1',
                format: BuildFormat.DOCKER,
                maxDuration: Duration.ofMinutes(15),
                compression: new BuildCompression().withMode(BuildCompression.Mode.zstd).withLevel(6).withForce(true),
                buildId: 'bd-6639a6da01a9a7c8_1',
                buildTemplate: 'conda/micromamba:v2',
                buildChildIds: ChildRefs.of(['bd-a19b55f186c23049_1': 'linux/amd64', 'bd-005fbdca6836e40a_1': 'linux/arm64']),
                scanChildIds: ChildRefs.of(['sc-7ad019cd52641725_1': 'linux/amd64', 'sc-79c9407fcbf7a182_1': 'linux/arm64']),
                visibility: visibility )
    }

    static ScanRequest scanRequest() {
        ScanRequest.of(
                scanId: 'sc-6639a6da01a9a7c8_1',
                buildId: 'bd-6639a6da01a9a7c8_1',
                mirrorId: 'mr-6639a6da01a9a7c8_1',
                requestId: '0a1b2c3d4e5f',
                configJson: CONFIG_JSON,
                targetImage: 'registry.example.com/wave/build:samtools-1.21--6639a6da01a9a7c8',
                platform: AMD64,
                workDir: WORK.resolve('sc-6639a6da01a9a7c8_1'),
                creationTime: START,
                identity: identity(),
                visibility: 'private' )
    }

    static MirrorRequest mirrorRequest() {
        MirrorRequest.create('quay.io/biocontainers/samtools:1.21--h50ea8bc_0', 'registry.example.com/mirror/samtools:1.21--h50ea8bc_0', DIGEST, AMD64, WORK, CONFIG_JSON, 'sc-6639a6da01a9a7c8_1', START, '+01:00', identity(), 'private')
    }

    static Map<String,List<Object>> redis() {
        final vulns = [
                new ScanVulnerability('CVE-2024-1234', 'HIGH', 'A test vulnerability', 'libfoo', '1.0.0', '1.0.1', 'https://avd.aquasec.com/nvd/cve-2024-1234'),
                new ScanVulnerability('CVE-2024-5678', 'LOW', 'Another one', 'libbar', '2.0', null, null) ]
        final build = BuildEntry.create(buildRequest('private'))
        final scan = ScanEntry.create(scanRequest())
        final mirror = MirrorEntry.of(mirrorRequest())
        final multi = MultiBuildEntry.of(MultiBuildRequest.of(
                multiBuildId: 'mb-6639a6da01a9a7c8',
                targetImage: 'registry.example.com/wave/build:samtools-1.21--6639a6da01a9a7c8',
                containerId: '6639a6da01a9a7c8',
                buildId: 'bd-6639a6da01a9a7c8_1',
                amd64TargetImage: 'registry.example.com/wave/build:samtools-1.21--a19b55f186c23049',
                arm64TargetImage: 'registry.example.com/wave/build:samtools-1.21--005fbdca6836e40a',
                amd64Cached: true,
                arm64Cached: false,
                identity: identity(),
                creationTime: START,
                maxDuration: Duration.ofMinutes(15) ))
        final blob = new BlobEntry(BlobEntry.State.CREATED, 'https://cache.example.com/v2/library/ubuntu/blobs/' + DIGEST, 's3://wave-cache/blobs/' + DIGEST,
                ['Accept': 'application/vnd.oci.image.layer.v1.tar+gzip'], 29754290L, 'application/octet-stream', 'public, max-age=31536000', START, null, null, null)
        final soci = SociPushRequest.create('registry.example.com/wave/build:samtools', 'registry.example.com/wave/build:samtools-soci', AMD64, identity(), WORK)
        return [
                'wave-build'      : [build, build.withResult(BuildResult.completed(build.request.buildId, 0, 'build log\nline 2', START, DIGEST)), build.withResult(BuildResult.failed(build.request.buildId, 'error log', START))],
                'wave-scan'       : [scan, scan.success(vulns), scan.failure(1, 'scan error')],
                'wave-mirror'     : [mirror, mirror.withResult(mirror.result.complete(0, 'mirror log'))],
                'wave-multibuild' : [multi, multi.withResult(BuildResult.completed('bd-6639a6da01a9a7c8_1', 0, 'done', START, DIGEST))],
                'wave-blobcache'  : [blob, blob.completed(0, 'transfer log'), blob.errored('transfer error')],
                'wave-soci-push'  : [new SociPushEntry(soci, SociPushEntry.Status.WAITING_CONTAINER, null), new SociPushEntry(soci, SociPushEntry.Status.FAILED, 'push error', DIGEST, 2, END)],
                'jobs-queue'      : [
                        JobSpec.build('registry.example.com/wave/build:samtools', 'build-6639a6da01a9a7c8-1', START, Duration.ofMinutes(15), WORK.resolve('bd-6639a6da01a9a7c8_1')),
                        JobSpec.scan('sc-6639a6da01a9a7c8_1', 'scan-6639a6da01a9a7c8-1', START, Duration.ofMinutes(15), WORK.resolve('sc-6639a6da01a9a7c8_1')),
                        JobSpec.mirror('registry.example.com/mirror/samtools', 'mirror-6639a6da01a9a7c8-1', START, Duration.ofMinutes(15), WORK.resolve('mr-6639a6da01a9a7c8_1')),
                        JobSpec.transfer('s3://wave-cache/blobs/' + DIGEST, 'transfer-6639a6da01a9a7c8', START, Duration.ofMinutes(5)) ],
                'aws-ecr-cache'   : [new AbstractTieredCache.Entry(new AwsEcrAuthToken('fake-ecr-token'), END.toEpochMilli())],
                'aws-role-cache'  : [new AbstractTieredCache.Entry(new AwsStsCredentials(accessKeyId: 'fake-access-key-id', secretAccessKey: 'fake-secret-access-key', sessionToken: 'fake-session-token', expirationEpochMilli: END.toEpochMilli()), END.toEpochMilli())],
                'proxy-cache'     : [new AbstractTieredCache.Entry(new DelegateResponse(location: 'https://cache.example.com/v2/library/ubuntu/blobs/' + DIGEST, statusCode: 307, headers: ['Location': ['https://cache.example.com/blob'], 'Content-Length': ['0']]), END.toEpochMilli())],
                'wave-view-session': [new ViewSession(tokens: ['https://platform1.example.com/api': TOKEN], issuedAt: ['https://platform1.example.com/api': END.toEpochMilli()])],
                'wave-view-signin': [new PendingSignIn(towerEndpoint: 'https://platform1.example.com/api', codeVerifier: 'dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk', returnTo: '/view/builds/bd-6639a6da01a9a7c8_1')],
                'wave-org-id'     : [300L],
        ]
    }

    def 'should write the generated Redis fixtures' () {
        given:
        def encoders = RedisEntrySerdeTest.encoders()

        expect:
        redis().each { String store, List<Object> values ->
            values.eachWithIndex { Object value, int i ->
                write(SerdeFixtures.ROOT.resolve("redis/$store/generated-${String.format('%02d', i+1)}.json"), (encoders[store] as StringEncodingStrategy).encode(value))
            }
        }
    }

    def 'should write the generated Postgres fixtures' () {
        given: 'the owner and visibility over the first stage sample of each table'
        def owner = [owner: [towerEndpoint: 'https://platform1.example.com/api', userId: 1001, workspaceId: 200000000000001L, orgId: 300], visibility: 'private']

        expect:
        PostgresRecordSerdeTest.TABLES.each { String table, List spec ->
            def (Class type, String idField) = spec
            def sample = SerdeFixtures.list('postgres', table).find { !it.fileName.toString().startsWith('generated') }
            def json = JsonOutput.toJson((new JsonSlurper().parseText(sample.text) as Map) + owner)
            def record = Mapper.fromJson(type, json, [(idField): 'generated'])
            write(SerdeFixtures.ROOT.resolve("postgres/$table/generated-01.json"), Mapper.toJson(record))
        }
    }

    def 'should write what master writes back for the stage samples it normalises' () {
        given:
        def redis = RedisEntrySerdeTest.encoders()

        expect:
        PostgresRecordSerdeTest.fixtures().each { String table, Path file ->
            def (Class type, String idField) = PostgresRecordSerdeTest.TABLES[table]
            expected(file, Mapper.toJson(Mapper.fromJson(type, file.text, [(idField): file.fileName.toString()])))
        }
        RedisEntrySerdeTest.fixtures().each { String store, Path file ->
            def encoder = redis[store] as StringEncodingStrategy
            expected(file, encoder.encode(encoder.decode(file.text)))
        }
    }

    static void expected(Path fixture, String written) {
        final target = fixture.resolveSibling(fixture.fileName.toString().replace('.json', SerdeFixtures.EXPECTED))
        Files.deleteIfExists(target)
        if( SerdeFixtures.diff(fixture.text, written) )
            write(target, written)
    }

    static void write(Path path, String json) {
        Files.createDirectories(path.parent)
        path.text = JsonOutput.prettyPrint(json) + '\n'
    }
}
