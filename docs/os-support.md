# OS Support

jolt-microvm supports three host platforms:

| Platform | Hypervisor | Status | Notes |
|---|---|---|---|
| Linux | KVM (`/dev/kvm`) | supported | full path: boot, SSH, TAP/dnsmasq/nftables networking, host-side package seeding |
| macOS | HVF | supported for exec/run-image; seeding + networking Linux-only | no `setsid(1)`; perl `POSIX::setsid` session prefix; host-side seeding fail-fasts with a clear message; TAP/dnsmasq/nftables are Linux-only |
| Windows | WHP (Windows Hypervisor Platform) | scaffolding, not yet supported | `libkrun.dll`/`libkrunfw.dll`; ControlMaster skipped; host-side seeding unsupported (fail-fast); networking still Linux-only |

## Verdict

This is not a libkrun limitation. libkrun 2.0 has Linux/KVM, macOS/HVF, and Windows/WHP backends, with `libkrun.dll` / `libkrunfw.dll` on Windows. The problem is that `jolt-microvm` is still a Linux-first, POSIX-shell-first host library:

- macOS is **already broken in `spawn_cmd.clj`** because it unconditionally prepends `setsid`, and macOS does not ship a `setsid` binary.
- Windows is **not supported at all yet**: `preflight` treats every non-macOS host as Linux, `which` uses `sh -c command -v`, `rootfs` uses `unshare`/`sudo`/`chroot`/`mount`, networking uses TAP + dnsmasq + nftables, and SSH enables `ControlMaster` which native Win32 OpenSSH does not implement.
- The current CI only runs `jolt test`; it does not exercise boot, networking, SSH, rootfs seeding, display, or input on any OS.

So the work is: **split host/platform assumptions out of the lifecycle, add Windows/macOS host backends, move package seeding into the guest for non-Linux hosts, and add real boot tests on self-hosted runners.**

---

## 1. The concrete blockers

| Area | Current assumption | Breaks on |
|---|---|---|
| `spawn_cmd/runner-argv` | always `["setsid" ...]` | **macOS** (`setsid` not installed by default), Windows |
| `host/which` | `sh -c "command -v ..."` | Windows without MSYS2/Cygwin |
| `preflight/check!` | `(if macos? ... :kvm)` → Windows gets `/dev/kvm` check | Windows |
| `preflight` jolt path | `~/.local/bin/jolt` | Windows |
| `preflight` `sudo` check | required for Alpine seeding | Windows/macOS |
| `spawn` env | `LD_LIBRARY_PATH`, `DYLD_FALLBACK_LIBRARY_PATH` | Windows needs DLL directory on `PATH` |
| `ssh/ssh-mux-args` | always `ControlMaster=auto`, `ControlPath`, `ControlPersist=120` | **native Win32 OpenSSH does not support ControlMaster** |
| `ssh/known_hosts_path!` | writes into `java.io.tmpdir` without normalizing Windows separators | Windows OpenSSH option parsing |
| `rootfs/cleanup!` | `rm -rf`, fallback `sudo rm -rf` | Windows, macOS without sudo |
| `rootfs/install-alpine-packages!` | executes musl loader + `apk` on the host | macOS/Windows — cannot execute Linux ELF |
| `rootfs/install-apt-packages!` | `chroot`, `mount --bind /dev`, `/proc`, `/sys` | macOS/Windows |
| `rootfs/install-dnf-packages!` | `dnf --installroot` on host | macOS/Windows |
| `rootfs/runner-cmdlines` | scans `/proc` | macOS/Windows |
| `net/net-up!` | TAP + dnsmasq + nftables + NAT | macOS/Windows |
| `nix/resolve!` | `clojure.java.shell/sh` and `command -v` | Windows |
| `keys/chmod!` | POSIX `PosixFilePermissions` | Windows |
| `exec/run-image!` | duplicates spawn env, only sets `LD_LIBRARY_PATH` | Windows |
| `daemon/attach!` | `jolt.pty`, Unix PTY | Windows needs ConPTY |
| `runner/raw-sink` | `Files/move` with `ATOMIC_MOVE` + `REPLACE_EXISTING` | Windows can fail if the reader holds the frame file |
| `display` default | `virgl-flags 1` = host EGL | Windows WHP likely needs NO_VIRGL / separate test |

---

## 2. Add a single platform module

Do **not** keep branching on `os.name` in five namespaces. Add `jolt.microvm.platform`:

