# Security

Changing what an application logs is a security-relevant act. Raising a level can write
passwords, tokens or personal data to disk. Silencing a logger can hide what an attacker is doing.
This page says who can do either with LogAperture, and what it records.

## Nothing can reach an instance over the network

The agent opens no port: no JMX connector, no HTTP endpoint, nothing that listens. A JVM with
LogAperture can be reached over the network exactly as it could be without it. The agent opens no
network connection either, unless you start it with `--hub`, or set the Quarkus extension's
`quarkus.logaperture.hub.*`, to make it a [managed instance](../fleets/index.md). Then it connects out
to that one hub, and to nothing else, after checking the hub's key.

Every change starts with a JVM attach, on the same host or in the same container as the JVM: to the
application's JVM, or, for a fleet, to the hub's. [How it connects](architecture.md) shows the paths on
one server, on Kubernetes and on App Service, with and without a hub.

## A hub

A [LogAperture Hub](../fleets/index.md) changes the logging of every instance of a fleet, so it
deserves the care of anything that can change many servers at once.

- **The instances trust only the hub's pinned keys.** They check the hub by the SHA-256 of its
  public key, in place of a certificate authority, a host name or dates, and send nothing, not even
  the join token, to a server that shows another key. The hub proves it holds the matching private
  key in the TLS handshake, so a server that only copied the public key fails too
  ([How an instance knows it is the real hub](architecture.md#how-an-instance-knows-it-is-the-real-hub)). A spare key pinned from the start lets you
  replace a lost or exposed key without touching the instances.
- **The join token lets an instance in; it doesn't prove which instance it is.** One token serves
  all of a hub's fleets. Anyone who has it can join any fleet, see the fleet's settings, and answer
  reads in its name, but can't change a setting: changes come only from the hub. Keep the token as a
  secret, give it to instances as a file or an environment variable (never an argument), and replace
  it if it leaks: the hub closes the connections that used the old one.
- **Whoever can run commands as the hub's account can change every fleet.** `logctl` reaches the hub
  the way it reaches any JVM, on the hub's own host, as the hub's account. The hub has no accounts or
  passwords of its own.
- **A managed instance can't be changed locally.** `logctl` on its host refuses it, so a fleet's
  settings are the same everywhere. A read through the hub returns what the same command shows on
  one JVM, never logged messages.
- **The hub's records.** Every change, restore, empty start and deletion is recorded on the hub, with
  the operator and reason, and on each instance with `source=hub` ([Audit log](../reference/audit-log.md#changes-made-through-a-hub)).
  The operator is what the hub's host says: the user behind `sudo -u`, or else the account that ran
  `logctl`.
- **Backups hold settings, not secrets.** A backup has no key and no token. Back the keystore, its
  password file and the token file up apart from it, and more strictly.

## Who can use `logctl`

`logctl` reaches the agent through the JVM's **attach mechanism**, the same one `jcmd` and
debuggers use. It works only on the same machine, and only for the operating-system user the JVM
runs as. On Windows an Administrator, from an elevated command prompt, can also reach a JVM that
runs as a service under another account (see [Use logctl with a Windows
service](../how-to/windows-service.md)). LogAperture adds no accounts or passwords of its own:
whoever the operating system allows to attach to the JVM can use `logctl`, and nobody else can.

If you can already attach a debugger to the JVM, LogAperture gives you no access you didn't have.
The same holds for [`--target`](../how-to/several-instances.md): it reaches each instance through
`kubectl exec` or App Service's SSH, so it works only for someone who could already open a shell on the
instance and attach a debugger there.

`logctl attach` goes one step further than the other commands: it loads LogAperture's agent into a
JVM that doesn't have it. That is the same operation a debugger or `jcmd` can do, so it needs the same
right, and nothing more. The agent jar it loads is the one carried inside `logctl`, or one you name
with `--agent-jar`; `logctl` downloads nothing. The JVM keeps that jar open for as long as it runs, so
only the JVM's own user should be able to write to the directory it was put in. `logctl` checks that
for a directory under `/tmp`, and uses it only if you own it and no one else can write to it.

## What gets recorded

Every change is written to the [audit trail](../reference/audit-log.md): what changed, from what to
what, who (the JVM's user), why (`--reason`), and what made the change, whether `logctl`, a timer
running out, or a restart restoring `sticky` changes. Reverts are recorded as well as changes.

The audit trail goes to standard error, or to a file with `-Dlogaperture.audit.file`. In 1.0 it
is plain lines that anyone who can write the file can edit. Treat it as a record, not as evidence.
If you need a record the JVM's user can't change, ship the JVM's standard error off the machine
as it is written.

## What LogAperture won't do

- **Edit configuration the application owns.** `standalone.xml`, `logback.xml` and
  `logging.properties` are read, never written. Every change lives in LogAperture's own state
  file and can be undone with `reset`.
- **Hide events without saying so.** A `drop` rule lets a sample through, every dropped event is
  counted, and a summary is logged every 10 minutes. `trim` marks every trace it shortens. See
  [Rules](rules.md).
- **Let a library hide output.** A library's [recipe](../vendors/library-recipes.md) can only raise
  levels. A recipe that would lower one is skipped.
- **Break the application when it fails.** If a rule can't be evaluated, the event is logged as if
  the rule weren't there.

## Things to know

- **Raising a level can expose data.** Prefer a timed change (`for 30m`) for anything that might
  log sensitive data, so it can't be forgotten. The default for `set` is `for 4h` for this reason.
- **The vendor defaults file is configuration.** If the account the JVM runs as can write the
  file, or its directory, anyone who can run code as that account can change the baseline. `doctor`
  warns about it (`vendor-defaults.writable`).
- **Permissions inside LogAperture are not configurable in 1.0.** The agent checks a permission
  for each kind of operation (viewing, raising, lowering, making a change `sticky`, adding rules),
  but in 1.0 every permission is granted to whoever can attach. A refused operation exits with
  code 6. Restricting them, and lists of loggers no rule may touch, are planned.
