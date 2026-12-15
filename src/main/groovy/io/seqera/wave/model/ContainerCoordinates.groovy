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

package io.seqera.wave.model

import java.util.regex.Pattern

import groovy.transform.Canonical
import groovy.transform.CompileStatic
import io.seqera.wave.core.ContainerPath
import io.seqera.wave.util.StringUtils
import static io.seqera.wave.WaveDefault.DOCKER_IO
/**
 * Model a container image coordinates
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Canonical
@CompileStatic
class ContainerCoordinates implements ContainerPath {

    final String scheme
    final String registry
    final String image
    final String reference

    String getRepository() { image ? "$registry/$image" : null }

    String getTargetContainer() {
        final result = registry + '/' + getImageAndTag()
        return scheme ? "$scheme://$result" : result
    }

    String getImageAndTag() {
        if( !reference ) return image
        final sep = reference.startsWith('sha256:') ? '@' : ':'
        return image + sep + reference
    }

    /**
     * Characters that would end the host of the registry URI: userinfo, percent-encoding, query and fragment
     */
    static private final Pattern URI_DELIMITERS = ~/[@%?#]/

    static ContainerCoordinates parse(String path) {
        if( !path )
            throw new IllegalArgumentException("Container image name is not provided")
        if( path.contains(' ') )
            throw new IllegalArgumentException("Invalid container name - offending image: '$path'")
        final scheme = StringUtils.getUrlProtocol(path)
        if( scheme ) {
            if( scheme!='oras') throw new IllegalArgumentException("Invalid container scheme: '$scheme' - offending image: '$path'")
            path = path.substring(7)
        }

        final coordinates = path.tokenize('/')

        String ref
        def last = coordinates.size()-1
        int pos
        if( (pos=coordinates[last].indexOf('@'))!=-1 || (pos=coordinates[last].indexOf(':'))!=-1 ) {
            def name = coordinates[last]
            ref = name.substring(pos+1)
            coordinates[last] = name.substring(0,pos)
        }
        else {
           ref = 'latest'
        }

        // check if it's registry host name
        String reg=null
        if( coordinates[0].contains('.') || coordinates[0].contains(':') ) {
            reg = coordinates[0]; coordinates.remove(0)
        }
        // default to docker registry
        reg ?= DOCKER_IO
        if( !isValidRegistry(reg) || !ref )
            throw new IllegalArgumentException("Invalid container image name: $path")

        // add default library prefix to docker images
        if( coordinates.size()==1 && reg==DOCKER_IO ) {
            coordinates.add(0,'library')
        }

        final image = coordinates.join('/')
        return new ContainerCoordinates(scheme, reg, image, ref)
    }

    /**
     * A registry host in a canonical form, so each spelling of a host compares equal: lower case, without
     * the trailing dot of a fully qualified name and without the default HTTPS port
     *
     * @param host The registry host, optionally with a port e.g. {@code quay.io} or {@code localhost:5000}
     * @return The canonical host
     */
    static String normalizeHost(String host) {
        if( !host )
            return host
        String result = host.trim().toLowerCase()
        if( result.endsWith(':443') )
            result = result.substring(0, result.length()-4)
        while( result.endsWith('.') )
            result = result.substring(0, result.length()-1)
        return result
    }

    /**
     * Check a registry against a list of denied hosts e.g. {@code wave.proxy.deny-registries}.
     * Both sides are compared in their canonical form, see {@link #normalizeHost(java.lang.String)}, and the
     * port is ignored: a denied host is denied on any port
     *
     * @param registry The registry host, optionally with a port e.g. {@code private.cr.io:5000}
     * @param denied The denied hosts, {@code null} or empty when none is denied
     * @return Whether the registry is denied
     */
    static boolean isDeniedHost(String registry, Collection<String> denied) {
        if( !registry || !denied )
            return false
        final host = hostName(normalizeHost(registry))
        return denied.any(it -> it && hostName(normalizeHost(it))==host)
    }

    /**
     * @param host A host in its canonical form, optionally with a port e.g. {@code localhost:5000} or {@code [::1]:5000}
     * @return The host without the port; an IPv6 address in brackets keeps its colons
     */
    static private String hostName(String host) {
        final p = host.lastIndexOf(':')
        return p!=-1 && p>host.lastIndexOf(']') ? host.substring(0,p) : host
    }

    static boolean isValidRegistry(String name) {
        if( !name || URI_DELIMITERS.matcher(name).find() )
            return false
        final p = name.indexOf(':')
        return p==-1 || name.substring(p+1).isInteger()
    }
}
