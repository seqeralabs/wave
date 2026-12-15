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

package io.seqera.wave.service.validation

/**
 * Validation service
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
interface ValidationService {

    String checkEndpoint(String endpoint)

    String checkContainerName(String name)

    String checkBuildRepository(String repo, ValidationServiceImpl.RepoType type)

    boolean isCustomRepo(String repo)

    String checkOwnRegistryImage(String image)

    /**
     * Check an image a request builds on, e.g. the base image of a package build, an included image or the
     * source of a mirror: it may not be on a denied registry, nor on Wave's own registries other than in the
     * public repository
     *
     * @param image The container image name, {@code null} or empty when the request has none
     * @return An error message when the image is not allowed, or {@code null} otherwise
     */
    String checkSourceImage(String image)

    /**
     * Check the location of a container layer or build context: a {@code docker://} location follows the same
     * rule as {@link #checkSourceImage(java.lang.String)}, any other location is not checked here
     *
     * @param location The layer location e.g. {@code docker://quay.io/user/image/blobs/sha256:...}
     * @return An error message when the location is not allowed, or {@code null} otherwise
     */
    String checkLayerLocation(String location)

}
