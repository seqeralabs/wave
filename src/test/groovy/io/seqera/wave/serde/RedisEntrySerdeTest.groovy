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

import spock.lang.Specification
import spock.lang.Unroll

import io.seqera.serde.encode.StringEncodingStrategy
import io.seqera.serde.moshi.MoshiEncodeStrategy
import io.seqera.service.pairing.PairingRecord
import io.seqera.service.pairing.socket.PairingMessageEncodeStrategy
import io.seqera.wave.auth.RegistryLookupCache
import io.seqera.wave.proxy.ProxyCache
import io.seqera.wave.service.aws.cache.AwsEcrCache
import io.seqera.wave.service.aws.cache.AwsRoleCache
import io.seqera.wave.service.blob.BlobEntry
import io.seqera.wave.service.builder.BuildEntry
import io.seqera.wave.service.builder.MultiBuildEntry
import io.seqera.wave.service.job.JobSpec
import io.seqera.wave.service.mirror.MirrorEntry
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.service.request.ContainerRequestRange
import io.seqera.wave.service.scan.ScanEntry
import io.seqera.wave.service.scan.ScanId
import io.seqera.wave.service.soci.SociIndexEntry
import io.seqera.wave.service.soci.SociPushEntry
import io.seqera.wave.service.view.auth.PendingSignIn
import io.seqera.wave.service.view.auth.ViewSession
import io.seqera.wave.storage.DigestStoreEncodeStrategy
import io.seqera.wave.tower.auth.JwtAuth
import io.seqera.wave.tower.client.cache.ClientCache

/**
 * Checks that the values in Redis written by a deployed Wave are read and written back
 * unchanged, see {@link SerdeFixtures}. Each fixtures directory is named after the key
 * prefix of its store without the {@code /vN} suffix, and is decoded with the same encoding
 * strategy the store uses. A new store must be added to {@link #encoders()}: nothing fails
 * when it is missing.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class RedisEntrySerdeTest extends Specification {

    static Map<String,StringEncodingStrategy> encoders() {
        return [
                // sampled from stage
                'container-requests-range': new MoshiEncodeStrategy<ContainerRequestRange.Entry>() {},
                'pairing-cache'           : ClientCache.encoder(),
                'pairing-keys'            : new MoshiEncodeStrategy<PairingRecord>() {},
                'pairing-outbound-queue'  : PairingMessageEncodeStrategy.create(),
                'registry-lookup-cache'   : RegistryLookupCache.encoder(),
                'registry-token'          : new MoshiEncodeStrategy<String>() {},
                'tower-jwt-store'         : new MoshiEncodeStrategy<JwtAuth>() {},
                'wave-blobs'              : DigestStoreEncodeStrategy.create(),
                'wave-scanid'             : new MoshiEncodeStrategy<ScanId>() {},
                'wave-soci-job'           : new MoshiEncodeStrategy<SociIndexEntry>() {},
                'wave-tokens'             : new MoshiEncodeStrategy<ContainerRequest>() {},
                // generated on master by SerdeFixtureGenerator
                'aws-ecr-cache'           : AwsEcrCache.encoder(),
                'aws-role-cache'          : AwsRoleCache.encoder(),
                'jobs-queue'              : new MoshiEncodeStrategy<JobSpec>() {},
                'proxy-cache'             : ProxyCache.encoder(),
                'wave-blobcache'          : new MoshiEncodeStrategy<BlobEntry>() {},
                'wave-build'              : new MoshiEncodeStrategy<BuildEntry>() {},
                'wave-mirror'             : new MoshiEncodeStrategy<MirrorEntry>() {},
                'wave-multibuild'         : new MoshiEncodeStrategy<MultiBuildEntry>() {},
                'wave-org-id'             : new MoshiEncodeStrategy<Long>() {},
                'wave-scan'               : new MoshiEncodeStrategy<ScanEntry>() {},
                'wave-soci-push'          : new MoshiEncodeStrategy<SociPushEntry>() {},
                'wave-view-session'       : new MoshiEncodeStrategy<ViewSession>() {},
                'wave-view-signin'        : new MoshiEncodeStrategy<PendingSignIn>() {},
        ] as Map<String,StringEncodingStrategy>
    }

    static List<List> fixtures() {
        encoders().keySet().sort().collectMany { store -> SerdeFixtures.list('redis', store).collect { [store, it] } }
    }

    def 'should have a fixtures directory for each store and no other' () {
        expect:
        SerdeFixtures.stores('redis') == encoders().keySet().sort()
    }

    @Unroll
    def 'should read and write back #STORE/#FILE.fileName' () {
        given:
        def encoder = encoders()[STORE]
        def json = FILE.text

        when:
        def value = encoder.decode(json)
        def written = encoder.encode(value)

        then:
        value != null
        SerdeFixtures.diff(SerdeFixtures.expected(FILE).text, written) == []

        where:
        [STORE, FILE] << fixtures()
    }

}
