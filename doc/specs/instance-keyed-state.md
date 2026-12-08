# Instance-keyed state: one state file per App Service instance

Status: **signed off 2026-12-02, decisions K1 to K7 all agreed.** Implemented. Facts F1 to F4 were
meant to be checked on Azure first, but Azure was refusing to create the test's App Service plan
("throttled"), so they were deferred to [#444](https://github.com/ddeuchert/logaperture/issues/444), and
the change merged without them (decided 2026-12-04). **Checked on 2026-12-07** (see "Facts checked on
Azure"): K1 stands, and the guide now says to set `logaperture.home` on App Service.
Issue: [#259](https://github.com/ddeuchert/logaperture/issues/259). Release `1.1.0` (moved from 1.2.0 on
2026-12-02: it lands on `develop`, the 1.1.0 line).

Parent spec: [`persistence.md`](persistence.md) "Location and identity" and "The same-working-directory
collision", which this amends; [`doc/logaperture-spec.md`](../logaperture-spec.md) §6.3 and §6.4.
Builds on: [`instance-identity.md`](instance-identity.md) (#260, the platform's instance name).
Needed by: [`exec-fan-out.md`](exec-fan-out.md) (#429, decision E11), which sends one `sticky` change
to every instance of an app.

## Functional summary

After this feature, the user will be able to:

- Make a `sticky` change on one Azure App Service instance and have it kept by that instance alone,
  across restarts, even though every instance of the app shares one `/home`.
- Make the same `sticky` change on every instance at once (with `logctl --target`, #429) without the
  instances overwriting each other's saved state.
- See which state file an instance uses, with the instance named in it, in `logctl env`.
- Notice no difference anywhere else: a single server, Kubernetes, and App Service apps that keep
  state outside the shared `/home` keep the state file they have today.

Guide pages changed: [agent options](../../guide/reference/agent-options.md) (`logaperture.instanceId`
and `logaperture.home` on App Service). `logctl env` already shows the state file's path, so its help is
unchanged. #429's new how-to page, `guide/how-to/several-instances.md`, will link here.

## Why

On Azure App Service (Linux), `/home` is one network share mounted into every instance of an app.
The #428 spike's Azure rehearsal confirmed it is persistent. Microsoft documents it as shared for the
built-in stacks, and for custom containers that set `WEBSITES_ENABLE_APP_SERVICE_STORAGE`.

State only survives a restart there if it is on `/home`, since the rest of the file system is
rebuilt when the container restarts. But every instance of an app:

- runs from the same working directory, `/home/site/wwwroot`, so each computes the same
  `instanceHash` and the same state file name; and
- often has the same `logaperture.instanceId`, because one app setting serves every instance.

So every instance reads and writes **one file**. The lock that is meant to catch this (persistence.md
"The same-working-directory collision") can't be relied on: `/home` is network storage, Microsoft's
table says SMB shares don't support advisory byte-range locks, and the #428 spike found that a lock
there "could then succeed on two nodes at once and protect nothing" (not yet tried). Whether the lock
works decides which way it goes wrong:

- **If the lock works,** the second instance to start degrades to session-only, with a diagnostic:
  only one instance of the app can keep `sticky` changes.
- **If it doesn't,** every instance writes the whole file on each change, so the last writer wins.
  One instance's `sticky` change can erase another's, and every instance resumes whatever was saved
  last, from any of them.

With #429 sending one change to 13 instances at once, the second case would be the normal one.

## Scope

**In scope:**

- On App Service, a state file per instance, keyed by the platform's instance name from #260.
- `logctl env` showing the state file, as it does today, now with the instance in its name.
- What happens to an existing shared state file after upgrading (K5).

**Out of scope:**

- **Kubernetes** (K2). Its pod names change on every rollout of a Deployment, so keying by them would
  lose `sticky` state that a per-pod volume keeps today.
- **State shared by the whole app**, so that one `sticky` change reaches every instance, including
  ones that start later. That is the State Configuration Service's job (#428).
- Changing the state file's format or the lock.
- Deleting state files left by instances that no longer exist (K6).

## Behaviour

### Where the instance name comes in (K1, K3)

At agent start, when [`instance-identity.md`](instance-identity.md) finds an **Azure App Service**
instance name (`WEBSITE_INSTANCE_ID`), it becomes part of the state file's identity:

```
identityString = <logaperture.instanceId, or the canonical working directory>
                 + "\n" + "azure-app-service:" + <instance name>
```

`instanceHash` is computed from that, as today. Everywhere else, `identityString` is unchanged, so the
file name is unchanged.

The file name's human-readable part (`<slug>`) gains the first 8 characters of the instance name, so a
person browsing the shared `instances/` directory can tell the files apart:

```
/home/.logaperture/instances/3f9a0c1d7e2b4a65-wwwroot-5c9d1ea0.state.yaml
/home/.logaperture/instances/b81e44f2c0a9d317-wwwroot-8b21f03c.state.yaml
```

(The `/home/.logaperture` location is `logaperture.home` set to `/home/.logaperture`. F1 found that
`user.home` is `/root` on the built-in Java stack, which isn't kept, so the guide says to set it.
Wherever it is, the rule is the same.)

The instance name applies whatever `logaperture.home` is. Off `/home` it costs nothing: each
instance's directory is its own, and the file name just changes once (K5).

### The lock

Unchanged. Each instance now has its own file, so a lock held by another instance is no longer the
expected case on App Service. The lock still catches two JVMs started from one working directory on
the same instance, as today.

### `logctl env`

The state file row already shows the full path, which now includes the instance's tag. No new row.

### After upgrading (K5)

The first time an App Service instance starts with this release, its new file doesn't exist yet. If
the file the old naming would have used exists and holds saved changes, the instance:

- starts with no saved changes, as a new instance would;
- logs one warning naming the old file, saying it was shared by all instances, that its `sticky`
  changes weren't carried over, and that it can be deleted once no instance needs it;
- writes its own (empty) state file, so the warning isn't repeated at its next start, even if it never
  saves a change; and
- leaves the old file in place, untouched.

An old file with no saved changes (after a `reset`, say) gets no warning. An instance that starts later
gets the same warning, until someone deletes the old file.

`logctl status` lists nothing from the old file. Re-applying a `sticky` change to every instance is
one `logctl --target … set logger … sticky` (#429).

## Decisions

| # | Decision | Options | Recommendation |
|---|---|---|---|
| K1 | How state is kept apart | (a) One file per instance, named with the platform's instance name. (b) One shared file with an instance dimension (a section per instance). (c) Keep one file, and degrade to session-only when sharing is detected. | **(a).** (b) still needs instances to coordinate writes to one file over network storage, where the lock can't be relied on. (c) is today's intent, and it leaves only one instance able to keep `sticky` changes, and only if the lock works at all. **Agreed 2026-12-02: (a).** |
| K2 | Which platforms | (a) App Service only. (b) App Service and Kubernetes. | **(a).** App Service shares `/home` for every app. On Kubernetes, a volume shared by several pods is unusual, and a Deployment's pod names change on every rollout, so per-pod files would lose `sticky` state that a single-replica Deployment with a volume keeps today. An operator who does share a volume between pods can set `logaperture.instanceId` per pod from the pod name (the Downward API). **Agreed 2026-12-02: (a).** |
| K3 | How the name enters the identity | (a) Added to `identityString` (above), and its first 8 characters added to the slug. (b) A separate directory per instance, `instances/<instance>/`. | **(a).** The file stays in the directory `logctl env` and the guide already describe, and the hash still keeps two apps' files apart. (b) works too, but it adds a level that every tool and page has to learn. **Agreed 2026-12-02: (a).** |
| K4 | What happens when an instance is replaced | (a) The new instance starts with no saved changes. (b) It takes over a file from an instance that no longer exists. | **(a).** Nothing can tell, from network storage, which other instance is really gone. App Service gives a replacement a new instance name, and it starts like a new server. Fan-out (#429) re-applies a change to every instance, and the SCS (#428) will converge new ones. **Agreed 2026-12-02: (a).** |
| K5 | The old shared file after upgrading | (a) Start empty, warn once, leave the file. (b) Every instance copies it as its starting state. (c) The first instance takes it over and renames it. | **(a).** It was written by every instance in turn, so it holds whichever instance saved last, not something any one instance owns. (b) keeps today's behaviour at the moment of upgrade, but instances that start months later would keep resuming the same stale file. (c) gives one instance the state and the rest nothing. **Agreed 2026-12-02: (a).** |
| K6 | Files left by instances that no longer exist | (a) Leave them. They are small, and the guide says they can be deleted. (b) Delete files not written for N days. | **(a).** An instance whose `sticky` change was made long ago doesn't write its file again, so an age can't tell a live instance from a gone one, and deleting the wrong file loses a live instance's changes. **Agreed 2026-12-02: (a).** |
| K7 | Whether this needs an opt-in | (a) On by default on App Service. (b) Off unless a property turns it on. | **(a).** The shared file is wrong for any app with more than one instance, and an app with one instance only sees its file renamed (K5). **Agreed 2026-12-02: (a).** |

## Facts checked on Azure

The Azure test kit from the #428 spike checked these with 2 instances, under
[#444](https://github.com/ddeuchert/logaperture/issues/444). The questions came first:

- **F1.** Where the agent keeps state by default on App Service: what `user.home` is for the built-in
  Java stack (and so whether the state is on the shared `/home` without any setting), and for a custom
  container with and without `WEBSITES_ENABLE_APP_SERVICE_STORAGE`.
- **F2.** Whether the state file lock on `/home` stops a second instance (the "lock works" case under
  Why), or both get it.
- **F3.** Whether `WEBSITE_INSTANCE_ID` stays the same when the app restarts on the same worker, and
  changes when the instance is replaced. K4 assumes both.
- **F4.** Whether `WEBSITE_INSTANCE_ID` is the name `az webapp list-instances` reports (the open
  question from #260, which #429 also relies on).

If F3 shows the name changes on every restart, a per-instance file would never be read back, and K1
needs another look.

**What the check found** (2026-12-07): a B1 plan with 2 instances in West US 3, App Service's built-in
Java 21 stack, LogAperture built from `457c359f`.

- **F1.** The application runs as `root`, so `user.home` is `/root`. `/root` isn't on `/home`, which is
  a CIFS network share, so it doesn't survive a restart. **By default the agent's state isn't on the
  shared `/home` at all, so `sticky` changes are lost at every restart.** They are kept only once
  `logaperture.home` is set under `/home`, and the guide now says to set it. The application's working
  directory is `/home/site/wwwroot`. A custom container wasn't checked.
- **F2.** The lock doesn't work across instances. A JVM on each instance got the lock on the same
  `/home` file at once, though on one instance it stops a second JVM. That is the "last writer wins"
  case under Why, which one file per instance (K1) avoids.
- **F3.** `WEBSITE_INSTANCE_ID` stayed the same across an app restart on the same workers. A
  replacement on a new worker wasn't forced, so a new name for it is still assumed (K4).
- **F4.** `WEBSITE_INSTANCE_ID` is the name `az webapp list-instances` reports.
- **With `logaperture.home=/home/.logaperture`**, through `logctl --target` (#429):
  - each instance used its own file, for example `instances/70886fe390df4949-wwwroot-f4a024b9.state.yaml`;
  - a `sticky` change on every instance, plus a different one on each with `--instance`, were all back
    after an app restart, each only on its own instance.
- **Found on the way:** `logctl` couldn't attach to the application's JVM until the application was
  started with `-XX:+StartAttachListener` (#468). The JVM's working directory is on the CIFS share,
  where HotSpot ignores the attach trigger file.

## Testing

- **Unit (core):** `identityString` and the slug with and without an App Service instance name; the
  file name unchanged without one (a single server, Kubernetes, `logaperture.instanceId` alone); the
  upgrade warning when the old file holds changes, once even for an instance that never saves one, and
  none when the old file is missing or empty.
- **Integration:** two plain JVMs started from one working directory with the same
  `logaperture.home`, each with its own `WEBSITE_INSTANCE_ID`: each keeps its own `sticky` change
  across a restart, and neither sees the other's. The same two without the variable still meet the
  existing collision handling.
- **On Azure:** the test kit with 2 instances: F1–F4, then a `sticky` change on each instance
  survives an app restart, and a different change on each stays apart.
