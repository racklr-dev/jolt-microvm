;; SPDX-License-Identifier: MPL-2.0
;; Copyright (c) 2025-2026 James A. Munsch and jolt-microvm contributors

;; Boot smoke test: boots a real microvm end-to-end and asserts the guest
;; comes up. Run with JOLT_MICROVM_SMOKE=1 (CI does this on the linux job
;; with /dev/kvm; the macOS job runs it natively too).

(ns jolt.microvm.smoke-test
  (:require [jolt.microvm :as vm]
            [clojure.test :as t]))

(defn smoke []
  (let [v (vm/start! {:image "alpine:latest" :project-dir (System/getProperty "user.dir")})]
    (try
     (let [r (vm/exec v "uname -a")]
       (t/is (zero? (or (:exit r) 1)) (str "uname failed: " r))
       (t/is (re-find #"Linux" (:stdout r)) "guest uname not Linux"))
     (let [r (vm/run-image! {:image "alpine:latest" :cmd ["uname" "-a"]
                             :project-dir (System/getProperty "user.dir")})]
       (t/is (zero? (or (:exit r) 1)) (str "run-image! failed: " r))
       (t/is (re-find #"Linux" (:stdout r)) "run-image! guest uname not Linux"))
     (finally (vm/stop! v)))))

(defn -main [& _] (smoke))

(when (System/getenv "JOLT_MICROVM_SMOKE")
  (smoke))