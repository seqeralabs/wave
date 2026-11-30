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

package io.seqera.wave.service.access

import java.time.Duration

import groovy.transform.CompileStatic
import io.seqera.data.store.state.AbstractStateStore
import io.seqera.data.store.state.impl.StateProvider
import io.seqera.serde.moshi.MoshiEncodeStrategy
import jakarta.inject.Singleton
/**
 * Remembers which organisation owns a workspace, keyed by Platform endpoint and workspace id.
 *
 * A workspace never moves to another organisation, so the answer does not change: the first
 * caller to resolve one spares every later caller a Platform round trip, whatever their token.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Singleton
@CompileStatic
class OrgIdStore extends AbstractStateStore<Long> {

    // a workspace never changes organisation, so this only bounds how long a stale answer could
    // survive a workspace being deleted and its id reused
    static final private Duration DURATION = Duration.ofHours(24)

    OrgIdStore(StateProvider<String, String> provider) {
        super(provider, new MoshiEncodeStrategy<Long>() {})
    }

    @Override
    protected String getPrefix() {
        return 'wave-org-id/v1'
    }

    @Override
    protected Duration getDuration() {
        return DURATION
    }

}
