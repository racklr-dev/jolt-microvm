;; Auto-seed: make the cached base bootable by installing sshd + any requested
;; packages through the image's own package manager, under a stale-breaking
;; mkdir lock so concurrent start! calls seed once.
(ns jolt.microvm.seed
  (:require [jolt.microvm.rootfs :as rootfs]
            [jolt.microvm.platform :as platform]
            [clojure.string :as str]))

(defn- with-base-lock! [path f]
  "Run f while holding an atomic mkdir lock at path. Blocks if another process
  holds it; breaks stale locks (from a crashed seeder) after 10 minutes."
  (let [lock-dir (java.io.File. path)]
    (.mkdirs (.getParentFile lock-dir))
    (let [stale-ms 600000]
      (loop []
        (let [created? (try
                         (java.nio.file.Files/createDirectory (.toPath lock-dir))
                         true
                         (catch Exception _ false))]
          (cond
            created?
            (try (f)
                 (finally (java.nio.file.Files/deleteIfExists (.toPath lock-dir))))

            (> (- (System/currentTimeMillis) (.lastModified lock-dir)) stale-ms)
            (do (java.nio.file.Files/deleteIfExists (.toPath lock-dir))
                (recur))

            :else
            (do (Thread/sleep 100) (recur))))))))

(defn ensure-base!
  "Make the cached base contain sshd and any requested packages, installing via
  the image's own package manager (apk/alpine, apt/debian-ubuntu, dnf/yum). An
  image with no package manager must already ship sshd and every requested
  package. Idempotent and safe under concurrent start!. Returns the base path."
  [image cache-dir packages arch]
  (let [base (rootfs/base! image cache-dir arch)
        manager (rootfs/package-manager base)
        sshd-present? (boolean (rootfs/sshd-path base))
        wanted (vec (concat
                     (when-not sshd-present?
                       [(or (rootfs/sshd-package manager) "sshd")])
                     (map str packages)))
        _ (when (and (not (platform/linux?)) (seq wanted))
            (throw (ex-info "host-side package seeding is only supported on Linux; use a pre-seeded image or the guest-side seeder"
                            {:image image :wanted wanted})))
        missing (when manager
                  (remove #(rootfs/package-installed? base manager %) wanted))]
    (when (and (seq wanted) (not manager))
      (throw (ex-info
              (str "image has no package manager and is missing: "
                   (str/join ", " wanted)
                   ". Use an apk/apt/dnf image or pre-seed the base.")
              {:image image :missing wanted})))
    (when (and manager (seq missing))
      (with-base-lock!
        (str (rootfs/image-dir image cache-dir arch) "/.seed.lock")
        (fn []
          (let [still (remove #(rootfs/package-installed? base manager %) missing)]
            (when (seq still)
              (apply rootfs/install-packages! base still))))))
    base))

;; -- lifecycle ----------------------------------------------------------------
