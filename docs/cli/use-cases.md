---
title: Use cases
description: Build Docker and Singularity containers from Dockerfiles, Conda packages, and other recipes with the Wave CLI
date: 2024-08-22
tags: [wave cli, use cases]
---

Use the Wave CLI to build Docker and Singularity containers from Dockerfiles, Singularity definition files, file system directories, and Conda packages.

:::tip
To get started with an example Nextflow pipeline that uses Wave CLI, see [Wave CLI][start].
:::

## Augment a container with a directory

The Wave CLI supports container augmentation with a specified directory. You can use container augmentation to dynamically add layers, such as scripts or configuration files, to your container.

<details open>
<summary>**Augment a container with a directory**</summary>

**Related CLI arguments**

Directory builds support the following arguments:

- `--layer`: A directory containing layer content.
- `--image`, `-i`: An existing container image (default: `docker.io`). Accepts image names (e.g., `alpine:latest`) or image URLs (e.g., `public.ecr.aws/docker/library/busybox`).

**Limitations**

The following limitations apply:

- A base image must be specified.
- Each file must be no larger than 1 MB.
- A directory must be no larger than 10 MB, inclusive of all files.

**Example usage**

Create a custom layer with a shell script and add it to an Alpine base image:

1. Create a new context directory:

    ```bash
    mkdir -p new-layer/usr/local/bin
    printf 'echo Hello world!' > new-layer/usr/local/bin/hello.sh
    chmod +x new-layer/usr/local/bin/hello.sh
    ```

1. Build and run the image:

    ```bash
    docker run $(wave -i alpine --layer new-layer) sh -c hello.sh
    ```
</details>

## Build a container from Conda packages

The Wave CLI supports building a container from a list of [Conda][conda] packages.

<details open>
<summary>**Build a container from Conda packages**</summary>

**Related CLI arguments**

Conda builds support the following arguments:

