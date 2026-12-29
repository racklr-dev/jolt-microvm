;; jolt.microvm — run commands inside an OCI-image-backed libkrun microVM over
;; SSH. This namespace is the public facade plus the lifecycle (the VM record,
;; start!/stop!/with-vm/reboot!); every other category lives in its own module
;; under jolt.microvm.* and is re-exported at the bottom so the historical
;; jolt.microvm/<fn> API is unchanged. Each module is under 500 code lines.
(ns jolt.microvm
  (:require [jolt.microvm.host :as host]
            [jolt.microvm.preflight :as preflight]
            [jolt.microvm.ssh :as ssh]
            [jolt.microvm.seed :as seed]
            [jolt.microvm.mounts :as mounts]
            [jolt.microvm.net :as net]
            [jolt.microvm.spawn :as spawn]
            [jolt.microvm.input :as input]
            [jolt.microvm.exec :as exec-api]
            [jolt.microvm.daemon :as daemon]
            [jolt.microvm.snapshot :as snapshot]
            [jolt.microvm.keys :as keys]
            [jolt.microvm.rootfs :as rootfs]
            [jolt.microvm.nix :as nix]
            [jolt.microvm.guest-env :as guest-env]
            [jolt.microvm.deps :as guest-deps]
            [jolt.microvm.vsock :as vsock]
            [jolt.tapmasq :as masq]
            [clojure.string :as str])
  (:import [java.io File]))

