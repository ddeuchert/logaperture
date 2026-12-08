# Attaching to a JVM whose working directory is on a network share

Status: **Signed off 2026-12-07** (decisions G1 to G7 below, every recommendation taken). Release `1.1.0`.

Parent specs: [`logctl-attach.md`](logctl-attach.md) (#10 platforms),
[`exec-fan-out.md`](exec-fan-out.md) (`--target appservice:`, E4),
[`instance-keyed-state.md`](instance-keyed-state.md) ("Facts checked on Azure", where this was found).
Tracking issue: [#468](https://github.com/ddeuchert/logaperture/issues/468).

## Functional summary

After this feature, the user will be able to:

- Run `logctl status`, `set`, `reset` and the other direct commands in an Azure App Service SSH console,
  against an application on App Service's built-in Java stack, and have them reach the application's JVM.
- Run `logctl --target appservice:<group>/<app> …` from their own machine and have every instance answer.
- Run `logctl attach` against such an application, to start LogAperture without restarting it.
- Do all of this without adding anything to the application's start command first.
- When `logctl` still can't attach, be told why, and that `-XX:+StartAttachListener` on the application's
  command avoids the problem.

Guide pages this changes: `how-to/several-instances.md` (what App Service needs),
`how-to/try-without-restart.md` (`logctl attach` on App Service), and the changelog.

Not part of this feature: hub-managed instances, which need no attach; Windows and macOS, where the
problem doesn't arise; any change to the agent.

## The problem

Every attach, by `logctl` or by the JDK's own `jcmd`, goes through the JVM's **attach listener**: a thread
that answers on a Unix socket, `/tmp/.java_pid<pid>`. HotSpot starts it on demand:

1. The attaching tool creates an empty trigger file, `.attach_pid<pid>`, in the JVM's working directory.
   It uses `/tmp` only if it can't create the file there.
2. The tool sends the JVM a `SIGQUIT`.
3. The JVM looks for the trigger in its working directory, then in `/tmp`. It starts the listener only if
   the file belongs to its own user or to root. A JVM that finds no trigger prints a thread dump instead.
4. The tool connects to the socket.

App Service's built-in Java stack starts the application in `/home/site/wwwroot`, on the CIFS share that
backs `/home`. On it, every file shows as owned by uid 65534 (`nobody`), whoever created it. So step 1
succeeds, step 3 finds the trigger and rejects it, and the attach times out. `logctl` then reports
"1 running JVM(s) could not be inspected". Checked on a B1 app on 2026-12-07:

- An identical JVM attached when started in `/tmp`, and didn't when started in `/home/site/wwwroot`.
- `jcmd` failed the same way.
- With `-XX:+StartAttachListener`, which starts the listener at JVM startup, everything worked.

## The fix

When a JVM's working directory is on such a share and its listener isn't running yet, `logctl` starts
the listener itself, with the trigger in `/tmp`, where it belongs to the right user. It then attaches as
usual: the JDK's attach finds the socket and connects, with no trigger of its own.

1. **Linux only.** Find the JVM's working directory (`/proc/<pid>/cwd`) and the file system it is on
   (`/proc/<pid>/mountinfo`, the longest mount point that contains it).
2. **Only on a network share whose file owners can't be trusted** (G1): `cifs`, `smb3` or `smbfs`.
   Everywhere else, nothing changes.
3. **Only if the listener isn't running:** if `/proc/<pid>/root/tmp/.java_pid<nspid>` exists, there is
   nothing to do. `<nspid>` is the JVM's own process id inside its container: the last value of `NSpid`
   in `/proc/<pid>/status`, as the JDK uses.
4. **Only if the JVM handles `SIGQUIT`** (G3): the `SIGQUIT` bit is set in `SigCgt` in
   `/proc/<pid>/status`. A JVM started with `-Xrs` doesn't, and for it `SIGQUIT` would end the process.
5. Remove a stale trigger from the working directory, if one is there. The JVM would find it first and
   reject it.
6. Create `/proc/<pid>/root/tmp/.attach_pid<nspid>`, send `SIGQUIT` with `kill -QUIT <pid>`, and wait up to
   5 s for the socket (G4). Then remove the trigger if this run created it, whether or not the socket
   appeared. A trigger that was already there belongs to another `logctl` attaching at the same time,
   which removes it itself.
7. Attach as before. If the socket didn't appear, or step 4 found no `SIGQUIT` handler, `logctl` doesn't
   try the JDK's own attach: on a share it could only fail the same way, after a trigger the JVM rejects,
   a second `SIGQUIT` and another 10.5 s. The attach fails as a refused attach does today, with the usual
   message plus one line giving the reason and the `-XX:+StartAttachListener` workaround (G5).

Once started, the listener runs for the rest of the JVM's life, so only the first attach to a JVM goes
through steps 5 and 6. Every later command finds the socket in step 3 and attaches directly. The check
itself reads a few small files under `/proc/<pid>`. A restarted application is a new JVM and needs the
steps once more. Other tools, such as `jcmd`, also attach without trouble once `logctl` has started the
listener.

## Decisions

| # | Decision | Options | Recommendation |
|---|---|---|---|
| G1 | When `logctl` steps in | (a) When the working directory is on `cifs`, `smb3` or `smbfs`. (b) Whenever the working directory, or a file created in it, isn't owned by the JVM's user or root. (c) Always on Linux, for every JVM without a listener. | **(a).** It is the case found, and it can be checked without writing anything. (b) would catch other odd file systems, but it would need a test file in the application's directory, or a guess from the directory's owner. (c) changes how every attach works for a case that is rare elsewhere. Another file system can be added to the list when it is found. |
| G2 | Where it applies | (a) Every attach `logctl` makes: discovery, every command, `--pid`, `logctl attach`, and the hub's own discovery. (b) Only `logctl attach`. | **(a).** The same JVM fails the same way for each of them, and one helper is called before each `VirtualMachine.attach`. |
| G3 | Guarding `SIGQUIT` | (a) Send it only when `SigCgt` shows the JVM handles it. (b) Send it always, as older JDKs did. | **(a).** A JVM started with `-Xrs` doesn't handle it, and the default action of `SIGQUIT` ends the process. The JDK's own attach makes the same check. |
| G4 | How long to wait for the socket | (a) 5 s. (b) The JDK's 10.5 s. | **(a).** On a JVM that is answering, the listener starts within milliseconds. The JDK's own attach still waits its full time after this. |
| G5 | When it still fails | (a) The usual message, plus one line: the working directory is on a network share, so start the application with `-XX:+StartAttachListener`. (b) The usual message only. | **(a).** It is the one thing the user can do about it. |
| G6 | If the trigger is rejected anyway | (a) Accept the thread dump that `SIGQUIT` then prints to the application's output. (b) Don't step in at all. | **(a).** The trigger is created by the same user as the JVM, or by root, which HotSpot accepts. A thread dump is noisy but harmless, and it is what a bare `kill -3` does anyway. |
| G7 | The guide | (a) Say it works on the built-in Java stack, and name `-XX:+StartAttachListener` as the fallback when it doesn't. (b) Tell every user to add the option. | **(a).** No one has to prepare their application, and the option is there for anyone `logctl` can't help. |

## Testing

- **Unit (`logaperture-cli`):** the helper against a fake `/proc` tree, through a seam for the root folder
  and for `kill`:
  - a working directory on `cifs` with no listener: a trigger in `tmp`, then one `kill`, then the trigger
    removed;
  - a listener already running: nothing done;
  - `ext4`, `nfs` and `overlay`: nothing done;
  - `SigCgt` without `SIGQUIT`: no `kill`, and the message names the option;
  - a trigger already in `tmp`: used, and left for the run that created it;
  - a stale trigger in the working directory: removed;
  - the socket never appearing: the trigger removed after the wait;
  - `NSpid` with two values: the inner one used in the paths;
  - the longest mount point chosen when mounts are nested;
  - the messages: a refused attach keeps its usual advice and adds the share line, and discovery's
    "could not be inspected" note adds it when one of those JVMs runs from a share.
- **On Azure:** the B1 test app without `-XX:+StartAttachListener`:
  - `logctl --target appservice:` reads and changes both instances;
  - `logctl attach` loads the agent into an app started without it;
  - `jcmd` works too once `logctl` has started the listener.
- **Linux, everywhere else:** the existing integration tests, unchanged, show nothing changes off a share.
