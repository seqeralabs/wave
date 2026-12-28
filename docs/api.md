---
title: Wave API
---

This page summarizes the API provided by the Wave container service.

## API limits

The Wave service implements API rate limits for API calls. Authenticated users have higher rate limits than anonymous users.

If you provide a Seqera Platform access token, the following rate limits apply:

- 100 container builds per hour
- 2,000 container pulls per minute

If you don't provide a Seqera Platform access token, the following rate limits apply:

- 25 container builds per day
- 250 container pulls per hour

When you exceed a build or pull rate limit, Wave returns HTTP `429 Too Many Requests` with a `Retry-After` header. The header gives the number of seconds until the current rate limit window ends. Wave includes it in both API responses and registry responses.

Nextflow 26.04.3 and later wait for this period before retrying a container request, up to [`wave.retryPolicy.maxDelay`](./nextflow/configuration.mdx#retry-policy). Container runtimes such as Docker and Singularity ignore the header.

### How Wave pull rate limits work

Each of the following counts as one pull:

- A container request: a request to Wave for a container, such as the one Nextflow makes for each container in a pipeline. Without freeze, Wave returns an image name that includes a new Wave token, such as `wave.seqera.io/wt/<token>/library/ubuntu:latest`.
- A manifest request by digest: a container runtime such as Docker makes one when it pulls an image. The manifest lists the layers of the image. Requests that only resolve a tag to a digest don't count.

Layer and blob downloads don't count. For example, pulling an image with 100 layers counts as one pull.

With a Seqera Platform access token, Wave counts each container at most once per minute for each Wave token, however many tasks pull it. A different container, or the same container through a different Wave token, counts separately. When many tasks start at the same time, every pull that reaches Wave before it records the first one also counts.

Without an access token, or when a pull doesn't go through a Wave token, every pull counts.

For example, a pipeline run with 10,000 tasks that all use one container through one Wave token counts:

- 1 pull for the container request
- 1 pull for the first manifest request
- 1 pull for each later minute in which tasks pull the container

A multi-platform image can count twice on the first pull: once for the image index and once for the platform manifest.

Pulls still add up when a pipeline uses many different containers, or when many pipeline runs use the same container, because each run gets its own Wave token. For example, if you launch 50 pipeline runs at the same time and each uses 50 containers, the runs make 2,500 container requests and 2,500 first manifest requests. These 5,000 pulls exceed the limit of 2,000 pulls per minute if they arrive within the same minute. To avoid this, use [Wave freeze](./guides/reduce-api-calls.md).

On self-hosted Wave, repeat pulls count once per time window of the `rate-limit.pull.authenticated` setting, such as `1m` in `100/1m`, instead of once per minute. See [Rate limits](./install/reference.md#rate-limits) for more information.

## General API

### Visibility rejections

Both `POST /container-token` and `POST /v1alpha2/container` accept the same `visibility` attribute, and reject a request the same way. A value other than `public` or `private` is rejected with 400. A `private` request naming a workspace the token cannot access is rejected with 403, with 401 if Platform rejects the token as expired or revoked, and with 503 if Platform cannot be reached for the check.

### POST `/container-token`

:::warning
This API endpoint is deprecated in current versions of Wave.
:::

Submit a request to access a private container registry via Wave, or build a container image on-the-fly with a Dockerfile or Conda recipe file.

The endpoint returns the name of the container request made available by Wave.

#### Request body

```json
{
    containerImage: string,
    containerFile: string,
    containerConfig: {
        entrypoint: string[],
        cmd: string[],
        env: string[],
        workingDir: string
        layers: [
            {
                location: string,
                gzipDigest: string,
                gzipSize: string,
                tarDigest: string
            },
            ...
        ]
    },
    condaFile: string,
    containerPlatform: string,
    buildRepository: string,
    cacheRepository: string,
    timestamp: string,
    fingerprint: string,
    freeze: boolean,
    towerAccessToken: string,
    towerRefreshToken: string,
    towerEndpoint: string,
    towerWorkspaceId: number,
    visibility: string,
}
```

**Container token request attributes**

| Attribute                           | Description                                                                                                                                        |
| ----------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| `containerImage`                    | Name of the container to be served, e.g., `docker.io/library/ubuntu:latest` (optional). If omitted, the `containerFile` must be provided. Images on Wave's own build, cache and public registries are refused with HTTP 400, other than images of the public repository, and so are images on a registry in `wave.proxy.deny-registries`. To get an image Wave built, send the request that builds it: Wave returns the existing image.          |
| `containerConfig.entrypoint`        | The container entrypoint command, e.g., `['/bin/bash']`.                                                                                             |
| `containerConfig.cmd`               | The launch command to be used by the Wave container, e.g., `['echo', 'Hello world']` (optional).                                                   |
| `containerConfig.env`               | The environment variables to be defined in the Wave container, e.g., `['FOO=one','BAR=two']` (optional).                                             |
| `containerConfig.workingDir`        | The work directory to be used in the Wave container, e.g., `/some/work/dir` (optional).                                                              |
| `containerConfig.layers.location`   | Specifies a container image layer stored as a tar.gz file (optional). Either a HTTP URL to the file or a base64 encoded string prefixed with `data:`. |
| `containerConfig.layers.tarDigest`  | The SHA256checksum of the provided tar file, e.g., `sha256:a7c724b02...`.                                                                            |
| `containerConfig.layers.gzipDigest` | The SHA256 checksum of the provided layer tar gzip file, e.g., `sha256:a7c724b02...`.                                                                |
| `containerConfig.layers.gzipSize`   | The size in bytes of the the provided layer tar gzip file.                                                                                         |
| `containerFile`                     | Dockerfile used for building a new container encoded in base64 (optional). When provided, the attribute `containerImage` must be omitted.        |
| `condaFile`                         | Conda environment file encoded as base64 string.                                                                                                   |
| `containerPlatform`                 | Target container architecture of the built container, e.g., `linux/amd64` (optional). Currently only supporting amd64 and arm64.                     |
| `buildRepository`                   | Container repository where container builds should be pushed, e.g., `docker.io/user/my-image` (optional).                                            |
| `cacheRepository`                   | Container repository used to cache build layers `docker.io/user/my-cache` (optional).                                                              |
| `timestamp`                         | Request submission timestamp using ISO-8601.                                                                                                        |
| `fingerprint`                       | Request unique fingerprint.                                                                                                                        |
| `freeze`                            | Freeze requires buildRepository to push the build container to a user-defined repository. This provides the container URL from the user-defined repository, not the Wave generated URL. This URL won't change.                                                             |
| `towerEndpoint`                     | Seqera Platform service endpoint from where container registry credentials are retrieved (optional). Default `https://api.cloud.seqera.io`.                       |
| `towerAccessToken`                  | Access token of the user account granting access to the Seqera Platform service specified via `towerEndpoint` (optional).                      |
| `towerWorkspaceId`                  | ID of the Seqera Platform workspace from where the container registry credentials are retrieved (optional). When omitted the personal workspace is used. |
| `visibility`                        | `public` or `private` (optional, default `public`). A `private` record is readable only with a Seqera Platform token for the workspace that owns it, and its build and scan ids are scoped to that workspace. `private` is honoured for any authenticated request whose build does not target the community repository, the personal workspace included. An anonymous request, or one building to the community repository, stays public. Visibility cannot be changed once the record exists. See [Visibility rejections](#visibility-rejections). |

#### Response

```json
{
    containerToken: string,
    targetImage: string,
    expiration: string
}
```

**Container token response attributes**

| Attribute        | Description                                                                              |
| ---------------- | ---------------------------------------------------------------------------------------- |
| `containerToken` | The unique token identifying the Wave container request, e.g., `0123456789`.               |
| `targetImage`    | The Wave container image name, e.g., `wave.seqera.io/wt/0123456789/library/ubuntu:latest`. |
| `expiration`     | The expiration timestamp of the Wave container using ISO-8601 format.                    |

### POST `/v1alpha2/container`

Submit a request to access a private container registry via Wave, or build a container image on-the-fly with a Dockerfile or Conda recipe file.

Returns the name of the container request made available by Wave.

#### Request body

```json
{
    containerImage: string,
    containerFile: string,
    containerConfig: {
        entrypoint: string[],
        cmd: string[],
        env: string[],
        workingDir: string,
        layers: [
            {
                location: string,
                gzipDigest: string,
                gzipSize: string,
                tarDigest: string
            },
            ...
        ]
    },
    condaFile: string,
    containerPlatform: string,
    format: string,
    buildRepository: string,
    cacheRepository: string,
    buildTemplate: string,
    buildCompression: {
        mode: string,
        level: number,
        force: boolean
    },
    timestamp: string,
    fingerprint: string,
    freeze: boolean,
    mirror: boolean,
    soci: boolean,
    dryRun: boolean,
    scanMode: string,
    scanLevels: string[],
    towerAccessToken: string,
    towerRefreshToken: string,
    towerEndpoint: string,
    towerWorkspaceId: number,
    visibility: string,
    packages: {
        type: string,
        environment: string,
        entries: string[],
        channels: string[],
        condaOpts: {
            mambaImage: string,
            commands: string[],
            basePackages: string,
            baseImage: string
        },
        pixiOpts: {
            pixiImage: string,
            commands: string[],
            basePackages: string,
            baseImage: string
        },
        cranOpts: {
            rImage: string,
            commands: string[],
            basePackages: string
        }
    },
    nameStrategy: string
}
```

:::warning
Wave ignores attributes it doesn't recognize, including known attributes sent at the wrong nesting level. For example, `basePackages` is only read from `packages.condaOpts`, `packages.pixiOpts`, or `packages.cranOpts`. A top-level `basePackages` attribute is silently discarded and the build uses the default base packages.

To check that an option is applied, send the request with `dryRun: true` and compare the returned `targetImage`. Options that change the build also change the image name.
:::

**Container token request attributes**

| Attribute                           | Description                                                                                                                                        |
| ----------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| `containerImage`                    | Name of the container to be served, e.g., `docker.io/library/ubuntu:latest` (optional). If omitted, the `containerFile` must be provided. Images on Wave's own build, cache and public registries are refused with HTTP 400, other than images of the public repository, and so are images on a registry in `wave.proxy.deny-registries`. To get an image Wave built, send the request that builds it: Wave returns the existing image. |
| `containerConfig.entrypoint`        | The container entrypoint command, e.g., `['/bin/bash']`.                                                                                             |
| `containerConfig.cmd`               | The launch command to be used by the Wave container, e.g., `['echo', 'Hello world']` (optional).                                                   |
| `containerConfig.env`               | The environment variables to be defined in the Wave container, e.g., `['FOO=one','BAR=two']` (optional).                                             |
| `containerConfig.workingDir`        | The work directory to be used in the Wave container, e.g., `/some/work/dir` (optional).                                                              |
| `containerConfig.layers.location`   | Specifies a container image layer stored as a tar.gz file (optional). Either a HTTP URL to the file or a base64 encoded string prefixed with `data:`. |
| `containerConfig.layers.tarDigest`  | The SHA256checksum of the provided tar file, e.g., `sha256:a7c724b02...`.                                                                            |
| `containerConfig.layers.gzipDigest` | The SHA256 checksum of the provided layer tar gzip file, e.g., `sha256:a7c724b02...`.                                                                |
| `containerConfig.layers.gzipSize`   | The size in bytes of the the provided layer tar gzip file.                                                                                         |
| `containerFile`                     | Dockerfile used for building a new container encoded in base64 (optional). When provided, the attribute `containerImage` must be omitted.        |
| `condaFile`                         | Conda environment file encoded as base64 string (deprecated, use `packages` instead).                                                              |
| `containerPlatform`                 | Target container architecture of the built container, e.g., `linux/amd64` (optional). Currently only supporting amd64 and arm64.                     |
| `format`                            | Format of the built container. Options: `docker`, `sif` (Singularity). Default: `docker`.                                                          |
| `buildRepository`                   | Container repository where container builds should be pushed, e.g., `docker.io/user/my-image` (optional).                                            |
| `cacheRepository`                   | Container repository used to cache build layers `docker.io/user/my-cache` (optional).                                                              |
| `buildTemplate`                     | The build template to use for container builds. Supported values: `conda/micromamba:v1` (single-stage build using Micromamba 1.x), `conda/pixi:v1` (multi-stage build using Pixi), `conda/pixi:v1-fast` (multi-stage build using Pixi that splits the Conda environment into multiple image layers, Docker only, see [Layered Conda builds](#layered-conda-builds)), `conda/pixi:v1-lock` (multi-stage build using Pixi that installs the environment from a Pixi lock file provided as `packages.environment` or as remote URL in `packages.entries`, without re-solving it), `conda/micromamba:v2` (multi-stage build using Micromamba 2.x), `conda/micromamba:v2-fast` (multi-stage build using Micromamba 2.x that splits the Conda environment into multiple image layers, Docker only, see [Layered Conda builds](#layered-conda-builds)), `cran/installr:v1` (CRAN packages). The multi-stage templates produce smaller images by excluding the package manager from the final stage (Singularity still uses a single-stage build with `conda/pixi:v1` and `conda/micromamba:v2`). Default: `conda/micromamba:v2` for `CONDA` packages, `cran/installr:v1` for `CRAN` packages. The template determines which build options are used, see [Package build options](#package-build-options). |
| `buildCompression.mode`             | Compression applied to the layers of the built image. Options: `gzip`, `estargz`, `zstd` (optional).                                                |
| `buildCompression.level`            | Compression level (optional).                                                                                                                      |
| `buildCompression.force`            | Force recompression of layers that are already compressed (optional).                                                                              |
| `timestamp`                         | Request submission timestamp using ISO-8601.                                                                                                        |
| `fingerprint`                       | Request unique fingerprint.                                                                                                                        |
| `freeze`                            | Freeze requires buildRepository to push the build container to a user-defined repository. This provides the container URL from the user-defined repository, not the Wave generated URL. This URL won't change.                                                             |
| `mirror`                            | Mirror the `containerImage` to the `buildRepository` instead of building a container (optional). Default: `false`.                                |
| `soci`                              | Attach a SOCI index (index manifest v2) to the container, so hosts running the SOCI snapshotter load it lazily (optional). Default: `false`. See [SOCI lazy loading](./features/soci.mdx). |
| `dryRun`                            | Return the container token and target image name without building or pushing a container (optional). Default: `false`.                            |
| `scanMode`                          | Security scan mode. Options: `none` (no scan), `async` (scan after the build completes), `required` (the container request is only complete once the scan completes) (optional). |
| `scanLevels`                        | Vulnerability levels allowed in the container, e.g., `['LOW', 'MEDIUM']`. Options: `LOW`, `MEDIUM`, `HIGH`, `CRITICAL`. When empty, no vulnerabilities are allowed (optional). |
| `towerEndpoint`                     | Seqera Platform service endpoint from where container registry credentials are retrieved (optional). Default `https://api.cloud.seqera.io`.                       |
| `towerAccessToken`                  | Access token of the user account granting access to the Seqera Platform service specified via `towerEndpoint` (optional).                      |
| `towerRefreshToken`                 | Refresh token used to renew `towerAccessToken` when it expires (optional).                                                                       |
| `towerWorkspaceId`                  | ID of the Seqera Platform workspace from where the container registry credentials are retrieved (optional). When omitted the personal workspace is used. |
| `visibility`                        | `public` or `private` (optional, default `public`). A `private` record is readable only with a Seqera Platform token for the workspace that owns it, and its build and scan ids are scoped to that workspace. `private` is honoured for any authenticated request whose build does not target the community repository, the personal workspace included. An anonymous request, or one building to the community repository, stays public. Visibility cannot be changed once the record exists. See [Visibility rejections](#visibility-rejections). |
| `packages`                          | Conda or CRAN packages to include in the container. See [Packages attributes](#packages-attributes).                                             |
| `nameStrategy`                      | The name strategy to be used to create the name of the container built by Wave. Options: `none`, `tagPrefix`, `imageSuffix`.                       |

##### Packages attributes

The following attributes are nested in the `packages` object.

| Attribute             | Description                                                                                                                                  |
| --------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| `packages.type`        | The type of package builder. Options: `CONDA`, `CRAN`.                                                                                       |
| `packages.environment` | The package environment file encoded as a base64 string, e.g., a Conda `environment.yml` file. With the `conda/pixi:v1-lock` template, a Pixi `pixi.lock` file. Cannot be used with `packages.entries`.      |
| `packages.entries`     | List of package names, e.g., `['bioconda::samtools=1.17', 'conda-forge::jq']`, or a single lock file URL: a Conda lock file with the `conda/micromamba` templates, a Pixi `pixi.lock` file with `conda/pixi:v1-lock`. Cannot be used with `packages.environment`.                 |
| `packages.channels`    | List of Conda channels or CRAN repositories used to download packages.                                                                     |
| `packages.condaOpts`   | Micromamba build options. See [Package build options](#package-build-options).                                                             |
| `packages.pixiOpts`    | Pixi build options. See [Package build options](#package-build-options).                                                                  |
| `packages.cranOpts`    | CRAN build options. See [Package build options](#package-build-options).                                                                   |

##### Package build options

Each build template reads its options from one object in `packages`. Options set in the other objects are ignored.

| Build template                                                         | Options object        |
| ---------------------------------------------------------------------- | --------------------- |
| `conda/micromamba:v1`, `conda/micromamba:v2`, `conda/micromamba:v2-fast` | `packages.condaOpts` |
| `conda/pixi:v1`, `conda/pixi:v1-fast`, `conda/pixi:v1-lock`            | `packages.pixiOpts`  |
| `cran/installr:v1`                                                     | `packages.cranOpts`  |

| Attribute                         | Description                                                                                                                                                         |
| --------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `packages.condaOpts.mambaImage`   | Micromamba image used to build the container. Default: `mambaorg/micromamba:1.5.10-noble` for `conda/micromamba:v1`, `mambaorg/micromamba:2-amazon2023` for the `conda/micromamba:v2` templates. |
| `packages.condaOpts.basePackages` | Space-separated list of Conda packages installed in addition to the requested ones, e.g., `conda-forge::procps-ng conda-forge::gzip`. Default: `conda-forge::procps-ng`. |
| `packages.condaOpts.baseImage`    | Base image of the final stage of the `conda/micromamba:v2` templates. Default: `ubuntu:24.04`. Has no effect on Singularity builds.                                 |
| `packages.condaOpts.commands`     | Lines appended verbatim to the end of the generated build file, e.g., `['RUN echo hello']` for Docker builds. For Singularity builds, they are added to the `%post` section, e.g., `['echo hello']`.                                                                                     |
| `packages.pixiOpts.pixiImage`     | Pixi image used to build the container. Default: `public.cr.seqera.io/wave/pixi:0.61.0-noble`, or `public.cr.seqera.io/wave/pixi:0.81.0-noble` for `conda/pixi:v1-lock`.                                                                      |
| `packages.pixiOpts.basePackages`  | Space-separated list of Conda packages installed in addition to the requested ones, e.g., `conda-forge::procps-ng conda-forge::gzip`. Default: `conda-forge::procps-ng`. |
| `packages.pixiOpts.baseImage`     | Base image of the final stage. Must provide `/bin/bash`. Default: `ubuntu:24.04`. Has no effect on Singularity builds.                                              |
| `packages.pixiOpts.commands`      | Lines appended verbatim to the end of the generated build file, e.g., `['RUN echo hello']` for Docker builds. For Singularity builds, they are added to the `%post` section, e.g., `['echo hello']`.                                                                                     |
| `packages.cranOpts.rImage`        | R image used to build the container. Default: `rocker/r-ver:4.4.1`.                                                                                                 |
| `packages.cranOpts.basePackages`  | Space-separated list of system packages installed with `apt-get` in addition to the requested ones. Default: `littler r-cran-docopt`.                                             |
| `packages.cranOpts.commands`      | Lines appended verbatim to the end of the generated build file, e.g., `['RUN echo hello']` for Docker builds. For Singularity builds, they are added to the `%post` section, e.g., `['echo hello']`.                                                                                     |

Setting `basePackages` replaces the default list. To keep the default packages, include them in your list, e.g., `conda-forge::procps-ng conda-forge::gzip`.

#### Response

```json
{
    containerToken: string,
    targetImage: string,
    expiration: string,
    buildId: string,
    cached: boolean
}
```

**Container token response attributes**

| Attribute        | Description                                                                              |
| ---------------- | ---------------------------------------------------------------------------------------- |
| `containerToken` | The unique token identifying the Wave container request, e.g., `0123456789`.               |
| `targetImage`    | The Wave container image name, e.g., `wave.seqera.io/wt/0123456789/library/ubuntu:latest`. With `soci: true`, a freeze or mirror request returns the SOCI-enabled `<tag>-soci` image once it exists, otherwise the original tag. |
| `expiration`     | The expiration timestamp of the Wave container using ISO-8601 format.                    |
| `cached`         | Indicates if the requested image is built or in progress.                                |

#### Examples

- Create Docker image with Conda packages:

    **Request:**

    ```shell
    curl --location 'http://localhost:9090/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "packages":{
            "type": "CONDA",
            "entries": ["salmon", "bwa"],
            "channels": ["conda-forge", "bioconda"]
        }
    }'
    ```

    **Response**

    ```json
    {
        "containerToken":"732b73aa17c8",
        "targetImage":"0625dce899da.ngrok.app/wt/732b73aa17c8/hrma017/dev:salmon_bwa--5e49881e6ad74121",
        "expiration":"2024-04-09T21:19:01.715321Z",
        "buildId":"5e49881e6ad74121_1",
        "cached":false,
        "freeze":false
    }
    ```

- Create Singularity image with Conda packages:

    **Request**

    ```shell
    curl --location 'http://localhost:9090/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "format": "sif",
        "containerPlatform": "arm64",
        "packages":{
            "type": "CONDA",
            "entries": ["salmon"],
            "channels": ["conda-forge", "bioconda"]
        },
        "freeze": true,
        "buildRepository": <CONTAINER_REPOSITORY>,
        "towerAccessToken":<YOUR_SEQERA_PLATFORM_TOWER_TOKEN>,
        "towerEndpoint": "http://localhost:8008/api"
    }'
    ```

    **Response**

    ```json
    {
        "targetImage":"oras://<CONTAINER_REPOSITORY>:salmon--6c084f2e43f86a78",
        "buildId":"6c084f2e43f86a78_1",
        "cached":false,
        "freeze":true
    }
    ```

    :::note
    To create Singularity images with the freeze feature, you must add your container registry credentials in Seqera Platform.
    :::

- Create Docker image with CRAN packages:

    **Request**

    ```shell
    curl --location 'http://localhost:9090/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "packages":{
            "type": "CRAN",
            "entries": ["dplyr", "ggplot2"],
            "channels": ["cran"],
            "cranOpts": {
                "rImage": "rocker/r-ver:4.4.1",
                "basePackages": "littler r-cran-docopt"
            }
        }
    }'
    ```

    **Response**

    ```json
    {
        "requestId": "22d3c6c1cb06",
        "containerToken": "22d3c6c1cb06",
        "targetImage": "wave.seqera.io/wt/22d3c6c1cb06/wave/build:49b26ca0c3a07b1b",
        "expiration": "2025-11-09T02:50:23.254497148Z",
        "containerImage": "private.cr.seqera.io/wave/build:49b26ca0c3a07b1b",
        "buildId": "bd-49b26ca0c3a07b1b_1",
        "cached": false,
        "freeze": false,
        "mirror": false,
        "scanId": "sc-a6acedfe6969f4bf_1"
    }
    ```

- Create Singularity image with CRAN packages:

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "format": "sif",
        "containerPlatform": "linux/amd64",
        "packages":{
            "type": "CRAN",
            "entries": ["tidyverse", "data.table"],
            "channels": ["cran"],
            "cranOpts": {
                "rImage": "rocker/r-ver:4.4.1",
                "basePackages": "build-essential"
            }
        },
        "freeze": true,
        "buildRepository": "<CONTAINER_REPOSITORY>", # hrma017/test
        "towerAccessToken": "<TOKEN>"
    }'
    ```

    **Response**

    ```json
    {
        "requestId": "6706d70da258",
        "targetImage": "oras://hrma017/test:a4fd48144607aaa7",
        "containerImage": "oras://hrma017/test:a4fd48144607aaa7",
        "buildId": "bd-a4fd48144607aaa7_1",
        "freeze": true,
        "mirror": false,
        "succeeded": true
    }
    ```

### GET `/v1alpha1/builds/{buildId}/status`

Get status of build against `buildId` passed as path variable

#### Response

```json
{
    "requestId": "6706d70da258",
    "targetImage": "oras://hrma017/test:a4fd48144607aaa7",
    "containerImage": "oras://hrma017/test:a4fd48144607aaa7",
    "buildId": "bd-a4fd48144607aaa7_1",
    "freeze": true,
    "mirror": false,
    "succeeded": true
}
```

- Create Docker image from a Pixi lock file with the Pixi v1-lock template (multi-stage build):

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerPlatform": "linux/amd64",
        "format": "docker",
        "buildTemplate": "conda/pixi:v1-lock",
        "packages":{
            "type": "CONDA",
            "environment": "'"$(base64 < pixi.lock | tr -d '\n')"'"
        }
    }'
    ```

    To build from a remote lock file, replace `environment` with `"entries": ["https://example.com/pixi.lock"]`.

- Create Docker image with Pixi v1 template (multi-stage build):

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerPlatform": "linux/amd64",
        "format": "docker",
        "buildTemplate": "conda/pixi:v1",
        "packages":{
            "type": "CONDA",
            "entries": ["numpy", "pandas", "scikit-learn"],
            "channels": ["conda-forge"],
            "pixiOpts": {
                "pixiImage": "ghcr.io/prefix-dev/pixi:0.59.0-noble",
                "basePackages": "conda-forge::procps-ng",
                "baseImage": "ubuntu:24.04",
                "commands": []
            }
        }
    }'
    ```

    **Response**

    ```json
    {
        "requestId":"bf31a6445b41",
        "containerToken":"bf31a6445b41",
        "targetImage":"https://wave.seqera.io/wt/bf31a6445b41/hrma017/dev:numpy_pandas_scikit-learn--ad24e45802adb349",
        "expiration":"2025-12-02T11:47:55.908498Z",
        "containerImage":"hrma017/dev:numpy_pandas_scikit-learn--ad24e45802adb349",
        "buildId":"bd-ad24e45802adb349_1",
        "cached":false,
        "freeze":false,
        "mirror":false,
        "scanId":"sc-98fd615516bd93d6_1"
    }
    ```

- Create Docker image with Micromamba v2 template (multi-stage build):

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerPlatform": "linux/amd64",
        "format": "docker",
        "buildTemplate": "conda/micromamba:v2",
        "packages":{
            "type": "CONDA",
            "entries": ["bwa=0.7.15", "salmon=1.10.0", "samtools=1.17"],
            "channels": ["conda-forge", "bioconda"],
            "condaOpts": {
                "mambaImage": "mambaorg/micromamba:2-amazon2023",
                "basePackages": "conda-forge::procps-ng",
                "baseImage": "ubuntu:24.04",
                "commands": []
            }
        }
    }'
    ```

    **Response**

    ```json
    {
        "requestId":"248eefc1fc14",
        "containerToken":"248eefc1fc14",
        "targetImage":"wave.local/wt/248eefc1fc14/hrma017/dev:bwa-0.7.15_salmon-1.10.0_samtools-1.17--40730eb5c2c3dc6e",
        "expiration":"2025-12-02T12:14:59.672505Z",
        "containerImage":"hrma017/dev:bwa-0.7.15_salmon-1.10.0_samtools-1.17--40730eb5c2c3dc6e",
        "buildId":"bd-40730eb5c2c3dc6e_1",
        "cached":false,
        "freeze":false,
        "mirror":false,
        "scanId":"sc-f36486d1a7e3053a_1"
    }
    ```

- Create Docker image with `conda/micromamba:v2-fast` template (layered multi-stage build):

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerPlatform": "linux/amd64",
        "format": "docker",
        "buildTemplate": "conda/micromamba:v2-fast",
        "packages":{
            "type": "CONDA",
            "entries": ["gatk4=4.6.2.0", "gcnvkernel=0.9"],
            "channels": ["conda-forge", "bioconda"],
            "condaOpts": {
                "mambaImage": "mambaorg/micromamba:2-amazon2023",
                "basePackages": "conda-forge::procps-ng",
                "baseImage": "ubuntu:24.04",
                "commands": []
            }
        }
    }'
    ```

    **Response**

    ```json
    {
        "requestId":"5c1e0a7d93b4",
        "containerToken":"5c1e0a7d93b4",
        "targetImage":"wave.seqera.io/wt/5c1e0a7d93b4/hrma017/dev:gatk4-4.6.2.0_gcnvkernel-0.9--8d2f6b1c4e9a7035",
        "expiration":"2026-09-30T12:31:08.117264Z",
        "containerImage":"hrma017/dev:gatk4-4.6.2.0_gcnvkernel-0.9--8d2f6b1c4e9a7035",
        "buildId":"bd-8d2f6b1c4e9a7035_1",
        "cached":false,
        "freeze":false,
        "mirror":false,
        "scanId":"sc-3a9e5f0b7c21d864_1"
    }
    ```

- Create Singularity image with Pixi v1 template (single-stage build):

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerPlatform": "linux/amd64",
        "format": "sif",
        "buildTemplate": "conda/pixi:v1",
        "packages":{
            "type": "CONDA",
            "entries": ["numpy", "pandas", "scikit-learn"],
            "channels": ["conda-forge"],
            "pixiOpts": {
                "pixiImage": "ghcr.io/prefix-dev/pixi:0.59.0-noble",
                "basePackages": "conda-forge::procps-ng",
                "baseImage": "ubuntu:24.04",
                "commands": []
            }
        },
        "freeze": true,
        "buildRepository": "<CONTAINER_REPOSITORY>", # hrma017/test
        "towerAccessToken": "<TOKEN>"
    }'
    ```

    **Response**

    ```json
    {
        "requestId":"7159b38c6c04",
        "targetImage":"oras://hrma017/test:numpy_pandas_scikit-learn--717309e30359606f",
        "containerImage":"oras://hrma017/test:numpy_pandas_scikit-learn--717309e30359606f",
        "buildId":"bd-717309e30359606f_1",
        "cached":false,
        "freeze":true,
        "mirror":false
    }
    ```

- Create Singularity image with Micromamba v2 template (single-stage build):

    **Request**

    ```shell
    curl --location 'https://wave.seqera.io/v1alpha2/container' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerPlatform": "linux/amd64",
        "format": "sif",
        "buildTemplate": "conda/micromamba:v2",
        "packages":{
            "type": "CONDA",
            "entries": ["bwa=0.7.15", "salmon=1.10.0", "samtools=1.17"],
            "channels": ["conda-forge", "bioconda"],
            "condaOpts": {
                "mambaImage": "mambaorg/micromamba:2-amazon2023",
                "basePackages": "conda-forge::procps-ng",
                "baseImage": "ubuntu:24.04",
                "commands": []
            }
        },
        "freeze": true,
        "buildRepository": "<CONTAINER_REPOSITORY>", # hrma017/test
        "towerAccessToken": "<TOKEN>"
    }'
    ```

    **Response**

    ```json
    {
        "requestId":"b93c35abca4e",
        "targetImage":"oras://hrma017/test:bwa-0.7.15_salmon-1.10.0_samtools-1.17--e85b5c89438aa3ff",
        "containerImage":"oras://hrma017/test:bwa-0.7.15_salmon-1.10.0_samtools-1.17--e85b5c89438aa3ff",
        "buildId":"bd-e85b5c89438aa3ff_1",
        "cached":false,
        "freeze":true,
        "mirror":false
    }
    ```

:::note
Multi-stage build templates (`conda/pixi:v1`, `conda/pixi:v1-fast`, `conda/pixi:v1-lock`, `conda/micromamba:v2`, and `conda/micromamba:v2-fast`) create optimized Docker container images by separating the build environment from the final runtime environment. This results in smaller container images that only contain the installed packages and runtime dependencies, without the build tools.
:::

:::important
**Singularity builds use single-stage**

When building Singularity images (`format: "sif"`) with the `conda/pixi:v1`, `conda/pixi:v1-lock`, or `conda/micromamba:v2` build templates, single-stage builds are used. Singularity's proot-based builder cannot preserve file permissions when transferring files across stages, so the conda/pixi environment is installed directly in a single stage using the mamba/pixi image as the base.

As a result, the `baseImage` option has no effect on Singularity builds. It only applies to Docker builds. The multi-stage image size optimization is also not available for Singularity.
:::

#### Layered Conda builds

The `conda/micromamba:v2-fast` and `conda/pixi:v1-fast` templates install the Conda environment with the same steps as `conda/micromamba:v2` and `conda/pixi:v1` respectively, then split it into multiple image layers instead of shipping it as one large layer. Use it when a registry, proxy, or CDN cache rejects or doesn't cache layers larger than 512 MB, or to let container runtimes download and unpack the environment in parallel.

The environment is split by Conda package:

- Each package of 50 MB or more gets its own layer. A package larger than 500 MB is split across several layers.
- Smaller packages are grouped together into shared layers.
- Every layer holds at most 500 MB of files before compression, so compressed layers stay under 512 MB. The only exceptions are a single file larger than 500 MB and layers merged when the environment needs more than 32 layers, as described below.
- A single file larger than 500 MB can't be split. It gets a layer to itself, the build log shows a `WARN oversized file` line, and the build continues.

The image has one layer for each Conda layer the environment needs, up to 32. If an environment needs more than 32 layers, the smallest layers are merged and the build log shows a `WARN slots exceeded` line. A merged layer can exceed 500 MB, in which case the build log also shows a `WARN merged layer` line.

The build log shows the layer plan between the `>> CONDA_LAYERS_START` and `<< CONDA_LAYERS_END` markers, with one row per layer listing its size, file count, and packages. The layer plan is printed by the install step, so it's missing from the log when the build reuses that step from the build cache. The Conda lock file is printed before the layer plan and is extracted as for `conda/micromamba:v2` and `conda/pixi:v1`.

The container content is the same as `conda/micromamba:v2` produces for the same environment, except that the unused package cache (`/opt/conda/pkgs`) is dropped, which also makes the image smaller. The template supports the same inputs as `conda/micromamba:v2`: Conda packages, Conda environment files, Conda lock file URLs, and the `condaOpts` options. Custom `commands` run after the Conda layers and add their own layers.

The `conda/pixi:v1-fast` container content is the same as `conda/pixi:v1` produces for the same environment, and the Pixi package cache is never part of the image. The template supports the same inputs as `conda/pixi:v1`: Conda packages, Conda environment files, and the `pixiOpts` options. Conda lock file URLs are not supported.

:::important
`conda/micromamba:v2-fast` and `conda/pixi:v1-fast` build Docker images only. Singularity requests (`format: "sif"`) are rejected with HTTP 400 and the message `Build template '<template>' does not support Singularity format`.
:::

## Reading records: `/v1`

The `/v1` routes supersede the `/v1alpha1` and `/v1alpha2` reads and apply the record access
check. The older routes still work and answer with a `Deprecation: true` header and a `Link` header
naming `/v1` as their successor.

A public record is served to anyone. A private one needs a Seqera Platform token for the workspace
that owns it, sent as `Authorization: Bearer <token>`. A browser session does not authenticate
these routes: the view pages serve their own artifact links from `/view` instead.

| Route | Returns |
| --- | --- |
| GET `/v1/builds/{buildId}` | the build record |
| GET `/v1/builds/{buildId}/status` | the build status |
| GET `/v1/builds/{buildId}/logs` | the build logs |
| GET `/v1/builds/{buildId}/condalock` | the Conda lock file |
| GET `/v1/mirrors/{mirrorId}` | the mirror record |
| GET `/v1/mirrors/{mirrorId}/logs` | the mirror logs |
| GET `/v1/scans/{scanId}` | the scan record |
| GET `/v1/scans/{scanId}/spdx` | the SPDX bill of materials |
| GET `/v1/scans/{scanId}/logs` | the scan logs |
| GET `/v1/container/{requestId}` | the container request record |
| GET `/v1/container/{requestId}/status` | the container request status |

**Status codes**

| Code | Meaning |
| --- | --- |
| 200 | the record is public, or the token may read it |
| 401 | the record is private and no usable token was presented |
| 403 | the token is valid, but the caller is not in the owning workspace |
| 404 | no record with that id |
| 503 | the owning Seqera Platform could not be reached, so access could not be decided |

A caller may send `X-Tower-Endpoint` naming the Seqera Platform its token belongs to. When it is
sent and does not match the record's owner, Wave answers 401 without forwarding the token.

#### Examples

```shell
% curl --location 'http://localhost:9090/v1/builds/6c084f2e43f86a78_1'

% curl --location 'http://localhost:9090/v1/builds/6c084f2e43f86a78_1' \
    --header 'Authorization: Bearer <PLATFORM TOKEN>'
```

### GET `/v1alpha1/builds/{buildId}/status`

Provides status of build against buildId passed as path variable

#### Response

```json
{
    id: string,
    status: string,
    startTime: string,
    duration: string,
    succeeded: boolean
}
```

:::note
Status can only be `PENDING` or `COMPLETED`.
:::

#### Examples

```shell
% curl --location 'http://localhost:9090/v1alpha1/builds/6c084f2e43f86a78_1/status'
{
    "id":"6c084f2e43f86a78_1",
    "status":"COMPLETED",
    "startTime":"2024-04-09T20:31:35.355423Z",
    "duration":123.914989000,
    "succeeded":true
}
```

### GET `/v1alpha1/builds/{buildId}/logs`

Supply logs corresponding to the specified buildId within the API request.

#### Response

```text
string
```

#### Examples

```shell
% curl --location 'http://localhost:9090/v1alpha1/builds/<BUILD_ID>/logs'
INFO[0001] Retrieving image manifest alpine:latest
INFO[0001] Retrieving image alpine:latest from registry index.docker.io
INFO[0002] Retrieving image manifest alpine:latest
INFO[0002] Returning cached image manifest
INFO[0002] Built cross stage deps: map[]
INFO[0002] Retrieving image manifest alpine:latest
INFO[0002] Returning cached image manifest
INFO[0002] Retrieving image manifest alpine:latest
INFO[0002] Returning cached image manifest
INFO[0002] Executing 0 build triggers
INFO[0002] Building stage 'alpine:latest' [idx: '0', base-idx: '-1']
INFO[0002] Skipping unpacking as no commands require it.
INFO[0002] Pushing image to <REPO>/<IMAGE>
INFO[0005] Pushed index.docker.io/<REPO>/<IMAGE>
```

### GET `/service-info`

Get basic information about the service status.

#### Response

```json
{
    serviceInfo: {
        version: string,
        commitId: string
    }
}
```

### POST `/v1alpha1/inspect`

Returns the metadata about provided container image

#### Request

```json
{
    containerImage: string,
    towerAccessToken: string,
    towerEndpoint: string,
    towerWorkspaceId: string
}
```

**Container inspect request attributes**

| Attribute                           | Description                                                                                                                                                 |
| ----------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `containerImage`                    | Name of the container to be inspected, e.g., `docker.io/library/ubuntu:latest`. Images on Wave's own build, cache and public registries are refused with HTTP 400, other than images of the public repository, and so are images on a registry in `wave.proxy.deny-registries`.                                                                               |
| `towerEndpoint`                     | Seqera Platform service endpoint from where container registry credentials are retrieved (optional). Default `https://api.cloud.seqera.io`.             |
| `towerAccessToken`                  | Access token of the user account granting the access to the Seqera Platform service specified via `towerEndpoint` (optional).                               |
| `towerWorkspaceId`                  | ID of the Seqera Platform workspace from where the container registry credentials are retrieved (optional). When omitted the personal workspace is used.|

#### Response

```json
{
    container: {
        registry: string,
        hostName: string,
        imageName: string,
        reference: string,
        digest: string,
        config: {
            architecture: string,
            config: {
                attachStdin: boolean,
                attachStdout: boolean,
                attachStderr: boolean,
                tty: boolean,
                env: string[],
                cmd: string[],
                image: string
            },
            container: string,
            created: string,
            rootfs: {
                type: string,
                diff_ids: string[]
            }
        },
        manifest: {
            schemaVersion: integer,
            mediaType: string,
            config: {
                mediaType: string,
                digest: string,
                size: integer
            },
            layers: [
                {
                    mediaType: string,
                    digest: string,
                    size: integer
                }
            ]
        },
        v1: boolean,
        v2: boolean,
        oci: boolean
    }
}
```

:::note
You can find the explanation of the response attributes (here)[https://github.com/opencontainers/image-spec/blob/main/spec.md]
:::

#### Examples

- API call

    **Request**

    ```shell
    curl --location 'http://localhost:9090/v1alpha1/inspect' \
    --header 'Content-Type: application/json' \
    --data '{
        "containerImage": "docker.io/<REPO>/<IMAGE>",
        "towerAccessToken": "<TOWER_TOKEN>",
        "towerEndpoint": "http://localhost:8000/api"
    }'
    ```

    **Response**

    ```json
    {
        "container": {
            "registry": "docker.io",
            "hostName": "https://registry-1.docker.io",
            "imageName": "<WAVE_TOKEN>/<REPO>/<IMAGE>",
            "reference": "9b80535d04eceefd",
            "digest": "sha256:1fcabdb850dc7c46646b3796fca01aca5721330252b586058e0d326705374dd5",
            "config": {
                "architecture": "amd64",
                "config": {
                    "env": [
                        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                    ],
                    "cmd": [
                        "/bin/sh"
                    ],
                    "image": "sha256:9a5ce069f40cfe0f2270eafbff0a0f2fa08f1add73571af9f78209e96bb8a5e9"
                },
                "container": "4189cbc534955765760c227f328ec1cdd52e8550681c2bf9f8f990b27b644f9c",
                "created": "2024-04-19T14:38:17.047396956Z",
                "rootfs": {
                    "type": "layers",
                    "diff_ids": [
                        "sha256:d4fc045c9e3a848011de66f34b81f052d4f2c15a17bb196d637e526349601820"
                    ]
                }
            },
            "manifest": {
                "schemaVersion": 2,
                "mediaType": "application/vnd.docker.distribution.manifest.v2+json",
                "config": {
                    "mediaType": "application/vnd.docker.container.image.v1+json",
                    "digest": "sha256:639823e18eb8b62cf43e92bac114ae35c03c07449e4ee5c10f8ebf8d033877d6",
                    "size": 774
                },
                "layers": [
                    {
                        "mediaType": "application/vnd.docker.image.rootfs.diff.tar.gzip",
                        "digest": "sha256:4abcf20661432fb2d719aaf90656f55c287f8ca915dc1c92ec14ff61e67fbaf8",
                        "size": 3408729
                    }
                ]
            },
            "v1": false,
            "v2": true,
            "oci": false
        }
    }
    ```

## Metrics API

These APIs provide usage (builds and pulls) metrics of Wave for a specific date and/or a organization.
They require basic authentication (i.e., a username and password).

All Metrics API endpoints use these query parameters:

| Name | Description                                                           | sample Value |
|------|-----------------------------------------------------------------------|--------------|
| date | Format: `yyyy-mm-dd`, The date of the required metrics.               | 2024-04-08   |
| org  | Domain of the organization used in emails, e.g., `org=seqera.io`      | seqera.io    |

### GET `/v1alpha2/metrics/builds`

Get the builds performed by Wave.

#### Response

```json
{
    metric: "builds",
    count: integer,
    orgs: {
        String: integer,
        String: integer,
        ...
    }
}
```

#### Examples

    **Requests**

    ```shell
    curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/builds"
    {
        "metric": "builds",
        "count": 18,
        "orgs": {
            "seqera.io": 13,
            "gmail.com": 5
        }
    }
    ```

    ```shell
    curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/builds?date=2024-04-08&org=seqera.io"
    {"count":4}
    ```

    ```shell
    curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/builds?date=2024-04-08"
    {
        "metric": "builds",
        "count": 8,
        "orgs": {
            "gmail.com": 4,
            "seqera.io": 4
        }
    }
    ```

    ```shell
    curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/builds?org=seqera.io"
    {
        "metric": "builds",
        "count": 13,
        "orgs": {
            "seqera.io": 13
        }
    }
    ```

### GET `/v1alpha2/metrics/pulls`

Get the pulls performed through Wave.

#### Response

```json
{
    metric: "pulls",
    count: integer,
    orgs: {
        String: integer,
        String: integer,
        ...
    }
}
```

#### Examples

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/pulls"
{
    "metric": "pulls",
    "count": 11,
    "orgs": {
        "seqera.io": 7,
        "gmail.com": 4
    }
}
```

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/pulls?date=2024-04-08&org=seqera.io"
{"count":5}
```

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/pulls?date=2024-04-08"
{
    "metric": "pulls",
    "count": 4,
    "orgs": {
        "seqera.io": 1,
        "gmail.com": 3
    }
}
```

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/pulls?org=seqera.io"
{
    "metric": "pulls",
    "count": 7,
    "orgs": {
        "seqera.io": 7
    }
}
```

### GET `/v1alpha2/metrics/fusion/pulls`

Get the pulls of Fusion-based containers performed through Wave.

#### Response

```json
{
    metric: "fusion",
    count: integer,
    orgs: {
        String: integer,
        String: integer,
        ...
    }
}
```

#### Examples

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/fusion/pulls"
{
    "metric": "fusion",
    "count": 2,
    "orgs": {
        "seqera.io": 1,
        "gmail.com": 1
    }
}
```

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/fusion/pulls?date=2024-04-08&org=seqera.io"
{"count":2}
```

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/fusion/pulls?date=2024-04-08"
{
    "metric": "fusion",
    "count": 1,
    "orgs": {
        "gmail.com": 1
    }
}
```

```shell
curl -u foo:bar "http://localhost:9090/v1alpha2/metrics/fusion/pulls?org=seqera.io"
{
    "metric": "fusion",
    "count": 1,
    "orgs": {
        "seqera.io": 1
    }
}
```
