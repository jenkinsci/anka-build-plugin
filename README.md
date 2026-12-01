# Anka Jenkins Build Cloud Plugin

[![PR Maven Tests](https://github.com/jenkinsci/anka-build-plugin/actions/workflows/pr-maven-tests.yml/badge.svg)](https://github.com/jenkinsci/anka-build-plugin/actions/workflows/pr-maven-tests.yml)

Usage of this plugin is detailed on our [Official Documentation](https://docs.veertu.com/anka/plugins-and-integrations/controller-+-registry/jenkins/).

This plugin integrates with the [Anka Build Cloud](https://ankadocs.veertu.com/docs/anka-build-cloud/) and allows on-demand provisioning of Anka VMs for your Jenkins jobs.

Contributors are welcome! Please submit an Issue or PR.

---

## Node Labels HTTP API (optional)

Each Anka cloud can expose a API endpoint so automation can update **Node Labels** (static `AnkaCloudSlaveTemplate` entries) without using the Jenkins UI or Overall/Administer permission. It is protected by a credential. See **[docs/node-labels-api.md](docs/node-labels-api.md)** for setup, request/response reference, `curl` examples, and troubleshooting.

## Java Path on Node Labels

Node Labels can set an optional **Java Path** (path to the Java binary on the Anka VM) used when launching the remoting agent over SSH or JNLP. Leave it empty to use `java` from the VM default `PATH`. See **[docs/java-path.md](docs/java-path.md)**.

---

## Dependency Requirements

The Anka Build plugin requires:

- **Jenkins:** `2.580.3` or newer
- **Java:** `21` or newer

It also requires the following Jenkins plugin dependencies at the minimum
versions listed below. If you install the `.hpi` manually rather than through
the Jenkins Update Center, you MUST upgrade these dependencies first.

| Jenkins plugin               | Minimum version                          |
| ---------------------------- | ---------------------------------------- |
| `plain-credentials`          | `199.v9f8e1f741799`                      |
| `bouncycastle-api`           | `2.30.1.86.2-310.v4655f6742752`          |
| `json-api`                   | `20260814-226.v20f9685d642c`             |
| `workflow-basic-steps`       | `1129.v60e3c7e6654d`                     |
| `workflow-durable-task-step` | `1479.v56e587f413a_7`                    |
| `ssh-slaves`                 | `3.1097.v868116049892`                   |
| `node-iterator-api`          | `72.vc90e81737df1`                       |

Starting with v2.15.x, if any of these requirements are not met the Anka Build
plugin will **refuse to start Jenkins** (a fatal initializer runs before
`SYSTEM_CONFIG_LOADED`). This intentional halt protects the Anka cloud
configuration stored in `$JENKINS_HOME/config.xml` from being silently wiped
when Jenkins boots without the classes needed to deserialize
`com.veertu.plugin.anka.AnkaMgmtCloud` entries. Upgrade the dependencies listed
above and restart Jenkins to recover — your `config.xml` is left untouched on
disk during the halt.

---

## Development

### Dependency floors

The `<version>` floors declared for Jenkins plugin deps in `pom.xml` are
intentionally kept low (LTS 2.440-era) and marked `<optional>true</optional>`.
Do NOT raise them to match the BOM-resolved versions. Low floors let
`anka-build` load even on older Jenkins installs; the real required minimums
are enforced at runtime by `DependencyVerifier`, which reads them from the
`required.<shortName>.version` properties in `pom.xml` (via the filtered
`src/main/resources/com/veertu/plugin/anka/required-dep-versions.properties`)
and halts Jenkins startup before `SYSTEM_CONFIG_LOADED` if they are not met.
Raising the pom floors reopens the bug where Jenkins silently drops
`<clouds>` entries from `config.xml` when the plugin fails its manifest
dependency check. When bumping `jenkins.baseline` or the BOM, update the
`required.*.version` properties in `pom.xml` to match — the
`verify-required-dep-versions-in-sync` build step enforces that every
`<dependency>` has a matching property.

### Build

Building locally requires **JDK 21 or newer** and **Maven 3.9.6+**.

Build locally with Maven:

```bash
mvn -Daether.remoteRepositoryFilter.prefixes=false clean package
```

Build without tests:

```bash
mvn -Daether.remoteRepositoryFilter.prefixes=false -DskipTests -Dspotbugs.skip=true -Dinvoker.skip=true clean package
```

If you use Maven 3, you can usually omit `-Daether.remoteRepositoryFilter.prefixes=false`.

Or, alternatively, build in Docker:

```bash
./build-docker.bash
```

### Test

Run all tests:

```bash
mvn -Daether.remoteRepositoryFilter.prefixes=false test
```

Run a single test class:

```bash
mvn -Daether.remoteRepositoryFilter.prefixes=false -Dtest=ConfigurationAsCodeTest test
```
