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

import groovy.json.JsonSlurper
import groovy.transform.CompileStatic

/**
 * Golden JSON payloads that Wave stores in Postgres and Redis.
 *
 * The files under {@code src/test/resources/serde} are what a deployed Wave wrote:
 * {@code <surface>/<store>/<store>-NN.json} are anonymised samples taken from the stage
 * database and Redis, {@code generated-NN.json} are written by {@link SerdeFixtureGenerator}
 * on master for the stores stage holds only briefly. A new Wave version must read them and
 * write back what master writes, see {@link #expected(Path)}, otherwise data written by the
 * running version is lost or misread during a rolling deploy.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@CompileStatic
class SerdeFixtures {

    static final Path ROOT = Path.of('src/test/resources/serde')

    static final String EXPECTED = '.expected.json'

    /**
     * The JSON master writes back for a fixture: the fixture itself, or its
     * {@code .expected.json} sibling where master normalises a stage payload
     * (for example an empty list it adds, or a trailing slash it drops)
     */
    static Path expected(Path fixture) {
        final file = fixture.resolveSibling(fixture.fileName.toString().replace('.json', EXPECTED))
        return Files.exists(file) ? file : fixture
    }

    static List<Path> list(String surface, String store) {
        final dir = ROOT.resolve(surface).resolve(store)
        if( !Files.isDirectory(dir) )
            throw new IllegalStateException("Missing serde fixtures directory: $dir")
        final result = Files.list(dir).withCloseable { it.filter(p -> p.toString().endsWith('.json') && !p.toString().endsWith(EXPECTED)).sorted().toList() }
        if( !result )
            throw new IllegalStateException("No serde fixtures in: $dir")
        return result
    }

    static List<String> stores(String surface) {
        Files.list(ROOT.resolve(surface)).withCloseable { it.filter(Files::isDirectory).map(p -> p.fileName.toString()).sorted().toList() }
    }

    /**
     * Compares two JSON documents by value: key order and the scale of a decimal
     * (Postgres keeps {@code 1.50}, Jackson writes {@code 1.5}) are not differences.
     *
     * @return a description of each difference, empty when the documents are equal
     */
    static List<String> diff(String expected, String actual) {
        final result = new ArrayList<String>()
        diff0('$', new JsonSlurper().parseText(expected), new JsonSlurper().parseText(actual), result)
        return result
    }

    static private void diff0(String path, Object expected, Object actual, List<String> result) {
        if( expected instanceof Map && actual instanceof Map ) {
            final keys = new TreeSet<String>()
            keys.addAll((expected as Map).keySet() as Set<String>)
            keys.addAll((actual as Map).keySet() as Set<String>)
            for( String k : keys ) {
                if( !(expected as Map).containsKey(k) )
                    result.add("$path.$k: unexpected field, value ${abbr((actual as Map).get(k))}".toString())
                else if( !(actual as Map).containsKey(k) )
                    result.add("$path.$k: missing field, expected ${abbr((expected as Map).get(k))}".toString())
                else
                    diff0("$path.$k", (expected as Map).get(k), (actual as Map).get(k), result)
            }
        }
        else if( expected instanceof List && actual instanceof List ) {
            final a = expected as List, b = actual as List
            if( a.size() != b.size() )
                result.add("$path: expected ${a.size()} elements, found ${b.size()}".toString())
            for( int i=0; i<Math.min(a.size(), b.size()); i++ )
                diff0("$path[$i]", a[i], b[i], result)
        }
        else if( expected instanceof Number && actual instanceof Number ) {
            if( new BigDecimal(expected.toString()) <=> new BigDecimal(actual.toString()) )
                result.add("$path: expected $expected, found $actual".toString())
        }
        else if( expected != actual ) {
            result.add("$path: expected ${abbr(expected)}, found ${abbr(actual)}".toString())
        }
    }

    static private String abbr(Object value) {
        final String str = value instanceof String ? "'$value'".toString() : String.valueOf(value)
        return str.length() > 120 ? str.substring(0, 120) + '...' : str
    }
}
