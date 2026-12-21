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

package io.seqera.wave.test


import io.seqera.wave.auth.RegistryCredentialsProvider
import io.seqera.wave.auth.RegistryLookupService
import io.seqera.wave.core.ContainerPath
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.service.inspect.ContainerInspectServiceImpl
import io.seqera.wave.tower.PlatformId
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class TestHelper {

    /**
     * The build credentials of the static {@code wave.registries} entries for the given repositories. Wave lends
     * them to a request without identity only for its own registries, so a test pushing to another test
     * repository builds them with this
     */
    static String defaultCredentialsJson(RegistryCredentialsProvider provider, RegistryLookupService lookup, String... repos) {
        final defaults = [getCredentials: { ContainerPath path, PlatformId id -> provider.getDefaultCredentials(path) }] as RegistryCredentialsProvider
        return new ContainerInspectServiceImpl(lookupService: lookup, credentialsProvider: defaults).credsJson(repos as Set<String>, PlatformId.NULL)
    }


    // Define the characters allowed in the random string
    private static final String CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    // Method to generate a random string of specified length
    static String generateRandomString(int length) {
        Random random = new Random();
        StringBuilder sb = new StringBuilder(length);

        for (int i = 0; i < length; i++) {
            int randomIndex = random.nextInt(CHARACTERS.length());
            char randomChar = CHARACTERS.charAt(randomIndex);
            sb.append(randomChar);
        }

        return sb.toString();
    }

    static ContainerPlatform containerPlatform() {
        final arm = System.getProperty("os.arch") in ['arm', 'aarch64']
        return arm
                ? ContainerPlatform.of('linux/arm64')
                : ContainerPlatform.of('linux/amd64')
    }

}
