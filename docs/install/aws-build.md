---
title: Enable Wave builds
description: Add on-demand container builds, mirroring, and scanning to a Wave Lite deployment on Amazon EKS.
---

The full Wave configuration is a Wave Lite deployment on Amazon EKS with on-demand builds, freeze, mirroring, and security scanning enabled. Provision the AWS build infrastructure those features need, then turn them on by extending your existing Wave Lite deployment.

Mirroring and scanning run as Kubernetes jobs that use the build settings, and freeze is a build, so they all require `build.enabled: true`. With `build.enabled: false`, Wave fails to start while the `wave.build.k8s` settings from this page are present.

:::info[**Prerequisites**]

You need the following:

- A Wave Lite deployment running on an Amazon EKS cluster (see [Install Wave Lite on Kubernetes](kubernetes-lite.md)).
- Permission to create EFS, ECR, S3, IAM, and node-group resources in the cluster's AWS account.
- The AWS CLI and `kubectl`, authenticated against the account.

:::

:::tip
The Kubernetes manifests in this guide assemble into a single file. Save each YAML block into `wave-build.yaml` in the order shown, separated by `---`, then apply the file once at the end. The AWS CLI steps (ECR, S3, and the IAM role) run on their own and are not part of this file.
:::

## Infrastructure requirements

Builds run as Kubernetes jobs on EKS and need infrastructure beyond the base Wave Lite deployment.

In addition to the EKS cluster, managed database, and Redis that your Wave Lite deployment already uses, you need:

