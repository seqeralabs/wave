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

package io.seqera.wave.tower

import groovy.transform.CompileStatic
import groovy.transform.EqualsAndHashCode
import groovy.transform.ToString
import io.seqera.serde.moshi.MoshiSerializable
import io.seqera.service.pairing.PairingEndpoint
import io.seqera.wave.api.Visibility

/**
 * Model the Platform tenant a Wave record belongs to.
 *
 * Unlike {@link PlatformId} this holds no access token and is safe to persist: it is the
 * identity a record keeps after the request that created it is gone.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@ToString(includeNames = true, includePackage = false)
@EqualsAndHashCode
@CompileStatic
class RecordOwner implements MoshiSerializable {

    /**
     * The Platform this record belongs to, stored exactly as the request carried it.
     *
     * This is the address the access check dials, and the pairing lookup resolves it by the
     * spelling Platform itself registered - the submit path already refused anything else. A
     * normalised value could miss both, and the owner is persisted, so that would need a
     * backfill. The tenant key normalises this when it is computed; the stored value stays raw.
     */
    String towerEndpoint

    Long userId

    /** Null when the request named no workspace, which means the user's personal workspace */
    Long workspaceId

    /** The organisation owning the workspace. Null for a personal workspace, on records written before this field existed, and when the lookup did not resolve it */
    Long orgId

    /**
     * The tenant this record belongs to: the workspace when there is one, otherwise the user.
     *
     * The endpoint is canonicalised here rather than on the stored field, so that two spellings
     * of one Platform give one tenant, as ADR 20261029-workspace-ownership 2.3 requires. It uses
     * the same form as the pairing key, so a Platform can't be paired under a spelling that the
     * tenant would fold into another Platform's.
     */
    String tenant() {
        final endpoint = PairingEndpoint.normalise(towerEndpoint)
        // not `workspaceId ?:` - 0L is falsy in Groovy
        return workspaceId != null ? "$endpoint:$workspaceId" : "$endpoint:user:$userId"
    }

    /**
     * @return The organisation this record belongs to, keyed by Platform: an organisation id is
     *      only unique within one Platform, and several may pair with one Wave. Null when the
     *      record has no organisation, which means retention never selects it.
     */
    String orgKey() {
        return orgId != null ? "${PairingEndpoint.normalise(towerEndpoint)}:${orgId}" : null
    }

    /**
     * The organisation to hold a record against for retention, or {@code null} when nothing may
     * delete it on one organisation's period.
     *
     * A public build, scan or mirror is shared: the row is written once, by whichever request
     * triggered it, and every later caller is served from it. Stamping the first submitter's
     * organisation onto it would let that organisation's period delete a row other organisations
     * and anonymous users still point at. Only a private record is owned, which for builds and
     * scans is what {@link #tenantOf} already scopes the id to.
     *
     * A mirror id is random and its reuse goes by target image and digest, so a private mirror row
     * is still served to another tenant writing the same image to the same repository.
     */
    static String orgKeyOf(RecordOwner owner, String visibility) {
        return Visibility.isPrivate(visibility) ? owner?.orgKey() : null
    }

    /**
     * @return The tenant to hash into a private build id, or {@code null} when the build is
     *      public or anonymous - in which case the id is unchanged from before this existed.
     */
    static String tenantOf(PlatformId identity, String visibility) {
        return tenantOf(of(identity), visibility)
    }

    /** The same tenant seen from a stored record, so a cached one can be matched to a new request */
    static String tenantOf(RecordOwner owner, String visibility) {
        return Visibility.isPrivate(visibility) ? owner?.tenant() : null
    }

    static RecordOwner of(PlatformId identity) {
        // an endpoint alone doesn't make a record owned: ContainerController fills in the
        // default Platform endpoint before it handles anonymous requests
        if( identity?.userId == null )
            return null
        new RecordOwner(
                towerEndpoint: identity.towerEndpoint,
                userId: identity.userId,
                workspaceId: identity.workspaceId,
                orgId: identity.orgId )
    }

}
