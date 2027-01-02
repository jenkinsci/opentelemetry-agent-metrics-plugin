Otel + Node exporter monitoring of agents
-------------------------------

This plugin integrates with the Opentelemetry Collector and Node exporter for monitoring of build agents.

It does this by deploying the Prometheus node exporter and Opentelemetry (Otel) Collector on job agents.
The Otel Collector will scrape the metrics from node exporter.

On the job page a link will be displayed to a Grafana dashboard displaying the metrics of any build agents for a given build.

![main-job-page](images/job-page.png)

![grafana-dashboard](images/grafana-dashboard.png)

![configuration](images/configuration.png)

Usage
=====

## Building the plugin

1. Clone the GitHub repository.
2. Import the Maven project into your favorite IDE (IntelliJ, Eclipse, etc.).
3. Build the plugin using the maven wrapper script (`./mvnw clean package verify`).
4. The plugin is created at `target/opentelemetry-agent-metrics.hpi`.

## Running the tests

* `./mvnw verify` runs the CI tier, as on ci.jenkins.io (Linux and Windows).
  It needs no Docker and no network beyond `localhost`:
  small Java stand-ins replace `otelcol-contrib`, `node_exporter` and `windows_exporter`.
* `./mvnw verify -Preal-binaries` runs only the tests tagged `real-binaries`, using the real `otelcol-contrib` and `node_exporter`:
  * The first run downloads the releases from GitHub into `~/.cache/onmonit-test-binaries`.
    Each release file is checked against the SHA-256 checksum list published with the release, also when it comes from the cache:
    a cached file that does not match is downloaded again, and a download that does not match fails the run.
    A cached checksum list is trusted if it is not empty; delete the directory to download everything again.
  * `PrometheusDashboardTest` needs Docker. Without Docker, and on Windows, it is skipped.
    It runs every query of `node-exporter-full-ci.json` against Prometheus for the finished build, as its dashboard link does
    (instant queries at the build's end, range queries over the build), and writes the results to `target/dashboard-coverage.txt`.
    Use `-Donmonit.test.prometheus.image=<image>` to choose the Prometheus image
    and `-Donmonit.test.prometheus.config=<path to prometheus.yml>` to choose its configuration.

## Installing the plugin

### Manual install

1. Copy the `hpi` file to your Jenkins build server and place it in the Jenkins plugin directory (usually `/var/lib/jenkins/plugins`).
2. Ensure that the plugin is owned by the `jenkins` user.
3. Restart Jenkins.

### Web UI install

1. Log into your Jenkins web UI.
2. On the left-hand side of the screen, click “Manage Jenkins”.
3. Click “Plugins”.
4. On the left-hand side of the screen, click “Advanced settings”.
5. Under “Deploy Plugin”, click “Choose File” and select the Otel monitoring plugin that you previously downloaded.
6. Click “Deploy”.
7. Check the “Restart Jenkins when installation is complete and no jobs are running” checkbox.
8. Wait for Jenkins to restart.

### Offline installation

Follow https://www.jenkins.io/doc/book/installing/offline/ on how to install this plugin in an offline Jenkins instance.

## First-time configuration instructions

1. Log into your Jenkins web UI.
2. On the left-hand side of the screen, click “Manage Jenkins”
3. Click “System”.
4. Scroll down to the “ONMonit” header.
5. Enter the URL of the Grafana dashboard which will display the agent metrics.
6. Optionally enter a URL from which the executables can be downloaded to the agents.
   cf [Setup the executable source](#Setup-the-executable-source)
7. Click “Save”.

### Configuration of OpenTelemetry destination

The onMonit step sends the agent metrics to the endpoint in the `OTEL_EXPORTER_OTLP_ENDPOINT` environment variable.
If it is unset or empty, onMonit uses the [OTLP spec](https://opentelemetry.io/docs/specs/otel/protocol/exporter/)
default `http://localhost:4317` (`http://localhost:4318` for the HTTP protocols) and prints a warning in the build log.

onMonit reads these OTLP exporter variables:

| Variable | Meaning |
|---|---|
| `OTEL_EXPORTER_OTLP_ENDPOINT` | Base URL of the OTLP receiver. |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc` (default), `http/protobuf` or `http/json`. gRPC uses the collector's `otlp` exporter, the HTTP protocols its `otlphttp` exporter. |
| `OTEL_EXPORTER_OTLP_HEADERS` | Headers to send, see below. |
| `OTEL_EXPORTER_OTLP_INSECURE` | `true` for a plaintext gRPC connection to an endpoint without `http://` or `https://` scheme, e.g. `collector:4317`. |

Each of them has a metrics-specific variant (`OTEL_EXPORTER_OTLP_METRICS_ENDPOINT`, `OTEL_EXPORTER_OTLP_METRICS_PROTOCOL`,
`OTEL_EXPORTER_OTLP_METRICS_HEADERS`, `OTEL_EXPORTER_OTLP_METRICS_INSECURE`) that takes precedence when set.
`OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` is used as-is: with an HTTP protocol, `/v1/metrics` is not appended to it.

While this env var may be specified manually, the easiest way is to use the [opentelemetry-plugin](https://github.com/jenkinsci/opentelemetry-plugin/):
configure the _OTLP Endpoint_ setting and enable the _Export OpenTelemetry configuration as environment variables_ setting.

Optionally, headers such as an authentication header may be passed to onMonit via the `OTEL_EXPORTER_OTLP_HEADERS` environment variable (also configurable in the opentelemetry-plugin).
It follows the [OTLP exporter format](https://opentelemetry.io/docs/specs/otel/protocol/exporter/#specifying-headers-via-environment-variables):
comma-separated `key=value` pairs whose values may be percent-encoded (`%20` for a space, `%2C` for a comma); a `+` is kept as is.
For example: `OTEL_EXPORTER_OTLP_HEADERS=Authorization=Bearer%20abc,X-Tenant=t1`.
A malformed member of this list, such as one without `key=` or whose key is not a valid header name, is ignored with a warning in the build log.
The warning gives the member's position, and its key if that is a valid header name, but never its value.

onMonit passes header values to the collector in its process environment; the generated YAML and its debug printout contain only references.
Use ASCII header values where possible. Non-ASCII values can be changed by the agent's native encoding; run the agent with a UTF-8 locale to preserve them.
If a custom collector template reads the raw header variables through its build-environment map, switch it to the supplied `otlpHeadersYaml` block or `otlpHeaders` references. These variables are described in the help for the template setting.

**Upgrading from 2.0.x:** onMonit 2.0.x sent this variable as a single `Authorization` header, whatever its key: the text after the first `=`, or the whole value if it had none.
A value without key, such as `OTEL_EXPORTER_OTLP_HEADERS=Bearer abc`, is now ignored; write it as `OTEL_EXPORTER_OTLP_HEADERS=Authorization=Bearer abc` (the space can stay as is).
2.0.x also sent the value unchanged, so a `%` or `,` in it now has to be percent-encoded (`%25`, `%2C`).

onMonit reads these variables from its own step environment, so they can come from any of these sources:
* the opentelemetry-plugin export or global Jenkins environment variables
* the "Environment variables" node property of the agent running the step
* an enclosing `withEnv` or declarative `environment {}` block

When the same variable is set in several places, the innermost scope wins:

```groovy
node {
  withEnv(['OTEL_EXPORTER_OTLP_ENDPOINT=http://collector:4317']) {
    onMonit {
      sh 'make'
    }
  }
}
```

### Setup the executable source

In order for this plugin to work 2 executables are run on the agents.

These executables can either be:
* present on the PATH of the agents
* downloaded from a URL on the agents. For this the global plugin option "**Artifact download base URL**" must be configured.
* uploaded from the Jenkins controller. For this the executables must be manually stored under the JENKINS_HOME directory in the
  `opentelemetry-agent-metrics` subdirectory.

It's not necessary to have executables for all OSs and architectures, only those required for your CI agents.

Downloading and uploading work for Linux and macOS agents on amd64 and arm64, and for Windows agents, which get the amd64
executables. On other architectures, such as ppc64le or s390x, put the executables on the agents' PATH.

These executables are available for download on
* https://github.com/open-telemetry/opentelemetry-collector-releases/releases
* https://github.com/prometheus/node_exporter/releases
* https://github.com/prometheus-community/windows_exporter/releases

Use the exact upstream release executables for downloads and controller uploads. A custom build is rejected by
default even if it reports the required version. To use a trusted custom build, install it on the agents' `PATH`.
If that is not possible, the controller-only checksum opt-out below is available, but removes the integrity check.
Executables on the `PATH`, including custom builds, must report the exact version required by this plugin.

**When you update the plugin**, check whether its required versions changed. If so, replace the executables wherever you
provide them: on the agents' `PATH`, on the download server, or under `$JENKINS_HOME/opentelemetry-agent-metrics`. The
release notes list the required versions and any breaking changes.

#### Example

When running build agents on Linux amd64 and Mac Os arm64, then either

* install on the `PATH` of any mac agents: `otelcol-contrib` (from `otelcol-contrib_0.167.0_darwin_arm64`) and `node_exporter` (from `node_exporter-1.13.1.darwin-arm64`)
  and on the `PATH` of any Linux agents: `otelcol-contrib` (from `otelcol-contrib_0.167.0_linux_amd64`) and `node_exporter` (from `node_exporter-1.13.1.linux-amd64`)

* setup a web server (or S3 bucket) serving:
  * https://example.com/base-url/node_exporter-1.13.1.darwin-arm64
  * https://example.com/base-url/node_exporter-1.13.1.linux-amd64
  * https://example.com/base-url/otelcol-contrib_0.167.0_darwin_arm64
  * https://example.com/base-url/otelcol-contrib_0.167.0_linux_amd64

  and configure `https://example.com/base-url` as the base URL in the plugin option.

* Save the executables under the JENKINS_HOME:
  * `$JENKINS_HOME/opentelemetry-agent-metrics/node_exporter-1.13.1.darwin-arm64`
  * `$JENKINS_HOME/opentelemetry-agent-metrics/node_exporter-1.13.1.linux-amd64`
  * `$JENKINS_HOME/opentelemetry-agent-metrics/otelcol-contrib_0.167.0_darwin_arm64`
  * `$JENKINS_HOME/opentelemetry-agent-metrics/otelcol-contrib_0.167.0_linux_amd64`

#### Binary cache on agents

Executables that are downloaded or uploaded are cached on each agent, so they are transferred only by the
first build on that agent instead of by every build. The build log shows either
`[on-monit] Caching otelcol-contrib in <path>` (first transfer) or `[on-monit] Using cached otelcol-contrib from <path>`.

* **Location:** `<agent root>/caches/opentelemetry-agent-metrics/<key>/<filename>`, where `<agent root>` is the
  agent's remote root directory (for the built-in node: `$JENKINS_HOME`). If the agent root is not known, the plugin
  falls back to a per-build copy in the workspace `@tmp` directory, deleted at the end of the `onMonit` block.
* **Keys:**
  * uploaded from the controller: the SHA-256 (hex) of the file under `$JENKINS_HOME/opentelemetry-agent-metrics/`.
    Changing the file contents changes the cache key; a new cache entry still requires a matching release checksum.
  * downloaded: the SHA-256 (hex) of the full download URL (base URL + file name). Changing the base URL uses a new
    cache entry; the URL is not used to establish integrity.
* **Checks:** downloaded and controller-uploaded executables are checked against the pinned SHA-256 digest for
  their release and platform before caching, on every cache hit, and before a per-build copy is used. The digest
  is independent of the configured source. Cache candidates that pass the digest check also run `--version`
  through the build's launcher to confirm they are runnable there. An unusable cache entry is replaced only by a
  verified copy; if the source fails, the plugin tries the next source. Executables on the agent's `PATH` are only
  checked with `--version`, not against a checksum.
* **Concurrency:** a file is written to a uniquely named temporary file next to its final place, checked there, and
  atomically moved into place, so concurrent builds on the same agent are safe and a file under its final name is always
  complete.
* **No automatic cleanup:** old versions and keys are intentionally never deleted, so that after a plugin rollback
  the agents reuse the version they already have. Administrators can clean
  `<agent root>/caches/opentelemetry-agent-metrics/` themselves when needed. It is safe to delete while no build
  using `onMonit` runs on that agent; the next build populates it again.
* **Off switch:** start the Jenkins **controller** JVM with `-Dio.jenkins.plugins.onmonit.cacheBinaries=false` to
  disable the cache and use a per-build copy in the workspace `@tmp` directory. That copy is still checksum-verified.
* **Download timeouts:** set on the Jenkins **controller** JVM (not on agents) in milliseconds, where `0` means no timeout:
  * `-Dio.jenkins.plugins.onmonit.downloadConnectTimeoutMillis` (default: `30000`, 30 s)
  * `-Dio.jenkins.plugins.onmonit.downloadReadTimeoutMillis` (default: `300000`, 5 min)
* **Checksum opt-out:** `-Dio.jenkins.plugins.onmonit.verifyChecksums=false` on the **controller** disables only
  the SHA-256 check. Caching and its launcher check are unchanged. Only use this for sources you trust.

### (Optional) Using insecure http protocol

When used inside a trusted network the insecure http protocol may be used to transmit the agent metrics.

**Warning:** do not use this when sending the telemetry over the internet as it may expose sensitive data.

An endpoint with the `http://` scheme, such as `http://collector:4317`, is sent in plaintext, with both the gRPC and
the HTTP protocols. For a gRPC endpoint without scheme, such as `collector:4317`, set `OTEL_EXPORTER_OTLP_INSECURE=true`
(the opentelemetry-plugin exports this variable too). An `https://` endpoint always uses TLS.

Earlier versions needed `--set=exporters.otlp.tls.insecure=true` in `ocAdditionalOptions` or in the global setting
**Otel-contrib default additional options** for plaintext gRPC. This option is no longer needed. It only applies to
the gRPC exporter: remove it before switching `OTEL_EXPORTER_OTLP_PROTOCOL` to an HTTP protocol, otherwise the collector
may fail to start (onMonit prints a warning in the build log).

### (Optional) EC2 resource attributes

The built-in collector template only runs the `system` resource detector. To also add the EC2 attributes, such as
`cloud.region` and `host.id`, set this in `ocAdditionalOptions` or in the global setting
**Otel-contrib default additional options**:

```
--set=processors.resourcedetection.detectors=[system,ec2]
```

* Keep `system` in the list: the option replaces the whole list.
* Don't put spaces in the value.
* A step with its own `ocAdditionalOptions` doesn't use the global default, so add the option there too.
* If the `ec2` detector fails, the collector does not start. This can happen when the metadata service answers but
  the identity document request fails, for example behind a filtering metadata proxy.

## Using the plugin in Jenkins Pipeline

1. Go to Job > Pipeline Syntax > Snippet Generator
2. Select "onMonit" sample step.
3. Click "Generate Pipeline Script"

When used in a pipeline involving multiple agents (eg. parallel stages), then `onMonit` needs to be explicitly
used for each stage running on a different node!

## Using the plugin in declarative Jenkins Pipeline

1. Go to Job > Pipeline Syntax > Declarative Directive Generator
2. Select "options" sample directive.
3. Add "onMonit".
4. Click "Generate Declarative Directive"

When used in a pipeline involving multiple agents (eg. parallel stages), then `onMonit` needs to be explicitly
used for each stage running on a different node!

## Using the plugin in Jenkins job

Currently, it's only possible to use this plugin in Pipeline jobs and not in freestyle jobs.

## Configuration of Grafana

The dashboard to which this plugin links should be able to display the metrics gathered from the agents.<br>
[Node Exporter Full](https://grafana.com/grafana/dashboards/1860-node-exporter-full/) was used as a basis to develop [node-exporter-full-ci.json](node-exporter-full-ci.json).
You can use this dashboard by importing the JSON file defining the dashboard linked above.

This dashboard additionally allows selecting by jobGroup, jobName, jobId and worker.

* The jobGroup variable is useful for multi-branch pipeline jobs to narrow the selection of jobNames to only
those of the selected multibranch pipeline.
* The jobName corresponds to the Jenkins job name
* The jobId is the job ID as assigned by Jenkins to each build
* The workerId allows to select which agent of a build the metrics were gathered on.
  This is useful for builds involving multiple agents (eg. using parallel stages).
  The `onMonit` step needs to be explicitly used for each stage running on a different node.

## Agents running on K8s

With `onMonit` it's possible to monitor CPU and memory metrics of agents running on K8s provisioned by the [kubernetes-plugin](https://github.com/jenkinsci/kubernetes-plugin/).

Since the `node_exporter` and `otelcol-contrib` processes cannot accurately monitor pod metrics from inside the container
we require that pod metrics are gathered independently of the `opentelemetry-agent-metrics-plugin`
(ie. by scraping the metrics endpoint of the k8s api and using kube-state-metrics).
Launching `node_exporter` and `otelcol-contrib` processes must be disabled in the `onMonit` step by using the parameter
`launchCollector: false`.

The [ci-pod-metrics-dashboard.json](ci-pod-metrics-dashboard.json) dashboard allows filtering for the pods used as agents
by filtering on a `cicd_pipeline_run_info` metric produced on the basis of the spans emitted by the [opentelemetry-plugin](https://github.com/jenkinsci/opentelemetry-plugin/)
using an opentelemetry-collector pipeline (eg. using the [collector.yaml](collector.yaml) config).

The dashboard json can be imported into Grafana and then the dashboard URL configured either in the global Jenkins onMonit config
or by using the following attributes in the onMonit step:

* `dashboardUrl: https://.../path/to/your/dashboard?var-jobgroup={jobGroup}&var-job={jobName}&var-jobid={jobId}&from={startTime}&to={endTime}`

Complete step example:
```
onMonit(
  launchCollector: false,
  dashboardUrl: 'https://.../path/to/your/dashboard?var-jobgroup={jobGroup}&var-job={jobName}&var-jobid={jobId}&from={startTime}&to={endTime}'
)
```

## Hardware requirements

These figures are approximate: they depend on the platform, the versions of the executables and the agent's CPU count.
Measured on Linux amd64 with 16 CPUs, with otelcol-contrib 0.135.0 and node_exporter 1.9.1:

* Memory: otelcol-contrib uses about 180 MB of resident memory and node_exporter about 20 MB.
* Disk: otelcol-contrib takes about 350 MB and node_exporter about 22 MB.
  Uploaded and downloaded executables are kept in each agent's [binary cache](#binary-cache-on-agents), which is never pruned,
  so every version used takes about 370 MB on each agent.
* CPU usage is minimal.