| Component | Purpose |
| --- | --- |
| Amazon Elastic File System (EFS) and its CSI driver | ReadWriteMany build workspace shared across build pods. |
| Amazon Elastic Container Registry (ECR) repositories | One for built images, one for the BuildKit layer cache. Create them in an AWS account and region that hold no other images: see [Use dedicated build registries](configure-wave.md#use-dedicated-build-registries). |
| Amazon S3 bucket | Build logs, build lock files, and scan reports. |
| IAM role for the Wave service, bound with EKS Pod Identity or IAM Roles for Service Accounts (IRSA) | The AWS identity for the Wave service, used for S3 access and STS role assumption from the cluster. |
| Dedicated build node group | Isolates build workloads. Label its nodes `service=wave-build` (and `service=wave-build-arm64` for ARM) to match the node selector. |

## Set the shell variables

The AWS CLI commands in this guide use the following variables. Set them for your environment before you run anything else:

```bash
export AWS_REGION=us-east-1
export AWS_ACCOUNT=<aws-account-id>
export AWS_EKS_CLUSTER_NAME=<eks-cluster-name>
export WAVE_S3_BUCKET=<s3-bucket>
export WAVE_CONFIG_NAME=wave            # reused as the IAM policy and role name
```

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

## Create the ECR repositories

Create two repositories with a shared prefix, one for built images and one for the BuildKit layer cache. Create them in an AWS account and region that hold no other images, because since version 1.48.0 Wave refuses every other image on their registry host (see [Use dedicated build registries](configure-wave.md#use-dedicated-build-registries)). If that isn't the cluster's account, set the `wave.registries` credentials to a role in that account, as described in [Configure the ECR registry role](#configure-the-ecr-registry-role):

```bash
aws --region "$AWS_REGION" ecr create-repository --repository-name wave/build
aws --region "$AWS_REGION" ecr create-repository --repository-name wave/cache
```

ECR doesn't create a repository on push unless a repository creation template matches it. Without a template, both repositories must exist before Wave first pushes to them.

Mirroring needs one more repository for each mirrored image. Wave pushes a mirrored image to the request's `buildRepository` followed by the source image path, with the user's workspace credentials. Since version 1.49.1, that target must be on a different registry host from Wave's build and cache repositories. For example, a `buildRepository` of `<user-account-id>.dkr.ecr.<aws-region>.amazonaws.com/mirror` and a source image of `library/alpine:3.20` push to the repository `mirror/library/alpine`. If that repository doesn't exist, the mirror job fails with `name unknown: The repository with name '<repository-name>' does not exist in the registry with id '<user-account-id>'`. Wave doesn't keep the log of the mirror job: to read the error, follow the mirror pod's log in the build namespace while the job runs.

Wave drops the source registry host from the target path. Images such as `docker.io/foo/x` and `quay.io/foo/x` push to the same repository and can overwrite each other's tags. Use a different `buildRepository` for each source registry.

To provide these repositories, do one of the following:

- Create each repository before you request the mirror, and give the workspace credentials for that host push access to it.
- Configure an [ECR repository creation template](https://docs.aws.amazon.com/AmazonECR/latest/userguide/repository-creation-templates.html) and grant the `ecr:CreateRepository` permission to the workspace credentials. The first push then creates the repository. The template must apply to `CREATE_ON_PUSH` and its prefix must match the repository path, for example `mirror`. If the template sets resource tags or KMS encryption, it may also need a repository creation role. Without a matching template, ECR doesn't create the repository.

If you point builds or mirroring at a registry other than ECR, check its rules first. See [Registry pre-creation](reference.md#registry-pre-creation) for the per-registry matrix, and [Registry push and authentication failures](../troubleshoot.md#registry-push-and-authentication-failures) when a push fails partway through.

## Create the S3 bucket

Wave writes build logs, build lock files, and scan reports to S3:

```bash
aws --region "$AWS_REGION" s3 mb "s3://$WAVE_S3_BUCKET"
```

Create the bucket in the same AWS region as the Wave pod. Wave reads and writes these objects with an S3 client bound to the region in the `AWS_REGION` environment variable (the `aws.region` setting), which defaults to `eu-west-1` when the variable isn't set. Requests to a bucket in another region fail. IRSA and EKS pod identity set `AWS_REGION` in the pod. EC2 instance profiles don't, so set `AWS_REGION` in the `env` of the Wave deployment.

The blob cache bucket and the BuildKit cache bucket have their own region settings. Set them with [`wave.blob-cache.storage.region`](reference.md#blob-cache) and [`wave.build.cache-bucket-region`](reference.md#container-build-process).

For naming rules and bucket options, see [Creating a bucket](https://docs.aws.amazon.com/AmazonS3/latest/userguide/create-bucket-overview.html).

## Grant Wave access to AWS APIs

The Wave pod needs an AWS identity. Wave uses it directly for S3 (build logs and Conda lock files), and to sign the STS calls it makes when an IAM role ARN is configured as an ECR registry credential. Wave authenticates ECR pushes and pulls with the `wave.registries` credentials you configure in [Enable build features](#enable-build-features), which can be either:

- An IAM access key pair. Attach the ECR statements of the policy in this section to that IAM user.
- The ARN of an IAM role that Wave assumes, with an optional external ID. Attach the ECR statements to that role. See [Configure the ECR registry role](#configure-the-ecr-registry-role).

Give the `wave-sa` service account an IAM role with EKS Pod Identity or with IAM roles for service accounts (IRSA). Both give the pod the same identity, and Wave needs no configuration change for either. They differ in how the role is bound to the pod:

| | EKS Pod Identity | IRSA |
| --- | --- | --- |
| Trust policy | Names the `pods.eks.amazonaws.com` service principal only. The role is reusable across clusters. | Names the cluster's OIDC provider, the namespace, and the service account. |
| Binding | A Pod Identity association between the role and the service account. | The `eks.amazonaws.com/role-arn` annotation on the service account. |
| Cluster requirement | The [EKS Pod Identity Agent](https://docs.aws.amazon.com/eks/latest/userguide/pod-id-agent-setup.html) add-on. | An IAM OIDC provider. |
| Credentials | Temporary credentials that the agent on the node serves to the pod. | A web identity token that the AWS SDK exchanges with STS. |

Choose EKS Pod Identity when you don't want to manage an OIDC provider, or when you reuse one role in several clusters. It needs Linux nodes on EC2 and isn't available for pods on Fargate. Choose IRSA when the cluster already uses it or when you can't install the add-on. Both options use the same permissions policy, so create it first, then follow the steps for your option.

### Create the permissions policy

`seqera-wave-policy.json` grants access to ECR (for built and cached images) and S3 (for build logs, lock files, and scan reports). Replace `<aws-region>`, `<aws-account-id>`, and `<s3-bucket>` with the values you exported earlier:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": "ecr:GetAuthorizationToken",
      "Resource": "*"
    },
    {
      "Sid": "CorePermissionsForBuildAndCache",
      "Effect": "Allow",
      "Action": [
        "ecr:BatchCheckLayerAvailability",
        "ecr:BatchGetImage",
        "ecr:CompleteLayerUpload",
        "ecr:GetDownloadUrlForLayer",
        "ecr:InitiateLayerUpload",
        "ecr:PutImage",
        "ecr:UploadLayerPart"
      ],
      "Resource": ["arn:aws:ecr:<aws-region>:<aws-account-id>:repository/wave/*"]
    },
    {
      "Sid": "ExtraPermissionsForBuild",
      "Effect": "Allow",
      "Action": [
        "ecr:DescribeImageScanFindings",
        "ecr:DescribeImages",
        "ecr:DescribeRepositories",
        "ecr:GetLifecyclePolicy",
        "ecr:GetLifecyclePolicyPreview",
        "ecr:GetRepositoryPolicy",
        "ecr:ListImages",
        "ecr:ListTagsForResource"
      ],
      "Resource": ["arn:aws:ecr:<aws-region>:<aws-account-id>:repository/wave/*"]
    },
    {
      "Sid": "BuildLogsLocksAndScanReports",
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:ListBucket"],
      "Resource": [
        "arn:aws:s3:::<s3-bucket>",
        "arn:aws:s3:::<s3-bucket>/*"
      ]
    }
  ]
}
```

Create the policy:

```bash
aws --region "$AWS_REGION" iam create-policy \
  --policy-name "$WAVE_CONFIG_NAME" \
  --policy-document file://seqera-wave-policy.json
```

### Option 1: EKS Pod Identity

1. Create `seqera-wave-role.json`, a trust policy for the EKS Pod Identity service principal, then create the role and attach the policy:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Principal": {
           "Service": "pods.eks.amazonaws.com"
         },
         "Action": ["sts:AssumeRole", "sts:TagSession"]
       }
     ]
   }
   ```

   ```bash
   aws --region "$AWS_REGION" iam create-role \
     --role-name "$WAVE_CONFIG_NAME" \
     --assume-role-policy-document file://seqera-wave-role.json

   aws --region "$AWS_REGION" iam attach-role-policy \
     --role-name "$WAVE_CONFIG_NAME" \
     --policy-arn "arn:aws:iam::$AWS_ACCOUNT:policy/$WAVE_CONFIG_NAME"
   ```

2. Create the Wave service account. It needs no annotation:

   ```yaml
   apiVersion: v1
   kind: ServiceAccount
   metadata:
     name: wave-sa
     namespace: wave
   ```

3. Associate the role with the service account:

   ```bash
   aws --region "$AWS_REGION" eks create-pod-identity-association \
     --cluster-name "$AWS_EKS_CLUSTER_NAME" \
     --namespace wave \
     --service-account wave-sa \
     --role-arn "arn:aws:iam::$AWS_ACCOUNT:role/$WAVE_CONFIG_NAME"
   ```

Pods read the association when they start. Restart the Wave pod after you create the association. To check that the pod has the identity, list the credential variables that the agent injects. You should see `AWS_CONTAINER_CREDENTIALS_FULL_URI` and `AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE`:

```bash
kubectl -n wave exec deploy/wave -- env | grep '^AWS_CONTAINER'
```

Pod Identity sessions carry tags. When the ECR registry credentials of `wave.registries` are an IAM role, that role's trust policy needs an extra statement for them, described in [Configure the ECR registry role](#configure-the-ecr-registry-role).

### Option 2: IRSA

IRSA requires an IAM OIDC provider for the cluster. For the mechanics of associating a role with a service account, see [Assign IAM roles to Kubernetes service accounts](https://docs.aws.amazon.com/eks/latest/userguide/associate-service-account-role.html) in the AWS documentation. This option covers the Wave-specific part: which permissions to grant, and which service account to bind them to.

1. The `describe-cluster` call prints the OIDC issuer URL that `seqera-wave-role.json` needs:

   ```bash
   aws --region "$AWS_REGION" eks describe-cluster \
     --name "$AWS_EKS_CLUSTER_NAME" \
     --query "cluster.identity.oidc.issuer" \
     --output text
   ```

2. `seqera-wave-role.json` is the trust policy that lets the `wave-sa` service account assume the role through the cluster's OIDC provider. Replace `<oidc-provider>` with the issuer host from the `describe-cluster` output (the URL without `https://`), then create the role and attach the policy:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Principal": {
           "Federated": "arn:aws:iam::<aws-account-id>:oidc-provider/<oidc-provider>"
         },
         "Action": "sts:AssumeRoleWithWebIdentity",
         "Condition": {
           "StringEquals": {
             "<oidc-provider>:sub": "system:serviceaccount:wave:wave-sa",
             "<oidc-provider>:aud": "sts.amazonaws.com"
           }
         }
       }
     ]
   }
   ```

   ```bash
   aws --region "$AWS_REGION" iam create-role \
     --role-name "$WAVE_CONFIG_NAME" \
     --assume-role-policy-document file://seqera-wave-role.json

   aws --region "$AWS_REGION" iam attach-role-policy \
     --role-name "$WAVE_CONFIG_NAME" \
     --policy-arn "arn:aws:iam::$AWS_ACCOUNT:policy/$WAVE_CONFIG_NAME"
   ```

3. Create the Wave service account, annotated with the role ARN so the Wave pod assumes the role. Replace `<wave-config-name>` with the `$WAVE_CONFIG_NAME` value you exported earlier:

   ```yaml
   apiVersion: v1
   kind: ServiceAccount
   metadata:
     name: wave-sa
     namespace: wave
     annotations:
       eks.amazonaws.com/role-arn: arn:aws:iam::<aws-account-id>:role/<wave-config-name>
   ```

### How the role is used

Only the Wave service pod uses this role, through the `wave-sa` service account. Build, scan, and mirror pods run as `wave-build-sa`, which needs no AWS identity. Wave writes registry credentials into the shared build workspace for them. If neither option is available, attach an EC2 instance profile carrying the same policy to the node group that runs the Wave service pod. The blob cache uses neither option and needs [static credentials](reference.md#blob-cache).

If you migrate from IRSA to EKS Pod Identity, remove the `eks.amazonaws.com/role-arn` annotation from the service account. The AWS SDK looks for a web identity token before container credentials, so a leftover annotation keeps the pod on IRSA. Restart the Wave pod after you remove it.

Two rules matter here, on top of the [credential sources](kubernetes-lite.md#registry-credentials) Wave Lite already uses:

- Operator-owned targets — the registry hosts of `wave.build.repo`, `wave.build.cache`, and `wave.build.public-repo` — always use the server-side `wave.registries.<host>` credentials, never a user's workspace credentials.
- The cloud identity does not authenticate to registries by itself. For ECR, Wave exchanges the configured `wave.registries` credentials (an access key pair, or a role ARN it assumes via STS) for an ECR auth token.

### Configure the ECR registry role

Wave doesn't push to ECR with its pod's identity. It exchanges the `wave.registries.<ecr-host>` credentials you set in [Enable build features](#enable-build-features) for an ECR token. To use an IAM role, set `username` to the role ARN and `password` to the external ID that Wave passes when it assumes the role. The external ID is optional, but recommended. Attach the ECR statements of the policy above to that role. The Wave pod's role doesn't use them, so you can remove them from the policy you attach to it.

The role Wave assumes needs a trust policy that allows the Wave pod's role to call `sts:AssumeRole` with the external ID. If the Wave pod uses EKS Pod Identity, its session carries tags, and the trust policy needs a second statement for `sts:TagSession`. Keep `sts:TagSession` in its own statement, without the `sts:ExternalId` condition: `sts:ExternalId` isn't a condition key of `sts:TagSession`, so a single statement that combines both actions with the condition denies `sts:TagSession`. With IRSA, keep only the first statement:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Principal": { "AWS": "arn:aws:iam::<aws-account-id>:role/<wave-config-name>" },
      "Action": "sts:AssumeRole",
      "Condition": { "StringEquals": { "sts:ExternalId": "<external-id>" } }
    },
    {
      "Effect": "Allow",
      "Principal": { "AWS": "arn:aws:iam::<aws-account-id>:role/<wave-config-name>" },
      "Action": "sts:TagSession"
    }
  ]
}
```

To avoid the `sts:TagSession` statements altogether, create the Pod Identity association with `--disable-session-tags`. EKS Pod Identity then adds no tags to the session.

If the ECR role is in another AWS account, the Wave pod's role must also allow the actions on it in its permissions policy. In the same account, the trust policy above is enough. Drop `sts:TagSession` when you don't use EKS Pod Identity:

```json
{
  "Effect": "Allow",
  "Action": ["sts:AssumeRole", "sts:TagSession"],
  "Resource": "arn:aws:iam::<aws-account-id>:role/<ecr-role-name>"
}
```

If you set `wave.aws.jump-role-arn` for [cross-account role chaining](reference.md#aws-cross-account-role-chaining), Wave assumes the jump role with the Wave pod's role first, then assumes the ECR role with the credentials of the jump role. The trust policy of the ECR role then names the jump role as the principal instead of the Wave pod's role. The trust policy of the jump role allows the Wave pod's role in the same way as above. With EKS Pod Identity, the session tags are transitive, so both trust policies need the `sts:TagSession` statement.

## Configure EFS storage

Builds and scans share a ReadWriteMany workspace on EFS. Create an EFS file system in the same VPC as the cluster, install the [AWS EFS CSI driver](https://docs.aws.amazon.com/eks/latest/userguide/efs-csi.html), then define the storage resources.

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
- The EFS security group must allow inbound and outbound NFS traffic (port `2049`) from the EKS worker nodes.

### File system permissions

A new EFS file system's root directory is owned by `root` with mode `755`. A pod that runs as a non-root user, for example with `runAsUser` in its `securityContext`, can't write to it, and builds fail with `Permission denied` on the workspace. The pods that use the workspace can also run as different users: the Wave pod writes the build context, scan pods write their reports and the Trivy cache, and build and mirror pods read it. The wave helm chart runs wave server pods with a non-root user by default and needs a EFS file system configured for it or an EFS access point defined.

Create an [EFS access point](https://docs.aws.amazon.com/efs/latest/ug/efs-access-points.html) for the workspace. The access point sets the POSIX user for every client of the volume, build pods included, and creates its root directory owned by that user. Create it with the Wave pod's user, and mount it instead of the file system root:

```bash
aws --region "$AWS_REGION" efs create-access-point \
  --file-system-id "<efs-id>" \
  --posix-user Uid=<wave-uid>,Gid=<wave-gid> \
  --root-directory "Path=/wave,CreationInfo={OwnerUid=<wave-uid>,OwnerGid=<wave-gid>,Permissions=755}"
```

Replace `<wave-uid>` and `<wave-gid>` with the Wave pod's user and group. Then set the `volumeHandle` of both volumes to the access point, using the EFS CSI driver's `<efs-id>::<access-point-id>` format:

```yaml
  csi:
    driver: efs.csi.aws.com
    volumeHandle: "<efs-id>::<access-point-id>"
```

Without an access point, mount the file system once from an instance in the VPC. Then change the owner or permissions of its root directory so that the Wave pod's user and the build pods' users can write to it.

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

## Freeze and user-supplied build repositories

In freeze mode, a pipeline sets `wave.build.repository` (the Nextflow-side setting) to choose its own push target. The target must be on a different registry host from `wave.build.repo`, `wave.build.cache`, and `wave.build.public-repo`:

- If it starts with one of those repositories, Wave treats it as not set and rejects the freeze with a `must be specified when using freeze mode` error (with a numbered suffix such as `[1]`), even though the pipeline did supply a value.
- Since version 1.49.1, any other target on one of those hosts is refused with a `Container build repository not allowed` error.

To let users freeze to their own repositories, create them on another registry host, for example the ECR of the AWS account that holds your other images, and distribute push credentials through Platform workspaces. See [Registry pre-creation](reference.md#registry-pre-creation) for whether the target registry needs the repository to exist first.

## Verify your installation

Run the build, mirror, and scan functional checks in [Verify your installation](post-install.md), then continue to the [production checklist](configure-wave.md#production-checklist) to prepare the deployment for production.