```clojure
(ns jolt.microvm.platform
  (:require [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Files]))

(defn os-name [] (str/lower-case (or (System/getProperty "os.name") "")))
(defn windows? [] (str/includes? (os-name) "win"))
(defn macos?   [] (str/includes? (os-name) "mac"))
(defn linux?   [] (and (not (windows?)) (not (macos?))))
(defn host-os  [] (cond (windows?) :windows (macos?) :macos :else :linux))

(defn path-sep [] File/pathSeparator)
(defn path-list []
  (str/split (or (System/getenv "PATH") "")
             (re-pattern (java.util.regex.Pattern/quote (path-sep)))))

(defn executable? [^File f]
  (and (.isFile f)
       (or (windows?) (Files/isExecutable (.toPath f)))))

(defn which [cmd]
  (let [cmd (if (windows?)
              (str/replace cmd #"(?i)\.(exe|cmd|bat|com)$" "")
              cmd)
        names (if (windows?)
                (mapv #(str cmd %)
                      (str/split (or (System/getenv "PATHEXT")
                                     ".EXE;.CMD;.BAT;.COM")
                                 #";"))
                [cmd])]
    (some (fn [dir]
            (some (fn [nm]
                    (let [f (File. (str dir File/separator nm))]
                      (when (executable? f) (.getAbsolutePath f))))
                  names))
          (path-list))))

(defn temp-dir [] (System/getProperty "java.io.tmpdir"))

(defn default-cache-dir []
  (if (windows?)
    (or (System/getenv "LOCALAPPDATA")
        (str (System/getProperty "user.home") File/separator
             "AppData" File/separator "Local"))
    (str (System/getProperty "user.home") File/separator ".cache")))

(defn posix-perms? [] (not (windows?)))

(defn lib-path-key []
  (cond (windows?) "PATH"
        (macos?)  "DYLD_FALLBACK_LIBRARY_PATH"
        :else     "LD_LIBRARY_PATH"))

(defn prepend-lib-path! [^java.util.Map env dir]
  (let [k (lib-path-key)
        old (.get env k)]
    (.put env k (str dir (when (seq old) (str (path-sep) old))))))

(defn session-prefix []
  (cond
    (and (linux?) (which "setsid")) ["setsid"]
    ;; macOS has no setsid(1), but ships perl.
    (macos?) ["/usr/bin/perl" "-MPOSIX" "-e"
              "POSIX::setsid(); exec @ARGV" "--"]
    :else []))
```

Then change `spawn_cmd.clj` to accept the prefix:

```clojure
(defn runner-argv
  [session-prefix jolt-bin prlimit-argv config-json]
  (vec (concat session-prefix
               prlimit-argv
               [jolt-bin "run" "-m" "jolt.microvm.runner" config-json])))
```

`spawn.clj` calls:

```clojure
(spawn-cmd/runner-argv (platform/session-prefix) ...)
```

This alone fixes the immediate macOS `setsid: command not found` failure.

---

## 3. Fix spawn environment and Windows DLL loading

In `spawn/spawn-runner!` and `exec/run-image!`, replace the Linux/mac-only env logic with:

```clojure
(when-let [dir (or (System/getenv "JOLT_LIBKRUN_DIR")
                   (when (platform/linux?) "/tmp/libkrun/target/release"))]
  (platform/prepend-lib-path! env dir))
```

For Windows, `JOLT_LIBKRUN_DIR` must point at the directory containing `libkrun.dll` and `libkrunfw.dll`; `PATH` must contain it **before** the FFI library loads. `jolt.libkrun.probe/find-libkrun` and `find-libkrunfw` must search:

- `JOLT_LIBKRUN_DIR`
- `PATH`
- `System.loadLibrary`-style names:
  - Linux: `libkrun.so`, `libkrunfw.so`
  - macOS: `libkrun.dylib`, `libkrunfw.dylib`
  - Windows: `libkrun.dll`, `libkrunfw.dll`

Also `exec/run-image!` should stop duplicating spawn logic and reuse the same env helper.

---

## 4. Make preflight OS-aware and mode-aware

`preflight/check!` currently requires SSH and `sudo` even for `run-image!`, which uses neither. Split it:

```clojure
(check! {:mode :exec})   ; libkrun + libkrunfw + hypervisor + jolt
(check! {:mode :ssh})    ; + ssh + ssh-keygen
(check! {:mode :seed})   ; + whatever seeding backend is needed
```

Windows checks must include:

- `libkrun.dll`
- `libkrunfw.dll`
- **Windows Hypervisor Platform**, not `/dev/kvm`
- `ssh.exe` / `ssh-keygen.exe`
- no `sudo` requirement

