;; jolt.dev-env-test — the deftest proof for jolt.microvm.dev-env: a devShell
;; script's guest env is its shellHook's exports, and nothing else.
(ns jolt.dev-env-test
  (:require [jolt.microvm.dev-env :as dev-env]
            [clojure.test :refer [deftest is]]))

(def ^:private fixture
  (str "PATH='/nix/store/x/bin:/bin'\n"
       "export PATH\n"
       "export builder=/nix/store/bash\n"
       "export out=/home/jm/proj/outputs/out\n"
       "export LD_LIBRARY_PATH=/nix/store/glibc/lib\n"
       "shellHook='export JOLT_CEDAR_LIB=/nix/store/cedar/lib/libcedar_policy.so\n"
       "export LD_LIBRARY_PATH=/nix/store/glibc/lib\n"
       "echo ready'\n"
       "export shellHook"))

(deftest script-exports-takes-only-the-shell-hook
  (is (= [["JOLT_CEDAR_LIB" "/nix/store/cedar/lib/libcedar_policy.so"]]
         (dev-env/script-exports fixture))))

(deftest script-exports-without-a-shell-hook
  (is (empty? (dev-env/script-exports "PATH='/x'\nexport PATH\n"))))

(deftest export-lines-quote-and-expand
  (is (= ["export A='it'\\''s'" "export B=/x${A:+:$A}"]
         (dev-env/export-lines [["A" "it's"] ["B" "/x${A:+:$A}"]])))
  (is (= ["export A=/nix/store/x/lib"]
         (dev-env/export-lines [["A" "/nix/store/x/lib"]]))))
