# Maven Central publishing

Status: **signed off, 2026-10-10** (M1–M12 below). Built on `feature/186-maven-central`, checked
locally end to end except the upload itself.
Issue: [#186](https://github.com/ddeuchert/logaperture/issues/186). Needed for `1.0.0-beta.1`
(Oct 15), the first Maven Central publish (§17.1 "Distribution").
Parent spec: [`doc/logaperture-spec.md`](../logaperture-spec.md) §17.1, which this amends: the
parent POM is published as well (M1).
Related: [`doc/specs/distribution-bundle.md`](distribution-bundle.md) (the release zip, now also a
Maven artifact).

## Functional summary

After this feature, the user will be able to:

- Fetch the agent, `logctl` or the release zip from Maven Central under `org.logaperture`
  (`logaperture-agent`, `logaperture-cli`, and `logaperture` as a `zip`), for example in a build
  script or a container image, instead of downloading the zip from GitHub.
- Check a release's files against GPG signatures published next to them on Maven Central.
- Check the zip downloaded from GitHub against a SHA-256 checksum and a GPG signature published
  next to it on the release page (issue #202, M13).

Guide pages changed: `get-started/install-wildfly.md` and `get-started/install-plain-jvm.md`
(an "Or get it from Maven Central" tip); `get-started/download.md` (a "Check the download"
section, M13).

For the maintainer: run the **Maven Central dry run** workflow before tagging a release. Pushing a
release tag then publishes to Maven Central as well as to GitHub Releases.

## What is published

Group `org.logaperture`, for each release version (never a `-SNAPSHOT`, M11):

| Artifact | Files | Why |
|---|---|---|
| `logaperture-parent` | `.pom` | the agent's, `logctl`'s and the hub's POMs name it as their parent (M1) |
| `logaperture-agent` | `.jar` (shaded), `-sources.jar`, `-javadoc.jar`, `.pom` | the `-javaagent` jar |
| `logaperture-cli` | `.jar` (shaded), `-sources.jar`, `-javadoc.jar`, `.pom` | `logctl` |
| `logaperture-hub` | `.jar` (shaded), `-sources.jar`, `-javadoc.jar`, `.pom` | LogAperture Hub, the fleet server, from 1.1.0 ([`hub.md`](hub.md) C4, issue #456) |
| `logaperture` | `.zip`, `.pom` | the release zip, byte-identical to the GitHub Release asset and with the same file name (M2) |
| `logaperture-quarkus` | `.jar` (shaded), `-sources.jar`, `-javadoc.jar`, `.pom` | the Quarkus extension's runtime module, from 1.1.0 ([`quarkus-extension.md`](quarkus-extension.md) #2) |
| `logaperture-quarkus-deployment` | `.jar`, `-sources.jar`, `-javadoc.jar`, `.pom` | the Quarkus extension's build-time module, which Quarkus resolves from the runtime module's descriptor |

Every file has a `.asc` signature and `.md5`/`.sha1` checksums. The agent's, `logctl`'s, the hub's
and the extension runtime's POMs are the shade plugin's dependency-reduced POMs: everything
first-party is inside the jar, so the agent, `logctl` and the hub declare no runtime dependencies and
the extension declares only `quarkus-core`. The hub jar is the one the release zip ships as
`lib/logaperture-hub.jar`. Nothing else is published: the internal modules (`bridge`, `api`, `core`,
`startup`, the adapters, the container integrations, `control-jmx`, `hub-protocol`, `hub-client`)
exist only inside the shaded jars, and `logaperture-it`, `logaperture-sample-war`, `logaperture-sample-quarkus`,
`logaperture-sample-quarkus-extension` and `logaperture-bench` are test fixtures.

The extension modules are in the `quarkus` profile, so the release, dry-run and snapshot workflows
build with `-Prelease,quarkus -pl logaperture-dist,logaperture-quarkus,logaperture-quarkus-deployment
-am`; `central.sh` expects their files like the agent's.

## How it works

1. **The `release` Maven profile** (parent POM) adds sources and javadoc jars, attaches the
   release zip to the `logaperture-dist` module's artifact (`logaperture`, M2), and signs every artifact with the GPG key in
   `MAVEN_GPG_KEY` (BouncyCastle signer: no `gpg` keyring needed).
2. **`./mvnw -Prelease deploy -DaltDeploymentRepository=staging::file:target/staging`** writes the
   signed release into a local staging repository, never to Central. Modules that are never
   published set `maven.deploy.skip` (M4). The workflows run the Maven wrapper, never the
   runner's own `mvn`, and pass `-Dproject.build.outputTimestamp` set to the built commit's time:
   every jar and zip entry is dated that commit, the same on any rebuild of the tag (issue #207).
3. **`.github/scripts/central.sh bundle`** checks the staging repository holds exactly the files in
   the table above, each signed and checksummed, and nothing else, and that no entry in its jars
   and zip, or in the jars inside the zip, is dated before 2000; then zips it into a Central
   bundle.
4. **`central.sh upload`** sends the bundle to the Central Portal's Publisher API as a
   *user-managed* deployment: Central validates it and then waits. **`central.sh wait`** polls
   until it is `VALIDATED` (or fails with Central's errors printed).
5. Then either **`central.sh drop`** (the dry run: nothing is published) or **`central.sh publish`**
   followed by `wait … published` (a release).

Two workflows use it:

- **`central.yml`, the dry run**: started by hand (Actions → *Maven Central dry run*), or by
  adding the label `central dry run` to a pull request. GitHub only offers the manual start for
  workflows on the default branch, `main`, which moves only at a release. Until this lands there,
  the label is the only way to start it. It builds `develop` as the release
  version (the POM version without `-SNAPSHOT`, set in the checkout only, never committed),
  steps 1–4, then drops the deployment. Tests are skipped: CI has already run them, and the
  packaging is what is under test. The bundle is kept as a workflow artifact.

  To add the label, open the pull request on GitHub. In the right-hand sidebar, click the gear
  next to **Labels** and tick **central dry run**. From a terminal, run
  `gh pr edit <number> --add-label "central dry run"`. The run shows on the pull request's
  Checks tab and under Actions. Only adding the label starts a run, so to run it again, remove
  the label and add it back.
- **`release.yml`** (on a `v*` tag): the existing build becomes steps 1–3 with tests, then upload,
  validate, publish, wait until published, and only then the GitHub Release. Publishing to Central
  is the one step that can't be undone, so everything that can fail goes before it.

Secrets (repository): `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` (a Central Portal
user token), `GPG_PRIVATE_KEY` (ASCII-armored secret key) and `GPG_PASSPHRASE`.

**Prerequisites outside the repo**, which only the dry run can confirm: the `org.logaperture`
namespace is verified on the Central Portal, and the signing key's public half is on a keyserver
Central checks (`keys.openpgp.org` or `keyserver.ubuntu.com`).

## Found while building it

**The published agent jar would have been the thin one.** The agent and `logctl` set `finalName`
inside the shade plugin's configuration. When that differs from the build's own `finalName`, the
shade plugin writes the shaded jar beside the module's artifact instead of replacing it, so Maven
would have published a 15 KB agent jar with no `Premain-Class` and none of the engine. The release
zip was never affected, because it copies `target/logaperture-agent.jar` by path. Fixed by moving
`finalName` to `<build>`: the file is still `target/logaperture-agent.jar`, and it is now also the
module's artifact. `logaperture-it`, which depends on the agent at test scope, now gets the shaded
jar too.

**The beta.1 zip's entries were all dated 1980-02-01** (issue #207, found after release). The
workflows ran the runner image's `mvn`, which moved from 3.9.16 to 3.10.0 on 2026-10-04, between
alpha.3 and beta.1. Maven 3.10 defaults `project.build.outputTimestamp` to 1980-02-01, and the
POM didn't set it, so every jar and zip entry got that date. Fixed three ways: the parent POM
sets it (the build time for a local build), the release build and the dry run pass the built
commit's time, and the workflows run `./mvnw`, whose Maven version the repo pins. `central.sh
bundle` fails on an entry dated before 2000, so a regression can't ship unnoticed. beta.1 is on
Maven Central for good and keeps its dates.

**Each published POM needs its own `<name>`.** Found by the first dry run: see Testing.

## Decisions

All signed off 2026-10-10. M2, M8 and M10 were David's calls; the rest are as recommended.

**M1 — Publish the parent POM.** The agent's and `logctl`'s POMs name `logaperture-parent` as
their parent, and Maven resolves a POM's parent even when it needs nothing from it, so the parent
must be on Central. §17.1 lists only the agent, `logctl` and the zip. *Alternative:* the flatten
plugin, to strip the parent from the published POMs. That's one more plugin to interact with the
shade plugin's dependency-reduced POM, to save publishing one small file. *Recommended:* publish
it.

**M2 — The zip's coordinates: `org.logaperture:logaperture:<version>:zip`.** The file Central
serves is then `logaperture-<version>.zip`, the same name as the GitHub Release asset. Only the
published `artifactId` is `logaperture`. The module directory stays `logaperture-dist`, so the
repo layout and `-pl logaperture-dist` don't change. There is no single convention for this:
WildFly publishes `wildfly-dist` and Keycloak `keycloak-quarkus-dist`, but Apache Maven publishes
`apache-maven` (classifier `bin`) and Jetty `jetty-home`. Nothing else is expected to want the
plain name: a BOM or a Spring Boot starter would have its own suffix. The cost is that a
`<dependency>` on `org.logaperture:logaperture` without `<type>zip</type>` fails, looking for a
jar. That's a loud failure, and the guide gives the type. No classifier: there is only one
archive. *Rejected:* `logaperture-dist`. Coordinates are permanent once published. **Decided
(David).**

**M3 — Upload through the Publisher API with a script, not Sonatype's
`central-publishing-maven-plugin`.** Tried first. Its `skipPublishing` (0.9.0+) skips each module
outright and writes no bundle, and it needs a `central` server entry even then, so the bundle
can't be built or checked without uploading it. The script does the upload with `curl` in about
fifty lines, the same way for the dry run and the release, and checks the bundle against a fixed
list first. *Recommended:* the script.

**M4 — Opt out per module with `maven.deploy.skip`, and check the result against an allow-list.**
Each never-published module sets `maven.deploy.skip`, as `logaperture-bench` already did. A new
module is published by default, so `central.sh bundle` fails on any file not in the table above.
A module that loses its skip can't slip out unnoticed. *Recommended:* as built.

**M5 — Sources and javadoc jars are per module.** Central requires a `-sources.jar` and a
`-javadoc.jar` for each jar. The agent's hold the agent module's own 13 source files, not the
engine shaded into it. *Alternative:* the shade plugin's `createSourcesJar`, for sources that match
everything in the jar, which helps anyone stepping into the agent in a debugger. That's worth doing
later, but not needed for beta.1. Javadoc runs with `doclint` off: it's internal documentation,
not a published API, and it must not fail a release. *Recommended:* per module for beta.1.

**M6 — Signing with the BouncyCastle signer.** `maven-gpg-plugin` 3.2 reads the armored key from
`MAVEN_GPG_KEY` and the passphrase from `MAVEN_GPG_PASSPHRASE` (`bestPractices`: it refuses a
passphrase in the POM). CI then needs no `gpg` keyring import step. *Recommended:* as built.

**M7 — Order in `release.yml`: build, test, sign, validate on Central, publish to Central, then the
GitHub Release.** A tag whose Central validation fails produces no GitHub Release either. It can be
fixed and the tag pushed again, since nothing permanent has happened. *Recommended:* as built.

**M8 — No manual approval before the Central publish.** Pushing a release tag is already the
deliberate act, and the dry run comes before it. *Alternative:* a GitHub environment with a
required reviewer on the publish step: one more click per release, but a last look at a validated
deployment before it becomes permanent. **Decided (David): no gate.** Revisit the first time
a `x.y.0` has to be followed quickly by an `x.y.1`, or if a second maintainer joins.

**M9 — The dry run is manual and drops only what validated.** A `FAILED` deployment is left on the
Portal's Deployments page with its errors, and also printed in the workflow log, because Central's
guidance is to keep failed deployments if support is needed. Drop it there by hand.
*Recommended:* as built.

**M10 — No developer email in the POM.** `developers` names David Deuchert with the GitHub
profile URL, and the POM's `url` is logaperture.org, which leads to the GitHub project. Anyone who
needs to reach the project can open an issue there. Central requires a name, and an email
published there gets scraped. **Decided (David): no email.**

**M11 — No snapshots on Central.** The Portal can host snapshots, but nothing consumes them, and
they would need the namespace's snapshot switch turned on. *Recommended:* none.

**M12 — The dry run builds `develop`, not a tag.** Its point is to find packaging and credential
problems before the tag exists. It runs the version the next tag will have, so Central validates
the same coordinates the release will publish. A dropped deployment doesn't reserve or burn the
version. *Recommended:* as built.

**M13 — The GitHub Release carries the zip's `.sha256` and `.asc` too** (issue
[#202](https://github.com/ddeuchert/logaperture/issues/202), signed off 2026-10-15; deferred from
[`user-documentation.md`](user-documentation.md) R7). Until then a GitHub Release had only
`logaperture-<version>.zip`, and someone downloading it there had nothing beside it to check it
against. `release.yml` now attaches `logaperture-<version>.zip.sha256`, in `sha256sum` format
so `sha256sum -c` checks it, and `logaperture-<version>.zip.asc`, the signature already made for
Central rather than a second one. Both are made right after `central.sh bundle`, before anything
is published, so a failure there still leaves nothing permanent (M7); the step `cmp`s the zip it
attaches against the staged one, so the `.asc` is known to sign those bytes. The final step only
uploads them. *Alternative:* a `SHA256SUMS` file for the whole release. There is one file to
check, and a per-file `.sha256` is what Central's own `.md5`/`.sha1` look like. *Not here:* a
CycloneDX SBOM and build-provenance attestation, which §17.1 lists for 1.0 separately.

## Testing

Done locally on the prototype, with a throwaway GPG key:

- `mvn -Prelease deploy` to a staging directory under version `1.0.0-beta.1`, then `central.sh
  bundle`: exactly the 11 files in the table, each with `.asc`, `.md5` and `.sha1`. Every signature
  verifies.
- The bundled agent jar has `Premain-Class`, all 140 `org.logaperture.core` classes and no
  Logback or JBoss LogManager classes, and is byte-identical to `target/logaperture-agent.jar`.
  `logctl`'s has `Main-Class`. The bundled zip is byte-identical to the GitHub Release zip.
- `central.sh bundle` refuses an extra module's jar, a missing signature and a `-SNAPSHOT`
  version. `wait`, `drop` and `publish` ran against a stand-in `curl`: pending, then validated;
  failed (prints Central's errors, exits 1); validated, then publishing, then published; and no
  token (exits before any request).
- The guide's command (`mvn dependency:copy … -Dmdep.stripVersion=true`) fetches
  `logaperture-agent.jar` with its `Premain-Class` from the staged repository.
- All unit tests pass with the shade change (`mvn verify -DskipITs`, 1,555 tests). CI runs the
  integration tests, including `logaperture-it` against the shaded agent.

With the real secrets, the dry run on this feature's pull request:

- **First run, 2026-10-10: failed validation.** The upload was accepted, so the token, the
  namespace and the signing key all worked. Central rejected the agent's, `logctl`'s and the zip's
  POMs with "Project name is missing". Maven inherits `url`, `licenses`, `developers` and `scm`
  from the parent, and Central reads them from the published parent POM, but `<name>` is never
  inherited. Fixed by giving the three modules a `<name>`. `central.sh bundle` now checks each
  POM for `name` and `description`, and for `url`, `licenses`, `developers` and `scm` in the POM
  or its parent. It fails on the first run's POMs with the same three errors Central gave.
- **Second run, 2026-10-10: validated**, then dropped. Central accepted all four artifacts
  (`logaperture-parent`, `logaperture-agent`, `logaperture-cli`, `logaperture`) at
  `1.0.0-beta.1`.