Suggested Windows hypervisor message:

```text
Windows Hypervisor Platform not available
fix: Enable-WindowsOptionalFeature -Online -FeatureName HypervisorPlatform -All
     then reboot. Requires Windows x64 and WHP-capable hardware.
```

`preflight` should also report:

- `:nix-flake` unsupported on native Windows
- host-side package seeding unsupported on macOS/Windows unless the guest-seeder path is implemented
- platform-specific libkrun installation hints

---

## 5. SSH on Windows: disable ControlMaster

Native Win32 OpenSSH does not support `ControlMaster`. Every `ssh` call will fail with something like:

```text
getsockname failed: Not a socket
```

Change `ssh/ssh-mux-args`:

```clojure
(defn- ssh-mux-args [user host]
  (when-not platform/windows?
    ["-o" "ControlMaster=auto"
     "-o" (str "ControlPath=" (ssh-control-path user host))
     "-o" "ControlPersist=120"]))
```

And normalize paths passed to OpenSSH:

```clojure
(defn- ssh-path [p]
  (if platform/windows? (str/replace p "\\" "/") p))
```

Use `ssh-path` for `UserKnownHostsFile=` and `ControlPath=`. Also use `platform/which` to resolve `ssh` and `ssh-keygen` rather than assuming PATH resolution through a shell.

---

## 6. Rootfs and package seeding: the biggest port

This is the part that cannot be fixed by a few conditionals.

### What works cross-platform

- `rootfs/cp-r!` uses `java.nio.file.Files`, so it is close to portable.
- `rootfs/base!` can pull/unpack OCI layers on the host if `jolt.oci/unpack` handles Windows paths and symlinks.
- `rootfs/inject-*` only writes files and should work.

### What does not work

Executing `apk`, `apt-get`, or `dnf` **on the host** is Linux-only:

- `install-alpine-packages!` executes a Linux ELF musl loader. macOS and Windows cannot run it.
- `install-apt-packages!` needs `chroot` and Linux mount namespaces.
- `install-dnf-packages!` needs a Linux `dnf --installroot`.
- `cleanup!` shells out to `rm -rf`.

### Correct design

Replace host-side package execution with a **guest-side seeder VM**:

1. Pull/unpack the base rootfs on the host.
2. If `sshd` and requested packages are already present, skip seeding.
3. Otherwise boot the base rootfs once with `mode: "exec"` and run the image’s own package manager **inside the guest**:
   - Alpine: `/sbin/apk add ...`
   - Debian/Ubuntu: `/usr/bin/apt-get update && /usr/bin/apt-get install -y ...`
   - Fedora/RHEL: `/usr/bin/dnf install -y ...`
4. The VM writes to the rootfs through libkrun’s virtio-fs backend, so changes persist on the host.
5. Stop the seeder VM.

This requires:

- a reusable `boot/exec-once!` helper that does not require SSH;
- network available during seeding;
- a cache lock so concurrent `start!` calls seed once.

Until that exists, `ensure-base!` on macOS/Windows should fail fast with a clear message:

```text
image has no sshd and host-side package seeding is only supported on Linux.
Use a pre-seeded image, or run the guest-side seeder.
```

Do not let it fall through to `sudo chroot` on macOS and die with a confusing error.

### Windows OCI unpacking

Two additional issues:

- OCI layers can contain symlinks. Windows symlink creation requires Developer Mode or admin, unless libkrun’s WSL-symlink support is used.
- `Files/move` with `ATOMIC_MOVE` may throw `AtomicMoveNotSupportedException` on Windows.

Add a fallback:

```clojure
(try
  (Files/move staging base (into-array CopyOption [ATOMIC_MOVE]))
  (catch java.nio.file.AtomicMoveNotSupportedException _
    (Files/move staging base (into-array CopyOption []))))
```

And replace `cleanup!` on Windows with a Java recursive delete rather than `rm -rf`.

---

## 7. Networking: replace TAP/dnsmasq with a backend abstraction

Current `net/net-up!` is Linux-only:

- TAP device
- dnsmasq
- nftables
- NAT masquerade

libkrun does not expect Jolt to create a Linux TAP on macOS or Windows. The libkrun networking model is:

- Linux: TAP + dnsmasq is fine.
- macOS: virtio-net via `unixstream`/`unixgram` to `passt` or `gvproxy`, or vmnet-helper.
- Windows: libkrun’s Windows API uses a TCP virtio-net backend (`krun_add_net_tcp`), typically with gvproxy.

Refactor:

