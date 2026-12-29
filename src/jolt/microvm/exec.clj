;; Command execution against a running VM: ssh exec with shell quoting and
;; the static nix devShell env, a throwing exec!, X11-forwarded exec, liveness
;; and info readers, and the install!/run-image! one-shots.
(ns jolt.microvm.exec
  (:require [jolt.microvm.dev-env :as dev-env]
            [jolt.microvm.platform :as platform]
            [jolt.microvm.ssh :as ssh]
            [jolt.microvm.seed :as seed]
            [jolt.microvm.host :as host]
            [jolt.microvm.preflight :as preflight]
            [jolt.microvm.rootfs :as rootfs]
            [jolt.microvm.vsock :as vsock]
            [clojure.string :as str]
            [clojure.data.json :as json])
  (:import [java.io File]))

(defn- shq
  "Single-quote a string for embedding in a shell command, escaping embedded
  single quotes so the reconstructed word is verbatim."
  [s]
  (str "'" (str/replace s "'" "'\\''") "'"))

(defn- exec-command
  "The remote shell command for a VM exec. When the VM carries :nix (a resolved
  flake devShell), the STATIC environment is exported directly: PATH, plus the
  devShell's own shellHook exports (jolt.microvm.dev-env), both extracted once
  at resolve time. The full nix-shell activation script is never re-sourced per
  exec, so the devShell cannot flake out mid-session, and its build scaffolding
  (builder, phases, a host-bound out, a TMPDIR that dies with the host shell) and
  LD_LIBRARY_PATH stay out of the guest. Falls back to sourcing the script only
  if the static env was not extracted."
  [vm command cwd]
  (let [cwd (or cwd (get-in vm [:opts :workspace-guest]) "/workspace")]
    (if-let [nix (:nix vm)]
      (let [static? (:path nix)
            env (if static?
                  (str "export PATH=" (shq (:path nix)) ":/bin:/usr/bin")
                  (str "source /etc/jolt/dev-env.sh && unset LD_LIBRARY_PATH"))
            extra (when static? (dev-env/export-lines (:env nix)))]
        (str (:bash nix) " -c "
             (shq (str env
                       (when (seq extra) (str " && " (str/join " && " extra)))
                       " && cd " (shq cwd) " && " command))))
      (str "cd " cwd " && " command))))

(defn exec
  "Run a command in the VM. Returns {:stdout :stderr :exit}, plus
  :interrupted? true when an :interrupt atom fired.
  opts: :cwd (default the workspace's guest path), :timeout-ms (default 300000),
  :interrupt (atom), :interrupt-poll-ms, :root? (run as root instead of the
  sandbox user)."
  [vm command & {:keys [cwd timeout-ms interrupt interrupt-poll-ms root?] :or {timeout-ms 300000}}]
  (ssh/ssh-exec (:ip vm) (:private-key-path vm) (:host-public-key vm)
            (exec-command vm command cwd)
            :timeout-ms timeout-ms :interrupt interrupt :interrupt-poll-ms interrupt-poll-ms
            :user (if root? "root" "sandbox")))

(defn exec!
  "Like exec but throws ex-info when the command exits non-zero (ex-data carries
  :stdout/:stderr/:exit) or is interrupted. Returns the result on success.
  opts: :cwd, :timeout-ms, :root? (run as root)."
  [vm command & {:keys [cwd timeout-ms root?] :or {timeout-ms 300000}}]
  (let [r (exec vm command :cwd cwd :timeout-ms timeout-ms :root? root?)]
    (when-not (zero? (or (:exit r) 1))
      (throw (ex-info (str (if (:interrupted? r) "interrupted" (str "command failed (" (:exit r) ")")) ": " command) r)))
    r))

(defn x11-exec
  "Run command in the VM with X11 forwarding to the host display. Blocks until
  the command exits. Uses a fresh ssh connection (not the ControlMaster mux,
  which was not started with -X). opts: :trusted? (use -Y instead of -X),
  :timeout-ms."
  [vm command & {:keys [trusted? timeout-ms] :or {timeout-ms 300000}}]
  (let [known (ssh/known-hosts-path! (:ip vm) (:host-public-key vm))]
    (try
      (let [argv (into-array String
                    (concat ["ssh" "-i" (:private-key-path vm)
                             (if trusted? "-Y" "-X")
                             "-o" "StrictHostKeyChecking=yes"
                             "-o" (str "UserKnownHostsFile=" known)
                             "-o" "BatchMode=yes"
                             "-o" "LogLevel=ERROR"
                             (str "sandbox@" (:ip vm))
                             command]))
            proc (.start (ProcessBuilder. argv))
            out (future (ssh/drain! (.getInputStream proc)))
            err (future (ssh/drain! (.getErrorStream proc)))]
        (if (.waitFor proc timeout-ms java.util.concurrent.TimeUnit/MILLISECONDS)
          {:stdout @out :stderr @err :exit (.exitValue proc)}
          (do (.destroyForcibly proc)
              (throw (ex-info "x11 command timed out" {:command command :timeout-ms timeout-ms})))))
      (finally (.delete (java.io.File. known))))))

