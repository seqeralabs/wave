---
title: Configure Wave
description: Prepare a self-hosted Wave deployment for production and configure optional features.
---

Prepare a self-hosted Wave deployment for production and add optional features such as email notifications and build caching. Complete the production checklist before you serve traffic.

:::info
See the [Configuration reference](reference.md) for the full list of configuration options for self-hosted Wave deployments.
:::

## Production checklist

A freshly installed Wave service boots and returns `200` on `/service-info`, but it is not yet production-ready. Complete this checklist after [verifying your installation](post-install.md) and before serving production traffic. For the underlying options, see the [Configuration reference](reference.md).

### Require authentication

By default Wave allows anonymous pulls. In production, require authentication so only paired Platform clients can request containers:

```yaml
wave:
  capabilities:
    anonymous-access: false
```

With anonymous access disabled, every request must carry a valid Platform-issued token.

For a regulated deployment that must also stop Wave from serving images directly, brokering registry credentials, or exposing its HTML pages, add `strict` to `MICRONAUT_ENVIRONMENTS` instead. That disables all four capability toggles at once. See [Capabilities](reference.md#capabilities).

### Terminate TLS

Wave does not terminate TLS itself. Front it with an ingress or load balancer that holds the certificate. For example, use an Application Load Balancer (ALB) with an AWS Certificate Manager (ACM) certificate that matches the Wave hostname, and a Route 53 alias record that points at the load balancer. Confirm `wave.server.url` uses the `https://` hostname clients reach.

:::note
Private CA and self-signed certificate handling is not yet documented. If your registries or Platform use a private CA, contact Seqera support.
:::

### Set rate limits

Wave rate-limits container pulls. Tune the limits for your expected load so anonymous or runaway clients cannot exhaust the service:

```yaml
rate-limit:
  pull:
    anonymous: 250/1h
    authenticated: 2000/1m
  timeout-errors:
    max-rate: 100/1m
```

:::warning
Rate limiting is active only when the `rate-limit` entry is present in the `MICRONAUT_ENVIRONMENTS` variable of your deployment. The install guides include it. Without it, `rate-limit.*` settings are silently ignored.
:::

For the full list of limits, see [Rate limits](reference.md#rate-limits) in the Configuration reference.

### Configure cleanup and retention

Builds and augmented images accumulate. Set cleanup and retention so storage stays bounded. See `wave.cleanup.*` in the [Configuration reference](reference.md). Also set a retention or lifecycle policy on your build and cache registries.

To bound the records Wave stores, turn on `wave.retention.enabled`. Wave then deletes container request records past the retention period their organization set in Seqera Platform. Records with no organization are never deleted, and build, mirror and scan records are never deleted. Deletion is permanent, so read [Data retention](reference.md#data-retention) before enabling it.

### Right-size resources

Reserve about 2 GB memory and 0.2 CPU per Wave instance, with limits of 4 GB and 1 CPU, matching the sizing in the install paths. Run multiple replicas behind the load balancer for availability.

Set `WAVE_JVM_OPTS` to match the container limit. The image defaults to an 850 MB heap regardless of the container limit. A 4 GB container leaves most of its memory unused until you override it. Setting the variable replaces the whole default option set rather than adding to it. Copy the defaults from `src/main/jib/launch.sh` and adjust `-Xmx`.

Size the build node pool and cap concurrency with `wave.job-manager.max-running-jobs` and a build-namespace `ResourceQuota`.

### Restrict build-pod egress

Build pods run user-supplied Dockerfiles. On a build-enabled deployment, apply a `NetworkPolicy` to the build namespace that limits egress to your registries and S3.

### Use dedicated build registries

:::warning
This is required when builds are enabled. Since version 1.48.0, Wave refuses any other image on the registry hosts of `wave.build.repo`, `wave.build.cache`, and `wave.build.public-repo`, and since 1.49.1 any push target on them that a request chooses. If other images share those hosts, move them or move Wave's repositories before you upgrade. See [Migrating to 1.48.0](../migrations/1-48-0.md) and [Migrating to 1.49.1](../migrations/1-49-1.md).
:::

The registry hosts of `wave.build.repo`, `wave.build.cache`, and `wave.build.public-repo` must hold only images Wave builds. Wave reads and writes images on these hosts with its own credentials, so it limits how requests can use them:

- A container, mirror, or inspect request, and the inspect page, can name an image on these hosts only if it's in the public repository, and never an image of a registry in `wave.proxy.deny-registries`. An image of the build repository can't be named: send the request that built it instead, which returns the existing image when it's already built. Listing the tags of the build and cache registries is refused.
- No request can build on an image of these hosts, other than an image of the public repository. This covers the base and mamba images of package builds, `containerIncludes`, `docker://` layer and build context locations, the source of a mirror, a frozen container image, and the images a container file reads (`FROM`, `COPY --from`, `RUN --mount=from=`). The `wave.build.condasplit-image` is exempt.
- No request can use a registry in `wave.proxy.deny-registries` in any of these places.
- A Docker build can't start from an image that has `ONBUILD` instructions, since they can read images the container file doesn't name. Wave reads the config of each `FROM` image before it launches a build, and refuses the request with a `400` error when it has `ONBUILD` instructions or can't be read.

- No request can choose a build repository, cache repository, or mirror target on these hosts, other than exactly one of Wave's own repositories.

The check covers the whole registry host, not only the build and cache repositories. A request that uses another image kept on the same host, for example a base image next to the build repository on the single Amazon ECR host of an AWS account and region, fails with a `400` error. Give the build and cache repositories a registry host of their own, such as the ECR of a separate AWS account, and keep other images on another registry. Registries that serve many accounts under one hostname, such as Docker Hub, Quay.io, `ghcr.io`, or an Artifact Registry location, can't hold Wave's repositories.

### Review security headers

Wave sends HTTP security headers by default: HTTP Strict Transport Security (HSTS), frame options, content-type options, referrer policy, permissions policy, and a content security policy. Review them against your environment and adjust the content security policy if you front Wave with additional origins. See [Security headers](reference.md#security-headers) in the Configuration reference.

## Email notifications

Wave sends email notifications for build-related events. Configure delivery through SMTP or Amazon Simple Email Service (SES).

### SMTP

Append `mail` to the `MICRONAUT_ENVIRONMENTS` value your install path already sets, then configure the SMTP settings in your Wave configuration:

```yaml
mail:
  from: "wave-notifications@your-domain.com"
  smtp:
    host: "smtp.your-provider.com"
    port: "587"
    user: "your-smtp-username"
    password: "your-smtp-password"
    auth: true
    starttls:
      enable: true
      required: true
    ssl:
      protocols: "TLSv1.2"
```

For every `mail.*` setting, see [Email configuration](reference.md#email-configuration).

### SES

In AWS environments, Wave integrates directly with SES using Identity and Access Management (IAM) authentication instead of SMTP credentials. Wave uses the AWS SDK to send emails through the SES API.

:::info[**Prerequisites**]

You need the following:

- SES configured in the same AWS region as your Wave deployment.
- An IAM role or user with `ses:SendEmail` and `ses:SendRawEmail` permissions.
- A verified sending domain or address for your `from` email address.
- SES out of sandbox mode if you send to unverified addresses.

:::

Append both `mail` and `aws-ses` to the `MICRONAUT_ENVIRONMENTS` value your install path already sets, then set the sender address in your Wave configuration:

```yaml
mail:
  from: "wave-notifications@your-domain.com"
```

Grant Wave the following IAM permissions:

```json
{
    "Version": "2012-10-17",
    "Statement": [
        {
            "Effect": "Allow",
            "Action": ["ses:SendEmail", "ses:SendRawEmail"],
            "Resource": "*"
        }
    ]
}
```

Wave uses SES in the AWS region where it runs. Verify your sending domain in the AWS SES console and set sending limits for your expected volume.

## Security scanning

Wave scans container builds for vulnerabilities. This feature requires the build service and additional scanning infrastructure.

:::info[**Prerequisites**]

You need the following:

- The Wave build service enabled (`wave.build.enabled: true`).
- Compute resources for scan jobs, which run on the build infrastructure.
- An S3 bucket path for scan reports.

:::

Enable scanning in your Wave configuration and set the report location:

```yaml
wave:
  build:
    enabled: true
  scan:
    enabled: true
    reports:
      path: "s3://<s3-bucket>/wave/scan-reports"
```

Wave runs scans with its bundled Trivy-based scanner image. Override the image with `wave.scan.image.name` if you mirror it to your own registry. For all scan options, see [Container scan process](reference.md#container-scan-process).

## Build layer cache

`wave.build.cache` takes either a container repository or an S3 path. [Enable Wave builds](aws-build.md) sets it to the ECR repository created there, which is the default choice on AWS. Add a [lifecycle policy](https://docs.aws.amazon.com/AmazonECR/latest/userguide/LifecyclePolicies.html) that expires untagged images to keep its storage bounded.

To use S3 as the BuildKit cache backend instead, point `wave.build.cache` at a bucket path:

```yaml
wave:
  build:
    cache: "s3://wave-cache-bucket/buildkit"
    cache-bucket-region: "us-east-1"     # Optional if AWS_REGION is set
    cache-bucket-upload-parallelism: 8   # Optional, controls parallel S3 uploads
```

S3 cache needs no static credentials. BuildKit reads and writes the cache from the build pods, with the AWS identity of their node or of the `wave-build-sa` service account, not the Wave pod's role. Give that identity `s3:PutObject`, `s3:GetObject`, `s3:DeleteObject`, `s3:ListBucket`, `s3:AbortMultipartUpload`, `s3:ListMultipartUploadParts`, and `s3:ListBucketMultipartUploads` on the cache path, through the node role or through an EKS Pod Identity association or IRSA role for `wave-build-sa`. For the full set of build cache settings, see [Container build process](reference.md#container-build-process).

## Client IP address resolution

Wave uses client IP addresses for rate limiting. By default, Wave reads the socket address, which clients cannot spoof.

For AWS ALB deployments, append `alb` to the `MICRONAUT_ENVIRONMENTS` value your install path already sets. The `alb` profile trusts the `X-Forwarded-For` header from the ALB to resolve the client IP.

:::warning
Enable the `alb` profile only when Wave runs behind a trusted ALB. If Wave is exposed directly to the internet, trusting `X-Forwarded-For` lets clients spoof their IP address and bypass rate limiting.
:::