;; Re-bind a public fn from a sibling namespace under its short name here,
;; copying the source var's :doc and :arglists so the facade keeps docstrings.
(defmacro re-export [sym]
  `(do (def ~(symbol (name sym)) ~sym)
       (alter-meta! (var ~(symbol (name sym)))
                    merge (select-keys (meta (var ~sym)) [:doc :arglists]))))

(defrecord VM [image cache-dir rootfs ip private-key-path host-public-key process workspace opts mounts tap mac lease-file pid-file table subnet egress-iface net egress nix display keyboard mouse ssh-dir host-dir])

;; -- auto-seed ----------------------------------------------------------------

;; stop! is defined below start! (it needs the VM record + the ssh/net/rootfs
;; modules); declare it up front so the shutdown hook in start! can reference it.
(declare stop!)

(defn start!
  "Boot a microVM from an OCI image and wait for sshd. Auto-seeds sshd (and
  any :packages) into the cached base via the image's own package manager on
  first use (apk/alpine, apt/debian-ubuntu, dnf/yum). Runs check! first.

  opts:
    :image       required, e.g. \"alpine:3.20\" (multi-arch resolves host arch)
    :arch        guest arch override (e.g. \"arm64\")
    :packages    packages to pre-install via the image's package manager [\"python3\"]
    :nix-flake   flake devShell ref to layer in (relative refs like .#default
                   resolve against the workspace): resolved via nix
                   print-dev-env, the closure is mounted read-only at /nix/store,
                   and every exec carries the devShell env statically (PATH plus
                   the shellHook exports, see jolt.microvm.dev-env)
    :workspace   host dir mounted at /workspace (default rootfs/workspace)
    :workspace-guest guest path to mount :workspace at (default /workspace);
                   set it to the host cwd's absolute path so guest pwd matches
    :mounts      extra volume mounts:
                   { \"/host/dir\" \"/guest/dir\" }   (host->guest map)
                   [{:host :guest :tag}]              (vector of specs)
                   [[\"/h\" \"/g\"] ...]              (vector of pairs)
    :writable-home? (default false) leave the sandbox home writable so mounts
                   can be created under /home/sandbox (e.g. ~/.faraday)
    A mount entry may also carry :readonly? / :ro (boolean) or :mode
    \"ro\"/\"rw\" (default rw); a readonly mount is mounted -o ro in the guest.
    :cache-dir   (default ~/.cache/jolt-microvm)
    :egress      optional managed-egress map:
                   {:allow-domains [github.com ...]   DNS-gated allow-list
                    :allow-ports   [80 443]           tcp egress ports
                    :allow-cidrs   [1.1.1.1/32]       optional ip allow-list
                    :upstream      1.1.1.1            dnsmasq resolver}
                 when :allow-domains is present, dnsmasq resolves only those
                 domains (+subdomains) and sinkholes the rest, nftables default-
                 denies the guest subnet except DNS + those ports, and NAT
                 masquerades the allowed egress out the host's route
    :display     attach a virtio-gpu device and write presented frames to a
                 PPM file (see jolt.libkrun.display). Accepts true (default
                 1280x720) or {:width :height :virgl-flags :path}; :path
                 defaults to /dev/shm/jolt-vm-<uuid>.ppm. The VM record
                 carries the resolved {:width :height :virgl-flags :path}.
    :keyboard    attach a virtio-input keyboard (see jolt.libkrun.input).
                 Accepts true or {:path}; :path defaults to
                 /dev/shm/jolt-vm-<uuid>.keys. Feed keys with send-key!/
                 send-event! on the VM record; the VM record carries the
                 resolved {:path}.
    :mouse       attach a virtio-input absolute touchscreen (the mouse; see
                 jolt.libkrun.input/touchscreen-device), sized to the display
                 frame. Accepts true or {:path}; :path defaults to
                 /dev/shm/jolt-vm-<uuid>.mouse. Feed it with send-mouse-event!
                 (BTN_TOUCH/ABS_X/ABS_Y/SYN events); the VM record carries the
                 resolved {:path :width :height}.
    :vsock       attach a virtio-vsock device surfacing unix sockets across the
                 VM boundary (see jolt.libkrun/vsock-device):
                 {:unix-ports [{:port N :path P}]} exposes the host unix socket
                 P to the guest at vsock port N — the guest connects to
                 (VMADDR_CID_HOST=2, N) and libkrun dials P (microsandbox's
                 --vsock shape); {:port N :path P :listen? true} instead binds P
                 on the host and tunnels host connections to the guest's vsock
                 listener at N. Also accepts :cid (default 3), :tsi-features
                 (HIJACK_UNIX carries the guest's own AF_UNIX sockets over
                 vsock), :port-forwards and :proxy-limit. The VM record carries
                 the opts (:opts), so (:opts vm) shows the resolved :vsock.
    :cpus :memory-mib :ssh-port (0 = ephemeral)
    :project-dir dir whose deps.edn provides jolt-microvm + deps
  Returns a VM record."
  [{:keys [image workspace cache-dir cpus memory-mib project-dir packages mounts arch writable-home? workspace-guest nix-flake egress x11? tcp-forward? display keyboard mouse vsock on-progress] :as opts}]
  (preflight/check-or-throw!)
  (let [progress! (fn [stage] (when on-progress (on-progress stage)))
        cache-dir (or cache-dir (str (System/getProperty "user.home") "/.cache/jolt-microvm"))
        ;; Best-effort sweep of session rootfs dirs orphaned by a prior boot
        ;; that never ran stop! (failure/crash). Never touches live VMs or
        ;; in-progress boots - see rootfs/reap-stale-session-dirs!.
        _ (try (rootfs/reap-stale-session-dirs! cache-dir) (catch Exception _ nil))
        declared (when project-dir (guest-deps/guest-deps project-dir))
        _ (seed/ensure-base! image cache-dir (distinct (concat packages (:apk declared))) arch)
        _ (progress! :seed)
        nix-resolved (when nix-flake (nix/resolve! nix-flake cache-dir (or workspace (System/getProperty "user.dir"))))
        nix-mount (when nix-resolved {:tag "nix-store" :host "/nix/store" :guest "/nix/store" :readonly? true})
        rootfs (rootfs/prepare! image cache-dir arch)
        _ (progress! :rootfs)
        _ (when nix-resolved
            (.mkdirs (File. (str rootfs "/etc/jolt")))
            (spit (str rootfs "/etc/jolt/dev-env.sh") (:env-script nix-resolved)))
        ;; Bake the static devShell env into the login profile too, so a
        ;; `bash -lc` / `sh -l` (login shell) picks it up: /etc/profile sets a
        ;; bare PATH then sources /etc/profile.d/*.sh, and the agent habitually
        ;; wraps commands in a login shell.
        _ (when (and nix-resolved (:path nix-resolved))
            (.mkdirs (File. (str rootfs "/etc/profile.d")))
            (spit (str rootfs "/etc/profile.d/jolt-dev-env.sh")
                  (guest-env/guest-login-env (:path nix-resolved))))
        ws (or workspace (str rootfs "/workspace"))
        _ (.mkdirs (File. ws))
        mounts (mounts/normalize-mounts ws mounts workspace-guest (when nix-mount [nix-mount]))
        ephemeral (keys/generate-ephemeral!)
        host (keys/generate-host!)
        _ (rootfs/inject-sandbox-user! rootfs)
        _ (rootfs/inject-authorized-keys! rootfs (:public-key ephemeral) :writable-home? (or writable-home? x11?))
        _ (rootfs/inject-root-authorized-keys! rootfs (:public-key ephemeral))
        _ (keys/inject-host! rootfs host)
        _ (when (or x11? tcp-forward?)
            (rootfs/inject-sshd-config! rootfs :x11? x11? :tcp-forward? tcp-forward?))
        display-cfg (when display
                      (let [d (if (map? display) display {})
                            shm (if (.isDirectory (java.io.File. "/dev/shm"))
                                  "/dev/shm"
                                  (System/getProperty "java.io.tmpdir"))]
                        {:width (int (get d :width 1280))
                         :height (int (get d :height 720))
                         :virgl-flags (int (get d :virgl-flags 1)) ;; 1 = USE_EGL: virgl 3D via host EGL (surfaceless); guest glamor renders with virtio_gpu DRI
                         :path (or (:path d)
                                   (str shm "/jolt-vm-" (java.util.UUID/randomUUID) ".ppm"))}))
        keyboard-cfg (when keyboard
                       (let [k (if (map? keyboard) keyboard {})
                             shm (if (.isDirectory (java.io.File. "/dev/shm"))
                                   "/dev/shm"
                                   (System/getProperty "java.io.tmpdir"))]
                         {:path (or (:path k)
                                    (str shm "/jolt-vm-" (java.util.UUID/randomUUID) ".keys"))}))
        mouse-cfg (when mouse
                    (let [m (if (map? mouse) mouse {})
                          shm (if (.isDirectory (java.io.File. "/dev/shm"))
                                "/dev/shm"
                                (System/getProperty "java.io.tmpdir"))
                          d (or display-cfg {:width 1280 :height 720})]
                      {:path (or (:path m)
                                 (str shm "/jolt-vm-" (java.util.UUID/randomUUID) ".mouse"))
                       :width (int (get m :width (:width d)))
                       :height (int (get m :height (:height d)))}))
        _ (when keyboard-cfg (spit (:path keyboard-cfg) ""))
        _ (when mouse-cfg (spit (:path mouse-cfg) ""))
        exec-cmd (rootfs/sshd-exec-command mounts :dri? (boolean display))
        boot-attempt (fn boot-attempt [attempt]
                       (let [net (net/net-up! cache-dir :egress egress)
                             _ (progress! :net)
                             cfg {"rootfs_path" rootfs
                                  "cpus" (or cpus 2)
                                  "memory_mib" (or memory-mib 512)
                                  "mounts" (mapv (fn [m] {"tag" (:tag m) "host" (:host m)}) mounts)
                                  "net_taps" [{"id" "eth0" "tap" (:tap net) "mac" (mapv int (:mac-bytes net))}]
                                  "exec" exec-cmd
                                  "init_binary" (host/krun-init-bin)
                                  "dhcp" true
                                  "display" (when display-cfg
                                              {"width" (:width display-cfg)
                                               "height" (:height display-cfg)
                                               "virgl-flags" (:virgl-flags display-cfg)
                                               "path" (:path display-cfg)})
                                  "keyboard" (when keyboard-cfg
                                               {"path" (:path keyboard-cfg)})
                                  "mouse" (when mouse-cfg
                                            {"path" (:path mouse-cfg)
                                             "width" (:width mouse-cfg)
                                             "height" (:height mouse-cfg)})
                                  "vsock" (vsock/normalize vsock)}
                             proc (spawn/spawn-runner! project-dir cfg)
                             _ (progress! :runner)]
                         (try
                           (let [ip (masq/wait-lease (:lease-file net) (:mac-str net) 60000)
                                 _ (progress! :dhcp)
                                 _ (net/wait-for-tcp! ip 22 90000)
                                 _ (progress! :ssh)]
                             (->VM image cache-dir rootfs ip (:private-key-path ephemeral) (:public-key host)
                                   proc ws opts mounts (:tap net) (:mac-str net) (:lease-file net) (:pid-file net)
                                   (:table net) (:subnet net) (:egress-iface net)
                                  net (atom {:allow-domains (:allow-domains net)
                                             :allow-ports (:allow-ports net)})
                                  nix-resolved display-cfg keyboard-cfg mouse-cfg (:dir ephemeral) (:dir host)))
                           (catch Exception e
                             (.destroyForcibly proc)
                             (net/net-down! net)
                             (if (and (str/includes? (str (ex-message e)) "DHCP lease")
                                      (< attempt 3))
                               (boot-attempt (inc attempt))
                               (throw e))))))]
    (let [vm (boot-attempt 1)]
      ;; A SIGTERM/SIGINT (Ctrl-C) that bypasses the caller's own stop! would
      ;; orphan the runner + its detached dnsmasq + tap + rootfs (the faraday
      ;; #509b7cac leak: 190 dnsmasq + 7 taps + 4GB of session rootfs across
      ;; unclean shutdowns). Register a shutdown hook so the VM is torn down
      ;; even when the parent dies without a clean stop!; SIGKILL still cannot
      ;; be caught, which the startup reaper in net-up! covers as a safety net.
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. (fn [] (try (#'stop! vm) (catch Exception _ nil)))))
      (progress! :ready)
      vm)))

;; -- keyboard injection ------------------------------------------------------
;; The runner process owns the virtio-input device (send-event! lives there);
;; the host side appends one event per line to the VM's keyboard file and the
;; runner's poller forwards it. Text keeps the boundary debuggable and needs
;; no byte-order contract.

(defn stop!
  "Shut down the VM: graceful SSH poweroff, then destroy the runner process."
  [vm]
  ;; graceful poweroff is best-effort and BOUNDED (see jolt.microvm.teardown/
  ;; escalation-phase): the default 5-minute ssh timeout would freeze a Ctrl-C
  ;; shutdown here, so cap it at 2s and escalate to destroy below.
  (try
    (ssh/ssh-exec (:ip vm) (:private-key-path vm) (:host-public-key vm) "poweroff -f" :timeout-ms 2000)
    (catch Exception _ nil))
  (Thread/sleep 1000)
  (when (.isAlive (:process vm))
    (.destroy (:process vm)))
  (Thread/sleep 200)
  (when (.isAlive (:process vm))
    (.destroyForcibly (:process vm)))
  ;; wait for the runner to fully release the rootfs before deleting it,
  ;; otherwise rm -rf races a dying process and leaves busy entries behind
  (try (.waitFor (:process vm) 5 java.util.concurrent.TimeUnit/SECONDS)
       (catch Exception _ nil))
  (net/net-down! vm)
  ;; release the per-boot artifacts: the cloned session rootfs and the two
  ;; key dirs are created fresh every boot and never reused — leaving them
  ;; leaks a full rootfs copy + two key dirs per boot (the 41GB / 259-session
  ;; cache and the /tmp/jolt-ssh-* / jolt-host-* pile-up were exactly this).
  (doseq [d [(:rootfs vm) (:ssh-dir vm) (:host-dir vm)]]
    (when (and (string? d) (seq d))
      (try (rootfs/cleanup! d) (catch Exception _ nil))))
  :stopped)

(defmacro with-vm
  "Boot a VM from opts, bind it to sym, run body, and stop! it in a finally."
  [[sym opts] & body]
  `(let [~sym (start! ~opts)]
     (try
       ~@body
       (finally (stop! ~sym)))))

