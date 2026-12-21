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

import java.nio.file.Path
import java.time.Duration
import java.util.regex.Pattern
import javax.annotation.PostConstruct

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.kubernetes.client.custom.Quantity
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.models.V1ContainerBuilder
import io.kubernetes.client.openapi.models.V1EmptyDirVolumeSourceBuilder
import io.kubernetes.client.openapi.models.V1EnvVar
import io.kubernetes.client.openapi.models.V1HostPathVolumeSource
import io.kubernetes.client.openapi.models.V1Job
import io.kubernetes.client.openapi.models.V1JobBuilder
import io.kubernetes.client.openapi.models.V1JobCondition
import io.kubernetes.client.openapi.models.V1JobStatus
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaimVolumeSource
import io.kubernetes.client.openapi.models.V1Pod
import io.kubernetes.client.openapi.models.V1PodBuilder
import io.kubernetes.client.openapi.models.V1PodDNSConfig
import io.kubernetes.client.openapi.models.V1PodDNSConfigBuilder
import io.kubernetes.client.openapi.models.V1PodFailurePolicy
import io.kubernetes.client.openapi.models.V1PodFailurePolicyOnExitCodesRequirement
import io.kubernetes.client.openapi.models.V1PodFailurePolicyOnPodConditionsPattern
import io.kubernetes.client.openapi.models.V1PodFailurePolicyRule
import io.kubernetes.client.openapi.models.V1ResourceRequirements
import io.kubernetes.client.openapi.models.V1Volume
import io.kubernetes.client.openapi.models.V1VolumeBuilder
import io.kubernetes.client.openapi.models.V1VolumeMount
import io.kubernetes.client.openapi.models.V1VolumeMountBuilder
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.core.annotation.Nullable
import io.seqera.util.trace.TraceElapsedTime
import io.seqera.wave.configuration.BlobCacheConfig
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.configuration.MirrorConfig
import io.seqera.wave.configuration.SociConfig
import io.seqera.wave.service.soci.strategy.SociIndexStrategy
import io.seqera.wave.configuration.ScanConfig
import io.seqera.wave.service.scan.Trivy
import jakarta.inject.Inject
import jakarta.inject.Singleton

