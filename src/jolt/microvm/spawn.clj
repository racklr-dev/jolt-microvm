;; The runner subprocess: launch `jolt run -m jolt.microvm.runner` with the
;; VM config on argv and the libkrun library path in the environment. The
;; runner is a separate process so the display/input sinks live in one place.
(ns jolt.microvm.spawn
  (:require [jolt.microvm.host :as host]
            [jolt.microvm.platform :as platform]
            [jolt.microvm.spawn-cmd :as spawn-cmd]
            [clojure.data.json :as json])
  (:import [java.io File]))

(defn spawn-runner! [project-dir config]
  (let [pb (ProcessBuilder. (spawn-cmd/runner-argv (platform/session-prefix)
                                                  (host/jolt-bin)
                                                  (host/prlimit-nofile-argv (get config "memory_mib"))
                                                  (json/write-str config)))
        _ (.directory pb (File. project-dir))
        env (.environment pb)
        _ (.put env "JOLT_SKIP_MIN_VERSION" "1")
        _ (when-let [dir (or (System/getenv "JOLT_LIBKRUN_DIR")
                             (when (platform/linux?) "/tmp/libkrun/target/release"))]
            (platform/prepend-lib-path! env dir))
        _ (when-let [dyld (host/dyld-fallback-path)]
            (.put env "DYLD_FALLBACK_LIBRARY_PATH" dyld))
        ;; diagnostic hook: JOLT_RUNNER_LOG=path merges the runner's stdout+
        ;; stderr (guest serial console + libkrun env_logger output) into one
        ;; file, so GPU/scanout errors are observable without a rebuild.
        _ (when-let [log (System/getenv "JOLT_RUNNER_LOG")]
            (.redirectErrorStream pb true)
            (.redirectOutput pb (File. log)))
        p (.start pb)]
    p))
