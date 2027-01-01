# Releasing

Releases go to Maven Central through the [Central Portal](https://central.sonatype.com) under
`io.github.khopland.kvittering`. Publishing a GitHub release tagged `v<version>` runs
[`.github/workflows/release.yml`](.github/workflows/release.yml), which sets the POM versions from the tag,
runs all tests, builds sources/Javadoc/SBOMs, signs artifacts, uploads one bundle to Central, and attests
build provenance.

## One-time repository secrets

Reuse the same four secrets configured on Varde and Tidemark:

| Secret | Value |
| --- | --- |
| `CENTRAL_USERNAME`, `CENTRAL_TOKEN` | Central Portal user token (*View Account*) |
| `GPG_PRIVATE_KEY` | `gpg --armor --export-secret-keys <key id>` (public key on `keys.openpgp.org`) |
| `GPG_PASSPHRASE` | Passphrase for that GPG key |

## Cutting a release

1. Move entries under `## [Unreleased]` in [`CHANGELOG.md`](CHANGELOG.md) into `## [0.1.0] - YYYY-MM-DD`,
   update the version snippet in [`README.md`](README.md), and push to `main`.
2. Create and publish a GitHub release tagged `v0.1.0` targeting `main`.
3. Wait for the `release` workflow to publish the bundle to Central.
4. Bump `main` to the next snapshot:
   ```bash
   mvn versions:set -DnewVersion=0.1.1-SNAPSHOT -DprocessAllModules -DgenerateBackupPoms=false
   ```

## Trial build (no Maven Central upload)

Any tag containing a hyphen (such as `v0.1.0-rc.1`) runs the entire release workflow — tests, Javadoc,
SBOMs, and GPG signing — without uploading to Maven Central.

## Rehearsing locally

In a temporary copy of the repo (or reset POMs afterward):

```bash
mvn versions:set -DnewVersion=0.0.0-local -DprocessAllModules -DgenerateBackupPoms=false
mvn -Prelease verify
```

## Maven Central monthly budget

Central limits namespaces to a monthly quota (e.g. 1,000 files, 80 MB, 7 releases across everything under
`io.github.khopland`). With 4 library modules (`core`, `micrometer`, `test`, `spring-boot-starter`) plus
`parent` and `bom`, one Kvittering release uploads ~92 files with `<checksums>required</checksums>`.
