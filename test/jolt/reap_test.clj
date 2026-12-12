;; jolt.test.reap — portable test for the session-dir reaper. Runs in the CI
;; matrix on all three OSes; needs no KVM/libkrun.
;;
;; Two layers:
;;  * stale-session-dirs (the decision half) is tested on EVERY OS with an
;;    injected empty cmdline list — it only lists dirs and compares mtimes, so
;;    it is fully portable (no /proc, no rm, no sudo). A dir whose mtime is an
;;    hour back must be selected; a fresh one must survive the 30-min grace.
;;  * reap-stale-session-dirs! (the full path, which deletes via cleanup!'s
;;    rm) is exercised only on Linux, where rm is guaranteed and java passes
;;    unix paths; macOS/Windows skip it rather than gamble on platform rm/sudo.
;;
;; The test's own temp dirs are removed with java.io.File delete (no rm/sudo),
;; so the harness itself never depends on POSIX tooling.
(ns jolt.test.reap
  (:require [jolt.microvm.rootfs :as rootfs]
            [clojure.string :as str]))

(defn- delete-tree! [^java.io.File f]
  (when (.exists f)
    (doseq [c (reverse (seq (.listFiles f)))] (delete-tree! c))
    (.delete f)))

(defn- mk-cache! []
  (let [tmp (java.io.File. (str (System/getProperty "java.io.tmpdir")
                                "/jolt-reap-test-" (System/nanoTime)))
        img (java.io.File. tmp "alpine_3.20")]
    (.mkdirs img)
    [tmp img]))

;; --- decision logic: every OS ---
(let [[tmp img] (mk-cache!)
      sdir (java.io.File. img "session-111111111")
      fdir (java.io.File. img "session-222222222")]
  (try
    (.mkdirs sdir)
    (.mkdirs fdir)
    (.setLastModified sdir (- (System/currentTimeMillis) 3600000))
    (let [stale (rootfs/stale-session-dirs (.getPath tmp) [] (System/currentTimeMillis) 1800000)]
      (assert (some #(str/includes? % "session-111111111") stale)
              "stale session dir should be selected")
      (assert (not (some #(str/includes? % "session-222222222") stale))
              "fresh session dir must survive the grace period"))
    (finally (delete-tree! tmp))))
(println "jolt-microvm reap: stale-session-dirs decision logic OK")

;; --- full reaper (deletes via rm): Linux only ---
(when (= "Linux" (System/getProperty "os.name"))
  (let [[tmp img] (mk-cache!)
        sdir (java.io.File. img "session-333333333")]
    (try
      (.mkdirs sdir)
      (.setLastModified sdir (- (System/currentTimeMillis) 3600000))
      (let [reaped (rootfs/reap-stale-session-dirs! (.getPath tmp))]
        (assert (some #(str/includes? % "session-333333333") reaped)
                "full reaper should reap the stale dir on Linux"))
      (finally (delete-tree! tmp))))
  (println "jolt-microvm reap: full reaper (rm path) OK on Linux"))
