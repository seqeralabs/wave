---
title: Mirror Fusion
description: Serve the Fusion client from inside your network so tasks don't download it from fusionfs.seqera.io.
tags: [fusion, air-gapped, mirroring, wave]
---

When Nextflow runs a task with Fusion, Wave adds the Fusion client to the task container as an extra layer. Nextflow reads the layer's description from a release file on `fusionfs.seqera.io`, and the compute instance downloads the Fusion package that the release file points to. In a network that can't reach `fusionfs.seqera.io`, host a copy of the release files and packages on a server inside your network, and point Nextflow at the copy.

## How the files are downloaded

A release file is a small JSON document. Each entry in its `layers` list gives the `location` of a package, plus the digests and size Wave uses to build the image manifest. For example, `v2.6-amd64.json`:

```json
{
  "entrypoint": [ "/usr/bin/fusion" ],
  "env": [ "FUSION_CONFIG_PROFILE=nextflow", "FUSION_COMPACT_SYMLINKS=true", "FUSION_SHOW_GLOBAL_INFO=true", "FUSION_TRACER_ENABLED=true" ],
  "layers": [
    {
      "location": "https://fusionfs.seqera.io/releases/pkg/2/6/17/fusion-amd64.tar.gz",
      "gzipDigest": "sha256:9a8c45f3fe8c6f62a9a5c145f29409ab10750aff2a35e91055e838bee16911e0",
      "gzipSize": 84681550,
      "tarDigest": "sha256:e211c7ecb424ae976a220e9668395148342d7fc5d39b530a8060ddc2eb1ada14",
      "skipHashing": true
    }
  ]
}
```

Three hosts download from the mirror, and none of them send credentials:

| Host | Downloads | When |
| --- | --- | --- |
| Nextflow head job | Release file | At the start of the run, before Nextflow requests containers from Wave |
| Compute instances | Fusion packages | When the container runtime pulls a task image. Wave answers the request for the Fusion layer with a redirect to the package `location`. |
| Wave | Fusion packages | Only when Wave builds an image that includes Fusion, for example a [container freeze](../features/container-freezes.mdx). Wave Lite doesn't build images, so it never downloads from the mirror. |

Serve the files over HTTP or HTTPS without authentication, and restrict access by network instead. For example, an Amazon S3 bucket can allow reads only through your VPC endpoint. If the server uses a certificate from a private certificate authority, every host in the table must trust that authority.

:::note
With `wave.security.ssrf-protection.enabled` set to `true`, Wave 1.48.0 and later refuse to download a layer from a host that resolves to an internal address. Builds and freezes that include Fusion then fail if the mirror is on a private address. Pulls of augmented images still work, because the compute instance downloads the package. For the addresses the setting blocks, see [Migrating to 1.47.0](../migrations/1-47-0.md).
:::

## Release files

