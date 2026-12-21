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

package io.seqera.wave.service.k8s

import spock.lang.Specification
import spock.lang.Unroll

import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime

import io.kubernetes.client.custom.Quantity
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.apis.BatchV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.models.V1EnvVar
import io.kubernetes.client.openapi.models.V1Job
import io.kubernetes.client.openapi.models.V1JobCondition
import io.kubernetes.client.openapi.models.V1JobSpec
import io.kubernetes.client.openapi.models.V1JobStatus
import io.kubernetes.client.openapi.models.V1ObjectMeta
import io.kubernetes.client.openapi.models.V1Pod
import io.kubernetes.client.openapi.models.V1PodList
import io.micronaut.context.ApplicationContext
import io.seqera.wave.configuration.BlobCacheConfig
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.configuration.MirrorConfig
import io.seqera.wave.configuration.SociConfig
import io.seqera.wave.configuration.ScanConfig
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class K8sServiceImplTest extends Specification {

    def 'should validate context OK ' () {
        when:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.scan.enabled': 'true']
        and:
        def ctx = ApplicationContext.run(PROPS)
        ctx.getBean(K8sServiceImpl)
        then:
        noExceptionThrown()
        and:
        ctx.close()

        // no storage is setting are provided
        when:
        PROPS = [
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config' ]
        and:
        ctx = ApplicationContext.run(PROPS)
        ctx.getBean(K8sServiceImpl)
        then:
        noExceptionThrown()
        and:
        ctx.close()
    }

    def 'should get mount path' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.mountBuildStorage(Path.of('/foo'), '/foo', true)
        then:
        result.name == 'build-data'
        result.mountPath == '/foo'
        result.subPath == null
        result.readOnly

        when:
        result = k8sService.mountBuildStorage(Path.of('/foo/'), '/foo', true)
        then:
        result.name == 'build-data'
        result.mountPath == '/foo'
        result.subPath == null
        result.readOnly

        when:
        result = k8sService.mountBuildStorage(Path.of('/foo/work/x1'), '/foo', true)
        then:
        result.name == 'build-data'
        result.mountPath == '/foo/work/x1'
        result.subPath == 'work/x1'
        result.readOnly

        when:
        result = k8sService.mountBuildStorage(Path.of('/foo/work/x1'), null, false)
        then:
        result.name == 'build-data'
        result.mountPath == '/foo/work/x1'
        !result.readOnly

        cleanup:
        ctx.close()
    }

    def 'should create build vol' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.volumeBuildStorage('/foo/work/x1', null)
        then:
        result.name == 'build-data'
        result.hostPath.path == '/foo/work/x1'

        when:
        result = k8sService.volumeBuildStorage('/foo/work/x1', 'foo')
        then:
        result.name == 'build-data'
        result.persistentVolumeClaim.claimName == 'foo'

        cleanup:
        ctx.close()
    }

    def 'should get docker config vol' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def mount = k8sService.mountHostPath(Path.of('/foo/work/x1/config.json'), '/foo','/home/user/.docker/config.json')
        then:
        mount.name == 'build-data'
        mount.mountPath == '/home/user/.docker/config.json'
        mount.readOnly
        mount.subPath == 'work/x1/config.json'

        cleanup:
        ctx.close()
    }

    def 'should create build pod for buildkit' () {
        given:
        def PROPS = [
                'wave.build.workspace'            : '/build/work',
                'wave.build.k8s.namespace'        : 'my-ns',
                'wave.build.k8s.configPath'       : '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build']
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.buildSpec('foo', 'my-image:latest', ['this', 'that'], Path.of('/build/work/xyz'), Path.of('/build/work/xyz/config.json'), Duration.ofSeconds(10), [:])
        then:
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.activeDeadlineSeconds == 10
        and:
        verifyAll(result.spec.containers.get(0)) {
            name == 'foo'
            image == 'my-image:latest'
            args == ['this', 'that']
            env.name == ['BUILDKITD_FLAGS']
            env.value == ['--oci-worker-no-process-sandbox']
            securityContext.privileged == false
            securityContext.appArmorProfile.type == 'Unconfined'
            command == ['buildctl-daemonless.sh']
            securityContext.privileged == false
            securityContext.appArmorProfile.type == 'Unconfined'
            volumeMounts.size() == 2
            volumeMounts.get(0).name == 'build-data'
            volumeMounts.get(0).mountPath == '/home/user/.docker/config.json'
            volumeMounts.get(0).subPath == 'work/xyz/config.json'
            volumeMounts.get(1).name == 'build-data'
            volumeMounts.get(1).mountPath == '/build/work/xyz'
            volumeMounts.get(1).subPath == 'work/xyz'
        }
        and:
        result.spec.volumes.get(0).name == 'build-data'
        result.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'

        cleanup:
        ctx.close()
    }

    def 'should create build pod for singularity' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def workDir = Path.of('/build/work/xyz')
        when:
        def result = k8sService.buildSpec('foo', 'singularity:latest', ['this','that'], workDir, workDir.resolve('config.json'), Duration.ofSeconds(10), [:])
        then:
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.activeDeadlineSeconds == 10
        and:

        verifyAll(result.spec.containers.get(0)) {
            name == 'foo'
            image == 'singularity:latest'
            command == ['this', 'that']
            args == []
            volumeMounts.size() == 3
            volumeMounts.get(0).name == 'build-data'
            volumeMounts.get(0).mountPath == '/root/.singularity/docker-config.json'
            volumeMounts.get(0).subPath == 'work/xyz/config.json'
            volumeMounts.get(1).name == 'build-data'
            volumeMounts.get(1).mountPath == '/root/.singularity/remote.yaml'
            volumeMounts.get(1).subPath == 'work/xyz/singularity-remote.yaml'
            volumeMounts.get(2).name == 'build-data'
            volumeMounts.get(2).mountPath == '/build/work/xyz'
            volumeMounts.get(2).subPath == 'work/xyz'
            getWorkingDir() == null
            getSecurityContext().privileged
        }
        and:
        result.spec.volumes.get(0).name == 'build-data'
        result.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'

        cleanup:
        ctx.close()
    }

    def 'should create build pod without init container' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.buildSpec('foo', 'my-image:latest', ['this','that'], Path.of('/build/work/xyz'), null, Duration.ofSeconds(10), [:])

        then:
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.activeDeadlineSeconds == 10
        and:
        !result.spec.initContainers
        and:
        verifyAll(result.spec.containers.get(0)) {
            name == 'foo'
            image == 'my-image:latest'
            args == ['this', 'that']
            env.name == ['BUILDKITD_FLAGS']
            env.value == ['--oci-worker-no-process-sandbox']
            securityContext.privileged == false
            securityContext.appArmorProfile.type == 'Unconfined'
            volumeMounts.size() == 1
            volumeMounts.get(0).name == 'build-data'
            volumeMounts.get(0).mountPath == '/build/work/xyz'
            volumeMounts.get(0).subPath == 'work/xyz'
        }
        and:
        result.spec.volumes.get(0).name == 'build-data'
        result.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'


        cleanup:
        ctx.close()
    }

    def 'should add labels ' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.labels': ['department': 'unit a','organization': 'org']
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.buildSpec('foo', 'my-image:latest', ['this','that'], Path.of('/build/work/xyz'), null, Duration.ofSeconds(10), [:])

        then:
        result.metadata.name == 'foo'
        result.metadata.labels.toString() == PROPS['wave.build.k8s.labels'].toString()
        and:
        ctx.close()
    }

    def 'should add nodeselector' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.node-selector': [
                        'linux/amd64': 'service=wave-build',
                        'linux/arm64': 'service=wave-build-arm64'
                ],
                'wave.build.k8s.resources.requests.cpu': '2',
                'wave.build.k8s.resources.requests.memory': '4Gi',
        ] as Map<String,Object>
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.buildSpec('foo', 'my-image:latest', ['this','that'], Path.of('/build/work/xyz'), null, Duration.ofSeconds(10), PROPS['wave.build.k8s.node-selector'] as Map<String,String>)

        then:
        result.spec.nodeSelector.toString() == PROPS['wave.build.k8s.node-selector'].toString()
        and:
        result.spec.getContainers().get(0).getResources().getRequests().get('cpu') == new Quantity('2')
        result.spec.getContainers().get(0).getResources().getRequests().get('memory') == new Quantity('4Gi')
        and:
        ctx.close()
    }

    def 'should add serviceAccount' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)

        when:
        def result = k8sService.buildSpec('foo', 'my-image:latest', ['this','that'], Path.of('/build/work/xyz'), null, Duration.ofSeconds(10), [:])

        then:
        result.spec.serviceAccount == PROPS['wave.build.k8s.service-account']
        and:
        ctx.close()
    }

    def 'should create transfer job spec with defaults' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def config = Mock(BlobCacheConfig) {
            getTransferTimeout() >> Duration.ofMinutes(10)
            getEnvironment() >> [:]
            getRetryAttempts() >> 5
        }

        when:
        def result = k8sService.createTransferJobSpec('foo', 'my-image:latest', ['this','that'], config, null)
        result
        then:
        result.spec.activeDeadlineSeconds == 1200
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.backoffLimit == 5
        and:
        verifyAll(result.spec.template.spec) {
            serviceAccount == null
            containers.get(0).name == 'foo'
            containers.get(0).image == 'my-image:latest'
            containers.get(0).args ==  ['this','that']
            !containers.get(0).getEnv()
            !containers.get(0).getResources().limits
            !containers.get(0).getResources().requests
        }
        ctx.close()
    }

    def 'should create transfer job spec with custom settings' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.service-account': 'foo-sa',
                'wave.build.k8s.configPath': '/home/kube.config' ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def config = Mock(BlobCacheConfig) {
            getTransferTimeout() >> Duration.ofMinutes(10)
            getEnvironment() >> ['FOO':'one', 'BAR':'two']
            getRequestsCpu() >> '2'
            getRequestsMemory() >> '8Gi'
            getRetryAttempts() >> 3
        }

        when:
        def result = k8sService.createTransferJobSpec('foo', 'my-image:latest', ['this','that'], config, null)
        then:
        result.spec.activeDeadlineSeconds == 1200
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.backoffLimit == 3
        and:
        verifyAll(result.spec.template.spec) {
            serviceAccount == 'foo-sa'
            containers.get(0).name == 'foo'
            containers.get(0).image == 'my-image:latest'
            containers.get(0).args ==  ['this','that']
            containers.get(0).getEnv().get(0) == new V1EnvVar().name('FOO').value('one')
            containers.get(0).getEnv().get(1) == new V1EnvVar().name('BAR').value('two')
            containers.get(0).getResources().requests.get('cpu') == new Quantity('2')
            containers.get(0).getResources().requests.get('memory') == new Quantity('8Gi')
            !containers.get(0).getResources().limits
        }

        cleanup:
        ctx.close()
    }

    def "getLatestPodForJob should return the latest pod when multiple pods are present"() {
        given:
        def jobName = "test-job"
        def namespace = "test-ns"
        def pod1 = new V1Pod().metadata(new V1ObjectMeta().creationTimestamp(OffsetDateTime.now().minusDays(1)))
        def pod2 = new V1Pod().metadata(new V1ObjectMeta().creationTimestamp(OffsetDateTime.now()))
        def allPods = new V1PodList().items(Arrays.asList(pod1, pod2))
        def api = Mock(CoreV1Api)
        def  podRequest2 = Mock(CoreV1Api. APIlistNamespacedPodRequest)
        podRequest2.execute() >> allPods
        def  podRequest1 = Mock(CoreV1Api. APIlistNamespacedPodRequest)
        podRequest1.labelSelector("job-name=${jobName}") >> podRequest2
        api.listNamespacedPod(namespace) >> podRequest1
        def k8sClient = new K8sClient() {
            @Override
            ApiClient apiClient() {
                return null
            }
            CoreV1Api coreV1Api() {
                return api
            }
        }
        and:
        def k8sService = new K8sServiceImpl(k8sClient: k8sClient, namespace: namespace)

        when:
        def latestPod = k8sService.getLatestPodForJob(jobName)

        then:
        latestPod == pod2
    }

    def "getLatestPodForJob should return null when no pod is present"() {
        given:
        def jobName = "test-job"
        def namespace = "test-ns"
        def api = Mock(CoreV1Api)
        def  podRequest2 = Mock(CoreV1Api. APIlistNamespacedPodRequest)
        podRequest2.execute() >> null
        def  podRequest1 = Mock(CoreV1Api. APIlistNamespacedPodRequest)
        podRequest1.labelSelector("job-name=${jobName}") >> podRequest2
        api.listNamespacedPod(namespace) >> podRequest1
        def k8sClient = new K8sClient() {
            @Override
            ApiClient apiClient() {
                return null
            }
            CoreV1Api coreV1Api() {
                return api
            }
        }
        and:
        def k8sService = new K8sServiceImpl(k8sClient: k8sClient, namespace: namespace)

        when:
        def latestPod = k8sService.getLatestPodForJob(jobName)

        then:
        latestPod == null
    }

    def 'buildJobSpec should create job with singularity image'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build',
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'the-job-name'
        def containerImage = 'singularity:latest'
        def args = ['singularity', '--this', '--that']
        def workDir = Path.of('/build/work/xyz')
        def credsFile = workDir.resolve('config.json')
        def timeout = Duration.ofMinutes(10)
        def nodeSelector = [key: 'value']

        when:
        def job = k8sService.buildJobSpec(name, containerImage, args, workDir, credsFile, timeout, nodeSelector)

        then:
        job.spec.activeDeadlineSeconds == 1200
        job.spec.backoffLimit == 1
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].command == args
        !job.spec.template.spec.containers[0].securityContext.privileged
        and:
        job.spec.template.spec.containers.get(0).getWorkingDir() == '/tmp'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.size() == 2
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).name == 'singularity'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).mountPath == '/singularity'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).mountPath == '/build/work/xyz'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).subPath == 'work/xyz'
        and:
        job.spec.template.spec.volumes.size() == 2
        and:
        job.spec.template.spec.volumes.get(0).name == 'build-data'
        job.spec.template.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'
        and:
        job.spec.template.spec.volumes.get(1).name == 'singularity'
        job.spec.template.spec.volumes.get(1).emptyDir != null
        and:
        job.spec.template.spec.dnsPolicy == null
        job.spec.template.spec.dnsConfig == null
        and: 'init container should use configured singularity-image-init'
        job.spec.template.spec.initContainers.size() == 1
        job.spec.template.spec.initContainers[0].name == 'permissions-fix'
        job.spec.template.spec.initContainers[0].image == 'public.cr.seqera.io/wave/busybox:latest'

        cleanup:
        ctx.close()
    }

    def 'buildJobSpec should create job with docker image'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.retry-attempts': 3
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'test-job'
        def containerImage = 'docker://test-image'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/xyz')
        def credsFile = workDir.resolve('config.json')
        def timeout = Duration.ofMinutes(10)
        def nodeSelector = [key: 'value']

        when:
        def job = k8sService.buildJobSpec(name, containerImage, args, workDir, credsFile, timeout, nodeSelector)

        then:
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].env.find { it.name == 'BUILDKITD_FLAGS' }
        job.spec.template.spec.containers[0].command == ['buildctl-daemonless.sh']
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].securityContext.privileged == false
        job.spec.template.spec.containers[0].securityContext.appArmorProfile.type == 'Unconfined'

        and:
        job.spec.activeDeadlineSeconds == 1200
        job.spec.template.spec.activeDeadlineSeconds == 600

        and:
        job.spec.template.spec.containers.get(0).getWorkingDir() == '/tmp'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.size() == 2
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).mountPath == '/home/user/.docker/config.json'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).subPath == 'work/xyz/config.json'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).mountPath == '/build/work/xyz'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).subPath == 'work/xyz'
        and:
        job.spec.template.spec.volumes.get(0).name == 'build-data'
        job.spec.template.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'
        and:
        job.spec.template.spec.dnsPolicy == null
        job.spec.template.spec.dnsConfig == null

        cleanup:
        ctx.close()
    }

    def 'should create job request with resource limits'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.retry-attempts': 3,
                'wave.build.k8s.resources.requests.cpu': '2',
                'wave.build.k8s.resources.requests.memory': '8Gi',
                'wave.build.k8s.resources.limits.cpu': '4',
                'wave.build.k8s.resources.limits.memory': '16Gi'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'test-job'
        def containerImage = 'docker://test-image'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/xyz')
        def credsFile = workDir.resolve('config.json')
        def timeout = Duration.ofMinutes(10)
        def nodeSelector = [key: 'value']

        when:
        def job = k8sService.buildJobSpec(name, containerImage, args, workDir, credsFile, timeout, nodeSelector)

        then:
        job.spec.activeDeadlineSeconds == 1200
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].env.find { it.name == 'BUILDKITD_FLAGS' }
        job.spec.template.spec.containers[0].command == ['buildctl-daemonless.sh']
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].securityContext.privileged == false
        job.spec.template.spec.containers[0].securityContext.appArmorProfile.type == 'Unconfined'

        and:
        job.spec.template.spec.containers.get(0).getWorkingDir() == '/tmp'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.size() == 2
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).mountPath == '/home/user/.docker/config.json'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).subPath == 'work/xyz/config.json'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).mountPath == '/build/work/xyz'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).subPath == 'work/xyz'
        and:
        job.spec.template.spec.volumes.get(0).name == 'build-data'
        job.spec.template.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'
        and:
        job.spec.template.spec.containers.get(0).resources.requests.get('cpu') == new Quantity('2')
        job.spec.template.spec.containers.get(0).resources.requests.get('memory') == new Quantity('8Gi')
        and:
        job.spec.template.spec.containers.get(0).resources.limits.get('cpu') == new Quantity('4')
        job.spec.template.spec.containers.get(0).resources.limits.get('memory') == new Quantity('16Gi')

        cleanup:
        ctx.close()
    }

    def 'should create job request with resource limits'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.retry-attempts': 3,
                'wave.build.k8s.resources.requests.cpu': '2',
                'wave.build.k8s.resources.requests.memory': '8Gi',
                'wave.build.k8s.resources.limits.cpu': '4',
                'wave.build.k8s.resources.limits.memory': '16Gi'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'test-job'
        def containerImage = 'docker://test-image'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/xyz')
        def credsFile = workDir.resolve('config.json')
        def timeout = Duration.ofMinutes(10)
        def nodeSelector = [key: 'value']

        when:
        def job = k8sService.buildJobSpec(name, containerImage, args, workDir, credsFile, timeout, nodeSelector)

        then:
        job.spec.activeDeadlineSeconds == 1200
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].env.find { it.name == 'BUILDKITD_FLAGS' }
        job.spec.template.spec.containers[0].command == ['buildctl-daemonless.sh']
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].securityContext.privileged == false
        job.spec.template.spec.containers[0].securityContext.appArmorProfile.type == 'Unconfined'

        and:
        job.spec.template.spec.containers.get(0).getWorkingDir() == '/tmp'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.size() == 2
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).mountPath == '/home/user/.docker/config.json'
        job.spec.template.spec.containers.get(0).volumeMounts.get(0).subPath == 'work/xyz/config.json'
        and:
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).name == 'build-data'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).mountPath == '/build/work/xyz'
        job.spec.template.spec.containers.get(0).volumeMounts.get(1).subPath == 'work/xyz'
        and:
        job.spec.template.spec.volumes.get(0).name == 'build-data'
        job.spec.template.spec.volumes.get(0).persistentVolumeClaim.claimName == 'build-claim'
        and:
        job.spec.template.spec.containers.get(0).resources.requests.get('cpu') == new Quantity('2')
        job.spec.template.spec.containers.get(0).resources.requests.get('memory') == new Quantity('8Gi')
        and:
        job.spec.template.spec.containers.get(0).resources.limits.get('cpu') == new Quantity('4')
        job.spec.template.spec.containers.get(0).resources.limits.get('memory') == new Quantity('16Gi')

        cleanup:
        ctx.close()
    }

    def 'should create scan job spec with valid inputs'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/work/dir')
        def credsFile = Path.of('/creds/file')
        def scanConfig = Mock(ScanConfig) {
            getTimeout() >> Duration.ofMinutes(15)
            getCacheDirectory() >> Path.of('/build/cache/dir')
            getRequestsCpu() >> '2'
            getRequestsMemory() >> '4Gi'
            getEnvironmentAsTuples() >> [new Tuple2<String, String>('FOO', 'abc'), new Tuple2<String, String>('BAR', 'xyz')]
        }

        when:
        def job = k8sService.scanJobSpec(name, containerImage, args, workDir, credsFile, scanConfig, null)

        then:
        job.spec.activeDeadlineSeconds == 1800
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.requests.get('cpu') == new Quantity('2')
        job.spec.template.spec.containers[0].resources.requests.get('memory') == new Quantity('4Gi')
        job.spec.template.spec.containers[0].env == [ new V1EnvVar().name('FOO').value('abc'), new V1EnvVar().name('BAR').value('xyz') ]
        job.spec.template.spec.volumes.size() == 1
        job.spec.template.spec.volumes[0].persistentVolumeClaim.claimName == 'bar'
        job.spec.template.spec.restartPolicy == 'Never'
        and:
        job.spec.template.spec.dnsPolicy == null
        job.spec.template.spec.dnsConfig == null

        cleanup:
        ctx.close()
    }

    def 'should create scan job spec without creds file'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/work/dir')
        def credsFile = null
        def scanConfig = Mock(ScanConfig) {
            getTimeout() >> Duration.ofMinutes(15)
            getCacheDirectory() >> Path.of('/build/cache/dir')
            getRequestsCpu() >> '2'
            getRequestsMemory() >> '4Gi'
        }

        when:
        def job = k8sService.scanJobSpec(name, containerImage, args, workDir, credsFile, scanConfig, null)

        then:
        job.spec.activeDeadlineSeconds == 1800
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.requests.get('cpu') == new Quantity('2')
        job.spec.template.spec.containers[0].resources.requests.get('memory') == new Quantity('4Gi')
        job.spec.template.spec.volumes.size() == 1
        job.spec.template.spec.volumes[0].persistentVolumeClaim.claimName == 'bar'
        job.spec.template.spec.restartPolicy == 'Never'

        cleanup:
        ctx.close()
    }

    def 'should create scan job spec without node selector'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/work/dir')
        def credsFile = Path.of('/creds/file')
        def scanConfig = Mock(ScanConfig) {
            getTimeout() >> Duration.ofMinutes(15)
            getCacheDirectory() >> Path.of('/build/cache/dir')
            getRequestsCpu() >> '2'
            getRequestsMemory() >> '4Gi'
        }

        when:
        def job = k8sService.scanJobSpec(name, containerImage, args, workDir, credsFile, scanConfig, null)

        then:
        job.spec.activeDeadlineSeconds == 1800
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.backoffLimit == 1
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.requests.get('cpu') == new Quantity('2')
        job.spec.template.spec.containers[0].resources.requests.get('memory') == new Quantity('4Gi')
        job.spec.template.spec.volumes.size() == 1
        job.spec.template.spec.volumes[0].persistentVolumeClaim.claimName == 'bar'
        job.spec.template.spec.restartPolicy == 'Never'

        cleanup:
        ctx.close()
    }

    def 'should create soci index job spec'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def args = ['soci-indexer', 'index', '-source', 'docker.io/library/ubuntu@sha256:a']
        def workDir = Path.of('/build/work/si-1')
        def credsFile = Path.of('/build/work/si-1/config.json')
        def config = new SociConfig(limitsMemory: '1Gi', jobTimeout: Duration.ofMinutes(10))

        when:
        def job = k8sService.sociIndexJobSpec('si-1', 'soci-indexer:v1', args, workDir, credsFile, config, null)

        then:
        job.spec.activeDeadlineSeconds == 1200
        job.metadata.name == 'si-1'
        job.spec.template.spec.containers[0].image == 'soci-indexer:v1'
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.limits.memory.toSuffixedString() == '1Gi'
        job.spec.template.spec.containers[0].env == [new V1EnvVar().name('DOCKER_CONFIG').value('/tmp/docker')]
        and:
        with(job.spec.template.spec.containers[0].volumeMounts[0]) {
            mountPath == '/tmp/docker/config.json'
            readOnly == true
            subPath == 'work/si-1/config.json'
        }

        cleanup:
        ctx.close()
    }

    def 'should create mirror job spec'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
                'wave.mirror.retry-attempts': 3
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/dir')
        def credsFile = Path.of('/build/work/dir/creds/file')
        def mirrorConfig = Mock(MirrorConfig) {
            getMaxDuration() >> Duration.ofMinutes(20)
            getRequestsCpu() >> null
            getRequestsMemory() >> null
        }

        when:
        def job = k8sService.mirrorJobSpec(name, containerImage, args, workDir, credsFile, mirrorConfig, null)

        then:
        job.spec.activeDeadlineSeconds == 2400
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.backoffLimit == 1
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.requests == [:]
        job.spec.template.spec.containers[0].env == [new V1EnvVar().name('REGISTRY_AUTH_FILE').value('/tmp/config.json')]
        and:
        job.spec.template.spec.containers[0].volumeMounts.size() == 2
        and:
        with(job.spec.template.spec.containers[0].volumeMounts[0]) {
            mountPath == '/tmp/config.json'
            readOnly == true
            subPath == 'work/dir/creds/file'
        }
        and:
        with(job.spec.template.spec.containers[0].volumeMounts[1]) {
            mountPath == '/build/work/dir'
            readOnly == true
            subPath == 'work/dir'
        }
        and:
        job.spec.template.spec.volumes.size() == 1
        job.spec.template.spec.volumes[0].persistentVolumeClaim.claimName == 'bar'
        job.spec.template.spec.restartPolicy == 'Never'
        and:
        job.spec.template.spec.dnsPolicy == null
        job.spec.template.spec.dnsConfig == null

        cleanup:
        ctx.close()
    }

    def 'should create scan job spec without resource requests'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
                'wave.scan.retry-attempts': 3
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/work/dir')
        def credsFile = Path.of('/creds/file')
        def scanConfig = Mock(ScanConfig) {
            getTimeout() >> Duration.ofMinutes(15)
            getCacheDirectory() >> Path.of('/build/cache/dir')
            getRequestsCpu() >> null
            getRequestsMemory() >> null
        }

        when:
        def job = k8sService.scanJobSpec(name, containerImage, args, workDir, credsFile, scanConfig, null)

        then:
        job.spec.activeDeadlineSeconds == 1800
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.backoffLimit == 1
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.requests == [:]
        job.spec.template.spec.volumes.size() == 1
        job.spec.template.spec.volumes[0].persistentVolumeClaim.claimName == 'bar'
        job.spec.template.spec.restartPolicy == 'Never'

        cleanup:
        ctx.close()
    }

    private V1Job jobActive() {
        def status = new V1JobStatus()
        status.startTime(OffsetDateTime.now())
        status.setActive(1)
        status.setFailed(2)
        def result = new V1Job()
        result.setStatus(status)
        return result
    }

    private V1Job jobSucceeded() {
        def status = new V1JobStatus()
        status.startTime(OffsetDateTime.now())
        status.setSucceeded(1)
        status.setFailed(2)

        def result = new V1Job()
        result.setStatus(status)
        return result
    }

    private V1Job jobFailed() {
        def status = new V1JobStatus();
        status.startTime(OffsetDateTime.now())
        status.setFailed(3) // <-- failed 3 times
        def spec = new V1JobSpec()
        spec.setBackoffLimit(2) // <-- max 2 retries
        def result = new V1Job()
        result.setStatus(status)
        result.setSpec(spec)
        return result
    }

    private V1Job jobFailedWitMoreRetries() {
        def status = new V1JobStatus();
        status.startTime(OffsetDateTime.now())
        status.setFailed(1) // <-- failed 1 time
        def spec = new V1JobSpec()
        spec.setBackoffLimit(2) // <-- max 2 retries
        def result = new V1Job()
        result.setStatus(status)
        result.setSpec(spec)
        return result
    }

    private V1Job jobCompleted() {
        def status = new V1JobStatus();
        status.startTime(OffsetDateTime.now())
        status.setFailed(1) // <-- failed 1 time
        status.setCompletionTime(OffsetDateTime.now())
        def result = new V1Job()
        result.setStatus(status)
        return result
    }

    private V1Job jobStarted() {
        def status = new V1JobStatus();
        status.startTime(OffsetDateTime.now())
        def result = new V1Job()
        result.setStatus(status)
        return result
    }

    private V1Job jobUnknown() {
        def status = new V1JobStatus();
        def result = new V1Job()
        result.setStatus(status)
        return result
    }

    private V1Job jobConditionFailed() {
        def failure = new V1JobCondition().reason('PodFailurePolicy').message("Container bd-53e3f909446988d1-1 for pod wave-build/bd-53e3f909446988d1-1-m9plq failed with exit code 1 matching FailJob rule at index 2")
        def status = new V1JobStatus()
        status.setFailed(1) // <-- failed 1 times
        def spec = new V1JobSpec()
        spec.setBackoffLimit(1) // <-- max 1 retries
        status.conditions([failure])
        def result = new V1Job()
        result.setStatus(status)
        result.setSpec(spec)
        return result
    }

    @Unroll
    def 'should validate get status' () {
        given:
        def NS = 'foo'
        def NAME = 'bar'
        def api = Mock(BatchV1Api)
        def client = Mock(K8sClient) { batchV1Api()>>api }
        def service = Spy(new K8sServiceImpl(namespace:NS, k8sClient: client))
        def jobRequest = Mock(BatchV1Api. APIreadNamespacedJobRequest)

        when:
        def status = service.getJobStatus(NAME)

        then:
        jobRequest.execute() >> JOB
        1 * api.readNamespacedJob(NAME, NS) >> jobRequest
        and:
        status == EXPECTED

        where:
        JOB                       | EXPECTED
        null                      | null
        jobActive()               | K8sService.JobStatus.Pending
        jobSucceeded()            | K8sService.JobStatus.Succeeded
        jobFailed()               | K8sService.JobStatus.Failed
        jobFailedWitMoreRetries() | K8sService.JobStatus.Pending
        jobCompleted()            | K8sService.JobStatus.Failed
        jobStarted()              | K8sService.JobStatus.Pending
        jobUnknown()              | K8sService.JobStatus.Pending
        jobConditionFailed()      | K8sService.JobStatus.Failed
    }

    def 'should adopt the existing job when a launch is redelivered'() {
        given:
        def NS = 'foo'
        def NAME = 'wave-build-123'
        def k8sClient = Mock(K8sClient)
        def api = Mock(BatchV1Api)
        def createRequest = Mock(BatchV1Api.APIcreateNamespacedJobRequest)
        def readRequest = Mock(BatchV1Api.APIreadNamespacedJobRequest)
        def existing = new V1Job(metadata: new V1ObjectMeta(name: NAME))
        def service = new K8sServiceImpl(k8sClient: k8sClient, namespace: NS, buildConfig: new BuildConfig())

        when:
        def result = service.launchBuildJob(NAME, 'docker://test-image', ['arg1'], Path.of('/build/work/xyz'), null, Duration.ofMinutes(10), null)

        then: 'the job is created by the first launch attempt'
        1 * k8sClient.batchV1Api() >> api
        1 * api.createNamespacedJob(NS, _) >> createRequest
        1 * createRequest.execute() >> { throw new ApiException(409, 'Conflict', null, '{"reason":"AlreadyExists"}') }
        and: 'the redelivered launch adopts the running job instead of failing'
        1 * api.readNamespacedJob(NAME, NS) >> readRequest
        1 * readRequest.execute() >> existing
        and:
        noExceptionThrown()
        result.is(existing)
    }

    def 'should propagate a job launch failure other than a conflict'() {
        given:
        def NS = 'foo'
        def NAME = 'wave-build-123'
        def k8sClient = Mock(K8sClient)
        def api = Mock(BatchV1Api)
        def createRequest = Mock(BatchV1Api.APIcreateNamespacedJobRequest)
        def service = new K8sServiceImpl(k8sClient: k8sClient, namespace: NS, buildConfig: new BuildConfig())

        when:
        service.launchBuildJob(NAME, 'docker://test-image', ['arg1'], Path.of('/build/work/xyz'), null, Duration.ofMinutes(10), null)

        then:
        1 * k8sClient.batchV1Api() >> api
        1 * api.createNamespacedJob(NS, _) >> createRequest
        1 * createRequest.execute() >> { throw new ApiException(403, 'Forbidden') }
        and:
        0 * api.readNamespacedJob(_, _)
        and:
        def e = thrown(ApiException)
        e.code == 403
    }

    def 'should adopt the existing soci index job when a launch is redelivered'() {
        given:
        def NS = 'foo'
        def NAME = 'si-123'
        def WORK_DIR = Path.of('/build/work/si-123')
        def config = new SociConfig()
        def spec = new V1Job(metadata: new V1ObjectMeta(name: NAME))
        def existing = new V1Job(metadata: new V1ObjectMeta(name: NAME))
        def k8sClient = Mock(K8sClient)
        def api = Mock(BatchV1Api)
        def createRequest = Mock(BatchV1Api.APIcreateNamespacedJobRequest)
        def readRequest = Mock(BatchV1Api.APIreadNamespacedJobRequest)
        def service = Spy(new K8sServiceImpl(k8sClient: k8sClient, namespace: NS))

        when:
        def result = service.launchSociIndexJob(NAME, 'soci-indexer:v1', ['index'], WORK_DIR, null, config, null)

        then:
        1 * service.sociIndexJobSpec(NAME, 'soci-indexer:v1', ['index'], WORK_DIR, null, config, null) >> spec
        1 * k8sClient.batchV1Api() >> api
        1 * api.createNamespacedJob(NS, spec) >> createRequest
        1 * createRequest.execute() >> { throw new ApiException(409, 'Conflict', null, '{"reason":"AlreadyExists"}') }
        1 * api.readNamespacedJob(NAME, NS) >> readRequest
        1 * readRequest.execute() >> existing
        and:
        result.is(existing)
    }

    def 'should create scan job spec with dns config'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
                'wave.scan.retry-attempts': 3,
                'wave.build.k8s.dns.servers': ['1.1.1.1', '8.8.8.8'],
                'wave.build.k8s.dns.policy': 'None'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/work/dir')
        def credsFile = Path.of('/creds/file')
        def scanConfig = Mock(ScanConfig) {
            getTimeout() >> Duration.ofMinutes(15)
            getCacheDirectory() >> Path.of('/build/cache/dir')
            getRequestsCpu() >> null
            getRequestsMemory() >> null
        }

        when:
        def job = k8sService.scanJobSpec(name, containerImage, args, workDir, credsFile, scanConfig, null)

        then:
        job.spec.activeDeadlineSeconds == 1800
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.backoffLimit == 1
        and:
        verifyAll(job.spec.template.spec) {
            containers[0].image == containerImage
            containers[0].args == args
            containers[0].resources.requests == [:]
            volumes.size() == 1
            volumes[0].persistentVolumeClaim.claimName == 'bar'
            restartPolicy == 'Never'
            dnsConfig.nameservers == ['1.1.1.1', '8.8.8.8']
            dnsPolicy == 'None'
        }

        cleanup:
        ctx.close()
    }

    def 'should create transfer job with dns config' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.service-account': 'foo-sa',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.dns.servers': ['1.1.1.1', '8.8.8.8'],
                'wave.build.k8s.dns.policy': 'None'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def config = Mock(BlobCacheConfig) {
            getTransferTimeout() >> Duration.ofMinutes(10)
            getEnvironment() >> ['FOO':'one', 'BAR':'two']
            getRequestsCpu() >> '2'
            getRequestsMemory() >> '8Gi'
            getRetryAttempts() >> 3
        }

        when:
        def result = k8sService.createTransferJobSpec('foo', 'my-image:latest', ['this','that'], config, null)
        then:
        result.spec.activeDeadlineSeconds == 1200
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.backoffLimit == 3
        and:
        verifyAll(result.spec.template.spec) {
            serviceAccount == 'foo-sa'
            containers.get(0).name == 'foo'
            containers.get(0).image == 'my-image:latest'
            containers.get(0).args ==  ['this','that']
            containers.get(0).getEnv().get(0) == new V1EnvVar().name('FOO').value('one')
            containers.get(0).getEnv().get(1) == new V1EnvVar().name('BAR').value('two')
            containers.get(0).getResources().requests.get('cpu') == new Quantity('2')
            containers.get(0).getResources().requests.get('memory') == new Quantity('8Gi')
            !containers.get(0).getResources().limits
            dnsConfig.nameservers == ['1.1.1.1', '8.8.8.8']
            dnsPolicy == 'None'
        }

        cleanup:
        ctx.close()
    }

    def 'should create transfer job with dns config' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.service-account': 'foo-sa',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.dns.servers': ['1.1.1.1', '8.8.8.8'],
                'wave.build.k8s.dns.policy': 'None'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def config = Mock(BlobCacheConfig) {
            getTransferTimeout() >> Duration.ofMinutes(10)
            getEnvironment() >> ['FOO':'one', 'BAR':'two']
            getRequestsCpu() >> '2'
            getRequestsMemory() >> '8Gi'
            getRetryAttempts() >> 3
        }

        when:
        def result = k8sService.createTransferJobSpec('foo', 'my-image:latest', ['this','that'], config, null)
        then:
        result.spec.activeDeadlineSeconds == 1200
        result.metadata.name == 'foo'
        result.metadata.namespace == 'my-ns'
        and:
        result.spec.backoffLimit == 3
        and:
        verifyAll(result.spec.template.spec) {
            serviceAccount == 'foo-sa'
            containers.get(0).name == 'foo'
            containers.get(0).image == 'my-image:latest'
            containers.get(0).args ==  ['this','that']
            containers.get(0).getEnv().get(0) == new V1EnvVar().name('FOO').value('one')
            containers.get(0).getEnv().get(1) == new V1EnvVar().name('BAR').value('two')
            containers.get(0).getResources().requests.get('cpu') == new Quantity('2')
            containers.get(0).getResources().requests.get('memory') == new Quantity('8Gi')
            !containers.get(0).getResources().limits
            dnsConfig.nameservers == ['1.1.1.1', '8.8.8.8']
            dnsPolicy == 'None'
        }

        cleanup:
        ctx.close()
    }

    @Unroll
    def 'should validate failure condition' () {
        expect:
        K8sServiceImpl.isPodFailCondition(COND) == EXPECTED

        where:
        EXPECTED        | COND
        false           | new V1JobCondition()
        false           | new V1JobCondition().reason('foo')
        false           | new V1JobCondition().reason('PodFailurePolicy').message('foo')
        false           | new V1JobCondition().reason('PodFailurePolicy').message("Container bd-53e3f909446988d1-1 for pod wave-build/bd-53e3f909446988d1-1-m9plq succeed with exit code 1 matching FailJob rule at index 2")
        and:
        true            | new V1JobCondition().reason('PodFailurePolicy').message("Container bd-53e3f909446988d1-1 for pod wave-build/bd-53e3f909446988d1-1-m9plq failed with exit code 1 matching FailJob rule at index 2")

    }

    def 'should add node selector in scan job'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/work/dir')
        def credsFile = Path.of('/creds/file')
        def scanConfig = Mock(ScanConfig) {
            getTimeout() >> Duration.ofMinutes(15)
            getCacheDirectory() >> Path.of('/build/cache/dir')
        }
        def nodeSelector = [service: 'wave-build']

        when:
        def job = k8sService.scanJobSpec(name, containerImage, args, workDir, credsFile, scanConfig, nodeSelector)

        then:
        job.spec.activeDeadlineSeconds == 1800
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.volumes.size() == 1
        job.spec.template.spec.volumes[0].persistentVolumeClaim.claimName == 'bar'
        job.spec.template.spec.restartPolicy == 'Never'
        and:
        job.spec.template.spec.nodeSelector == ['service':'wave-build']

        cleanup:
        ctx.close()
    }

    def 'should add node selector in transfer job' () {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.service-account': 'foo-sa',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.dns.servers': ['1.1.1.1', '8.8.8.8'],
                'wave.build.k8s.dns.policy': 'None'
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def config = Mock(BlobCacheConfig) {
            getTransferTimeout() >> Duration.ofMinutes(10)
            getEnvironment() >> ['FOO':'one', 'BAR':'two']
        }
        def nodeSelector = [service: 'wave-build']

        when:
        def job = k8sService.createTransferJobSpec('foo', 'my-image:latest', ['this','that'], config, nodeSelector)
        then:
        job.spec.activeDeadlineSeconds == 1200
        job.metadata.name == 'foo'
        job.metadata.namespace == 'my-ns'
        job.spec.template.spec.nodeSelector == ['service':'wave-build']
        and:
        verifyAll(job.spec.template.spec) {
            serviceAccount == 'foo-sa'
            containers.get(0).name == 'foo'
            containers.get(0).image == 'my-image:latest'
            containers.get(0).args ==  ['this','that']
            !containers.get(0).getResources().limits
            dnsConfig.nameservers == ['1.1.1.1', '8.8.8.8']
            dnsPolicy == 'None'
        }

        cleanup:
        ctx.close()
    }

    def 'should add node selector in mirror job'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'foo',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'bar',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.k8s.service-account': 'theAdminAccount',
                'wave.mirror.retry-attempts': 3,
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'scan-job'
        def containerImage = 'scan-image:latest'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/dir')
        def credsFile = Path.of('/build/work/dir/creds/file')
        def mirrorConfig = Mock(MirrorConfig) {
            getMaxDuration() >> Duration.ofMinutes(20)
        }
        def nodeSelector = [service: 'wave-build']

        when:
        def job = k8sService.mirrorJobSpec(name, containerImage, args, workDir, credsFile, mirrorConfig, nodeSelector)

        then:
        job.spec.activeDeadlineSeconds == 2400
        job.metadata.name == name
        job.metadata.namespace == 'foo'
        job.spec.backoffLimit == 1
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].resources.requests == [:]
        and:
        job.spec.template.spec.containers[0].volumeMounts.size() == 2
        and:
        job.spec.template.spec.nodeSelector == ['service':'wave-build']

        cleanup:
        ctx.close()
    }

    def 'should add node selector in build job'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.retry-attempts': 3
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'test-job'
        def containerImage = 'docker://test-image'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/xyz')
        def credsFile = workDir.resolve('config.json')
        def timeout = Duration.ofMinutes(10)
        def nodeSelector = [service: 'wave-build']

        when:
        def job = k8sService.buildJobSpec(name, containerImage, args, workDir, credsFile, timeout, nodeSelector)

        then:
        job.spec.activeDeadlineSeconds == 1200
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].env.find { it.name == 'BUILDKITD_FLAGS' }
        job.spec.template.spec.containers[0].command == ['buildctl-daemonless.sh']
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].securityContext.privileged == false
        job.spec.template.spec.containers[0].securityContext.appArmorProfile.type == 'Unconfined'
        and:
        job.spec.template.spec.nodeSelector == ['service':'wave-build']

        cleanup:
        ctx.close()
    }

    def 'should create build job spec with null node selector'() {
        given:
        def PROPS = [
                'wave.build.workspace': '/build/work',
                'wave.build.k8s.namespace': 'my-ns',
                'wave.build.k8s.configPath': '/home/kube.config',
                'wave.build.k8s.storage.claimName': 'build-claim',
                'wave.build.k8s.storage.mountPath': '/build',
                'wave.build.retry-attempts': 3
        ]
        and:
        def ctx = ApplicationContext.run(PROPS)
        def k8sService = ctx.getBean(K8sServiceImpl)
        def name = 'test-job'
        def containerImage = 'docker://test-image'
        def args = ['arg1', 'arg2']
        def workDir = Path.of('/build/work/xyz')
        def credsFile = workDir.resolve('config.json')
        def timeout = Duration.ofMinutes(10)

        when:
        def job = k8sService.buildJobSpec(name, containerImage, args, workDir, credsFile, timeout, null)

        then:
        job.spec.activeDeadlineSeconds == 1200
        job.spec.template.spec.containers[0].image == containerImage
        job.spec.template.spec.containers[0].env.find { it.name == 'BUILDKITD_FLAGS' }
        job.spec.template.spec.containers[0].command == ['buildctl-daemonless.sh']
        job.spec.template.spec.containers[0].args == args
        job.spec.template.spec.containers[0].securityContext.privileged == false
        job.spec.template.spec.containers[0].securityContext.appArmorProfile.type == 'Unconfined'
        and:
        job.spec.template.spec.nodeSelector == null

        cleanup:
        ctx.close()
    }

}
