#!/usr/bin/env python3
# Copyright 2026 David Deuchert
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Driver for the LogAperture WildFly dev environment.

Standard library only — no venv, no requirements. Every subcommand is a thin
wrapper that runs the right `docker compose` / `mvn` command from the repo root
with the right environment. See doc/specs/wildfly-dev-environment.md.

    python3 dev/wildfly/wildflyctl.py up [--debug-suspend] [--sweep-seconds N] [--build]
                                         [--vendor-defaults FILE [--vendor-defaults-writable]]
    python3 dev/wildfly/wildflyctl.py deploy [PATH]
    python3 dev/wildfly/wildflyctl.py logctl -- debug org.acme.Foo for 30m
    python3 dev/wildfly/wildflyctl.py tail
    python3 dev/wildfly/wildflyctl.py down
"""

import argparse
import os
import re
import secrets
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent          # dev/wildfly/
REPO_ROOT = HERE.parent.parent
COMPOSE_FILE = HERE / "docker-compose.yml"
ENV_FILE = HERE / ".env"
DEPLOYMENTS = HERE / "deployments"
DEPLOYMENTS_PLAIN = HERE / "deployments-plain"   # the agent-less server's own (attach demo)
VENDOR_ACTIVE = HERE / "vendor" / ".active"      # mounted at CONTAINER_VENDOR_DIR
POM = REPO_ROOT / "pom.xml"

PROJECT = "logaperture"
SERVICE = "wildfly"
PLAIN_SERVICE = "wildfly-plain"                  # no agent: the dynamic-attach demo's target
PLAIN_CONTAINER = "logaperture-wildfly-plain"
CONTAINER_LOG = "/opt/jboss/wildfly/standalone/log/server.log"
CONTAINER_DEPLOY_DIR = "/opt/jboss/wildfly/standalone/deployments"
CONTAINER_VENDOR_DIR = "/opt/logaperture-vendor"
DEFAULT_IMAGE = "quay.io/wildfly/wildfly:26.1.3.Final-jdk17"

AGENT_JAR = REPO_ROOT / "logaperture-agent" / "target" / "logaperture-agent.jar"
CLI_JAR = REPO_ROOT / "logaperture-cli" / "target" / "logaperture-cli.jar"
SAMPLE_WAR = REPO_ROOT / "logaperture-sample-war" / "target" / "logaperture-sample-war.war"
HUB_JAR = REPO_ROOT / "logaperture-hub" / "target" / "logaperture-hub.jar"
HUB_ACTIVE = HERE / "hub" / ".active"            # the hub's keys, config and state; mounted at /opt/hub
HUB_JOIN = HERE / "hub" / ".join"                # the join token alone; mounted in WildFly at /opt/hub-join
HUB_SERVICE = "hub"
HUB_CONTAINER = "logaperture-hub"
DEFAULT_FLEET = "wildfly-dev"


# --- shelling out --------------------------------------------------------------

def run(cmd, *, check=True, capture=False, env=None):
    """Run a command, echoing it first. Returns the CompletedProcess."""
    print("+ " + " ".join(str(c) for c in cmd), file=sys.stderr)
    return subprocess.run(
        [str(c) for c in cmd],
        check=check,
        text=True,
        capture_output=capture,
        env=env,
    )


def compose(*args, check=True, capture=False, env=None):
    cmd = ["docker", "compose", "-p", PROJECT, "-f", COMPOSE_FILE, *args]
    return run(cmd, check=check, capture=capture, env=env)


def require_docker():
    if shutil.which("docker") is None:
        sys.exit("error: `docker` is not on PATH. Install Docker (you already need "
                 "it for `mvn verify`'s WildFly IT).")


def mvn(*args):
    mvn_exe = "mvn.cmd" if os.name == "nt" else "mvn"
    run([mvn_exe, "-q", *args], check=True)


# --- image-version drift -----------------------------------------------------

def pom_image():
    try:
        text = POM.read_text(encoding="utf-8")
    except OSError:
        return None
    m = re.search(r"<wildfly\.image>\s*(.+?)\s*</wildfly\.image>", text)
    return m.group(1) if m else None


def env_image():
    try:
        for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line.startswith("WILDFLY_IMAGE=") and not line.startswith("#"):
                return line.split("=", 1)[1].strip()
    except OSError:
        pass
    return None


def warn_on_image_drift():
    pom = pom_image()
    env = env_image()
    if pom and env and pom != env:
        print(
            "\n  warning: WildFly image drift\n"
            f"    dev/wildfly/.env : {env}\n"
            f"    pom.xml          : {pom}  (source of truth)\n"
            f"    fix: set WILDFLY_IMAGE={pom} in dev/wildfly/.env\n",
            file=sys.stderr,
        )


# --- build artifacts --------------------------------------------------------

# Source trees that feed each built artifact, as the transitive module
# closure of its pom.xml <dependency> blocks. There's no cheap way to ask
# Maven "which source dirs feed this jar" short of invoking the reactor
# itself, so this list is hand-kept in sync with those <dependency> blocks —
# the same trade-off this file already makes for WILDFLY_IMAGE (a narrow
# regex over pom.xml rather than an XML dependency).
AGENT_MODULES = ["logaperture-bridge", "logaperture-api", "logaperture-core",
                  "logaperture-adapter-logback", "logaperture-adapter-jul",
                  "logaperture-container-none", "logaperture-container-jbosslogmanager",
                  "logaperture-container-wildfly", "logaperture-container-quarkus",
                  "logaperture-control-jmx", "logaperture-agent"]
CLI_MODULES = ["logaperture-bridge", "logaperture-api", "logaperture-core",
               "logaperture-control-jmx", "logaperture-cli"]
SAMPLE_WAR_MODULES = ["logaperture-sample-war"]


def _newest_source_change(modules):
    """Latest modification time (Unix seconds) across `modules`' `src/`
    trees: the newer of (a) the latest commit touching them and (b) any
    uncommitted change to a tracked or untracked file under them, by that
    file's own mtime — so an edit made but not yet committed doesn't hide
    behind a stale commit timestamp. None if git can't answer at all (not a
    checkout, `git` missing) — staleness then just isn't checked.
    """
    paths = [f"{m}/src" for m in modules]
    latest = None
    log = run(["git", "log", "-1", "--format=%ct", "--", *paths], check=False, capture=True)
    if log.returncode == 0 and log.stdout.strip():
        latest = int(log.stdout.strip())
    status = run(["git", "status", "--porcelain", "--", *paths], check=False, capture=True)
    if status.returncode == 0:
        for line in status.stdout.splitlines():
            f = REPO_ROOT / line[3:].strip()
            if f.is_file():
                mtime = int(f.stat().st_mtime)
                latest = mtime if latest is None else max(latest, mtime)
    return latest


def _fmt_time(ts):
    return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts))


def warn_if_stale(jar, modules, rebuild_hint):
    """Non-fatal warning when `jar` predates a source change under
    `modules` — otherwise a container left running keeps executing
    yesterday's code with nothing on screen to say so, easy to mistake for a
    real regression (#46)."""
    if not jar.is_file():
        return
    src_time = _newest_source_change(modules)
    if src_time is None or jar.stat().st_mtime >= src_time:
        return
    print(
        f"\n  warning: {jar.relative_to(REPO_ROOT)} looks stale\n"
        f"    built            {_fmt_time(jar.stat().st_mtime)}\n"
        f"    source changed   {_fmt_time(src_time)}  (under {', '.join(modules)})\n"
        f"    fix: {rebuild_hint}\n",
        file=sys.stderr,
    )


def ensure_jars(build):
    missing = [p for p in (AGENT_JAR, CLI_JAR) if not p.is_file()]
    if build or missing:
        if missing and not build:
            print(f"note: building missing jar(s): {', '.join(p.name for p in missing)}",
                  file=sys.stderr)
        mvn("-pl", "logaperture-agent,logaperture-cli", "-am", "package", "-DskipTests")
    else:
        warn_if_stale(AGENT_JAR, AGENT_MODULES, "wildflyctl up --build")
        warn_if_stale(CLI_JAR, CLI_MODULES, "wildflyctl up --build")
    for p in (AGENT_JAR, CLI_JAR):
        if not p.is_file():
            sys.exit(f"error: expected {p} after build — did `mvn package` fail?")


def ensure_sample_war():
    if not SAMPLE_WAR.is_file():
        print("note: building logaperture-sample-war", file=sys.stderr)
        mvn("-pl", "logaperture-sample-war", "-am", "package", "-DskipTests")
    else:
        warn_if_stale(SAMPLE_WAR, SAMPLE_WAR_MODULES,
                       "mvn -pl logaperture-sample-war -am package -DskipTests")
    if not SAMPLE_WAR.is_file():
        sys.exit(f"error: expected {SAMPLE_WAR} after build")


def ensure_deployments_dir():
    """Create dev/wildfly/deployments and make it world-writable.

    The WildFly image runs as a non-root user (uid 1000 in-container). Under
    rootless Podman (e.g. Docker-via-Podman on Fedora) that uid is remapped to
    a subordinate host uid via /etc/subuid, so it won't match the host user who
    owns this checkout — the container's deployment scanner then fails boot
    with WFLYDS0039 "... is not writable", even though the bind mount itself
    succeeded. Under plain Docker the container uid usually *does* match the
    host user, so this is a no-op in effect there. Making the directory
    world-writable covers both cases without having to know which uid the
    container will run — or be remapped — as.
    """
    DEPLOYMENTS.mkdir(exist_ok=True)
    if os.name != "nt":
        DEPLOYMENTS.chmod(0o777)


def relabel_for_container(path):
    """Give a freshly-copied deployment archive the SELinux label the `:z`-
    mounted deployments dir expects the container to see.

    `:z` on the compose volume relabels the *directory* to container_file_t at
    mount time, but that doesn't make it a type-transition default — a file we
    (a host process) copy in afterward still gets the ambient user_tmp_t label,
    and the container's deployment scanner then fails with a plain
    java.io.FileNotFoundException: ... (Permission denied) reading it, distinct
    from the directory-level WFLYDS0039 "not writable" that ensure_deployments_dir
    covers. No-op where `chcon` isn't on PATH (SELinux not in play).
    """
    if os.name == "nt" or shutil.which("chcon") is None:
        return
    subprocess.run(["chcon", "-t", "container_file_t", str(path)], check=False)


def stage_vendor_defaults(path, writable):
    """Copy a vendor defaults file into dev/wildfly/vendor/.active and return the
    compose environment that makes the agent load it.

    .active is emptied every time, so an `up` without --vendor-defaults starts
    with none. A copy rather than a mount of the file's own directory keeps
    `:z` relabelling to a directory this environment owns, and lets `sed -i` or
    an editor replace the original without the container seeing it mid-run.

    Read-only by default, so `doctor`'s writable-file warning stays quiet; with
    `writable` the mount is rw and the copy world-writable, so the container's
    jboss user can write it under both plain Docker and rootless Podman (see
    ensure_deployments_dir for why the uid can't be known in advance).
    """
    if writable and path is None:
        sys.exit("error: --vendor-defaults-writable needs --vendor-defaults FILE")
    VENDOR_ACTIVE.mkdir(parents=True, exist_ok=True)
    for old in VENDOR_ACTIVE.iterdir():
        old.unlink()
    if os.name != "nt":
        VENDOR_ACTIVE.chmod(0o777 if writable else 0o755)
    if path is None:
        return {"LOGAPERTURE_AGENT_ARGS": "", "LOGAPERTURE_VENDOR_MOUNT_MODE": "ro"}

    src = Path(path).resolve()
    if not src.is_file():
        sys.exit(f"error: vendor defaults file not found: {path}")
    dst = VENDOR_ACTIVE / src.name
    shutil.copyfile(src, dst)
    if os.name != "nt":
        dst.chmod(0o666 if writable else 0o644)
    relabel_for_container(dst)
    container_path = f"{CONTAINER_VENDOR_DIR}/{src.name}"
    print(f"vendor defaults: {src} -> {container_path} ({'rw' if writable else 'ro'})",
          file=sys.stderr)
    return {"LOGAPERTURE_AGENT_ARGS": f"=--vendor-defaults={container_path}",
            "LOGAPERTURE_VENDOR_MOUNT_MODE": "rw" if writable else "ro"}


# --- readiness -------------------------------------------------------------

def truncate_server_log():
    """Clear server.log so booted()'s grep can't match a WFLYSRV0025 line from a
    previous boot — WildFly opens it in append mode, so it survives a restart."""
    compose("exec", "-T", SERVICE, "sh", "-c",
            f": > {CONTAINER_LOG} 2>/dev/null || true", check=False, capture=True)


def booted():
    r = compose("exec", "-T", SERVICE, "sh", "-c",
                f"grep -q WFLYSRV0025 {CONTAINER_LOG}",
                check=False, capture=True)
    return r.returncode == 0


def wait_for_boot(timeout=180):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if booted():
            return True
        time.sleep(3)
    return False


def rm_container_files(*paths):
    compose("exec", "-T", SERVICE, "rm", "-f", *paths, check=False, capture=True)


def await_container_file(path, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if compose("exec", "-T", SERVICE, "test", "-f", path,
                   check=False, capture=True).returncode == 0:
            return True
        time.sleep(2)
    return False


def logctl(args, check=False):
    return compose("exec", "-T", SERVICE, "java", "-jar", "/opt/logctl.jar", *args,
                   check=check)


# --- subcommands ----------------------------------------------------------

def cmd_up(a):
    require_docker()
    warn_on_image_drift()
    ensure_jars(a.build)
    ensure_deployments_dir()
    ensure_hub_join_dir()

    env = dict(os.environ)
    env["DEBUG_SUSPEND"] = "y" if a.debug_suspend else "n"
    env["LOGAPERTURE_SWEEP_SECONDS"] = str(a.sweep_seconds)
    env.update(stage_vendor_defaults(a.vendor_defaults, a.vendor_defaults_writable))
    if a.hub:
        hub_args = start_hub(a.hub, a.build)
        vendor = env["LOGAPERTURE_AGENT_ARGS"]
        env["LOGAPERTURE_AGENT_ARGS"] = "=" + ",".join(
            part for part in (vendor[1:] if vendor else "", hub_args) if part)

    # The agent reads the vendor file and the hub settings only at startup, and
    # an edited file under the same name leaves the compose config unchanged — so
    # recreate whenever either is given, or `up` would keep running the old ones.
    if a.vendor_defaults or a.hub:
        compose("up", "-d", "--force-recreate", SERVICE, env=env)
    else:
        compose("up", "-d", SERVICE, env=env)

    if a.debug_suspend:
        print(
            "\nWildFly started with suspend=y — the JVM is paused before premain.\n"
            "Attach VSCode 'Attach to WildFly — premain (8787)' now — NOT the plain\n"
            "'Attach to WildFly (8787)', whose pre-launch task would recreate the\n"
            "container without suspend. The server proceeds once the debugger connects.\n",
            file=sys.stderr)
        return

    truncate_server_log()
    print("\nwaiting for a clean boot (WFLYSRV0025)…", file=sys.stderr)
    if wait_for_boot():
        print("WildFly is up.\n"
              "  app:        http://localhost:8080/\n"
              "  management: http://localhost:9990/\n"
              "  debug:      attach VSCode 'Attach to WildFly (8787)'\n"
              "  logs:       python3 dev/wildfly/wildflyctl.py tail\n", file=sys.stderr)
    else:
        sys.exit("error: WildFly did not report a clean boot in time — check "
                 "`python3 dev/wildfly/wildflyctl.py tail`.")


def ensure_hub_join_dir():
    """The WildFly service always mounts ./hub/.join, so it must exist even without --hub."""
    HUB_JOIN.mkdir(parents=True, exist_ok=True)
    relabel_for_container(HUB_JOIN)


def start_hub(fleet, build):
    """Start the dev hub (doc/specs/hub-wildfly.md W7), set up its storage the first time, and return the
    agent arguments that make WildFly a managed node of `fleet`.

    The keys, token and state are made once, in dev/wildfly/hub/.active, and kept across `down`, as a real
    hub's are; delete that folder to start afresh. The hub runs as the image's jboss user, whose uid isn't
    known here, so its folder is world-writable (see ensure_deployments_dir).
    """
    if build or not HUB_JAR.is_file():
        mvn("-pl", "logaperture-hub", "-am", "package", "-DskipTests")
    HUB_ACTIVE.mkdir(parents=True, exist_ok=True)
    (HUB_ACTIVE / "state").mkdir(exist_ok=True)
    keystore = HUB_ACTIVE / "hub.p12"
    if not keystore.is_file():
        # The hub reads the keystore's password from this file (hub.conf), so it is stored; it is passed to
        # keytool by file too, so run() never echoes it.
        password_file = HUB_ACTIVE / "hub.p12.password"
        password_file.write_text(secrets.token_urlsafe(24) + "\n")
        keytool = shutil.which("keytool") or sys.exit("error: keytool (from a JDK) is needed to make the hub's key")
        run([keytool, "-genkeypair", "-alias", "hub", "-keyalg", "EC", "-groupname", "secp256r1",
             "-dname", "CN=wildfly-dev-hub", "-validity", "3650", "-storetype", "PKCS12",
             "-keystore", keystore, "-storepass:file", password_file], capture=True)
        (HUB_ACTIVE / "join-tokens").write_text(secrets.token_urlsafe(24) + "\n")
        (HUB_ACTIVE / "hub.conf").write_text(
            "name=wildfly-dev-hub\n"
            "listen=0.0.0.0:8443\n"
            "tls.keystore=hub.p12\n"
            "tls.keystore.password-file=hub.p12.password\n"
            "storage=/opt/hub/state\n"
            "tokens.file=join-tokens\n"
            "poll.hold=5s\n")
    if os.name != "nt":
        for path in [HUB_ACTIVE, *HUB_ACTIVE.rglob("*")]:
            path.chmod(0o777 if path.is_dir() else 0o666)
    relabel_for_container(HUB_ACTIVE)
    shutil.copyfile(HUB_ACTIVE / "join-tokens", HUB_JOIN / "join")
    if os.name != "nt":
        (HUB_JOIN / "join").chmod(0o644)

    compose("--profile", "hub", "up", "-d", HUB_SERVICE)
    pin = None
    deadline = time.monotonic() + 60
    while pin is None and time.monotonic() < deadline:
        logs = run(["docker", "logs", HUB_CONTAINER], check=False, capture=True)
        found = re.findall(r"key pin (sha256/\S+)", (logs.stdout or "") + (logs.stderr or ""))
        pin = found[-1] if found else None
        if pin is None:
            time.sleep(1)
    if pin is None:
        sys.exit(f"error: the hub didn't start — check `docker logs {HUB_CONTAINER}`.")

    # A new hub waits in maintenance until its storage is set up and it is told to serve; one restarting
    # on its own storage serves at once (guide/fleets/set-up-a-hub.md step 6).
    status = None
    deadline = time.monotonic() + 60
    while status is None and time.monotonic() < deadline:
        r = hub_logctl(["hub", "status"], capture=True)
        if r.returncode == 0 or "maintenance" in (r.stdout or ""):
            status = r.stdout or ""
        else:
            time.sleep(1)
    if status is None:
        sys.exit("error: `logctl hub status` didn't reach the hub — check "
                 f"`docker logs {HUB_CONTAINER}`.")
    if "not set up" in status:
        hub_logctl(["hub", "setup", "--yes"], check=True)
    if "maintenance" in status.splitlines()[0]:
        hub_logctl(["hub", "serve"], check=True)
    print(f"hub: {HUB_CONTAINER} serving fleet {fleet} on hub:8443, pin {pin}", file=sys.stderr)
    return f"--hub=https://hub:8443/?fleet={fleet},--hub-pin={pin},--hub-token-file=/opt/hub-join/join"


def hub_logctl(args, check=False, capture=False):
    return run(["docker", "exec", HUB_CONTAINER, "java", "-jar", "/opt/logctl.jar", *args],
               check=check, capture=capture)


def cmd_hub(a):
    require_docker()
    args = a.args
    if args and args[0] == "--":
        args = args[1:]
    if not args:
        sys.exit(f"usage: wildflyctl hub -- <logctl args>   e.g. -- --fleet {DEFAULT_FLEET} set logger "
                 "org.logaperture.sample DEBUG for 10m")
    sys.exit(hub_logctl(args).returncode)


def cmd_plain_up(a):
    """(Re)create the agent-less WildFly with the sample WAR, and wait until the app answers.

    Always a fresh container: an attach lasts until the JVM stops, so a server that was attached to
    cannot be reset, only replaced. Not started by `up`.
    """
    require_docker()
    if not CLI_JAR.is_file():
        mvn("-pl", "logaperture-cli", "-am", "package", "-DskipTests")
    ensure_sample_war()
    compose("--profile", "attach-demo", "rm", "-sf", PLAIN_SERVICE, check=False)
    if DEPLOYMENTS_PLAIN.exists():
        shutil.rmtree(DEPLOYMENTS_PLAIN)
    DEPLOYMENTS_PLAIN.mkdir()
    if os.name != "nt":
        DEPLOYMENTS_PLAIN.chmod(0o777)    # see ensure_deployments_dir
    dest = DEPLOYMENTS_PLAIN / SAMPLE_WAR.name
    shutil.copy2(SAMPLE_WAR, dest)
    relabel_for_container(dest)
    compose("--profile", "attach-demo", "up", "-d", "--force-recreate", PLAIN_SERVICE)

    deployed = f"{CONTAINER_DEPLOY_DIR}/{SAMPLE_WAR.name}.deployed"
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        if run(["docker", "exec", PLAIN_CONTAINER, "test", "-f", deployed],
               check=False, capture=True).returncode == 0:
            print("agent-less WildFly is up: http://localhost:8081/", file=sys.stderr)
            return
        time.sleep(2)
    sys.exit("error: the agent-less WildFly did not deploy the sample in time — "
             f"check `docker logs {PLAIN_CONTAINER}`.")


def cmd_plain_down(a):
    require_docker()
    compose("--profile", "attach-demo", "rm", "-sf", PLAIN_SERVICE)
    if DEPLOYMENTS_PLAIN.exists():
        shutil.rmtree(DEPLOYMENTS_PLAIN)


def cmd_down(a):
    require_docker()
    # --profile: the agent-less server is under a profile, which `down` otherwise skips, leaving
    # the project network in use.
    compose("--profile", "attach-demo", "--profile", "hub", "down")
    if DEPLOYMENTS_PLAIN.exists():
        shutil.rmtree(DEPLOYMENTS_PLAIN)


def cmd_restart_agent(a):
    require_docker()
    ensure_jars(build=True)
    env = dict(os.environ)
    env.update(stage_vendor_defaults(a.vendor_defaults, a.vendor_defaults_writable))
    # Recreate rather than `compose restart`: a plain restart re-runs the
    # container command against the same filesystem, which (absent the compose
    # file's grep guard) would append the JAVA_OPTS block to standalone.conf a
    # second time. Recreate also gives a fresh server.log for wait_for_boot().
    # Comes back in normal (non-suspend) mode.
    compose("up", "-d", "--force-recreate", SERVICE, env=env)
    truncate_server_log()
    if wait_for_boot():
        print("WildFly recreated with the rebuilt agent (normal mode).", file=sys.stderr)
    else:
        sys.exit("error: WildFly did not come back cleanly — check `wildflyctl tail`.")


def cmd_deploy(a):
    require_docker()
    if a.path:
        src = Path(a.path).resolve()
        if not src.is_file():
            sys.exit(f"error: no such file: {src}")
    else:
        ensure_sample_war()
        src = SAMPLE_WAR

    ensure_deployments_dir()
    dest = DEPLOYMENTS / src.name
    base = f"{CONTAINER_DEPLOY_DIR}/{src.name}"
    deployed, failed = f"{base}.deployed", f"{base}.failed"

    # A redeploy of the same archive: undeploy the old content, then clear the
    # scanner's status markers. Otherwise the poll below can match the previous
    # deploy's `.deployed` (or a stale `.failed`) before the scanner has even
    # noticed the new bytes. Mirrors WildFlyContainerIT.redeployProbeWar.
    if dest.exists():
        dest.unlink()
        await_container_file(f"{base}.undeployed", 30)
    rm_container_files(deployed, failed, f"{base}.undeployed",
                       f"{base}.isdeploying", f"{base}.pending")

    shutil.copy2(src, dest)
    relabel_for_container(dest)
    print(f"copied {src.name} -> dev/wildfly/deployments/", file=sys.stderr)

    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        if compose("exec", "-T", SERVICE, "test", "-f", deployed,
                   check=False, capture=True).returncode == 0:
            print(f"{src.name} deployed.", file=sys.stderr)
            return
        if compose("exec", "-T", SERVICE, "test", "-f", failed,
                   check=False, capture=True).returncode == 0:
            sys.exit(f"error: {src.name} failed to deploy — check `wildflyctl tail`.")
        time.sleep(2)
    sys.exit(f"error: {src.name} did not deploy in time — check `wildflyctl tail`.")


def cmd_undeploy(a):
    require_docker()
    name = a.name or SAMPLE_WAR.name
    if not name.endswith(".war") and not name.endswith(".ear") and not name.endswith(".jar"):
        name += ".war"
    archive = DEPLOYMENTS / name
    if archive.exists():
        archive.unlink()
        print(f"removed dev/wildfly/deployments/{name}", file=sys.stderr)
    if await_container_file(f"{CONTAINER_DEPLOY_DIR}/{name}.undeployed", 60):
        print(f"{name} undeployed.", file=sys.stderr)
    else:
        print(f"note: no .undeployed marker for {name} — it may not have been deployed.",
              file=sys.stderr)


def cmd_logctl(a):
    require_docker()
    args = a.args
    if args and args[0] == "--":
        args = args[1:]
    if not args:
        sys.exit("usage: wildflyctl logctl -- <logctl args>   e.g. -- levels org.jboss")
    r = logctl(args, check=False)
    sys.exit(r.returncode)


def cmd_tail(a):
    require_docker()
    compose("logs", "-f", "--tail", str(a.lines), SERVICE, check=False)


def cmd_status(a):
    require_docker()
    warn_on_image_drift()
    warn_if_stale(AGENT_JAR, AGENT_MODULES, "wildflyctl up --build")
    warn_if_stale(CLI_JAR, CLI_MODULES, "wildflyctl up --build")
    compose("ps", check=False)
    print("\n--- logctl status ---", file=sys.stderr)
    logctl(["status"], check=False)


# --- arg parsing ----------------------------------------------------------

def add_vendor_arguments(parser):
    parser.add_argument("--vendor-defaults", metavar="FILE",
                        help="start the agent with this vendor defaults file (copied in, "
                             "read-only); without it, none")
    parser.add_argument("--vendor-defaults-writable", action="store_true",
                        help="mount the vendor defaults file writable by the server, to "
                             "try doctor's writable-file warning")


def build_parser():
    p = argparse.ArgumentParser(
        prog="wildflyctl",
        description="Drive the LogAperture WildFly dev environment.")
    sub = p.add_subparsers(dest="cmd", required=True)

    up = sub.add_parser("up", help="start WildFly with the agent attached")
    up.add_argument("--debug-suspend", action="store_true",
                    help="boot with suspend=y so premain can be breakpointed")
    up.add_argument("--sweep-seconds", type=int, default=5,
                    help="logaperture.sweep.seconds (default 5)")
    up.add_argument("--build", action="store_true",
                    help="rebuild the agent + CLI jars first")
    up.add_argument("--hub", nargs="?", const=DEFAULT_FLEET, metavar="FLEET",
                    help=f"also start a LogAperture Hub and make WildFly a managed node of FLEET "
                         f"(default {DEFAULT_FLEET}); then use `wildflyctl hub -- --fleet FLEET …`")
    add_vendor_arguments(up)
    up.set_defaults(func=cmd_up)

    sub.add_parser("plain-up", help="(re)start the agent-less WildFly on :8081 (attach demo)"
                   ).set_defaults(func=cmd_plain_up)
    sub.add_parser("plain-down", help="remove the agent-less WildFly"
                   ).set_defaults(func=cmd_plain_down)

    down = sub.add_parser("down", help="stop and remove the container")
    down.set_defaults(func=cmd_down)

    ra = sub.add_parser("restart-agent", help="rebuild the agent jar and restart WildFly")
    add_vendor_arguments(ra)
    ra.set_defaults(func=cmd_restart_agent)

    dep = sub.add_parser("deploy", help="deploy a WAR (default: the sample)")
    dep.add_argument("path", nargs="?", help="path to a .war/.ear (default: logaperture-sample-war)")
    dep.set_defaults(func=cmd_deploy)

    und = sub.add_parser("undeploy", help="undeploy an archive (default: the sample)")
    und.add_argument("name", nargs="?", help="archive name (default: logaperture-sample-war.war)")
    und.set_defaults(func=cmd_undeploy)

    hb = sub.add_parser("hub", help="run logctl in the hub's container (args after --), after up --hub")
    hb.add_argument("args", nargs=argparse.REMAINDER)
    hb.set_defaults(func=cmd_hub)

    lc = sub.add_parser("logctl", help="run logctl inside the container (args after --)")
    lc.add_argument("args", nargs=argparse.REMAINDER)
    lc.set_defaults(func=cmd_logctl)

    tl = sub.add_parser("tail", help="follow the server log")
    tl.add_argument("--lines", type=int, default=80, help="initial lines (default 80)")
    tl.set_defaults(func=cmd_tail)

    st = sub.add_parser("status", help="container state + logctl status")
    st.set_defaults(func=cmd_status)

    return p


def main(argv=None):
    args = build_parser().parse_args(argv)
    try:
        args.func(args)
    except subprocess.CalledProcessError as e:
        sys.exit(e.returncode or 1)
    except KeyboardInterrupt:
        sys.exit(130)


if __name__ == "__main__":
    main()