- `--conda-base-image`: A base image for installing Conda packages (default: `mambaorg/micromamba:1.5.10-noble`).
- `--conda-channels`: A comma-separated list of Conda channels (default: `conda-forge,bioconda`).
- `--conda-file`: A path or URL to a [Conda lock file][conda-lock]. With the `conda/pixi:v1-lock` build template, the path of a `pixi.lock` file.
- `--conda-package`: A Conda package to install. Supports expressions such as `bioconda::samtools=1.17` or `samtools>=1.0,<1.17`. Accepts a comma-separated list or can be specified multiple times.
- `--conda-run-command`: A Docker `RUN` command to execute during the build. Can be specified multiple times. Requires a Seqera access token.
- `--build-template`: A build template for the container build. See [Build a container with a build template](#build-a-container-with-a-build-template) for more details.

**Example usage**

Build a container with specific versions of the `samtools` and `bamtools` packages:

```bash
wave \
  --conda-package bamtools=2.5.2 \
  --conda-package samtools=1.17
```
</details>

## Build a container with a build template

The Wave CLI supports build templates for creating container images from Conda packages. Build templates control how packages are installed and how the final container image is structured.

<details open>
<summary>**Build a container using a build template**</summary>

**Available templates**

| Template              | Description                                                                                                      |
|-----------------------|------------------------------------------------------------------------------------------------------------------|
| `conda/micromamba:v1` | Single-stage build using Micromamba v1. The final image includes the package manager.                  |
| `conda/micromamba:v2` | Multi-stage build using Micromamba 2.x (default). Produces smaller images by excluding the package manager from the final stage (Singularity still uses a single-stage build). |
| `conda/micromamba:v2-fast` | Multi-stage build using Micromamba 2.x that splits the Conda environment into multiple layers of at most 500 MB each before compression, with rare exceptions. Docker only. |
| `conda/pixi:v1`       | Multi-stage build using [Pixi][pixi] package manager. Produces smaller images with faster dependency resolution (Singularity still uses a single-stage build). |
| `conda/pixi:v1-fast`  | Multi-stage build using [Pixi][pixi] that splits the Conda environment into multiple layers of at most 500 MB each before compression, with rare exceptions. Docker only. |
| `conda/pixi:v1-lock`  | Multi-stage build using [Pixi][pixi] that installs the environment from a `pixi.lock` file without re-solving it. See [Pixi lock file builds](../features/container-builds.mdx#pixi-lock-file-builds). |

**Related CLI arguments**

Build template selection supports the following arguments:

- `--build-template`: A build template for container builds.
- `--pixi-image`: The Pixi builder image (default: `public.cr.seqera.io/wave/pixi:0.61.0-noble`).
- `--pixi-base-image`: The base image of the final stage (default: `ubuntu:24.04`). The image must provide `/bin/bash`.
- `--pixi-base-packages`: Space-separated Conda packages added to every Pixi build (default: `conda-forge::procps-ng`). Replaces the default list.
- `--pixi-run-command`: A line appended to the build file, for example `RUN mkdir -p /data`. Can be specified multiple times. Requires a Seqera access token.

Wave CLI 1.8.1 added the `--pixi-*` arguments.

**Benefits of multi-stage templates**

Multi-stage build templates offer several advantages:

- **Smaller images**: Build tools and package managers are excluded from the final image (30-50% size reduction typical).
- **Reproducibility**: Lock files are generated for exact package version tracking.
- **Security**: Fewer binaries in the final image reduces the attack surface.

**Singularity builds use single-stage**

When building Singularity containers (`--singularity`) with the `conda/micromamba:v2`, `conda/pixi:v1`, or `conda/pixi:v1-lock` templates, single-stage builds are used. Singularity's proot-based builder cannot preserve file permissions when transferring files across stages, so the conda/pixi environment is installed directly in a single stage using the mamba/pixi image as the base.

As a result, the `baseImage` option has no effect on Singularity builds. It only applies to Docker builds. The multi-stage image size optimization is also not available for Singularity.

**Layered Conda builds**

The `conda/micromamba:v2-fast` and `conda/pixi:v1-fast` templates install the environment like `conda/micromamba:v2` and `conda/pixi:v1`, then split it into multiple image layers grouped by Conda package. Large packages get their own layer, small packages are grouped together, and every layer holds at most 500 MB of files before compression, so compressed layers stay under 512 MB. The only exceptions are a single file larger than 500 MB, which gets a layer to itself, and layers merged when the environment needs more than 32 layers. The build log shows a warning in both cases. Use it when your registry or proxy rejects large layers, or to speed up image pulls. The build log shows which packages went into each layer, unless the build reuses the environment install step from the build cache.

These templates build Docker images only. Wave rejects requests that combine them with `--singularity`. See [Layered Conda builds](../features/container-builds.mdx#layered-conda-builds) for more details.

**Example usage**

Build a container using the Pixi template:

```bash
wave \
  --conda-package bamtools=2.5.2 \
  --build-template conda/pixi:v1
```

Build a container using the Pixi template with custom build options:

```bash
wave \
  --conda-package bioconda::samtools=1.17 \
  --build-template conda/pixi:v1 \
  --pixi-base-image rocker/r-ver:4.4.1 \
  --pixi-base-packages 'conda-forge::procps-ng conda-forge::gzip' \
  --pixi-run-command 'RUN mkdir -p /data'
```

Build a container using the Micromamba v2 template:

```bash
wave \
  --conda-package samtools=1.17 \
  --conda-package bwa=0.7.15 \
  --build-template conda/micromamba:v2
```

Build a container with the Conda environment split into multiple layers using the `conda/micromamba:v2-fast` template:

```bash
wave \
  --conda-package bioconda::gatk4=4.6.2.0 \
  --build-template conda/micromamba:v2-fast
```

Build the same layered container using Pixi:

```bash
wave \
  --conda-package bioconda::gatk4=4.6.2.0 \
  --build-template conda/pixi:v1-fast
```

Build a container from an existing Pixi lock file, without re-solving the environment:

```bash
wave \
  --conda-file pixi.lock \
  --build-template conda/pixi:v1-lock
```

Build a Singularity container using Pixi:

```bash
wave \
  --conda-package numpy \
  --conda-package pandas \
  --build-template conda/pixi:v1 \
  --singularity \
  --freeze \
  --build-repo docker.io/user/repo
```

</details>

## Build a container from a Dockerfile

The Wave CLI supports building a container from a `Dockerfile`. Specifying an optional build context allows the use of `ADD` and `COPY` commands in a Dockerfile.

Dockerfile builds require a Seqera access token. Set it with the `TOWER_ACCESS_TOKEN` environment variable or the `--tower-token` option. Without a token, Wave rejects the build. See [Builds that need an access token](../features/container-builds.mdx#builds-that-need-an-access-token).

:::note
Dockerfile builds that require `--build-arg` for build time variables aren't currently supported.
:::

<details open>
<summary>**Build a container from a Dockerfile**</summary>

**Related CLI arguments**

Container builds support the following arguments:

- `--containerfile`, `-f`: A Dockerfile to build. Build arguments aren't currently supported.
- `--context`: A directory that contains the context for the build.
- `--tower-token`: A Seqera access token (env: `TOWER_ACCESS_TOKEN`). Required for Dockerfile builds.

**Example usage**

Build a container that installs several packages from a `Dockerfile`:

1. Create a `Dockerfile`:

    ```dockerfile title="Dockerfile"
    FROM alpine

    RUN apk update && apk add bash cowsay \
            --update-cache \
            --repository https://alpine.global.ssl.fastly.net/alpine/edge/community \
            --repository https://alpine.global.ssl.fastly.net/alpine/edge/main \
            --repository https://dl-3.alpinelinux.org/alpine/edge/testing
    ```

1. Build and run the container:

    ```
    container=$(wave --containerfile ./Dockerfile)
    docker run --rm $container cowsay "Hello world"
    ```

Build a container from a Dockerfile with a local build context:

1. Create a `Dockerfile` that references a local file:

    ```dockerfile title="Dockerfile"
    FROM alpine
    ADD hello.sh /usr/local/bin/
    ```

1. Create the shell script in the build context directory:

    ```bash
    mkdir -p build-context/
    printf 'echo Hello world!' > build-context/hello.sh
    chmod +x build-context/hello.sh
    ```

1. Build and run the container with the build context:

    ```bash
    docker run $(wave -f Dockerfile --context build-context) sh -c hello.sh
    ```
</details>

## Build a Singularity container

The Wave CLI supports building [Singularity][singularity] containers. A target build repository, specified with the `--build-repo` argument, is required to build Singularity containers.

<details open>
<summary>**Build a Singularity container**</summary>

**Related CLI arguments**

Singularity container builds support the following arguments:

- `--build-repo`: A target repository for the built container.
- `--freeze`: Enables container freeze mode.
- `--platform`: A target platform. Accepts `linux/amd64`, `linux/arm64`, or `linux/amd64,linux/arm64` for a multi-architecture build.
- `--singularity`, `-s`: Enables Singularity container builds.
- `--tower-token`: A Seqera access token for accessing private registry credentials stored in Platform (env: `TOWER_ACCESS_TOKEN`).
- `--tower-workspace-id`: A Seqera workspace ID where credentials are stored (e.g., `1234567890`). Requires `--tower-token` or `TOWER_ACCESS_TOKEN` to be set.

**Limitations**

The following limitations apply:

- Singularity containers are not scanned for security vulnerabilities.
- Multi-architecture builds (`--platform linux/amd64,linux/arm64`) require a client that resolves the architecture from an OCI image index over `oras://`. Apptainer 1.5.0 or later does this (earlier versions always fetch the `linux/amd64` image); SingularityCE does not yet support platform selection for `oras://` sources and fails to pull a multi-architecture URI rather than falling back to a single architecture.

**Example usage**

Augment a Docker base image and save it as a Singularity container:

```bash
wave -i alpine \
  --layer context-dir/ \
  --build-repo docker.io/user/repo
```

Build a Singularity container from a SingularityCE definition (`.def`) file. This build requires a Seqera access token:

```bash
wave -f hello-world.def \
  --singularity \
  --freeze \
  --build-repo docker.io/user/repo
```

Build a Singularity container from Conda packages:

```bash
wave --conda-package bamtools=2.5.2 \
  --conda-package samtools=1.17 \
  --freeze \
  --singularity \
  --build-repo docker.io/user/repo
```

Build a multi-architecture Singularity container from Conda packages. Wave builds one SIF per architecture and returns a single `oras://` URI backed by an OCI image index:

```bash
wave --conda-package bwa=0.7.15 \
  --platform linux/amd64,linux/arm64 \
  --freeze \
  --singularity \
  --build-repo docker.io/user/repo
```

Pull it with Apptainer 1.5.0 or later. Apptainer fetches the image that matches the host architecture:

```bash
apptainer pull oras://docker.io/user/repo:bwa-0.7.15--<hash>
```

</details>

## Build a container and freeze to a container registry

The Wave CLI supports building a container and persisting the container to a container registry, such as DockerHub. You can refer to this frozen container image in a Dockerfile or [Nextflow][nextflow] pipeline in the same way as any other container.

<details open>
<summary>**Build a container and freeze to a container registry**</summary>

**Prerequisites**

Ensure the following conditions are met:

- You created a Seqera access token
- You specified the destination container registry credentials in Seqera
- You specified the Seqera access token via either the `TOWER_ACCESS_TOKEN` environment variable or the `--tower-token` Wave command-line option

**Related CLI arguments**

Container freeze builds support the following arguments:

- `--build-repo`: A target repository for the built container.
- `--freeze`: Enables container freeze mode.
- `--tower-token`: A Seqera access token for accessing private registry credentials (env: `TOWER_ACCESS_TOKEN`).
- `--tower-workspace-id`: A Seqera workspace ID where credentials are stored (e.g., `1234567890`).

**Example usage**

Freeze the `alpine` container image to a private Docker Hub registry:

```bash
wave -i alpine \
  --freeze \
  --build-repo docker.io/<user>/repo \
  --tower-token <tower-access-token>
```

</details>

## Scan a container for security vulnerabilities

Wave automatically scans successfully built containers for vulnerabilities using the [Trivy](https://trivy.dev/) security scanner.

<details open>
<summary>**Scan a container for security vulnerabilities**</summary>

**Prerequisites**

Specify a Seqera access token via either the `TOWER_ACCESS_TOKEN` environment variable or the `--tower-token` Wave command-line option to receive an email link to the scan result.

**Related CLI arguments**

Container scans support the following arguments:

- `--scan-mode`: A scan mode. Accepts `none`, `async`, or `required`.
- `--scan-level`: A vulnerability severity level allowed in the container. Accepts `low`, `medium`, `high`, or `critical`. Can be specified multiple times.
- `--await`: Waits for the build and scan to complete before returning.

**Limitations**

- Singularity containers are not currently scanned.

**Example usage**

Build the `bamtools` container and require a scan that only allows `low` and `medium` severity vulnerabilities:

```bash
wave --conda-package bamtools=2.5.2 \
  --scan-mode required \
  --scan-level low,medium \
  --await
```

</details>

## Mirror a container image to another registry

The Wave CLI supports mirroring, i.e., copying containers to a container registry of your choice.

<details open>
<summary>**Mirror a container image to another registry**</summary>

**Prerequisites**

Ensure the following conditions are met:

- You created a Seqera access token.
- You specified the destination container registry credentials in Seqera.
- You specified the Seqera access token via either the `TOWER_ACCESS_TOKEN` environment variable or the `--tower-token` Wave command-line option.

**Related CLI arguments**

Container mirroring supports the following arguments:

- `--mirror`: Enables container mirror mode.
- `--build-repo`: A target repository for the mirrored container.
- `--tower-token`: A Seqera access token for accessing private registry credentials stored in Platform (env: `TOWER_ACCESS_TOKEN`).

**Example usage**

Mirror the [`samtools:0.1.16--2`][samtools] container image to a private Docker Hub registry:

```bash
wave -i quay.io/biocontainers/samtools:0.1.16--2 \
  --mirror \
  --build-repo docker.io/<user>/containers \
  --tower-token <tower-access-token>
```

</details>

[conda]: https://anaconda.org/anaconda/repo
[conda-lock]: https://github.com/conda/conda-lock
[nextflow]: https://www.nextflow.io/
[pixi]: https://pixi.sh/
[samtools]: https://quay.io/repository/biocontainers/samtools?tab=tags
[singularity]: https://docs.sylabs.io/guides/latest/user-guide/introduction.html
[singularityce]: https://docs.sylabs.io/guides/latest/user-guide/definition_files.html
[start]: /wave_docs/wave_repo/docs/tutorials/wave-cli.mdx

## Enable SOCI lazy loading

Attach a [SOCI](../features/soci.mdx) index to a container, so that hosts running the SOCI snapshotter start it before the image is fully downloaded:

```bash
wave -i rocker/r-ver:4.4.1 --platform linux/arm64 --soci
```

Wave indexes the container layers when the container is requested. A pull made before the indexing completes waits for it, up to 3 minutes by default, and gets the plain image if the indexing fails or times out.

With `--freeze` or `--mirror`, Wave publishes the SOCI-enabled image to the sibling tag `<tag>-soci`, and returns it once it exists:

```bash
wave -i ubuntu:24.04 --freeze --build-repo <repo> --tower-token <token> --soci
```

An image specified by digest (`image@sha256:…`) gets a SOCI index only with `--freeze`. A mirror keeps the digest reference, so no `-soci` tag is published for it.

- `--soci`: Attaches a SOCI index (index manifest v2) to the container.