import static io.seqera.wave.service.builder.BuildStrategy.BUILDKIT_ENTRYPOINT
import static io.seqera.wave.util.K8sHelper.validateNodeSelectorPlatforms
/**
 * implements the support for Kubernetes cluster
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@Singleton
@Requires(property = 'wave.build.k8s')
@CompileStatic
class K8sServiceImpl implements K8sService {

    @Value('${wave.build.k8s.dns.servers}')
    @Nullable
    private List<String> dnsServers

    @Value('${wave.build.k8s.dns.policy}')
    @Nullable
    private String dnsPolicy

    @Value('${wave.build.k8s.namespace}')
    private String namespace

    @Value('${wave.build.k8s.debug:false}')
    private boolean debug

    @Value('${wave.build.k8s.storage.claim-name}')
    @Nullable
    private String storageClaimName

    @Value('${wave.build.k8s.storage.mount-path}')
    @Nullable
    private String storageMountPath

    @Property(name='wave.build.k8s.labels')
    @Nullable
    private Map<String, String> labels

    @Property(name='wave.build.k8s.node-selector')
    @Nullable
    private Map<String, String> nodeSelectorMap

    @Value('${wave.build.k8s.service-account}')
    @Nullable
    private String serviceAccount

    @Value('${wave.build.k8s.resources.requests.cpu}')
    @Nullable
    private String requestsCpu

    @Value('${wave.build.k8s.resources.requests.memory}')
    @Nullable
    private String requestsMemory

    @Value('${wave.build.k8s.resources.limits.cpu}')
    @Nullable
    private String limitsCpu

    @Value('${wave.build.k8s.resources.limits.memory}')
    @Nullable
    private String limitsMemory

    @Inject
    private K8sClient k8sClient

    @Inject
    private BuildConfig buildConfig

    // check this link to know more about these options https://github.com/moby/buildkit/tree/master/examples/kubernetes#kubernetes-manifests-for-buildkit
    private final static Map<String,String> BUILDKIT_FLAGS = ['BUILDKITD_FLAGS': '--oci-worker-no-process-sandbox']


    /**
     * Validate config setting
     */
    @PostConstruct
    private void init() {
        log.info "K8s build config: namespace=$namespace; service-account=$serviceAccount; node-selector=$nodeSelectorMap; cpus=$requestsCpu; memory=$requestsMemory; buildWorkspace=$buildConfig.buildWorkspace; storageClaimName=$storageClaimName; storageMountPath=$storageMountPath; "
        if( storageClaimName && !storageMountPath )
            throw new IllegalArgumentException("Missing 'wave.build.k8s.storage.mountPath' configuration attribute")
        if( storageMountPath ) {
            if( !buildConfig.buildWorkspace )
                throw new IllegalArgumentException("Missing 'wave.build.workspace' configuration attribute")
            if( !Path.of(buildConfig.buildWorkspace).startsWith(storageMountPath) )
                throw new IllegalArgumentException("Build workspace should be a sub-directory of 'wave.build.k8s.storage.mountPath' - offending value: '$buildConfig.buildWorkspace' - expected value: '$storageMountPath'")
        }
        // validate node selectors
        validateNodeSelectorPlatforms(nodeSelectorMap)
    }

    /**
     * Get a Job status
     *
     * @param name The job name
     * @return  An instance of {@link JobStatus}
     */
    @Override
    @TraceElapsedTime(thresholdMillis = '${wave.trace.k8s.threshold:200}')
    JobStatus getJobStatus(String name) {
        final job = k8sClient
                .batchV1Api()
                .readNamespacedJob(name, namespace)
                .execute()
        if( !job ) {
            log.warn "K8s job=$name - unknown"
            return null
        }

        final result = jobStatus0(job.status, job.spec?.backoffLimit)
        log.trace "K8s job=$name - result=$result; backoff-limit=${job.spec?.backoffLimit}; status=${job.status}"
        return result
    }

    private JobStatus jobStatus0(V1JobStatus status, Integer backoffLimit) {
        if( status.succeeded )
            return JobStatus.Succeeded
        if( status.active )
            return JobStatus.Pending
        if( status.failed ) {
            if( status.completionTime!=null )
                return JobStatus.Failed
            if( backoffLimit!=null && status.failed > backoffLimit )
                return JobStatus.Failed
            if( status.conditions?.any( c-> isPodFailCondition(c)) )
                return JobStatus.Failed
        }
        return JobStatus.Pending
    }

    /**
     * Determines if the job has failed due the rules defined by {@link #failurePolicy()}
     *
     * @param condition The job condition to be evaluated
     * @return {@code true} if the job condition identifies a failure, {@code false otherwise}
     */
    static final private Pattern FAIL_MESSAGE = ~/Container .+ failed .+ matching FailJob rule at index 2/

    static protected boolean isPodFailCondition(V1JobCondition condition) {
        return condition.reason=='PodFailurePolicy'
                && condition.message
                && FAIL_MESSAGE.matcher(condition.message).matches()
    }

    /**
     * Get pod description
     *
     * @param name The pod name
     * @return An instance of {@link V1Pod} representing the job description
     */
    @Override
    V1Pod getPod(String name) {
        return k8sClient
                .coreV1Api()
                .readNamespacedPod(name, namespace)
                .execute()
    }

    /**
     * Create a volume mount for the build storage.
     *
     * @param workDir The path representing a container build context
     * @param storageMountPath
     * @return A {@link V1VolumeMount} representing the mount path for the build config
     */
    protected V1VolumeMount mountBuildStorage(Path workDir, String storageMountPath, boolean readOnly) {
        assert workDir, "K8s mount build storage is mandatory"

        final vol = new V1VolumeMount()
                .name('build-data')
                .mountPath(workDir.toString())
                .readOnly(readOnly)

        if( storageMountPath ) {
            // check sub-path
            final rel = Path.of(storageMountPath).relativize(workDir).toString()
            if (rel)
                vol.subPath(rel)
        }
        return vol
    }

    /**
     * Defines the volume for the container building shared context
     *
     * @param workDir The path where the container image build context is located
     * @param claimName The claim name of the corresponding storage
     * @return An instance of {@link V1Volume} representing the build storage volume
     */
    protected V1Volume volumeBuildStorage(String mountPath, @Nullable String claimName) {
        final vol= new V1Volume()
                .name('build-data')
        if( claimName ) {
            vol.persistentVolumeClaim( new V1PersistentVolumeClaimVolumeSource().claimName(claimName) )
        }
        else {
            vol.hostPath( new V1HostPathVolumeSource().path(mountPath) )
        }

        return vol
    }

    /**
     * Defines the volume mount for the  docker config
     *
     * @return A {@link V1VolumeMount} representing the docker config
     */
    protected V1VolumeMount mountHostPath(Path filePath, String storageMountPath, String mountPath) {
        final rel = Path.of(storageMountPath).relativize(filePath).toString()
        if( !rel ) throw new IllegalStateException("Mount relative path cannot be empty")
        return new V1VolumeMount()
                .name('build-data')
                .mountPath(mountPath)
                .subPath(rel)
                .readOnly(true)
    }

    protected V1VolumeMount mountScanCacheDir(Path scanCacheDir, String storageMountPath) {
        final rel = Path.of(storageMountPath).relativize(scanCacheDir).toString()
        if( !rel || rel.startsWith('../') )
            throw new IllegalArgumentException("Container scan cacheDirectory '$scanCacheDir' must be a sub-directory of storage path '$storageMountPath'")
        return new V1VolumeMount()
                .name('build-data')
                .mountPath( Trivy.CACHE_MOUNT_PATH )
                .subPath(rel)
    }

    @Deprecated
    V1Pod buildSpec(String name, String containerImage, List<String> args, Path workDir, Path credsFile, Duration timeout, Map<String,String> nodeSelector) {

        // dirty dependency to avoid introducing another parameter
        final singularity = containerImage.contains('singularity')

        // required volumes
        final mounts = new ArrayList<V1VolumeMount>(5)
        mounts.add(mountBuildStorage(workDir, storageMountPath, true))

        final volumes = new ArrayList<V1Volume>(5)
        volumes.add(volumeBuildStorage(storageMountPath, storageClaimName))

        if( credsFile ){
            if( !singularity ) {
                mounts.add(0, mountHostPath(credsFile, storageMountPath, '/home/user/.docker/config.json'))
            }
            else {
                final remoteFile = credsFile.resolveSibling('singularity-remote.yaml')
                mounts.add(0, mountHostPath(credsFile, storageMountPath, '/root/.singularity/docker-config.json'))
                mounts.add(1, mountHostPath(remoteFile, storageMountPath, '/root/.singularity/remote.yaml'))
            }
        }

        V1PodBuilder builder = new V1PodBuilder()

        //metadata section
        builder.withNewMetadata()
                .withNamespace(namespace)
                .withName(name)
                .addToLabels(labels)
                .endMetadata()

        //spec section
        def spec = builder
                .withNewSpec()
                .withNodeSelector(nodeSelector)
                .withServiceAccount(serviceAccount)
                .withActiveDeadlineSeconds( timeout.toSeconds() )
                .withRestartPolicy("Never")
                .addAllToVolumes(volumes)

        final requests = new V1ResourceRequirements()
        if( requestsCpu )
            requests.putRequestsItem('cpu', new Quantity(requestsCpu))
        if( requestsMemory )
            requests.putRequestsItem('memory', new Quantity(requestsMemory))

        // container section
        final container = new V1ContainerBuilder()
                .withName(name)
                .withImage(containerImage)
                .withVolumeMounts(mounts)
                .withResources(requests)

        if( singularity ) {
            container
            // use 'command' to override the entrypoint of the container
                    .withCommand(args)
                    .withNewSecurityContext().withPrivileged(true).endSecurityContext()
        } else {
            container
                    //required by buildkit rootless container
                    .withEnv(toEnvList(BUILDKIT_FLAGS))
                    // buildCommand is to set entrypoint for buildkit
                    .withCommand(BUILDKIT_ENTRYPOINT)
                    .withArgs(args)
                    .withNewSecurityContext()
                        .withPrivileged(false)
                        .withNewAppArmorProfile()
                            .withType("Unconfined")
                        .endAppArmorProfile()
                    .endSecurityContext()
        }

        // spec section
        spec.withContainers(container.build()).endSpec()

        builder.build()
    }

    /**
     * Fetch the logs of a pod.
     *
     * NOTE: this method assume the pod runs exactly *one* container.
     *
     * @param name The {@link V1Pod} object representing the pod from where retrieve the logs
     * @return The logs as a string or when logs are not available or cannot be accessed
     */
    @Override
    @TraceElapsedTime(thresholdMillis = '${wave.trace.k8s.threshold:200}')
    String logsPod(V1Pod pod) {
        try {
            final logs = k8sClient.podLogs()
            logs.streamNamespacedPodLog(namespace, pod.metadata.name, pod.spec.containers.first().name).getText()
        }
        catch (Exception e) {
            log.error "Unable to fetch logs for pod: ${pod.metadata.name} - cause: ${e.message}"
            return null
        }
    }

    /**
     * Delete a pod
     *
     * @param name The name of the pod to be deleted
     */
    @Override
    void deletePod(String name) {
        k8sClient
                .coreV1Api()
                .deleteNamespacedPod(name, namespace)
                .execute()
    }

    /**
     * Create a K8s Job, adopting the existing one when it was already created by a previous
     * launch attempt. Job queues are at-least-once: a launch can be redelivered after the Job
     * was created but before the queue entry was acknowledged, and the deterministic Job name
     * makes the second creation fail with a 409 conflict.
     *
     * @param name The deterministic name of the job
     * @param spec The Job specification to submit
     * @return The submitted job or the already existing one
     */
    protected V1Job createJob(String name, V1Job spec) {
        final api = k8sClient.batchV1Api()
        try {
            return api
                    .createNamespacedJob(namespace, spec)
                    .execute()
        }
        catch (ApiException e) {
            if( e.code != 409 )
                throw e
            log.warn "K8s job=$name already exists - adopting the running job"
            return api
                    .readNamespacedJob(name, namespace)
                    .execute()
        }
    }

    /**
     * Create a Job for blob transfer
     *
     * @param name
     *      The name of job and container
     * @param containerImage
     *      The container image to be used
     * @param args
     *      The transfer command to be performed
     * @param blobConfig
     *      The config to be used for transfer
     * @return
     *      The {@link V1Job} description the submitted job
     */
    @Override
    V1Job launchTransferJob(String name, String containerImage, List<String> args, BlobCacheConfig blobConfig, Map<String,String> nodeSelector) {
        final spec = createTransferJobSpec(name, containerImage, args, blobConfig, nodeSelector)

        return createJob(name, spec)
    }

    protected V1PodDNSConfig dnsConfig() {
        return dnsServers
                ? new V1PodDNSConfigBuilder().withNameservers(dnsServers).build()
                : null
    }

    V1Job createTransferJobSpec(String name, String containerImage, List<String> args, BlobCacheConfig blobConfig, Map<String,String> nodeSelector) {

        V1JobBuilder builder = new V1JobBuilder()

        //metadata section
        builder.withNewMetadata()
                .withNamespace(namespace)
                .withName(name)
                .withLabels(labels)
                .endMetadata()

        final requests = new V1ResourceRequirements()
        if( blobConfig.requestsCpu )
            requests.putRequestsItem('cpu', new Quantity(blobConfig.requestsCpu))
        if( blobConfig.requestsMemory )
            requests.putRequestsItem('memory', new Quantity(blobConfig.requestsMemory))
        if( blobConfig.limitsCpu )
            requests.putLimitsItem('cpu', new Quantity(blobConfig.limitsCpu))
        if( blobConfig.limitsMemory )
            requests.putLimitsItem('memory', new Quantity(blobConfig.limitsMemory))

        //spec section
        def spec = builder.withNewSpec()
                .withBackoffLimit(blobConfig.retryAttempts)
                // the job clock also covers time spent pending, and twice the timeout keeps it below JobManager's 2.10 watchdog
                .withActiveDeadlineSeconds( blobConfig.transferTimeout.multipliedBy(2).toSeconds() )
                .withNewTemplate()
                    .editOrNewSpec()
                    .withServiceAccount(serviceAccount)
                    .withRestartPolicy("Never")
                    .withDnsConfig(dnsConfig())
                    .withDnsPolicy(dnsPolicy)
                    .withNodeSelector(nodeSelector)
        //container section
                    .addNewContainer()
                        .withName(name)
                        .withImage(containerImage)
                        .withArgs(args)
                        .withResources(requests)
                        .withEnv(toEnvList(blobConfig.getEnvironment()))
                    .endContainer()
                .endSpec()
                .endTemplate()
                .endSpec()

        return spec.build()
    }

    /**
     * Create a container for container image building via buildkit
     *
     * @param name
     *      The name of pod
     * @param containerImage
     *      The container image to be used
     * @param args
     *      The build command to be performed
     * @param workDir
     *      The build context directory
     * @param creds
     *      The target container repository credentials
     * @return
     *      The {@link V1Pod} description the submitted pod
     */
    @Override
    @TraceElapsedTime(thresholdMillis = '${wave.trace.k8s.threshold:200}')
    V1Job launchBuildJob(String name, String containerImage, List<String> args, Path workDir, Path creds, Duration timeout, Map<String,String> nodeSelector) {
        final spec = buildJobSpec(name, containerImage, args, workDir, creds, timeout, nodeSelector)
        return createJob(name, spec)
    }

    V1Job buildJobSpec(String name, String containerImage, List<String> args, Path workDir, Path credsFile, Duration timeout, Map<String,String> nodeSelector) {

        // dirty dependency to avoid introducing another parameter
        final singularity = containerImage.contains('singularity')

        // required volumes
        final mounts = new ArrayList<V1VolumeMount>(5)
        mounts.add(mountBuildStorage(workDir, storageMountPath, true))

        final initMounts = new ArrayList<V1VolumeMount>(5)

        final volumes = new ArrayList<V1Volume>(5)
        volumes.add(volumeBuildStorage(storageMountPath, storageClaimName))

        if( credsFile ){
            if( !singularity ) {
                mounts.add(0, mountHostPath(credsFile, storageMountPath, '/home/user/.docker/config.json'))
            }
            else {
                //emptydir volume for singularity
                volumes.add(new V1VolumeBuilder()
                        .withName("singularity")
                        .withEmptyDir(new V1EmptyDirVolumeSourceBuilder().build())
                        .build())
                def singularityMount = new V1VolumeMountBuilder()
                        .withName("singularity")
                        .withMountPath("/singularity")
                        .build()
                final remoteFile = credsFile.resolveSibling('singularity-remote.yaml')
                mounts.add(0, singularityMount)

                initMounts.addAll(
                        singularityMount,
                        mountHostPath(credsFile, storageMountPath, '/tmp/singularity/docker-config.json'),
                        mountHostPath(remoteFile, storageMountPath, '/tmp/singularity/remote.yaml'))
            }
        }

        V1JobBuilder builder = new V1JobBuilder()

        //metadata section
        builder.withNewMetadata()
                .withNamespace(namespace)
                .withName(name)
                .addToLabels(labels)
                .endMetadata()

        //spec section
        final spec = builder
                .withNewSpec()
                .withBackoffLimit(buildConfig.retryAttempts)
                // unlike the pod-level deadline, this one also counts pending time and retries after node disruptions;
                // keep it below JobManager's 2.10 watchdog so k8s stops the job before Wave stops watching it
                .withActiveDeadlineSeconds( timeout.multipliedBy(2).toSeconds() )
                .withPodFailurePolicy(failurePolicy())
                .withNewTemplate()
                .withNewMetadata()
                .endMetadata()
                .editOrNewSpec()
                .withDnsConfig(dnsConfig())
                .withDnsPolicy(dnsPolicy)
                .withNodeSelector(nodeSelector)
                .withServiceAccount(serviceAccount)
                .withActiveDeadlineSeconds( timeout.toSeconds() )
                .withRestartPolicy("Never")
                .addAllToVolumes(volumes)

        final requests = new V1ResourceRequirements()
        if( requestsCpu )
            requests.putRequestsItem('cpu', new Quantity(requestsCpu))
        if( requestsMemory )
            requests.putRequestsItem('memory', new Quantity(requestsMemory))

        if( limitsCpu )
            requests.putLimitsItem('cpu', new Quantity(limitsCpu))
        if( limitsMemory )
            requests.putLimitsItem('memory', new Quantity(limitsMemory))

        // container section
        final container = new V1ContainerBuilder()
                .withName(name)
                .withImage(containerImage)
                .withVolumeMounts(mounts)
                .withResources(requests)
                .withWorkingDir('/tmp')

        if( singularity ) {
            container
            // use 'command' to override the entrypoint of the container
                    .withCommand(args)
                    .withNewSecurityContext().withPrivileged(false).endSecurityContext()
            if( credsFile) {
                // init container to copy change owner of docker config and remote.yaml
                spec.withInitContainers(new V1ContainerBuilder()
                        .withName("permissions-fix")
                        .withImage(buildConfig.singularityImageInit)
                        .withCommand("sh", "-c", "cp -r /tmp/singularity/* /singularity && chown -R 1000:1000 /singularity")
                        .withVolumeMounts(initMounts)
                        .build()
                )
            }
        } else {
            container
            //required by buildkit rootless container
                    .withEnv(toEnvList(BUILDKIT_FLAGS))
            // buildCommand is to set entrypoint for buildkit
                    .withCommand(BUILDKIT_ENTRYPOINT)
                    .withArgs(args)
                    .withNewSecurityContext()
                        .withPrivileged(false)
                        .withNewAppArmorProfile()
                            .withType("Unconfined")
                        .endAppArmorProfile()
                    .endSecurityContext()
        }

        // spec section
        spec.withContainers(container.build()).endSpec().endTemplate().endSpec()

        return builder.build()
    }

    @Override
    V1Job launchScanJob(String name, String containerImage, List<String> args, Path workDir, Path creds, ScanConfig scanConfig, Map<String,String> nodeSelector) {
        final spec = scanJobSpec(name, containerImage, args, workDir, creds, scanConfig, nodeSelector)
        return createJob(name, spec)
    }

    V1Job scanJobSpec(String name, String containerImage, List<String> args, Path workDir, Path credsFile, ScanConfig scanConfig, Map<String,String> nodeSelector) {

        final mounts = new ArrayList<V1VolumeMount>(5)
        mounts.add(mountBuildStorage(workDir, storageMountPath, false))
        mounts.add(mountScanCacheDir(scanConfig.cacheDirectory, storageMountPath))

        final volumes = new ArrayList<V1Volume>(5)
        volumes.add(volumeBuildStorage(storageMountPath, storageClaimName))

        if( credsFile ){
            mounts.add(0, mountHostPath(credsFile, storageMountPath, Trivy.CONFIG_MOUNT_PATH))
        }

        V1JobBuilder builder = new V1JobBuilder()

        //metadata section
        builder.withNewMetadata()
                .withNamespace(namespace)
                .withName(name)
                .addToLabels(labels)
                .endMetadata()

        //spec section
        def spec = builder
                .withNewSpec()
                .withBackoffLimit(buildConfig.retryAttempts)
                // the job clock also covers pending time and the retries the failure policy ignores, and twice the
                // timeout keeps it below JobManager's 2.10 watchdog
                .withActiveDeadlineSeconds( scanConfig.timeout.multipliedBy(2).toSeconds() )
                .withPodFailurePolicy(failurePolicy())
                .withNewTemplate()
                .editOrNewSpec()
                .withServiceAccount(serviceAccount)
                .withRestartPolicy("Never")
                .addAllToVolumes(volumes)
                .withDnsConfig(dnsConfig())
                .withDnsPolicy(dnsPolicy)
                .withNodeSelector(nodeSelector)

        final requests = new V1ResourceRequirements()
        if( scanConfig.requestsCpu )
            requests.putRequestsItem('cpu', new Quantity(scanConfig.requestsCpu))
        if( scanConfig.requestsMemory )
            requests.putRequestsItem('memory', new Quantity(scanConfig.requestsMemory))
        if( scanConfig.limitsCpu )
            requests.putLimitsItem('cpu', new Quantity(scanConfig.limitsCpu))
        if( scanConfig.limitsMemory )
            requests.putLimitsItem('memory', new Quantity(scanConfig.limitsMemory))

        // container section
        final container = new V1ContainerBuilder()
                .withName(name)
                .withImage(containerImage)
                .withArgs(args)
                .withVolumeMounts(mounts)
                .withResources(requests)

        final env = scanConfig.environmentAsTuples
        for( Tuple2 entry : env ) {
            final String k = entry.v1
            final String v = entry.v2
            container.addToEnv(new V1EnvVar().name(k).value(v))
        }

        // spec section
        spec.withContainers(container.build()).endSpec().endTemplate().endSpec()

        return builder.build()
    }

    @Override
    V1Job launchMirrorJob(String name, String containerImage, List<String> args, Path workDir, Path creds, MirrorConfig config, Map<String,String> nodeSelector) {
        final spec = mirrorJobSpec(name, containerImage, args, workDir, creds, config, nodeSelector)
        return createJob(name, spec)
    }

    V1Job mirrorJobSpec(String name, String containerImage, List<String> args, Path workDir, Path credsFile, MirrorConfig config, Map<String,String> nodeSelector) {
        final resources = resources(config.requestsCpu, config.requestsMemory, config.limitsCpu, config.limitsMemory)
        final env = new V1EnvVar().name("REGISTRY_AUTH_FILE").value("/tmp/config.json")
        return toolJobSpec(name, containerImage, args, workDir, credsFile, '/tmp/config.json', resources, env, config.maxDuration, nodeSelector)
    }

    @Override
    V1Job launchSociIndexJob(String name, String containerImage, List<String> args, Path workDir, Path creds, SociConfig config, Map<String,String> nodeSelector) {
        final spec = sociIndexJobSpec(name, containerImage, args, workDir, creds, config, nodeSelector)
        return createJob(name, spec)
    }

    V1Job sociIndexJobSpec(String name, String containerImage, List<String> args, Path workDir, Path credsFile, SociConfig config, Map<String,String> nodeSelector) {
        final resources = resources(config.requestsCpu, config.requestsMemory, config.limitsCpu, config.limitsMemory)
        final env = new V1EnvVar().name("DOCKER_CONFIG").value(SociIndexStrategy.DOCKER_CONFIG_DIR)
        return toolJobSpec(name, containerImage, args, workDir, credsFile, "${SociIndexStrategy.DOCKER_CONFIG_DIR}/config.json", resources, env, config.jobTimeout, nodeSelector)
    }

    protected static V1ResourceRequirements resources(String requestsCpu, String requestsMemory, String limitsCpu, String limitsMemory) {
        final requests = new V1ResourceRequirements()
        if( requestsCpu )
            requests.putRequestsItem('cpu', new Quantity(requestsCpu))
        if( requestsMemory )
            requests.putRequestsItem('memory', new Quantity(requestsMemory))
        if( limitsCpu )
            requests.putLimitsItem('cpu', new Quantity(limitsCpu))
        if( limitsMemory )
            requests.putLimitsItem('memory', new Quantity(limitsMemory))
        return requests
    }

    /**
     * Spec of a job running a registry tool (skopeo, soci-indexer) with the docker auth file mounted at {@code credsPath}
     */
    protected V1Job toolJobSpec(String name, String containerImage, List<String> args, Path workDir, Path credsFile, String credsPath, V1ResourceRequirements requests, V1EnvVar env, Duration timeout, Map<String,String> nodeSelector) {

        // required volumes
        final mounts = new ArrayList<V1VolumeMount>(5)
        mounts.add(mountBuildStorage(workDir, storageMountPath, true))

        final volumes = new ArrayList<V1Volume>(5)
        volumes.add(volumeBuildStorage(storageMountPath, storageClaimName))

        if( credsFile ){
            mounts.add(0, mountHostPath(credsFile, storageMountPath, credsPath))
        }

        V1JobBuilder builder = new V1JobBuilder()

        //metadata section
        builder.withNewMetadata()
                .withNamespace(namespace)
                .withName(name)
                .addToLabels(labels)
                .endMetadata()

        //spec section
        def spec = builder
                .withNewSpec()
                .withBackoffLimit(buildConfig.retryAttempts)
                // the job clock also covers pending time and the retries the failure policy ignores, and twice the
                // timeout keeps it below JobManager's 2.10 watchdog
                .withActiveDeadlineSeconds( timeout.multipliedBy(2).toSeconds() )
                .withPodFailurePolicy(failurePolicy())
                .withNewTemplate()
                .editOrNewSpec()
                .withServiceAccount(serviceAccount)
                .withRestartPolicy("Never")
                .addAllToVolumes(volumes)
                .withDnsConfig(dnsConfig())
                .withDnsPolicy(dnsPolicy)
                .withNodeSelector(nodeSelector)

        // container section
        final container = new V1ContainerBuilder()
                .withName(name)
                .withImage(containerImage)
                .withArgs(args)
                .withVolumeMounts(mounts)
                .withResources(requests)
                .withEnv(env)

        // spec section
        spec.withContainers(container.build()).endSpec().endTemplate().endSpec()

        return builder.build()
    }

    protected List<V1EnvVar> toEnvList(Map<String,String> env) {
        final result = new ArrayList<V1EnvVar>(env.size())
        for( Map.Entry<String,String> it : env )
            result.add( new V1EnvVar().name(it.key).value(it.value) )
        return result
    }

    /**
     * Delete a job
     *
     * @param name, name of the job to be deleted
     */
    @Override
    void deleteJob(String name) {
        k8sClient
                .batchV1Api()
                .deleteNamespacedJob(name, namespace)
                .propagationPolicy("Foreground")
                .execute()
    }

    @Override
    @TraceElapsedTime(thresholdMillis = '${wave.trace.k8s.threshold:200}')
    V1Pod getLatestPodForJob(String jobName) {
        // list all pods for the given job
        final allPods = k8sClient
                .coreV1Api()
                .listNamespacedPod(namespace)
                .labelSelector("job-name=${jobName}")
                .execute()

        if( !allPods || !allPods.items )
            return null

        // Find the latest created pod among the pods associated with the job
        def latest = allPods.items.get(0)
        for (def pod : allPods.items) {
            if (pod.metadata?.creationTimestamp?.isAfter(latest.metadata.creationTimestamp)) {
                latest = pod
            }
        }
        return latest
    }

    protected V1PodFailurePolicy failurePolicy() {
        // retry policy
        // read more here
        // https://kubernetes.io/blog/2024/08/19/kubernetes-1-31-pod-failure-policy-for-jobs-goes-ga/
        //
        return new V1PodFailurePolicy()
                // not count the failure towards the backoffLimit
                // for pod failure due to "DisruptionTarget" reason
                // this cause the pod to be retried. NOTE this requires "backoffLimit" > 0
                .addRulesItem(new V1PodFailurePolicyRule()
                        .action("Ignore")
                        .addOnPodConditionsItem( new V1PodFailurePolicyOnPodConditionsPattern()
                                .type("DisruptionTarget")) )
                // fail to job for any configuration issue
                .addRulesItem(new V1PodFailurePolicyRule()
                        .action("FailJob")
                        .addOnPodConditionsItem( new V1PodFailurePolicyOnPodConditionsPattern()
                                .type("ConfigIssue")) )
                // fail the job for any non-zero exit status
                .addRulesItem(new V1PodFailurePolicyRule()
                        .action("FailJob")
                        .onExitCodes(new V1PodFailurePolicyOnExitCodesRequirement()
                                .operator("NotIn").values([0]) ))
    }

}
