;; Host environment: where the jolt binary and libkrun's static guest init
;; live, how the runner's fd limit is raised, and the macOS-only pieces
;; (Hypervisor entitlement, DYLD fallback path). Shared by preflight, spawn,
;; exec and core; kept in one leaf module so host facts have one home.
(ns jolt.microvm.host
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [jolt.microvm.nofile :as nofile]
            [jolt.microvm.platform :as platform]))

(defn which
  "Absolute path of a command on PATH, or nil. Windows scans PATH with
  PATHEXT extensions instead of shelling out to sh."
  [cmd]
  (if (platform/windows?)
    (platform/which cmd)
    (let [r (shell/sh "sh" "-c" (str "command -v " cmd " 2>/dev/null || true"))]
      (let [p (str/trim (:out r))]
        (when (seq p) p)))))

(defn- pick-port []
  (let [s (java.net.ServerSocket. 0)]
    (try (.getLocalPort s) (finally (.close s)))))

(defn jolt-bin []
  (or (System/getenv "JOLT_BIN")
      (str (System/getProperty "user.home") "/.local/bin/jolt")))

(defn krun-init-bin
  "Absolute path of libkrun's static guest init (krun-init). The nix flake
  points JOLT_LIBKRUN_INIT at its nix-built copy; the default matches a
  global install under /usr/local/lib."
  []
  (or (System/getenv "JOLT_LIBKRUN_INIT")
      "/usr/local/lib/krun-init"))

(defn- parse-nofile-hard
  "Pure: the hard nofile limit parsed from /proc/self/limits text. The 'Max
  open files' line is 'Max open files  SOFT  HARD  files', so the hard limit
  is the 5th whitespace token (index 4)."
  [limits-text]
  (let [line (->> (str/split-lines limits-text)
                  (filter #(str/starts-with? % "Max open files"))
                  first)
        tokens (remove str/blank? (str/split line #"\s+"))]
    (parse-long (nth tokens 4))))

(defn- inherited-nofile-hard
  "The process's inherited hard nofile limit from /proc/self/limits, or the cap
  when it can't be read. A container often caps this below 524288; raising the
  hard side past it needs CAP_SYS_RESOURCE, so prlimit must not ask for more."
  []
  (try
    (parse-nofile-hard (slurp "/proc/self/limits"))
    (catch Throwable _ nofile/cap-limit)))

(defn prlimit-nofile-argv
  "Raise the runner process's host-side fd soft+hard limit on Linux. libkrun's
  virtio-fs passthrough keeps one O_PATH fd per inode the guest has cached
  (the passthrough design, needed for race-free openat), and the guest's inode
  cache is bounded by guest RAM (~1 inode per KiB), so a nix-store-heavy guest
  can hold hundreds of thousands of inodes — the old fixed 65536 was exactly
  the faraday #509b7cac EMFILE failure (the runner hit 65,531/65,536 and the
  guest died with 'Too many open files'). Size the soft limit to the guest
  memory (2 fds/KiB, min 65536) and cap the hard side at the inherited limit
  (never hard-coded; a container caps it below 524288 and raising it needs
  CAP_SYS_RESOURCE). Callers can pass :nofile-soft / :nofile-hard to override."
  [memory-mib & {:keys [nofile-soft nofile-hard]}]
  (when (str/starts-with? (str/lower-case (or (System/getProperty "os.name") "")) "linux")
    (when-let [p (which "prlimit")]
      (let [hard (min (or nofile-hard nofile/cap-limit) (inherited-nofile-hard))
            soft (min (or nofile-soft (nofile/nofile-limit memory-mib)) hard)]
        [p (str "--nofile=" soft ":" hard) "--"]))))

(def ^:private macos?
  (str/starts-with?
    (str/lower-case (or (System/getProperty "os.name") ""))
    "mac"))

(defn- brew-prefix
  ([package]
   (let [args (if package ["brew" "--prefix" package] ["brew" "--prefix"])
         r (apply shell/sh args)]
     (when (zero? (:exit r)) (str/trim (:out r)))))
  ([] (brew-prefix nil)))

(defn dyld-fallback-path
  "DYLD_FALLBACK_LIBRARY_PATH for libkrunfw (macOS only). Resolves brew lib
  dirs (libkrunfw-specific first, then generic), and appends the existing value
  or sane defaults. Returns nil on Linux."
  []
  (when macos?
    (let [prefixes (distinct (remove str/blank?
                                     [(brew-prefix "libkrunfw") (brew-prefix)]))
          dirs (map #(str % "/lib") prefixes)
          existing (System/getenv "DYLD_FALLBACK_LIBRARY_PATH")]
      (str (str/join ":" dirs)
           (when (and existing (not (str/blank? existing)))
             (str ":" existing))
           ":/usr/local/lib:/usr/lib"))))

(defn ensure-hypervisor-entitlement!
  "On macOS, codesign the jolt binary with com.apple.security.hypervisor if it
  lacks it (Hypervisor.framework requires the entitlement). No-op on Linux."
  []
  (when macos?
    (let [bin (jolt-bin)]
      (let [check (shell/sh "codesign" "-d" "--entitlements" "-" bin)]
        (if (str/includes? (str (:out check) (:err check))
                           "com.apple.security.hypervisor")
          :already-signed
          (let [tmp (str (System/getProperty "java.io.tmpdir") "/jolt-runner-entitlements.plist")]
            (spit tmp
                  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n<plist version=\"1.0\">\n<dict>\n  <key>com.apple.security.hypervisor</key>\n  <true/>\n</dict>\n</plist>\n")
            (let [r (shell/sh "codesign" "--force" "--sign" "-" "--entitlements" tmp bin)]
              (.delete (java.io.File. tmp))
              (when-not (zero? (:exit r))
                (throw (ex-info "codesign failed" {:stderr (:err r)}))))
            :signed))))))
