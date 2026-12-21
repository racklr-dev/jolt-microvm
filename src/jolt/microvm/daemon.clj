;; Daemon mode + interactive attach: boot a glibc image with the jolt-exec
;; daemon as its entrypoint (no SSH/shell) and forward a host port, or attach
;; an interactive pty SSH session to a running VM.
(ns jolt.microvm.daemon
  (:require [jolt.microvm.preflight :as preflight]
            [jolt.microvm.platform :as platform]
            [jolt.microvm.rootfs :as rootfs]
            [jolt.microvm.net :as net]
            [jolt.microvm.spawn :as spawn]
            [jolt.microvm.ssh :as ssh]
            [jolt.exec.client :as exec-client]
            [jolt.exec.bundle :as exec-bundle]
            [jolt.microvm.deps :as guest-deps]
            [jolt.pty :as pty]
            [jolt.tapmasq :as masq]))

(defn start-daemon!
  "Boot a glibc image with the jolt-exec daemon as its entrypoint (no SSH/shell),
  forward a host port to the daemon, and wait until it accepts connections.
  Returns {:port :rootfs :process :image :daemon-port}. Run commands with
  daemon-exec / daemon-run (or jolt.exec.client directly).

  opts: :image (glibc image, e.g. gcr.io/distroless/python3-debian13),
  :daemon-binary (path to the compiled exec-daemon), :daemon-port (guest port,
  default 8080), :ssh-port (host port, default ephemeral), :arch, :cpus,
  :memory-mib, :cache-dir, :project-dir."
  [{:keys [image daemon-binary daemon-port arch cpus memory-mib cache-dir project-dir]}]
  (preflight/check-or-throw!)
  (when-not (and daemon-binary (.exists (java.io.File. daemon-binary)))
    (throw (ex-info "daemon-binary not found — build it: jolt build -m jolt.exec.daemon -o exec-daemon"
                    {:daemon-binary daemon-binary})))
  (let [cache-dir (or cache-dir (str (System/getProperty "user.home") "/.cache/jolt-microvm"))
        rootfs (rootfs/prepare! image cache-dir arch)
        guest-port (or daemon-port 8080)
        guest-exe (exec-bundle/bundle-daemon! daemon-binary rootfs
                                    :shared-libs (:shared-libs (guest-deps/guest-deps project-dir)))
        net (net/net-up! cache-dir)
        cfg {"rootfs_path" rootfs
             "cpus" (or cpus 2)
             "memory_mib" (or memory-mib 512)
             "exec" [guest-exe (str guest-port)]
             "net_taps" [{"id" "eth0" "tap" (:tap net) "mac" (mapv int (:mac-bytes net))}]
             "dhcp" true}
        proc (spawn/spawn-runner! project-dir cfg)]
    (try
      (let [ip (masq/wait-lease (:lease-file net) (:mac-str net) 60000)]
        (net/wait-for-tcp! ip guest-port 30000)
        {:ip ip :rootfs rootfs :process proc :image image :daemon-port guest-port
         :tap (:tap net) :lease-file (:lease-file net) :pid-file (:pid-file net)})
      (catch Exception e
        (.destroyForcibly proc)
        (net/net-down! net)
        (throw e)))))

(defn daemon-exec
  "Run a shell command via the in-guest exec daemon. Returns {:stdout :stderr :exit}."
  [d command & {:keys [cwd timeout-ms] :or {cwd "/" timeout-ms 30000}}]
  (exec-client/exec (:ip d) (:daemon-port d)
                    {"cmd" command "cwd" cwd "timeout_ms" timeout-ms}))

(defn daemon-run
  "Run a direct argv (no shell) via the in-guest exec daemon. distroless-safe."
  [d argv & {:keys [cwd timeout-ms] :or {cwd "/" timeout-ms 30000}}]
  (exec-client/exec (:ip d) (:daemon-port d)
                    {"argv" (vec argv) "cwd" cwd "timeout_ms" timeout-ms}))

(defn stop-daemon!
  "Stop a daemon-mode VM (the runner process is the guest's lifetime)."
  [d]
  (when (.isAlive (:process d)) (.destroyForcibly (:process d)))
  (net/net-down! {:tap (:tap d) :pid-file (:pid-file d)})
  :stopped)

(defn attach!
  "Attach an interactive SSH session to the running VM over an isolated pty
  (console relay). Blocks until the session exits; returns its exit status.
  The guest host key is pinned, and the host terminal size is applied to the
  pty."
  [vm]
  (when (jolt.microvm.platform/windows?)
    (throw (ex-info "interactive attach is not supported on Windows yet (jolt.pty is Unix PTY); use exec" {:vm vm})))
  (let [known (ssh/known-hosts-path! (:ip vm) (:host-public-key vm))
        p (pty/open-pty!)]
    (try
      ;; Raw secondary: no local echo/canonical, so ssh requests ECHO=0 remotely
      ;; and the host terminal's own echo is the single echo.
      (pty/make-raw! (:secondary-fd p))
      (let [child (pty/spawn-secondary!
                   p ["ssh" "-i" (:private-key-path vm)
                      "-p" "22"
                      "-o" "StrictHostKeyChecking=yes"
                      "-o" (str "UserKnownHostsFile=" known)
                      "-o" "BatchMode=yes"
                      "-o" "LogLevel=ERROR"
                      "-t"
                      (str "sandbox@" (:ip vm))])]
        (pty/relay! p child))
      (finally
        (pty/close-pty! p)
        (.delete (java.io.File. known))))))
