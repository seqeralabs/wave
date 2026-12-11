#
#  Wave, containers provisioning service
#  Copyright (c) 2023-2024, Seqera Labs
#
#  This program is free software: you can redistribute it and/or modify
#  it under the terms of the GNU Affero General Public License as published by
#  the Free Software Foundation, either version 3 of the License, or
#  (at your option) any later version.
#
#  This program is distributed in the hope that it will be useful,
#  but WITHOUT ANY WARRANTY; without even the implied warranty of
#  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
#  GNU Affero General Public License for more details.
#
#  You should have received a copy of the GNU Affero General Public License
#  along with this program.  If not, see <https://www.gnu.org/licenses/>.
#

# Launch backend server
[ "$WAVE_JVM_OPTS" ] && echo "Detected WAVE_JVM_OPTS=$WAVE_JVM_OPTS"
WAVE_JVM_OPTS="${WAVE_JVM_OPTS:-\
  -XX:+UseG1GC \
  -XX:+UseCompactObjectHeaders \
  -Xms512m \
  -Xmx850m \
  -XX:MaxDirectMemorySize=100m \
  -Dio.netty.maxDirectMemory=0 \
  -Dio.netty.allocator.type=pooled \
  -Djdk.httpclient.keepalive.timeout=10 \
  -Djdk.tracePinnedThreads=short \
  -Djdk.traceVirtualThreadInThreadDump=full \
}"
exec java \
  -Dfile.encoding=UTF-8 \
  -Dcom.sun.security.enableAIAcaIssuers=true \
  -Dgroovy.truth.file.exists.enabled=false \
  --add-opens java.base/java.lang=ALL-UNNAMED \
  --add-opens java.base/java.math=ALL-UNNAMED \
  --add-opens java.base/java.net=ALL-UNNAMED \
  --add-opens java.base/java.text=ALL-UNNAMED \
  --add-opens java.base/java.util=ALL-UNNAMED \
  --add-opens java.base/java.util.concurrent=ALL-UNNAMED \
  --add-opens java.base/java.io=ALL-UNNAMED \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --enable-native-access=ALL-UNNAMED \
  ${WAVE_JVM_OPTS} \
  -cp /app/resources:/app/classes:/app/libs/* \
  io.seqera.wave.Application
