---
title: Enable Wave builds with the Helm chart
description: Enable on-demand builds, mirroring, and scanning with the Wave Helm chart.
---

Use the Wave Helm chart to enable on-demand builds, freeze, mirroring, and scanning. The chart creates the build namespace, the build service account, its RBAC, and the EFS volume and claim in both namespaces. With manifests, you create these resources by hand: see [Enable Wave builds with manifests](aws-build-manifests.md).

:::info[**Prerequisites**]

You need the following:

- The AWS infrastructure from [Enable Wave builds](aws-build.md): the ECR repositories, the S3 bucket, the IAM role bound to the Wave service account, and the EFS file system with its access point.
- Wave chart version 1.0.0 or later, installed on an Amazon EKS cluster as in [Install Wave Lite on Kubernetes](kubernetes-lite.md).
- `kubectl` and `helm`, authenticated against the cluster.

:::

## Create the registry credentials Secret

Wave exchanges the registry credentials for an ECR token. Store them in a Secret in the Wave namespace. With an IAM role, `username` is the role ARN and `password` is the external ID. With an IAM user, they are the access key ID and the secret access key. See [Configure the ECR registry role](aws-build.md#configure-the-ecr-registry-role).

```bash
kubectl -n wave create secret generic wave-ecr-registry \
  --from-literal=username="<ecr-role-arn>" \
  --from-literal=password="<external-id>"
```

## Set the build values

Add the build settings to the values of your Wave release. Replace the placeholders with the resources you created in [Enable Wave builds](aws-build.md):

```yaml
serviceAccount:
  # The service account that the IAM role is bound to. EKS Pod Identity needs no annotation.
  # With IRSA, set the eks.amazonaws.com/role-arn annotation instead.
  name: wave-sa

build:
  enabled: true
  awsEfsId: <efs-id>
  awsEfsAccessPointId: <access-point-id>
  repo: <aws-account-id>.dkr.ecr.<aws-region>.amazonaws.com/wave/build
  cache: <aws-account-id>.dkr.ecr.<aws-region>.amazonaws.com/wave/cache
  s3:
    bucket: <s3-bucket>
  registries:
    <aws-account-id>.dkr.ecr.<aws-region>.amazonaws.com:
      existingSecretName: wave-ecr-registry
  nodeSelector:
    # Labels of your build node group. The default labels the nodes with service=wave-build.
    # Wave rejects the builds of a platform without a selector: remove the arm64 one if you
    # have no arm64 build nodes.
    linux/arm64: null

# Build mode needs more memory than Wave Lite
resources:
  requests:
    cpu: "1000m"
    memory: "4Gi"
  limits:
    memory: "4Gi"
```

The values map to the manifests of [Enable Wave builds with manifests](aws-build-manifests.md):

| Value | Purpose |
| --- | --- |
| `build.enabled` | Turns on the build pipeline. Freeze, mirroring, and scanning require it. |
| `build.awsEfsId` and `build.awsEfsAccessPointId` | The EFS file system and access point of the build workspace. |
| `build.repo` and `build.cache` | The ECR repositories for built images and the BuildKit layer cache. |
| `build.s3.bucket` | The bucket for build logs, lock files, and scan reports. |
| `build.registries` | The credentials Wave uses to push to and pull from each registry. |
| `build.nodeSelector` | The node labels that select the nodes that run build pods. |

## Install the chart

Install or upgrade the release with the values. The chart creates the build namespace (`wave-build` for a release in the `wave` namespace), the build service account, the `Role` and `RoleBinding` for the Wave service account, and the volume and claim of the workspace in both namespaces:

```bash
helm upgrade --install wave seqera/wave -f wave-build.yaml -n wave
```

If you change the access point of an existing installation, scale Wave down and delete the chart's persistent volume claims and volumes before you upgrade. Their data is kept.

## Enable mirroring, scanning, and the blob cache

These features run on the build settings. Turn on the ones you need:

- `mirror.enabled: true` enables mirroring. Mirroring needs a Seqera Platform paired with Wave, and one ECR repository for each mirrored image. See [Create the ECR repositories](aws-build.md#create-the-ecr-repositories).
- `scan.enabled: true` enables scanning. Wave stores the reports in the build bucket, under `<build.s3.prefix>/scan-reports`.
- `blobCache.enabled: true` enables the blob cache. It needs `blobCache.bucket`, `blobCache.region`, and static credentials in `blobCache.accessKey` and `blobCache.secretKey`, or in a Secret named in `blobCache.existingSecretName`. See [Blob cache](reference.md#blob-cache).

## Verify your installation

Run the build, mirror, and scan functional checks in [Verify your installation](post-install.md), then continue to the [production checklist](configure-wave.md#production-checklist) to prepare the deployment for production.