Each Fusion version has a release file for each CPU architecture, with and without [Fusion Snapshots](https://docs.seqera.io/fusion/guide/snapshots):

| Release file | Use |
| --- | --- |
| `v<version>-amd64.json` | x86_64 instances |
| `v<version>-arm64.json` | ARM instances |
| `v<version>-snap_amd64.json` | x86_64 instances with Fusion Snapshots |
| `v<version>-snap_arm64.json` | ARM instances with Fusion Snapshots |

`<version>` is either a minor version such as `2.6` or a patch release such as `2.6.17`. A minor version file always points to the latest patch release of that version, so its contents change when Fusion publishes a new patch. A patch release file never changes.

The snapshot release files list a second layer, the Fusion Snapshots package, which has its own version and download path. The script below mirrors every layer that a release file lists.

## Mirror the files

1.  Download the release files and packages, and rewrite the package locations to your server. Set `MIRROR` to the base URL your hosts use to reach the server, without a trailing slash. Set `VERSIONS` to the release files you want to serve. Remove the `snap_` variants if you don't use Fusion Snapshots, and the `arm64` variants if you don't run ARM instances. The script requires `curl` and `jq`.

    ```bash
    #!/usr/bin/env bash
    set -euo pipefail

    MIRROR=https://fusion.example.com
    VERSIONS="v2.6"
    VARIANTS="amd64 arm64 snap_amd64 snap_arm64"
    SOURCE=https://fusionfs.seqera.io

    for version in $VERSIONS; do
      for variant in $VARIANTS; do
        name="$version-$variant"
        curl -fsSL --create-dirs -o "releases/$name.json" "$SOURCE/releases/$name.json"
        for layer in $(jq -r '.layers[].location' "releases/$name.json"); do
          case "$layer" in
            "$SOURCE"/*) ;;
            *) echo "Unexpected layer location in $name.json: $layer" >&2; exit 1 ;;
          esac
          path=${layer#"$SOURCE"/}
          [ -f "$path" ] || curl -fsSL --create-dirs -o "$path" "$layer"
        done
        jq --arg src "$SOURCE" --arg dst "$MIRROR" \
          '.layers[].location |= (if startswith($src) then $dst + .[($src | length):] else . end)' \
          "releases/$name.json" > "releases/$name.json.tmp"
        mv "releases/$name.json.tmp" "releases/$name.json"
      done
    done
    ```

    The script writes the files under the current directory with the same paths they have on `fusionfs.seqera.io`, and skips packages it has already downloaded. Only the `location` values change. The packages are byte-for-byte copies, so the digests in the release files stay valid.

1.  Serve the files from `MIRROR` with their paths unchanged. For example, with an S3 bucket that serves `https://my-bucket.s3.us-east-1.amazonaws.com/fusion` as `MIRROR`:

    ```bash
    aws s3 sync . s3://my-bucket/fusion/
    ```

1.  Check that a release file points at your server, and that the package it names is reachable from a compute instance:

    ```bash
    curl -fsS https://fusion.example.com/releases/v2.6-amd64.json | jq -r '.layers[].location'
    curl -fsSI "$(curl -fsS https://fusion.example.com/releases/v2.6-amd64.json | jq -r '.layers[0].location')"
    ```

## Use the mirror in Nextflow

Set `fusion.containerConfigUrl` to the mirrored release file:

```groovy
wave.enabled = true
fusion.enabled = true
fusion.containerConfigUrl = 'https://fusion.example.com/releases/v2.6-amd64.json'
```

If you use Fusion Snapshots, point it at `v2.6-snap_amd64.json` instead.

Nextflow 26.04 and later replace `amd64` with `arm64` in the URL for tasks that run on ARM instances, so one setting covers both architectures as long as the server has both files. Earlier Nextflow versions use the URL unchanged, so point it at the release file for the architecture the compute environment runs.

Nextflow also reads the URL from the `FUSION_CONTAINER_CONFIG_URL` environment variable when `fusion.containerConfigUrl` is not set. The configuration setting takes precedence over the variable.

The URL replaces the Fusion version that Nextflow selects by default. When you upgrade Nextflow, check the Fusion version it expects in [Nextflow and Fusion version compatibility](https://docs.seqera.io/fusion/version-compatibility), and mirror that version if you don't have it.

### Seqera Platform

In Seqera Platform, add the setting to the **Nextflow config file** field of the compute environment, so every run on that compute environment uses the mirror.

Platform 26.2 and later also pass a Fusion version to the run through `FUSION_CONTAINER_CONFIG_URL`, from the **Fusion version** field of the launch form. Because `fusion.containerConfigUrl` takes precedence over the variable, the mirror overrides that field. The launch form still offers the versions Platform knows about, and the run records the version that was selected, not the version that ran. See [Fusion version](https://docs.seqera.io/platform-enterprise/launch/advanced#fusion-version).

## Update the mirror

When Fusion publishes a new release:

- If you serve a minor version file such as `v2.6-amd64.json`, run the script again with the same `VERSIONS`. It downloads the new packages and replaces the release files, and runs pick up the new release without a configuration change. Packages of earlier releases keep their paths, so you can remove them once no run uses them.
- If you pin a patch release such as `v2.6.17-amd64.json`, add the new release to `VERSIONS`, run the script, and update `fusion.containerConfigUrl`.

To move to a new minor version, add it to `VERSIONS`, run the script, and update `fusion.containerConfigUrl`.
