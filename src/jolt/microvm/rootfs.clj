;; Rootfs preparation (port of rootfs.rs + the prep in mod.rs).
(ns jolt.microvm.rootfs
  (:require [jolt.oci :as oci]
            [jolt.microvm.platform :as platform]
            [clojure.string :as str]
            [clojure.data.json :as json]
            [clojure.java.shell :as shell])
  (:import [java.nio.file Files Paths LinkOption StandardCopyOption CopyOption]
           [java.nio.file.attribute BasicFileAttributes]))

(def ^:private userns-supported?
  "Cached: true when unprivileged user+mount namespaces work on this host, so
  rootfs seeding can run as fake-root (unshare) instead of asking for sudo."
  (delay (zero? (:exit (shell/sh "unshare" "-Ur" "-m" "true")))))

(defn- userns? [] @userns-supported?)

(defn- priv
  "Privilege prefix for a root-requiring seeding command: a user namespace
  (fake root, no sudo, no sudoers) when the host allows it, else sudo."
  []
  (if (userns?) ["unshare" "-Ur" "-m"] ["sudo"]))

(defn image-safe
  "Cache-key-safe form of an image ref + optional arch."
  [image & [arch]]
  (str/replace (str image (when arch (str "@" arch))) #"[/:@]" "_"))

(defn image-dir
  "Cache dir for an image + optional arch under cache-dir."
  [image cache-dir & [arch]]
  (str cache-dir "/" (image-safe image arch)))

(defn cached-base-path
  "Path to the cached base rootfs for an image + cache dir + optional arch."
  [image cache-dir & [arch]]
  (str (image-dir image cache-dir arch) "/base"))

(declare copy-tree!)

(defn cp-r!
  "Recursively copy a directory tree, preserving symlinks and file modes."
  [src dst]
  (.mkdirs (java.io.File. dst))
  (copy-tree! src dst)
  dst)

(defn- java-rm-rf [path]
  (let [f (java.io.File. path)]
    (when (.exists f)
      (doseq [c (reverse (file-seq f))] (.delete c)))))

(defn cleanup!
  "Remove a directory tree if it exists (no-op otherwise). On Windows there is
  no rm, so delete via Java. On Unix fall back to sudo rm -rf when the plain rm
  hits a non-writable or root-owned entry — a session rootfs's /home/sandbox is
  made non-writable by inject-authorized-keys!."
  [path]
  (if (platform/windows?)
    (java-rm-rf path)
    (let [f (java.io.File. path)]
      (when (.exists f)
        (let [r (shell/sh "rm" "-rf" "--" path)]
          (when-not (zero? (:exit r))
            (let [r2 (apply shell/sh (concat (priv) ["rm" "-rf" "--" path]))]
              (when-not (zero? (:exit r2))
                (throw (ex-info "rm -rf failed" {:path path :stderr (:err r2)})))))))))
    nil)

(defn- copy-tree! [src dst]
  (let [s (java.io.File. src)]
    (doseq [f (.listFiles s)]
      (let [t (java.io.File. dst (.getName f))
            sp (.toPath f)]
        (cond
          (Files/isSymbolicLink sp)
          (Files/copy sp (.toPath t)
                      (into-array CopyOption [(LinkOption/NOFOLLOW_LINKS)
                                              (StandardCopyOption/REPLACE_EXISTING)]))
          (.isDirectory f)
          (do (.mkdirs t) (copy-tree! f t))
          :else
          (let [ba (Files/readAttributes sp BasicFileAttributes (into-array LinkOption []))]
            (when-not (.isOther ba)
              (Files/copy sp (.toPath t)
                          (into-array CopyOption [(StandardCopyOption/REPLACE_EXISTING)])))))))))

(defn base!
  "Pull + unpack an OCI image into the cache and return the cached base path.
  Idempotent: reuses an existing base. arch defaults to the host arch."
  [image cache-dir & [arch]]
  (let [dir (image-dir image cache-dir arch)
        base (str dir "/base")
        staging (str dir "/.staging")]
    (when-not (.exists (java.io.File. base))
      (.mkdirs (java.io.File. dir))
      (let [img (oci/pull-image image (if arch {:arch arch} {}))]
        (oci/unpack staging (:layers img))
        (try
          (Files/move (Paths/get staging (into-array String []))
                      (Paths/get base (into-array String []))
                      (into-array java.nio.file.CopyOption [(StandardCopyOption/ATOMIC_MOVE)]))
          (catch java.nio.file.AtomicMoveNotSupportedException _
            (Files/move (Paths/get staging (into-array String []))
                        (Paths/get base (into-array String []))
                        (into-array java.nio.file.CopyOption []))))))
    base))

(defn prepare!
  "Pull + unpack an OCI image into a fresh session rootfs, caching the base.
  Returns the session rootfs path. arch defaults to the host arch."
  [image cache-dir & [arch]]
  (let [dir (image-dir image cache-dir arch)
        base (base! image cache-dir arch)
        session (str dir "/session-" (System/nanoTime))]
    (.mkdirs (java.io.File. session))
    (copy-tree! base session)
    session))

(defn musl-loader
  "Path to the musl dynamic loader inside an alpine rootfs, or nil."
  [rootfs]
  (let [d (java.io.File. (str rootfs "/lib"))]
    (some (fn [f]
            (when (str/starts-with? (.getName f) "ld-musl-")
              (.getAbsolutePath f)))
          (or (seq (.listFiles d)) []))))

(defn alpine-installed?
  "True when apk package pkg is recorded in the rootfs's installed database."
  [rootfs pkg]
  (let [db (str rootfs "/lib/apk/db/installed")]
    (and (.exists (java.io.File. db))
         (str/includes? (slurp db) (str "P:" pkg "\n")))))

(defn install-alpine-packages!
  "Install apk packages into an alpine rootfs using its own apk + musl loader.
  (No buildah/docker needed on the host.) Returns :ok."
  [rootfs & packages]
  (let [loader (musl-loader rootfs)
        apk (str rootfs "/sbin/apk")]
    (when-not loader
      (throw (ex-info "not an alpine rootfs (no musl loader)" {:rootfs rootfs})))
    (let [r (apply shell/sh (concat (priv) [loader "--library-path"
                  (str rootfs "/lib:" rootfs "/usr/lib")
                  apk "--root" rootfs "--no-cache" "--allow-untrusted" "add"]
                  packages))]
      (when-not (zero? (:exit r))
        (throw (ex-info "apk add failed" {:stderr (:err r)})))
      ;; apk runs as root and creates root-owned files; under sudo chown them
      ;; back to the invoking user (under a userns they are already user-owned).
      (when-not (userns?)
        (let [uid (str/trim (:out (shell/sh "id" "-u")))
              gid (str/trim (:out (shell/sh "id" "-g")))
              c (shell/sh "sudo" "chown" "-R" (str uid ":" gid) rootfs)]
          (when-not (zero? (:exit c))
            (throw (ex-info "chown after apk failed" {:stderr (:err c)})))))
      :ok)))

;; -- package-manager-agnostic seeding ----------------------------------------
;; jolt-microvm pulls ANY OCI image:tag (base! unpacks whatever jolt.oci
;; fetch gives it); the only distro-specific part of the SSH path is seeding
;; sshd + user packages. That seeding now dispatches on the image's own
;; package manager, so debian/ubuntu (apt) and fedora/rhel (dnf/yum) work the
;; same way alpine (apk) already did — no buildah/docker on the host.
(defn chown-back!
  "Chown a rootfs back to the invoking uid:gid after a root-run seed step, so
  clone/snapshot/restore/cleanup need no sudo and the guest sshd still works
  (the krun config passes -o StrictModes=no)."
  [rootfs]
  ;; Under a user namespace the seed already ran as fake-root mapped to this
  ;; uid, so its files are already user-owned — nothing to chown back.
  (if (userns?)
    :ok
    (let [uid (str/trim (:out (shell/sh "id" "-u")))
          gid (str/trim (:out (shell/sh "id" "-g")))
          c (shell/sh "sudo" "chown" "-R" (str uid ":" gid) rootfs)]
      (when-not (zero? (:exit c))
        (throw (ex-info "chown after seed failed" {:stderr (:err c)})))
      :ok)))

(defn package-manager
  "Detect a rootfs's native package manager: :apk, :apt, :dnf, :yum, :pacman,
  or nil when the image ships none (e.g. distroless)."
  [rootfs]
  (cond
    (.exists (java.io.File. (str rootfs "/sbin/apk"))) :apk
    (.exists (java.io.File. (str rootfs "/usr/bin/apt-get"))) :apt
    (.exists (java.io.File. (str rootfs "/usr/bin/dnf"))) :dnf
    (.exists (java.io.File. (str rootfs "/usr/bin/yum"))) :yum
    (.exists (java.io.File. (str rootfs "/usr/bin/pacman"))) :pacman
    :else nil))

(defn sshd-path
  "Path to sshd inside a rootfs when it ships one, else nil."
  [rootfs]
  (some (fn [p] (when (.exists (java.io.File. (str rootfs p))) p))
        ["/usr/sbin/sshd" "/usr/bin/sshd"]))

(defn sshd-package
  "The package that provides sshd under a given package manager, or nil."
  [manager]
  (case manager
    :apk "openssh"
    (:apt :dnf :yum) "openssh-server"
    :pacman "openssh"
    nil))

(defn package-installed?
  "True when pkg is recorded as installed in the rootfs's native package db.
  manager is the (package-manager rootfs) result (passed in to avoid a rescan).
  dnf/yum and pacman always report false — their installers are idempotent, so
  the caller may re-run them."
  [rootfs manager pkg]
  (case manager
    :apk (alpine-installed? rootfs pkg)
    :apt (let [status (str rootfs "/var/lib/dpkg/status")]
           (and (.exists (java.io.File. status))
                (str/includes? (slurp status) (str "Package: " pkg "\n"))))
    false))

(defn install-apt-packages!
  "Install packages into a debian/ubuntu rootfs via its own apt-get, chrooted
  (no buildah/docker on the host). Stages a public resolv.conf and a policy-rc.d
  that blocks service auto-start (a rootfs has no systemd); bind-mounts /dev and
  mounts proc + sysfs so apt-key and dpkg triggers see real device nodes (the
  extracted image's /dev/null is a plain file, which breaks apt-key); runs
  apt-get update then install; unmounts; and chowns the result back to the
  invoking user. Returns :ok."
  [rootfs & packages]
  (let [resolv (str rootfs "/etc/resolv.conf")
        rf (java.io.File. resolv)
        prd (str rootfs "/usr/sbin/policy-rc.d")
        orig (when (and (.exists rf) (.isFile rf)) (slurp rf))
        dev (str rootfs "/dev")
        proc (str rootfs "/proc")
        sys (str rootfs "/sys")]
    (.mkdirs (java.io.File. (str rootfs "/usr/sbin")))
    (doseq [d [dev proc sys]] (.mkdirs (java.io.File. d)))
    ;; replace any resolv.conf (file or dangling symlink) with the host's so
    ;; apt can resolve its mirrors inside the chroot
    (when (or (.exists rf) (Files/isSymbolicLink (.toPath rf)))
      (Files/deleteIfExists (.toPath rf)))
    ;; public resolvers, not the host's (the host may use tailscale/
    ;; systemd-resolved stub addresses that do not resolve inside the chroot)
    (spit resolv "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
    (spit prd "#!/bin/sh\nexit 101\n")
    (.setExecutable (java.io.File. prd) true false)
    ;; mount + chroot + umount must share ONE namespace, so they run as a
    ;; single sh -c under priv (unshare when available, else sudo). The trap
    ;; tears the mounts down even if apt-get fails; under a userns the whole
    ;; namespace dies with sh -c anyway.
    (let [ins-args (str/join " " (cons "install" (cons "-y" (cons "--no-install-recommends" packages))))
          script (str "set -e\n"
                      "mount --bind /dev " dev "\n"
                      "mount -t proc proc " proc "\n"
                      "mount -t sysfs sysfs " sys "\n"
                      "trap 'umount " sys " || true; umount " proc " || true; umount " dev " || true' EXIT\n"
                      "chroot " rootfs " /usr/bin/apt-get update\n"
                      "chroot " rootfs " /usr/bin/apt-get " ins-args "\n")]
      (try
        (let [r (apply shell/sh (concat (priv) ["sh" "-c" script]))]
          (when-not (zero? (:exit r))
            (throw (ex-info "apt seed failed" {:stderr (:err r)}))))
        (finally
          ;; the namespace is gone with sh -c, so its mounts are already torn
          ;; down; just restore resolv.conf and drop policy-rc.d.
          (Files/deleteIfExists (.toPath rf))
          (when orig (spit resolv orig))
          (.delete (java.io.File. prd)))))
    ;; under sudo the chown is still needed; under a userns it is a no-op.
    (chown-back! rootfs)))

(defn install-dnf-packages!
  "Install packages into a fedora/rhel-family rootfs via its own dnf/yum with
  --installroot (no chroot, no buildah/docker). releasever is read from
  /etc/os-release when present, then the result is chowned back. Returns :ok."
  [rootfs & packages]
  (let [manager (if (.exists (java.io.File. (str rootfs "/usr/bin/dnf"))) "dnf" "yum")
        os-release (str rootfs "/etc/os-release")
        releasever (when (.exists (java.io.File. os-release))
                     (second (re-find #"(?m)^VERSION_ID=\"?([0-9][^\"]*)\"?" (slurp os-release))))
        argv (vec (concat (priv) [manager "--installroot" rootfs
                           "--setopt=install_weak_deps=False" "--assumeyes"]
                          (when releasever [(str "--releasever=" releasever)])
                          ["install"] packages))
        r (apply shell/sh argv)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str manager " install failed") {:stderr (:err r)})))
    (chown-back! rootfs)))

(defn install-packages!
  "Install packages into a rootfs using its own package manager (no
  buildah/docker on the host). Dispatches on package-manager; apk/alpine, apt
  (debian/ubuntu) and dnf/yum (fedora/rhel) are supported. Returns :ok."
  [rootfs & packages]
  (let [m (package-manager rootfs)]
    (case m
      :apk (apply install-alpine-packages! rootfs packages)
      :apt (apply install-apt-packages! rootfs packages)
      (:dnf :yum) (apply install-dnf-packages! rootfs packages)
      (throw (ex-info "rootfs has no supported package manager"
                      {:rootfs rootfs :manager m :supported [:apk :apt :dnf :yum]})))))

(defn inject-sandbox-user!
  "Ensure the sandbox user + group exist in the rootfs passwd/group."
  [rootfs]
  (let [pp (str rootfs "/etc/passwd")
        gp (str rootfs "/etc/group")
        passwd (if (.exists (java.io.File. pp)) (slurp pp) "")
        group (if (.exists (java.io.File. gp)) (slurp gp) "")]
    (when-not (str/includes? passwd "sandbox:")
      (spit pp (str passwd "sandbox:x:1000:1000::/home/sandbox:/bin/sh\n")))
    (when-not (str/includes? group "sandbox:")
      (spit gp (str group "sandbox:x:1000:\n")))))

(defn inject-authorized-keys!
  "Write the client public key into the sandbox user's authorized_keys.
  By default the sandbox home is made non-writable to its owner (sshd
  StrictModes hygiene). Pass :writable-home? true to leave it writable, so the
  warm VM can create and mount directories under /home/sandbox (e.g.
  ~/.faraday)."
  [rootfs pubkey & {:keys [writable-home?] :or {writable-home? false}}]
  (let [dir (str rootfs "/home/sandbox/.ssh")]
    (.mkdirs (java.io.File. dir))
    (let [home (java.io.File. (str rootfs "/home/sandbox"))
          sshd (java.io.File. dir)]
      (when-not writable-home?
        (.setWritable home false true))
      (.setWritable sshd true true)
      (spit (str dir "/authorized_keys") (str pubkey "\n")))))

(defn inject-root-authorized-keys!
  "Write the client public key into root's authorized_keys, so exec can run as
  root (:root? true). The desktop needs root to run Xorg/sway — rootless Xorg
  still wants /dev/tty0, which a virtio-gpu scanout guest has no VT for. The
  guest sshd already runs with StrictModes=no, so the chowned-to-sandbox
  ownership of /root does not block key auth."
  [rootfs pubkey]
  (let [dir (str rootfs "/root/.ssh")]
    (.mkdirs (java.io.File. dir))
    (spit (str dir "/authorized_keys") (str pubkey "\n"))))

(defn inject-sshd-config!
  "Enable X11/TCP forwarding in the session sshd_config by flipping the
  active `no` lines to `yes`. The base image ships these off by default."
  [rootfs & {:keys [x11? tcp-forward?]}]
  (let [f (str rootfs "/etc/ssh/sshd_config")
        s (if (.exists (java.io.File. f)) (slurp f) "")]
    (spit f
      (cond-> s
        x11?         (str/replace #"(?m)^X11Forwarding no$" "X11Forwarding yes")
        tcp-forward? (str/replace #"(?m)^AllowTcpForwarding no$" "AllowTcpForwarding yes")))))

(defn sshd-exec-command
  "Build the guest workload args (shell) that mount the virtio-fs tags and run
  sshd. mounts: [{:tag :host :guest}]. When :dri? is true, make any DRM device
  world-writable first, so the sandbox user (not root) can open the virtio-gpu
  scanout for a desktop."
  [mounts & {:keys [sshd dri?] :or {sshd "/usr/sbin/sshd"}}]
  (let [mount-cmds (str/join " && "
                             (map #(str "mkdir -p " (:guest %) " && mount -t virtiofs "
                                        (when (:readonly? %) "-o ro ")
                                        (:tag %) " " (:guest %))
                                  mounts))
        ;; tmpfs /tmp and /var/empty must mount BEFORE the virtiofs mounts:
        ;; a workspace/mount whose guest path lives under /tmp is created by
        ;; `mkdir -p` and then mounted-over — if the /tmp tmpfs landed after,
        ;; it would shadow that mount and `cd` to it fails (exit 2, empty out).
        dri-setup (when dri?
                    " && for d in /dev/dri/card* /dev/dri/renderD*; do [ -e \"$d\" ] && chmod 666 \"$d\"; done")
        ;; raise the guest fd ceiling before sshd: nix + jolt + git over
        ;; virtiofs transiently exceed alpine's default 1024 (EMFILE/Error 24)
        cmd (str "ulimit -Hn 65536 2>/dev/null; ulimit -n 65536 2>/dev/null; "
                 "mkdir -p /run /tmp /var/empty"
                 " && mount -t tmpfs tmpfs /run"
                 " && mkdir -p /run/sshd"
                 " && mount -t tmpfs -o mode=1777 tmpfs /tmp"
                 " && mount -t tmpfs -o uid=0,gid=0,mode=0755 tmpfs /var/empty"
                 (when (seq mount-cmds) (str " && " mount-cmds))
                 (or dri-setup "")
                 " && exec " sshd " -D -e -o StrictModes=no -o UsePAM=no -o PasswordAuthentication=no -o UseDNS=no")]
    ["/bin/sh" "-c" cmd]))

(defn- runner-cmdlines
  "cmdline of every running process whose argv names a virtiofs runner
  (jolt.microvm.runner). The runner's config JSON carries rootfs_path pointing
  at its session rootfs, so the reaper can tell a live VM's dir from an
  orphan's without a manifest. Runners are spawned by the same user, so their
  cmdline is readable; unreadable pids are skipped."
  []
  (keep (fn [pid]
          (try
            (let [c (slurp (str "/proc/" pid "/cmdline"))]
              (when (str/includes? c "jolt.microvm.runner") c))
            (catch Exception _ nil)))
        (filter (fn [e]
                  (let [s (str e)]
                    (and (pos? (count s)) (Character/isDigit (.charAt ^String s 0)))))
                (seq (.list (java.io.File. "/proc"))))))

(defn- session-dirs-under
  "Every session-* dir directly inside a subdir of cache-dir
  (<cache-dir>/<image>/session-<nanoTime>). Snapshots live under
  <cache-dir>/snapshots and are not session-*, so they are never matched."
  [cache-dir]
  (let [root (java.io.File. cache-dir)]
    (when (.isDirectory root)
      (mapcat
        (fn [sub]
          (when (.isDirectory sub)
            (->> (seq (.listFiles sub))
                 (filter #(.isDirectory %))
                 (filter #(str/starts-with? (.getName %) "session-"))
                 (map #(.getAbsolutePath %)))))
        (seq (.listFiles root))))))

(defn stale-session-dirs
  "Pure decision half of reap-stale-session-dirs!: which session dirs under
  cache-dir are orphans. A dir is stale when no running runner references it
  (its session-<nanoTime> name, quote-terminated, appears in any of `cmdlines`)
  AND its mtime is older than grace-ms. `cmdlines` and `now` are injected so the
  decision is testable without /proc, a live clock, or any deletion, on any OS."
  [cache-dir cmdlines now grace-ms]
  (let [referenced? (fn [dir-name]
                      (let [needle (str dir-name (char 34))]
                        (some (fn [c] (str/includes? c needle)) cmdlines)))]
    (filter (fn [dir]
              (let [f (java.io.File. dir)]
                (and (not (referenced? (.getName f)))
                     (> (- now (.lastModified f)) grace-ms))))
            (session-dirs-under cache-dir))))

(defn reap-stale-session-dirs!
  "Delete session rootfs dirs orphaned by a prior start! whose stop! never ran
  (boot failure, SIGKILL, crash) - the microvm-cache pile-up (13 dirs / 4.3G
  reaped by hand on 2026-12-11) that the network-only reap-orphans! cannot
  touch. A dir counts as orphaned only when no running runner references it
  (its session-<nanoTime> name, quote-terminated in the runner's argv) AND its
  mtime is older than grace-ms, so a live VM and a boot still in progress
  (runner not spawned yet, dir still fresh) are never touched. Best-effort: a
  dir that fails to delete is skipped. Returns the deleted paths."
  [cache-dir & {:keys [grace-ms] :or {grace-ms 1800000}}]
  ;; runner-cmdlines reads /proc; off Linux it sees no live runners, so reaping
  ;; would delete live session dirs. Best-effort cleanup does nothing there.
  (when (platform/linux?)
    (let [stale (stale-session-dirs cache-dir
                                    (runner-cmdlines)
                                    (System/currentTimeMillis)
                                    grace-ms)]
      (doall
        (keep (fn [dir]
                (try (cleanup! dir) dir (catch Exception _ nil)))
              stale)))))
