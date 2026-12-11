# Wave deployment

Kubernetes manifests of the Wave service in Seqera Cloud. ArgoCD deploys them: the `wave`
ApplicationSet and AppProject are in
[`seqeralabs/platform-deployment`](https://github.com/seqeralabs/platform-deployment) under
`argo-config/applicationset-wave.yaml`, and render `deployment/environments/<env>` from this
repository's `master`.

| Environment | Cluster | Namespace | Image | Sync |
|---|---|---|---|---|
| dev | tower-dev | `wave-dev` | newest master build, set by argocd-image-updater | automatic |
| stage | tower-stage | `wave-stage` | `newTag` in `environments/stage/kustomization.yaml` | automatic |
| prod | tower-prod | `wave-prod` | `newTag` in `environments/prod/kustomization.yaml` | manual |

A change merged to `master` under `deployment/` reaches dev and stage on the next ArgoCD refresh,
so treat it as a deployment.

## Layout

```
base/                      resources every environment shares
components/dedicated-redis stage and prod: Redis password, REDIS_URI and the redis-exporter
environments/<env>/        namespace, config.yml, secrets, ingress, HPA and per-env patches
```

- App resources in `base/` have no namespace. Each overlay's `NamespaceTransformer` sets
  `wave-<env>` in `unsetOnly` mode, which leaves the build resources in `wave-build`.
- The Wave config (`config.yml`) is the `wave-cfg` ConfigMap in `environments/<env>/configmap.yaml`,
  mounted at `/work/config.yml`.
- `WAVE_JVM_OPTS` reads `$(POD_NAME)`, which Kubernetes only expands for a variable defined earlier
  in the list. A kustomize patch moves the env entries it names to the front, so `POD_NAME` is
  declared in each `patch-deployment.yaml`, before `WAVE_JVM_OPTS`.

Render an environment with `kubectl kustomize deployment/environments/<env>`.

## Secrets

This repository is public: no credential belongs in it. Secrets live in AWS Secrets Manager and
reach the pod through the External Secrets Operator:

| Environment | Secrets Manager secret | Kubernetes Secret |
|---|---|---|
| dev | `/kubernetes/tower-dev/wave-backend` | `wave-secret` |
| stage | `/kubernetes/tower-stage/wave-stage/wave-backend` | `wave-secret` |
| stage | `/kubernetes/tower-stage/wave-stage-redis-secret` | `wave-redis-secret` |
| prod | `/kubernetes/tower-prod/wave-prod/wave-backend` | `wave-secret` |
| prod | `/kubernetes/tower-prod/wave-prod-redis-secret` | `wave-redis-secret` |

A secret config value is written in `config.yml` as a `${ENV_VAR}` placeholder, and the env var is
read from `wave-secret` with a `secretKeyRef`. To add one:

1. Add the key to the Secrets Manager secret of every environment that needs it.
2. Add the env var in `base/deployment.yaml` (all environments) or the environment's
   `patch-deployment.yaml`, and list the key in its `external-secret.yaml` comment.
3. Write the placeholder in `config.yml`. For a list setting such as `wave.denyPaths`, store the
   value comma-separated with no spaces: Micronaut splits it on the commas without trimming, so
   `a, b` yields the entry `" b"`.

A missing key keeps new pods in `CreateContainerConfigError` while the old ones keep serving. A key
added to Secrets Manager reaches `wave-secret` only on the next ExternalSecret refresh (`refreshInterval:
1h`), and dev and stage sync as soon as the change merges. So add the key first, then either wait for
the refresh or force it, and check the key is in the Secret before merging:

```bash
kubectl -n wave-<env> annotate externalsecret wave-secret force-sync="$(date +%s)" --overwrite
kubectl -n wave-<env> get secret wave-secret -o go-template='{{range $k, $v := .data}}{{$k}}{{"\n"}}{{end}}'
```

## Releasing

Stage and prod deploy the release image pinned in their `kustomization.yaml`. After a release, bump
`newTag` to `v<VERSION>` by hand in a pull request (release step 6 in `AGENTS.md`), then sync
`wave-prod` in ArgoCD once stage looks good.

## AWS access

The `wave-sa` and `wave-build-sa` service accounts get AWS access (ECR, S3, SSM) through EKS Pod
Identity associations to `WaveIAMRoleDev`, `WaveIAMRoleStage` and `WaveIAMRoleProd`, created in the
platform Terraform. The service accounts carry no role annotation.

## Pod autoscaling

The HPA scales on CPU and on the `http_server_requests` custom metric, served by the Prometheus
adapter of each cluster. Check the custom metrics with:

```bash
kubectl get --raw /apis/custom.metrics.k8s.io/v1beta1
```

## Smoke test

```bash
curl https://wave.dev-seqera.io/service-info
curl https://wave.stage-seqera.io/service-info
curl https://wave.seqera.io/service-info
```
