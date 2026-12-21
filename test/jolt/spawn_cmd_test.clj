;; jolt.spawn-cmd-test — the deftest proof for jolt.microvm.spawn-cmd/runner-argv.
(ns jolt.spawn-cmd-test
  (:require [jolt.microvm.spawn-cmd :as sc]
            [clojure.test :refer [deftest is]]))

(deftest runner-argv-is-session-isolated
  (is (= "setsid" (first (sc/runner-argv ["setsid"] "/usr/bin/jolt" [] "{}"))))
  (is (= "setsid" (first (sc/runner-argv ["setsid"] "/usr/bin/jolt" ["prlimit" "--nofile=65536:524288" "--"] "{}")))))
