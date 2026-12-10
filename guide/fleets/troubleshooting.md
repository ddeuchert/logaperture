# Troubleshooting a fleet

## An instance doesn't appear in its fleet

Look at the instance's standard error. It says once that it is managed, and again whenever its
connection changes.

**Wrong pin.** The instance refuses the hub before sending it the token:

```
[logaperture] LogAperture 1.1.0-alpha.2-SNAPSHOT active (JVM): managed by hub 10.1.0.4:8443, fleet orders
[logaperture] not connected to hub 10.1.0.4:8443: The hub's key (sha256/ZGQGxOfEJYQX9tmBXPnjLZWihRy17XIHgiDORq4h69I=) isn't one of the pinned keys.
```

Copy the pin from `logctl hub status` on the hub's host. If the hub's key was replaced, the instances
need the new key's pin, unless it was the spare they already pin.

**Wrong or old token.** The hub refuses the instance:

```
[logaperture] LogAperture 1.1.0-alpha.2-SNAPSHOT active (JVM): managed by hub 10.1.0.4:8443, fleet orders
[logaperture] not connected to hub 10.1.0.4:8443: The join token isn't one hub prod-hub accepts. (bad-token)
```

The hub logs the refusal too, at most once a minute for each address:

```
2026-12-06T05:46:31.250942144Z logaperture-hub: refused a node at 127.0.0.1 (bad-token): The join token isn't one hub prod-hub accepts.
```

Check the instance's token file or variable against the hub's token file.

**No line at all after "managed by hub".** The instance can't reach the hub: check the address and
port in `--hub`, and the firewalls between them. It keeps retrying, waiting up to 30 seconds between
tries.

**A fleet name with a typo** creates a new fleet. `logctl list fleets` warns about fleets whose names
are close.

## Several WildFly servers show the same name

Servers on one host show under the host's name unless each has its own `jboss.node.name`. Start each
with `-Djboss.node.name=<name>`, or `-Dlogaperture.instanceId=<name>`. See
[Name each instance](managed-instances.md#name-each-instance).

## An instance stays `out of date`

It didn't confirm the change within `--wait`. If it is disconnected, the row says since when; it takes
the fleet's settings when it connects again. If it is connected, run `logctl --fleet <name> doctor
--node <name>`: its `hub.connection` and `hub.settings` checks say what it holds and what it couldn't
apply ([Doctor checks](../reference/doctor-checks.md#hubconnection)).

## A change shows `partly`

The instance applied the fleet's other settings, and the row says which one it couldn't, and why:
for example a rule its logging library doesn't support. The setting stays in the fleet, for the
instances that can apply it.

## The hub is in maintenance, or a fleet is unavailable

`logctl hub status` says why, and how to repair it. See [Repair a hub](repair.md).

## `logctl` says no hub is running

`logctl` finds a hub as it finds any JVM: on this host, running as your account. Run it as the hub's
account, for example with `sudo -u logaperture-hub`. In a Kubernetes pod, run it with `kubectl exec`
in the hub's pod.