```clojure
(defmulti net-up!
  (fn [cache-dir opts]
    (:backend opts (platform/default-net-backend))))

(defmethod net-up! :tap ...)       ; current Linux implementation
(defmethod net-up! :gvproxy ...)   ; macOS/Windows
```

The runner config also needs to stop assuming `net_taps` always means TAP. Add a backend-neutral field:

```json
"net": {
  "backend": "tcp",
  "endpoint": "127.0.0.1:...",
  "mac": [...]
}
```

and have `jolt.libkrun` expose the Windows `krun_add_net_tcp` path.

### Egress allow-list

`:allow-domains` / `:allow-ports` / `:allow-cidrs` currently rely on nftables. That policy does **not** exist on macOS/Windows. Options:

1. Implement DNS/port policy in the userspace network proxy.
2. Or make `:egress` explicitly Linux-only for now and have preflight return a clear `:error` on macOS/Windows until the proxy supports it.

Do not silently ignore `:allow-domains` on Windows. That is a security regression.

---

## 8. Other platform fixes

### `keys.clj`

Guard POSIX permissions:

```clojure
(when (platform/posix-perms?)
  (chmod! key "rw-------"))
```

Use `platform/which` for `ssh-keygen`.

### `nix.clj`

- Replace `clojure.java.shell/sh` and `command -v` with `platform/which` + `ProcessBuilder`.
- On native Windows, reject `:nix-flake` with a clear error. Nix is not natively supported on Windows; the supported route is WSL2 or a pre-baked `/nix/store` in the guest image.
- `nix-system` should not produce a misleading `x86_64-windows` system for native Windows.

### `rootfs/runner-cmdlines`

`/proc` scanning is Linux-only. Use a platform-specific reaper:

- Linux: `/proc`
- macOS/Windows: skip or use `ProcessHandle`/`ps` equivalent.

At minimum, make `stale-session-dirs` unit-testable on all OS and have `reap-stale-session-dirs!` return `[]` on non-Linux rather than throwing.

### `daemon/attach!`

`jolt.pty` is Unix PTY. Windows needs ConPTY. Until that exists, `attach!` should throw a clear “interactive attach is not supported on Windows yet; use `exec`” error rather than failing deep in PTY setup.

### Runner display and input

- `raw-sink` should use a Windows-safe atomic replace. If `Files/move` fails because the reader has the destination open, retry or use a double-buffered filename.
- `poll-input!` currently swallows all exceptions (`(catch Exception _)`). Add a diagnostic path under `JOLT_RUNNER_LOG`; a Windows file-sharing failure will otherwise be invisible.
- Default `:virgl-flags` should be platform-aware. Do not assume host EGL works on Windows WHP; default to NO_VIRGL for the first Windows smoke test.

---

## 9. CI: split unit tests from boot tests

The current `jolt test` matrix is useful but cannot validate boot:

- GitHub-hosted Linux runners do not expose `/dev/kvm`.
- GitHub-hosted macOS runners generally do not expose HVF to third-party VMs.
- GitHub-hosted Windows runners do not expose WHP/nested virtualization.

So use two jobs.

### 9.1 Hosted unit matrix: all three OSes

Keep the existing matrix, but add:

- a **native Windows PowerShell** test step in addition to MSYS2, so `sh`-dependent bugs are caught;
- platform unit tests for:
  - `platform/which`
  - `spawn-cmd/runner-argv` prefix on each OS
  - `ssh` mux args disabled on Windows
  - `preflight` report shape per OS with injected probe results
  - `rootfs/stale-session-dirs` pure logic
  - `nofile`, `dev-env`, `guest-env`, `mounts`
  - `cleanup!` on a temp tree on Windows/macOS/Linux

Example skeleton:

```yaml
jobs:
  unit:
    strategy:
      fail-fast: false
      matrix:
        include:
          - os: ubuntu-latest
            shell: bash
          - os: macos-latest
            shell: bash
          - os: windows-latest
            shell: pwsh
    runs-on: ${{ matrix.os }}
    steps:
      - uses: actions/checkout@v4
      - name: Install jolt (unix)
        if: runner.os != 'Windows'
        run: curl -sL https://raw.githubusercontent.com/jolt-lang/jolt/main/install | bash -s -- --version 0.8.34
      - name: Install jolt (windows)
        if: runner.os == 'Windows'
        shell: pwsh
        run: |
          Invoke-WebRequest -Uri https://github.com/jolt-lang/jolt/releases/download/v0.8.34/jolt-v0.8.34-x86_64-windows.zip -OutFile jolt.zip
          Expand-Archive jolt.zip -DestinationPath .
          echo "$PWD\jolt-v0.8.34-x86_64-windows" >> $env:GITHUB_PATH
      - name: Unit tests
        run: jolt test
```

