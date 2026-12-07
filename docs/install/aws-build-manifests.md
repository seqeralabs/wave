---
title: Enable Wave builds with manifests
description: Enable on-demand builds, mirroring, and scanning on a Wave Lite deployment with Kubernetes manifests.
---

Extend a Wave Lite deployment that you installed with [manifests](kubernetes-lite.md) to run on-demand builds, freeze, mirroring, and scanning. If you installed Wave with the Helm chart, see [Enable Wave builds with the Helm chart](aws-build-helm.md) instead.

:::info[**Prerequisites**]

You need the following:

- The AWS infrastructure from [Enable Wave builds](aws-build.md): the ECR repositories, the S3 bucket, the IAM role bound to the `wave-sa` service account, and the EFS file system with its access point.
- A Wave Lite deployment running on an Amazon EKS cluster, installed with manifests.
- `kubectl`, authenticated against the cluster.

:::

:::tip
The Kubernetes manifests in this guide assemble into a single file. Save each YAML block into `wave-build.yaml` in the order shown, separated by `---`, then apply the file once at the end. The AWS CLI steps (ECR, S3, and the IAM role) run on their own and are not part of this file.
:::

## Create the build namespace

Build, scan, and mirror pods run in a dedicated namespace:

```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: "wave-build"
  labels:
    app: wave-app
```

## Configure EFS storage

