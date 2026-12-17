---
title: Troubleshoot
description: Diagnose common Wave build, registry, and node configuration failures.
---

## Troubleshoot guide

1. How to troubleshoot container build failure?

If your container build fails, you can check the build details by checking the logs in build details email as shown in below screenshot.

#### email screenshot:
![](_images/wave_container_build_failure_details.png)

If there is nothing conclusive in logs, you can check the exit status, e.g. if it is 137 that means out of memory error.
Wave run build process in Kubernetes pod, you can check this [link](https://komodor.com/learn/exit-codes-in-containers-and-kubernetes-the-complete-guide/) for more details on exit codes.

2. How to solve buildkit  error, while running wave build on Docker desktop in mac os?

#### error:
```
could not connect to unix:///run/user/1000/buildkit/buildkitd.sock after 10 trials
========== log ==========
[rootlesskit:parent] error: failed to start the child: fork/exec /proc/self/exe: invalid argument
sh: can't kill pid 14: No such process
```

#### Solution:
- In case of wave cli use `--platform linux/arm64` flag with wave build command.
- In case of API call use `containerPlatform: linux/arm64` in the request body.

## Registry push and authentication failures

When Wave cannot push a built or mirrored image, or cannot authenticate to a registry, the failure usually matches one of these symptoms:

- **No credentials match the target host.** Wave returns an authentication error at token-request time, before BuildKit or Skopeo launches. This is the fastest failure to diagnose. Confirm you configured credentials for the target registry.
- **The repository does not exist and the registry requires pre-creation.** The push fails with `403 Forbidden`, `404 Not Found` or, on ECR, `name unknown: The repository with name '<repository-name>' does not exist in the registry with id '<aws-account-id>'` partway through the layer upload, often after an initial `HEAD` succeeds but the final manifest `PUT` fails. On Harbor, a project that doesn't exist fails with `authentication required`, the same error as wrong credentials, so check that the project exists before the credentials. Pre-create the repository or project. For per-registry rules, see [Registry pre-creation](install/reference.md#registry-pre-creation).
- **Credentials exist but lack push scope.** The push typically returns a `403` on the final manifest `PUT` even though layer uploads appear to work. Check the credential's scope for `push`, `write`, or `deploy` permission.
- **The repository key is missing from the path (JFrog Artifactory).** The push fails with `404`. Confirm the repository key is the first path segment after the host, for example `artifactory.example.com/docker-local/...`.
- **The registry exists but the configured AWS credentials or role target the wrong region or account.** For ECR, a misaligned `aws.region` or jump-role configuration produces STS `AccessDenied` errors in the Wave service logs. These errors appear when Wave exchanges the configured credentials for an ECR auth token, before the build pod launches.

## Builds fail on Bottlerocket nodes

BuildKit requires user namespaces, and Bottlerocket sets `user.max_user_namespaces=0` by default. Every build fails on an otherwise correct [Wave build deployment](install/aws-build.md). To resolve, raise the limit on your build nodes. A value of `63359` is reasonable. Values that are too low cap concurrent build capacity and cause intermittent failures.

Set it at boot through the node group's startup script or user data. That route is preferred because it needs no privileged containers. If you cannot change node configuration directly, apply it with a DaemonSet scoped to the build nodes:

```yaml
apiVersion: apps/v1
kind: DaemonSet
metadata:
  labels:
    app: sysctl-userns
  name: sysctl-userns
spec:
  selector:
    matchLabels:
      app: sysctl-userns
  template:
    metadata:
      labels:
        app: sysctl-userns
    spec:
      containers:
        - name: sysctl-userns
          image: busybox
          command: ["sh", "-euxc", "sysctl -w user.max_user_namespaces=63359 && sleep infinity"]
          securityContext:
            privileged: true
      affinity:
        nodeAffinity:
          requiredDuringSchedulingIgnoredDuringExecution:
            nodeSelectorTerms:
              - matchExpressions:
                  - key: service
                    operator: In
                    values: ["wave-build", "wave-build-arm64"]
```

For more on Bottlerocket settings, see the [Bottlerocket FAQs](https://bottlerocket.dev/en/faq/).


## SOCI lazy loading

These issues affect containers requested with [SOCI lazy loading](features/soci.mdx).

### Request rejected with HTTP 400

Wave rejects a request with `soci: true` when:

- SOCI is not enabled on the Wave instance. On self-hosted Wave, set `wave.soci.enabled` to `true`. See [SOCI index](install/reference.md#soci-index).
- The container format is Singularity. SOCI supports Docker images only.
- An ephemeral container is requested by digest. Wave can't change a manifest pinned by digest. Request the image by tag, or use `--freeze`.

### Image pulls in full instead of lazily

The host pulls the whole image when it can't use the SOCI index:

- **The client doesn't run the SOCI snapshotter.** Docker, containerd, Podman, and Apptainer ignore the SOCI index unless the snapshotter is configured. Docker with the SOCI snapshotter and nerdctl 2.0 load the image lazily.
- **The client doesn't pass the snapshotter labels.** nerdctl 2.1 and later and `ctr` fall back to a full pull.
- **Indexing failed or timed out on the first pull.** Wave caches the manifest for the container token, so later pulls with that token also get no SOCI index. Request a new container token once the layers are indexed.
- **No layer is eligible.** Wave indexes only gzip layers of at least 10 MiB.

### No `-soci` tag for a freeze or mirror container

Wave returns the original tag when:

- **The `-soci` tag doesn't exist yet.** The first request for a container always returns the original tag. Request the container again once the layers are indexed.
- **The image has no eligible layers.** Wave pushes no `-soci` tag.
- **A mirror is requested by digest.** The mirror keeps the digest reference, so Wave pushes no `-soci` tag. A freeze by digest gets a `-soci` tag.
- **The target registry rejects the SOCI index.** The registry must accept OCI image indexes with artifact manifests.