(defn alive?
  "True while the VM's runner process is alive."
  [vm]
  (boolean (and (:process vm) (.isAlive (:process vm)))))

(defn info
  "Describe a VM: {:image :port :rootfs :workspace :mounts :running?}."
  [vm]
  {:image (:image vm)
   :port (:ip vm)
   :rootfs (:rootfs vm)
   :workspace (:workspace vm)
   :mounts (:mounts vm)
   :running? (alive? vm)})

;; No SCP/file-transfer surface: the sandbox is configured declaratively
;; (settings.json -> :packages / :nix-flake -> baked into the rootfs/dev-env
;; at boot). Dependencies are added by editing that config, never by copying
;; files into a running VM.

(defn install-image!
  "Install packages into the cached base for image (via its package manager);
  takes effect on the next start!. Returns :installed."
  [image packages & {:keys [cache-dir arch] :or {cache-dir (str (System/getProperty "user.home") "/.cache/jolt-microvm") arch nil}}]
  (seed/ensure-base! image cache-dir (vec packages) arch)
  :installed)

(defn install!
  "Install packages into the VM's cached base image (via its package manager);
  takes effect on the next start! (the running VM is a clone and won't see them until reboot!)."
  [vm & packages]
  (install-image! (:image vm) (vec packages)
                  :cache-dir (:cache-dir vm)
                  :arch (get-in vm [:opts :arch])))

(defn run-image!
  "One-shot: boot an image directly into a command (no SSH, no shell) and return
  {:stdout :stderr :exit}. Works for distroless and any other image whose rootfs
  contains the executable; no apk/sshd seeding happens. The guest command's
  exit code is the returned :exit.

  opts: :image (required), :cmd [exe arg...] (required), :arch, :cpus,
        :memory-mib, :cache-dir, :project-dir, :timeout-ms, :packages (packages
        to seed via the image's package manager before boot), :vsock (see
        jolt.microvm.vsock — host unix sockets surfaced to the guest over
        virtio-vsock, both directions)."
  [{:keys [image cmd arch cpus memory-mib cache-dir project-dir timeout-ms packages vsock]}]
  (preflight/check-or-throw! {:mode :exec})
  (when-not (seq cmd)
    (throw (ex-info "run-image! needs :cmd [exe arg...]" {:image image})))
  (let [cache-dir (or cache-dir (str (System/getProperty "user.home") "/.cache/jolt-microvm"))
        _ (when (seq packages) (seed/ensure-base! image cache-dir packages arch))
        rootfs (rootfs/prepare! image cache-dir arch)
        cfg {"mode" "exec"
             "rootfs_path" rootfs
             "cpus" (or cpus 1)
             "memory_mib" (or memory-mib 512)
             "exec" (vec cmd)
             "vsock" (vsock/normalize vsock)
             "init_binary" (host/krun-init-bin)}
        out-file (str (System/getProperty "java.io.tmpdir") "/jolt-vm-out-" (java.util.UUID/randomUUID))
        err-file (str (System/getProperty "java.io.tmpdir") "/jolt-vm-err-" (java.util.UUID/randomUUID))
        pb (ProcessBuilder. (vec (concat 
             (host/prlimit-nofile-argv (or memory-mib 512))
                                          [(host/jolt-bin) "run" "-m" "jolt.microvm.runner" (json/write-str cfg)])))
        _ (.directory pb (File. project-dir))
        env (.environment pb)
        _ (.put env "JOLT_SKIP_MIN_VERSION" "1")
        _ (when-let [dir (or (System/getenv "JOLT_LIBKRUN_DIR") "/tmp/libkrun/target/release")]
            (platform/prepend-lib-path! env dir))
        _ (when-let [dyld (host/dyld-fallback-path)]
            (.put env "DYLD_FALLBACK_LIBRARY_PATH" dyld))
        _ (.redirectOutput pb (File. out-file))
        _ (.redirectError pb (File. err-file))
        proc (.start pb)]
    (if (.waitFor proc (or timeout-ms 300000) java.util.concurrent.TimeUnit/MILLISECONDS)
      (let [exit (.exitValue proc)
            out (if (.exists (File. out-file)) (slurp out-file) "")
            err (if (.exists (File. err-file)) (slurp err-file) "")]
        (.delete (File. out-file))
        (.delete (File. err-file))
        {:stdout out :stderr err :exit exit})
      (do
        (.destroyForcibly proc)
        (.delete (File. out-file))
        (.delete (File. err-file))
        (throw (ex-info "VM command timed out" {:cmd cmd :timeout-ms timeout-ms}))))))