;; -- snapshots ---------------------------------------------------------------

(defn reboot!
  "Stop the VM and start a fresh one; in-VM changes are discarded."
  [vm]
  (stop! vm)
  (start! (:opts vm)))

(defn add-egress!
  "Live-add {:domain s :port n} to a running VM's egress allow-list without a
  reboot — the HITL 'allow' behind a failed network request. Rewrites the
  dnsmasq domain-gating config + reloads it, enables NAT + the default-deny
  table on first use, and re-applies the nftables allow-port set. Returns the
  updated {:allow-domains .. :allow-ports ..}."
  [vm {:keys [domain port]}]
  (let [cfg (merge (:net vm) @(:egress vm))
        result (masq/egress-allow! cfg {:domain domain :port port})]
    (swap! (:egress vm) merge result)
    result))

;; -- macOS helpers (untested on Linux; ported from mod.rs) -------------------

;; ---- re-exported public API (same names, same docstrings) ------------------
(re-export preflight/check!)
(re-export ssh/wait-for-ssh!)
(re-export ssh/ssh-exec)
(re-export input/send-event!)
(re-export input/send-key!)
(re-export input/send-mouse-event!)
(re-export exec-api/exec)
(re-export exec-api/exec!)
(re-export exec-api/x11-exec)
(re-export exec-api/alive?)
(re-export exec-api/info)
(re-export exec-api/install-image!)
(re-export exec-api/install!)
(re-export exec-api/run-image!)
(re-export daemon/start-daemon!)
(re-export daemon/daemon-exec)
(re-export daemon/daemon-run)
(re-export daemon/stop-daemon!)
(re-export daemon/attach!)
(re-export snapshot/snapshots-dir)
(re-export snapshot/save-snapshot!)
(re-export snapshot/list-snapshots)
(re-export snapshot/restore-snapshot!)
(re-export snapshot/delete-snapshot!)
(re-export host/dyld-fallback-path)
(re-export host/ensure-hypervisor-entitlement!)