### 9.2 Self-hosted boot matrix: Linux KVM, macOS HVF, Windows WHP

Add a separate job with labels:

```yaml
  boot:
    needs: unit
    strategy:
      fail-fast: false
      matrix:
        include:
          - labels: [self-hosted, linux, x64, kvm]
            os: linux
          - labels: [self-hosted, macos, arm64, hvf]
            os: macos
          - labels: [self-hosted, windows, x64, whp]
            os: windows
    runs-on: ${{ matrix.labels }}
    steps:
      - uses: actions/checkout@v4
      - name: Preflight
        run: jolt run -m jolt.microvm.cli check
      - name: Boot smoke
        env:
          JOLT_MICROVM_BOOT: "1"
        run: jolt run test/jolt/microvm_smoke_test.clj
```

The smoke test should cover:

1. `run-image!` direct exec — no SSH, no network:
   ```clojure
   (vm/run-image! {:image "alpine:3.20"
                   :cmd ["/bin/sh" "-c" "echo ok"]
                   :timeout-ms 60000})
   ```
2. `start!` + `exec!` + `stop!` — SSH path:
   ```clojure
   (let [v (vm/start! {:image "alpine:3.20" ...})]
     (try
       (is (= "ok\n" (:stdout (vm/exec! v "echo ok"))))
       (finally (vm/stop! v))))
   ```
3. `install-image!` seeding — especially on macOS/Windows to validate the guest-side seeder.
4. Network smoke — guest can reach an allow-listed endpoint.
5. `check!` report — assert the platform-specific hypervisor key.

Run boot tests only when `JOLT_MICROVM_BOOT=1` so hosted `jolt test` does not try to boot.

---

## 10. Suggested order

1. **P0**: Add `platform.clj`; fix `spawn_cmd` `setsid`; fix Windows DLL path in spawn/run-image.
2. **P0**: Make preflight OS-aware and mode-aware; add WHP checks.
3. **P0**: Disable SSH ControlMaster on Windows; normalize SSH paths.
4. **P0**: Replace host-side package seeding with guest-side seeder, or fail fast on non-Linux with a clear message.
5. **P0**: Add network backend abstraction; Windows/macOS gvproxy/TCP path.
6. **P1**: Fix cleanup/copy/atomic-move on Windows; guard `chmod`; guard nix on Windows.
7. **P1**: Process-tree teardown on Windows; no `setsid`; use `ProcessHandle.descendants`.
8. **P1**: CI unit matrix all three OSes + self-hosted boot matrix all three hypervisors.
9. **P2**: ConPTY for `attach!`; Windows-safe display/input file replacement; egress policy on non-Linux.

The key point: **do not add Windows to the current CI matrix and call it supported until `run-image!` and `start!` actually boot on WHP.** The current CI is a compile/unit smoke test only; boot validation needs self-hosted runners with real KVM/HVF/WHP access.

---

## 3. Done in this branch (feat/os-support)

- `platform.clj`: path-list separator fixed (`File/pathSeparator`, not `File/separator`) — `which` and `prepend-lib-path!` correct on all OSes; `session-prefix` restores `setsid` on Linux, perl `POSIX::setsid` on macOS.
- `ssh.clj`: ControlMaster/ControlPath/ControlPersist skipped on Windows (Win32 OpenSSH has no control sockets).
- `exec/run-image!`: lib dir prepended via `platform/prepend-lib-path!` (correct key + separator per OS).
- `preflight`: `:exec` mode (skips ssh/keygen/sudo), Windows WHP check + Windows libkrun.dll hint.
- `rootfs/cleanup!`: Java recursive delete on Windows; `ATOMIC_MOVE` falls back to copy+delete.
- `seed`: fail-fast with a clear message on non-Linux hosts instead of chroot/sudo confusion.
- `nix.clj`: Windows guard off `sh -c command -v`.
- `daemon/attach!`: Unix-PTY guard on Windows.
- CI: `test/jolt/microvm_smoke_test.clj` boots a real Alpine VM on the Linux job (libkrun built in-step, KVM); unit matrix runs on Linux/macOS/Windows.

Still open: `net-up!` backend abstraction (TAP/dnsmasq/nftables are Linux-only), `runner-cmdlines` /proc scan, guest-side package seeder, ConPTY attach, virgl flag default, native PowerShell CI step.