Define the persistent volumes and claims for the EFS file system you created in [Create the EFS file system](aws-build.md#create-the-efs-file-system).

### Persistent volumes and claims

The Wave service pod and the build pods each mount the workspace, and they run in different namespaces. Because persistent volume claims are namespaced, the claim must exist in both `wave` and `wave-build`. A claim only in `wave` leaves every build, scan, and mirror pod stuck in `Pending`. Create one volume and one claim per namespace, all pointing at the same EFS file system:

```yaml
apiVersion: v1
kind: PersistentVolume
metadata:
  name: wave-build-pv
spec:
  capacity:
    storage: 500Gi
  volumeMode: Filesystem
  accessModes:
    - ReadWriteMany
  persistentVolumeReclaimPolicy: Retain
  storageClassName: ""
  claimRef:
    namespace: wave
    name: wave-build-pvc
  csi:
    driver: efs.csi.aws.com
    volumeHandle: "<efs-id>"
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  namespace: wave
  name: wave-build-pvc
  labels:
    app: wave-app
spec:
  accessModes:
    - ReadWriteMany
  resources:
    requests:
      storage: 500Gi
  storageClassName: ""
  volumeName: wave-build-pv
---
apiVersion: v1
kind: PersistentVolume
metadata:
  name: wave-build-pv-jobs
spec:
  capacity:
    storage: 500Gi
  volumeMode: Filesystem
  accessModes:
    - ReadWriteMany
  persistentVolumeReclaimPolicy: Retain
  storageClassName: ""
  claimRef:
    namespace: wave-build
    name: wave-build-pvc
  csi:
    driver: efs.csi.aws.com
    volumeHandle: "<efs-id>"
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  namespace: wave-build
  name: wave-build-pvc
  labels:
    app: wave-app
spec:
  accessModes:
    - ReadWriteMany
  resources:
    requests:
      storage: 500Gi
  storageClassName: ""
  volumeName: wave-build-pv-jobs
```

Configuration notes:

- Replace `<efs-id>` with your EFS file system ID in both volumes. Both claims keep the name `wave-build-pvc`, because `wave.build.k8s.storage.claim-name` is a single value used in both namespaces.
- Keep `storageClassName: ""` on both volumes and both claims. Each volume is bound to its claim by hand, so no storage class is needed, and a claim that omits the field is given the cluster's default class and then never binds to its volume.
- If you created an EFS access point, set `volumeHandle` to `<efs-id>::<access-point-id>` in both volumes, in the format of the EFS CSI driver.

## Create the build RBAC

The Wave build service creates and manages build pods. The following manifest creates two resources:

- `wave-build-sa`: the service account the build, scan, and mirror pods run as. The `wave.build.k8s.service-account` setting in [Enable build features](#enable-build-features) references it. It needs no Kubernetes API permissions of its own.
- A ClusterRole and binding that grant `wave-sa` (the Wave service, in the `wave` namespace) permission to create and monitor build jobs:

```yaml
apiVersion: v1
kind: ServiceAccount
metadata:
  name: wave-build-sa
  namespace: wave-build
---
apiVersion: rbac.authorization.k8s.io/v1
kind: ClusterRole
metadata:
  name: wave-role
rules:
  - apiGroups: [""]
    resources: [pods, pods/status, pods/log, pods/exec]
    verbs: [get, list, watch, create, delete]
  - apiGroups: ["batch"]
    resources: [jobs, jobs/status]
    verbs: [get, list, watch, create, delete]
  - apiGroups: [""]
    resources: [configmaps, secrets]
    verbs: [get, list]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: ClusterRoleBinding
metadata:
  name: wave-rolebind
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: ClusterRole
  name: wave-role
subjects:
  - kind: ServiceAccount
    name: wave-sa
    namespace: wave
```

:::note
The ClusterRole grants these permissions cluster-wide. For least privilege, replace it with a namespaced `Role` and `RoleBinding` in the `wave-build` namespace, because Wave only manages jobs there.
:::

## Enable build features

Update the `wave-cfg` ConfigMap from your Wave Lite install to enable build, mirror, and scan and to configure the build subsystem. Keep the existing database, Redis, and Platform settings. Set the build repositories to the ECR repositories you created and point the workspace at the EFS mount. Add a `wave.registries` entry for the ECR host so Wave can authenticate pushes to the build and cache repositories. Without this entry, builds fail with a `Missing credentials for container repository` error:

```yaml
kind: ConfigMap
apiVersion: v1
metadata:
  name: wave-cfg
  namespace: wave
  labels:
    app: wave-cfg
data:
  config.yml: |
    wave:
      build:
        enabled: true
        repo: "<aws-account-id>.dkr.ecr.<aws-region>.amazonaws.com/wave/build"
        cache: "<aws-account-id>.dkr.ecr.<aws-region>.amazonaws.com/wave/cache"
        workspace: "/efs/wave/build"
        k8s:
          namespace: "wave-build"
          service-account: "wave-build-sa"
          storage:
            claim-name: "wave-build-pvc"
            mount-path: "/efs/wave/build"
          node-selector:
            # Keys are container platforms. Values are 'label=value' applied to your build node groups.
            # 'noarch' is required: mirror and blob cache pods are architecture-independent and
            # get no node selector at all without it.
            'linux/amd64': 'service=wave-build'
            'linux/arm64': 'service=wave-build-arm64'
            'noarch': 'service=wave-build'
        logs:
          path: "s3://<s3-bucket>/wave/build-logs"
        locks:
          path: "s3://<s3-bucket>/wave/build-locks"
      # Optional features. They run on the build settings above, so keep build.enabled: true.
      mirror:
        enabled: true
      scan:
        enabled: true
        # Required whenever scan is enabled: Wave fails to start without it.
        reports:
          path: "s3://<s3-bucket>/wave/scan-reports"
      blobCache:
        enabled: false   # Needs S3 storage settings and, for a private bucket, a signing strategy. Caches nothing from registries that redirect blob downloads, such as ECR. See the Blob cache reference.
      # ECR registry credentials. Wave exchanges these for ECR auth tokens using
      # the AWS identity of the Wave pod. See "Grant Wave access to AWS APIs".
      registries:
        <aws-account-id>.dkr.ecr.<aws-region>.amazonaws.com:
          username: "<aws-access-key-id or iam-role-arn>"
          password: "<aws-secret-access-key or external-id>"
      # Database, Redis, and Platform settings (unchanged from the Wave Lite install).
      server:
        url: "https://wave.example.com"
      db:
        uri: "jdbc:postgresql://postgres.example.com:5432/wave"
        user: "wave_user"
        password: "<db-password>"
    redis:
      uri: "rediss://redis.example.com:6379"
    tower:
      endpoint:
        url: "https://platform.example.com/api"
    endpoints:
      health:
        enabled: true
        disk-space:
          enabled: false
        jdbc:
          enabled: false
```

Because Wave ships working defaults for the build tool images and the build timeout, the ConfigMap does not set them. To override one, or to tune the build subsystem further, see [Container build process](reference.md#container-build-process).

To build ARM (Graviton) images, route `linux/arm64` builds to an ARM node group with the `node-selector` shown earlier. For cache setup (ECR cache repository, S3 cache authentication), see [Configure Wave](configure-wave.md).

:::note
If your build nodes run Bottlerocket, BuildKit needs user namespaces enabled before any build succeeds. See [Builds fail on Bottlerocket nodes](../troubleshoot.md#builds-fail-on-bottlerocket-nodes).
:::

## Update the Wave deployment

Update your Wave Lite deployment to use the Wave service account, mount the EFS workspace, and run with the build Micronaut environments. The image pull still uses the `seqera-reg-creds` secret created during the Wave Lite install. Replace `<tag>` with the Wave version to deploy, for example `v1.40.2`. The image has no `latest` tag, so you must specify a version. See [Wave releases](https://github.com/seqeralabs/wave/releases) for available versions. Only the `v*` tags apply to the Wave image; `cli-v*` tags are Wave CLI releases.

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: wave
  namespace: wave
  labels:
    app: wave-app
spec:
  replicas: 1
  selector:
    matchLabels:
      app: wave-app
  template:
    metadata:
      labels:
        app: wave-app
    spec:
      serviceAccountName: wave-sa
      imagePullSecrets:
        - name: seqera-reg-creds
      containers:
        - image: cr.seqera.io/enterprise/wave/server:<tag>   # Replace <tag> with a Wave version.
          name: wave-app
          ports:
            - containerPort: 9090
              name: http
          env:
            - name: MICRONAUT_ENVIRONMENTS
              # lite is dropped from the Lite set; k8s enables the in-cluster build client.
              value: "postgres,redis,k8s,rate-limit"
            # IRSA and EKS Pod Identity set AWS_REGION in the pod. With an EC2 instance
            # profile, set it to the region of the S3 bucket, otherwise Wave uses eu-west-1.
            # - name: AWS_REGION
            #   value: "<aws-region>"
            # The image defaults to an 850 MB heap regardless of the container limit.
            # Setting this variable replaces the whole default option set, so keep the
            # flags below alongside your own.
            - name: WAVE_JVM_OPTS
              value: >-
                -XX:+UseG1GC
                -Xms1g
                -Xmx3g
                -XX:MaxDirectMemorySize=100m
                -Dio.netty.maxDirectMemory=0
                -Dio.netty.allocator.type=pooled
          resources:
            requests:
              memory: "4Gi"
              cpu: "1000m"
            limits:
              memory: "4Gi"
              cpu: "2000m"
          workingDir: "/work"
          volumeMounts:
            - name: wave-cfg
              mountPath: /work/config.yml
              subPath: "config.yml"
            - name: build-storage
              mountPath: /efs/wave/build
          readinessProbe:
            httpGet:
              path: /health
              port: 9090
            initialDelaySeconds: 30
            timeoutSeconds: 10
          livenessProbe:
            httpGet:
              path: /health
              port: 9090
            initialDelaySeconds: 60
            timeoutSeconds: 10
      volumes:
        - name: wave-cfg
          configMap:
            name: wave-cfg
        - name: build-storage
          persistentVolumeClaim:
            claimName: wave-build-pvc
      restartPolicy: Always
```

Apply the assembled manifest and confirm the build subsystem starts:

```bash
kubectl apply -f wave-build.yaml
kubectl logs -f deployment/wave -n wave | grep -i build
```

## Verify your installation

Run the build, mirror, and scan functional checks in [Verify your installation](post-install.md), then continue to the [production checklist](configure-wave.md#production-checklist) to prepare the deployment for production.
